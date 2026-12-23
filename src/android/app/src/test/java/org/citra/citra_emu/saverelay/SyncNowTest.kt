// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: per-game manual "Sync now" tests (S2). Synthetic data only (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncNowTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val titleId = "0004000000001234"
    private val title = SyncTitle(titleId, "Synthetic Adventure", emptyList())

    private class RecordingPrompter(private val choice: ConflictChoice = ConflictChoice.CANCEL) :
        SyncPrompter {
        var conflictAsked = 0
        val notices = mutableListOf<String>()
        override fun progress(text: String) = Unit
        override fun notice(text: String) {
            notices += text
        }
        override fun askHeld(gameName: String, device: String, since: String) = HeldChoice.CANCEL
        override fun askConflict(
            gameName: String,
            server: RelaySide?,
            local: RelaySide?
        ): ConflictChoice {
            conflictAsked++
            return choice
        }
    }

    private fun setupUserDir(saveBytes: ByteArray? = "local-v1".toByteArray()): File {
        val userDir = tmp.newFolder("user-${System.nanoTime()}")
        if (saveBytes != null) {
            val dataDir = File(userDir, AzaharLayout.dataDir(titleId)).apply { mkdirs() }
            File(dataDir, AzaharLayout.METADATA_FILE).writeBytes(ByteArray(16) { 1 })
            val saveDir = File(dataDir, AzaharLayout.SAVE_ARCHIVE).apply { mkdirs() }
            File(saveDir, "main.sav").writeBytes(saveBytes)
        }
        return userDir
    }

    private fun readLocalSave(userDir: File): String =
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").readText()

    @Test
    fun syncNowPullsNewerRemoteAndClearsOpenElsewhereMark() {
        val userDir = setupUserDir("old-local".toByteArray())
        val workDir = tmp.newFolder("work-pull")
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        // Baseline sync so the title has history on this device.
        assertTrue(engine.syncNow(title, ui).ok)
        assertNull(service.mark)

        // Console pushes a newer save.
        service.pushFrom("console", mapOf("savedata/main.sav" to "from-console".toByteArray()))
        ui.notices.clear()

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("from-console", readLocalSave(userDir))
        assertNull(service.mark)
    }

    @Test
    fun syncNowPushesNewerLocalAndClearsOpenElsewhereMark() {
        val userDir = setupUserDir("local-v1".toByteArray())
        val workDir = tmp.newFolder("work-push")
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        assertTrue(engine.syncNow(title, ui).ok)
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").writeText("local-v2")

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("local-v2", String(service.current!!.files["savedata/main.sav"]!!))
        assertNull(service.mark)
    }

    @Test
    fun syncNowResolvesConflictWithNewestWinsAndClearsMark() {
        val userDir = setupUserDir("base".toByteArray())
        val workDir = tmp.newFolder("work-conflict")
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        assertTrue(engine.syncNow(title, ui).ok)
        service.pushFrom("console", mapOf("savedata/main.sav" to "console-newer".toByteArray()))
        relay.localSavedAt = service.current!!.time - 60
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").writeText("tablet-older")
        ui.notices.clear()

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("console-newer", readLocalSave(userDir))
        assertNull(service.mark)
        assertTrue(ui.notices.any { it.contains("the service is kept") })
    }

    @Test
    fun syncNowRefusesWhenHeldOnAnotherDeviceWithoutStealingMark() {
        val userDir = setupUserDir("local-v1".toByteArray())
        val workDir = tmp.newFolder("work-held")
        val service = FakeService()
        service.mark = "new-3ds-xl"
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        val result = engine.syncNow(title, ui)
        assertFalse(result.ok)
        assertEquals("held", result.outcome)
        assertEquals("new-3ds-xl", service.mark)
        assertTrue(result.notice!!.contains("new-3ds-xl"))
    }

    @Test
    fun syncNowReportsOfflineAndNeedsSignInCleanly() {
        val userDir = setupUserDir("local-v1".toByteArray())
        val workDir = tmp.newFolder("work-errors")
        val service = FakeService()
        service.reachable = false
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        val offline = engine.syncNow(title, ui)
        assertFalse(offline.ok)
        assertEquals("offline", offline.outcome)
        assertTrue(offline.notice!!.contains("No connection"))

        service.reachable = true
        relay.failWith = "reauth_needed"
        val reauth = engine.syncNow(title, ui)
        assertFalse(reauth.ok)
        assertTrue(reauth.needsSignIn)
    }

    @Test
    fun syncNowHandlesNotStartedYetTitleWithoutSettingMark() {
        val userDir = setupUserDir(saveBytes = null)
        val workDir = tmp.newFolder("work-empty")
        val service = FakeService()
        service.pushFrom("console", mapOf("savedata/main.sav" to "console-save".toByteArray()))
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("not_started_yet", result.outcome)
        assertNull(service.mark)
        assertTrue(result.notice!!.contains("Start it once here"))
    }

    @Test
    fun syncNowPushFailureAfterPullMarksPushWaitingAndRetryClearsMark() {
        val userDir = setupUserDir("old-local".toByteArray())
        val workDir = tmp.newFolder("work-partial")
        val service = FakeService()
        val relay = object : RelayClient {
            val inner = FakeRelay(service, device = "tablet")
            var failNextPush = false

            override fun pull(manifestJson: String, savesDir: String, resolve: String?) =
                inner.pull(manifestJson, savesDir, resolve)

            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                if (failNextPush) {
                    failNextPush = false
                    return """{"ok":false,"command":"push",""" +
                        """"error":{"code":"io","message":"drop"}}"""
                }
                return inner.push(manifestJson, savesDir, resolve)
            }

            override fun checkpoint(manifestJson: String, savesDir: String, resolve: String?) =
                inner.checkpoint(manifestJson, savesDir, resolve)

            override fun status(manifestJson: String, savesDir: String) =
                inner.status(manifestJson, savesDir)

            override fun resolveConflict(reportJson: String?) = inner.resolveConflict(reportJson)

            override fun remark(game: String) = inner.remark(game)

            override fun history(game: String) = inner.history(game)

            override fun restore(manifestJson: String, savesDir: String, entry: String) =
                inner.restore(manifestJson, savesDir, entry)
        }
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        assertTrue(engine.syncNow(title, ui).ok)
        service.pushFrom("console", mapOf("savedata/main.sav" to "from-console".toByteArray()))
        relay.failNextPush = true

        val partial = engine.syncNow(title, ui)
        assertFalse(partial.ok)
        assertEquals("from-console", readLocalSave(userDir))
        assertTrue(engine.pushWaiting(title))
        assertFalse(partial.notice!!.contains("unchanged"))

        val retry = engine.syncNow(title, ui)
        assertTrue(retry.ok)
        assertFalse(engine.pushWaiting(title))
        assertNull(service.mark)
    }

    @Test
    fun syncNowResolvesConflictKeepingNewerLocalAndClearsMark() {
        val userDir = setupUserDir("base".toByteArray())
        val workDir = tmp.newFolder("work-local-wins")
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        assertTrue(engine.syncNow(title, ui).ok)
        service.pushFrom("console", mapOf("savedata/main.sav" to "console-older".toByteArray()))
        relay.localSavedAt = service.current!!.time + 120
        relay.ruleAnswer = relay.ruled(SyncEngine.KEEP_LOCAL)
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").writeText("tablet-newer")
        ui.notices.clear()

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("tablet-newer", String(service.current!!.files["savedata/main.sav"]!!))
        assertNull(service.mark)
        assertTrue(result.notice!!.contains("this device is newer"))
    }

    /** Both sides changed since the last sync and the shared rule answers "ask". */
    private fun undecidedConflict(): Triple<File, FakeRelay, SyncEngine> {
        val userDir = setupUserDir("base".toByteArray())
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val workDir = tmp.newFolder("work-${System.nanoTime()}")
        val engine = SyncEngine(relay, FileSaveFs(userDir), workDir)
        assertTrue(engine.syncNow(title, RecordingPrompter()).ok)
        service.pushFrom("console", mapOf("savedata/main.sav" to "console".toByteArray()))
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").writeText("tablet")
        relay.ruleAnswer = relay.ruled(null)
        relay.calls.clear()
        return Triple(userDir, relay, engine)
    }

    @Test
    fun syncNowAsksWhenTheRuleCannotDecideAndCancelChangesNothing() {
        val (userDir, relay, engine) = undecidedConflict()
        val ui = RecordingPrompter(ConflictChoice.CANCEL)

        val result = engine.syncNow(title, ui)

        assertEquals(1, ui.conflictAsked)
        assertFalse(result.ok)
        assertEquals("conflict_cancel", result.outcome)
        assertEquals(Words.conflictUndecided(title.name), result.notice)
        assertEquals(listOf(Words.conflictUndecided(title.name)), ui.notices)
        assertEquals(listOf("pull"), relay.calls)
        assertEquals("tablet", readLocalSave(userDir))
        assertEquals("console", String(relay.service.current!!.files["savedata/main.sav"]!!))
    }

    /** "Sync now" as the menu runs it, with the question answered on another thread. */
    private fun syncNowAnswering(engine: SyncEngine, vararg answers: Int?): SyncNowResult {
        val screen = Executors.newSingleThreadExecutor()
        try {
            val ui = SyncNowPrompter { message, options, onAnswer ->
                assertTrue(message.contains(title.name))
                assertEquals(3, options.size)
                screen.execute { answers.forEach(onAnswer) }
            }
            return engine.syncNow(title, ui)
        } finally {
            screen.shutdown()
        }
    }

    @Test
    fun theMenusQuestionIsAnsweredWithTheChosenOption() {
        val (localDir, localRelay, localEngine) = undecidedConflict()
        // The dialog's dismissal follows the button; only the first answer counts.
        assertTrue(syncNowAnswering(localEngine, 1, null).ok)
        assertEquals("tablet", readLocalSave(localDir))
        assertEquals("tablet", String(localRelay.service.current!!.files["savedata/main.sav"]!!))

        val (serverDir, serverRelay, serverEngine) = undecidedConflict()
        assertTrue(syncNowAnswering(serverEngine, 0, null).ok)
        assertEquals("console", readLocalSave(serverDir))
        assertNull(serverRelay.service.mark)
    }

    @Test
    fun theMenusQuestionCancelledOrGoneUnansweredChangesNothing() {
        for (answer in listOf(2, null)) {
            val (userDir, relay, engine) = undecidedConflict()

            val result = syncNowAnswering(engine, answer)

            assertEquals("conflict_cancel", result.outcome)
            assertEquals(Words.conflictUndecided(title.name), result.notice)
            assertEquals(listOf("pull"), relay.calls)
            assertEquals("tablet", readLocalSave(userDir))
            assertEquals("console", String(relay.service.current!!.files["savedata/main.sav"]!!))
        }
    }

    @Test
    fun syncNowFollowsThePlayersChoiceWhenTheRuleCannotDecide() {
        val (userDir, relay, engine) = undecidedConflict()
        val ui = RecordingPrompter(ConflictChoice.KEEP_LOCAL)

        val result = engine.syncNow(title, ui)

        assertTrue(result.ok)
        assertEquals("tablet", readLocalSave(userDir))
        assertEquals("tablet", String(relay.service.current!!.files["savedata/main.sav"]!!))
        assertEquals(Words.syncedNow(title.name), result.notice)
    }

    @Test
    fun syncNowFirstSyncKeepsServerAndClearsMark() {
        val userDir = setupUserDir("local-first".toByteArray())
        val workDir = tmp.newFolder("work-first")
        val service = FakeService()
        service.pushFrom("console", mapOf("savedata/main.sav" to "console-first".toByteArray()))
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertEquals("console-first", readLocalSave(userDir))
        assertNull(service.mark)
        assertTrue(result.notice!!.contains("Loaded"))
    }

    @Test
    fun syncNowFlushesWaitingPushAndClearsCheckpointFailedFlag() {
        val userDir = setupUserDir("local-v1".toByteArray())
        val workDir = tmp.newFolder("work-waiting")
        val service = FakeService()
        val relay = FakeRelay(service, device = "tablet")
        val engine = SyncEngine(
            relay,
            FileSaveFs(userDir),
            workDir
        )
        val ui = RecordingPrompter()

        assertTrue(engine.syncNow(title, ui).ok)
        File(userDir, "${AzaharLayout.saveDir(titleId)}/main.sav").writeText("unsynced-quit")
        engine.markPushWaiting(title)
        engine.checkpointFailedFile(title).apply {
            parentFile?.mkdirs()
            writeText("$titleId\n")
        }

        val result = engine.syncNow(title, ui)
        assertTrue(result.ok)
        assertFalse(engine.pushWaiting(title))
        assertFalse(engine.checkpointFailedFile(title).isFile)
        assertEquals("unsynced-quit", String(service.current!!.files["savedata/main.sav"]!!))
    }

    @Test
    fun coordinatorHasActiveSessionClearsAfterGameEnded() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val userDir = setupUserDir("local-v1".toByteArray())
            val workDir = tmp.newFolder("work-coord")
            val service = FakeService()
            val relay = FakeRelay(service, device = "tablet")
            val engine = SyncEngine(
                relay,
                FileSaveFs(userDir),
                workDir
            )
            val coordinator = SyncCoordinator(worker = worker)
            coordinator.attach(
                object : SyncHost {
                    override val isAlive: Boolean = true
                    override val isChangingConfigurations: Boolean = false
                    override fun runOnUi(block: () -> Unit) = block()
                    override fun showProgress(text: String) {}
                    override fun showNotice(text: String) {}
                    override fun showPrompt(
                        message: String,
                        options: List<String>,
                        onSelect: (Int) -> Unit,
                        onDismiss: () -> Unit
                    ): PromptDialogHandle? = null
                    override fun closeEmulation() {}
                }
            )
            assertFalse(coordinator.hasActiveSession())

            val session = coordinator.open { SessionSetup(title, engine) }
            assertTrue(coordinator.hasActiveSession())
            assertTrue(session.beforeBoot())
            session.gameEnded()
            coordinator.awaitQuit(2_000L) {}
            assertFalse(coordinator.hasActiveSession())
        } finally {
            worker.shutdownNow()
        }
    }
}
