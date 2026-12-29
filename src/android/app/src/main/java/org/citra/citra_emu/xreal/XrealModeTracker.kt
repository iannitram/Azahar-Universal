// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import org.citra.citra_emu.display.StereoMode
import org.citra.citra_emu.display.StereoWhichDisplay

enum class XrealDisplayMode {
    DISCONNECTED,
    FLAT,
    HALF_SBS,
    FULL_SBS
}

data class XrealObservation(
    val xrealConnected: Boolean = false,
    val displayWidth: Int = 0,
    val displayHeight: Int = 0,
    val stereoState: Int? = null,
    val ultrawideState: Int? = null,
    val edidMode: Int? = null
)

data class XrealTransition(
    val changed: Boolean = false,
    val routeToGlasses: Boolean = false,
    val routeToPrimary: Boolean = false,
    val updateStereo: Boolean = false,
    val mode: XrealDisplayMode = XrealDisplayMode.DISCONNECTED,
    val targetStereoMode: StereoMode = StereoMode.OFF,
    val targetWhichDisplay: StereoWhichDisplay = StereoWhichDisplay.NONE,
    val targetFactor3d: Int? = null
)

object XrealModeResolver {
    const val DEFAULT_AUTO_3D_DEPTH = 50
    const val MAX_3D_DEPTH = 255

    fun isFullSbsResolution(width: Int, height: Int): Boolean =
        width >= 1920 && height > 0 && width.toLong() >= height.toLong() * 3L

    fun resolveDisplayMode(observation: XrealObservation): XrealDisplayMode {
        if (!observation.xrealConnected) {
            return XrealDisplayMode.DISCONNECTED
        }

        val fullSbsRes = isFullSbsResolution(observation.displayWidth, observation.displayHeight)
        val stereo = observation.stereoState
        if (stereo != null) {
            if (stereo == 0) {
                return XrealDisplayMode.FLAT
            }
            return if (fullSbsRes) XrealDisplayMode.FULL_SBS else XrealDisplayMode.HALF_SBS
        }

        if (observation.ultrawideState != null && observation.ultrawideState != 0) {
            return XrealDisplayMode.FLAT
        }
        return if (fullSbsRes) XrealDisplayMode.FULL_SBS else XrealDisplayMode.FLAT
    }

    fun toStereoMode(mode: XrealDisplayMode): StereoMode = when (mode) {
        XrealDisplayMode.HALF_SBS -> StereoMode.SIDE_BY_SIDE
        XrealDisplayMode.FULL_SBS -> StereoMode.SIDE_BY_SIDE_FULL
        XrealDisplayMode.DISCONNECTED, XrealDisplayMode.FLAT -> StereoMode.OFF
    }

    fun toStereoWhichDisplay(mode: XrealDisplayMode): StereoWhichDisplay = when (mode) {
        XrealDisplayMode.HALF_SBS, XrealDisplayMode.FULL_SBS -> StereoWhichDisplay.SECONDARY_ONLY
        XrealDisplayMode.DISCONNECTED, XrealDisplayMode.FLAT -> StereoWhichDisplay.NONE
    }

    fun clampNonZeroDepth(depth: Int): Int =
        if (depth <= 0) DEFAULT_AUTO_3D_DEPTH else depth.coerceAtMost(MAX_3D_DEPTH)
}

class XrealStateTracker(initialLastNonZeroDepth: Int = XrealModeResolver.DEFAULT_AUTO_3D_DEPTH) {
    var lastNonZeroDepth: Int = XrealModeResolver.clampNonZeroDepth(initialLastNonZeroDepth)
        private set
    var isConnected: Boolean = false
        private set
    var activeMode: XrealDisplayMode = XrealDisplayMode.DISCONNECTED
        private set

    fun observeCurrentDepth(currentFactor3d: Int) {
        if (currentFactor3d > 0) {
            lastNonZeroDepth = currentFactor3d.coerceAtMost(XrealModeResolver.MAX_3D_DEPTH)
        }
    }

    fun update(
        observation: XrealObservation,
        currentStereoMode: StereoMode,
        currentWhichDisplay: StereoWhichDisplay,
        currentFactor3d: Int
    ): XrealTransition {
        observeCurrentDepth(currentFactor3d)

        val nextMode = XrealModeResolver.resolveDisplayMode(observation)
        val nextConnected = nextMode != XrealDisplayMode.DISCONNECTED
        val targetStereo = XrealModeResolver.toStereoMode(nextMode)
        val targetWhich = XrealModeResolver.toStereoWhichDisplay(nextMode)

        var routeToGlasses = false
        var routeToPrimary = false
        var updateStereo = false
        var changed = false

        when {
            !isConnected && nextConnected -> {
                routeToGlasses = true
                updateStereo = true
                changed = true
            }

            isConnected && !nextConnected -> {
                routeToPrimary = true
                updateStereo = true
                changed = true
            }

            nextConnected && (
                nextMode != activeMode ||
                    currentStereoMode != targetStereo ||
                    currentWhichDisplay != targetWhich
                ) -> {
                updateStereo = true
                changed = true
            }
        }

        val entering3d = nextMode == XrealDisplayMode.HALF_SBS ||
            nextMode == XrealDisplayMode.FULL_SBS
        val targetFactor = if (updateStereo && entering3d && currentFactor3d == 0) {
            lastNonZeroDepth
        } else {
            null
        }

        isConnected = nextConnected
        activeMode = nextMode

        return XrealTransition(
            changed = changed,
            routeToGlasses = routeToGlasses,
            routeToPrimary = routeToPrimary,
            updateStereo = updateStereo,
            mode = nextMode,
            targetStereoMode = targetStereo,
            targetWhichDisplay = targetWhich,
            targetFactor3d = targetFactor
        )
    }

    fun reset() {
        isConnected = false
        activeMode = XrealDisplayMode.DISCONNECTED
    }
}
