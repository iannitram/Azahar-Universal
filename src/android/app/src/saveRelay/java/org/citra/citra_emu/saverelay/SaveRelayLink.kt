// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4). Compiled only when the build links save-relay
// (docs/save-relay.md); SaveSync finds it by name, so builds without save-relay stay as upstream.

package org.citra.citra_emu.saverelay

import android.content.Context
import org.citra.citra_emu.utils.Log
import org.saverelay.FileCredentialStore
import org.saverelay.SaveRelay

/**
 * The one place that calls save-relay's Kotlin wrapper (`org.saverelay`). It keeps one
 * [SaveRelay] for the process, as the wrapper asks, with an HTTP host that sends any method
 * ([OkHttpRelayHost]) and save-relay's credential file in the app's private files folder
 * ([SaveSyncPaths]); the sign-in screen (#5) reaches the same instance through [shared].
 */
class SaveRelayLink(context: Context) : RelayClient {
    private val appContext: Context = context.applicationContext

    private fun relay(): SaveRelay = shared(appContext)

    override fun pull(manifestJson: String, savesDir: String, resolve: String?): String =
        relay().pull(manifestJson, savesDir, resolve)

    override fun push(manifestJson: String, savesDir: String, resolve: String?): String =
        relay().push(manifestJson, savesDir, resolve)

    override fun checkpoint(manifestJson: String, savesDir: String, resolve: String?): String =
        relay().checkpoint(manifestJson, savesDir, resolve)

    override fun status(manifestJson: String, savesDir: String): String =
        relay().status(manifestJson, savesDir)

    override fun resolveConflict(reportJson: String?): String = relay().resolveConflict(reportJson)

    override fun remark(game: String): String = relay().remark(game)

    override fun history(game: String): String = relay().history(game)

    override fun restore(manifestJson: String, savesDir: String, entry: String): String =
        relay().restore(manifestJson, savesDir, entry)

    companion object {
        private var instance: SaveRelay? = null

        /** The process's [SaveRelay], made on first use. */
        @Synchronized
        fun shared(context: Context): SaveRelay {
            instance?.takeIf { it.isReady }?.let { return it }
            val files = context.applicationContext.filesDir
            val paths = SaveSyncPaths(files)
            paths.config.mkdirs()
            paths.data.mkdirs()
            // OkHttp, not save-relay's HttpUrlConnectionHost: Nextcloud needs PROPFIND (#30).
            val host = OkHttpRelayHost(
                FileCredentialStore(paths.credentials),
                RelayHttp(log = { Log.warning("[SaveSync] $it") })
            )
            val created = SaveRelay(files.path, paths.data.path, paths.config.path, null, host)
            if (created.isReady) {
                instance = created
            }
            return created
        }
    }
}
