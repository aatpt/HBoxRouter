package com.hbox.router

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class AutoStartAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Prefs.getAutoBoot(this) && RouterService.currentState == "stopped" && !RouterService.userStoppedManually) {
            Thread { RootEngine.recordBootTrace("AccessibilityService") }.start()
            try {
                RouterService.startServiceCompat(this, RouterService.ACTION_BOOT_START)
            } catch (_: Exception) {
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }
}
