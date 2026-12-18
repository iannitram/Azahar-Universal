// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM tests for per-game "Sync this game" opt-out (#17) and the `needsSignIn` "Sign in again"
 * notice path in [SyncCoordinator] (#36). Synthetic title IDs and saves only (M14).
 */
class TitleSyncPrefsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val user by lazy { tmp.newFolder("user") }
    private val work by lazy { tmp.newFolder("work") }
    private val fs by lazy { FileSaveFs(user) }
    private val worker = Executors.newSingleThreadExecutor()

    private val titleIdA = 0x0004000000000001L
    private val idA = AzaharLayout.titleId(titleIdA)
    private val titleA = SyncTitle(idA, "Synthetic Game A", listOf(0x0001L))

    private val titleIdB = 0x0004000000000002L
    private val idB = AzaharLayout.titleId(titleIdB)

    @After
    fun tearDown() {
        worker.shutdownNow()
    }

    private fun prepareLocal(titleId: String, bytes: ByteArray) {
        val data = AzaharLayout.dataDir(titleId)
        val save = AzaharLayout.saveDir(titleId)
        File(user, "$data/${AzaharLayout.METADATA_FILE}").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(16))
        }
        File(user, "$save/main").apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }
    }

    private fun readLocal(titleId: String): ByteArray =
        File(user, "${AzaharLayout.saveDir(titleId)}/main").readBytes()

    private class RecordingHost : SyncHost {
        override val isAlive: Boolean = true
        override val isChangingConfigurations: Boolean = false

        val notices = CopyOnWriteArrayList<String>()
        val signInAgainNotices = CopyOnWriteArrayList<String>()

        override fun runOnUi(block: () -> Unit) = block()

        override fun showProgress(text: String) = Unit

        override fun showNotice(text: String) {
            notices += text
        }

        override fun showSignInAgainNotice(text: String) {
            signInAgainNotices += text
        }

        override fun showPrompt(
            message: String,
            options: List<String>,
            onSelect: (Int) -> Unit,
            onDismiss: () -> Unit
        ): PromptDialogHandle? = null

        override fun closeEmulation() = Unit
    }

    // --- Issue #17: Per-game "Sync this game" off switch ---

    @Test
    fun newTitleIsEnabledByDefaultAndTogglingOneDoesNotAffectOthers() {
        val prefs = TitleSyncPrefs(InMemorySyncPreferenceStore())

        assertTrue(prefs.isSyncEnabled(titleIdA))
        assertTrue(prefs.isSyncEnabled(idA))
        assertTrue(prefs.isSyncEnabled(titleIdB))

        prefs.setSyncEnabled(titleIdA, false)

        assertFalse(prefs.isSyncEnabled(titleIdA))
        assertFalse(prefs.isSyncEnabled(idA.uppercase()))
        assertTrue(prefs.isSyncEnabled(titleIdB))
    }

    @Test
    fun switchedOffGameStartsRunsAndQuitsWithNoPullPushCheckpointOrMark() {
        prepareLocal(idA, "local-v1".toByteArray())
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server-v1".toByteArray()))
        }
        val relay = FakeRelay(service)
        val engine = SyncEngine(relay, fs, work, conflicts = ConflictRule.NEWEST_WINS)
        val prefs = TitleSyncPrefs(InMemorySyncPreferenceStore()).apply {
            setSyncEnabled(titleIdA, false)
        }
        val coordinator = SyncCoordinator(
            worker = worker,
            isTitleEnabled = { prefs.isSyncEnabled(it) }
        )
        coordinator.attach(RecordingHost())

        val session = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(session.beforeBoot())

        // Simulate background checkpoint and quit while switched off.
        coordinator.checkpointCurrent()
        prepareLocal(idA, "local-v2".toByteArray())
        session.gameEnded()
        coordinator.awaitQuit()

        assertTrue("Expected zero relay calls, got: ${relay.calls}", relay.calls.isEmpty())
        assertNull("Switched-off game must not set an open-elsewhere mark", service.mark)
        assertFalse("Switched-off game must not leave push-waiting", engine.pushWaiting(titleA))
        assertArrayEquals("local-v2".toByteArray(), readLocal(idA))
    }

    @Test
    fun optOutPersistsAcrossRestarts() {
        val prefsFile = File(tmp.newFolder("prefs"), "save_sync_prefs.properties")
        val firstRun = TitleSyncPrefs(FileSyncPreferenceStore(prefsFile))
        assertTrue(firstRun.isSyncEnabled(titleIdA))

        firstRun.setSyncEnabled(titleIdA, false)
        assertFalse(firstRun.isSyncEnabled(titleIdA))

        // Simulate app restart with a brand-new store and TitleSyncPrefs on the same file.
        val afterRestart = TitleSyncPrefs(FileSyncPreferenceStore(prefsFile))
        assertFalse(afterRestart.isSyncEnabled(titleIdA))
        assertTrue(afterRestart.isSyncEnabled(titleIdB))

        afterRestart.setSyncEnabled(titleIdA, true)
        val afterSecondRestart = TitleSyncPrefs(FileSyncPreferenceStore(prefsFile))
        assertTrue(afterSecondRestart.isSyncEnabled(titleIdA))
    }

    @Test
    fun corruptPropertiesFileFallsBackToDefaultEnabledWithoutCrashing() {
        val prefsFile = File(tmp.newFolder("corrupt-prefs"), "save_sync_prefs.properties")
        prefsFile.writeText("sync_title_$idA=\\uZZZZ\n")

        val prefs = TitleSyncPrefs(FileSyncPreferenceStore(prefsFile))
        assertTrue(prefs.isSyncEnabled(titleIdA))

        prefs.setSyncEnabled(titleIdA, false)
        val reloaded = TitleSyncPrefs(FileSyncPreferenceStore(prefsFile))
        assertFalse(reloaded.isSyncEnabled(titleIdA))
    }

    @Test
    fun switchingBackOnSyncsOnNextStartAndAppliesConflictRule() {
        prepareLocal(idA, "v1".toByteArray())
        val service = FakeService()
        val relay = FakeRelay(service)
        val engine = SyncEngine(relay, fs, work, conflicts = ConflictRule.NEWEST_WINS)
        val prefs = TitleSyncPrefs(InMemorySyncPreferenceStore())
        val host = RecordingHost()
        val coordinator = SyncCoordinator(
            worker = worker,
            isTitleEnabled = { prefs.isSyncEnabled(it) }
        )
        coordinator.attach(host)

        // Initial synced session so both sides share revision 1.
        val initial = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(initial.beforeBoot())
        initial.gameEnded()
        coordinator.awaitQuit()
        assertEquals(1L, service.current?.number)

        // Turn sync off for this game; both sides change while it is off.
        prefs.setSyncEnabled(titleIdA, false)
        relay.calls.clear()
        service.pushFrom("other-device", mapOf("savedata/main" to "server-newer".toByteArray()))
        val offSession = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(offSession.beforeBoot())
        prepareLocal(idA, "local-older".toByteArray())
        offSession.gameEnded()
        coordinator.awaitQuit()
        assertTrue(relay.calls.isEmpty())

        // Turn sync back on: next start pulls and resolves the conflict (newest wins).
        prefs.setSyncEnabled(titleIdA, true)
        relay.localSavedAt = service.now - 60L
        val resumed = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(resumed.beforeBoot())

        assertTrue(relay.calls.any { it.startsWith("pull") })
        assertArrayEquals("server-newer".toByteArray(), readLocal(idA))
        assertEquals("tablet", service.mark)

        resumed.gameEnded()
        coordinator.awaitQuit()
        assertTrue(relay.calls.contains("push"))
        assertNull(service.mark)
    }

    // --- Issue #36: needsSignIn notice action and store ---

    @Test
    fun needsSignInNoticeShowsSignInAgainActionAndMarksStore() {
        prepareLocal(idA, "local-v1".toByteArray())
        val service = FakeService()
        val relay = FakeRelay(service).apply {
            failWith = "reauth_needed"
        }
        val engine = SyncEngine(relay, fs, work, conflicts = ConflictRule.NEWEST_WINS)
        val needsStore = PreferenceNeedsSignInStore(InMemorySyncPreferenceStore())
        val host = RecordingHost()
        val coordinator = SyncCoordinator(
            worker = worker,
            onSignInNeeded = { needsStore.setNeeded(true) },
            onSyncSucceeded = { needsStore.setNeeded(false) }
        )
        coordinator.attach(host)

        val session = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(session.beforeBoot())

        assertTrue("Expected NeedsSignInStore to be marked", needsStore.isNeeded())
        assertEquals(listOf(Words.signInAgain(titleA.name)), host.signInAgainNotices)
        assertTrue("Plain notice must not be used for needsSignIn", host.notices.isEmpty())

        // Once the player signs in again and a later sync succeeds, the flag clears.
        session.gameEnded()
        coordinator.awaitQuit()
        relay.failWith = null
        host.signInAgainNotices.clear()

        val next = coordinator.open { SessionSetup(titleA, engine) }
        assertTrue(next.beforeBoot())
        assertFalse("Successful sync must clear NeedsSignInStore", needsStore.isNeeded())
        assertTrue(host.signInAgainNotices.isEmpty())
        next.gameEnded()
        coordinator.awaitQuit()
    }
}
