// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).
//
// Pure-JVM tests for KeepAliveCounter: the 0 -> 1 transition, the floor at zero, and awaiting
// idle. Synthetic data only (M14).

package org.citra.citra_emu.saverelay

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveCounterTest {
    @Test
    fun beginIsTrueOnlyOnTheFirstPush() {
        val counter = KeepAliveCounter()
        assertTrue(counter.begin())
        assertFalse(counter.begin())
        assertFalse(counter.begin())
    }

    @Test
    fun endNeverGoesBelowZero() {
        val counter = KeepAliveCounter()
        counter.end()
        assertEquals(0, counter.busy)
        counter.begin()
        counter.end()
        counter.end()
        assertEquals(0, counter.busy)
    }

    @Test
    fun awaitIdleReturnsAtOnceWhenIdle() {
        val counter = KeepAliveCounter()
        assertTrue(counter.awaitIdle(50))
    }

    @Test
    fun awaitIdleReturnsFalseAfterTheTimeoutWhenBusy() {
        val counter = KeepAliveCounter()
        counter.begin()
        assertFalse(counter.awaitIdle(50))
        assertEquals(1, counter.busy)
    }

    @Test
    fun theLastEndWakesAnAwaitingWaiter() {
        val counter = KeepAliveCounter()
        counter.begin()
        val waitingStates = setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
        val woke = CompletableFuture<Boolean>()
        val result = AtomicReference<Boolean>()
        val waiter = Thread {
            result.set(counter.awaitIdle(30_000))
            woke.complete(true)
        }
        waiter.start()
        val ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (waiter.state !in waitingStates && System.nanoTime() < ready) {
            Thread.sleep(1)
        }
        val startedAt = System.nanoTime()
        counter.end()
        assertTrue("the last end must signal the waiter", woke.get(5, TimeUnit.SECONDS))
        assertTrue(result.get())
        val wokeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("waited ${wokeMs}ms; without signalAll it waits 30s", wokeMs < 5_000)
        waiter.join()
    }

    @Test
    fun twoOverlappingBeginsNeedTwoEnds() {
        val counter = KeepAliveCounter()
        assertTrue(counter.begin())
        assertFalse(counter.begin())
        counter.end()
        assertEquals(1, counter.busy)
        assertFalse(counter.awaitIdle(50))
        counter.end()
        assertEquals(0, counter.busy)
        assertTrue(counter.awaitIdle(50))
    }
}
