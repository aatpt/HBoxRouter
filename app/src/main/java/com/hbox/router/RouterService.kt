package com.hbox.router

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class RouterService : Service() {

    companion object {
        const val ACTION_START = "com.hbox.router.START"
        const val ACTION_BOOT_START = "com.hbox.router.BOOT_START"
        const val ACTION_RESTART = "com.hbox.router.RESTART"
        const val ACTION_HOT_RELOAD = "com.hbox.router.HOT_RELOAD"
        const val ACTION_STOP_VPN_ONLY = "com.hbox.router.STOP_VPN_ONLY"
        const val ACTION_STOP = "com.hbox.router.STOP"
        private const val CHANNEL_ID = "hbox_router_channel"
        private const val NOTIF_ID = 6701

        // "stopped" | "starting" | "standby" (Wi-Fi & Web Admin UP, VPN OFF) | "running"
        @Volatile var currentState: String = "stopped"
        @Volatile var userStoppedManually: Boolean = false
        @Volatile var activeSession: ActiveSession? = null

        @Volatile var standbyApIf: String = ""
        @Volatile var standbyApIp: String = "192.168.43.1"
        @Volatile var standbyBand: String = ""
        @Volatile var standbyLanIf: String = "eth0"

        @Volatile var onLogListener: ((String) -> Unit)? = null
        @Volatile var onStateListener: ((String) -> Unit)? = null

        private val logBuffer = mutableListOf<String>()

        fun appendLog(msg: String) {
            synchronized(logBuffer) {
                logBuffer.add(msg)
                if (logBuffer.size > 250) logBuffer.removeAt(0)
            }
            onLogListener?.invoke(msg)
        }

        fun getLogsSnapshot(): String = synchronized(logBuffer) { logBuffer.joinToString("\n") }
        fun clearLogs() = synchronized(logBuffer) { logBuffer.clear() }

        fun startServiceCompat(ctx: Context, action: String) {
            val intent = Intent(ctx, RouterService::class.java).apply { this.action = action }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webServer: WebAdminServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        webServer = WebAdminServer(applicationContext).also { it.start() }
    }

    private fun setState(state: String) {
        currentState = state
        onStateListener?.invoke(state)
    }

    private fun updateNotif(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        webServer?.start()

        when (action) {
            ACTION_STOP_VPN_ONLY -> {
                // Stop VPN ONLY — KEEP 5GHz Wi-Fi Hotspot & Web Admin (port 8080) 100% ALIVE!
                userStoppedManually = true
                watchdogJob?.cancel()
                watchdogJob = null
                val cur = activeSession
                if (cur != null) {
                    standbyApIf = cur.apIf
                    standbyApIp = cur.apIp
                    standbyBand = cur.actualBand
                    standbyLanIf = cur.lanIf
                }
                activeSession = null
                startForeground(NOTIF_ID, buildNotification("الواي فاي واللوحة شغالتان • الـ VPN متوقف"))
                acquireLocks()
                scope.launch {
                    val apIf = standbyApIf.ifBlank { "wlan0" }
                    val apIp = standbyApIp.ifBlank { "192.168.43.1" }
                    RootEngine.stopVpnOnly(this@RouterService, apIf, apIp, standbyLanIf) { appendLog(it) }
                    setState("standby")
                    updateNotif("وضع الاستعداد (Wi-Fi + لوحة المتصفح 8080 شغالتان)")
                }
            }

            ACTION_STOP -> {
                userStoppedManually = true
                watchdogJob?.cancel()
                watchdogJob = null
                activeSession = null
                standbyApIf = ""
                standbyBand = ""
                scope.launch {
                    RootEngine.stopRouter { appendLog(it) }
                    setState("stopped")
                    releaseLocks()
                    ServiceCompat.stopForeground(this@RouterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_HOT_RELOAD -> {
                val cur = activeSession
                val apIfNow = cur?.apIf?.ifBlank { standbyApIf } ?: standbyApIf
                val apIpNow = cur?.apIp?.ifBlank { standbyApIp } ?: standbyApIp
                val bandNow = cur?.actualBand?.ifBlank { standbyBand } ?: standbyBand
                if (apIfNow.isNotBlank() && RootEngine.isHotspotAlive(apIfNow)) {
                    userStoppedManually = false
                    startForeground(NOTIF_ID, buildNotification("تحديث فوري للنواة بدون قطع Wi-Fi..."))
                    acquireLocks()
                    scope.launch {
                        appendLog("⚡ تبديل/تحديث فوري للنواة بدون قطع الواي فاي ولوحة المتصفح...")
                        val lan = RootEngine.detectAndPrepareLan(Prefs.getAutoLan(this@RouterService), quiet = false) { appendLog(it) }
                        if (lan.ip.isBlank()) {
                            appendLog("⏳ الـ LAN غير جاهز بعد — تشغيل المراقب مع إبقاء الواي فاي شغال...")
                            launchWatchdog(initialBootDelayMs = 0L, forceRestartHotspot = false)
                            return@launch
                        }
                        val reloaded = RootEngine.activateVpnStack(
                            this@RouterService, lan.iface, lan.ip, apIfNow, apIpNow, bandNow
                        ) { appendLog(it) }
                        if (reloaded != null) {
                            activeSession = reloaded
                            standbyApIf = reloaded.apIf
                            standbyApIp = reloaded.apIp
                            standbyBand = reloaded.actualBand
                            standbyLanIf = reloaded.lanIf
                            setState("running")
                            updateNotif("يعمل 24/7 • ${Prefs.getSsid(this@RouterService)} (${reloaded.actualBand})")
                            if (watchdogJob?.isActive != true) {
                                launchWatchdog(initialBootDelayMs = 0L, forceRestartHotspot = false)
                            }
                        }
                    }
                } else {
                    userStoppedManually = false
                    startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر PRO MAX v4..."))
                    acquireLocks()
                    launchWatchdog(initialBootDelayMs = 0L, forceRestartHotspot = true)
                }
            }

            ACTION_RESTART -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("جاري إعادة تشغيل الراوتر والبث 5GHz..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 0L, forceRestartHotspot = true)
            }

            ACTION_BOOT_START -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("إقلاع ذاتي PRO MAX v4 بدون شاشة..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 4_000L, forceRestartHotspot = false)
            }

            else -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر PRO MAX v4..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 0L, forceRestartHotspot = false)
            }
        }
        return START_STICKY
    }

    /**
     * PRO MAX v4 Hotspot-First Zero-Drop Watchdog:
     * 1) Immediately starts 5GHz Hotspot + Web Admin firewall EVEN BEFORE SIM Router/LAN finishes booting!
     *    -> You can ALWAYS reach http://hbox.local or http://192.168.43.1:8080 right after power-on!
     * 2) As soon as LAN (eth0) gets an IP, attaches Xray + UDP Game Tunnel WITHOUT dropping Wi-Fi!
     * 3) Surgical healing: if Xray or tun2socks stops, restarts ONLY the VPN stack while keeping Wi-Fi 100% UP!
     */
    private fun launchWatchdog(initialBootDelayMs: Long, forceRestartHotspot: Boolean) {
        if (!forceRestartHotspot && watchdogJob?.isActive == true && currentState == "running") return
        watchdogJob?.cancel()

        watchdogJob = scope.launch {
            setState("starting")
            if (initialBootDelayMs > 0) {
                appendLog("🚀 إقلاع ذاتي PRO MAX v4 — تهيئة النظام بدون شاشة...")
                delay(initialBootDelayMs)
            }

            if (!RootEngine.hasRoot()) {
                appendLog("❌ صلاحية الروت (SU) غير متوفرة!")
                setState("stopped")
                return@launch
            }

            // Ensure 7-layer Auto-Boot & TTL 67 are applied right away
            RootEngine.installAutoStartPersistence(this@RouterService, Prefs.getAutoBoot(this@RouterService)) { appendLog(it) }
            RootEngine.applyTtl(Prefs.getTtl(this@RouterService)) { appendLog(it) }

            var session: ActiveSession? = activeSession
            var hsIf = if (!forceRestartHotspot && standbyApIf.isNotBlank() && RootEngine.isHotspotAlive(standbyApIf)) standbyApIf else ""
            var hsIp = standbyApIp.ifBlank { "192.168.43.1" }
            var hsBand = standbyBand

            var lanFailStrikes = 0
            var apFailStrikes = 0
            var vpnFailStrikes = 0
            var waitLanAttempts = 0
            var ticks = 0

            while (isActive) {
                // Step A: Guarantee 5GHz Wi-Fi Hotspot + Web Admin Panel are UP FIRST!
                if (hsIf.isBlank() || !RootEngine.isHotspotAlive(hsIf)) {
                    setState("starting")
                    val hs = RootEngine.startHotspot(
                        ssid = Prefs.getSsid(this@RouterService),
                        password = Prefs.getPassword(this@RouterService),
                        band = Prefs.getWifiBand(this@RouterService),
                        channel = Prefs.getWifiChannel(this@RouterService),
                        hidden = Prefs.getWifiHidden(this@RouterService),
                        log = { appendLog(it) }
                    )
                    if (hs.apIf.isNotBlank()) {
                        hsIf = hs.apIf
                        hsIp = hs.apIp
                        hsBand = hs.actualBand
                        standbyApIf = hsIf
                        standbyApIp = hsIp
                        standbyBand = hsBand
                        RootEngine.ensureAdminAccessFirewall(hsIf, hsIp, standbyLanIf)
                        RootEngine.applyBlockedDevicesRules(this@RouterService, hsIf)
                        appendLog("🌐 لوحة المتصفح جاهزة فوراً: http://hbox.local أو http://$hsIp:${RootEngine.WEB_PORT}")
                    } else {
                        delay(8_000L)
                        continue
                    }
                }

                // Step B: If VPN session is not active yet, check LAN and activate VPN WITHOUT dropping Hotspot!
                if (session == null) {
                    val lan = RootEngine.detectAndPrepareLan(
                        autoActivate = Prefs.getAutoLan(this@RouterService),
                        quiet = (waitLanAttempts > 0 && waitLanAttempts % 4 != 0)
                    ) { appendLog(it) }

                    if (lan.ip.isBlank()) {
                        waitLanAttempts++
                        updateNotif("البث 5GHz شغّال • بانتظار الـ LAN ($waitLanAttempts)...")
                        delay(6_000L)
                        continue
                    }

                    waitLanAttempts = 0
                    standbyLanIf = lan.iface
                    val activated = RootEngine.activateVpnStack(
                        this@RouterService, lan.iface, lan.ip, hsIf, hsIp, hsBand
                    ) { appendLog(it) }

                    if (activated != null) {
                        session = activated
                        activeSession = activated
                        lanFailStrikes = 0
                        apFailStrikes = 0
                        vpnFailStrikes = 0
                        setState("running")
                        updateNotif("يعمل 24/7 • ${Prefs.getSsid(this@RouterService)} (${activated.actualBand}) • http://hbox.local")
                    } else {
                        RootEngine.ensureAdminAccessFirewall(hsIf, hsIp, lan.iface)
                        delay(8_000L)
                        continue
                    }
                }

                // Step C: Steady-state 24/7 monitoring (every 25s)
                delay(25_000L)
                if (!isActive) break
                ticks++

                val cur = activeSession ?: session ?: continue

                // 1. Check LAN (3-strike tolerance)
                val lanNow = RootEngine.detectAndPrepareLan(
                    autoActivate = Prefs.getAutoLan(this@RouterService),
                    quiet = true
                ) {}
                if (lanNow.ip.isBlank()) {
                    lanFailStrikes++
                    if (lanFailStrikes >= 3) {
                        appendLog("⚠ انقطع كيبل الـ LAN — إبقاء الواي فاي واللوحة شغالين بانتظار عودة راوتر الشريحة...")
                        session = null
                        activeSession = null
                        RootEngine.ensureAdminAccessFirewall(hsIf, hsIp, standbyLanIf)
                        continue
                    }
                } else {
                    lanFailStrikes = 0
                    if (lanNow.ip != cur.lanIp) {
                        appendLog("🔄 تغيّر IP الـ LAN (${cur.lanIp} ← ${lanNow.ip}) — تحديث النواة بدون قطع الواي فاي...")
                        val reloaded = RootEngine.activateVpnStack(
                            this@RouterService, cur.lanIf, lanNow.ip, cur.apIf, cur.apIp, cur.actualBand
                        ) { appendLog(it) }
                        if (reloaded != null) {
                            session = reloaded
                            activeSession = reloaded
                        }
                        continue
                    }
                }

                // 2. Check Hotspot (2-strike tolerance)
                if (!RootEngine.isHotspotAlive(cur.apIf)) {
                    apFailStrikes++
                    if (apFailStrikes >= 2) {
                        appendLog("⚠ توقفت شبكة البث (${cur.apIf}) — إعادة تشغيل البث تلقائياً...")
                        hsIf = ""
                        session = null
                        activeSession = null
                        continue
                    }
                } else {
                    apFailStrikes = 0
                }

                // 3. Surgical Check for Xray & Game UDP (NEVER drops Wi-Fi!)
                val xrayDown = cur.mode == "vless" && !RootEngine.isXrayAlive()
                val tunDown = cur.udpMethod == "tun2socks" && !RootEngine.isTun2SocksAlive()
                if (xrayDown || tunDown) {
                    vpnFailStrikes++
                    if (vpnFailStrikes >= 2) {
                        appendLog("🩹 إعادة إنعاش النواة جراحياً بدون فصل الواي فاي ولوحة المتصفح...")
                        val healed = RootEngine.activateVpnStack(
                            this@RouterService, cur.lanIf, cur.lanIp, cur.apIf, cur.apIp, cur.actualBand
                        ) { appendLog(it) }
                        if (healed != null) {
                            session = healed
                            activeSession = healed
                            vpnFailStrikes = 0
                        }
                    }
                } else {
                    vpnFailStrikes = 0
                }

                // 4. Keep TTL locked silently
                if (RootEngine.getCurrentTtl() != cur.ttl) {
                    RootEngine.applyTtl(cur.ttl) { appendLog(it) }
                }

                // 5. Periodic gentle RAM cache clean every ~6 hours
                if (ticks % 864 == 0) {
                    RootEngine.clearSystemRam {}
                }
            }
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::ProMaxKeepAlive")
            wakeLock?.acquire()
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "HBoxRouter::ProMaxWifiLock")
            wifiLock?.setReferenceCounted(false)
            wifiLock?.acquire()
        }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "HBoxRouter PRO MAX v4", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, openIntent, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("H-Box Router PRO MAX v4")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_router)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        webServer?.stop()
        activeSession = null
        setState("stopped")
        releaseLocks()
        super.onDestroy()
    }
}
