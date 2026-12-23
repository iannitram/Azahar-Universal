// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).
//
// Synthetic files, an invented title id and invented devices only: no real save, extdata, game
// file or key (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val user by lazy { tmp.newFolder("user") }
    private val work by lazy { tmp.newFolder("work") }
    private val fs by lazy { FileSaveFs(user) }

    private val id = "0004000000f0e100"
    private val extId = 0xf0e1L
    private val title = SyncTitle(id, "Example Game", listOf(extId))
    private val data = AzaharLayout.dataDir(id)
    private val save = AzaharLayout.saveDir(id)
    private val ext = "${AzaharLayout.EXTDATA_ROOT}/0000F0E1"

    private val consoleSave = "console progress".toByteArray()
    private val consoleExt = "console extdata".toByteArray()
    private val freshSave = "fresh empty save".toByteArray()

    private val service = FakeService()
    private val relay = FakeRelay(service)
    private val engine by lazy { SyncEngine(relay, fs, work) }

    private fun put(rel: String, bytes: ByteArray) {
        File(user, rel).also {
            it.parentFile!!.mkdirs()
            it.writeBytes(bytes)
        }
    }

    private fun read(rel: String) = File(user, rel).readBytes()

    /** Azahar after one boot: the save's metadata, a fresh save and the extdata folder. */
    private fun bootedOnce(saveBytes: ByteArray = freshSave) {
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16) { it.toByte() })
        put("$save/main", saveBytes)
        put("$ext/metadata", ByteArray(16) { (it + 1).toByte() })
        put("$ext/icon", ByteArray(8) { 3 })
    }

    private fun consoleHasPushed() = service.pushFrom(
        "console",
        mapOf("savedata/main" to consoleSave, "extdata/0000f0e1/a.dat" to consoleExt)
    )

    @Test
    fun aSyntheticSaveRoundTripsFromLaunchToClose() {
        consoleHasPushed()
        bootedOnce()
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("first_sync", launch.outcome)
        assertArrayEquals(consoleSave, read("$save/main"))
        assertArrayEquals(consoleExt, read("$ext/user/a.dat"))
        // The fresh save this device made is kept as a backup, not pushed over the console's.
        assertArrayEquals(freshSave, service.backups.last().files["savedata/main"])
        assertEquals("tablet", service.mark)
        assertEquals(listOf("pull", "pull:keep-server"), relay.calls)
        assertTrue(ui.notices.single().contains("kept as a backup"))

        val played = "tablet progress".toByteArray()
        put("$save/main", played)
        val quit = engine.quit(title)

        assertTrue(quit.done)
        assertEquals("pushed", quit.outcome)
        assertArrayEquals(played, service.current!!.files["savedata/main"])
        assertArrayEquals(consoleExt, service.current!!.files["extdata/0000f0e1/a.dat"])
        assertEquals("tablet", service.current!!.device)
        assertNull(service.mark)
        assertFalse(engine.pushWaiting(title))
    }

    @Test
    fun remarkAnswersWhatSaveRelayDidWithAWaitingMark() {
        assertEquals("nothing_to_do", engine.remark(title))

        relay.markWaiting = true
        assertEquals("kept", engine.remark(title))
        assertEquals("tablet", service.mark)

        relay.markWaiting = true
        service.mark = "console"
        assertEquals("elsewhere", engine.remark(title))
        assertEquals("console", service.mark)

        relay.markWaiting = true
        service.mark = null
        consoleHasPushed()
        assertEquals("moved_on", engine.remark(title))
        assertNull(service.mark)
        assertFalse(relay.markWaiting)
    }

    @Test
    fun aFailedRemarkKeepsTheMarkWaitingAndNeverThrows() {
        relay.markWaiting = true
        service.reachable = false
        assertEquals("unreachable", engine.remark(title))
        assertTrue(relay.markWaiting)

        val throwing = object : RelayClient by relay {
            override fun remark(game: String): String = throw IllegalStateException("fake")
        }
        assertEquals("io", SyncEngine(throwing, fs, work).remark(title))

        service.reachable = true
        assertEquals("kept", engine.remark(title))
        assertEquals("tablet", service.mark)
    }

    @Test
    fun withoutSignInTheHooksDoNothing() {
        bootedOnce()
        relay.failWith = "not_set_up"
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertFalse(launch.pushAtQuit)
        assertTrue(ui.notices.isEmpty())
        assertArrayEquals(freshSave, read("$save/main"))
    }

    @Test
    fun theMarkIsSetAtLaunchKeptByACheckpointAndClearedOnlyAtQuit() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        assertEquals("tablet", service.mark)

        put("$save/main", "before the app switch".toByteArray())
        val checkpoint = engine.checkpoint(title)
        assertTrue(checkpoint.done)
        assertEquals("tablet", service.mark)
        assertArrayEquals(
            "before the app switch".toByteArray(),
            service.current!!.files["savedata/main"]
        )

        engine.quit(title)
        assertNull(service.mark)
    }

    @Test
    fun aForceQuitLeavesTheMarkForTheNextStartToClear() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        // Killed while playing: no quit runs, the mark stays up.
        put("$save/main", "unsaved to the service".toByteArray())
        assertEquals("tablet", service.mark)

        val ui = FakePrompter()
        val next = SyncEngine(relay, fs, work).launch(title, ui)

        assertTrue(next.boot)
        assertEquals(0, ui.heldAsked)
        assertEquals("pushed", next.outcome)
        assertArrayEquals(
            "unsaved to the service".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertEquals("tablet", service.mark)
    }

    @Test
    fun aKillAfterACheckpointLosesNoSaveAndTheNextStartIsNotHeldByItsOwnMark() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "saved before the switch".toByteArray())
        assertTrue(engine.checkpoint(title).done)
        // Killed after the checkpoint: no quit runs, so the mark stays up.
        assertEquals("tablet", service.mark)
        relay.calls.clear()

        val ui = FakePrompter()
        val next = SyncEngine(relay, fs, work).launch(title, ui)

        assertTrue(next.boot)
        assertEquals(0, ui.heldAsked)
        assertEquals(listOf("pull"), relay.calls)
        assertEquals("noop", next.outcome)
        assertArrayEquals(
            "saved before the switch".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertArrayEquals("saved before the switch".toByteArray(), read("$save/main"))
        assertEquals("tablet", service.mark)
    }

    @Test
    fun aFailedCheckpointKeepsTheMarkAndTheSaveAndIsNoticedAtTheNextStart() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "before a failed switch".toByteArray())
        relay.failWith = "io"

        assertFalse(engine.checkpoint(title).done)
        assertEquals("tablet", service.mark)
        assertArrayEquals("before a failed switch".toByteArray(), read("$save/main"))

        relay.failWith = null
        val ui = FakePrompter()
        val result = engine.launch(title, ui)
        // This launch's own sync uploaded the change, so the notice does not say it is waiting.
        assertEquals("pushed", result.outcome)
        assertEquals(listOf(Words.checkpointUploaded(title.name)), ui.notices)
        assertArrayEquals(
            "before a failed switch".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertEquals("tablet", service.mark)

        val again = FakePrompter()
        engine.launch(title, again)
        assertTrue(again.notices.isEmpty())
    }

    @Test
    fun aFailedCheckpointIsNoticedAsWaitingWhenTheNextStartCannotUploadIt() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "before a failed switch".toByteArray())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)

        relay.failWith = null
        service.reachable = false
        val ui = FakePrompter()
        engine.launch(title, ui)
        assertTrue(ui.notices.contains(Words.checkpointFailed(title.name)))
        assertFalse(ui.notices.contains(Words.checkpointUploaded(title.name)))
        assertFalse(engine.checkpointFailedFile(title).isFile)

        // The flag was consumed: a second offline launch does not repeat the checkpoint notice.
        val again = FakePrompter()
        engine.launch(title, again)
        assertEquals(listOf(Words.offline(title.name)), again.notices)
    }

    @Test
    fun aFailedCheckpointGivesNoNoticeWhenPulledOrFirstSyncReplacesIt() {
        // Pulled: server moved ahead while local stayed unchanged since last sync.
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)
        relay.failWith = null
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to "console rev 2".toByteArray(),
                "extdata/0000f0e1/a.dat" to consoleExt
            )
        )
        val pulledUi = FakePrompter()
        val pulled = engine.launch(title, pulledUi)
        assertEquals("pulled", pulled.outcome)
        assertTrue(pulledUi.notices.isEmpty())
        assertFalse(engine.checkpointFailedFile(title).isFile)

        // First sync: no prior sync history on this relay, server copy wins.
        val firstRelay = FakeRelay(service)
        val firstEngine = SyncEngine(firstRelay, fs, work)
        put("$save/main", freshSave)
        firstRelay.failWith = "io"
        assertFalse(firstEngine.checkpoint(title).done)
        firstRelay.failWith = null
        val firstUi = FakePrompter()
        val first = firstEngine.launch(title, firstUi)
        assertEquals("first_sync", first.outcome)
        assertEquals(listOf(Words.firstSync(title.name, "console")), firstUi.notices)
        assertFalse(firstEngine.checkpointFailedFile(title).isFile)
    }

    @Test
    fun aFailedCheckpointMapsNoopAndAdoptedToCheckpointUploaded() {
        // Noop: local matches the revision this device already synced.
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)
        relay.failWith = null
        val noopUi = FakePrompter()
        val noop = engine.launch(title, noopUi)
        assertEquals("noop", noop.outcome)
        assertEquals(listOf(Words.checkpointUploaded(title.name)), noopUi.notices)
        assertFalse(engine.checkpointFailedFile(title).isFile)

        // Adopted: no prior sync history, but local bytes already match the service.
        val freshRelay = FakeRelay(service)
        val freshEngine = SyncEngine(freshRelay, fs, work)
        freshRelay.failWith = "io"
        assertFalse(freshEngine.checkpoint(title).done)
        freshRelay.failWith = null
        val adoptedUi = FakePrompter()
        val adopted = freshEngine.launch(title, adoptedUi)
        assertEquals("adopted", adopted.outcome)
        assertEquals(listOf(Words.checkpointUploaded(title.name)), adoptedUi.notices)
        assertFalse(freshEngine.checkpointFailedFile(title).isFile)
    }

    @Test
    fun aFailedCheckpointFlagIsRetainedOnUnreadableLaunchOrThrow() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "before a failed switch".toByteArray())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)
        assertTrue(engine.checkpointFailedFile(title).isFile)
        relay.failWith = null

        // Unreadable folder: flag stays on disk so the reminder is not lost.
        val unreadableFs = object : SaveFs by fs {
            override fun exists(path: String): Boolean = throw IllegalStateException("unreadable")
        }
        val unreadableUi = FakePrompter()
        val unreadable = SyncEngine(relay, unreadableFs, work).launch(title, unreadableUi)
        assertEquals("unreadable", unreadable.outcome)
        assertEquals(listOf(Words.couldNotRead(title.name)), unreadableUi.notices)
        assertTrue(engine.checkpointFailedFile(title).isFile)

        // Escaping exception mid-launch: flag still stays on disk.
        val throwingUi = object : SyncPrompter {
            override fun progress(text: String) = throw IllegalStateException("aborted")

            override fun notice(text: String) = Unit

            override fun askHeld(gameName: String, device: String, since: String) =
                HeldChoice.CANCEL

            override fun askConflict(gameName: String, server: RelaySide?, local: RelaySide?) =
                ConflictChoice.CANCEL
        }
        val thrown = try {
            engine.launch(title, throwingUi)
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertEquals("aborted", thrown?.message)
        assertTrue(engine.checkpointFailedFile(title).isFile)

        // Once launch runs cleanly, the retained flag is noticed and removed.
        val nextUi = FakePrompter()
        val next = engine.launch(title, nextUi)
        assertEquals("pushed", next.outcome)
        assertEquals(listOf(Words.checkpointUploaded(title.name)), nextUi.notices)
        assertFalse(engine.checkpointFailedFile(title).isFile)
    }

    @Test
    fun aLaunchThatPushedThenFailedToPullShowsCheckpointUploaded() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played before offline exit".toByteArray())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)
        relay.failWith = null
        service.reachable = false
        assertFalse(engine.quit(title).done)
        assertTrue(engine.pushWaiting(title))
        assertTrue(engine.checkpointFailedFile(title).isFile)

        // Connection returns for the push-first step, then drops before the pull.
        service.reachable = true
        val offlineAfterPush = object : RelayClient by relay {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                service.reachable = false
                return relay.pull(manifestJson, savesDir, resolve)
            }
        }
        val ui = FakePrompter()
        val launch = SyncEngine(offlineAfterPush, fs, work).launch(title, ui)

        assertEquals("offline", launch.outcome)
        assertArrayEquals(
            "played before offline exit".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertTrue(ui.notices.contains(Words.checkpointUploaded(title.name)))
        assertFalse(ui.notices.contains(Words.checkpointFailed(title.name)))
        assertFalse(engine.checkpointFailedFile(title).isFile)
    }

    @Test
    fun quitDeletesTheCheckpointFailedFlagAfterASuccessfulPush() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played after failed checkpoint".toByteArray())
        relay.failWith = "io"
        assertFalse(engine.checkpoint(title).done)
        assertTrue(engine.checkpointFailedFile(title).isFile)

        // A deferred quit push keeps the flag.
        relay.failWith = null
        service.reachable = false
        assertFalse(engine.quit(title).done)
        assertTrue(engine.checkpointFailedFile(title).isFile)

        // A successful quit push deletes the flag so a later offline launch shows no stale notice.
        service.reachable = true
        val quit = engine.quit(title)
        assertTrue(quit.done)
        assertEquals("pushed", quit.outcome)
        assertFalse(engine.checkpointFailedFile(title).isFile)

        service.reachable = false
        val ui = FakePrompter()
        val launch = engine.launch(title, ui)
        assertEquals("offline", launch.outcome)
        assertEquals(listOf(Words.offline(title.name)), ui.notices)
    }

    @Test
    fun aQuitPushThatDoesNotFinishIsPushedFirstAtTheNextStart() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played offline at the end".toByteArray())
        service.reachable = false

        val quit = engine.quit(title)
        assertFalse(quit.done)
        assertEquals("deferred", quit.outcome)
        assertTrue(engine.pushWaiting(title))

        service.reachable = true
        relay.calls.clear()
        engine.launch(title, FakePrompter())

        assertEquals(listOf("push", "pull"), relay.calls)
        assertArrayEquals(
            "played offline at the end".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertFalse(engine.pushWaiting(title))
    }

    @Test
    fun offlineTheGameStartsOnTheLocalSaveWithANotice() {
        consoleHasPushed()
        bootedOnce()
        service.reachable = false
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertEquals("offline", launch.outcome)
        assertArrayEquals(freshSave, read("$save/main"))
        assertTrue(ui.notices.single().startsWith("No connection"))
    }

    @Test
    fun aKillDuringThePullLeavesThePreviousSaveIntact() {
        service.pushFrom(
            "console",
            mapOf("savedata/a" to "new a".toByteArray(), "savedata/b" to "new b".toByteArray())
        )
        bootedOnce()
        relay.cutPullAfter = 1
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertArrayEquals(freshSave, read("$save/main"))
        assertFalse(File(user, "$save/a").exists())
        assertTrue(ui.notices.single().startsWith("Couldn't sync"))
    }

    @Test
    fun aKillWhileWritingThePulledSaveLeavesThePreviousSaveIntact() {
        consoleHasPushed()
        bootedOnce()
        // The user folder dies at the first file the pull writes into it.
        val dying = object : SaveFs by fs {
            override fun openOutput(path: String): OutputStream = if (path.contains(
                    SaveMap.STAGING_SUFFIX
                )
            ) {
                throw IllegalStateException("killed")
            } else {
                fs.openOutput(path)
            }
        }
        val ui = FakePrompter()

        val launch = SyncEngine(relay, dying, work).launch(title, ui)

        assertTrue(launch.boot)
        assertArrayEquals(freshSave, read("$save/main"))
        assertFalse(File(user, "$ext/user/a.dat").exists())
        assertTrue(ui.notices.single().contains("unchanged"))
        assertTrue(ui.notices.single().contains("next quit moves it to backups"))
        // Nothing half-staged is left behind for the game to trip over.
        assertFalse(
            File(user, "$data/${AzaharLayout.SAVE_ARCHIVE}${SaveMap.STAGING_SUFFIX}").exists()
        )
    }

    @Test
    fun cancelledDuringTheFirstPullSkipsTheResolvingPullButKeepsTheQuitPush() {
        consoleHasPushed()
        bootedOnce()
        val ui = FakePrompter().apply { cancelled = true }

        val launch = engine.launch(title, ui)

        // Only the first pull ran: no second pull with keep-server, and nothing applied.
        assertEquals(listOf("pull"), relay.calls)
        assertFalse(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("cancelled_first_sync", launch.outcome)
        assertArrayEquals(freshSave, read("$save/main"))
    }

    @Test
    fun aGameNeverStartedHereIsNotPulledAndThePersonIsToldToStartItOnce() {
        consoleHasPushed()
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertEquals("not_started_yet", launch.outcome)
        assertEquals(listOf("status"), relay.calls)
        assertTrue(ui.notices.single().contains("Start it once"))

        // The first boot made a fresh save; its quit push meets the console's save and stops.
        bootedOnce()
        val quit = engine.quit(title)
        assertEquals("conflict", quit.outcome)
        assertArrayEquals(consoleSave, service.current!!.files["savedata/main"])
        assertTrue(engine.pushWaiting(title))

        // The next start: the first-sync rule loads the console's save.
        val next = engine.launch(title, FakePrompter())
        assertEquals("first_sync", next.outcome)
        assertArrayEquals(consoleSave, read("$save/main"))
        assertFalse(engine.pushWaiting(title))
    }

    @Test
    fun aGameNeverStartedHereWithNothingOnTheServiceSaysNothing() {
        val ui = FakePrompter()
        engine.launch(title, ui)
        assertTrue(ui.notices.isEmpty())

        bootedOnce()
        assertEquals("pushed", engine.quit(title).outcome)
        assertArrayEquals(freshSave, service.current!!.files["savedata/main"])
    }

    @Test
    fun aFirstBootWithNoCloudSaveWritesTheMarkBeforeTheGameStarts() {
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("not_started_yet", launch.outcome)
        assertEquals("tablet", service.mark)
        assertEquals(listOf("status", "checkpoint"), relay.calls)
        assertTrue(ui.notices.isEmpty())

        // The game boots, makes its save and quits: the quit push clears the mark.
        bootedOnce()
        val quit = engine.quit(title)
        assertTrue(quit.done)
        assertEquals("pushed", quit.outcome)
        assertNull(service.mark)
        assertFalse(engine.pushWaiting(title))
    }

    @Test
    fun heldAsksAndChecksAgain() {
        consoleHasPushed()
        bootedOnce()
        service.mark = "console"
        val ui = FakePrompter(held = mutableListOf(HeldChoice.CHECK_AGAIN, HeldChoice.CHECK_AGAIN))
        ui.onHeld = { if (ui.heldAsked == 2) service.mark = null }

        val launch = engine.launch(title, ui)

        assertEquals(2, ui.heldAsked)
        assertTrue(launch.boot)
        assertEquals("first_sync", launch.outcome)
        assertEquals("tablet", service.mark)
    }

    @Test
    fun heldCancelDoesNotStartTheGameOrPush() {
        consoleHasPushed()
        bootedOnce()
        service.mark = "console"

        val launch = engine.launch(title, FakePrompter(held = mutableListOf(HeldChoice.CANCEL)))

        assertFalse(launch.boot)
        assertFalse(launch.pushAtQuit)
        assertEquals("console", service.mark)
        assertArrayEquals(freshSave, read("$save/main"))
    }

    @Test
    fun aLaterConflictIsAskedAndTheOtherCopyKept() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "tablet change".toByteArray())
        engine.quit(title)
        // The shared rule cannot decide this one, so the person is asked.
        relay.ruleAnswer = relay.ruled(null)
        // Both change before the next sync.
        service.pushFrom("console", mapOf("savedata/main" to "console change".toByteArray()))
        put("$save/main", "tablet change 2".toByteArray())
        val backupsBefore = service.backups.size
        val ui = FakePrompter(conflict = mutableListOf(ConflictChoice.KEEP_LOCAL))

        val launch = engine.launch(title, ui)

        assertEquals(1, ui.conflictAsked)
        assertEquals("pushed", launch.outcome)
        assertArrayEquals("tablet change 2".toByteArray(), service.current!!.files["savedata/main"])
        assertArrayEquals(
            "console change".toByteArray(),
            service.backups[backupsBefore].files["savedata/main"]
        )
    }

    @Test
    fun extdataWithNoFolderHereWaitsAndThePersonIsTold() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        val ui = FakePrompter()

        engine.launch(title, ui)

        assertArrayEquals(consoleSave, read("$save/main"))
        assertTrue(ui.notices.any { it.contains("extra data") })
        // The waiting extdata goes up with the next push, so nothing is dropped.
        engine.quit(title)
        assertArrayEquals(consoleExt, service.current!!.files["extdata/0000f0e1/a.dat"])

        // Once the game has made the folder, the next start writes it.
        put("$ext/metadata", ByteArray(16))
        engine.launch(title, FakePrompter())
        assertArrayEquals(consoleExt, read("$ext/user/a.dat"))
    }

    @Test
    fun answersParse() {
        val held = RelayAnswer.parse(
            """{"ok":true,"command":"pull","data":{"action":"held",""" +
                """"held":{"device":"console","since":"t"},"server":null,"local":null}}"""
        )
        assertEquals("held", held.action)
        assertEquals("console", held.heldDevice)
        assertFalse(held.synced)

        val conflict = RelayAnswer.parse(
            """{"ok":true,"command":"pull","data":{"action":"conflict",""" +
                """"server":{"device":"console","time":"a","revision":3},""" +
                """"local":{"device":"tablet","time":"b","revision":null}}}"""
        )
        assertEquals(3L, conflict.server!!.revision)
        assertNull(conflict.local!!.revision)

        val reauth = RelayAnswer.parse(
            """{"ok":false,"command":"pull","error":{"code":"auth_failed",""" +
                """"message":"m","class":"reauth_needed"}}"""
        )
        assertTrue(reauth.needsSignIn)
        assertTrue(RelayAnswer.parse("""{"ok":false,"error":{"code":"not_set_up"}}""").notSetUp)
        assertEquals("unreadable", RelayAnswer.parse("").errorCode)
        assertEquals("unreadable", RelayAnswer.parse("not json").errorCode)
    }

    @Test
    fun extdataIdsComeFromTheExheader() {
        fun info(extended: Long, plain: Long, vararg ids: Long) =
            longArrayOf(extended, plain) + LongArray(6) { ids.getOrElse(it) { 0L } }

        // No readable exheader: the id the title id gives.
        assertEquals(listOf(extId), ExtdataIds.choose(id, null))
        // Plain access: the one id, whatever the title id says.
        assertEquals(listOf(0x1234L), ExtdataIds.choose(id, info(0, 0x1234)))
        assertEquals(emptyList<Long>(), ExtdataIds.choose(id, info(0, 0)))
        // Extended access: every non-zero id, not only the first.
        assertEquals(
            listOf(0xf0e1L, 0x00abcL, 0x00defL),
            ExtdataIds.choose(id, info(1, 0x123, 0, 0xf0e1, 0, 0x00abc, 0xf0e1, 0x00def))
        )
        // Shared extdata and ids over 32 bits never.
        assertEquals(emptyList<Long>(), ExtdataIds.choose(id, info(0, 0xF000000BL)))
        assertEquals(emptyList<Long>(), ExtdataIds.choose(id, info(0, 0x1_0000_1234L)))
        // Extended access with all six ids zero yields no ids (never falls back to title id).
        assertEquals(
            emptyList<Long>(),
            ExtdataIds.choose(id, info(1, 0x123, 0, 0, 0, 0, 0, 0))
        )
    }

    @Test
    fun aTitleWithTwoExtdataIdsSyncsBothFolders() {
        val other = 0x00abcL
        val two = title.copy(extdataIds = listOf(extId, other))
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/0000f0e1/a.dat" to consoleExt,
                "extdata/00000abc/b.dat" to "second".toByteArray()
            )
        )
        bootedOnce()

        engine.launch(two, FakePrompter())

        assertArrayEquals(consoleExt, read("$ext/user/a.dat"))
        // The second id has no folder yet: it waits beside the save.
        assertEquals(listOf(other), SaveMap.pendingIds(fs, id))
        val local = SaveMap.localSave(fs, id, two.extdataIds) as LocalSave.Present
        assertEquals(
            listOf("extdata/00000abc/b.dat", "extdata/0000f0e1/a.dat", "savedata/main"),
            local.saveSet.files.map { it.path }
        )

        put("${AzaharLayout.EXTDATA_ROOT}/00000ABC/metadata", ByteArray(16))
        assertTrue(SaveMap.retryPendingExtdata(fs, id, two.extdataIds))
        assertArrayEquals(
            "second".toByteArray(),
            read("${AzaharLayout.EXTDATA_ROOT}/00000ABC/user/b.dat")
        )
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    @Test
    fun unknownIncomingExtdataIsRefusedWhenExheaderWasRead() {
        val foreignExt = "${AzaharLayout.EXTDATA_ROOT}/0000ABCD"
        put("$foreignExt/metadata", ByteArray(16) { 2 })
        put("$foreignExt/user/other.dat", "other title".toByteArray())
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/0000abcd/hijack.dat" to "overwrite".toByteArray()
            )
        )
        bootedOnce()
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertArrayEquals(freshSave, read("$save/main"))
        assertArrayEquals("other title".toByteArray(), read("$foreignExt/user/other.dat"))
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
        assertTrue(ui.notices.single().contains("unchanged"))
    }

    @Test
    fun unknownIncomingExtdataWithoutExheaderRefusesExistingFolder() {
        val foreignExt = "${AzaharLayout.EXTDATA_ROOT}/0000ABCD"
        put("$foreignExt/metadata", ByteArray(16) { 2 })
        put("$foreignExt/user/other.dat", "other title".toByteArray())
        val fallbackTitle = title.copy(exheaderRead = false)

        // An existing extdata/<id>/ folder on disk is never overwritten even without exheader.
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/0000abcd/hijack.dat" to "overwrite".toByteArray()
            )
        )
        bootedOnce()
        val refusedUi = FakePrompter()
        engine.launch(fallbackTitle, refusedUi)

        assertArrayEquals("other title".toByteArray(), read("$foreignExt/user/other.dat"))
        assertArrayEquals(freshSave, read("$save/main"))
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
        assertTrue(refusedUi.notices.single().contains("unchanged"))
    }

    @Test
    fun unknownIncomingExtdataWithoutExheaderGoesToPendingOnly() {
        val fallbackTitle = title.copy(exheaderRead = false)
        val unknownId = 0x00009999L
        val unknownBytes = "pending extra".toByteArray()
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/00009999/extra.dat" to unknownBytes
            )
        )
        bootedOnce()
        val pendingUi = FakePrompter()

        engine.launch(fallbackTitle, pendingUi)

        assertArrayEquals(consoleSave, read("$save/main"))
        assertEquals(listOf(unknownId), SaveMap.pendingIds(fs, id))
        assertFalse(File(user, "${AzaharLayout.EXTDATA_ROOT}/00009999").exists())

        // A later quit push keeps the pending extdata, and a readable exheader that omits it
        // still never writes it into a folder created later.
        engine.quit(fallbackTitle)
        assertArrayEquals(unknownBytes, service.current!!.files["extdata/00009999/extra.dat"])
        put("${AzaharLayout.EXTDATA_ROOT}/00009999/metadata", ByteArray(16) { 4 })
        engine.launch(title, FakePrompter())
        assertFalse(File(user, "${AzaharLayout.EXTDATA_ROOT}/00009999/user/extra.dat").exists())
    }

    @Test
    fun heldPlayAnywayStartsLocallyAndQuitRespectsConflictGuard() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        engine.quit(title)

        // Another device holds the mark and pushes a newer revision while holding.
        service.mark = "console"
        service.pushFrom("console", mapOf("savedata/main" to "console active".toByteArray()))
        put("$save/main", "tablet offline play".toByteArray())
        val ui = FakePrompter(held = mutableListOf(HeldChoice.PLAY_ANYWAY))

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("held_play_anyway", launch.outcome)
        assertArrayEquals("tablet offline play".toByteArray(), read("$save/main"))
        assertEquals("console", service.mark)
        val notice = ui.notices.single()
        assertEquals(Words.playingAnyway(title.name), notice)
        assertTrue(notice.contains("the newer save is kept"))
        assertTrue(notice.contains("saved as a backup"))

        // Checkpoint and quit must not overwrite another device's mark or clobber its save.
        val cp = engine.checkpoint(title)
        assertFalse(cp.done)
        assertEquals("conflict", cp.outcome)
        assertEquals("console", service.mark)

        val quit = engine.quit(title)
        assertFalse(quit.done)
        assertEquals("conflict", quit.outcome)
        assertTrue(engine.pushWaiting(title))
        assertEquals("console", service.mark)
        assertArrayEquals("console active".toByteArray(), service.current!!.files["savedata/main"])
    }

    @Test
    fun aLaterConflictKeepServerAndCancel() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "tablet rev 2".toByteArray())
        engine.quit(title)

        // The shared rule cannot decide this one, so the person is asked.
        relay.ruleAnswer = relay.ruled(null)
        // Both change before the next sync.
        service.pushFrom("console", mapOf("savedata/main" to "console rev 3".toByteArray()))
        put("$save/main", "tablet diverged".toByteArray())

        // Cancel does not boot, push, or overwrite local saves.
        val cancelLaunch = engine.launch(
            title,
            FakePrompter(conflict = mutableListOf(ConflictChoice.CANCEL))
        )
        assertFalse(cancelLaunch.boot)
        assertFalse(cancelLaunch.pushAtQuit)
        assertEquals("conflict_cancel", cancelLaunch.outcome)
        assertArrayEquals("tablet diverged".toByteArray(), read("$save/main"))
        assertNull(service.mark)

        // Keep server pulls the server copy and backs up the local save.
        val backupsBefore = service.backups.size
        val keepUi = FakePrompter(conflict = mutableListOf(ConflictChoice.KEEP_SERVER))
        val keepLaunch = engine.launch(title, keepUi)
        assertTrue(keepLaunch.boot)
        assertTrue(keepLaunch.pushAtQuit)
        assertEquals("pulled", keepLaunch.outcome)
        assertArrayEquals("console rev 3".toByteArray(), read("$save/main"))
        assertArrayEquals(
            "tablet diverged".toByteArray(),
            service.backups[backupsBefore].files["savedata/main"]
        )
        assertEquals("tablet", service.mark)
    }

    @Test
    fun unformattedExtdataSkipsSyncWithNoticeAndStartsLocally() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        // Extdata folder exists without Azahar's metadata file.
        put("$ext/user/partial.dat", byteArrayOf(1))
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("extdata_unformatted", launch.outcome)
        assertTrue(relay.calls.isEmpty())
        assertArrayEquals(freshSave, read("$save/main"))
        assertTrue(ui.notices.single().contains("extra data isn't set up"))
    }

    @Test
    fun needsSignInShowsNoticeAndStartsLocally() {
        bootedOnce()
        relay.failWith = "auth_failed"
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertTrue(launch.boot)
        assertTrue(launch.pushAtQuit)
        assertEquals("error_auth_failed", launch.outcome)
        assertArrayEquals(freshSave, read("$save/main"))
        assertTrue(ui.notices.single().contains("sign in again"))
    }

    @Test
    fun unreachableStatusReportsNullServer() {
        consoleHasPushed()
        service.reachable = false

        val raw = relay.status(title.manifestJson, engine.savesDir(title).path)
        val parsed = RelayAnswer.parse(raw)
        assertTrue(parsed.ok)
        assertNull(parsed.server)

        // Game never started here while offline does not falsely report a server save.
        val ui = FakePrompter()
        val launch = engine.launch(title, ui)
        assertTrue(launch.boot)
        assertEquals("not_started_yet", launch.outcome)
        assertTrue(ui.notices.isEmpty())
    }

    @Test
    fun unknownPendingExtdataNeverOverwritesLaterFolderOnNewRevision() {
        val unknownId = "${AzaharLayout.EXTDATA_ROOT}/00009999"
        val fallbackTitle = title.copy(exheaderRead = false)

        // First pull (without readable exheader) leaves unknown 00009999 in pending.
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/00009999/extra.dat" to "pending extra".toByteArray()
            )
        )
        bootedOnce()
        engine.launch(fallbackTitle, FakePrompter())
        assertEquals(listOf(0x00009999L), SaveMap.pendingIds(fs, id))

        // Another title creates extdata/00000000/00009999/ with metadata and user/.
        put("$unknownId/metadata", ByteArray(16) { 5 })
        put("$unknownId/user/other.dat", "other title".toByteArray())

        // A new server revision carries 00009999: exheaderRead = true keeps other title intact.
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to "console rev 2".toByteArray(),
                "extdata/00009999/hijack.dat" to "overwrite".toByteArray()
            )
        )
        val uiTrue = FakePrompter()
        engine.launch(title, uiTrue)
        assertArrayEquals("other title".toByteArray(), read("$unknownId/user/other.dat"))
        assertFalse(File(user, "$unknownId/user/hijack.dat").exists())
        assertArrayEquals(consoleSave, read("$save/main"))
        assertTrue(uiTrue.notices.single().contains("unchanged"))
    }

    @Test
    fun unknownPendingExtdataWithoutExheaderNeverOverwritesLaterFolder() {
        val unknownId = "${AzaharLayout.EXTDATA_ROOT}/00009999"
        val fallbackTitle = title.copy(exheaderRead = false)

        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to consoleSave,
                "extdata/00009999/extra.dat" to "pending extra".toByteArray()
            )
        )
        bootedOnce()
        engine.launch(fallbackTitle, FakePrompter())
        assertEquals(listOf(0x00009999L), SaveMap.pendingIds(fs, id))

        put("$unknownId/metadata", ByteArray(16) { 5 })
        put("$unknownId/user/other.dat", "other title".toByteArray())

        // With exheaderRead = false and a new revision carrying 00009999, apply() must refuse.
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to "console rev 2".toByteArray(),
                "extdata/00009999/hijack2.dat" to "overwrite 2".toByteArray()
            )
        )
        val uiFalse = FakePrompter()
        engine.launch(fallbackTitle, uiFalse)
        assertArrayEquals("other title".toByteArray(), read("$unknownId/user/other.dat"))
        assertFalse(File(user, "$unknownId/user/hijack2.dat").exists())
        assertArrayEquals(consoleSave, read("$save/main"))
        assertTrue(uiFalse.notices.single().contains("unchanged"))

        // If a revision without 00009999 resolves via KEEP_SERVER, tidy() also leaves it alone.
        relay.ruleAnswer = relay.ruled(null)
        service.pushFrom("console", mapOf("savedata/main" to "console rev 3".toByteArray()))
        engine.launch(
            fallbackTitle,
            FakePrompter(conflict = mutableListOf(ConflictChoice.KEEP_SERVER))
        )
        assertArrayEquals("other title".toByteArray(), read("$unknownId/user/other.dat"))
        assertFalse(File(user, "$unknownId/user/extra.dat").exists())
    }

    /**
     * An fs like [fs] that runs [hook] on the source-file read that starts the checkpoint's copy,
     * just after the before picture is taken, to simulate the window the emulator may write in.
     */
    private fun midCopyFs(hook: () -> Unit): SaveFs {
        val files = SaveMap.localFiles(fs, id, title.extdataIds).size
        var calls = 0
        return object : SaveFs by fs {
            override fun openInput(path: String): InputStream {
                if (calls++ == files) hook()
                return fs.openInput(path)
            }
        }
    }

    @Test
    fun aResumeLandingMidCopyDiscardsTheCheckpoint() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played before the switch".toByteArray())
        assertFalse(engine.checkpointFailedFile(title).isFile)
        val stamp = AtomicLong(0)
        val callsBefore = relay.calls.size

        // No flag yet: a discarded checkpoint must not create one, call the relay or leave a copy.
        val first = SyncEngine(
            relay,
            midCopyFs { stamp.incrementAndGet() },
            work,
            resumeStamp = { stamp.get() }
        )
        val discarded = first.checkpoint(title)
        assertFalse(discarded.done)
        assertEquals("changed", discarded.outcome)
        assertEquals(callsBefore, relay.calls.size)
        assertFalse(first.savesDir(title).exists())
        assertFalse(first.checkpointFailedFile(title).isFile)
        assertArrayEquals("played before the switch".toByteArray(), read("$save/main"))
        assertEquals("tablet", service.mark)

        // A flag already there is kept exactly as it was: a discarded checkpoint is not a failure.
        val flag = first.checkpointFailedFile(title)
        flag.parentFile!!.mkdirs()
        flag.writeText("$id\n")
        val second = SyncEngine(
            relay,
            midCopyFs { stamp.incrementAndGet() },
            work,
            resumeStamp = { stamp.get() }
        )
        assertEquals("changed", second.checkpoint(title).outcome)
        assertEquals("$id\n", flag.readText())

        // The game keeps running: a later checkpoint with no resume pushes and clears the flag.
        val normal = SyncEngine(relay, fs, work).checkpoint(title)
        assertTrue(normal.done)
        assertArrayEquals(
            "played before the switch".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertFalse(engine.checkpointFailedFile(title).isFile)
    }

    @Test
    fun aWriteLandingMidCopyDiscardsTheCheckpoint() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "before the write".toByteArray())
        val callsBefore = relay.calls.size

        // No resume: the stamp stands still; the source itself changes under the copy.
        val writing = SyncEngine(
            relay,
            midCopyFs { put("$save/main", "written while copying".toByteArray()) },
            work
        )
        val result = writing.checkpoint(title)

        assertFalse(result.done)
        assertEquals("changed", result.outcome)
        assertEquals(callsBefore, relay.calls.size)
        assertFalse(writing.savesDir(title).exists())
        assertFalse(writing.checkpointFailedFile(title).isFile)

        // The game's new save is intact here and a later checkpoint with no write pushes it.
        assertArrayEquals("written while copying".toByteArray(), read("$save/main"))
        assertTrue(SyncEngine(relay, fs, work).checkpoint(title).done)
        assertArrayEquals(
            "written while copying".toByteArray(),
            service.current!!.files["savedata/main"]
        )
    }

    @Test
    fun aSameSizeSameSecondWriteLandingMidCopyDiscardsTheCheckpoint() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "before the write".toByteArray())
        val mtime = File(user, "$save/main").lastModified()
        val callsBefore = relay.calls.size

        // Same length and same whole-second mtime: only the content hash tells them apart.
        val writing = SyncEngine(
            relay,
            midCopyFs {
                File(user, "$save/main").also {
                    it.writeBytes("after the write!".toByteArray())
                    it.setLastModified(mtime)
                }
            },
            work
        )
        val result = writing.checkpoint(title)

        assertFalse(result.done)
        assertEquals("changed", result.outcome)
        assertEquals(callsBefore, relay.calls.size)
        assertFalse(writing.savesDir(title).exists())
        assertFalse(writing.checkpointFailedFile(title).isFile)
        assertArrayEquals("after the write!".toByteArray(), read("$save/main"))
    }

    @Test
    fun aCheckpointWithNoResumeStillPushes() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "a quiet checkpoint".toByteArray())

        val result = engine.checkpoint(title)

        assertTrue(result.done)
        assertArrayEquals(
            "a quiet checkpoint".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertEquals("tablet", service.mark)
        assertFalse(engine.checkpointFailedFile(title).isFile)
    }

    /**
     * A checkpoint can be queued and only run after the game already came back (a stale stamp).
     * Its tidy must not run: retryPendingExtdata would replace the game's newer extdata with the
     * older pulled copy that waits in pending. Nothing is sent and everything is left as is.
     */
    @Test
    fun aStaleCheckpointDoesNotInstallReadyPendingExtdataOverNewerGameData() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        // The game makes its extdata folder (so the pending copy is ready) and writes newer data.
        put("$ext/metadata", ByteArray(16) { 7 })
        val newer = "newer game extdata".toByteArray()
        put("$ext/user/a.dat", newer)
        val callsBefore = relay.calls.size

        val stale = SyncEngine(relay, fs, work, resumeStamp = { 5L })
        val result = stale.checkpoint(title, queuedStamp = 0L)

        assertFalse(result.done)
        assertEquals("changed", result.outcome)
        assertArrayEquals(newer, read("$ext/user/a.dat"))
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
        assertEquals(callsBefore, relay.calls.size)
    }

    /** A live checkpoint must not install ready pending extdata or send anything; the quit push
     * handles it as today. */
    @Test
    fun aLiveCheckpointWithReadyPendingExtdataInstallsAndSendsNothing() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        put("$ext/metadata", ByteArray(16) { 7 })
        val current = "game extdata".toByteArray()
        put("$ext/user/a.dat", current)
        val callsBefore = relay.calls.size

        val result = engine.checkpoint(title)

        assertFalse(result.done)
        assertEquals("changed", result.outcome)
        assertArrayEquals(current, read("$ext/user/a.dat"))
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
        assertEquals(callsBefore, relay.calls.size)
    }

    /** Pending extdata whose folder is still missing is not ready, so it does not block a
     * checkpoint. */
    @Test
    fun pendingExtdataWithoutItsFolderDoesNotBlockACheckpoint() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
        assertNull(AzaharLayout.extdataDir(fs, extId))

        val result = engine.checkpoint(title)

        assertTrue(result.done)
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
    }

    /**
     * #61: once the game creates its extdata folder and writes player files into `user/`, quit
     * keeps the game's bytes, pushes them instead of the older pending copy and clears pending.
     */
    @Test
    fun quitWithGameWrittenExtdataKeepsGameBytesAndPushesThem() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        put("$ext/metadata", ByteArray(16) { 7 })
        val gameExt = "game written extdata".toByteArray()
        put("$ext/user/a.dat", gameExt)

        // Even before tidy, localFiles reads the game's folder data rather than older pending.
        val localExt = SaveMap.localFiles(fs, id, title.extdataIds)
            .single { it.first.path == "extdata/0000f0e1/a.dat" }
        assertEquals(SaveMap.sha256(gameExt.inputStream()), localExt.first.sha256)

        val quit = engine.quit(title)

        assertTrue(quit.done)
        assertEquals("pushed", quit.outcome)
        assertArrayEquals(gameExt, read("$ext/user/a.dat"))
        assertArrayEquals(gameExt, service.current!!.files["extdata/0000f0e1/a.dat"])
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    /** #61: a launch after the game wrote extdata keeps the game's bytes instead of pending. */
    @Test
    fun launchWithGameWrittenExtdataKeepsGameBytes() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        put("$ext/metadata", ByteArray(16) { 7 })
        val gameExt = "game written extdata".toByteArray()
        put("$ext/user/a.dat", gameExt)

        val launch = engine.launch(title, FakePrompter())

        assertTrue(launch.boot)
        assertEquals("pushed", launch.outcome)
        assertArrayEquals(gameExt, read("$ext/user/a.dat"))
        assertArrayEquals(gameExt, service.current!!.files["extdata/0000f0e1/a.dat"])
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    /**
     * #61: restoreBackup does not let pending overwrite game-written extdata before staging, so
     * the game's bytes are backed up before the chosen backup is restored.
     */
    @Test
    fun restoreBackupWithGameWrittenExtdataBacksUpGameBytes() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        put("$ext/metadata", ByteArray(16) { 7 })
        val gameExt = "game written extdata".toByteArray()
        put("$ext/user/a.dat", gameExt)

        val ui = FakePrompter()
        assertTrue(engine.restoreBackup(title, "b0", ui))

        assertTrue(
            service.backups.any {
                it.files["extdata/0000f0e1/a.dat"]?.contentEquals(gameExt) == true
            }
        )
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    /** #61: a failed restoreBackup leaves game-written extdata intact on disk. */
    @Test
    fun restoreBackupFailedWithGameWrittenExtdataKeepsGameBytesOnDisk() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        put("$ext/metadata", ByteArray(16) { 7 })
        val gameExt = "game written extdata".toByteArray()
        put("$ext/user/a.dat", gameExt)

        assertFalse(engine.restoreBackup(title, "b999", FakePrompter()))
        assertArrayEquals(gameExt, read("$ext/user/a.dat"))
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    /**
     * #61: a newly formatted extdata folder with `metadata` and an empty `user/` still receives
     * the pending copy.
     */
    @Test
    fun newlyFormattedEmptyExtdataStillReceivesPendingCopy() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))

        put("$ext/metadata", ByteArray(16) { 7 })
        File(user, "$ext/user").mkdirs()

        val quit = engine.quit(title)

        assertTrue(quit.done)
        assertArrayEquals(consoleExt, read("$ext/user/a.dat"))
        assertArrayEquals(consoleExt, service.current!!.files["extdata/0000f0e1/a.dat"])
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
    }

    /**
     * #61: if extdata `metadata` appears between the pre-stage ready check and staging, the
     * checkpoint discards its staged copy and sends nothing.
     */
    @Test
    fun aCheckpointDiscardsWhenExtdataMetadataAppearsMidCopy() {
        consoleHasPushed()
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16))
        put("$save/main", freshSave)
        engine.launch(title, FakePrompter())
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
        assertNull(AzaharLayout.extdataDir(fs, extId))
        val callsBefore = relay.calls.size

        val racing = SyncEngine(
            relay,
            midCopyFs { put("$ext/metadata", ByteArray(16) { 7 }) },
            work
        )
        val result = racing.checkpoint(title)

        assertFalse(result.done)
        assertEquals("changed", result.outcome)
        assertEquals(callsBefore, relay.calls.size)
        assertFalse(racing.savesDir(title).exists())
        assertFalse(racing.checkpointFailedFile(title).isFile)
        assertEquals(listOf(extId), SaveMap.pendingIds(fs, id))
        assertFalse(File(user, "$ext/user/a.dat").exists())
    }

    @Test
    fun mirrorPendingTrueAfterPushEmitsShortPlainWordNotice() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played with mirror behind".toByteArray())

        val mirrorPendingRelay = object : RelayClient by relay {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String =
                """{"ok":true,"command":"push","data":{"action":"pushed",""" +
                    """"mirror":{"served_by":"primary","verdict":"fast_forward","pending":true}}}"""

            override fun checkpoint(
                manifestJson: String,
                savesDir: String,
                resolve: String?
            ): String = """{"ok":true,"command":"checkpoint","data":{"action":"pushed",""" +
                """"mirror":{"served_by":"primary","verdict":"fast_forward","pending":true}}}"""
        }
        val mirrorEngine = SyncEngine(mirrorPendingRelay, fs, work)

        val quitUi = FakePrompter()
        val quitResult = mirrorEngine.quit(title, quitUi)
        assertTrue(quitResult.done)
        assertTrue(quitResult.mirrorPending)
        assertEquals(Words.mirrorPending(title.name), quitResult.notice)
        assertEquals(listOf(Words.mirrorPending(title.name)), quitUi.notices)

        val checkpointUi = FakePrompter()
        val cpResult = mirrorEngine.checkpoint(title, ui = checkpointUi)
        assertTrue(cpResult.done)
        assertTrue(cpResult.mirrorPending)
        assertEquals(Words.mirrorPending(title.name), cpResult.notice)
        assertEquals(listOf(Words.mirrorPending(title.name)), checkpointUi.notices)
    }

    @Test
    fun mirrorPendingFalseOrAbsentEmitsNoMirrorNotice() {
        consoleHasPushed()
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "played with mirror in sync".toByteArray())

        val inSyncRelay = object : RelayClient by relay {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String =
                """{"ok":true,"command":"push","data":{"action":"pushed",""" +
                    """"mirror":{"served_by":"primary","verdict":"in_sync","pending":false}}}"""
        }
        val inSyncUi = FakePrompter()
        val inSyncResult = SyncEngine(inSyncRelay, fs, work).quit(title, inSyncUi)
        assertTrue(inSyncResult.done)
        assertFalse(inSyncResult.mirrorPending)
        assertNull(inSyncResult.notice)
        assertTrue(inSyncUi.notices.isEmpty())

        val singleCloudUi = FakePrompter()
        val singleCloudResult = engine.quit(title, singleCloudUi)
        assertTrue(singleCloudResult.done)
        assertFalse(singleCloudResult.mirrorPending)
        assertNull(singleCloudResult.notice)
        assertTrue(singleCloudUi.notices.isEmpty())

        assertTrue(
            RelayAnswer.parse(
                """{"ok":true,"command":"push","data":{"action":"pushed",""" +
                    """"mirror":{"pending":true}}}"""
            ).mirrorPending
        )
        assertFalse(
            RelayAnswer.parse(
                """{"ok":true,"command":"push","data":{"action":"pushed",""" +
                    """"mirror":{"pending":false}}}"""
            ).mirrorPending
        )
        assertFalse(
            RelayAnswer.parse(
                """{"ok":true,"command":"push","data":{"action":"pushed"}}"""
            ).mirrorPending
        )
    }
}
