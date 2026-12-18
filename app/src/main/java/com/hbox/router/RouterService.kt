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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RouterService : Service() {

    companion object {
        const val ACTION_START = "com.hbox.router.START"
        const val ACTION_STOP = "com.hbox.router.STOP"
        private const val CHANNEL_ID = "hbox_router_channel"
        private const val NOTIF_ID = 6701

        @Volatile
        var onLogListener: ((String) -> Unit)? = null

        @Volatile
        var onStateListener: ((Boolean) -> Unit)? = null

        private val logBuffer = mutableListOf<String>()

        fun appendLog(msg: String) {
            synchronized(logBuffer) {
                logBuffer.add(msg)
                if (logBuffer.size > 150) {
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                scope.launch {
                    RootEngine.stopRouter { appendLog(it) }
                    Prefs.setRunning(this@RouterService, false)
                    onStateListener?.invoke(false)
                    releaseWakeLock()
                    ServiceCompat.stopForeground(this@RouterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            else -> {
                startForeground(NOTIF_ID, buildNotification("جاري تشغيل راوتر HBox (LAN)..."))
                acquireWakeLock()
                scope.launch {
                    val ok = RootEngine.startRouter(this@RouterService) { appendLog(it) }
                    Prefs.setRunning(this@RouterService, ok)
                    onStateListener?.invoke(ok)
                    if (ok) {
                        val ssid = Prefs.getSsid(this@RouterService)
                        val ttl = Prefs.getTtl(this@RouterService)
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIF_ID, buildNotification("يعمل 24/7 • $ssid • TTL $ttl"))
                    } else {
                        releaseWakeLock()
                        ServiceCompat.stopForeground(this@RouterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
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
            .setContentTitle("H-Box Router LAN")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_router)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }
}
