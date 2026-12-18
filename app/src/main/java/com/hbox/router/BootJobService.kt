package com.hbox.router

import android.app.job.JobParameters
import android.app.job.JobService

class BootJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (Prefs.getAutoBoot(this) && RouterService.currentState == "stopped" && !RouterService.userStoppedManually) {
            Thread { RootEngine.recordBootTrace("BootJobService") }.start()
            try {
                RouterService.startServiceCompat(this, RouterService.ACTION_BOOT_START)
            } catch (_: Exception) {
            }
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
