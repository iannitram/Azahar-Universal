// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).
//
// Pure-JVM tests for SyncCoordinator: cancel-on-prompt closing emulation, finishing host aborting
// boot, game-switch cancellation/serialisation, and rotation/multi-window prompt preservation.
// Synthetic data only (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncCoordinatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val user by lazy { tmp.newFolder("user") }
    private val work by lazy { tmp.newFolder("work") }
    private val fs by lazy { FileSaveFs(user) }
    private val worker = Executors.newSingleThreadExecutor()

    private val idA = "0004000000f0e100"
    private val titleA = SyncTitle(idA, "Game A", listOf(0xf0e1L))
    private val idB = "0004000000f0e200"
    private val titleB = SyncTitle(idB, "Game B", listOf(0xf0e2L))
    private val idC = "0004000000f0e300"
    private val titleC = SyncTitle(idC, "Game C", listOf(0xf0e3L))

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

    private class FakeHost : SyncHost {
        @Volatile
        private var alive = true

        @Volatile
        var onIsAliveRead: (() -> Unit)? = null

        override var isAlive: Boolean
            get() {
                onIsAliveRead?.invoke()
                return alive
            }
            set(value) {
                alive = value
            }

        @Volatile
        override var isChangingConfigurations = false

        @Volatile
        var closed = false

        @Volatile
        var returnNullPrompt = false

        val shownPrompts = CopyOnWriteArrayList<String>()
        val progressMessages = CopyOnWriteArrayList<String>()
        val notices = CopyOnWriteArrayList<String>()
        val promptShownLatch = AtomicReference(CountDownLatch(1))
        val noticeShownLatch = AtomicReference(CountDownLatch(1))
        val dismissedLatch = AtomicReference(CountDownLatch(1))
        private val savingShownLatch = AtomicReference(CountDownLatch(1))

        private var activeSelect: ((Int) -> Unit)? = null
        private var activeDismiss: (() -> Unit)? = null

        @Volatile
        var silentlyDismissed = 0

        override fun runOnUi(block: () -> Unit) = block()

        override fun showProgress(text: String) {
            progressMessages += text
            if (text == Words.SAVING) savingShownLatch.get().countDown()
        }

        override fun showNotice(text: String) {
            notices += text
            noticeShownLatch.get().countDown()
        }

        override fun showPrompt(
            message: String,
            options: List<String>,
            onSelect: (Int) -> Unit,
            onDismiss: () -> Unit
        ): PromptDialogHandle? {
            shownPrompts += message
            if (returnNullPrompt) {
                promptShownLatch.get().countDown()
                return null
            }
            activeSelect = onSelect
            activeDismiss = onDismiss
            promptShownLatch.get().countDown()
            return object : PromptDialogHandle {
                override fun dismissSilently() {
                    silentlyDismissed++
                    dismissedLatch.get().countDown()
                    activeDismiss?.invoke()
                }
            }
        }

        override fun closeEmulation() {
            closed = true
        }

        fun select(index: Int) {
            activeSelect?.invoke(index)
        }

        fun resetPromptLatch() {
            promptShownLatch.set(CountDownLatch(1))
        }

        /** Waits until a session shows the saving line (it does so once queued behind another). */
        fun awaitSaving(): Boolean = savingShownLatch.get().await(3, TimeUnit.SECONDS)

        fun resetSavingLatch() {
            savingShownLatch.set(CountDownLatch(1))
        }
    }

    /** Records begin/end so a test can check the keep-alive is busy while a push is held. */
    private class RecordingKeepAlive : KeepAlive {
        val begins = AtomicInteger(0)
        val ends = AtomicInteger(0)
        val busy: Int get() = begins.get() - ends.get()

        override fun begin() {
            begins.incrementAndGet()
        }

        override fun end() {
            ends.incrementAndGet()
        }
    }

    @Test
    fun cancellingHeldOrConflictClosesEmulationHost() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
            mark = "console"
        }
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)

        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(host.promptShownLatch.get().await(3, TimeUnit.SECONDS))
        // Index 2 is "Cancel".
        host.select(2)

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
        assertTrue(host.closed)
        assertEquals("console", service.mark)

        // Same for a later conflict Cancel.
        service.mark = null
        host.closed = false
        host.resetPromptLatch()
        val syncedRelay = FakeRelay(service).apply {
            val hash = SaveMap.sha256("local".toByteArray().inputStream())
            last = 1L to mapOf("savedata/main" to hash)
            ruleAnswer = ruled(null)
        }
        service.pushFrom("console", mapOf("savedata/main" to "server 2".toByteArray()))
        prepareLocal(idA, "local 2".toByteArray())

        val session2 = coordinator.open { SessionSetup(titleA, SyncEngine(syncedRelay, fs, work)) }
        val boot2 = AtomicReference<Boolean>()
        val emuDone2 = CountDownLatch(1)
        Thread {
            boot2.set(session2.beforeBoot())
            session2.gameEnded()
            emuDone2.countDown()
        }.start()

        assertTrue(host.promptShownLatch.get().await(3, TimeUnit.SECONDS))
        host.select(2)

        assertTrue(emuDone2.await(3, TimeUnit.SECONDS))
        assertFalse(boot2.get())
        assertTrue(host.closed)
    }

    @Test
    fun aBackgroundCheckpointPushesTheOpenGameAndKeepsTheMark() {
        val service = FakeService()
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        coordinator.attach(FakeHost())
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        assertEquals("tablet", service.mark)
        relay.calls.clear()
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())

        coordinator.checkpointCurrent(timeoutMs = 2000)

        assertEquals(listOf("checkpoint"), relay.calls)
        assertEquals("tablet", service.mark)
        assertArrayEquals("played".toByteArray(), service.current!!.files["savedata/main"])
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        assertEquals(null, service.mark)
    }

    @Test
    fun cancellingDuringPullPreventsBootAndClearsMark() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
        }
        val pullStarted = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val innerRelay = FakeRelay(service)
        val slowRelay = object : RelayClient by innerRelay {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                if (resolve == null) {
                    pullStarted.countDown()
                    releasePull.await(5, TimeUnit.SECONDS)
                }
                return innerRelay.pull(manifestJson, savesDir, resolve)
            }
        }
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(slowRelay, fs, work)) }

        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(pullStarted.await(3, TimeUnit.SECONDS))
        // Simulate EmulationActivity.onDestroy(isFinishing): cancel before awaitQuit.
        coordinator.cancelCurrent()
        host.isAlive = false
        releasePull.countDown()

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
        assertFalse(host.closed)
        coordinator.awaitQuit()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        // The mark written by the completed pull was cleared by gameEnded()'s quit push.
        assertEquals(null, service.mark)
    }

    @Test
    fun detachedOrFinishingHostPreventsBootEvenWhenRelayUnavailable() {
        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)
        val session = coordinator.open { null }
        coordinator.detach(host)

        assertFalse(session.beforeBoot())
        session.gameEnded()
        assertTrue(session.done.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun gameSwitchCancelsBootingSessionAndSerializesQuitBeforeNextLaunch() {
        val serviceA = FakeService()
        val serviceB = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "game b server".toByteArray()))
        }
        prepareLocal(idA, "game a local".toByteArray())
        prepareLocal(idB, "game b local".toByteArray())

        val events = CopyOnWriteArrayList<String>()
        val quitStarted = CountDownLatch(1)
        val releaseQuitA = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                events += "pushA:start"
                quitStarted.countDown()
                releaseQuitA.await(5, TimeUnit.SECONDS)
                return innerA.push(manifestJson, savesDir, resolve).also { events += "pushA:end" }
            }
        }
        val innerB = FakeRelay(serviceB)
        val relayB = object : RelayClient by innerB {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                events += "pullB:start"
                return innerB.pull(manifestJson, savesDir, resolve).also { events += "pullB:end" }
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 50, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)

        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        val gameADone = CountDownLatch(1)
        Thread {
            sessionA.gameEnded()
            gameADone.countDown()
        }.start()
        assertTrue(quitStarted.await(3, TimeUnit.SECONDS))

        // Switch games with a short 50ms wait; awaitQuit times out while pushA is still busy.
        val savingToasts = AtomicInteger(0)
        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 50) { savingToasts.incrementAndGet() }
        assertEquals(1, savingToasts.get())

        val sessionB = coordinator.open { SessionSetup(titleB, SyncEngine(relayB, fs, work)) }
        val bootB = AtomicReference<Boolean>()
        val emuBDone = CountDownLatch(1)
        Thread {
            bootB.set(sessionB.beforeBoot())
            sessionB.gameEnded()
            emuBDone.countDown()
        }.start()

        // Wait briefly to confirm pullB has NOT started while pushA is still running.
        Thread.sleep(100)
        assertFalse(events.contains("pullB:start"))

        releaseQuitA.countDown()
        assertTrue(gameADone.await(3, TimeUnit.SECONDS))
        assertTrue(emuBDone.await(3, TimeUnit.SECONDS))
        assertTrue(bootB.get())

        val pushEndIdx = events.indexOf("pushA:end")
        val pullStartIdx = events.indexOf("pullB:start")
        assertTrue(
            "expected pushA:end before pullB:start in $events",
            pushEndIdx in 0 until pullStartIdx
        )
        assertArrayEquals(
            "game b server".toByteArray(),
            File(user, "${AzaharLayout.saveDir(idB)}/main").readBytes()
        )
    }

    @Test
    fun switchToUnsyncedGamePreservesPendingQuitForAwaitQuit() {
        val serviceA = FakeService()
        prepareLocal(idA, "game a".toByteArray())
        val quitStarted = CountDownLatch(1)
        val releaseQuitA = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                quitStarted.countDown()
                releaseQuitA.await(5, TimeUnit.SECONDS)
                return innerA.push(manifestJson, savesDir, resolve)
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 50, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)
        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        sessionA.gameEnded()
        assertTrue(quitStarted.await(3, TimeUnit.SECONDS))

        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        // Switching to homebrew / unsynced game: openNone must keep sessionA tracked.
        coordinator.openNone()

        val waited = AtomicInteger(0)
        val awaitThread = Thread {
            coordinator.awaitQuit(timeoutMs = 3000) { waited.incrementAndGet() }
        }
        awaitThread.start()
        Thread.sleep(60)
        releaseQuitA.countDown()
        awaitThread.join(3000)
        assertEquals(1, waited.get())
        assertEquals(0L, sessionA.done.count)
    }

    @Test
    fun rotationDetachPreservesAndRepresentsHeldPromptOnRecreatedHost() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
            mark = "console"
        }
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 2000)
        val host1 = FakeHost()
        val host2 = FakeHost()
        coordinator.attach(host1)

        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(host1.promptShownLatch.get().await(3, TimeUnit.SECONDS))

        // Rotate: old host detaches with isChangingConfigurations = true, then new host attaches.
        host1.isChangingConfigurations = true
        coordinator.detach(host1)
        host1.isAlive = false
        // detach may return before the presenting thread dismisses the handle itself (the slot's
        // handle is only stored after showPrompt returns), so wait for that dismissal first.
        assertTrue(host1.dismissedLatch.get().await(3, TimeUnit.SECONDS))
        assertEquals(1, host1.silentlyDismissed)
        assertFalse(session.cancelled)

        // New recreated activity attaches and gets the same Held prompt.
        coordinator.attach(host2)
        assertTrue(host2.promptShownLatch.get().await(3, TimeUnit.SECONDS))
        assertEquals(1, host2.shownPrompts.size)

        // Tap "Play anyway" (index 1) on the rotated host.
        host2.select(1)
        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertTrue(bootResult.get())
        assertFalse(host2.closed)
    }

    @Test
    fun nonConfigurationDetachAbortsOpenPromptWithCancel() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
            mark = "console"
        }
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 2000)
        val host = FakeHost()
        coordinator.attach(host)
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }

        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(host.promptShownLatch.get().await(3, TimeUnit.SECONDS))
        host.isChangingConfigurations = false
        coordinator.detach(host)

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
    }

    @Test
    fun switchCancelsBeforeStopAndSupersededSessionNeverBoots() {
        val serviceA = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "a server".toByteArray()))
        }
        prepareLocal(idA, "a local".toByteArray())
        prepareLocal(idB, "b local".toByteArray())

        val pullStarted = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val slowA = object : RelayClient by innerA {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                if (resolve == null) {
                    pullStarted.countDown()
                    releasePull.await(5, TimeUnit.SECONDS)
                }
                return innerA.pull(manifestJson, savesDir, resolve)
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 50, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)

        // Part 1: cancelling before stop cancels in-flight beforeBoot and skips "Saving..." toast.
        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(slowA, fs, work)) }
        val bootA = AtomicReference<Boolean>()
        val emuA = CountDownLatch(1)
        Thread {
            bootA.set(sessionA.beforeBoot())
            sessionA.gameEnded()
            emuA.countDown()
        }.start()

        assertTrue(pullStarted.await(3, TimeUnit.SECONDS))
        coordinator.cancelCurrent()
        assertTrue(sessionA.cancelled)
        // The pull is still held, so sessionA is still waited on but shows no toast.
        val savingToasts = AtomicInteger(0)
        coordinator.awaitQuit(timeoutMs = 50) { savingToasts.incrementAndGet() }
        assertEquals(0, savingToasts.get())
        releasePull.countDown()

        assertTrue(emuA.await(3, TimeUnit.SECONDS))
        assertTrue(sessionA.done.await(3, TimeUnit.SECONDS))
        assertFalse(bootA.get())
        assertEquals(null, serviceA.mark)

        // Part 2: a booting old game superseded by open(B) never boots even if pull finishes.
        val pull2Started = CountDownLatch(1)
        val releasePull2 = CountDownLatch(1)
        val serviceA2 = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "a2 server".toByteArray()))
        }
        val innerA2 = FakeRelay(serviceA2)
        val slowA2 = object : RelayClient by innerA2 {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                if (resolve == null) {
                    pull2Started.countDown()
                    releasePull2.await(5, TimeUnit.SECONDS)
                }
                return innerA2.pull(manifestJson, savesDir, resolve)
            }
        }
        val sessionA2 = coordinator.open { SessionSetup(titleA, SyncEngine(slowA2, fs, work)) }
        val bootA2 = AtomicReference<Boolean>()
        val emuA2 = CountDownLatch(1)
        Thread {
            bootA2.set(sessionA2.beforeBoot())
            sessionA2.gameEnded()
            emuA2.countDown()
        }.start()

        assertTrue(pull2Started.await(3, TimeUnit.SECONDS))
        coordinator.open { SessionSetup(titleB, SyncEngine(FakeRelay(FakeService()), fs, work)) }
        releasePull2.countDown()

        assertTrue(emuA2.await(3, TimeUnit.SECONDS))
        assertTrue(sessionA2.done.await(3, TimeUnit.SECONDS))
        assertFalse(bootA2.get())
    }

    @Test
    fun doubleSwitchPreservesSlowQuitOrdering() {
        val serviceA = FakeService()
        val serviceB = FakeService()
        val serviceC = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "game c server".toByteArray()))
        }
        prepareLocal(idA, "game a local".toByteArray())
        prepareLocal(idB, "game b local".toByteArray())
        prepareLocal(idC, "game c local".toByteArray())

        val events = CopyOnWriteArrayList<String>()
        val releaseShutdownA = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                events += "pushA:start"
                return innerA.push(manifestJson, savesDir, resolve).also { events += "pushA:end" }
            }
        }
        val innerC = FakeRelay(serviceC)
        val relayC = object : RelayClient by innerC {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                events += "pullC:start"
                return innerC.pull(manifestJson, savesDir, resolve).also { events += "pullC:end" }
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 20, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)

        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        val emuA = CountDownLatch(1)
        Thread {
            // Game A is still shutting down (TryShutdown) before gameEnded() queues pushA.
            releaseShutdownA.await(5, TimeUnit.SECONDS)
            sessionA.gameEnded()
            emuA.countDown()
        }.start()

        // First switch A -> B while A is still shutting down; B begins waiting on A.
        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        val sessionB = coordinator.open {
            SessionSetup(titleB, SyncEngine(FakeRelay(serviceB), fs, work))
        }
        val bootB = AtomicReference<Boolean>()
        val emuB = CountDownLatch(1)
        Thread {
            bootB.set(sessionB.beforeBoot())
            sessionB.gameEnded()
            emuB.countDown()
        }.start()
        assertTrue(host.awaitSaving())

        // Second switch B -> C before B boots: C's pull must still wait for A's quit push.
        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        val sessionC = coordinator.open { SessionSetup(titleC, SyncEngine(relayC, fs, work)) }
        val bootC = AtomicReference<Boolean>()
        val emuC = CountDownLatch(1)
        Thread {
            bootC.set(sessionC.beforeBoot())
            sessionC.gameEnded()
            emuC.countDown()
        }.start()

        Thread.sleep(100)
        assertFalse(events.contains("pullC:start"))

        releaseShutdownA.countDown()
        assertTrue(emuA.await(3, TimeUnit.SECONDS))
        assertTrue(emuB.await(3, TimeUnit.SECONDS))
        assertTrue(emuC.await(3, TimeUnit.SECONDS))
        assertFalse(bootB.get())
        assertTrue(bootC.get())

        val pushEndIdx = events.indexOf("pushA:end")
        val pullStartIdx = events.indexOf("pullC:start")
        assertTrue(
            "expected pushA:end before pullC:start in $events",
            pushEndIdx in 0 until pullStartIdx
        )
        assertArrayEquals(
            "game c server".toByteArray(),
            File(user, "${AzaharLayout.saveDir(idC)}/main").readBytes()
        )
    }

    @Test
    fun doubleSwitchToOpenNoneAndMidChainFinishWaitForFirstQuit() {
        val serviceA = FakeService()
        val serviceB = FakeService()
        prepareLocal(idA, "game a".toByteArray())
        prepareLocal(idB, "game b".toByteArray())

        // Case 1: A -> B -> openNone while A's quit push is slow.
        val quitStarted = AtomicReference(CountDownLatch(1))
        val releaseQuitA = AtomicReference(CountDownLatch(1))
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                quitStarted.get().countDown()
                releaseQuitA.get().await(5, TimeUnit.SECONDS)
                return innerA.push(manifestJson, savesDir, resolve)
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 20, recreateWaitMs = 500)
        val host = FakeHost()
        coordinator.attach(host)

        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        sessionA.gameEnded()
        assertTrue(quitStarted.get().await(3, TimeUnit.SECONDS))

        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        val sessionB = coordinator.open {
            SessionSetup(titleB, SyncEngine(FakeRelay(serviceB), fs, work))
        }
        val emuB = CountDownLatch(1)
        Thread {
            sessionB.beforeBoot()
            sessionB.gameEnded()
            emuB.countDown()
        }.start()
        assertTrue(host.awaitSaving())

        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        coordinator.openNone()

        val waited1 = AtomicInteger(0)
        val awaitThread1 = Thread {
            coordinator.awaitQuit(timeoutMs = 3000) { waited1.incrementAndGet() }
        }
        awaitThread1.start()
        Thread.sleep(60)
        assertTrue(awaitThread1.isAlive)
        releaseQuitA.get().countDown()
        awaitThread1.join(3000)
        assertTrue(emuB.await(3, TimeUnit.SECONDS))
        assertEquals(1, waited1.get())
        assertEquals(0L, sessionA.done.count)

        // Case 2: finish mid-chain (A -> B, then onDestroy isFinishing while B is awaiting A).
        quitStarted.set(CountDownLatch(1))
        releaseQuitA.set(CountDownLatch(1))
        val sessionA2 = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA2.beforeBoot())
        sessionA2.gameEnded()
        assertTrue(quitStarted.get().await(3, TimeUnit.SECONDS))

        coordinator.cancelCurrent()
        coordinator.awaitQuit(timeoutMs = 20)
        val sessionB2 = coordinator.open {
            SessionSetup(titleB, SyncEngine(FakeRelay(serviceB), fs, work))
        }
        val emuB2 = CountDownLatch(1)
        host.resetSavingLatch()
        Thread {
            sessionB2.beforeBoot()
            sessionB2.gameEnded()
            emuB2.countDown()
        }.start()
        assertTrue(host.awaitSaving())

        coordinator.cancelCurrent()
        val waited2 = AtomicInteger(0)
        val awaitThread2 = Thread {
            coordinator.awaitQuit(timeoutMs = 3000) { waited2.incrementAndGet() }
        }
        awaitThread2.start()
        Thread.sleep(60)
        assertTrue(awaitThread2.isAlive)
        releaseQuitA.get().countDown()
        awaitThread2.join(3000)
        assertTrue(emuB2.await(3, TimeUnit.SECONDS))
        assertEquals(1, waited2.get())
        assertEquals(0L, sessionA2.done.count)
    }

    @Test
    fun unstartedMiddleSessionIsCancelledWithoutWaitingOrPulling() {
        val serviceA = FakeService()
        val serviceB = FakeService()
        prepareLocal(idA, "game a".toByteArray())
        prepareLocal(idB, "game b".toByteArray())

        val quitStarted = CountDownLatch(1)
        val releaseQuitA = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                quitStarted.countDown()
                releaseQuitA.await(5, TimeUnit.SECONDS)
                return innerA.push(manifestJson, savesDir, resolve)
            }
        }
        val pullsB = AtomicInteger(0)
        val innerB = FakeRelay(serviceB)
        val relayB = object : RelayClient by innerB {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                pullsB.incrementAndGet()
                return innerB.pull(manifestJson, savesDir, resolve)
            }
        }

        val coordinator = SyncCoordinator(worker, quitWaitMs = 20, recreateWaitMs = 500)
        coordinator.attach(FakeHost())

        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        sessionA.gameEnded()
        assertTrue(quitStarted.await(3, TimeUnit.SECONDS))

        // B is stopped before it ever starts: it neither waits for A nor pulls.
        val sessionB = coordinator.open { SessionSetup(titleB, SyncEngine(relayB, fs, work)) }
        sessionB.cancel()
        assertEquals(0L, sessionB.done.count)
        assertFalse(sessionB.beforeBoot())
        assertEquals(0, pullsB.get())

        releaseQuitA.countDown()
        coordinator.awaitQuit(timeoutMs = 3000)
        assertEquals(0L, sessionA.done.count)
        assertEquals(0, pullsB.get())
    }

    @Test
    fun interruptWhileWaitingForAnEarlierQuitStopsBootWithoutPulling() {
        val serviceA = FakeService()
        val serviceB = FakeService()
        prepareLocal(idA, "game a".toByteArray())
        prepareLocal(idB, "game b".toByteArray())

        val quitStarted = CountDownLatch(1)
        val releaseQuitA = CountDownLatch(1)
        val innerA = FakeRelay(serviceA)
        val relayA = object : RelayClient by innerA {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                quitStarted.countDown()
                releaseQuitA.await(5, TimeUnit.SECONDS)
                return innerA.push(manifestJson, savesDir, resolve)
            }
        }
        val pullsB = AtomicInteger(0)
        val innerB = FakeRelay(serviceB)
        val relayB = object : RelayClient by innerB {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                pullsB.incrementAndGet()
                return innerB.pull(manifestJson, savesDir, resolve)
            }
        }

        val host = FakeHost()
        val coordinator = SyncCoordinator(worker, quitWaitMs = 20, recreateWaitMs = 500)
        coordinator.attach(host)

        val sessionA = coordinator.open { SessionSetup(titleA, SyncEngine(relayA, fs, work)) }
        assertTrue(sessionA.beforeBoot())
        sessionA.gameEnded()
        assertTrue(quitStarted.await(3, TimeUnit.SECONDS))

        val sessionB = coordinator.open { SessionSetup(titleB, SyncEngine(relayB, fs, work)) }
        val bootB = AtomicReference<Boolean>()
        val flagAfterBoot = AtomicBoolean(false)
        val emuB = CountDownLatch(1)
        val threadB = Thread {
            bootB.set(sessionB.beforeBoot())
            flagAfterBoot.set(Thread.currentThread().isInterrupted)
            sessionB.gameEnded()
            emuB.countDown()
        }
        threadB.start()
        assertTrue(host.awaitSaving())
        threadB.interrupt()

        assertTrue(emuB.await(3, TimeUnit.SECONDS))
        assertFalse(bootB.get())
        assertTrue(flagAfterBoot.get())
        assertEquals(0, pullsB.get())

        releaseQuitA.countDown()
        coordinator.awaitQuit(timeoutMs = 3000)
        assertEquals(0L, sessionA.done.count)
    }

    @Test
    fun cancelBeforeTheWorkerRunsSkipsThePullAndTheSetup() {
        val blocker = CountDownLatch(1)
        worker.submit { blocker.await(5, TimeUnit.SECONDS) }
        val prepared = AtomicBoolean(false)
        val coordinator = SyncCoordinator(worker, quitWaitMs = 20, recreateWaitMs = 500)
        coordinator.attach(FakeHost())

        val session = coordinator.open {
            prepared.set(true)
            SessionSetup(titleA, SyncEngine(FakeRelay(FakeService()), fs, work))
        }
        val boot = AtomicReference<Boolean>()
        val emu = CountDownLatch(1)
        Thread {
            boot.set(session.beforeBoot())
            session.gameEnded()
            emu.countDown()
        }.start()

        // beforeBoot has passed its checks and queued its launch behind the blocker.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!session.started && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(session.started)
        session.cancel()
        blocker.countDown()

        assertTrue(emu.await(3, TimeUnit.SECONDS))
        assertFalse(boot.get())
        assertFalse(prepared.get())
    }

    @Test
    fun recreationBetweenAskHostCheckAndRegistrationShowsPromptOnNewHost() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
            mark = "console"
        }
        prepareLocal(idA, "local".toByteArray())
        val innerRelay = FakeRelay(service)
        val host1 = FakeHost()
        val host2 = FakeHost()
        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 2000)
        coordinator.attach(host1)

        val armed = AtomicBoolean(false)
        val fired = AtomicBoolean(false)
        host1.onIsAliveRead = {
            if (armed.get() && fired.compareAndSet(false, true)) {
                val recreated = CountDownLatch(1)
                Thread {
                    host1.isChangingConfigurations = true
                    coordinator.detach(host1)
                    host1.isAlive = false
                    coordinator.attach(host2)
                    recreated.countDown()
                }.start()
                recreated.await(50, TimeUnit.MILLISECONDS)
            }
        }
        val relay = object : RelayClient by innerRelay {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                val res = innerRelay.pull(manifestJson, savesDir, resolve)
                armed.set(true)
                return res
            }
        }

        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(host2.promptShownLatch.get().await(3, TimeUnit.SECONDS))
        assertEquals(1, host2.shownPrompts.size)
        host2.select(1)

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertTrue(bootResult.get())
    }

    @Test
    fun activeHostReturnsNullWhileRecreatingAndWaitsForNewHost() {
        val service = FakeService().apply { reachable = false }
        prepareLocal(idA, "local".toByteArray())
        val fallbackNotices = CopyOnWriteArrayList<String>()
        val coordinator = SyncCoordinator(
            worker,
            quitWaitMs = 500,
            recreateWaitMs = 2000,
            onFallbackNotice = { fallbackNotices += it }
        )
        val host1 = FakeHost()
        val host2 = FakeHost()
        coordinator.attach(host1)

        // Detach for configuration change while host1.isAlive is still true (pre-super.onDestroy).
        host1.isChangingConfigurations = true
        coordinator.detach(host1)

        val session = coordinator.open {
            SessionSetup(titleA, SyncEngine(FakeRelay(service), fs, work))
        }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        // While recreating, activeHost() must return null so notice waits rather than using host1.
        Thread.sleep(100)
        assertTrue(host1.notices.isEmpty())
        assertTrue(fallbackNotices.isEmpty())

        host1.isAlive = false
        coordinator.attach(host2)

        assertTrue(host2.noticeShownLatch.get().await(3, TimeUnit.SECONDS))
        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertTrue(bootResult.get())
        assertEquals(1, host2.notices.size)
        assertTrue(fallbackNotices.isEmpty())
    }

    @Test
    fun aResumeCountsOnlyWithAnOpenGameAndDiscardsACheckpointMidCopy() {
        val service = FakeService()
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        coordinator.attach(FakeHost())

        // No game open: a resume is not counted (SaveSync.foregrounded is a one-line delegate).
        coordinator.foregrounded()
        assertEquals(0L, coordinator.resumeStamp)

        // The engine reads the coordinator's stamp; a resume lands on the copy's first read.
        val armed = AtomicBoolean(false)
        var fired = false
        var calls = 0
        val files = SaveMap.localFiles(fs, idA, titleA.extdataIds).size
        val hooking = object : SaveFs by fs {
            override fun openInput(path: String): InputStream {
                if (armed.get() && calls++ == files && !fired) {
                    fired = true
                    coordinator.foregrounded()
                }
                return fs.openInput(path)
            }
        }
        val session = coordinator.open {
            SessionSetup(
                titleA,
                SyncEngine(relay, hooking, work, resumeStamp = { coordinator.resumeStamp })
            )
        }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        coordinator.foregrounded()
        assertEquals(1L, coordinator.resumeStamp)
        relay.calls.clear()
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())

        armed.set(true)
        coordinator.checkpointCurrent(timeoutMs = 2000)

        // The resume landed mid-copy: nothing was pushed and the staged copy is gone.
        assertEquals(2L, coordinator.resumeStamp)
        assertTrue(relay.calls.isEmpty())
        assertFalse(File(work, "$idA/saves").exists())
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun aResumeBeforeAQueuedCheckpointReachesTheWorkerSendsNothing() {
        val service = FakeService()
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        coordinator.attach(FakeHost())
        val session = coordinator.open {
            SessionSetup(
                titleA,
                SyncEngine(relay, fs, work, resumeStamp = { coordinator.resumeStamp })
            )
        }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        relay.calls.clear()
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())

        // The worker is busy with another job; the checkpoint queues behind it. checkpointCurrent
        // returns after its short wait with the checkpoint still queued, so the stamp it read is
        // the one from before the resume below.
        val blocker = CountDownLatch(1)
        worker.submit { blocker.await(5, TimeUnit.SECONDS) }
        coordinator.checkpointCurrent(timeoutMs = 50)
        coordinator.foregrounded()
        assertEquals(1L, coordinator.resumeStamp)
        blocker.countDown()

        // The queued checkpoint finds the stamp already moved: it stages nothing and sends nothing.
        val drained = CountDownLatch(1)
        worker.submit { drained.countDown() }
        assertTrue(drained.await(3, TimeUnit.SECONDS))
        assertTrue(relay.calls.isEmpty())
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    /** Opens [titleA] on [relay] and boots it, as the emulation thread does. */
    private fun bootGameA(
        coordinator: SyncCoordinator,
        relay: RelayClient
    ): SyncCoordinator.Session {
        prepareLocal(idA, "local".toByteArray())
        coordinator.attach(FakeHost())
        val session = coordinator.open {
            SessionSetup(
                titleA,
                SyncEngine(relay, fs, work, resumeStamp = { coordinator.resumeStamp })
            )
        }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        return session
    }

    /** Waits until everything queued on the worker so far has run. */
    private fun drainWorker() {
        worker.submit {}.get(3, TimeUnit.SECONDS)
    }

    /** A checkpoint that pushes while the mark is gone and cannot be written back. */
    private fun checkpointWithoutAMark(
        coordinator: SyncCoordinator,
        service: FakeService,
        relay: FakeRelay
    ) {
        service.mark = null
        relay.failMarkWrite = true
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())
        coordinator.checkpointCurrent(timeoutMs = 2000)
        assertEquals(null, service.mark)
        assertTrue(relay.markWaiting)
        relay.failMarkWrite = false
        relay.calls.clear()
    }

    @Test
    fun aResumePutsBackTheMarkAFailedCheckpointWriteLeftOff() {
        val service = FakeService()
        val relay = FakeRelay(service)
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)
        checkpointWithoutAMark(coordinator, service, relay)

        coordinator.foregrounded()
        drainWorker()

        assertEquals("tablet", service.mark)
        assertEquals(listOf("remark"), relay.calls)
        assertEquals(listOf("kept"), relay.remarks)
        // The remark is part of the one resume, not a second one (#38).
        assertEquals(1L, coordinator.resumeStamp)
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        assertEquals(null, service.mark)
    }

    @Test
    fun aResumeWithNoWaitingMarkSendsNothing() {
        val service = FakeService()
        val relay = FakeRelay(service)
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)
        relay.calls.clear()

        coordinator.foregrounded()
        drainWorker()

        assertEquals(listOf("nothing_to_do"), relay.remarks)
        assertTrue(relay.calls.isEmpty())
        assertEquals("tablet", service.mark)
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun aRemarkNeverRunsOnTheThreadThatResumed() {
        val remarkThread = AtomicReference<Thread>()
        val release = CountDownLatch(1)
        val inner = FakeRelay(FakeService())
        val relay = object : RelayClient by inner {
            override fun remark(game: String): String {
                remarkThread.set(Thread.currentThread())
                release.await(5, TimeUnit.SECONDS)
                return inner.remark(game)
            }
        }
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)

        // Returns while the remark is still held.
        coordinator.foregrounded()
        assertEquals(1L, release.count)
        release.countDown()
        drainWorker()

        assertTrue(remarkThread.get() != null && remarkThread.get() !== Thread.currentThread())
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun aRemarkQueuedBeforeAQuitLeavesNoMark() {
        val service = FakeService()
        val relay = FakeRelay(service)
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)
        checkpointWithoutAMark(coordinator, service, relay)

        val blocker = CountDownLatch(1)
        worker.submit { blocker.await(5, TimeUnit.SECONDS) }
        coordinator.foregrounded()
        session.gameEnded()
        blocker.countDown()

        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        drainWorker()
        assertEquals(null, service.mark)
        // The quit had begun when the remark's turn came, so it was dropped.
        assertTrue(relay.remarks.isEmpty())
    }

    @Test
    fun aQuitDuringARemarkStillClearsTheMarkItWrote() {
        val service = FakeService()
        val inner = FakeRelay(service)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val relay = object : RelayClient by inner {
            override fun remark(game: String): String {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return inner.remark(game)
            }
        }
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)
        checkpointWithoutAMark(coordinator, service, inner)

        coordinator.foregrounded()
        assertTrue(started.await(3, TimeUnit.SECONDS))
        session.gameEnded()
        release.countDown()

        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("kept"), inner.remarks)
        assertEquals(null, service.mark)
    }

    @Test
    fun aResumeSendsNoRemarkWithoutAnOpenSyncedGame() {
        val service = FakeService()
        val relay = FakeRelay(service)
        var enabled = true
        val coordinator = SyncCoordinator(
            worker,
            quitWaitMs = 2000,
            recreateWaitMs = 500,
            isTitleEnabled = { enabled }
        )
        coordinator.foregrounded()
        val session = bootGameA(coordinator, relay)

        enabled = false
        coordinator.foregrounded()
        drainWorker()
        enabled = true
        session.cancel()
        coordinator.foregrounded()
        drainWorker()
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        coordinator.foregrounded()
        drainWorker()

        assertTrue(relay.remarks.isEmpty())
    }

    @Test
    fun aResumeBeforeTheGameHasBootedSendsNoRemark() {
        val service = FakeService()
        val inner = FakeRelay(service)
        val pullStarted = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val relay = object : RelayClient by inner {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                pullStarted.countDown()
                releasePull.await(5, TimeUnit.SECONDS)
                return inner.pull(manifestJson, savesDir, resolve)
            }
        }
        prepareLocal(idA, "local".toByteArray())
        val launchDone = CountDownLatch(1)
        val coordinator = SyncCoordinator(
            worker,
            quitWaitMs = 2000,
            recreateWaitMs = 5000,
            log = { if (it.startsWith("launch: ")) launchDone.countDown() }
        )
        val host1 = FakeHost()
        coordinator.attach(host1)
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        assertTrue(pullStarted.await(3, TimeUnit.SECONDS))

        // A resume while the launch sync is still running.
        coordinator.foregrounded()
        // The screen turns: the launch sync ends, but the game waits for the new screen to boot.
        host1.isChangingConfigurations = true
        coordinator.detach(host1)
        releasePull.countDown()
        assertTrue(launchDone.await(3, TimeUnit.SECONDS))
        // A resume after the launch sync and before the boot.
        coordinator.foregrounded()
        drainWorker()
        assertTrue(inner.remarks.isEmpty())

        coordinator.attach(FakeHost())
        emu.join(3000)
        assertTrue(booted.get())
        drainWorker()
        assertTrue(inner.remarks.isEmpty())
        // Once booted, a resume does send it.
        coordinator.foregrounded()
        drainWorker()
        assertEquals(listOf("nothing_to_do"), inner.remarks)
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun aResumeSendsNoRemarkForASessionWhoseQuitPushesNothing() {
        val service = FakeService()
        // A mark left waiting by an earlier session that was killed.
        val relay = FakeRelay(service).apply { markWaiting = true }
        val unreadableFs = object : SaveFs by fs {
            override fun exists(path: String): Boolean = throw IllegalStateException("unreadable")
        }
        prepareLocal(idA, "local".toByteArray())
        val coordinator = SyncCoordinator(worker, quitWaitMs = 2000, recreateWaitMs = 500)
        coordinator.attach(FakeHost())
        val session = coordinator.open {
            SessionSetup(titleA, SyncEngine(relay, unreadableFs, work))
        }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        assertTrue(session.launchSkipsPush)

        coordinator.foregrounded()
        drainWorker()
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))

        // No mark is written that no quit push would clear; the flag waits for a synced session.
        assertTrue(relay.remarks.isEmpty())
        assertTrue(relay.calls.isEmpty())
        assertEquals(null, service.mark)
        assertTrue(relay.markWaiting)
    }

    @Test
    fun aStalledCheckpointHoldsNeitherTheStopNorTheQuitPastTheirBounds() {
        val service = FakeService()
        val inner = FakeRelay(service)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val relay = object : RelayClient by inner {
            override fun checkpoint(
                manifestJson: String,
                savesDir: String,
                resolve: String?
            ): String {
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
                return inner.checkpoint(manifestJson, savesDir, resolve)
            }
        }
        val coordinator = SyncCoordinator(worker, quitWaitMs = 300, recreateWaitMs = 500)
        val session = bootGameA(coordinator, relay)
        val onService = service.current
        val save = File(user, "${AzaharLayout.saveDir(idA)}/main")
        save.writeBytes("played".toByteArray())

        // Its own thread, so that a wait with no bound fails the test instead of hanging it.
        val stopped = CountDownLatch(1)
        Thread {
            coordinator.checkpointCurrent(timeoutMs = 300)
            stopped.countDown()
        }.start()
        assertTrue(started.await(3, TimeUnit.SECONDS))
        assertTrue(stopped.await(3, TimeUnit.SECONDS))
        assertArrayEquals("played".toByteArray(), save.readBytes())
        assertEquals("tablet", service.mark)
        assertTrue(service.current === onService)

        val quitReturned = CountDownLatch(1)
        Thread {
            session.gameEnded()
            coordinator.awaitQuit(300)
            quitReturned.countDown()
        }.start()
        assertTrue(quitReturned.await(3, TimeUnit.SECONDS))
        // The quit push is still queued behind the stalled checkpoint.
        assertEquals(1L, session.done.count)
        assertEquals("tablet", service.mark)

        release.countDown()
        assertTrue(session.done.await(5, TimeUnit.SECONDS))
        assertEquals(null, service.mark)
    }

    @Test
    fun aQuitPushSlowerThanTheWaitStillReachesTheServerAndKeepsTheProcessBusy() {
        val service = FakeService()
        prepareLocal(idA, "local".toByteArray())

        val pushStarted = CountDownLatch(1)
        val releasePush = CountDownLatch(1)
        val innerRelay = FakeRelay(service)
        val slowRelay = object : RelayClient by innerRelay {
            override fun push(manifestJson: String, savesDir: String, resolve: String?): String {
                pushStarted.countDown()
                releasePush.await(5, TimeUnit.SECONDS)
                return innerRelay.push(manifestJson, savesDir, resolve)
            }
        }

        val keepAlive = RecordingKeepAlive()
        val coordinator = SyncCoordinator(
            worker,
            quitWaitMs = 300,
            recreateWaitMs = 500,
            keepAlive = keepAlive
        )
        coordinator.attach(FakeHost())
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(slowRelay, fs, work)) }

        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        val beforeQuit = service.current
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())

        val emuDone = CountDownLatch(1)
        Thread {
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(pushStarted.await(3, TimeUnit.SECONDS))
        coordinator.awaitQuit(300)

        // The wait timed out: the push is still held, so the process is kept busy and the service
        // still holds the pre-quit save.
        assertEquals(1, keepAlive.begins.get())
        assertEquals(0, keepAlive.ends.get())
        assertEquals(1, keepAlive.busy)
        assertTrue(service.current === beforeQuit)
        assertArrayEquals("local".toByteArray(), service.current!!.files["savedata/main"])

        releasePush.countDown()
        assertTrue(session.done.await(5, TimeUnit.SECONDS))
        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertArrayEquals("played".toByteArray(), service.current!!.files["savedata/main"])
        assertEquals(keepAlive.begins.get(), keepAlive.ends.get())
    }

    @Test
    fun aCheckpointKeepsTheProcessBusyUntilItEnds() {
        val service = FakeService()
        prepareLocal(idA, "local".toByteArray())

        val checkpointStarted = CountDownLatch(1)
        val releaseCheckpoint = CountDownLatch(1)
        val innerRelay = FakeRelay(service)
        val slowRelay = object : RelayClient by innerRelay {
            override fun checkpoint(
                manifestJson: String,
                savesDir: String,
                resolve: String?
            ): String {
                checkpointStarted.countDown()
                releaseCheckpoint.await(5, TimeUnit.SECONDS)
                return innerRelay.checkpoint(manifestJson, savesDir, resolve)
            }
        }

        val keepAlive = RecordingKeepAlive()
        val coordinator = SyncCoordinator(
            worker,
            quitWaitMs = 300,
            recreateWaitMs = 500,
            keepAlive = keepAlive
        )
        coordinator.attach(FakeHost())
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(slowRelay, fs, work)) }
        val booted = AtomicBoolean(false)
        val emu = Thread { booted.set(session.beforeBoot()) }
        emu.start()
        emu.join(3000)
        assertTrue(booted.get())
        File(user, "${AzaharLayout.saveDir(idA)}/main").writeBytes("played".toByteArray())

        val checkpointDone = CountDownLatch(1)
        Thread {
            coordinator.checkpointCurrent(timeoutMs = 100)
            checkpointDone.countDown()
        }.start()

        assertTrue(checkpointStarted.await(3, TimeUnit.SECONDS))
        assertTrue(keepAlive.begins.get() >= 1)
        assertTrue(keepAlive.busy >= 1)

        releaseCheckpoint.countDown()
        assertTrue(checkpointDone.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (keepAlive.ends.get() < keepAlive.begins.get() && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(keepAlive.begins.get(), keepAlive.ends.get())
        assertArrayEquals("played".toByteArray(), service.current!!.files["savedata/main"])
        session.gameEnded()
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun nullPromptHandleCancelsPromptWithoutDeadlock() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
            mark = "console"
        }
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        val host = FakeHost().apply { returnNullPrompt = true }
        coordinator.attach(host)

        val session = coordinator.open { SessionSetup(titleA, SyncEngine(relay, fs, work)) }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
        assertTrue(host.closed)
        assertEquals("console", service.mark)
    }

    @Test
    fun cancelDuringPrepareSkipsPullWithoutLeakingMark() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
        }
        val relay = FakeRelay(service)
        prepareLocal(idA, "local".toByteArray())

        val prepareStarted = CountDownLatch(1)
        val releasePrepare = CountDownLatch(1)
        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        coordinator.attach(FakeHost())

        val session = coordinator.open {
            prepareStarted.countDown()
            releasePrepare.await(5, TimeUnit.SECONDS)
            SessionSetup(titleA, SyncEngine(relay, fs, work))
        }
        val bootResult = AtomicReference<Boolean>()
        val emuDone = CountDownLatch(1)
        Thread {
            bootResult.set(session.beforeBoot())
            session.gameEnded()
            emuDone.countDown()
        }.start()

        assertTrue(prepareStarted.await(3, TimeUnit.SECONDS))
        session.cancel()
        releasePrepare.countDown()

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
        assertTrue(relay.calls.isEmpty())
        assertEquals(null, service.mark)
    }

    @Test
    fun interruptDuringBeforeBootReturnsFalseWithoutDeadlockOrLeakedMark() {
        val service = FakeService().apply {
            pushFrom("console", mapOf("savedata/main" to "server".toByteArray()))
        }
        val pullStarted = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val innerRelay = FakeRelay(service)
        val slowRelay = object : RelayClient by innerRelay {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                if (resolve == null) {
                    pullStarted.countDown()
                    releasePull.await(5, TimeUnit.SECONDS)
                }
                return innerRelay.pull(manifestJson, savesDir, resolve)
            }
        }
        prepareLocal(idA, "local".toByteArray())

        val coordinator = SyncCoordinator(worker, quitWaitMs = 500, recreateWaitMs = 500)
        coordinator.attach(FakeHost())
        val session = coordinator.open { SessionSetup(titleA, SyncEngine(slowRelay, fs, work)) }

        val bootResult = AtomicReference<Boolean>()
        val flagAfterBoot = AtomicBoolean(false)
        val emuDone = CountDownLatch(1)
        val emuThread = Thread {
            bootResult.set(session.beforeBoot())
            flagAfterBoot.set(Thread.currentThread().isInterrupted)
            session.gameEnded()
            emuDone.countDown()
        }
        emuThread.start()

        assertTrue(pullStarted.await(3, TimeUnit.SECONDS))
        emuThread.interrupt()
        releasePull.countDown()

        assertTrue(emuDone.await(3, TimeUnit.SECONDS))
        assertTrue(session.done.await(3, TimeUnit.SECONDS))
        assertFalse(bootResult.get())
        assertTrue(flagAfterBoot.get())
        assertTrue(session.cancelled)
        assertEquals(null, service.mark)
    }
}
