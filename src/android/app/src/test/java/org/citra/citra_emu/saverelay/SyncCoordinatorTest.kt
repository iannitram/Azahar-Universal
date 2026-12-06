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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
        override var isAlive = true

        @Volatile
        override var isChangingConfigurations = false

        @Volatile
        var closed = false

        val shownPrompts = CopyOnWriteArrayList<String>()
        val progressMessages = CopyOnWriteArrayList<String>()
        val promptShownLatch = AtomicReference(CountDownLatch(1))

        private var activeSelect: ((Int) -> Unit)? = null
        private var activeDismiss: (() -> Unit)? = null

        @Volatile
        var silentlyDismissed = 0

        override fun runOnUi(block: () -> Unit) = block()

        override fun showProgress(text: String) {
            progressMessages += text
        }

        override fun showNotice(text: String) = Unit

        override fun showPrompt(
            message: String,
            options: List<String>,
            onSelect: (Int) -> Unit,
            onDismiss: () -> Unit
        ): PromptDialogHandle {
            shownPrompts += message
            activeSelect = onSelect
            activeDismiss = onDismiss
            promptShownLatch.get().countDown()
            return object : PromptDialogHandle {
                override fun dismissSilently() {
                    silentlyDismissed++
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

        // Switch games with a short 50ms wait; prepareSwitch times out while pushA is still busy.
        val savingToasts = AtomicInteger(0)
        coordinator.prepareSwitch(timeoutMs = 50) { savingToasts.incrementAndGet() }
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

        coordinator.prepareSwitch(timeoutMs = 20)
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
}
