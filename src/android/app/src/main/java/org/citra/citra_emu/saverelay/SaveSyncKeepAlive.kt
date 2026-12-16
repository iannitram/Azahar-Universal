// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.R

/**
 * Counts the pushes in flight, free of Android types so it runs in JVM tests. [begin] reports the
 * 0 -> 1 transition and [awaitIdle] waits for the 1 -> 0 one.
 */
class KeepAliveCounter {
    private val lock = Any()
    private var count = 0

    /** Registers a push; true when it is the first, so the keep-alive must start. */
    fun begin(): Boolean = synchronized(lock) {
        count++
        count == 1
    }

    /** Unregisters a push, never below zero, waking [awaitIdle] when the last one ends. */
    fun end() {
        synchronized(lock) {
            if (count > 0) count--
            if (count == 0) lock.notifyAll()
        }
    }

    val busy: Int
        get() = synchronized(lock) { count }

    /**
     * Blocks until no push is in flight or [timeoutMs] passes; true when idle. A wait that is
     * interrupted returns false with the interrupt flag set again.
     */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (count > 0) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                try {
                    lock.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }
}

/** The one counter and the names the enqueue side and [KeepAliveWorker] share. */
object KeepAliveWork {
    val counter = KeepAliveCounter()
    const val UNIQUE_NAME = "save-sync-keep-alive"
    const val CEILING_MS = 9 * 60 * 1000L
}

/**
 * A [KeepAlive] backed by an expedited WorkManager job: it keeps the process alive while a push
 * runs. Expedited work may be enqueued from the background, where a foreground service may not.
 * The job starts on the 0 -> 1 transition; [KeepAliveWorker] ends itself once the counter is idle.
 */
class WorkKeepAlive : KeepAlive {
    override fun begin() {
        if (!KeepAliveWork.counter.begin()) return
        try {
            WorkManager.getInstance(CitraApplication.appContext).enqueueUniqueWork(
                KeepAliveWork.UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<KeepAliveWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
            )
        } catch (_: Exception) {
            // The enqueue failed; the push still runs as before.
        }
    }

    override fun end() {
        KeepAliveWork.counter.end()
    }
}

/**
 * Keeps the process alive for the duration of a push: it shows an ongoing notification while
 * [KeepAliveWork.counter] is busy, and ends once the last push is done or the
 * [KeepAliveWork.CEILING_MS] ceiling passes.
 */
class KeepAliveWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        KeepAliveWork.counter.awaitIdle(KeepAliveWork.CEILING_MS)
        return Result.success()
    }

    override fun getForegroundInfo(): ForegroundInfo {
        createChannel()
        return ForegroundInfo(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification_logo)
            .setContentTitle(Words.SAVING)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Save sync", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val NOTIFICATION_ID = 0x5A1E01
        private const val CHANNEL_ID = "save_sync"
    }
}
