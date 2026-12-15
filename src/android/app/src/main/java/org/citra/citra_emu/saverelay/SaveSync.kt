// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
 * switches games.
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
 * The background checkpoint (`onPause`, [SyncEngine.checkpoint]) is #12.
 */
object SaveSync {
    const val QUIT_WAIT_MS = 3000L

    private const val LINK_CLASS = "org.citra.citra_emu.saverelay.SaveRelayLink"
    private const val ACCOUNT_CLASS = "org.citra.citra_emu.saverelay.SaveRelayAccount"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SaveSync").apply { isDaemon = false }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val coordinator = SyncCoordinator(
        worker = worker,
        quitWaitMs = QUIT_WAIT_MS,
        onFallbackNotice = { text -> toast(text) },
        log = { log(it) }
    )

    private val hosts = WeakHashMap<AppCompatActivity, AndroidHost>()

    private var client: RelayClient? = null

    private fun log(text: String) = Log.info("[SaveSync] $text")

    fun paths(context: Context) = SaveSyncPaths(context.filesDir)

    /** True when this build links save-relay (`BuildConfig.SAVE_RELAY_VERSION`). */
    val isLinked: Boolean get() = BuildConfig.SAVE_RELAY_VERSION.isNotEmpty()

    /** True when save-relay has been set up on this device (a service signed in, #5). */
    fun isSignedIn(context: Context): Boolean = isLinked && paths(context).configFile.isFile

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

    /** Tells a sign-in in progress whether the settings screen is in front. */
    @Synchronized
    fun accountForeground(active: Boolean) {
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
                ).also { account = it }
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
        val titleId = try {
            AzaharLayout.titleId(game.titleId)
        } catch (e: LayoutException) {
            coordinator.openNone()
            return null
        }
        val name = game.title
        val gamePath = game.path
        val inner = coordinator.open {
            val r = relay(context) ?: return@open null
            val storageInfo = ExheaderReader.storageInfo(gamePath)
            val t = SyncTitle(
                titleId,
                name,
                ExtdataIds.choose(titleId, storageInfo),
                exheaderRead = storageInfo != null
            )
            val e = SyncEngine(
                r,
                DocumentsSaveFs(context.contentResolver, PermissionsHandler.citraDirectory),
                paths(context).work
            ) { log(it) }
            SessionSetup(t, e)
        }
        return Session(inner)
    }

    /** Cancels any active sync session before stopping or destroying the activity. */
    fun cancelCurrent() = coordinator.cancelCurrent()

    /**
     * Called by the activity as it finishes: waits at most [timeoutMs] for the final push of the
     * game that just stopped, saying "Saving…" first. A push that outlasts the wait carries on in
     * the background; its push-waiting flag makes the next start push first if it never ends.
     */
    fun awaitQuit(timeoutMs: Long = QUIT_WAIT_MS) =
        coordinator.awaitQuit(timeoutMs) { showSavingToast() }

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
            MaterialAlertDialogBuilder(a)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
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
            val dialog = builder.show()
            return object : PromptDialogHandle {
                override fun dismissSilently() {
                    a.runOnUiThread {
                        if (!a.isDestroyed && dialog.isShowing) {
                            try {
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
