// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.citra.citra_emu.BuildConfig
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.R
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.utils.EmulationLifecycleUtil
import org.citra.citra_emu.utils.Log
import org.citra.citra_emu.utils.PermissionsHandler
import org.citra.citra_emu.viewmodel.EmulationViewModel

/**
 * Where save sync keeps its files, all in the app's private files folder and apart from each
 * other (save-relay's `docs/android.md`, "Folders"). The sign-in screen (#5) uses the same.
 */
class SaveSyncPaths(filesDir: File) {
    /** save-relay's `config` folder; its `save-relay/config.json` exists once signed in. */
    val config = File(filesDir, "relay-config")

    /** save-relay's `data` folder: what it last synced per game. */
    val data = File(filesDir, "relay-data")

    /** The refresh token or app password (save-relay's `FileCredentialStore`). */
    val credentials = File(filesDir, "save-relay-credentials")

    /** The sync hooks' own folder: each title's staged copy and its push-waiting flag. */
    val work = File(filesDir, "save-sync")

    val configFile = File(config, "save-relay/config.json")
}

/**
 * The sync hooks in the running app (#4): when a game starts, its save is pulled before it boots;
 * when it stops, its save is pushed, waited for at most [QUIT_WAIT_MS] when the activity ends or
 * switches games, and kept alive by an expedited WorkManager job while the push runs.
 *
 * Everything goes through one worker thread, so only one sync runs at a time (save-relay's
 * `docs/android.md`: "One sync at a time"). The hooks do nothing when the build has no
 * save-relay, when no one has signed in (#5), or for homebrew and system titles: the game then
 * starts exactly as in upstream Azahar.
 *
 * Hook points (upstream files carry only the calls):
 * - `EmulationFragment`: [open] when the fragment makes its emulation state, [Session.beforeBoot]
 *   on the emulation thread before `NativeLibrary.run`, [Session.gameEnded] when it returns,
 *   [Session.cancel] when the fragment stops the game;
 * - `EmulationActivity`: [attach]/[detach] for dialogs and the syncing line, and
 *   [cancelCurrent]/[awaitQuit] around stopping emulation in `onNewIntent` and `onDestroy`.
 * - `EmulationActivity.onStop`: [checkpointCurrent] when the app goes to the background (#12).
 */
object SaveSync {
    const val QUIT_WAIT_MS = 3000L

