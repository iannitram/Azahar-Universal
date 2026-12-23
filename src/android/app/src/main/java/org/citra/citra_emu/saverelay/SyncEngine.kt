// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

import java.io.File

/** One title the sync hooks work on: its id, the name shown to the person and its extdata ids. */
data class SyncTitle(
    val titleId: String,
    val name: String,
    val extdataIds: List<Long>,
    val exheaderRead: Boolean = true
) {
    val manifestJson: String get() = SaveMap.relayManifestJson(titleId, name)
}

/** The person's answer when another device has the game open. */
enum class HeldChoice { CHECK_AGAIN, PLAY_ANYWAY, CANCEL }

/** The person's answer when this device's save and the service's both changed. */
enum class ConflictChoice { KEEP_SERVER, KEEP_LOCAL, CANCEL }

/**
 * What the person sees during a sync. The app shows it on the game's loading screen and in
 * dialogs (`SaveSync`); tests answer it. The ask methods block the sync's worker thread until
 * the person answers, and are never called on the main thread.
 */
interface SyncPrompter {
    /** True once the person has stopped the game; the sync then skips work they no longer need. */
    val isCancelled: Boolean get() = false

    /** A line on the "syncing" screen; an empty string clears it. */
    fun progress(text: String)

    /** A short plain message that does not need an answer. */
    fun notice(text: String)

    fun askHeld(gameName: String, device: String, since: String): HeldChoice

    fun askConflict(gameName: String, server: RelaySide?, local: RelaySide?): ConflictChoice
}

/** How a launch sync ended. */
data class LaunchResult(
    /** Start the game (false: the person cancelled). */
    val boot: Boolean,
    /** Push when the game quits: false when sync was not set up or nothing was started. */
    val pushAtQuit: Boolean,
    /** What happened, for the log and tests; never shown as is. */
    val outcome: String
)

/** How a quit or checkpoint push ended. */
data class PushResult(
    val done: Boolean,
    val outcome: String,
    val mirrorPending: Boolean = false,
    val notice: String? = null,
    val needsSignIn: Boolean = false
)

/** How a manual per-game "Sync now" ended (S2). */
data class SyncNowResult(
    val ok: Boolean,
    val outcome: String,
    val notice: String? = null,
    val needsSignIn: Boolean = false
)

/**
 * The sync hooks' decisions, kept free of Android so they run in JVM tests (#4).
 *
 * save-relay reads and writes plain folders, while Azahar's saves are in the Storage Access
 * Framework tree the player picked; so each sync copies the title's save set ([SaveMap.localFiles])
 * into this title's own folder under [workDir] (`<title id>/saves/`, the same folder every time,
 * which save-relay remembers as the title's saves folder), runs save-relay on that copy and, after
 * a pull, writes what it received back with [SaveMap.writeSave] (staged, hash-checked, swapped in
 * whole). A sync that fails or is cut short therefore never leaves a half-written save in the
 * user folder.
 *
 * The moments follow save-relay's `docs/android.md` ("When a phone app pulls and pushes"):
 * - [launch], before the game boots: a push first when an earlier quit's push did not finish
 *   ([pushWaitingFile]), then the pull, which writes this device's open-elsewhere mark;
 * - [quit], after the game has stopped: the push that clears the mark, flagged as waiting until
 *   it succeeds, so the next [launch] pushes first;
 * - [checkpoint], when the app goes to the background: a push that keeps the mark (#12);
 * - [remark], when the app is back in front: the mark a checkpoint could not write is written
 *   (save-relay#676).
 *
 * A conflict in [launch] or [syncNow] is settled by save-relay's shared rule
 * ([RelayClient.resolveConflict], #6): a title's first sync on this device (no sync history in
 * save-relay for it) prefers the service's copy, later the newer copy wins, and the other copy
 * stays a backup. Only when the rule cannot decide is the person asked
 * ([SyncPrompter.askConflict]). A push never resolves one: [quit] and [checkpoint] leave both
 * copies as they are for the next sync.
 *
 * Calls are not thread-safe: the app runs them one at a time on one worker (`SaveSync`).
 */
