// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.content.Context
import org.citra.citra_emu.R
import org.citra.citra_emu.ui.main.MainActivity
import org.saverelay.GameFilesDownload
import org.saverelay.GameFilesProgressSink
import org.saverelay.GameFilesWorkerHost
import org.saverelay.SaveRelay
import org.saverelay.SaveRelayGameFilesEngine

/**
 * The `saveRelay`-flavor implementation of [GameLibraryClient] (#733 / X25).
 * Delegates all game-files calls to the shared [SaveRelay] instance ([SaveRelayLink.shared]) and
 * schedules background transfers through [GameFilesDownload] (`GameFilesDownloadJob` on Android 14+
 * or `GameFilesDownloadService` on Android 13-).
 */
class SaveRelayGameLibrary(context: Context) : GameLibraryClient {
    private val appContext: Context = context.applicationContext
    private fun relay(): SaveRelay = SaveRelayLink.shared(appContext)

    override val isAvailable: Boolean = true

    override fun gameFilesList(): String = relay().gameFilesList()

    override fun gameFilesPlan(appId: String, destDir: String, stateDir: String): String =
        relay().gameFilesPlan(appId, destDir, stateDir)

    override fun gameFilesInstalled(appId: String, destDir: String, stateDir: String): String =
        relay().gameFilesInstalled(appId, destDir, stateDir)

    override fun gameFilesDownload(appId: String, destDir: String, stateDir: String): String =
        relay().gameFilesDownload(appId, destDir, stateDir)

    override fun gameFilesProgress(): String = relay().gameFilesProgress()

    override fun gameFilesCancel(): String = relay().gameFilesCancel()

    override fun gameFilesCleanup(stateDir: String): String = relay().gameFilesCleanup(stateDir)

    override fun startDownloadJob(
        appId: String,
        destDir: String,
        stateDir: String,
        onProgress: (GameInstallProgress) -> Unit,
        onFinish: (fail: String?, interrupted: Boolean) -> Unit
    ): Boolean {
        val engine = SaveRelayGameFilesEngine(relay(), appId, destDir, stateDir)
        val sink = object : GameFilesProgressSink {
            override fun onProgress(done: Long, total: Long) {
                onProgress(
                    GameInstallProgress(
                        appId = appId,
                        state = GameLibraryController.STATE_RUNNING,
                        filesDone = 0L,
                        filesTotal = 0L,
                        bytesDone = done,
                        bytesTotal = total
                    )
                )
            }

            override fun onFinish(fail: String?, interrupted: Boolean) {
                onFinish(fail, interrupted)
            }
        }
        val host = object : GameFilesWorkerHost {
            override val notificationTitle: String =
                appContext.getString(R.string.game_library_notification_title)
            override val notificationText: String =
                appContext.getString(R.string.game_library_notification_text)
            override val notificationIcon: String =
                appContext.resources.getResourceEntryName(R.drawable.ic_stat_notification_logo)
            override val tapScreen: String = MainActivity::class.java.name
            override val pauseMessage: String =
                appContext.getString(R.string.game_library_notification_paused)

            override fun sink(): GameFilesProgressSink = sink
        }
        return try {
            GameFilesDownload.install(appContext, engine, host)
            GameFilesDownload.start(appContext)
            true
        } catch (_: Exception) {
            false
        }
    }
}
