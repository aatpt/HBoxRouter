package com.hbox.router

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isBootEvent = action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_USER_UNLOCKED ||
            action == Intent.ACTION_USER_PRESENT ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_REBOOT ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED

        if (!isBootEvent) return
        if (!Prefs.getAutoBoot(context)) return
        if (RouterService.userStoppedManually) return
        if (RouterService.currentState != "stopped") return

        val pending = goAsync()
        Thread {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HBoxRouter::BootWake")
            try {
                wl?.acquire(45_000L)
                RootEngine.recordBootTrace("BootReceiver:$action")
                try {
                    RouterService.startServiceCompat(context, RouterService.ACTION_BOOT_START)
                } catch (_: Exception) {
                    val pkg = context.packageName
                    RootEngine.su(
                        "am start-foreground-service --user 0 -n $pkg/$pkg.RouterService -a ${RouterService.ACTION_BOOT_START} >/dev/null 2>&1 || " +
                            "am startservice --user 0 -n $pkg/$pkg.RouterService -a ${RouterService.ACTION_BOOT_START} >/dev/null 2>&1 || " +
                            "am start --user 0 -n $pkg/$pkg.MainActivity >/dev/null 2>&1",
                        8
                    )
                }
            } finally {
                try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                try { pending.finish() } catch (_: Exception) {}
            }
        }.start()
    }
}
