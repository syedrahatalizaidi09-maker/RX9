package com.rx9.proxy.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.rx9.proxy.MainActivity
import com.rx9.proxy.R
import com.rx9.proxy.TProxyService
import com.rx9.proxy.data.Countries
import com.rx9.proxy.data.Phase
import com.rx9.proxy.data.Prefs
import com.rx9.proxy.data.Rx9State
import com.rx9.proxy.data.UiState
import com.rx9.proxy.vpn.sstp.SstpClient
import com.rx9.proxy.vpn.sstp.SstpConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Rx9VpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.rx9.proxy.CONNECT"
        const val ACTION_DISCONNECT = "com.rx9.proxy.DISCONNECT"
        const val ACTION_RECONNECT = "com.rx9.proxy.RECONNECT"
        const val ACTION_NEXT = "com.rx9.proxy.NEXT"
        const val ACTION_REAPPLY = "com.rx9.proxy.REAPPLY"

        private const val CHANNEL = "rx9"
        private const val NOTIF_ID = 9
        private const val MTU = 8500
        private const val SECURE_MTU = 1400
        private const val TUN_IP4 = "198.18.0.1"
        private const val FAKE_DNS = "198.18.0.2"

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, Rx9VpnService::class.java).setAction(action)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var tun: ParcelFileDescriptor? = null
    private var mainJob: Job? = null
    private var statsJob: Job? = null
    private var countryCode = Countries.AUTO
    private var secureMode = true

    // free-proxy mode
    private var bridge: SocksBridge? = null
    private var pool: ProxyPool? = null
    private val refinding = AtomicBoolean(false)

    // secure (VPN Gate SSTP) mode
    @Volatile private var sstp: SstpClient? = null
    private var secureList: List<VgCandidate> = emptyList()
    private var secureIndex = 0

    /** Bumped on every teardown, so old background work knows it must stop. */
    private val generation = AtomicInteger(0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnect(null)
            ACTION_RECONNECT -> { teardown(); connect() }
            ACTION_NEXT -> if (secureMode) switchSecure(secureIndex + 1, wrap = true) else pool?.next(manual = true)
            ACTION_REAPPLY -> {
                if (secureMode) {
                    if (sstp != null) switchSecure(secureIndex, wrap = true)
                } else scope.launch {
                    synchronized(lock) {
                        if (tun != null) {
                            stopTunnel()
                            if (!startProxyTunnel()) {
                                disconnect("Could not apply app list. Select at least one app.")
                            }
                        }
                    }
                }
            }
            else -> connect()   // ACTION_CONNECT or system "always-on VPN" start
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        disconnect(null)
        super.onRevoke()
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        super.onDestroy()
    }

    // ================================================================== connect

    private fun connect() {
        if (mainJob?.isActive == true || tun != null) return
        val prefs = Prefs(this)
        secureMode = prefs.serverMode == Prefs.SERVER_SECURE
        countryCode = prefs.activeCountry
        val name = Countries.nameOf(countryCode)
        goForeground("Connecting to $name…")
        if (secureMode) connectSecure(name) else connectProxy(prefs, name)
    }

    // ------------------------------------------------------------ secure mode

    private fun connectSecure(name: String) {
        val cc = countryCode
        val gen = generation.get()
        mainJob = scope.launch {
            Rx9State.state.value = UiState(
                phase = Phase.FINDING, countryCode = cc, secure = true,
                message = "Loading secure servers…"
            )
            val list = VpnGate.findWorking(cc, cacheDir) { tested, total, ok ->
                Rx9State.update {
                    it.copy(message = if (total == 0) "Loading secure servers…"
                    else "Checking secure servers $tested/$total  •  $ok online")
                }
            }
            if (!isActive) return@launch
            if (list.isEmpty()) {
                val all = VpnGate.load(cacheDir)
                disconnect(
                    if (all.isEmpty()) "Could not load the secure server list. Check your internet and try again."
                    else "No secure server reachable in $name right now. Try Auto (Fastest) or another country."
                )
                return@launch
            }
            secureList = list
            Rx9State.update { it.copy(serversFound = list.size) }
            if (!startSecureFrom(0, gen) && gen == generation.get()) {
                disconnect("Secure servers did not accept the connection. Try another country.")
            }
        }
    }

    /** Tries servers from [from] onwards until one connects. */
    private fun startSecureFrom(from: Int, gen: Int): Boolean {
        for (i in from until secureList.size) {
            if (gen != generation.get()) return false
            val c = secureList[i]
            Rx9State.update {
                it.copy(phase = Phase.CONNECTING,
                    message = "Connecting to secure server ${i + 1}/${secureList.size}…")
            }
            val client = SstpClient(c.server.ip, c.port)
            try {
                client.open(8_000)
                val cfg = client.negotiate(25_000)
                val ok = synchronized(lock) {
                    if (gen != generation.get()) false else startSecureTunnel(cfg, client)
                }
                if (!ok) {
                    client.close()
                    return false
                }
                secureIndex = i
                val flag = Countries.flagOf(c.server.cc)
                Rx9State.update {
                    it.copy(
                        phase = Phase.CONNECTED, message = "Connected", secure = true,
                        countryCode = if (countryCode == Countries.AUTO) c.server.cc else countryCode,
                        serverLabel = "$flag ${c.server.ip}", typeLabel = "SSTP 🔒",
                        pingMs = c.latencyMs, connectedAt = System.currentTimeMillis()
                    )
                }
                goForeground("Secure  •  $flag ${Countries.nameOf(c.server.cc)}")
                startStats()
                return true
            } catch (e: Exception) {
                client.close()
            }
        }
        return false
    }

    private fun startSecureTunnel(cfg: SstpConfig, client: SstpClient): Boolean {
        val builder = Builder()
            .setSession("RX9 Secure • ${Countries.nameOf(countryCode)}")
            .setMtu(SECURE_MTU)
            .addAddress(InetAddress.getByAddress(cfg.ip), 32)
            .addRoute("0.0.0.0", 0)
        val dns = cfg.dns.ifEmpty { listOf(byteArrayOf(8, 8, 8, 8), byteArrayOf(1, 1, 1, 1)) }
        for (d in dns) builder.addDnsServer(InetAddress.getByAddress(d))
        try {
            // capture IPv6 too, so it can't leak outside the tunnel (it is dropped)
            builder.addAddress("fd00:9::1", 128)
            builder.addRoute("::", 0)
        } catch (_: Exception) {
        }
        builder.setBlocking(true)
        if (!applyApps(builder)) return false
        builder.setConfigureIntent(openAppIntent())

        val fd = try { builder.establish() } catch (e: Exception) { null } ?: return false
        tun = fd
        sstp = client
        client.startPump(FileInputStream(fd.fileDescriptor), FileOutputStream(fd.fileDescriptor)) { _ ->
            onSecureLost(client)
        }
        return true
    }

    /** The secure connection dropped by itself -> move to the next server. */
    private fun onSecureLost(client: SstpClient) {
        if (sstp !== client) return   // we closed it on purpose
        val gen = generation.get()
        scope.launch {
            Rx9State.update { it.copy(phase = Phase.CONNECTING, message = "Connection lost, switching server…") }
            synchronized(lock) {
                if (sstp === client) {
                    sstp = null
                    closeTun()
                } else return@launch
            }
            if (!startSecureFrom(secureIndex + 1, gen) && !startSecureFrom(0, gen) &&
                gen == generation.get()
            ) {
                disconnect("All secure servers stopped responding. Please connect again.")
            }
        }
    }

    private fun switchSecure(index: Int, wrap: Boolean) {
        if (secureList.isEmpty()) return
        val gen = generation.get()
        scope.launch {
            synchronized(lock) {
                val old = sstp
                sstp = null
                old?.close()
                closeTun()
            }
            statsJob?.cancel()
            val start = if (index < secureList.size) index else 0
            if (!startSecureFrom(start, gen) && !(wrap && start > 0 && startSecureFrom(0, gen)) &&
                gen == generation.get()
            ) {
                disconnect("Could not switch server. Please connect again.")
            }
        }
    }

    // ------------------------------------------------------------ free proxy mode

    private fun connectProxy(prefs: Prefs, name: String) {
        val cc = countryCode
        mainJob = scope.launch {
            Rx9State.state.value = UiState(
                phase = Phase.FINDING, countryCode = cc, secure = false,
                message = "Looking for servers in $name…"
            )

            val servers: List<ProxyServer> = if (cc == Countries.CUSTOM) {
                val p = ProxyServer.parse(prefs.customServer)
                if (p == null) emptyList() else {
                    Rx9State.update { it.copy(message = "Checking your server…") }
                    val ms = ProxyFinder.test(p, 8_000)
                    if (ms > 0) listOf(p.copy(latencyMs = ms)) else emptyList()
                }
            } else {
                ProxyFinder.findWorking(cc) { tested, total, ok ->
                    Rx9State.update {
                        it.copy(message = if (total == 0) "Looking for servers in $name…"
                        else "Testing servers $tested/$total  •  $ok working")
                    }
                }
            }
            if (!isActive) return@launch

            if (servers.isEmpty()) {
                disconnect(
                    if (cc == Countries.CUSTOM) "Your server is not responding. Check the address in My Server."
                    else "No working free proxy found for $name right now. Try Secure mode or another country."
                )
                return@launch
            }

            val p = ProxyPool(servers)
            p.onChange = { s -> Rx9State.update { it.copy(serverLabel = s?.host ?: "", typeLabel = s?.typeLabel ?: "", pingMs = s?.latencyMs ?: -1) } }
            p.onAllDead = { refind() }
            pool = p
            bridge = SocksBridge(p).start()
            val first = p.current

            Rx9State.update {
                it.copy(phase = Phase.CONNECTING, message = "Starting tunnel…", serversFound = servers.size,
                    serverLabel = first?.host ?: "", typeLabel = first?.typeLabel ?: "", pingMs = first?.latencyMs ?: -1)
            }

            val ok = synchronized(lock) { startProxyTunnel() }
            if (!ok) {
                disconnect("Could not start the VPN. If you chose \"Only selected apps\", select at least one app.")
                return@launch
            }

            Rx9State.update { it.copy(phase = Phase.CONNECTED, message = "Connected", connectedAt = System.currentTimeMillis()) }
            goForeground("Proxy  •  ${Countries.flagOf(cc)} $name")
            startStats()
        }
    }

    private fun refind() {
        if (!refinding.compareAndSet(false, true)) return
        scope.launch {
            try {
                Rx9State.update { it.copy(message = "Server stopped working, finding a new one…") }
                val list = ProxyFinder.findWorking(countryCode)
                if (list.isEmpty()) {
                    disconnect("All servers stopped working. Please connect again or pick another country.")
                } else {
                    pool?.replace(list)
                    Rx9State.update { it.copy(message = "Connected", serversFound = list.size) }
                }
            } finally {
                refinding.set(false)
            }
        }
    }

    /** Must be called while holding [lock]. */
    private fun startProxyTunnel(): Boolean {
        val b = bridge ?: return false
        val builder = Builder()
            .setSession("RX9 • ${Countries.nameOf(countryCode)}")
            .setMtu(MTU)
            .addAddress(TUN_IP4, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(FAKE_DNS)
        try {
            builder.addAddress("fc00::1", 128)
            builder.addRoute("::", 0)
        } catch (_: Exception) {
        }
        builder.setBlocking(false)
        if (!applyApps(builder)) return false
        builder.setConfigureIntent(openAppIntent())

        val fd = try { builder.establish() } catch (e: Exception) { null } ?: return false
        tun = fd

        val conf = File(cacheDir, "tproxy.yml")
        conf.writeText(
            """
            |misc:
            |  task-stack-size: 81920
            |  connect-timeout: 15000
            |  log-level: error
            |tunnel:
            |  mtu: $MTU
            |socks5:
            |  port: ${b.port}
            |  address: 127.0.0.1
            |  udp: 'udp'
            |mapdns:
            |  address: $FAKE_DNS
            |  port: 53
            |  network: 240.0.0.0
            |  netmask: 240.0.0.0
            |  cache-size: 10000
            |""".trimMargin()
        )

        val started = try {
            TProxyService.TProxyStartService(conf.absolutePath, fd.fd)
        } catch (e: Throwable) {
            false
        }
        if (!started) {
            closeTun()
            return false
        }
        return true
    }

    // ================================================================== common

    /** Per-app selection. Returns false if "selected apps" mode has no valid app. */
    private fun applyApps(builder: Builder): Boolean {
        val prefs = Prefs(this)
        if (prefs.appMode == Prefs.MODE_SELECTED) {
            var added = 0
            for (pkg in prefs.selectedApps) {
                if (pkg == packageName) continue
                try {
                    builder.addAllowedApplication(pkg)
                    added++
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
            return added > 0
        }
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
        }
        return true
    }

    private fun startStats() {
        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive) {
                try {
                    val c = sstp
                    if (secureMode) {
                        if (c != null) Rx9State.update { it.copy(bytes = c.rxBytes.get() + c.txBytes.get()) }
                    } else {
                        val st = TProxyService.TProxyGetStats()
                        if (st != null && st.size >= 4) Rx9State.update { it.copy(bytes = st[1] + st[3]) }
                    }
                } catch (_: Throwable) {
                }
                delay(1000)
            }
        }
    }

    private fun closeTun() {
        try { tun?.close() } catch (_: Exception) {}
        tun = null
    }

    /** Must be called while holding [lock]. */
    private fun stopTunnel() {
        if (!secureMode) {
            try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
        }
        closeTun()
    }

    private fun teardown() {
        generation.incrementAndGet()
        mainJob?.cancel()
        statsJob?.cancel()
        synchronized(lock) {
            val s = sstp
            sstp = null
            s?.close()
            stopTunnel()
        }
        bridge?.stop()
        bridge = null
        pool = null
    }

    private fun disconnect(error: String?) {
        teardown()
        Rx9State.state.value = if (error != null)
            UiState(phase = Phase.ERROR, message = error, countryCode = countryCode, secure = secureMode)
        else UiState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------ notification

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun actionIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code,
        Intent(this, Rx9VpnService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "RX9 connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rx9)
            .setContentTitle("RX9")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Disconnect", actionIntent(ACTION_DISCONNECT, 1))
            .addAction(0, "Next server", actionIntent(ACTION_NEXT, 2))
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }
}
