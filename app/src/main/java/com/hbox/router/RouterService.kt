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
        const val ACTION_STOP = "com.hbox.router.STOP"
        private const val CHANNEL_ID = "hbox_router_channel"
        private const val NOTIF_ID = 6701

        @Volatile var currentState: String = "stopped"
        @Volatile var userStoppedManually: Boolean = false
        @Volatile var activeSession: ActiveSession? = null

        @Volatile var onLogListener: ((String) -> Unit)? = null
        @Volatile var onStateListener: ((String) -> Unit)? = null

        private val logBuffer = mutableListOf<String>()

        fun appendLog(msg: String) {
            synchronized(logBuffer) {
                logBuffer.add(msg)
                if (logBuffer.size > 200) logBuffer.removeAt(0)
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
            ACTION_STOP -> {
                userStoppedManually = true
                watchdogJob?.cancel()
                watchdogJob = null
                activeSession = null
                scope.launch {
                    RootEngine.stopRouter { appendLog(it) }
                    setState("stopped")
                    releaseLocks()
                    ServiceCompat.stopForeground(this@RouterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    // Keep service alive lightly or stop cleanly
                    stopSelf()
                }
            }

            ACTION_HOT_RELOAD -> {
                val cur = activeSession
                if (cur != null && currentState == "running" && RootEngine.isHotspotAlive(cur.apIf)) {
                    scope.launch {
                        appendLog("⚡ تبديل فوري للنواة والسيرفر بدون قطع الواي فاي عن T6G...")
                        val reloaded = RootEngine.activateVpnStack(
                            this@RouterService, cur.lanIf, cur.lanIp, cur.apIf, cur.apIp, cur.actualBand
                        ) { appendLog(it) }
                        if (reloaded != null) {
                            activeSession = reloaded
                            updateNotif("يعمل 24/7 • ${Prefs.getSsid(this@RouterService)} (${reloaded.actualBand})")
                        }
                    }
                } else {
                    userStoppedManually = false
                    startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر PRO MAX..."))
                    acquireLocks()
                    launchWatchdog(initialBootDelayMs = 0L, forceRestart = true)
                }
            }

            ACTION_RESTART -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("جاري إعادة تشغيل الراوتر..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 0L, forceRestart = true)
            }

            ACTION_BOOT_START -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("تشغيل تلقائي بدون شاشة..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 6_000L, forceRestart = false)
            }

            else -> {
                userStoppedManually = false
                startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر PRO MAX..."))
                acquireLocks()
                launchWatchdog(initialBootDelayMs = 0L, forceRestart = false)
            }
        }
        return START_STICKY
    }

    /**
     * PRO MAX Zero-Drop Watchdog:
     * - Requires 3 consecutive failures before tearing down Wi-Fi (eliminates false T6G drops!).
     * - Surgical recovery: if only Xray or tun2socks dies, restarts ONLY the VPN stack while keeping Wi-Fi 100% UP!
     * - Periodically clears RAM cache every 6 hours to keep 24/7 uptime rock-solid.
     */
    private fun launchWatchdog(initialBootDelayMs: Long, forceRestart: Boolean) {
        if (!forceRestart && watchdogJob?.isActive == true) return
        watchdogJob?.cancel()

        watchdogJob = scope.launch {
            setState("starting")
            if (initialBootDelayMs > 0) {
                appendLog("🚀 إقلاع ذاتي PRO MAX — انتظار ${initialBootDelayMs / 1000} ثواني لاستقرار النظام...")
                delay(initialBootDelayMs)
            }

            var session: ActiveSession? = null
            var retryCount = 0
            var lanFailStrikes = 0
            var apFailStrikes = 0
            var vpnFailStrikes = 0
            var ticks = 0

            while (isActive) {
                if (session == null) {
                    activeSession = null
                    setState("starting")
                    retryCount++
                    if (retryCount > 1) {
                        appendLog("🔄 محاولة تشغيل تلقائية رقم $retryCount (بانتظار الـ LAN)...")
                    }
                    updateNotif("بانتظار الـ LAN (محاولة $retryCount)...")

                    val started = RootEngine.startRouter(this@RouterService) { appendLog(it) }
                    if (started != null) {
                        session = started
                        activeSession = started
                        retryCount = 0
                        lanFailStrikes = 0
                        apFailStrikes = 0
                        vpnFailStrikes = 0
                        setState("running")
                        updateNotif("يعمل 24/7 • ${Prefs.getSsid(this@RouterService)} (${started.actualBand}) • http://hbox.local")
                    } else {
                        delay(10_000L)
                        continue
                    }
                }

                delay(25_000L)
                if (!isActive) break
                ticks++

                val cur = session ?: continue

                // 1. Check LAN (3-strike tolerance so a single momentary blip never drops T6G!)
                val lanNow = RootEngine.detectAndPrepareLan(
                    autoActivate = Prefs.getAutoLan(this@RouterService),
                    quiet = true
                ) { }
                if (lanNow.ip.isBlank()) {
                    lanFailStrikes++
                    if (lanFailStrikes >= 3) {
                        appendLog("⚠ انقطع كيبل الـ LAN لفترة مستمرة — بانتظار عودة راوتر الشريحة...")
                        session = null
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

                // 2. Check Wi-Fi Hotspot (2-strike tolerance)
                if (!RootEngine.isHotspotAlive(cur.apIf)) {
                    apFailStrikes++
                    if (apFailStrikes >= 2) {
                        appendLog("⚠ توقفت شبكة الواي فاي (${cur.apIf}) — إعادة تشغيل البث تلقائياً...")
                        session = null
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
                        appendLog("🩹 إعادة إنعاش النواة جراحياً بدون فصل الواي فاي عن T6G...")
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

                // 4. Keep TTL locked at 67 silently
                if (RootEngine.getCurrentTtl() != cur.ttl) {
                    RootEngine.applyTtl(cur.ttl) { appendLog(it) }
                }

                // 5. Periodic gentle RAM cache clean every ~6 hours (864 ticks * 25s)
                if (ticks % 864 == 0) {
                    RootEngine.clearSystemRam { }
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
            val ch = NotificationChannel(CHANNEL_ID, "HBoxRouter PRO MAX", NotificationManager.IMPORTANCE_LOW)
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
            .setContentTitle("H-Box Router PRO MAX")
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
