package com.abdulrhman.timemachine

import android.app.job.JobParameters
import android.app.job.JobService
import com.abdulrhman.timemachine.storage.MarkerStore
import com.abdulrhman.timemachine.storage.RecordingStore

/**
 * Hourly housekeeping, scheduled from MainActivity with JobScheduler:
 * enforces the 24-hour rolling window, moves expired segments to trash
 * as compressed copies, permanently deletes trash older than 7 days,
 * and enforces the storage quotas.
 */
class CleanupJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                RecordingStore.applyRetention(this)
                // 0.1.3: drop markers older than the playable window
                // (24h + 7 days in trash); pins are never pruned.
                MarkerStore.prune(this)
            } catch (_: Exception) {
                // Next scheduled run retries.
            } finally {
                jobFinished(params, false)
            }
        }.start()
        return true // work continues on the background thread
    }

    override fun onStopJob(params: JobParameters?): Boolean = true // reschedule
}
