package com.hbox.router

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class RouterService : Service() {

    companion object {
        const val ACTION_START = "com.hbox.router.START"
        const val ACTION_STOP = "com.hbox.router.STOP"
        const val CHANNEL_ID = "hbox_router_channel"
        const val NOTIF_ID = 6701

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var lastLog: String = "جاهز للتشغيل"

        var onLogUpdated: ((String, Boolean) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRouter()
                return START_NOT_STICKY
            }
            else -> {
                startInForeground("جاري تشغيل راوتر التي في بوكس...")
                acquireWakeLock()
                startRouterPipeline(intent?.getBooleanExtra("from_boot", false) == true)
                return START_STICKY
            }
        }
    }

    private fun startRouterPipeline(fromBoot: Boolean) {
        scope.launch {
            val prefs = Prefs(applicationContext)
            val logs = StringBuilder()

            fun push(line: String, running: Boolean = true) {
                logs.appendLine(line)
                lastLog = logs.toString().trim()
                onLogUpdated?.invoke(lastLog, running)
            }

            if (fromBoot) {
                push("⏳ إقلاع تلقائي: انتظار استقرار الشبكة والـ USB (10 ثوانٍ)...")
                delay(10_000)
            }

            if (!RootEngine.hasRoot()) {
                isRunning = false
                push("✗ خطأ: التطبيق لم يحصل على صلاحية الروت (Root)!", false)
                stopSelf()
                return@launch
            }

            push(RootEngine.applyTtl(prefs.ttlValue))

            var wanIface = "eth0"
            if (prefs.autoUsbPull) {
                val (detected, usbLog) = RootEngine.pullUsbInternet()
                push(usbLog)
                if (detected != null) wanIface = detected
            }

            val (apIface, apLog) = RootEngine.startHotspot(prefs.hotspotSsid, prefs.hotspotPass)
            push(apLog)

            push(RootEngine.setupNatForwarding(wanIface, apIface))

            when (prefs.vpnMode) {
                "xray" -> {
                    if (prefs.vlessUri.isNotBlank()) {
                        val vpnLog = RootEngine.startXrayTransparent(applicationContext, prefs.vlessUri, apIface)
                        push(vpnLog)
                    } else {
                        push("⚠ وضع VLESS مفعل لكن لم يتم إدخال رابط vless:// أو ملف .hbox (البث يعمل بالنت المباشر)")
                    }
                }
                "tun0" -> {
                    push(RootEngine.shareExternalTun0(apIface))
                }
                else -> {
                    push("ℹ البث المباشر بدون VPN داخلي (TTL + USB + Hotspot)")
                }
            }

            isRunning = true
            push("✅ الراوتر يعمل الآن 24/7 — الشبكة: ${prefs.hotspotSsid} | TTL: ${prefs.ttlValue}", true)
            updateNotification("شغّال 24/7 | ${prefs.hotspotSsid} | TTL ${prefs.ttlValue}")
        }
    }

    private fun stopRouter() {
        scope.launch {
            RootEngine.stopXrayAndRules()
            RootEngine.stopHotspot()
            isRunning = false
            lastLog = "⏹ تم إيقاف الراوتر والبث والـ VPN بنجاح."
            onLogUpdated?.invoke(lastLog, false)
            releaseWakeLock()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::WakeLock")
            wakeLock?.setReferenceCounted(false)
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "H-Box Router 24/7",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("H-Box Router")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun startInForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
