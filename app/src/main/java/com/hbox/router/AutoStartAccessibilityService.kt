package com.hbox.router

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

class AutoStartAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        triggerCheck("AccessibilityConnected")
        Handler(Looper.getMainLooper()).postDelayed({
            triggerCheck("AccessibilityRetry6s")
        }, 6_000L)
    }

    private fun triggerCheck(tag: String) {
        if (Prefs.getAutoBoot(this) && RouterService.currentState == "stopped" && !RouterService.userStoppedManually) {
            Thread {
                RootEngine.recordBootTrace(tag)
                try {
                    RouterService.startServiceCompat(this, RouterService.ACTION_BOOT_START)
                } catch (_: Exception) {
                    val pkg = packageName
                    RootEngine.su(
                        "am start-foreground-service --user 0 -n $pkg/$pkg.RouterService -a ${RouterService.ACTION_BOOT_START} >/dev/null 2>&1",
                        6
                    )
                }
            }.start()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
