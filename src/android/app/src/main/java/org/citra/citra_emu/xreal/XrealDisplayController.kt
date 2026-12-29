// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.display.SecondaryDisplay
import org.citra.citra_emu.display.StereoMode
import org.citra.citra_emu.display.StereoWhichDisplay
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.utils.Log

class XrealDisplayController(
    private val activity: Activity,
    private val secondaryDisplay: SecondaryDisplay
) : DisplayManager.DisplayListener {

    private val appContext = activity.applicationContext
    private val displayManager =
        appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handler = Handler(Looper.getMainLooper())
    private val hasExternalDisplay = AtomicBoolean(false)
    private val controlClient = XrealControlClient(
        context = appContext,
        shouldProbe = { hasExternalDisplay.get() }
    )
    private val tracker = XrealStateTracker(XrealPrefs.lastNonZeroDepth(appContext))

    private val evaluateRunnable = Runnable { evaluateNow() }
    private val baselineNonXrealDisplayIds = mutableSetOf<Int>()

    private var started = false
    private var controlStarted = false
    private var usbReceiverRegistered = false
    private var nativeOverrideActive = false
    private var appliedStereoMode = StereoMode.OFF
    private var appliedWhichDisplay = StereoWhichDisplay.NONE
    private var appliedFactor3d: Int? = null
    private var routedDisplayId = -1
    private var lastAppliedLayout = -1
    private var lastAppliedWidth = 0
    private var lastAppliedHeight = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                action == UsbManager.ACTION_USB_DEVICE_DETACHED
            ) {
                refreshExternalDisplayFlag()
                controlClient.requestImmediatePoll()
                scheduleEvaluate()
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        captureBaselineDisplays()
        refreshExternalDisplayFlag()
        displayManager.registerDisplayListener(this, handler)
        registerUsbReceiver()
        syncAutoModeState()
    }

    fun onResume() {
        if (!started) {
            start()
            return
        }
        refreshExternalDisplayFlag()
        syncAutoModeState()
    }

    fun onGameChanged() {
        clearOverrides(forceFlatOnDisconnect = false)
        tracker.reset()
        routedDisplayId = -1
        lastAppliedLayout = -1
        lastAppliedWidth = 0
        lastAppliedHeight = 0
        if (started) {
            scheduleEvaluate()
        }
    }

    fun onStop(isFinishing: Boolean) {
        handler.removeCallbacks(evaluateRunnable)
        if (controlStarted) {
            controlStarted = false
            controlClient.stop()
        }
        if (isFinishing) {
            clearOverrides(forceFlatOnDisconnect = false)
            tracker.reset()
            routedDisplayId = -1
            lastAppliedLayout = -1
            lastAppliedWidth = 0
            lastAppliedHeight = 0
        }
    }

    fun onDestroy(isFinishing: Boolean) {
        handler.removeCallbacks(evaluateRunnable)
        if (started) {
            started = false
            displayManager.unregisterDisplayListener(this)
            unregisterUsbReceiver()
        }
        if (controlStarted) {
            controlStarted = false
            controlClient.stop()
        }
        if (isFinishing) {
            clearOverrides(forceFlatOnDisconnect = false)
        }
        tracker.reset()
        routedDisplayId = -1
        lastAppliedLayout = -1
        lastAppliedWidth = 0
        lastAppliedHeight = 0
    }

    private fun captureBaselineDisplays() {
        baselineNonXrealDisplayIds.clear()
        if (controlClient.hasXrealUsbDevice()) return
        for (display in secondaryDisplay.availableDisplays) {
            if (!XrealProtocol.isXrealDisplayName(display.name)) {
                baselineNonXrealDisplayIds.add(display.displayId)
            }
        }
    }

    private fun refreshExternalDisplayFlag() {
        hasExternalDisplay.set(secondaryDisplay.availableDisplays.isNotEmpty())
    }

    private fun syncAutoModeState() {
        if (XrealPrefs.isAutoModeEnabled(appContext)) {
            if (!controlStarted) {
                controlStarted = true
                controlClient.start { scheduleEvaluate() }
            } else {
                controlClient.requestImmediatePoll()
            }
            scheduleEvaluate()
        } else {
            if (controlStarted) {
                controlStarted = false
                controlClient.stop()
            }
            if (nativeOverrideActive || routedDisplayId >= 0) {
                clearOverrides(forceFlatOnDisconnect = true)
            }
            tracker.reset()
            routedDisplayId = -1
            lastAppliedLayout = -1
            lastAppliedWidth = 0
            lastAppliedHeight = 0
        }
    }

    override fun onDisplayAdded(displayId: Int) {
        refreshExternalDisplayFlag()
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    override fun onDisplayRemoved(displayId: Int) {
        baselineNonXrealDisplayIds.remove(displayId)
        refreshExternalDisplayFlag()
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    override fun onDisplayChanged(displayId: Int) {
        refreshExternalDisplayFlag()
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    private fun scheduleEvaluate() {
        handler.removeCallbacks(evaluateRunnable)
        handler.postDelayed(evaluateRunnable, EVALUATE_DEBOUNCE_MS)
    }

    private fun safeDisplayDimensions(display: Display): Pair<Int, Int>? {
        val mode = runCatching { display.mode }.getOrNull() ?: return null
        return mode.physicalWidth to mode.physicalHeight
    }

    private fun findXrealDisplay(snapshot: XrealControlSnapshot): Display? {
        val displays = secondaryDisplay.availableDisplays
        if (displays.isEmpty()) return null

        displays.firstOrNull { XrealProtocol.isXrealDisplayName(it.name) }?.let { return it }

        // Samsung/Android often labels USB-C DP Alt Mode displays "HDMI Screen". Fall back to a
        // newly attached (non-baseline) external display when XREAL USB or TCP 52999 is present.
        if (!snapshot.linkActive && !controlClient.hasXrealUsbDevice()) {
            return null
        }

        val candidates = displays.filter { it.displayId !in baselineNonXrealDisplayIds }
        if (candidates.isEmpty()) return null

        candidates.firstOrNull { looksLikeXrealResolution(it) }?.let { return it }
        return if (candidates.size == 1) candidates.first() else null
    }

    private fun looksLikeXrealResolution(display: Display): Boolean {
        val (w, h) = safeDisplayDimensions(display) ?: return false
        if (XrealModeResolver.isFullSbsResolution(w, h)) return true
        val fhd = w in 1900..1940 && h in 1060..1220
        return fhd
    }

    private fun evaluateNow() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!XrealPrefs.isAutoModeEnabled(appContext)) return

        val snapshot = controlClient.currentSnapshot()
        val xrealDisplay = findXrealDisplay(snapshot)
        val dims = xrealDisplay?.let { safeDisplayDimensions(it) }
        val width = dims?.first ?: 0
        val height = dims?.second ?: 0

        val observation = XrealObservation(
            xrealConnected = xrealDisplay != null,
            displayWidth = width,
            displayHeight = height,
            stereoState = snapshot.stereoState,
            ultrawideState = snapshot.ultrawideState,
            edidMode = snapshot.edidMode
        )

        val settings = CitraSettings.activeSettings
        val currentStereo = if (nativeOverrideActive) {
            appliedStereoMode
        } else {
            StereoMode.from(settings.get(IntSetting.STEREOSCOPIC_3D_MODE))
        }
        val currentWhich = if (nativeOverrideActive) {
            appliedWhichDisplay
        } else {
            StereoWhichDisplay.from(settings.get(IntSetting.RENDER_3D_WHICH_DISPLAY))
        }
        val currentDepth = appliedFactor3d ?: settings.get(IntSetting.STEREOSCOPIC_3D_DEPTH)

        val transition = tracker.update(observation, currentStereo, currentWhich, currentDepth)
        XrealPrefs.setLastNonZeroDepth(appContext, tracker.lastNonZeroDepth)

        val configuredLayout = XrealPrefs.glassesLayout(appContext)
        val resolutionChanged = xrealDisplay != null &&
            routedDisplayId == xrealDisplay.displayId &&
            (width != lastAppliedWidth || height != lastAppliedHeight)
        val layoutChanged = xrealDisplay != null &&
            routedDisplayId == xrealDisplay.displayId &&
            configuredLayout != lastAppliedLayout

        if (transition.changed) {
            Log.info(
                "[Xreal] Transition -> ${transition.mode} " +
                    "(display=${width}x$height, stereo_raw=${snapshot.stereoState}, " +
                    "ultrawide_raw=${snapshot.ultrawideState}, edid_raw=${snapshot.edidMode})"
            )
            applyTransition(transition, xrealDisplay, configuredLayout)
        } else if (resolutionChanged || layoutChanged) {
            if (nativeOverrideActive) {
                NativeLibrary.setXrealDisplayOverride(
                    true,
                    configuredLayout,
                    appliedStereoMode.int,
                    appliedWhichDisplay.int,
                    appliedFactor3d ?: -1
                )
            }
            secondaryDisplay.updateDisplay()
            NativeLibrary.updateFramebuffer(NativeLibrary.isPortraitMode())
        }

        if (xrealDisplay != null) {
            routedDisplayId = xrealDisplay.displayId
            lastAppliedLayout = configuredLayout
            lastAppliedWidth = width
            lastAppliedHeight = height
        } else {
            routedDisplayId = -1
            lastAppliedLayout = -1
            lastAppliedWidth = 0
            lastAppliedHeight = 0
        }
    }

    private fun applyTransition(
        transition: XrealTransition,
        xrealDisplay: Display?,
        configuredLayout: Int
    ) {
        if (transition.routeToPrimary) {
            clearOverrides(forceFlatOnDisconnect = true)
            return
        }

        if (transition.routeToGlasses && xrealDisplay != null) {
            secondaryDisplay.preferredDisplayId = xrealDisplay.displayId
            secondaryDisplay.forceEnableOverride = true
            secondaryDisplay.updateDisplay()
        }

        if (transition.updateStereo || transition.routeToGlasses) {
            appliedStereoMode = transition.targetStereoMode
            appliedWhichDisplay = transition.targetWhichDisplay
            if (transition.targetFactor3d != null) {
                appliedFactor3d = transition.targetFactor3d
            }
            nativeOverrideActive = true
            NativeLibrary.setXrealDisplayOverride(
                true,
                configuredLayout,
                appliedStereoMode.int,
                appliedWhichDisplay.int,
                appliedFactor3d ?: -1
            )
            NativeLibrary.updateFramebuffer(NativeLibrary.isPortraitMode())
        }
    }

    private fun clearOverrides(forceFlatOnDisconnect: Boolean) {
        val wasActive = nativeOverrideActive || secondaryDisplay.forceEnableOverride != null
        appliedStereoMode = StereoMode.OFF
        appliedWhichDisplay = StereoWhichDisplay.NONE
        appliedFactor3d = null

        secondaryDisplay.preferredDisplayId = -1
        secondaryDisplay.forceEnableOverride = if (forceFlatOnDisconnect) false else null
        if (wasActive || forceFlatOnDisconnect) {
            nativeOverrideActive = forceFlatOnDisconnect
            secondaryDisplay.updateDisplay()
            NativeLibrary.setXrealDisplayOverride(
                forceFlatOnDisconnect,
                0,
                StereoMode.OFF.int,
                StereoWhichDisplay.NONE.int,
                -1
            )
            NativeLibrary.updateFramebuffer(NativeLibrary.isPortraitMode())
        } else {
            nativeOverrideActive = false
        }
    }

    private fun registerUsbReceiver() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(usbReceiver, filter)
        }
        usbReceiverRegistered = true
    }

    private fun unregisterUsbReceiver() {
        if (!usbReceiverRegistered) return
        usbReceiverRegistered = false
        try {
            appContext.unregisterReceiver(usbReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    companion object {
        private const val EVALUATE_DEBOUNCE_MS = 180L
    }
}