    private const val LINK_CLASS = "org.citra.citra_emu.saverelay.SaveRelayLink"
    private const val ACCOUNT_CLASS = "org.citra.citra_emu.saverelay.SaveRelayAccount"
    private const val PREFS_NAME = "save_sync_prefs"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SaveSync").apply { isDaemon = false }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val coordinator = SyncCoordinator(
        worker = worker,
        quitWaitMs = QUIT_WAIT_MS,
        onFallbackNotice = { text -> toast(text) },
        log = { log(it) },
        keepAlive = WorkKeepAlive(),
        onSignInNeeded = { needsSignInStore(CitraApplication.appContext).setNeeded(true) },
        onSyncSucceeded = { needsSignInStore(CitraApplication.appContext).setNeeded(false) },
        isTitleEnabled = { titleId ->
            !UnsafeTitles.isSkipped(titleId) &&
                titlePrefs(CitraApplication.appContext).isSyncEnabled(titleId)
        }
    )

    private val hosts = WeakHashMap<AppCompatActivity, AndroidHost>()

    private var client: RelayClient? = null

    private fun log(text: String) = Log.info("[SaveSync] $text")

    fun paths(context: Context) = SaveSyncPaths(context.filesDir)

    /** True when this build links save-relay (`BuildConfig.SAVE_RELAY_VERSION`). */
    val isLinked: Boolean get() = BuildConfig.SAVE_RELAY_VERSION.isNotEmpty()

    /** True when save-relay has been set up on this device (a service signed in, #5). */
    fun isSignedIn(context: Context): Boolean = isLinked && paths(context).configFile.isFile

    private fun prefStore(context: Context): SyncPreferenceStore = SharedPreferencesSyncStore(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    /** Per-game sync opt-out preferences (#17), stored in the app's private SharedPreferences. */
    fun titlePrefs(context: Context): TitleSyncPrefs = TitleSyncPrefs(prefStore(context))

    /** Tracks whether the signed-in service needs a fresh sign-in (#36). */
    fun needsSignInStore(context: Context): NeedsSignInStore =
        PreferenceNeedsSignInStore(prefStore(context))

    @Synchronized
    private fun relay(context: Context): RelayClient? {
        client?.let { return it }
        return try {
            (
                Class.forName(LINK_CLASS)
                    .getConstructor(Context::class.java)
                    .newInstance(context.applicationContext) as RelayClient
                ).also { client = it }
        } catch (e: Throwable) {
            // No save-relay for this ABI (x86_64) or a library that failed to load.
            log("save-relay not available: ${e.javaClass.simpleName}")
            null
        }
    }

    private var account: AccountRelay? = null
    private var accountIsForeground: Boolean = false

    /** Tells a sign-in in progress whether the settings screen is in front. */
    @Synchronized
    fun accountForeground(active: Boolean) {
        accountIsForeground = active
        account?.setForeground(active)
    }

    /** The sign-in screen's calls (#27), or null when this build has no save-relay. */
    @Synchronized
    fun accountRelay(context: Context): AccountRelay? {
        account?.let { return it }
        if (!isLinked) return null
        return try {
            (
                Class.forName(ACCOUNT_CLASS)
                    .getConstructor(Context::class.java)
                    .newInstance(context.applicationContext) as AccountRelay
                ).also {
                account = it
                it.setForeground(accountIsForeground)
            }
        } catch (e: Throwable) {
            log("save-relay sign-in not available: ${e.javaClass.simpleName}")
            null
        }
    }

    fun attach(activity: AppCompatActivity) {
        val host = synchronized(hosts) {
            hosts.getOrPut(activity) { AndroidHost(activity) }
        }
        coordinator.attach(host)
    }

    fun detach(activity: AppCompatActivity) {
        val host = synchronized(hosts) { hosts[activity] } ?: return
        coordinator.detach(host)
        host.dismissNotices()
        if (!activity.isChangingConfigurations || activity.isFinishing) {
            synchronized(hosts) { hosts.remove(activity) }
        }
    }

    /**
     * A sync session for [game], or null when the hooks stay out of the way: no save-relay in
     * this build, not signed in, or not a 3DS application (homebrew has title id 0).
     */
    fun open(game: Game): Session? {
        val context = CitraApplication.appContext
        if (!isSignedIn(context)) {
            coordinator.openNone()
            return null
        }
        if (!hasTitleId(game)) {
            coordinator.openNone()
            return null
        }
        val skipped = skipReason(game)
        if (skipped != null) {
            coordinator.openNone()
            toast(Words.skippedUnsafeTitle(game.title, skipped))
            return null
        }
        if (!isGameSyncEnabled(context, game)) {
            coordinator.openNone()
            return null
        }
        val inner = coordinator.open {
            val (t, e) = titleAndEngine(context, game) ?: return@open null
            SessionSetup(t, e)
        }
        return Session(inner)
    }

    /** True when the game has a 3DS title id, so it has saves to back up (homebrew has none). */
    private fun hasTitleId(game: Game): Boolean = try {
        AzaharLayout.titleId(game.titleId)
        true
    } catch (e: LayoutException) {
        false
    }

    /** The title and the engine that syncs it, the same for a launch and the backups menu (#6). */
    private fun titleAndEngine(context: Context, game: Game): Pair<SyncTitle, SyncEngine>? {
        val r = relay(context) ?: return null
        val titleId = AzaharLayout.titleId(game.titleId)
        val storageInfo = ExheaderReader.storageInfo(game.path)
        val t = SyncTitle(
            titleId,
            game.title,
            ExtdataIds.choose(titleId, storageInfo),
            exheaderRead = storageInfo != null
        )
        val e = SyncEngine(
            r,
            DocumentsSaveFs(context.contentResolver, PermissionsHandler.citraDirectory),
            paths(context).work,
            { log(it) },
            ConflictRule.NEWEST_WINS,
            { coordinator.resumeStamp }
        )
        return t to e
    }

    /** Plain-word reason if [game] is on the unsafe-title skip list (S1), or null when safe. */
    fun skipReason(game: Game): String? =
        if (hasTitleId(game)) UnsafeTitles.reasonFor(game.titleId) else null

    /** True when the game's menu should offer its save backups: signed in and a safe 3DS title. */
    fun canShowBackups(context: Context, game: Game): Boolean =
        isSignedIn(context) && hasTitleId(game) && skipReason(game) == null

    /** True when the game's menu should show the per-game "Sync this game" switch (#17). */
    fun canSyncGame(context: Context, game: Game): Boolean =
        isSignedIn(context) && hasTitleId(game) && skipReason(game) == null

    /** True when the game's menu should show the per-game "Sync now" button (S2). */
    fun canSyncNow(context: Context, game: Game): Boolean =
        canSyncGame(context, game) && isGameSyncEnabled(context, game)

    /** True when save sync is enabled for [game] (default: true for every safe 3DS title, #17). */
    fun isGameSyncEnabled(context: Context, game: Game): Boolean =
        hasTitleId(game) && skipReason(game) == null &&
            titlePrefs(context).isSyncEnabled(game.titleId)

    /** Turns save sync off or back on for [game] (#17). */
    fun setGameSyncEnabled(context: Context, game: Game, enabled: Boolean) {
        if (hasTitleId(game) && skipReason(game) == null) {
            titlePrefs(context).setSyncEnabled(game.titleId, enabled)
        }
    }

    /** The game's backups, newest first, for the menu; [done] runs on the main thread. */
    fun listBackups(game: Game, done: (List<Backup>?) -> Unit) {
        val context = CitraApplication.appContext
        worker.execute {
            val list = try {
                titleAndEngine(context, game)?.let { (t, e) -> e.backups(t) }
            } catch (e: Exception) {
                log("backups failed: ${e.javaClass.simpleName}")
                null
            }
            mainHandler.post { done(list) }
        }
    }

    /** Restores one of the game's backups (#6); the menu's notices show as toasts. */
    fun restoreBackup(game: Game, entry: String) {
        val context = CitraApplication.appContext
        val skipped = skipReason(game)
        if (skipped != null) {
            toast(Words.skippedUnsafeTitle(game.title, skipped))
            return
        }
        worker.execute {
            try {
                val ui = BackupPrompter { text ->
                    if (text == Words.signInAgain(game.title)) {
                        needsSignInStore(context).setNeeded(true)
                    }
                    toast(text)
                }
                titleAndEngine(context, game)?.let { (t, e) -> e.restoreBackup(t, entry, ui) }
            } catch (e: Exception) {
                log("restore failed: ${e.javaClass.simpleName}")
                toast(Words.restoreFailed(game.title, null))
            }
        }
    }

    /** Runs a manual sync for [game] from the game menu (S2); [done] runs on the main thread. */
    fun syncNow(game: Game, done: (SyncNowResult) -> Unit) {
        val context = CitraApplication.appContext
        worker.execute {
            val result = try {
                val skipped = skipReason(game)
                when {
                    !isSignedIn(context) -> SyncNowResult(ok = false, outcome = "not_set_up")

                    !hasTitleId(game) -> SyncNowResult(ok = false, outcome = "not_applicable")

                    skipped != null -> SyncNowResult(
                        ok = false,
                        outcome = "skipped_unsafe",
                        notice = Words.skippedUnsafeTitle(game.title, skipped)
                    )

                    !isGameSyncEnabled(context, game) -> SyncNowResult(
                        ok = false,
                        outcome = "disabled"
                    )

                    coordinator.hasActiveSession() -> SyncNowResult(
                        ok = false,
                        outcome = "busy",
                        notice = Words.syncNowBusy(game.title)
                    )

                    else -> {
                        val ui = BackupPrompter { }
                        val pair = titleAndEngine(context, game)
                        if (pair == null) {
                            SyncNowResult(
                                ok = false,
                                outcome = "unavailable",
                                notice = context.getString(R.string.save_sync_unavailable)
                            )
                        } else {
                            val (t, e) = pair
                            e.syncNow(t, ui).also { r ->
                                if (r.needsSignIn) {
                                    needsSignInStore(context).setNeeded(true)
                                } else if (r.ok) {
                                    needsSignInStore(context).setNeeded(false)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                log("syncNow failed: ${e.javaClass.simpleName}")
                SyncNowResult(
                    ok = false,
                    outcome = "error",
                    notice = Words.syncNowFailed(game.title, null)
                )
            }
            mainHandler.post { done(result) }
        }
    }

    /** Cancels any active sync session before stopping or destroying the activity. */
    fun cancelCurrent() = coordinator.cancelCurrent()

    /**
     * Called by the activity as it finishes: waits at most [timeoutMs] for the final push of the
     * game that just stopped, saying "Saving…" first. A push that outlasts the wait carries on in
     * the background, kept alive by an expedited WorkManager job; its push-waiting flag makes
     * the next start push first if it never ends.
     */
    fun awaitQuit(timeoutMs: Long = QUIT_WAIT_MS) =
        coordinator.awaitQuit(timeoutMs) { showSavingToast() }

    /**
     * Called by the activity when it stops for the background (not when it finishes or rotates):
     * a checkpoint push of the open game that keeps the mark, waited for at most [QUIT_WAIT_MS].
     */
    fun checkpointCurrent() = coordinator.checkpointCurrent(QUIT_WAIT_MS)

    /**
     * Called by the activity when it comes back to the front: counts a resume so a checkpoint
     * still copying when it happened discards its torn copy (#38), and queues the write of a mark
     * a checkpoint could not write (save-relay#676). Does nothing without a game.
     */
    fun foregrounded() = coordinator.foregrounded()

    private fun showSavingToast() {
        val show = {
            Toast.makeText(CitraApplication.appContext, Words.SAVING, Toast.LENGTH_SHORT).show()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) show() else mainHandler.post(show)
    }

    private fun toast(text: String) {
        val context = CitraApplication.appContext
        mainHandler.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    /** One game launch, from the pull before boot to the push after it stops. */
    class Session internal constructor(private val inner: SyncCoordinator.Session) {
        val cancelled: Boolean get() = inner.cancelled

        fun cancel() = inner.cancel()

        fun beforeBoot(): Boolean = inner.beforeBoot()

        fun gameEnded() = inner.gameEnded()
    }

    private class AndroidHost(activity: AppCompatActivity) : SyncHost {
        private val ref = WeakReference(activity)

        // Notice dialogs still showing; touched on the main thread only.
        private val notices = mutableListOf<AlertDialog>()

        override val isAlive: Boolean
            get() = ref.get()?.let { !it.isFinishing && !it.isDestroyed } == true

        override val isChangingConfigurations: Boolean
            get() = ref.get()?.let { it.isChangingConfigurations && !it.isFinishing } == true

        override fun runOnUi(block: () -> Unit) {
            val a = ref.get() ?: return
            a.runOnUiThread(block)
        }

        override fun showProgress(text: String) {
            val a = ref.get() ?: return
            try {
                val model = ViewModelProvider(a)[EmulationViewModel::class.java]
                // An empty line puts back the loading screen's own word.
                model.setShaderMessage(text.ifEmpty { a.getString(R.string.loading) })
            } catch (_: Exception) {
                // Not the emulation activity: nothing to show the line on.
            }
        }

        override fun showNotice(text: String) {
            val a = ref.get() ?: return
            if (a.isFinishing || a.isDestroyed) return
            val dialog = try {
                MaterialAlertDialogBuilder(a)
                    .setTitle(R.string.save_sync)
                    .setMessage(text)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } catch (_: Exception) {
                return
            }
            notices += dialog
            dialog.setOnDismissListener { notices.remove(dialog) }
        }

        override fun showSignInAgainNotice(text: String) {
            val a = ref.get() ?: return
            if (a.isFinishing || a.isDestroyed) return
            val dialog = try {
                MaterialAlertDialogBuilder(a)
                    .setTitle(R.string.save_sync)
                    .setMessage(text)
                    .setPositiveButton(R.string.save_sync_sign_in_again) { _, _ ->
                        SaveSyncScreen.startSignInAgain(a)
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            } catch (_: Exception) {
                return
            }
            notices += dialog
            dialog.setOnDismissListener { notices.remove(dialog) }
        }

        /** Dismisses the notices still open, so a host going away leaves no window behind. */
        fun dismissNotices() {
            val open = notices.toList()
            notices.clear()
            open.forEach { dialog ->
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (_: Exception) {
                }
            }
        }

        override fun showPrompt(
            message: String,
            options: List<String>,
            onSelect: (Int) -> Unit,
            onDismiss: () -> Unit
        ): PromptDialogHandle? {
            val a = ref.get() ?: return null
            if (a.isFinishing || a.isDestroyed || a.isChangingConfigurations) return null
            val builder = MaterialAlertDialogBuilder(a)
                .setTitle(R.string.save_sync)
                .setMessage(message)
                .setCancelable(false)
                .setOnDismissListener { onDismiss() }
            options.getOrNull(0)?.let { text ->
                builder.setPositiveButton(text) { _, _ -> onSelect(0) }
            }
            options.getOrNull(1)?.let { text ->
                builder.setNeutralButton(text) { _, _ -> onSelect(1) }
            }
            options.getOrNull(2)?.let { text ->
                builder.setNegativeButton(text) { _, _ -> onSelect(2) }
            }
            val dialog = try {
                builder.show()
            } catch (_: Exception) {
                return null
            }
            return object : PromptDialogHandle {
                override fun dismissSilently() {
                    a.runOnUiThread {
                        if (!a.isDestroyed && dialog.isShowing) {
                            try {
                                dialog.setOnDismissListener(null)
                                dialog.dismiss()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        }

        override fun closeEmulation() {
            val a = ref.get() ?: return
            if (!a.isFinishing && !a.isDestroyed) {
                EmulationLifecycleUtil.closeGame()
            }
        }
    }
}

/** The backups restore (#6) shows notices; it never asks, so it declines each question. */
private class BackupPrompter(private val show: (String) -> Unit) : SyncPrompter {
    override fun progress(text: String) = Unit

    override fun notice(text: String) = show(text)

    override fun askHeld(gameName: String, device: String, since: String) = HeldChoice.CANCEL

    override fun askConflict(gameName: String, server: RelaySide?, local: RelaySide?) =
        ConflictChoice.CANCEL
}

private class SharedPreferencesSyncStore(private val prefs: SharedPreferences) :
    SyncPreferenceStore {
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}
