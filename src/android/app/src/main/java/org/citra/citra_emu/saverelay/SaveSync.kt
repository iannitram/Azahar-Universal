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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.BuildConfig
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.R
import org.citra.citra_emu.model.Game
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
 * when it stops, its save is pushed, waited for at most [QUIT_WAIT_MS] when the activity ends.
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
 * - `EmulationActivity`: [attach]/[detach] for dialogs and the syncing line, and [awaitQuit] in
 *   `onDestroy` when the activity is finishing.
 * The background checkpoint (`onPause`, [SyncEngine.checkpoint]) is #12.
 */
object SaveSync {
    const val QUIT_WAIT_MS = 3000L

    private const val LINK_CLASS = "org.citra.citra_emu.saverelay.SaveRelayLink"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SaveSync").apply { isDaemon = false }
    }

    @Volatile
    private var host: WeakReference<AppCompatActivity>? = null

    @Volatile
    private var current: Session? = null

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

    fun attach(activity: AppCompatActivity) {
        host = WeakReference(activity)
    }

    fun detach(activity: AppCompatActivity) {
        if (host?.get() === activity) host = null
    }

    /**
     * A sync session for [game], or null when the hooks stay out of the way: no save-relay in
     * this build, not signed in, or not a 3DS application (homebrew has title id 0).
     */
    fun open(game: Game): Session? {
        val context = CitraApplication.appContext
        if (!isSignedIn(context)) return null
        val titleId = try {
            AzaharLayout.titleId(game.titleId)
        } catch (e: LayoutException) {
            return null
        }
        return Session(titleId, game.title, game.path).also { current = it }
    }

    /**
     * Called by the activity as it finishes: waits at most [timeoutMs] for the final push of the
     * game that just stopped, saying "Saving…" first. A push that outlasts the wait carries on in
     * the background; its push-waiting flag makes the next start push first if it never ends.
     */
    fun awaitQuit(timeoutMs: Long = QUIT_WAIT_MS) {
        val session = current ?: return
        if (!session.started || session.done.count == 0L || session.launchSkipsPush) return
        Toast.makeText(CitraApplication.appContext, Words.SAVING, Toast.LENGTH_SHORT).show()
        if (!session.done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            log("final push still running after ${timeoutMs}ms; it is flagged for the next start")
        }
    }

    /** One game launch, from the pull before boot to the push after it stops. */
    class Session internal constructor(
        private val titleId: String,
        private val name: String,
        private val gamePath: String
    ) {
        @Volatile
        var cancelled = false
            private set

        @Volatile
        internal var started = false
            private set

        private val ended = AtomicBoolean(false)
        internal val done = CountDownLatch(1)

        private var engine: SyncEngine? = null
        private var title: SyncTitle? = null

        @Volatile
        private var launch: LaunchResult? = null

        /** The launch sync ended and said nothing is to be pushed at quit. */
        internal val launchSkipsPush: Boolean get() = launch?.pushAtQuit == false

        /** The fragment stopped the game (or never got to start it). */
        fun cancel() {
            cancelled = true
        }

        /**
         * On the emulation thread, before the game boots: runs the pull on the sync worker and
         * waits for it, showing its progress on the game's loading screen. False when the game
         * must not start (the person cancelled, or the activity went away meanwhile).
         */
        fun beforeBoot(): Boolean {
            started = true
            val context = CitraApplication.appContext
            val relay = relay(context) ?: return !cancelled
            val prompter = Prompter(this)
            val result = try {
                worker.submit<LaunchResult> {
                    val t = SyncTitle(
                        titleId,
                        name,
                        ExtdataIds.choose(titleId, ExheaderReader.storageInfo(gamePath))
                    )
                    val e = SyncEngine(
                        relay,
                        DocumentsSaveFs(context.contentResolver, PermissionsHandler.citraDirectory),
                        paths(context).work
                    ) { log(it) }
                    title = t
                    engine = e
                    e.launch(t, prompter)
                }.get()
            } catch (e: Exception) {
                log("launch sync failed: ${e.javaClass.simpleName}")
                LaunchResult(boot = true, pushAtQuit = title != null, outcome = "crash")
            } finally {
                prompter.progress("")
            }
            launch = result
            log("launch: ${result.outcome}")
            return result.boot && !cancelled
        }

        /**
         * On the emulation thread once the game has stopped (or was never booted): flags the
         * push as waiting and queues it. Only the first call does anything.
         */
        fun gameEnded() {
            if (!ended.compareAndSet(false, true)) return
            val e = engine
            val t = title
            if (launch?.pushAtQuit != true || e == null || t == null) {
                done.countDown()
                return
            }
            try {
                e.markPushWaiting(t)
            } catch (x: Exception) {
                log("could not flag the push: ${x.javaClass.simpleName}")
            }
            worker.execute {
                try {
                    log("quit: ${e.quit(t).outcome}")
                } catch (x: Exception) {
                    log("quit push failed: ${x.javaClass.simpleName}")
                } finally {
                    done.countDown()
                }
            }
        }
    }

    /** Shows the sync on the activity that hosts the game; answers CANCEL when there is none. */
    private class Prompter(private val session: Session) : SyncPrompter {
        private fun activity(): AppCompatActivity? =
            host?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        override fun progress(text: String) {
            val a = activity() ?: return
            a.runOnUiThread {
                try {
                    val model = ViewModelProvider(a)[EmulationViewModel::class.java]
                    // An empty line puts back the loading screen's own word.
                    model.setShaderMessage(text.ifEmpty { a.getString(R.string.loading) })
                } catch (e: Exception) {
                    // Not the emulation activity: nothing to show the line on.
                }
            }
        }

        override fun notice(text: String) {
            val a = activity()
            if (a == null) {
                toast(text)
                return
            }
            a.runOnUiThread {
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                MaterialAlertDialogBuilder(a)
                    .setMessage(text)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }

        override fun askHeld(gameName: String, device: String, since: String): HeldChoice = ask(
            HeldChoice.CANCEL,
            "$gameName is open on ${device.ifBlank { "another device" }}" +
                (since.takeIf { it.isNotBlank() }?.let { " (since $it)" } ?: "") +
                ". Quit it there first, then check again.",
            listOf(
                "Check again" to HeldChoice.CHECK_AGAIN,
                "Play anyway" to HeldChoice.PLAY_ANYWAY,
                "Cancel" to HeldChoice.CANCEL
            )
        )

        override fun askConflict(
            gameName: String,
            server: RelaySide?,
            local: RelaySide?
        ): ConflictChoice = ask(
            ConflictChoice.CANCEL,
            "$gameName's save changed both here and on " +
                "${server?.device?.ifBlank { null } ?: "another device"} since the last sync." +
                (server?.time?.takeIf { it.isNotBlank() }?.let { "\nSynced save: $it" } ?: "") +
                (local?.time?.takeIf { it.isNotBlank() }?.let { "\nThis device: $it" } ?: "") +
                "\nThe one you don't keep is saved as a backup.",
            listOf(
                "Keep synced save" to ConflictChoice.KEEP_SERVER,
                "Keep this device's" to ConflictChoice.KEEP_LOCAL,
                "Cancel" to ConflictChoice.CANCEL
            )
        )

        /** Shows a dialog with up to three answers and waits for one; [none] if it goes away. */
        private fun <T> ask(none: T, message: String, answers: List<Pair<String, T>>): T {
            val a = activity() ?: return none
            val answer = CompletableFuture<T>()
            a.runOnUiThread {
                if (a.isFinishing || a.isDestroyed) {
                    answer.complete(none)
                    return@runOnUiThread
                }
                val builder = MaterialAlertDialogBuilder(a)
                    .setMessage(message)
                    .setCancelable(false)
                    .setOnDismissListener { answer.complete(none) }
                answers.getOrNull(0)?.let { (text, value) ->
                    builder.setPositiveButton(text) { _, _ -> answer.complete(value) }
                }
                answers.getOrNull(1)?.let { (text, value) ->
                    builder.setNeutralButton(text) { _, _ -> answer.complete(value) }
                }
                answers.getOrNull(2)?.let { (text, value) ->
                    builder.setNegativeButton(text) { _, _ -> answer.complete(value) }
                }
                builder.show()
            }
            while (true) {
                try {
                    return answer.get(500, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    if (session.cancelled || activity() == null) return none
                }
            }
        }

        private fun toast(text: String) {
            val context = CitraApplication.appContext
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            }
        }
    }
}
