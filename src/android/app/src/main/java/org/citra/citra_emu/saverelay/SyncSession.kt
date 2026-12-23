// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Handle to a prompt dialog so recreation or cancel can dismiss it without aborting. */
interface PromptDialogHandle {
    fun dismissSilently()
}

/**
 * Keeps the process alive while a push runs, so Android does not kill it before the push ends.
 * [None] does nothing, for callers that do not need it.
 */
interface KeepAlive {
    fun begin()
    fun end()

    companion object {
        val None = object : KeepAlive {
            override fun begin() {}
            override fun end() {}
        }
    }
}

/**
 * The activity or test harness hosting sync UI. Kept free of Android types so launch, quit,
 * game switch, and rotation handling run in JVM unit tests.
 */
interface SyncHost {
    val isAlive: Boolean
    val isChangingConfigurations: Boolean
    fun runOnUi(block: () -> Unit)
    fun showProgress(text: String)
    fun showNotice(text: String)

    /** Shows a notice that needs a fresh sign-in, offering a "Sign in again" action (#36). */
    fun showSignInAgainNotice(text: String) {
        showNotice(text)
    }

    fun showPrompt(
        message: String,
        options: List<String>,
        onSelect: (Int) -> Unit,
        onDismiss: () -> Unit
    ): PromptDialogHandle?

    fun closeEmulation()
}

/**
 * The prompter of a manual "Sync now" (S2): it asks the conflict question and waits for the
 * answer. The notices reach the person through [SyncNowResult], and a save open elsewhere is not
 * asked about.
 *
 * [show] puts the question on the screen and must call its last argument once the question is
 * gone: with the chosen option's index, or null when it was not answered or cannot be shown
 * (that counts as Cancel). Only the first call counts. The sync worker waits for it, so a
 * question must not stay open behind another screen: a game started there would wait too.
 */
class SyncNowPrompter(
    private val show: (message: String, options: List<String>, onAnswer: (Int?) -> Unit) -> Unit
) : SyncPrompter {
    override fun progress(text: String) = Unit

    override fun notice(text: String) = Unit

    override fun askHeld(gameName: String, device: String, since: String) = HeldChoice.CANCEL

    override fun askConflict(
        gameName: String,
        server: RelaySide?,
        local: RelaySide?
    ): ConflictChoice {
        val answers = Words.CONFLICT_ANSWERS
        val choice = CompletableFuture<ConflictChoice>()
        show(Words.conflictAsk(gameName, server, local), answers.map { it.first }) { index ->
            choice.complete(index?.let { answers.getOrNull(it)?.second } ?: ConflictChoice.CANCEL)
        }
        return try {
            choice.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ConflictChoice.CANCEL
        }
    }
}

/** The sync engine and title metadata prepared for a session on the worker thread. */
data class SessionSetup(val title: SyncTitle, val engine: SyncEngine)

/**
 * Coordinates save-sync sessions, host attachment/recreation, prompt lifecycle, and game switches
 * over a single-threaded [worker].
 */
