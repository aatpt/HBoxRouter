package com.hbox.router

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isBootEvent = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED

        if (!isBootEvent) return
        if (!Prefs.getAutoBoot(context)) return
        if (RouterService.currentState != "stopped") return

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::BootWake")
        try {
            wl?.acquire(30_000L)
            Thread { RootEngine.recordBootTrace("BootReceiver:$action") }.start()
            RouterService.startServiceCompat(context, RouterService.ACTION_BOOT_START)
        } catch (_: Exception) {
            try {
                val launch = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra("autostart", true)
                }
                context.startActivity(launch)
            } catch (_: Exception) {
            }
        } finally {
            try {
                if (wl?.isHeld == true) wl.release()
            } catch (_: Exception) {
            }
        }
    }
}
