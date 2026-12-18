package com.hbox.router

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isBootEvent = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED

        if (!isBootEvent) return

        // Avoid running twice if both LOCKED_BOOT_COMPLETED and BOOT_COMPLETED arrive
        if (RouterService.currentState != "stopped") return

        val autoBoot = try {
            Prefs.getAutoBoot(context)
        } catch (_: Exception) {
            // Device-encrypted storage during LOCKED_BOOT_COMPLETED -> wait for BOOT_COMPLETED
            return
        }
        if (!autoBoot) return

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::BootWake")
        try {
            wl?.acquire(30_000L)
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
