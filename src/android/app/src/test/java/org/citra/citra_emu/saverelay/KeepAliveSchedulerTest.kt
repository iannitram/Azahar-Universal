// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).
//
// Pure-JVM tests for KeepAliveScheduler: every begin enqueues, a ceiling wait with pushes in
// flight enqueues one follow-on, and an idle or non-busy return enqueues nothing. Synthetic data
// only (M14).

package org.citra.citra_emu.saverelay

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveSchedulerTest {
    @Test
    fun everyBeginEnqueues() {
        val enqueues = AtomicInteger(0)
        val scheduler = KeepAliveScheduler({ enqueues.incrementAndGet() }, KeepAliveCounter())
        scheduler.begin()
        assertEquals(1, enqueues.get())
        scheduler.begin()
        assertEquals(2, enqueues.get())
    }

    @Test
    fun aCeilingExpiryWithPushesInFlightEnqueuesOneFollowOn() {
        val enqueues = AtomicInteger(0)
        val scheduler = KeepAliveScheduler({ enqueues.incrementAndGet() }, KeepAliveCounter())
        scheduler.begin()
        enqueues.set(0)
        scheduler.afterCeiling(idle = false)
        assertEquals(1, enqueues.get())
    }

    @Test
    fun anIdleReturnEnqueuesNothing() {
        val enqueues = AtomicInteger(0)
        val scheduler = KeepAliveScheduler({ enqueues.incrementAndGet() }, KeepAliveCounter())
        scheduler.afterCeiling(idle = true)
        assertEquals(0, enqueues.get())
    }

    @Test
    fun afterCeilingWhenNotBusyEnqueuesNothing() {
        val enqueues = AtomicInteger(0)
        val counter = KeepAliveCounter()
        val scheduler = KeepAliveScheduler({ enqueues.incrementAndGet() }, counter)
        scheduler.begin()
        scheduler.end()
        enqueues.set(0)
        scheduler.afterCeiling(idle = false)
        assertEquals(0, enqueues.get())
    }

    @Test
    fun afterCeilingWhenIdleWhileBusyEnqueuesNothing() {
        val enqueues = AtomicInteger(0)
        val counter = KeepAliveCounter()
        val scheduler = KeepAliveScheduler({ enqueues.incrementAndGet() }, counter)
        scheduler.begin()
        enqueues.set(0)
        scheduler.afterCeiling(idle = true)
        assertEquals(0, enqueues.get())
        scheduler.end()
    }
}