class SyncEngine(
    private val relay: RelayClient,
    private val fs: SaveFs,
    private val workDir: File,
    private val log: (String) -> Unit = {},
    /**
     * How many times the app has come back to the front (#38). A checkpoint reads it around its
     * copy: a different value means the person resumed the game while the copy was running, so the
     * copy may be half old and half new and is discarded. Defaults to a constant so callers that
     * do not track resumes (tests, older call sites) are unchanged.
     */
    private val resumeStamp: () -> Long = { 0L }
) {
    fun titleDir(title: SyncTitle): File = File(workDir, title.titleId)

    /** The copy of the title's save set save-relay works on. */
    fun savesDir(title: SyncTitle): File = File(titleDir(title), "saves")

    /** Written when a quit's push starts, removed when it succeeds. */
    fun pushWaitingFile(title: SyncTitle): File = File(titleDir(title), "push-waiting")

    fun pushWaiting(title: SyncTitle): Boolean = pushWaitingFile(title).isFile

    /** Marks a quit push as waiting; called as soon as the game has stopped, before the push. */
    fun markPushWaiting(title: SyncTitle) {
        val flag = pushWaitingFile(title)
        flag.parentFile?.mkdirs()
        if (!flag.isFile) flag.writeText("${title.titleId}\n")
    }

    private fun clearPushWaiting(title: SyncTitle) {
        pushWaitingFile(title).delete()
    }

    /**
     * Written when a checkpoint fails; cleared by a later push or shown and removed at launch
     * (#12, #55).
     */
    fun checkpointFailedFile(title: SyncTitle): File = File(titleDir(title), "checkpoint-failed")

    /**
     * Before the game boots: brings the save on this device up to date. Always returns
     * [LaunchResult.boot] true unless the person cancelled; offline, failures and refusals start
     * the game on this device's save with a notice (M6). A title never started here with no save
     * on the service gets its open-elsewhere mark written by a checkpoint before it boots (#31).
     */
    fun launch(title: SyncTitle, ui: SyncPrompter): LaunchResult {
        // A failed background checkpoint left a flag. Its notice is decided after this launch's
        // own sync, because that sync may already have uploaded the change (#44, #55). The flag
        // stays on disk until a notice is decided so a throw, process kill or unreadable folder
        // never drops the reminder.
        val failedFlag = checkpointFailedFile(title)
        val checkpointFailed = failedFlag.isFile
        var pushed = false
        val result = syncAtLaunch(title, ui) { pushed = true }
        if (checkpointFailed && result.outcome != "unreadable") {
            when {
                // The launch's own pull or push found or put this device's save on the service.
                pushed || result.outcome in setOf("pushed", "noop", "adopted") ->
                    ui.notice(Words.checkpointUploaded(title.name))

                // The service's copy replaced this one; the conflict notices already said so.
                result.outcome in setOf("pulled", "first_sync") -> Unit

                else -> ui.notice(Words.checkpointFailed(title.name))
            }
            failedFlag.delete()
        }
        return result
    }

    private fun syncAtLaunch(
        title: SyncTitle,
        ui: SyncPrompter,
        onPushed: () -> Unit = {}
    ): LaunchResult {
        try {
            tidy(title)
        } catch (e: Exception) {
            log("tidy failed: ${e.javaClass.simpleName}")
            ui.notice(Words.couldNotRead(title.name))
            return LaunchResult(boot = true, pushAtQuit = false, outcome = "unreadable")
        }

        if (pushWaiting(title)) {
            ui.progress(Words.UPLOADING_LAST)
            val first = push(title, checkpoint = false, ui = ui)
            log("push first: ${first.outcome}")
            if (first.outcome == "not_set_up") return inert()
            if (first.done) onPushed()
        }

        if (!AzaharLayout.hasMetadata(fs, title.titleId)) return notStartedYet(title, ui)
        val unformatted = title.extdataIds.firstOrNull { e ->
            AzaharLayout.extdataDir(fs, e)?.let { !AzaharLayout.hasExtdataMetadata(fs, it) } == true
        }
        if (unformatted != null) {
            ui.notice(Words.extdataNotSetUp(title.name))
            return LaunchResult(boot = true, pushAtQuit = true, outcome = "extdata_unformatted")
        }

        var resolve: String? = null
        var firstSync = false
        while (true) {
            ui.progress(Words.SYNCING)
            val answer = try {
                stage(title)
                RelayAnswer.parse(relay.pull(title.manifestJson, savesDir(title).path, resolve))
            } catch (e: Exception) {
                log("pull failed: ${e.javaClass.simpleName}")
                RelayAnswer(ok = false, errorCode = "io", errorMessage = e.message)
            }
            if (!answer.ok) return failed(title, ui, answer)
            when (answer.action) {
                "pulled" -> {
                    val applied = apply(title, ui, firstSync, answer)
                    if (!applied) {
                        return LaunchResult(true, false, "write_failed")
                    }
                    clearPushWaiting(title)
                    return LaunchResult(true, true, if (firstSync) "first_sync" else "pulled")
                }

                "noop", "adopted", "pushed" -> {
                    clearPushWaiting(title)
                    if (answer.action == "pushed" && answer.mirrorPending) {
                        ui.notice(Words.mirrorPending(title.name))
                    }
                    return LaunchResult(true, true, answer.action.orEmpty())
                }

                "offline" -> {
                    ui.notice(Words.offline(title.name))
                    return LaunchResult(true, true, "offline")
                }

                "held" -> when (
                    ui.askHeld(title.name, answer.heldDevice ?: "", answer.heldSince ?: "")
                ) {
                    HeldChoice.CHECK_AGAIN -> continue

                    HeldChoice.PLAY_ANYWAY -> {
                        ui.notice(Words.playingAnyway(title.name))
                        return LaunchResult(true, true, "held_play_anyway")
                    }

                    HeldChoice.CANCEL -> return LaunchResult(false, false, "held_cancel")
                }

                "conflict" -> {
                    if (resolve != null) {
                        // save-relay settles a resolved conflict; a second one is not expected.
                        ui.notice(Words.failed(title.name, answer.message))
                        return LaunchResult(true, true, "conflict_again")
                    }
                    // No revision on this side: this title has no sync history here yet.
                    val noHistory = answer.local?.revision == null
                    if (ui.isCancelled) {
                        // Stopped during the pull: skip the resolving pull and apply. The quit
                        // push still runs and clears the mark that pull wrote.
                        val outcome =
                            if (noHistory) "cancelled_first_sync" else "cancelled_conflict"
                        return LaunchResult(false, true, outcome)
                    }
                    val ruled = sharedRule(answer)
                    resolve = ruled ?: when (
                        ui.askConflict(title.name, answer.server, answer.local)
                    ) {
                        ConflictChoice.KEEP_SERVER -> KEEP_SERVER

                        ConflictChoice.KEEP_LOCAL -> KEEP_LOCAL

                        ConflictChoice.CANCEL -> return LaunchResult(
                            false,
                            false,
                            "conflict_cancel"
                        )
                    }
                    // A first sync that keeps the service's copy has its own notice (`apply`).
                    firstSync = noHistory && resolve == KEEP_SERVER
                    if (ruled != null && !firstSync) {
                        ui.notice(Words.conflictKept(title.name, ruled == KEEP_LOCAL))
                    }
                }

                else -> {
                    ui.notice(Words.failed(title.name, answer.message))
                    return LaunchResult(true, true, "unknown_${answer.action}")
                }
            }
        }
    }

    /**
     * Manual per-game sync from the game menu (S2) while the game is not running:
     * reconciles pending work, flushes any waiting push, pulls, and pushes so any local
     * changes upload and the open-elsewhere mark is cleared. save-relay's shared rule settles a
     * conflict; when it cannot, the person is asked, and with no answer nothing is changed.
     */
    fun syncNow(title: SyncTitle, ui: SyncPrompter): SyncNowResult {
        try {
            tidy(title)
        } catch (e: Exception) {
            log("syncNow tidy failed: ${e.javaClass.simpleName}")
            val text = Words.couldNotRead(title.name)
            ui.notice(text)
            return SyncNowResult(ok = false, outcome = "unreadable", notice = text)
        }

        if (pushWaiting(title)) {
            ui.progress(Words.UPLOADING_LAST)
            val first = push(title, checkpoint = false, ui = ui)
            log("syncNow push first: ${first.outcome}")
            if (first.outcome == "not_set_up") {
                return SyncNowResult(ok = false, outcome = "not_set_up")
            }
            if (first.needsSignIn) {
                val text = Words.signInAgainManual(title.name)
                ui.notice(text)
                return SyncNowResult(
                    ok = false,
                    outcome = "reauth_needed",
                    notice = text,
                    needsSignIn = true
                )
            }
        }

        if (!AzaharLayout.hasMetadata(fs, title.titleId)) {
            val status = try {
                stage(title)
                RelayAnswer.parse(relay.status(title.manifestJson, savesDir(title).path))
            } catch (_: Exception) {
                RelayAnswer(ok = false, errorCode = "io")
            }
            if (status.notSetUp) return SyncNowResult(ok = false, outcome = "not_set_up")
            if (!status.ok) {
                val text = if (status.needsSignIn) {
                    Words.signInAgainManual(title.name)
                } else {
                    Words.syncNowFailed(title.name, status.errorMessage)
                }
                ui.notice(text)
                return SyncNowResult(
                    ok = false,
                    outcome = "error_${status.errorCode}",
                    notice = text,
                    needsSignIn = status.needsSignIn
                )
            }
            val text = when {
                status.action == "offline" -> Words.offlineManual(title.name)
                status.server != null -> Words.startOnceFirst(title.name)
                else -> Words.nothingToSync(title.name)
            }
            ui.notice(text)
            return SyncNowResult(
                ok = status.action != "offline",
                outcome = if (status.action == "offline") "offline" else "not_started_yet",
                notice = text
            )
        }

        val unformatted = title.extdataIds.firstOrNull { e ->
            AzaharLayout.extdataDir(fs, e)?.let { !AzaharLayout.hasExtdataMetadata(fs, it) } == true
        }
        if (unformatted != null) {
            val text = Words.extdataNotSetUp(title.name)
            ui.notice(text)
            return SyncNowResult(ok = false, outcome = "extdata_unformatted", notice = text)
        }

        var resolve: String? = null
        var firstSync = false
        var appliedPull = false
        var mirrorPendingNotified = false
        val capturedNotices = mutableListOf<String>()
        val recordingUi = object : SyncPrompter by ui {
            override fun notice(text: String) {
                capturedNotices += text
                ui.notice(text)
            }
        }
        while (true) {
            ui.progress(Words.SYNCING)
            val answer = try {
                stage(title)
                RelayAnswer.parse(relay.pull(title.manifestJson, savesDir(title).path, resolve))
            } catch (e: Exception) {
                log("syncNow pull failed: ${e.javaClass.simpleName}")
                RelayAnswer(ok = false, errorCode = "io", errorMessage = e.message)
            }
            if (!answer.ok) {
                if (answer.notSetUp) return SyncNowResult(ok = false, outcome = "not_set_up")
                val text = if (answer.needsSignIn) {
                    Words.signInAgainManual(title.name)
                } else {
                    Words.syncNowFailed(title.name, answer.errorMessage)
                }
                ui.notice(text)
                return SyncNowResult(
                    ok = false,
                    outcome = "error_${answer.errorCode}",
                    notice = text,
                    needsSignIn = answer.needsSignIn
                )
            }
            when (answer.action) {
                "pulled" -> {
                    val applied = apply(title, recordingUi, firstSync, answer)
                    if (!applied) {
                        return SyncNowResult(
                            ok = false,
                            outcome = "write_failed",
                            notice = capturedNotices.lastOrNull() ?: Words.notWritten(title.name)
                        )
                    }
                    appliedPull = true
                    break
                }

                "noop", "adopted", "pushed" -> {
                    if (answer.action == "pushed" && answer.mirrorPending) {
                        mirrorPendingNotified = true
                        recordingUi.notice(Words.mirrorPending(title.name))
                    }
                    break
                }

                "offline" -> {
                    val text = Words.offlineManual(title.name)
                    ui.notice(text)
                    return SyncNowResult(ok = false, outcome = "offline", notice = text)
                }

                "held" -> {
                    val text = Words.heldManual(title.name, answer.heldDevice)
                    ui.notice(text)
                    return SyncNowResult(ok = false, outcome = "held", notice = text)
                }

                "conflict" -> {
                    if (resolve != null) {
                        val text = Words.syncNowFailed(title.name, answer.message)
                        ui.notice(text)
                        return SyncNowResult(ok = false, outcome = "conflict_again", notice = text)
                    }
                    val ruled = sharedRule(answer)
                    resolve = ruled ?: when (
                        ui.askConflict(title.name, answer.server, answer.local)
                    ) {
                        ConflictChoice.KEEP_SERVER -> KEEP_SERVER

                        ConflictChoice.KEEP_LOCAL -> KEEP_LOCAL

                        ConflictChoice.CANCEL -> {
                            val text = Words.conflictUndecided(title.name)
                            ui.notice(text)
                            return SyncNowResult(
                                ok = false,
                                outcome = "conflict_cancel",
                                notice = text
                            )
                        }
                    }
                    firstSync = answer.local?.revision == null && resolve == KEEP_SERVER
                    if (ruled != null && !firstSync) {
                        recordingUi.notice(Words.conflictKept(title.name, ruled == KEEP_LOCAL))
                    }
                }

                else -> {
                    val text = Words.syncNowFailed(title.name, answer.message)
                    ui.notice(text)
                    return SyncNowResult(
                        ok = false,
                        outcome = "unknown_${answer.action}",
                        notice = text
                    )
                }
            }
        }

        // Mark push-waiting before the follow-up push so a network drop after pull never leaves
        // the open-elsewhere mark dangling without a queued push on the next launch.
        markPushWaiting(title)
        val pushUi = if (mirrorPendingNotified) null else recordingUi
        val pushed = push(title, checkpoint = false, ui = pushUi)
        if (pushed.done) {
            checkpointFailedFile(title).delete()
            val notice = capturedNotices.firstOrNull() ?: Words.syncedNow(title.name)
            if (capturedNotices.isEmpty()) ui.notice(notice)
            return SyncNowResult(ok = true, outcome = pushed.outcome, notice = notice)
        }
        if (pushed.needsSignIn) {
            val text = Words.signInAgainManual(title.name)
            ui.notice(text)
            return SyncNowResult(
                ok = false,
                outcome = "reauth_needed",
                notice = text,
                needsSignIn = true
            )
        }
        val text = when {
            pushed.outcome == "deferred" -> Words.offlineManual(title.name)
            appliedPull -> Words.syncNowPartial(title.name)
            else -> Words.syncNowFailed(title.name, null)
        }
        ui.notice(text)
        return SyncNowResult(ok = false, outcome = pushed.outcome, notice = text)
    }

    /** After the game stopped: the push that clears the mark (M3, M4). */
    fun quit(title: SyncTitle, ui: SyncPrompter? = null): PushResult {
        markPushWaiting(title)
        val result = push(title, checkpoint = false, ui = ui)
        if (result.done) checkpointFailedFile(title).delete()
        return result
    }

    /**
     * When the app goes to the background with the game open: a push that keeps the mark (#12,
     * called by `SaveSync` when the emulation screen stops). A failure leaves the mark and the
     * local save as they were and is noticed at the next launch; a later success clears it.
     *
     * A copy the emulator may have written during is discarded instead of pushed (#38): the
     * checkpoint then neither writes nor removes the checkpoint-failed flag, so the next quit push
     * (which the still-running game makes) uploads the save ([PushResult.outcome] `"changed"`).
     */
    fun checkpoint(
        title: SyncTitle,
        queuedStamp: Long = resumeStamp(),
        ui: SyncPrompter? = null
    ): PushResult {
        val result = push(title, checkpoint = true, queuedStamp = queuedStamp, ui = ui)
        val failed = checkpointFailedFile(title)
        if (result.done) {
            failed.delete()
        } else if (result.outcome != "not_set_up" && result.outcome != "changed") {
            failed.parentFile?.mkdirs()
            failed.writeText("${title.titleId}\n")
        }
        return result
    }

    /**
     * When the app is back in front with the game open: writes back this device's open-elsewhere
     * mark if a checkpoint could not (save-relay#676). Answers `nothing_to_do`, `kept`,
     * `elsewhere`, `moved_on` or an error code, after which the mark stays waiting for the next
     * try. It never throws and tells the person nothing.
     */
    fun remark(title: SyncTitle): String {
        val answer = try {
            RelayAnswer.parse(relay.remark(AzaharLayout.relayGame(title.titleId)))
        } catch (e: Exception) {
            log("remark failed: ${e.javaClass.simpleName}")
            return "io"
        }
        return if (answer.ok) answer.outcome ?: "unreadable" else answer.errorCode ?: "error"
    }

    private fun push(
        title: SyncTitle,
        checkpoint: Boolean,
        queuedStamp: Long = resumeStamp(),
        ui: SyncPrompter? = null
    ): PushResult {
        val answer = try {
            if (checkpoint) {
                // #38: a checkpoint runs while the game is open, so it must not tidy: tidy
                // touches pending extdata and user/ on disk. A resume since the checkpoint was
                // queued means the game is already back and the copy would be torn: check it
                // first, touching nothing.
                if (resumeStamp() != queuedStamp) {
                    log("checkpoint discarded: the game resumed since it was queued")
                    return PushResult(false, "changed")
                }
                // #38, #61: a checkpoint must not upload while some pending extdata is ready to
                // reconcile with a newly created folder: the quit push handles it once the game
                // stops. Pending data without its folder does not block.
                if (SaveMap.readyPendingExtdata(fs, title.titleId, title.extdataIds).isNotEmpty()) {
                    log("checkpoint discarded: pulled extdata is ready to install")
                    return PushResult(false, "changed")
                }
                if (!stageConsistent(title, queuedStamp)) {
                    log("checkpoint discarded: the game resumed or wrote during the copy")
                    return PushResult(false, "changed")
                }
            } else {
                tidy(title)
                stage(title)
            }
            val dir = savesDir(title).path
            RelayAnswer.parse(
                if (checkpoint) {
                    relay.checkpoint(title.manifestJson, dir, null)
                } else {
                    relay.push(title.manifestJson, dir, null)
                }
            )
        } catch (e: Exception) {
            log("push failed: ${e.javaClass.simpleName}")
            return PushResult(false, "io")
        }
        return when {
            answer.notSetUp -> {
                clearPushWaiting(title)
                PushResult(false, "not_set_up")
            }

            !answer.ok -> PushResult(
                done = false,
                outcome = answer.errorCode ?: "error",
                needsSignIn = answer.needsSignIn
            )

            answer.synced -> {
                if (!checkpoint) clearPushWaiting(title)
                val notice = if (answer.mirrorPending) Words.mirrorPending(title.name) else null
                notice?.let { ui?.notice(it) }
                PushResult(true, answer.action.orEmpty(), answer.mirrorPending, notice)
            }

            // `deferred` (offline) and `conflict` keep the flag: the next start pushes first and
            // a conflict is settled there, where the person can be asked.
            else -> PushResult(false, answer.action ?: "unknown")
        }
    }

    /**
     * Copies the title's save set into [savesDir] and says whether the copy is a consistent
     * snapshot (#38): the resume stamp and a cheap picture of the SOURCE files must be the same
     * before and after the copy, meaning neither a resume nor the emulator wrote meanwhile. The
     * stamp is [queuedStamp], read when the checkpoint was queued: a resume since then means the
     * game had already come back before the copy started, so nothing is staged. A torn copy is
     * deleted before it can be pushed. No lock is held across the copy.
     */
    private fun stageConsistent(title: SyncTitle, queuedStamp: Long): Boolean {
        if (resumeStamp() != queuedStamp) return false
        val before = sourceFingerprint(title)
        stage(title)
        if (
            resumeStamp() == queuedStamp &&
            SaveMap.readyPendingExtdata(fs, title.titleId, title.extdataIds).isEmpty() &&
            sourceFingerprint(title) == before
        ) {
            return true
        }
        savesDir(title).deleteRecursively()
        return false
    }

    /** A picture of the source save set: each file's path, size, mtime and hash. */
    private fun sourceFingerprint(title: SyncTitle): String =
        SaveMap.localFiles(fs, title.titleId, title.extdataIds)
            .joinToString("\n") { (entry, _) ->
                "${entry.path}|${entry.size}|${entry.mtime}|${entry.sha256}"
            }

    /**
     * Finishes a pull that was cut short and reconciles pending extdata: installs it into a newly
     * formatted empty `user/` folder, or keeps the game's data and discards pending when the game
     * has already written files there (#61).
     */
    private fun tidy(title: SyncTitle) {
        SaveMap.recover(fs, title.titleId, title.extdataIds)
        SaveMap.retryPendingExtdata(fs, title.titleId, title.extdataIds, keepExisting = true)
    }

    /**
     * The game has never made its save here: Azahar would format it at the first boot and delete
     * anything pulled before (#22's rule), so nothing is pulled. When the service has a save for
     * it, the person is told to start the game once and then again.
     */
    private fun notStartedYet(title: SyncTitle, ui: SyncPrompter): LaunchResult {
        val status = try {
            stage(title)
            RelayAnswer.parse(relay.status(title.manifestJson, savesDir(title).path))
        } catch (e: Exception) {
            RelayAnswer(ok = false, errorCode = "io")
        }
        if (status.notSetUp) return inert()
        if (!status.ok) return failed(title, ui, status)
        if (status.action == "offline") {
            ui.notice(Words.offline(title.name))
            return LaunchResult(boot = true, pushAtQuit = true, outcome = "offline")
        }
        if (status.server != null) {
            ui.notice(Words.startOnceFirst(title.name))
        } else {
            // No save on the service either: a checkpoint push writes this device's
            // open-elsewhere mark before the game starts (#31) without writing checkpoint-failed.
            val marked = push(title, checkpoint = true, ui = ui)
            if (marked.outcome == "not_set_up") return inert()
            if (marked.needsSignIn) ui.notice(Words.signInAgain(title.name))
        }
        return LaunchResult(boot = true, pushAtQuit = true, outcome = "not_started_yet")
    }

    /**
     * The title's backups, newest first, for the game's menu (#6); null when they cannot be read.
     */
    fun backups(title: SyncTitle): List<Backup>? = try {
        BackupList.parse(relay.history(AzaharLayout.relayGame(title.titleId)))
    } catch (e: Exception) {
        log("history failed: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Puts backup [entry] back as the title's newest save (#6): the save set is staged as a launch
     * would stage it, save-relay's `restore` replaces it (keeping the replaced save, and unsynced
     * local changes, as backups), and the restored files are written back like a pull's. False
     * when save-relay refused or the save could not be written; the save here is then unchanged.
     */
    fun restoreBackup(title: SyncTitle, entry: String, ui: SyncPrompter): Boolean {
        val answer = try {
            tidy(title)
            stage(title)
            RelayAnswer.parse(relay.restore(title.manifestJson, savesDir(title).path, entry))
        } catch (e: Exception) {
            log("restore failed: ${e.javaClass.simpleName}")
            RelayAnswer(ok = false, errorCode = "io")
        }
        if (!answer.ok) {
            ui.notice(
                if (answer.needsSignIn) {
                    Words.signInAgain(title.name)
                } else {
                    Words.restoreFailed(title.name, answer.errorMessage)
                }
            )
            return false
        }
        if (!apply(title, ui, firstSync = false, answer = answer)) return false
        clearPushWaiting(title)
        checkpointFailedFile(title).delete()
        ui.notice(Words.restored(title.name))
        return true
    }

    /** The shared rule's resolve for a conflict [answer]; null means ask the person. */
    private fun sharedRule(answer: RelayAnswer): String? = try {
        Conflict.choice(relay.resolveConflict(answer.report))
    } catch (e: Exception) {
        log("resolveConflict failed: ${e.javaClass.simpleName}")
        null
    }

    private fun inert() = LaunchResult(boot = true, pushAtQuit = false, outcome = "not_set_up")

    private fun failed(title: SyncTitle, ui: SyncPrompter, answer: RelayAnswer): LaunchResult {
        if (answer.notSetUp) return inert()
        ui.notice(
            if (answer.needsSignIn) {
                Words.signInAgain(title.name)
            } else {
                Words.failed(title.name, answer.errorMessage)
            }
        )
        return LaunchResult(boot = true, pushAtQuit = true, outcome = "error_${answer.errorCode}")
    }

    /** Writes what the pull put in the staged copy into the user folder, whole or not at all. */
    private fun apply(
        title: SyncTitle,
        ui: SyncPrompter,
        firstSync: Boolean,
        answer: RelayAnswer
    ): Boolean {
        try {
            val incoming = stagedFiles(savesDir(title))
            incoming.forEach { AzaharLayout.requireSafeRelative(it.path) }
            val expectedIds = title.extdataIds
            // When the exheader could not be read (e.g. fd:// launches), incoming extdata for
            // an unknown id without an existing folder may wait in pending; existing user/ folders
            // and readable exheaders never accept unexpected extdata ids.
            val pendingOnlyIds = if (title.exheaderRead) {
                emptyList()
            } else {
                incoming.filter { it.path.startsWith(SaveMap.EXTDATA_PREFIX) }
                    .map { AzaharLayout.extdataIdOf(it.path) }
                    .filter { it !in expectedIds && AzaharLayout.extdataDir(fs, it) == null }
                    .distinct()
            }
            val result = SaveMap.writeSave(
                fs,
                title.titleId,
                incoming,
                expectedIds,
                pendingOnlyIds
            )
            if (firstSync) ui.notice(Words.firstSync(title.name, answer.server?.device))
            result.note(title.name)?.let { ui.notice(it) }
            return true
        } catch (e: SaveNotFormattedException) {
            ui.notice(Words.startOnceFirst(title.name))
        } catch (e: Exception) {
            log("write failed: ${e.javaClass.simpleName}")
            ui.notice(Words.notWritten(title.name))
        }
        return false
    }

    /** Copies the title's save set out of the user folder into [savesDir], replacing it. */
    private fun stage(title: SyncTitle) {
        val dir = savesDir(title)
        dir.deleteRecursively()
        dir.mkdirs()
        for ((entry, source) in SaveMap.localFiles(fs, title.titleId, title.extdataIds)) {
            val target = File(dir, entry.path)
            target.parentFile?.mkdirs()
            fs.openInput(source).use { input -> target.outputStream().use { input.copyTo(it) } }
            target.setLastModified(entry.mtime * 1000)
        }
    }

    companion object {
        const val KEEP_SERVER = "keep-server"
        const val KEEP_LOCAL = "keep-local"

        /**
         * The save set save-relay left in [dir]: its `savedata/` and `extdata/` files, with
         * save-relay's own `.save-relay-` files left out.
         */
        fun stagedFiles(dir: File): List<IncomingFile> = dir.walkTopDown()
            .filter { it.isFile }
            .map { it to it.relativeTo(dir).invariantSeparatorsPath }
            .filter { (_, rel) ->
                (
                    rel.startsWith(
                        SaveMap.SAVEDATA_PREFIX
                    ) || rel.startsWith(SaveMap.EXTDATA_PREFIX)
                    ) &&
                    rel.split('/').none { it.startsWith(SaveMap.RESERVED_PREFIX) }
            }
            .map { (file, rel) ->
                IncomingFile(rel, file.length(), file.inputStream().use { SaveMap.sha256(it) }) {
                    file.inputStream()
                }
            }
            .sortedWith(compareBy(SaveMap.pathOrder) { it.path })
            .toList()
    }
}

/**
 * What the person reads. Plain words, no codes (M6); the design pass (#10) owns the final text
 * and moves it into string resources.
 */
object Words {
    const val SYNCING = "Syncing your save…"
    const val UPLOADING_LAST = "Uploading the save from your last session…"
    const val SAVING = "Saving your game to the cloud…"

    fun offline(game: String) = "No connection: $game starts on the save on this device. " +
        "It uploads when you quit with a connection."

    fun failed(game: String, why: String?) =
        "Couldn't sync $game" + (why?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".") +
            " It starts on the save on this device."

    fun signInAgain(game: String) =
        "Save sync needs you to sign in again. $game starts on the save on this device."

    fun playingAnyway(game: String) =
        "$game is open on another device. Its save there is not loaded here; " +
            "if both change, the newer save is kept and the other is saved as a backup."

    fun startOnceFirst(game: String) =
        "$game has a synced save. Start it once here and quit, so Azahar sets up its save; " +
            "the synced save then loads the next time you start it."

    fun extdataNotSetUp(game: String) =
        "$game's extra data isn't set up on this device yet, so its save was not synced. " +
            "It starts on the save on this device."

    fun firstSync(game: String, device: String?) =
        "Loaded $game's save" + (device?.takeIf { it.isNotBlank() }?.let { " from $it" } ?: "") +
            ". The save that was on this device is kept as a backup."

    fun notWritten(game: String) =
        "Couldn't write the synced save of $game; the save on this device is unchanged. " +
            "The synced save stays on the service until your next quit moves it to backups."

    fun checkpointFailed(game: String) =
        "Couldn't upload $game's save when you left it. The save on this device is unchanged " +
            "and uploads the next time you quit with a connection."

    fun checkpointUploaded(game: String) = "$game's save from when you left it is uploaded now."

    fun couldNotRead(game: String) = "Couldn't read $game's save folder, so it was not synced. " +
        "It starts on the save on this device."

    fun conflictUndecided(game: String) =
        "$game's save changed both here and on the service, so nothing was changed. " +
            "Start the game or sync again to choose which save to keep."

    fun conflictAsk(game: String, server: RelaySide?, local: RelaySide?) =
        "$game's save changed both here and on " +
            "${server?.device?.ifBlank { null } ?: "another device"} since the last sync." +
            (server?.time?.takeIf { it.isNotBlank() }?.let { "\nSynced save: $it" } ?: "") +
            (local?.time?.takeIf { it.isNotBlank() }?.let { "\nThis device: $it" } ?: "") +
            "\nThe one you don't keep is saved as a backup."

    val CONFLICT_ANSWERS = listOf(
        "Keep synced save" to ConflictChoice.KEEP_SERVER,
        "Keep this device's" to ConflictChoice.KEEP_LOCAL,
        "Cancel" to ConflictChoice.CANCEL
    )

    fun conflictKept(game: String, keptLocal: Boolean): String = if (keptLocal) {
        "Both changed: $game's save from this device is newer, so it is kept. " +
            "The save from the service is kept as a backup."
    } else {
        // The service's copy is also kept on a tie, so this does not say it is newer.
        "Both changed: $game's save from the service is kept, as the one on this device " +
            "is not newer. The save from this device is kept as a backup."
    }

    fun restored(game: String) =
        "Restored $game's backup. The save it replaced is kept as a backup."

    fun restoreFailed(game: String, why: String?): String {
        val detail = why?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "."
        return "Couldn't restore $game's backup$detail The save on this device is unchanged."
    }

    fun restoreAsk(game: String, backup: String) =
        "Restore $game's save from $backup? The save on this device is replaced, and the one " +
            "it replaces is kept as a backup."

    fun backupsFailed(game: String) = "Couldn't read $game's backups."

    fun noBackups(game: String) = "$game has no backups yet."

    fun mirrorPending(game: String) =
        "$game's save is uploaded, but your second cloud is behind and will catch up next time."

    fun skippedUnsafeTitle(game: String, reason: String) = "Save sync is skipped for $game. $reason"

    fun syncedNow(game: String) = "$game's save is up to date."

    fun offlineManual(game: String) = "No connection: couldn't sync $game right now."

    fun signInAgainManual(game: String) = "Save sync needs you to sign in again to sync $game."

    fun heldManual(game: String, device: String?): String {
        val where = device?.takeIf { it.isNotBlank() } ?: "another device"
        return "$game is open on $where. Close it there before syncing here."
    }

    fun nothingToSync(game: String) = "$game has no save to sync yet."

    fun syncNowBusy(game: String) = "Close the running game before syncing $game."

    fun syncNowFailed(game: String, why: String?): String {
        val detail = why?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "."
        return "Couldn't sync $game$detail The save on this device is unchanged."
    }

    fun syncNowPartial(game: String) =
        "Loaded $game's save, but couldn't finish updating the service. " +
            "It will finish syncing next time."
}
