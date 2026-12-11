package com.rx9.proxy.vpn

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The list of working upstream servers. Switches to the next one automatically
 * when the current server stops responding.
 */
class ProxyPool(initial: List<ProxyServer>) {
    private val list = CopyOnWriteArrayList(initial)
    @Volatile private var index = 0
    private val fails = ConcurrentHashMap<String, Int>()

    var onChange: (ProxyServer?) -> Unit = {}
    var onAllDead: () -> Unit = {}

    val current: ProxyServer? get() = list.getOrNull(index)
    val size: Int get() = list.size

    @Synchronized
    fun next(manual: Boolean = false) {
        if (list.isEmpty()) return
        val old = index
        index = if (manual) (index + 1) % list.size else index + 1
        fails.clear()
        if (index >= list.size) {
            index = list.size
            onChange(null)
            onAllDead()
        } else if (index != old) {
            onChange(current)
        }
    }

    @Synchronized
    fun replace(newList: List<ProxyServer>) {
        list.clear()
        list.addAll(newList)
        index = 0
        fails.clear()
        onChange(current)
    }

    private fun reportDown(p: ProxyServer) {
        val n = (fails[p.key] ?: 0) + 1
        fails[p.key] = n
        // Two hard failures in a row -> move to the next server
        if (n >= 2 && current?.key == p.key) next()
    }

    /** Returns a connected tunnel to host:port, or null. */
    fun connect(host: String, port: Int): Socket? {
        repeat(3) {
            val p = current ?: return null
            try {
                val s = Upstream.open(p, host, port, 10_000)
                fails[p.key] = 0
                return s
            } catch (e: TargetFailException) {
                return null           // the site itself is unreachable, proxy is fine
            } catch (e: Exception) {
                reportDown(p)
            }
        }
        return null
    }
}

/**
 * Local SOCKS5 server (127.0.0.1) that the tun2socks engine talks to.
 * Every TCP connection is forwarded through the current upstream proxy.
 */
class SocksBridge(private val pool: ProxyPool) {
    private val server = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
    private val exec = Executors.newCachedThreadPool()
    @Volatile private var running = true

    val port: Int get() = server.localPort

    fun start(): SocksBridge {
        thread(name = "rx9-bridge", isDaemon = true) {
            while (running) {
                val c = try { server.accept() } catch (e: Exception) { break }
                try {
                    exec.execute { handle(c) }
                } catch (e: Exception) {
                    closeQuietly(c)
                }
            }
        }
        return this
    }

    fun stop() {
        running = false
        closeQuietly(server)
        exec.shutdownNow()
    }

    private fun handle(c: Socket) {
        var up: Socket? = null
        var piped = false
        try {
            c.tcpNoDelay = true
            c.soTimeout = 15_000
            val inp = DataInputStream(c.getInputStream())
            val out = c.getOutputStream()

            // Greeting: VER, NMETHODS, METHODS...
            if (inp.readUnsignedByte() != 5) return
            Upstream.readN(inp, inp.readUnsignedByte())
            out.write(byteArrayOf(5, 0)); out.flush()

            // Request: VER CMD RSV ATYP ADDR PORT
            if (inp.readUnsignedByte() != 5) return
            val cmd = inp.readUnsignedByte()
            inp.readUnsignedByte()
            val host = when (inp.readUnsignedByte()) {
                1 -> InetAddress.getByAddress(Upstream.readN(inp, 4)).hostAddress
                3 -> String(Upstream.readN(inp, inp.readUnsignedByte()), Charsets.US_ASCII)
                4 -> InetAddress.getByAddress(Upstream.readN(inp, 16)).hostAddress
                else -> return
            } ?: return
            val port = inp.readUnsignedShort()

            if (cmd != 1) {                      // only CONNECT (TCP) is supported
                out.write(REPLY_NOT_SUPPORTED); out.flush()
                return
            }
            up = pool.connect(host, port)
            if (up == null) {
                out.write(REPLY_FAILED); out.flush()
                return
            }
            out.write(REPLY_OK); out.flush()
            c.soTimeout = 0
            piped = true
            pipe(c, up)
        } catch (e: Exception) {
            // ignore, connection closed
        } finally {
            if (!piped) {
                closeQuietly(c)
                up?.let { closeQuietly(it) }
            }
        }
    }

    private fun pipe(a: Socket, b: Socket) {
        val t = thread(isDaemon = true) { copy(b, a) }
        copy(a, b)
        try { t.join() } catch (_: InterruptedException) {}
        closeQuietly(a)
        closeQuietly(b)
    }

    private fun copy(src: Socket, dst: Socket) {
        val buf = ByteArray(32 * 1024)
        try {
            val i: InputStream = src.getInputStream()
            val o: OutputStream = dst.getOutputStream()
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
            }
            // half-close, and don't let the other direction hang forever
            try { dst.shutdownOutput() } catch (_: Exception) {}
            try { dst.soTimeout = 60_000 } catch (_: Exception) {}
        } catch (e: Exception) {
            closeQuietly(src)
            closeQuietly(dst)
        }
    }

    private fun closeQuietly(s: java.io.Closeable) {
        try { s.close() } catch (_: Exception) {}
    }

    companion object {
        private val REPLY_OK = byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)
        private val REPLY_FAILED = byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)
        private val REPLY_NOT_SUPPORTED = byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)
    }
}
