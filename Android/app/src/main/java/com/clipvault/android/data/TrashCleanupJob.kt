package com.clipvault.android.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.TimeUnit

/** Periodically retires items that have spent at least 30 days in Trash. */
class TrashCleanupJob : JobService() {
    companion object {
        private const val ID = 0x4356

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(JobInfo.Builder(ID, ComponentName(context, TrashCleanupJob::class.java))
                .setPersisted(true)
                .setPeriodic(TimeUnit.DAYS.toMillis(1))
                .build())
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            val result = runCatching { ClipStore.open(applicationContext).purgeExpiredTrash() }
            jobFinished(params, result.isFailure)
        }, "ClipVaultTrashCleanup").start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
