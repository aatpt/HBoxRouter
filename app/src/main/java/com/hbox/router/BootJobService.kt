package com.hbox.router

import android.app.job.JobParameters
import android.app.job.JobService

class BootJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (Prefs.getAutoBoot(this) && RouterService.currentState == "stopped" && !RouterService.userStoppedManually) {
            Thread {
                RootEngine.recordBootTrace("BootJobService(Periodic)")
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
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
