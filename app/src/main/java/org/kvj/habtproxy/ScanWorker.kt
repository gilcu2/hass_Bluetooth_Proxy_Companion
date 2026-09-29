package org.kvj.habtproxy

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Watchdog only: every 15 min, make sure ProxyService is running. The service does
 * the scanning; this covers the case where the system killed it and did not honour
 * START_STICKY.
 */
class ScanWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        ProxyService.start(applicationContext)
        return Result.success()
    }
}
