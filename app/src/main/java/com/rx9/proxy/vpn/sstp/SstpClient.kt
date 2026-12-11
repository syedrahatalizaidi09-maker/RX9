package com.rx9.proxy.vpn.sstp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Result of a successful SSTP/PPP negotiation. */
class SstpConfig(val ip: ByteArray, val dns: List<ByteArray>)

/**
 * Microsoft SSTP client (PPP over TLS, port 443) – the protocol VPN Gate servers support.
 * Implements: TLS, SSTP control, PPP LCP, PAP / MS-CHAPv2 auth, SSTP crypto binding, IPCP,
 * and then pumps IPv4 packets between the Android TUN and the server.
 */
class SstpClient(
    private val host: String,
    private val port: Int,
    private val user: String = "vpn",
    private val pass: String = "vpn",
) {
    private lateinit var raw: Socket
    private lateinit var ssl: SSLSocket
    private lateinit var inp: DataInputStream
    private lateinit var out: OutputStream
    private val writeLock = Any()
    private lateinit var serverCert: ByteArray

    @Volatile var closed = false
        private set
    val rxBytes = AtomicLong(0)
    val txBytes = AtomicLong(0)
    @Volatile private var lastRx = 0L

    // negotiation state
    private var nonce = ByteArray(32)
    private var bitmask = 2
    private var hlak = ByteArray(32)
    private var nextId = 1
    private var authProto = AUTH_NONE
    private var mruRejected = false
    private var myIp = ByteArray(4)
    private var dns1 = ByteArray(4)
    private var dns2 = ByteArray(4)
    private var dns1Rejected = false
    private var dns2Rejected = false
    private val random = SecureRandom()

    // ------------------------------------------------------------------ TLS + HTTP

    /** TLS + SSTP HTTP handshake. Throws on failure. */
    fun open(timeoutMs: Int = 8_000) {
        raw = Socket()
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), timeoutMs)
        raw.soTimeout = timeoutMs

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(TrustAll), random)
        ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()
        serverCert = ssl.session.peerCertificates[0].encoded
        inp = DataInputStream(BufferedInputStream(ssl.inputStream, 65536))
        out = ssl.outputStream

        val req = "SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ HTTP/1.1\r\n" +
            "Content-Length: 18446744073709551615\r\n" +
            "Host: $host\r\n" +
            "SSTPCORRELATIONID: {${UUID.randomUUID().toString().uppercase()}}\r\n\r\n"
        synchronized(writeLock) {
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw IOException("server closed during HTTP")
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 8192) throw IOException("bad HTTP response")
        }
        val status = head.toString("ISO-8859-1").lineSequence().first()
        if (!status.startsWith("HTTP/") || status.split(" ").getOrNull(1) != "200") {
            throw IOException("SSTP not available: $status")
        }
    }

    // ------------------------------------------------------------------ negotiation

    /** SSTP call setup + PPP (LCP, auth, IPCP). Returns the assigned IP + DNS. */
    fun negotiate(timeoutMs: Long = 30_000): SstpConfig {
        ssl.soTimeout = 1_000
        val start = System.currentTimeMillis()

        // 1) SSTP Call Connect Request -> Ack
        var lastSend = 0L
        var acked = false
        while (!acked) {
            if (System.currentTimeMillis() - start > timeoutMs) throw IOException("SSTP connect timeout")
            if (System.currentTimeMillis() - lastSend > 3_000) {
                sendControl(MSG_CALL_CONNECT_REQUEST, byteArrayOf(0, 1, 0, 6, 0, 1), 1)
                lastSend = System.currentTimeMillis()
            }
            val pk = readPacketOrNull() ?: continue
            if (!pk.control) continue
            when (pk.msgType()) {
                MSG_CALL_CONNECT_ACK -> {
                    // attr: rsv(1) id(1) len(2) rsv(3) bitmask(1) nonce(32)
                    val a = 4
                    bitmask = pk.body[a + 7].toInt() and 0xff
                    nonce = pk.body.copyOfRange(a + 8, a + 40)
                    acked = true
                }
                MSG_CALL_CONNECT_NAK -> throw IOException("SSTP connect refused")
                MSG_CALL_ABORT, MSG_CALL_DISCONNECT -> throw IOException("SSTP aborted")
            }
        }

        // 2) PPP
        var phase = PHASE_LCP
        var lcpMine = false
        var lcpPeer = false
        var lcpId = sendLcpRequest()
        var authId = -1
        var authDone = false
        var ipcpMine = false
        var ipcpPeer = false
        var ipcpId = -1
        lastSend = System.currentTimeMillis()

        while (true) {
            val now = System.currentTimeMillis()
            if (now - start > timeoutMs) throw IOException("PPP negotiation timeout (phase $phase)")

            // retransmit
            if (now - lastSend > 3_000) {
                when (phase) {
                    PHASE_LCP -> if (!lcpMine) lcpId = sendLcpRequest()
                    PHASE_AUTH -> if (authProto == AUTH_PAP) authId = sendPap()
                    PHASE_IPCP -> if (!ipcpMine) ipcpId = sendIpcpRequest()
                }
                lastSend = now
            }

            val pk = readPacketOrNull() ?: continue
            if (pk.control) {
                when (pk.msgType()) {
                    MSG_ECHO_REQUEST -> sendControl(MSG_ECHO_RESPONSE, ByteArray(0), 0)
                    MSG_CALL_ABORT, MSG_CALL_DISCONNECT -> throw IOException("server ended the call")
                }
                continue
            }
            val f = parsePpp(pk.body) ?: continue
            val code = f.code
            when (f.protocol) {
                PROTO_LCP -> when (code) {
                    CONF_REQ -> {
                        val opts = parseOptions(f.data)
                        val rej = opts.filter { it.type !in intArrayOf(1, 3, 5) }
                        if (rej.isNotEmpty()) {
                            sendPpp(PROTO_LCP, cp(CONF_REJ, f.id, joinOptions(rej)))
                        } else {
                            val authOpt = opts.firstOrNull { it.type == 3 }
                            var ok = true
                            if (authOpt != null) {
                                val p = ((authOpt.data[0].toInt() and 0xff) shl 8) or (authOpt.data[1].toInt() and 0xff)
                                when {
                                    p == PROTO_PAP -> authProto = AUTH_PAP
                                    p == PROTO_CHAP && authOpt.data.size >= 3 && authOpt.data[2] == 0x81.toByte() ->
                                        authProto = AUTH_MSCHAPV2
                                    else -> ok = false
                                }
                            } else authProto = AUTH_NONE
                            if (ok) {
                                sendPpp(PROTO_LCP, cp(CONF_ACK, f.id, f.data))
                                lcpPeer = true
                            } else {
                                val nak = Opt(3, byteArrayOf(0xC2.toByte(), 0x23, 0x81.toByte()))
                                sendPpp(PROTO_LCP, cp(CONF_NAK, f.id, joinOptions(listOf(nak))))
                            }
                        }
                    }
                    CONF_ACK -> if (f.id == lcpId) lcpMine = true
                    CONF_NAK -> if (f.id == lcpId) { lcpId = sendLcpRequest(); lastSend = now }
                    CONF_REJ -> if (f.id == lcpId) {
                        if (parseOptions(f.data).any { it.type == 1 }) mruRejected = true
                        lcpId = sendLcpRequest(); lastSend = now
                    }
                    TERM_REQ -> { sendPpp(PROTO_LCP, cp(TERM_ACK, f.id, ByteArray(0))); throw IOException("server terminated PPP") }
                    ECHO_REQ -> sendEchoReply(f)
                }
                PROTO_PAP -> when (code) {
                    2 -> authDone = true
                    3 -> throw IOException("PAP login rejected")
                }
                PROTO_CHAP -> when (code) {
                    1 -> { // challenge
                        val vs = f.data[0].toInt() and 0xff
                        val challenge = f.data.copyOfRange(1, 1 + vs)
                        sendPpp(PROTO_CHAP, cp(2, f.id, msChapResponse(challenge)))
                    }
                    3 -> { computeHlak(); authDone = true }
                    4 -> throw IOException("MS-CHAPv2 login rejected")
                }
                PROTO_IPCP -> when (code) {
                    CONF_REQ -> {
                        val opts = parseOptions(f.data)
                        val rej = opts.filter { it.type != 3 }
                        if (rej.isNotEmpty()) sendPpp(PROTO_IPCP, cp(CONF_REJ, f.id, joinOptions(rej)))
                        else { sendPpp(PROTO_IPCP, cp(CONF_ACK, f.id, f.data)); ipcpPeer = true }
                    }
                    CONF_ACK -> if (f.id == ipcpId) ipcpMine = true
                    CONF_NAK -> if (f.id == ipcpId) {
                        for (o in parseOptions(f.data)) {
                            if (o.data.size != 4) continue
                            when (o.type) { 3 -> myIp = o.data; 129 -> dns1 = o.data; 131 -> dns2 = o.data }
                        }
                        ipcpId = sendIpcpRequest(); lastSend = now
                    }
                    CONF_REJ -> if (f.id == ipcpId) {
                        for (o in parseOptions(f.data)) {
                            when (o.type) { 129 -> dns1Rejected = true; 131 -> dns2Rejected = true }
                        }
                        ipcpId = sendIpcpRequest(); lastSend = now
                    }
                    TERM_REQ -> throw IOException("server closed IPCP")
                }
                else -> if (code == CONF_REQ) sendProtocolReject(pk.body)
            }

            // phase transitions
            if (phase == PHASE_LCP && lcpMine && lcpPeer) {
                phase = PHASE_AUTH
                if (authProto == AUTH_PAP) { authId = sendPap(); lastSend = now }
                if (authProto == AUTH_NONE) authDone = true
            }
            if (phase == PHASE_AUTH && authDone) {
                sendCallConnected()
                phase = PHASE_IPCP
                ipcpId = sendIpcpRequest(); lastSend = now
            }
            if (phase == PHASE_IPCP && ipcpMine && ipcpPeer) {
                val dns = mutableListOf<ByteArray>()
                if (!dns1Rejected && !dns1.all { it == 0.toByte() }) dns.add(dns1)
                if (!dns2Rejected && !dns2.all { it == 0.toByte() }) dns.add(dns2)
                if (myIp.all { it == 0.toByte() }) throw IOException("no IP address assigned")
                return SstpConfig(myIp, dns)
            }
        }
    }

    // ------------------------------------------------------------------ data pump

    /** Starts moving packets. [onClosed] is called once when the connection ends. */
    fun startPump(tunIn: InputStream, tunOut: OutputStream, onClosed: (Throwable?) -> Unit) {
        ssl.soTimeout = 0
        lastRx = System.currentTimeMillis()
        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
        fun end(e: Throwable?) {
            if (ended.compareAndSet(false, true)) {
                close()
                onClosed(e)
            }
        }

        thread(name = "sstp-up", isDaemon = true) {
            val buf = ByteArray(4096)
            try {
                while (!closed) {
                    val n = tunIn.read(buf)
                    if (n <= 0) { if (n < 0) break; continue }
                    if ((buf[0].toInt() ushr 4) != 4) continue // IPv4 only
                    sendPpp(PROTO_IP, buf, 0, n)
                    txBytes.addAndGet(n.toLong())
                }
                end(null)
            } catch (e: Throwable) {
                end(e)
            }
        }

        thread(name = "sstp-down", isDaemon = true) {
            try {
                while (!closed) {
                    val pk = readPacket()
                    lastRx = System.currentTimeMillis()
                    if (pk.control) {
                        when (pk.msgType()) {
                            MSG_ECHO_REQUEST -> sendControl(MSG_ECHO_RESPONSE, ByteArray(0), 0)
                            MSG_CALL_DISCONNECT -> {
                                sendControl(MSG_CALL_DISCONNECT_ACK, ByteArray(0), 0)
                                throw IOException("server disconnected")
                            }
                            MSG_CALL_ABORT -> throw IOException("server aborted")
                        }
                        continue
                    }
                    val body = pk.body
                    var off = 0
                    if (body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0x03.toByte()) off = 2
                    if (body.size < off + 2) continue
                    val proto: Int
                    if ((body[off].toInt() and 1) == 1) { proto = body[off].toInt() and 0xff; off += 1 }
                    else { proto = ((body[off].toInt() and 0xff) shl 8) or (body[off + 1].toInt() and 0xff); off += 2 }

                    if (proto == PROTO_IP) {
                        val len = body.size - off
                        tunOut.write(body, off, len)
                        rxBytes.addAndGet(len.toLong())
                    } else if (proto == PROTO_LCP) {
                        val f = parsePpp(body) ?: continue
                        when (f.code) {
                            ECHO_REQ -> sendEchoReply(f)
                            TERM_REQ -> {
                                sendPpp(PROTO_LCP, cp(TERM_ACK, f.id, ByteArray(0)))
                                throw IOException("server terminated")
                            }
                        }
                    } else if (proto != PROTO_IPCP && proto != PROTO_IPV6) {
                        val f = parsePpp(body)
                        if (f != null && f.code == CONF_REQ) sendProtocolReject(body)
                    }
                }
                end(null)
            } catch (e: Throwable) {
                end(e)
            }
        }

        thread(name = "sstp-keepalive", isDaemon = true) {
            try {
                while (!closed) {
                    Thread.sleep(20_000)
                    if (closed) break
                    if (System.currentTimeMillis() - lastRx > 75_000) {
                        end(IOException("server stopped responding"))
                        break
                    }
                    sendControl(MSG_ECHO_REQUEST, ByteArray(0), 0)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { sendControl(MSG_CALL_DISCONNECT, ByteArray(0), 0) } catch (_: Throwable) {}
        try { ssl.close() } catch (_: Throwable) {}
        try { raw.close() } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ packets

    private class Packet(val control: Boolean, val body: ByteArray) {
        fun msgType(): Int = ((body[0].toInt() and 0xff) shl 8) or (body[1].toInt() and 0xff)
    }

    private class Ppp(val protocol: Int, val code: Int, val id: Int, val data: ByteArray)

    private class Opt(val type: Int, val data: ByteArray)

    private fun readPacket(): Packet {
        val ver = inp.readUnsignedByte()
        val flags = inp.readUnsignedByte()
        val len = inp.readUnsignedShort() and 0x0FFF
        if (ver != 0x10 || len < 4) throw IOException("bad SSTP packet")
        val body = ByteArray(len - 4)
        inp.readFully(body)
        return Packet((flags and 1) == 1, body)
    }

    private fun readPacketOrNull(): Packet? = try {
        readPacket()
    } catch (e: SocketTimeoutException) {
        null
    }

    private fun writeRaw(b: ByteArray) {
        synchronized(writeLock) {
            out.write(b)
            out.flush()
        }
    }

    private fun sendControl(msgType: Int, attrs: ByteArray, numAttr: Int) {
        val len = 8 + attrs.size
        val b = ByteArray(len)
        b[0] = 0x10; b[1] = 0x01
        b[2] = (len shr 8).toByte(); b[3] = len.toByte()
        b[4] = (msgType shr 8).toByte(); b[5] = msgType.toByte()
        b[6] = (numAttr shr 8).toByte(); b[7] = numAttr.toByte()
        attrs.copyInto(b, 8)
        writeRaw(b)
    }

    private fun sendPpp(protocol: Int, payload: ByteArray, off: Int = 0, n: Int = payload.size) {
        val len = 8 + n
        val b = ByteArray(len)
        b[0] = 0x10; b[1] = 0x00
        b[2] = ((len shr 8) and 0x0F).toByte(); b[3] = len.toByte()
        b[4] = 0xFF.toByte(); b[5] = 0x03
        b[6] = (protocol shr 8).toByte(); b[7] = protocol.toByte()
        System.arraycopy(payload, off, b, 8, n)
        writeRaw(b)
    }

    /** Builds a control-protocol packet: code, id, length, data */
    private fun cp(code: Int, id: Int, data: ByteArray): ByteArray {
        val len = 4 + data.size
        val b = ByteArray(len)
        b[0] = code.toByte(); b[1] = id.toByte()
        b[2] = (len shr 8).toByte(); b[3] = len.toByte()
        data.copyInto(b, 4)
        return b
    }

    private fun parsePpp(body: ByteArray): Ppp? {
        var off = 0
        if (body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0x03.toByte()) off = 2
        if (body.size < off + 6) return null
        val proto = ((body[off].toInt() and 0xff) shl 8) or (body[off + 1].toInt() and 0xff)
        off += 2
        val code = body[off].toInt() and 0xff
        val id = body[off + 1].toInt() and 0xff
        val len = ((body[off + 2].toInt() and 0xff) shl 8) or (body[off + 3].toInt() and 0xff)
        val end = minOf(body.size, off + maxOf(len, 4))
        return Ppp(proto, code, id, body.copyOfRange(off + 4, end))
    }

    private fun parseOptions(data: ByteArray): List<Opt> {
        val list = mutableListOf<Opt>()
        var i = 0
        while (i + 2 <= data.size) {
            val t = data[i].toInt() and 0xff
            val l = data[i + 1].toInt() and 0xff
            if (l < 2 || i + l > data.size) break
            list.add(Opt(t, data.copyOfRange(i + 2, i + l)))
            i += l
        }
        return list
    }

    private fun joinOptions(opts: List<Opt>): ByteArray {
        val o = ByteArrayOutputStream()
        for (op in opts) {
            o.write(op.type); o.write(op.data.size + 2); o.write(op.data, 0, op.data.size)
        }
        return o.toByteArray()
    }

    private fun newId(): Int {
        nextId = (nextId % 255) + 1
        return nextId
    }

    private fun sendLcpRequest(): Int {
        val id = newId()
        val opts = if (mruRejected) ByteArray(0) else byteArrayOf(1, 4, (MRU shr 8).toByte(), MRU.toByte())
        sendPpp(PROTO_LCP, cp(CONF_REQ, id, opts))
        return id
    }

    private fun sendIpcpRequest(): Int {
        val id = newId()
        val opts = mutableListOf(Opt(3, myIp))
        if (!dns1Rejected) opts.add(Opt(129, dns1))
        if (!dns2Rejected) opts.add(Opt(131, dns2))
        sendPpp(PROTO_IPCP, cp(CONF_REQ, id, joinOptions(opts)))
        return id
    }

    private fun sendPap(): Int {
        val id = newId()
        val u = user.toByteArray(Charsets.UTF_8)
        val p = pass.toByteArray(Charsets.UTF_8)
        val d = ByteArray(2 + u.size + p.size)
        d[0] = u.size.toByte(); u.copyInto(d, 1)
        d[1 + u.size] = p.size.toByte(); p.copyInto(d, 2 + u.size)
        sendPpp(PROTO_PAP, cp(1, id, d))
        return id
    }

    private fun sendEchoReply(f: Ppp) {
        val d = f.data.copyOf()
        for (i in 0 until minOf(4, d.size)) d[i] = 0 // our magic number = 0
        sendPpp(PROTO_LCP, cp(ECHO_REP, f.id, d))
    }

    private fun sendProtocolReject(body: ByteArray) {
        var off = 0
        if (body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0x03.toByte()) off = 2
        val rejected = body.copyOfRange(off, body.size) // protocol + packet
        sendPpp(PROTO_LCP, cp(PROTO_REJ, newId(), rejected))
    }

    // ------------------------------------------------------------------ MS-CHAPv2

    private var peerChallenge = ByteArray(16)
    private var ntResponse = ByteArray(24)

    private fun msChapResponse(authChallenge: ByteArray): ByteArray {
        random.nextBytes(peerChallenge)
        val userB = user.toByteArray(Charsets.US_ASCII)
        val challengeHash = MessageDigest.getInstance("SHA-1").run {
            update(peerChallenge); update(authChallenge); update(userB)
            digest().copyOf(8)
        }
        val pwHash = Md4.digest(pass.toByteArray(Charsets.UTF_16LE))
        val z = ByteArray(21)
        pwHash.copyInto(z)
        val des = Cipher.getInstance("DES/ECB/NoPadding")
        for (i in 0 until 3) {
            des.init(Cipher.ENCRYPT_MODE, SecretKeySpec(desKey(z.copyOfRange(i * 7, i * 7 + 7)), "DES"))
            des.doFinal(challengeHash).copyInto(ntResponse, i * 8)
        }
        // value(49) = peer challenge(16) + reserved(8) + NT response(24) + flags(1)
        val value = ByteArray(49)
        peerChallenge.copyInto(value, 0)
        ntResponse.copyInto(value, 24)
        val o = ByteArrayOutputStream()
        o.write(49); o.write(value, 0, 49); o.write(userB, 0, userB.size)
        return o.toByteArray()
    }

    /** Expands a 7-byte key into an 8-byte DES key (parity bits ignored). */
    private fun desKey(k: ByteArray): ByteArray {
        val r = ByteArray(8)
        val b = IntArray(7) { k[it].toInt() and 0xff }
        r[0] = b[0].toByte()
        r[1] = ((b[0] shl 7) or (b[1] ushr 1)).toByte()
        r[2] = ((b[1] shl 6) or (b[2] ushr 2)).toByte()
        r[3] = ((b[2] shl 5) or (b[3] ushr 3)).toByte()
        r[4] = ((b[3] shl 4) or (b[4] ushr 4)).toByte()
        r[5] = ((b[4] shl 3) or (b[5] ushr 5)).toByte()
        r[6] = ((b[5] shl 2) or (b[6] ushr 6)).toByte()
        r[7] = (b[6] shl 1).toByte()
        for (i in 0 until 8) r[i] = (r[i].toInt() and 0xfe).toByte()
        return r
    }

    private fun computeHlak() {
        val magic1 = "This is the MPPE Master Key".toByteArray(Charsets.US_ASCII)
        val magic2 = ("On the client side, this is the send key; " +
            "on the server side, it is the receive key.").toByteArray(Charsets.US_ASCII)
        val magic3 = ("On the client side, this is the receive key; " +
            "on the server side, it is the send key.").toByteArray(Charsets.US_ASCII)
        val pad1 = ByteArray(40)
        val pad2 = ByteArray(40) { 0xF2.toByte() }
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(Md4.digest(Md4.digest(pass.toByteArray(Charsets.UTF_16LE))))
        sha.update(ntResponse); sha.update(magic1)
        val master = sha.digest().copyOf(16)
        val h = ByteArray(32)
        sha.reset(); sha.update(master); sha.update(pad1); sha.update(magic2); sha.update(pad2)
        sha.digest().copyInto(h, 0, 0, 16)
        sha.reset(); sha.update(master); sha.update(pad1); sha.update(magic3); sha.update(pad2)
        sha.digest().copyInto(h, 16, 0, 16)
        hlak = h
    }

    // ------------------------------------------------------------------ crypto binding

    private fun sendCallConnected() {
        val sha256 = (bitmask and 2) != 0
        val hashProto: Byte = if (sha256) 2 else 1
        val digest = MessageDigest.getInstance(if (sha256) "SHA-256" else "SHA-1").digest(serverCert)
        val macAlg = if (sha256) "HmacSHA256" else "HmacSHA1"

        // packet: hdr(4) msgType(2) numAttr(2) | attr: rsv id len(2) rsv(3) proto nonce(32) certHash(32) cmac(32)
        val p = ByteArray(112)
        p[0] = 0x10; p[1] = 0x01; p[2] = 0; p[3] = 112
        p[4] = 0; p[5] = MSG_CALL_CONNECTED.toByte(); p[6] = 0; p[7] = 1
        p[8] = 0; p[9] = 3; p[10] = 0; p[11] = 104
        p[15] = hashProto
        nonce.copyInto(p, 16)
        digest.copyInto(p, 48)

        val seed = "SSTP inner method derived CMK".toByteArray(Charsets.US_ASCII)
        val cmkIn = ByteArray(32)
        seed.copyInto(cmkIn)
        cmkIn[29] = if (sha256) 0x20 else 0x14   // output length, little endian
        cmkIn[30] = 0
        cmkIn[31] = 1
        val mac = Mac.getInstance(macAlg)
        mac.init(SecretKeySpec(hlak, macAlg))
        val cmk = mac.doFinal(cmkIn)
        mac.init(SecretKeySpec(cmk, macAlg))
        val cmac = mac.doFinal(p)
        cmac.copyInto(p, 80, 0, minOf(32, cmac.size))
        writeRaw(p)
    }

    // ------------------------------------------------------------------ constants

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    companion object {
        const val MRU = 1500

        private const val MSG_CALL_CONNECT_REQUEST = 1
        private const val MSG_CALL_CONNECT_ACK = 2
        private const val MSG_CALL_CONNECT_NAK = 3
        private const val MSG_CALL_CONNECTED = 4
        private const val MSG_CALL_ABORT = 5
        private const val MSG_CALL_DISCONNECT = 6
        private const val MSG_CALL_DISCONNECT_ACK = 7
        private const val MSG_ECHO_REQUEST = 8
        private const val MSG_ECHO_RESPONSE = 9

        private const val PROTO_LCP = 0xC021
        private const val PROTO_PAP = 0xC023
        private const val PROTO_CHAP = 0xC223
        private const val PROTO_IPCP = 0x8021
        private const val PROTO_IP = 0x0021
        private const val PROTO_IPV6 = 0x0057

        private const val CONF_REQ = 1
        private const val CONF_ACK = 2
        private const val CONF_NAK = 3
        private const val CONF_REJ = 4
        private const val TERM_REQ = 5
        private const val TERM_ACK = 6
        private const val PROTO_REJ = 8
        private const val ECHO_REQ = 9
        private const val ECHO_REP = 10

        private const val AUTH_NONE = 0
        private const val AUTH_PAP = 1
        private const val AUTH_MSCHAPV2 = 2

        private const val PHASE_LCP = 0
        private const val PHASE_AUTH = 1
        private const val PHASE_IPCP = 2

        /** Quick check: TLS + SSTP HTTP 200. Returns latency in ms or -1. */
        fun probe(host: String, port: Int, timeoutMs: Int = 5_000): Long {
            val t0 = System.currentTimeMillis()
            val c = SstpClient(host, port)
            return try {
                c.open(timeoutMs)
                System.currentTimeMillis() - t0
            } catch (e: Throwable) {
                -1
            } finally {
                c.closed = true
                try { c.ssl.close() } catch (_: Throwable) {}
                try { c.raw.close() } catch (_: Throwable) {}
            }
        }
    }
}
