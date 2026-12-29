// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import org.citra.citra_emu.display.StereoMode
import org.citra.citra_emu.display.StereoWhichDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrealModeTrackerTest {
    @Test
    fun resolves2dUltrawideHalfSbsFullSbsHidpiAndFallback() {
        assertTrue(XrealModeResolver.isFullSbsResolution(3840, 1080))
        assertTrue(XrealModeResolver.isFullSbsResolution(3840, 1200))
        assertTrue(XrealModeResolver.isFullSbsResolution(3072, 864))
        assertTrue(XrealModeResolver.isFullSbsResolution(2560, 720))
        assertFalse(XrealModeResolver.isFullSbsResolution(1920, 1080))
        assertFalse(XrealModeResolver.isFullSbsResolution(1920, 1200))

        assertEquals(
            XrealDisplayMode.DISCONNECTED,
            XrealModeResolver.resolveDisplayMode(XrealObservation())
        )
        assertEquals(
            XrealDisplayMode.FLAT,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 1920,
                    displayHeight = 1080,
                    stereoState = 0
                )
            )
        )
        assertEquals(
            XrealDisplayMode.FLAT,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 3840,
                    displayHeight = 1080,
                    stereoState = 0,
                    ultrawideState = 1
                )
            )
        )
        assertEquals(
            XrealDisplayMode.HALF_SBS,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 1920,
                    displayHeight = 1080,
                    stereoState = 1
                )
            )
        )
        assertEquals(
            XrealDisplayMode.FULL_SBS,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 3840,
                    displayHeight = 1080,
                    stereoState = 1
                )
            )
        )
        assertEquals(
            XrealDisplayMode.FULL_SBS,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 3840,
                    displayHeight = 1080
                )
            )
        )
        assertEquals(
            XrealDisplayMode.FLAT,
            XrealModeResolver.resolveDisplayMode(
                XrealObservation(
                    xrealConnected = true,
                    displayWidth = 3840,
                    displayHeight = 1080,
                    ultrawideState = 1
                )
            )
        )
    }

    @Test
    fun tracksFullLifecycleAndDepthPreservation() {
        val tracker = XrealStateTracker(0)
        assertEquals(XrealModeResolver.DEFAULT_AUTO_3D_DEPTH, tracker.lastNonZeroDepth)

        // 1. Plug in (2D) -> route to glasses in Flat mode, depth untouched.
        val t1 = tracker.update(
            XrealObservation(
                xrealConnected = true,
                displayWidth = 1920,
                displayHeight = 1080,
                stereoState = 0
            ),
            StereoMode.OFF,
            StereoWhichDisplay.NONE,
            0
        )
        assertTrue(t1.changed)
        assertTrue(t1.routeToGlasses)
        assertFalse(t1.routeToPrimary)
        assertEquals(StereoMode.OFF, t1.targetStereoMode)
        assertEquals(StereoWhichDisplay.NONE, t1.targetWhichDisplay)
        assertNull(t1.targetFactor3d)

        // 2. Switch to Half-SBS while depth is 0 -> SIDE_BY_SIDE + SECONDARY_ONLY + depth 50.
        val t2 = tracker.update(
            XrealObservation(
                xrealConnected = true,
                displayWidth = 1920,
                displayHeight = 1080,
                stereoState = 1
            ),
            StereoMode.OFF,
            StereoWhichDisplay.NONE,
            0
        )
        assertTrue(t2.changed)
        assertEquals(XrealDisplayMode.HALF_SBS, t2.mode)
        assertEquals(StereoMode.SIDE_BY_SIDE, t2.targetStereoMode)
        assertEquals(StereoWhichDisplay.SECONDARY_ONLY, t2.targetWhichDisplay)
        assertEquals(50, t2.targetFactor3d)

        // 3. Switch to Full-SBS with user depth 80 -> SIDE_BY_SIDE_FULL + SECONDARY_ONLY.
        val t3 = tracker.update(
            XrealObservation(
                xrealConnected = true,
                displayWidth = 3840,
                displayHeight = 1080,
                stereoState = 1
            ),
            StereoMode.SIDE_BY_SIDE,
            StereoWhichDisplay.SECONDARY_ONLY,
            80
        )
        assertTrue(t3.changed)
        assertEquals(XrealDisplayMode.FULL_SBS, t3.mode)
        assertEquals(StereoMode.SIDE_BY_SIDE_FULL, t3.targetStereoMode)
        assertEquals(StereoWhichDisplay.SECONDARY_ONLY, t3.targetWhichDisplay)
        assertNull(t3.targetFactor3d)
        assertEquals(80, tracker.lastNonZeroDepth)

        // 4. Switch out of 3D -> Flat (OFF / NONE), depth kept.
        val t4 = tracker.update(
            XrealObservation(
                xrealConnected = true,
                displayWidth = 1920,
                displayHeight = 1080,
                stereoState = 0
            ),
            StereoMode.SIDE_BY_SIDE_FULL,
            StereoWhichDisplay.SECONDARY_ONLY,
            80
        )
        assertTrue(t4.changed)
        assertEquals(XrealDisplayMode.FLAT, t4.mode)
        assertEquals(StereoMode.OFF, t4.targetStereoMode)
        assertEquals(StereoWhichDisplay.NONE, t4.targetWhichDisplay)
        assertNull(t4.targetFactor3d)

        // 4b. Re-enter Half-SBS after depth set to 0 -> restores remembered 80.
        val t4b = tracker.update(
            XrealObservation(
                xrealConnected = true,
                displayWidth = 1920,
                displayHeight = 1080,
                stereoState = 1
            ),
            StereoMode.OFF,
            StereoWhichDisplay.NONE,
            0
        )
        assertTrue(t4b.changed)
        assertEquals(80, t4b.targetFactor3d)

        // 5. Disconnect -> route back to primary in Flat mode.
        val t5 = tracker.update(
            XrealObservation(),
            StereoMode.SIDE_BY_SIDE,
            StereoWhichDisplay.SECONDARY_ONLY,
            80
        )
        assertTrue(t5.changed)
        assertTrue(t5.routeToPrimary)
        assertFalse(t5.routeToGlasses)
        assertEquals(StereoMode.OFF, t5.targetStereoMode)
        assertEquals(StereoWhichDisplay.NONE, t5.targetWhichDisplay)
        assertNull(t5.targetFactor3d)
    }
}
