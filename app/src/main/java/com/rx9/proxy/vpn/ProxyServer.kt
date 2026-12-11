package com.rx9.proxy.vpn

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

enum class ProxyType { SOCKS5, HTTP }

data class ProxyServer(
    val type: ProxyType,
    val host: String,
    val port: Int,
    val user: String? = null,
    val pass: String? = null,
    val latencyMs: Long = -1,
) {
    val key: String get() = "$host:$port"
    val typeLabel: String get() = if (type == ProxyType.SOCKS5) "SOCKS5" else "HTTPS"

    companion object {
        /** Parses "socks5://user:pass@host:port", "http://host:port" or "host:port" (SOCKS5). */
        fun parse(line: String): ProxyServer? {
            val t = line.trim()
            if (t.isEmpty()) return null
            val uri = try {
                URI(if ("://" in t) t else "socks5://$t")
            } catch (e: Exception) {
                return null
            }
            val type = when (uri.scheme?.lowercase()) {
                "socks5", "socks5h", "socks" -> ProxyType.SOCKS5
                "http", "https" -> ProxyType.HTTP
                else -> return null
            }
            val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: return null
            val port = uri.port
            if (port !in 1..65535) return null
            val info = uri.rawUserInfo?.split(":", limit = 2)
            val user = info?.getOrNull(0)?.let { URLDecoder.decode(it, "UTF-8") }?.ifEmpty { null }
            val pass = info?.getOrNull(1)?.let { URLDecoder.decode(it, "UTF-8") }
            return ProxyServer(type, host, port, user, pass)
        }
    }
}

/** Could not reach / talk to the proxy itself -> the proxy is probably dead. */
class ProxyDownException(msg: String, cause: Throwable? = null) : IOException(msg, cause)

/** Proxy works, but refused / could not reach this particular destination. */
class TargetFailException(msg: String) : IOException(msg)

/** Opens a TCP tunnel to host:port through an upstream SOCKS5 or HTTP(S) proxy. */
object Upstream {
    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    fun open(p: ProxyServer, host: String, port: Int, timeoutMs: Int = 10_000): Socket {
        val s = Socket()
        try {
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(p.host, p.port), timeoutMs)
            } catch (e: Exception) {
                throw ProxyDownException("connect to proxy failed", e)
            }
            s.soTimeout = timeoutMs
            when (p.type) {
                ProxyType.SOCKS5 -> socks5(s, p, host, port)
                ProxyType.HTTP -> httpConnect(s, p, host, port)
            }
            s.soTimeout = 0
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw when (e) {
                is ProxyDownException, is TargetFailException -> e
                else -> ProxyDownException("proxy handshake failed", e)
            }
        }
    }

    private fun socks5(s: Socket, p: ProxyServer, host: String, port: Int) {
        val out = s.getOutputStream()
        val inp = DataInputStream(s.getInputStream())
        val auth = !p.user.isNullOrEmpty()

        out.write(if (auth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        if (inp.readUnsignedByte() != 5) throw ProxyDownException("not a socks5 server")
        when (inp.readUnsignedByte()) {
            0 -> Unit
            2 -> {
                if (!auth) throw ProxyDownException("proxy needs a password")
                val u = p.user!!.toByteArray()
                val pw = (p.pass ?: "").toByteArray()
                val b = ByteArrayOutputStream()
                b.write(1); b.write(u.size); b.write(u, 0, u.size); b.write(pw.size); b.write(pw, 0, pw.size)
                out.write(b.toByteArray()); out.flush()
                inp.readUnsignedByte()
                if (inp.readUnsignedByte() != 0) throw ProxyDownException("wrong username/password")
            }
            else -> throw ProxyDownException("no acceptable auth method")
        }

        val req = ByteArrayOutputStream()
        req.write(5); req.write(1); req.write(0)
        writeAddress(req, host)
        req.write((port shr 8) and 0xff); req.write(port and 0xff)
        out.write(req.toByteArray()); out.flush()

        if (inp.readUnsignedByte() != 5) throw ProxyDownException("bad socks5 reply")
        val rep = inp.readUnsignedByte()
        inp.readUnsignedByte()
        val atyp = inp.readUnsignedByte()
        if (rep != 0) throw TargetFailException("socks5 reply $rep")
        when (atyp) {
            1 -> readN(inp, 4)
            3 -> readN(inp, inp.readUnsignedByte())
            4 -> readN(inp, 16)
            else -> throw ProxyDownException("bad socks5 address type")
        }
        readN(inp, 2)
    }

    private fun httpConnect(s: Socket, p: ProxyServer, host: String, port: Int) {
        val out = s.getOutputStream()
        val inp = s.getInputStream()
        val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
        val sb = StringBuilder()
        sb.append("CONNECT ").append(target).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(target).append("\r\n")
        sb.append("User-Agent: Mozilla/5.0\r\n")
        if (!p.user.isNullOrEmpty()) {
            val token = Base64.getEncoder().encodeToString("${p.user}:${p.pass ?: ""}".toByteArray())
            sb.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray()); out.flush()

        // Read the response headers byte by byte (nothing after them may be consumed).
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw ProxyDownException("proxy closed connection")
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 16384) throw ProxyDownException("response too large")
        }
        val status = head.toString("ISO-8859-1").lineSequence().firstOrNull() ?: ""
        if (!status.startsWith("HTTP/")) throw ProxyDownException("not an http proxy")
        val code = status.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
        when {
            code in 200..299 -> Unit
            code == 407 -> throw ProxyDownException("proxy needs a password")
            code == 403 || code == 405 || code == 501 -> throw ProxyDownException("proxy refuses CONNECT")
            else -> throw TargetFailException("http proxy $code")
        }
    }

    private fun writeAddress(o: ByteArrayOutputStream, host: String) {
        val ip: InetAddress? = if (IPV4.matches(host) || host.contains(':')) {
            try { InetAddress.getByName(host) } catch (e: Exception) { null }
        } else null
        when (ip) {
            is Inet4Address -> { o.write(1); o.write(ip.address, 0, 4) }
            is Inet6Address -> { o.write(4); o.write(ip.address, 0, 16) }
            else -> {
                val b = host.toByteArray()
                o.write(3); o.write(b.size); o.write(b, 0, b.size)
            }
        }
    }

    fun readN(inp: DataInputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        inp.readFully(b)
        return b
    }
}
