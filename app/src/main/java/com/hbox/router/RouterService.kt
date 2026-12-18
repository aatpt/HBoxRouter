package com.hbox.router

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
        const val ACTION_STOP = "com.hbox.router.STOP"
        private const val CHANNEL_ID = "hbox_router_channel"
        private const val NOTIF_ID = 6701

        // Live in-memory states: "stopped", "starting", "running"
        @Volatile
        var currentState: String = "stopped"

        @Volatile
        var onLogListener: ((String) -> Unit)? = null

        @Volatile
        var onStateListener: ((String) -> Unit)? = null

        private val logBuffer = mutableListOf<String>()

        fun appendLog(msg: String) {
            synchronized(logBuffer) {
                logBuffer.add(msg)
                if (logBuffer.size > 180) {
                    logBuffer.removeAt(0)
                }
            }
            onLogListener?.invoke(msg)
        }

        fun getLogsSnapshot(): String = synchronized(logBuffer) {
            logBuffer.joinToString("\n")
        }

        fun clearLogs() = synchronized(logBuffer) {
            logBuffer.clear()
        }

        fun startServiceCompat(ctx: Context, action: String) {
            val intent = Intent(ctx, RouterService::class.java).apply {
                this.action = action
            }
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    private fun setState(state: String) {
        currentState = state
        onStateListener?.invoke(state)
    }

    private fun updateNotif(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                watchdogJob?.cancel()
                watchdogJob = null
                scope.launch {
                    RootEngine.stopRouter { appendLog(it) }
                    setState("stopped")
                    releaseWakeLock()
                    ServiceCompat.stopForeground(this@RouterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_RESTART -> {
                startForeground(NOTIF_ID, buildNotification("جاري إعادة تشغيل الراوتر..."))
                acquireWakeLock()
                launchWatchdog(initialBootDelayMs = 0L, forceRestart = true)
            }

            ACTION_BOOT_START -> {
                startForeground(NOTIF_ID, buildNotification("تشغيل تلقائي بعد الإقلاع... بانتظار الـ LAN"))
                acquireWakeLock()
                launchWatchdog(initialBootDelayMs = 10_000L, forceRestart = false)
            }

            else -> {
                startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر HBox (LAN)..."))
                acquireWakeLock()
                launchWatchdog(initialBootDelayMs = 0L, forceRestart = false)
            }
        }
        return START_STICKY
    }

    /**
     * Self-healing 24/7 Watchdog:
     * 1. Waits cleanly for root + LAN IP (handles SIM router taking 60-90s after power cut!).
     * 2. Starts Hotspot + Xray + TTL 67 + iptables.
     * 3. Checks every 20s: if Hotspot drops, Xray crashes, LAN IP changes, or TTL resets -> auto-heals!
     */
    private fun launchWatchdog(initialBootDelayMs: Long, forceRestart: Boolean) {
        if (!forceRestart && watchdogJob?.isActive == true) {
            return
        }
        watchdogJob?.cancel()

        watchdogJob = scope.launch {
            setState("starting")
            if (initialBootDelayMs > 0) {
                appendLog("🚀 إقلاع تلقائي بدون شاشة — انتظار ${initialBootDelayMs / 1000} ثواني لاستقرار النظام والراوتر...")
                delay(initialBootDelayMs)
            }

            var session: ActiveSession? = null
            var retryCount = 0

            while (isActive) {
                if (session == null) {
                    setState("starting")
                    retryCount++
                    if (retryCount > 1) {
                        appendLog("🔄 محاولة تشغيل تلقائية رقم $retryCount (بانتظار الـ LAN / النظام)...")
                    }
                    updateNotif("بانتظار الـ LAN وتشغيل الشبكة (محاولة $retryCount)...")

                    val started = RootEngine.startRouter(this@RouterService) { appendLog(it) }
                    if (started != null) {
                        session = started
                        retryCount = 0
                        setState("running")
                        val ssid = Prefs.getSsid(this@RouterService)
                        updateNotif("يعمل 24/7 • $ssid • TTL ${started.ttl} • LAN ${started.lanIp}")
                    } else {
                        // Never give up! Retry every 10 seconds until SIM router gives LAN IP
                        delay(10_000L)
                        continue
                    }
                }

                // Healthy check every 20 seconds
                delay(20_000L)
                if (!isActive) break

                val cur = session ?: continue
                val lanNow = RootEngine.detectAndPrepareLan(
                    autoActivate = Prefs.getAutoLan(this@RouterService),
                    quiet = true
                ) { }

                // Check 1: Did LAN lose IP or change IP (SIM router rebooted)?
                if (lanNow.ip.isBlank()) {
                    appendLog("⚠ انقطع الـ LAN مؤقتاً (ربما إعادة تشغيل راوتر الشريحة) — بانتظار عودته...")
                    updateNotif("بانتظار عودة اتصال الـ LAN...")
                    session = null
                    continue
                }
                if (lanNow.ip != cur.lanIp) {
                    appendLog("🔄 تغيّر IP الـ LAN (${cur.lanIp} ← ${lanNow.ip}) — جاري إعادة التهيئة تلقائياً...")
                    session = null
                    continue
                }

                // Check 2: Is Wi-Fi Hotspot still up?
                if (!RootEngine.isHotspotAlive(cur.apIf)) {
                    appendLog("⚠ توقفت شبكة الواي فاي (${cur.apIf}) — جاري إعادة تشغيل البث تلقائياً...")
                    session = null
                    continue
                }

                // Check 3: Is Xray still alive (when in VLESS mode)?
                if (cur.mode == "vless" && !RootEngine.isXrayAlive()) {
                    appendLog("⚠ توقفت نواة VLESS — جاري إعادة تشغيلها تلقائياً...")
                    session = null
                    continue
                }

                // Check 4: Keep TTL locked at 67
                if (RootEngine.getCurrentTtl() != cur.ttl) {
                    RootEngine.applyTtl(cur.ttl) { appendLog(it) }
                }
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::KeepAlive247")
            wakeLock?.acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "HBoxRouter LAN Service",
                NotificationManager.IMPORTANCE_LOW
            )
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
            .setContentTitle("H-Box Router LAN 24/7")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_router)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        setState("stopped")
        releaseWakeLock()
        super.onDestroy()
    }
}