class SyncCoordinator(
    private val worker: ExecutorService,
    private val quitWaitMs: Long = 3000L,
    private val recreateWaitMs: Long = 5000L,
    private val onFallbackNotice: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val keepAlive: KeepAlive = KeepAlive.None,
    private val onSignInNeeded: () -> Unit = {},
    private val onSyncSucceeded: () -> Unit = {},
    private val isTitleEnabled: (String) -> Boolean = { true }
) {
    private val lock = Any()

    @Volatile
    private var host: SyncHost? = null

    @Volatile
    private var recreating = false

    @Volatile
    var current: Session? = null
        private set

    // How many times the app has come back to the front while a game was open (#38). A checkpoint
    // reads it around its copy through [resumeStamp]; a different value means it was torn.
    private val resumes = AtomicLong(0)

    /** The resume count an engine reads while checkpointing the open game (#38). */
    val resumeStamp: Long get() = resumes.get()

    /**
     * The app came back to the front; only counted with a game open so no-session resumes are free.
     * A mark the last checkpoint could not write is then tried again ([Session.remark]).
     */
    fun foregrounded() {
        val session = current ?: return
        resumes.incrementAndGet()
        session.remark()
    }

    // Single owner of unfinished sessions in launch/quit order (oldest first).
    private val sessionChain = ArrayDeque<Session>()

    @Volatile
    private var activePrompt: PendingPrompt<*>? = null

    fun attach(newHost: SyncHost) {
        val promptToShow: PendingPrompt<*>?
        synchronized(lock) {
            host = newHost
            recreating = false
            promptToShow = activePrompt?.takeIf { !it.answer.isDone && !it.session.cancelled }
        }
        if (promptToShow != null) {
            newHost.runOnUi { presentPrompt(newHost, promptToShow) }
        }
    }

    fun detach(oldHost: SyncHost) {
        var handleToDismiss: PromptDialogHandle? = null
        var promptToCancel: PendingPrompt<*>? = null
        synchronized(lock) {
            if (host !== oldHost) return
            if (oldHost.isChangingConfigurations) {
                recreating = true
                val prompt = activePrompt
                if (prompt != null) {
                    val slot = prompt.slot
                    slot?.active = false
                    prompt.slot = null
                    handleToDismiss = slot?.handle
                }
            } else {
                recreating = false
                host = null
                val prompt = activePrompt
                if (prompt != null) {
                    activePrompt = null
                    val slot = prompt.slot
                    slot?.active = false
                    prompt.slot = null
                    handleToDismiss = slot?.handle
                    promptToCancel = prompt
                }
            }
        }
        handleToDismiss?.dismissSilently()
        promptToCancel?.completeNone()
    }

    /** True while any game sync session is still open or finishing its quit push (S2). */
    fun hasActiveSession(): Boolean = synchronized(lock) {
        pruneChainLocked()
        sessionChain.isNotEmpty()
    }

    private fun pruneChainLocked() {
        sessionChain.removeAll { it.isFinished() }
    }

    private fun finishSession(session: Session) {
        synchronized(lock) {
            sessionChain.remove(session)
            pruneChainLocked()
        }
    }

    private fun predecessorsOf(session: Session): List<Session> = synchronized(lock) {
        pruneChainLocked()
        val idx = sessionChain.indexOfFirst { it === session }
        if (idx <= 0) emptyList() else sessionChain.take(idx)
    }

    /**
     * Opens a new [Session], recording it at the tail of the coordinator's session chain so prior
     * unfinished sessions serialize before it and `awaitQuit` tracks the whole chain.
     */
    fun open(prepare: () -> SessionSetup?): Session {
        val superseded: Session?
        val opened = synchronized(lock) {
            superseded = current
            pruneChainLocked()
            Session(prepare).also {
                sessionChain.addLast(it)
                current = it
            }
        }
        superseded?.cancel()
        synchronized(lock) { pruneChainLocked() }
        return opened
    }

    /** Marks the next game as unsynced while keeping unfinished pushes in the chain. */
    fun openNone() {
        val superseded: Session?
        synchronized(lock) {
            superseded = current
            current = null
            pruneChainLocked()
        }
        superseded?.cancel()
        synchronized(lock) { pruneChainLocked() }
    }

    /** Cancels all unfinished sessions in the chain before stopping or destroying the host. */
    fun cancelCurrent() {
        val sessions = synchronized(lock) {
            pruneChainLocked()
            sessionChain.toList()
        }
        sessions.forEach { it.cancel() }
        synchronized(lock) { pruneChainLocked() }
    }

    /**
     * Waits at most [timeoutMs] for any unfinished session in the chain that may push on quit,
     * invoking [onWaiting] first when waiting on a session that actually booted (or wasn't
     * cancelled before boot).
     */
    fun awaitQuit(timeoutMs: Long = quitWaitMs, onWaiting: () -> Unit = {}) {
        val toWait = synchronized(lock) {
            pruneChainLocked()
            sessionChain.filter { it.hasPendingWork() && !it.launchSkipsPush }
        }
        if (toWait.isEmpty()) return
        if (toWait.any { it.booted || !it.cancelled }) {
            onWaiting()
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        for (session in toWait) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            val finished = try {
                remainingMs > 0L && session.done.await(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                log("quit wait interrupted; push stays flagged for next start")
                return
            }
            if (!finished) {
                log("final push still running after ${timeoutMs}ms; it is flagged for next start")
                return
            }
        }
        synchronized(lock) { pruneChainLocked() }
    }

    /**
     * Checkpoints the open game when the app goes to the background (#12); see
     * [Session.checkpoint].
     */
    fun checkpointCurrent(timeoutMs: Long = quitWaitMs) {
        current?.checkpoint(timeoutMs)
    }

    private fun activeHost(): SyncHost? = synchronized(lock) {
        host?.takeIf { !recreating && it.isAlive && !it.isChangingConfigurations }
    }

    private fun isHostRecreating(): Boolean = synchronized(lock) {
        recreating || (host?.isChangingConfigurations == true)
    }

    private fun awaitActiveHost(isCancelled: () -> Boolean): SyncHost? {
        activeHost()?.let { return it }
        if (!isHostRecreating()) return null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(recreateWaitMs)
        while (!isCancelled() && System.nanoTime() < deadline) {
            activeHost()?.let { return it }
            if (!isHostRecreating()) return null
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return activeHost()
    }

    private fun <T> presentPrompt(targetHost: SyncHost, prompt: PendingPrompt<T>) {
        val slot = HandleSlot()
        synchronized(lock) {
            if (prompt.answer.isDone || prompt.session.cancelled) {
                if (activePrompt === prompt) activePrompt = null
                return
            }
            if (recreating ||
                host !== targetHost ||
                !targetHost.isAlive ||
                targetHost.isChangingConfigurations
            ) {
                return
            }
            prompt.slot = slot
        }
        val handle = targetHost.showPrompt(
            prompt.message,
            prompt.labels,
            onSelect = { index ->
                val value = prompt.values.getOrNull(index) ?: prompt.none
                if (slot.active) completePrompt(prompt, value)
            },
            onDismiss = {
                val shouldCancel = synchronized(lock) {
                    if (!slot.active || prompt.slot !== slot) {
                        false
                    } else if (targetHost.isChangingConfigurations) {
                        recreating = true
                        slot.active = false
                        prompt.slot = null
                        false
                    } else {
                        slot.active = false
                        if (activePrompt === prompt) activePrompt = null
                        prompt.slot = null
                        true
                    }
                }
                if (shouldCancel) prompt.answer.complete(prompt.none)
            }
        )
        if (handle == null) {
            val shouldCancel = synchronized(lock) {
                slot.active = false
                if (prompt.slot === slot) prompt.slot = null
                val stillWaiting = !recreating && !targetHost.isChangingConfigurations
                if (stillWaiting && activePrompt === prompt) activePrompt = null
                stillWaiting
            }
            if (shouldCancel) prompt.answer.complete(prompt.none)
            return
        }
        val dismissImmediately = synchronized(lock) {
            val valid = !recreating &&
                slot.active &&
                prompt.slot === slot &&
                !prompt.answer.isDone &&
                !prompt.session.cancelled &&
                host === targetHost &&
                targetHost.isAlive &&
                !targetHost.isChangingConfigurations
            if (valid) {
                slot.handle = handle
                false
            } else {
                slot.active = false
                if (prompt.slot === slot) prompt.slot = null
                true
            }
        }
        if (dismissImmediately) handle.dismissSilently()
    }

    private fun <T> cancelPrompt(prompt: PendingPrompt<T>) = completePrompt(prompt, prompt.none)

    private fun <T> completePrompt(prompt: PendingPrompt<T>, value: T) {
        val handleToDismiss: PromptDialogHandle?
        synchronized(lock) {
            val slot = prompt.slot
            slot?.active = false
            handleToDismiss = slot?.handle
            prompt.slot = null
            if (activePrompt === prompt) activePrompt = null
        }
        handleToDismiss?.dismissSilently()
        prompt.answer.complete(value)
    }

    private class HandleSlot {
        @Volatile
        var handle: PromptDialogHandle? = null

        @Volatile
        var active = true
    }

    private class PendingPrompt<T>(
        val session: Session,
        val none: T,
        val message: String,
        val labels: List<String>,
        val values: List<T>
    ) {
        val answer = CompletableFuture<T>()

        @Volatile
        var slot: HandleSlot? = null

        fun completeNone() {
            answer.complete(none)
        }
    }

    /** One game launch, from the pull before boot to the push after it stops. */
    inner class Session internal constructor(private val prepare: () -> SessionSetup?) {
        private val stateLock = Any()

        @Volatile
        var cancelled = false
            private set

        @Volatile
        internal var started = false
            private set

        @Volatile
        internal var booted = false
            private set

        private val ended = AtomicBoolean(false)
        internal val done = CountDownLatch(1)
        private val doneFuture = CompletableFuture<Void?>()
        private val cancelFuture = CompletableFuture<Void?>()

        @Volatile
        private var engine: SyncEngine? = null

        @Volatile
        internal var title: SyncTitle? = null
            private set

        @Volatile
        private var launch: LaunchResult? = null

        /** The launch sync ended and said nothing is to be pushed at quit. */
        internal val launchSkipsPush: Boolean get() = launch?.pushAtQuit == false

        internal fun hasPendingWork(): Boolean = started && done.count > 0L

        internal fun isFinished(): Boolean = done.count == 0L

        /** A future that completes when this session is done or [cancelSignal] fires. */
        private fun doneOrCancel(cancelSignal: CompletableFuture<Void?>): CompletableFuture<*> =
            CompletableFuture.anyOf(doneFuture, cancelSignal)

        /**
         * Waits up to [timeoutMs] on [wait] (from [doneOrCancel]). False when the thread was
         * interrupted, with the interrupt flag set again.
         */
        private fun awaitOnce(wait: CompletableFuture<*>, timeoutMs: Long): Boolean = try {
            wait.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        /** The fragment stopped the game (or never got to start it). */
        fun cancel() {
            val unstarted: Boolean
            synchronized(stateLock) {
                cancelled = true
                unstarted = !started
            }
            cancelFuture.complete(null)
            val promptToCancel = synchronized(lock) {
                activePrompt?.takeIf { it.session === this }
            }
            if (promptToCancel != null) {
                cancelPrompt(promptToCancel)
            }
            if (unstarted) {
                gameEnded()
            }
        }

        /**
         * On the emulation thread, before the game boots: waits for any prior session's quit push,
         * runs the pull on the sync worker and waits for it. False when the game must not start
         * (the person cancelled, or the activity went away meanwhile).
         */
        fun beforeBoot(): Boolean {
            synchronized(stateLock) {
                if (cancelled || current !== this) return false
                started = true
            }
            val predecessors = predecessorsOf(this)
            if (predecessors.any { it.done.count > 0L }) {
                val prompter = Prompter(this)
                prompter.progress(Words.SAVING)
                for (prev in predecessors) {
                    val wait = prev.doneOrCancel(cancelFuture)
                    while (!cancelled && current === this && prev.done.count > 0L) {
                        if (awaitActiveHost { cancelled || current !== this } == null) return false
                        if (!awaitOnce(wait, 100L)) return false
                    }
                    if (cancelled || current !== this) return false
                }
            }
            // Also when nothing is ahead of this session: a cancel or supersede that landed
            // after `started` must not reach the worker.
            if (cancelled || current !== this) return false
            val prompter = Prompter(this)
            var pendingLaunch: java.util.concurrent.Future<LaunchResult>? = null
            val result = try {
                val future = worker.submit<LaunchResult> {
                    if (cancelled || current !== this) {
                        return@submit LaunchResult(
                            boot = false,
                            pushAtQuit = false,
                            outcome = "cancelled_before_pull"
                        )
                    }
                    val setup = prepare()
                    if (setup == null) {
                        return@submit LaunchResult(
                            boot = true,
                            pushAtQuit = false,
                            outcome = "unavailable"
                        )
                    }
                    if (!isTitleEnabled(setup.title.titleId)) {
                        return@submit LaunchResult(
                            boot = true,
                            pushAtQuit = false,
                            outcome = "disabled"
                        )
                    }
                    synchronized(stateLock) {
                        if (cancelled || current !== this || ended.get()) {
                            return@submit LaunchResult(
                                boot = false,
                                pushAtQuit = false,
                                outcome = "cancelled_before_pull"
                            )
                        }
                        title = setup.title
                        engine = setup.engine
                    }
                    val launchResult = setup.engine.launch(setup.title, prompter)
                    if (launchResult.outcome in SYNCED_OUTCOMES) {
                        onSyncSucceeded()
                    }
                    launchResult
                }
                pendingLaunch = future
                future.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                cancel()
                val hasTitle = synchronized(stateLock) { title != null }
                pendingLaunch?.cancel(false)
                log("launch sync interrupted")
                LaunchResult(boot = false, pushAtQuit = hasTitle, outcome = "interrupted")
            } catch (e: Exception) {
                log("launch sync failed: ${e.javaClass.simpleName}")
                LaunchResult(boot = true, pushAtQuit = title != null, outcome = "crash")
            } finally {
                prompter.progress("")
            }
            launch = result
            log("launch: ${result.outcome}")
            if (cancelled || current !== this) return false
            val liveHost = awaitActiveHost { cancelled }
            if (!result.boot) {
                if (!cancelled && liveHost != null) {
                    liveHost.runOnUi {
                        if (liveHost.isAlive && current === this && !cancelled) {
                            liveHost.closeEmulation()
                        }
                    }
                }
                return false
            }
            val shouldBoot = synchronized(stateLock) {
                val ok = liveHost != null && current === this && !cancelled
                if (ok) booted = true
                ok
            }
            return shouldBoot
        }

        /**
         * On the emulation thread once the game has stopped (or was never booted): flags the
         * push as waiting and queues it. Only the first call does anything.
         */
        fun gameEnded() {
            var shouldComplete = false
            synchronized(stateLock) {
                if (!ended.compareAndSet(false, true)) return
                val e = engine
                val t = title
                if (launch?.pushAtQuit != true || e == null || t == null) {
                    shouldComplete = true
                } else {
                    try {
                        e.markPushWaiting(t)
                    } catch (x: Exception) {
                        log("could not flag the push: ${x.javaClass.simpleName}")
                    }
                    try {
                        keepAlive.begin()
                        worker.execute {
                            try {
                                val result = e.quit(t)
                                log("quit: ${result.outcome}")
                                if (result.done) {
                                    onSyncSucceeded()
                                } else if (result.needsSignIn) {
                                    onSignInNeeded()
                                    onFallbackNotice(Words.signInAgain(t.name))
                                }
                                result.notice?.let { onFallbackNotice(it) }
                            } catch (x: Exception) {
                                log("quit push failed: ${x.javaClass.simpleName}")
                            } finally {
                                keepAlive.end()
                                completeDone()
                            }
                        }
                    } catch (x: Exception) {
                        log("could not queue quit push: ${x.javaClass.simpleName}")
                        keepAlive.end()
                        shouldComplete = true
                    }
                }
            }
            if (shouldComplete) {
                completeDone()
            }
        }

        /**
         * The engine and title of the open game (booted, not stopped, still the current session,
         * sync on), or null. Call with [stateLock] held.
         */
        private fun openGame(): SessionSetup? {
            val e = engine ?: return null
            val t = title ?: return null
            val open = booted && !cancelled && !ended.get() && current === this
            return if (open && isTitleEnabled(t.titleId)) SessionSetup(t, e) else null
        }

        /**
         * On the main thread when the app is back in front: queues [SyncEngine.remark] for the
         * open game and does not wait. [gameEnded] queues the quit push under the same lock, so a
         * remark queued here runs before it; one whose turn comes after the quit has begun is
         * dropped, so it never writes a mark the quit cleared (save-relay#676). A session whose
         * quit pushes nothing sends none: a mark written for it would stay after the game closed.
         */
        internal fun remark() {
            synchronized(stateLock) {
                // `launch` is final once `booted` is set, which openGame() requires.
                if (launch?.pushAtQuit != true) return
                val (t, e) = openGame() ?: return
                try {
                    worker.execute {
                        if (!cancelled && !ended.get() && current === this) {
                            log("remark: ${e.remark(t)}")
                        }
                    }
                } catch (x: RejectedExecutionException) {
                    log("could not queue remark: ${x.javaClass.simpleName}")
                }
            }
        }

        /**
         * On the main thread when the app goes to the background (#12): queues a checkpoint on the
         * worker, behind any sync in progress, and waits at most [timeoutMs] for it. Only the
         * open game (booted, not stopped, still the current session) is checkpointed. A push that
         * outlasts the wait is not stopped: it runs on, and the mark it keeps is what the next
         * start clears (save-relay#365).
         */
        fun checkpoint(timeoutMs: Long) {
            val pending = synchronized(stateLock) {
                val (t, e) = openGame() ?: return
                val queuedStamp = resumeStamp
                try {
                    keepAlive.begin()
                    worker.submit<PushResult> {
                        try {
                            if (cancelled || ended.get() || current !== this) {
                                return@submit PushResult(false, "changed")
                            }
                            val result = e.checkpoint(t, queuedStamp)
                            if (result.done) {
                                onSyncSucceeded()
                            } else if (result.needsSignIn) {
                                onSignInNeeded()
                            }
                            result.notice?.let { onFallbackNotice(it) }
                            result
                        } finally {
                            keepAlive.end()
                        }
                    }
                } catch (x: RejectedExecutionException) {
                    log("could not queue checkpoint: ${x.javaClass.simpleName}")
                    keepAlive.end()
                    return
                }
            }
            try {
                log("checkpoint: ${pending.get(timeoutMs, TimeUnit.MILLISECONDS).outcome}")
            } catch (_: TimeoutException) {
                log("checkpoint still running after ${timeoutMs}ms; it finishes in the background")
            } catch (_: ExecutionException) {
                log("checkpoint failed")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        private fun completeDone() {
            done.countDown()
            doneFuture.complete(null)
            finishSession(this)
        }
    }

    private inner class Prompter(private val session: Session) : SyncPrompter {
        override val isCancelled: Boolean get() = session.cancelled

        override fun progress(text: String) {
            val h = activeHost() ?: return
            h.runOnUi {
                if (h.isAlive) h.showProgress(text)
            }
        }

        override fun notice(text: String) {
            val signInAgain = isSignInAgainNotice(text)
            if (signInAgain) onSignInNeeded()
            if (session.cancelled) return
            val h = awaitActiveHost { session.cancelled }
            if (session.cancelled) return
            if (h == null) {
                onFallbackNotice(text)
                return
            }
            h.runOnUi {
                if (session.cancelled) return@runOnUi
                if (h.isAlive && !h.isChangingConfigurations) {
                    if (signInAgain) {
                        h.showSignInAgainNotice(text)
                    } else {
                        h.showNotice(text)
                    }
                } else {
                    onFallbackNotice(text)
                }
            }
        }

        private fun isSignInAgainNotice(text: String): Boolean {
            val name = session.title?.name
            return (name != null && text == Words.signInAgain(name)) ||
                text.startsWith(SIGN_IN_AGAIN_PREFIX)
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
            Words.conflictAsk(gameName, server, local),
            Words.CONFLICT_ANSWERS
        )

        private fun <T> ask(none: T, message: String, answers: List<Pair<String, T>>): T {
            if (session.cancelled) return none
            val prompt = PendingPrompt(
                session,
                none,
                message,
                answers.map { it.first },
                answers.map { it.second }
            )
            val initialHost: SyncHost? = synchronized(lock) {
                if (session.cancelled) return none
                val live = host?.takeIf {
                    !recreating && it.isAlive && !it.isChangingConfigurations
                }
                when {
                    live != null -> {
                        activePrompt = prompt
                        live
                    }

                    recreating || host?.isChangingConfigurations == true -> {
                        activePrompt = prompt
                        null
                    }

                    else -> return none
                }
            }
            if (initialHost != null) {
                initialHost.runOnUi { presentPrompt(initialHost, prompt) }
            }
            var recreatingSince = if (initialHost == null) System.nanoTime() else 0L
            while (true) {
                try {
                    return prompt.answer.get(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    completePrompt(prompt, none)
                    return none
                } catch (_: TimeoutException) {
                    if (session.cancelled) {
                        completePrompt(prompt, none)
                        return none
                    }
                    if (activeHost() != null) {
                        recreatingSince = 0L
                    } else if (isHostRecreating()) {
                        val now = System.nanoTime()
                        if (recreatingSince == 0L) recreatingSince = now
                        if (TimeUnit.NANOSECONDS.toMillis(now - recreatingSince) > recreateWaitMs) {
                            completePrompt(prompt, none)
                            return none
                        }
                    } else {
                        completePrompt(prompt, none)
                        return none
                    }
                }
            }
        }
    }

    companion object {
        private const val SIGN_IN_AGAIN_PREFIX = "Save sync needs you to sign in again."
        private val SYNCED_OUTCOMES = setOf("pulled", "first_sync", "pushed", "noop", "adopted")
    }
}
