// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.R

/**
 * A [KeepAlive] backed by a foreground service: it keeps the process alive while a push runs, so
 * Android does not kill it before the push ends. The service starts on the 0 -> 1 transition and
 * stops on the 1 -> 0 one.
 */
class ServiceKeepAlive : KeepAlive {
    private val lock = Any()
    private var count = 0

    override fun begin() {
        val start = synchronized(lock) {
            count++
            count == 1
        }
        if (!start) return
        try {
            val context = CitraApplication.appContext
            ContextCompat.startForegroundService(
                context,
                Intent(context, SaveSyncService::class.java)
            )
        } catch (_: Exception) {
            // Android refuses a foreground start from the background; the push still runs.
        }
    }

    override fun end() {
        val stop = synchronized(lock) {
            if (count > 0) count--
            count == 0
        }
        if (!stop) return
        try {
            val context = CitraApplication.appContext
            context.stopService(Intent(context, SaveSyncService::class.java))
        } catch (_: Exception) {
        }
    }
}

/**
 * The foreground service [ServiceKeepAlive] starts: it has no work of its own, it only keeps the
 * process alive for the duration of a push.
 */
class SaveSyncService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification_logo)
            .setContentTitle(Words.SAVING)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Save sync", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val NOTIFICATION_ID = 0x5A1E01
        private const val CHANNEL_ID = "save_sync"
    }
}
