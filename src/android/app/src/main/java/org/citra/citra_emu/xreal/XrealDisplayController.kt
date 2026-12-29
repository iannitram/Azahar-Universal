// Copyright 2026 Azahar-Universal Contributors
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
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.display.SecondaryDisplay
import org.citra.citra_emu.display.StereoMode
import org.citra.citra_emu.display.StereoWhichDisplay
import org.citra.citra_emu.features.settings.model.BooleanSetting
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.utils.Log

class XrealDisplayController(
    private val activity: Activity,
    private val secondaryDisplay: SecondaryDisplay
) : DisplayManager.DisplayListener {

    private data class SavedSettings(
        val secondaryEnabled: Boolean,
        val secondaryLayout: Int,
        val stereoMode: Int,
        val whichDisplay: Int
    )

    private val appContext = activity.applicationContext
    private val displayManager =
        appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handler = Handler(Looper.getMainLooper())
    private val controlClient = XrealControlClient(appContext)
    private val tracker = XrealStateTracker(XrealPrefs.lastNonZeroDepth(appContext))

    private val evaluateRunnable = Runnable { evaluateNow() }

    private var started = false
    private var controlStarted = false
    private var usbReceiverRegistered = false
    private var savedSettings: SavedSettings? = null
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
                controlClient.requestImmediatePoll()
                scheduleEvaluate()
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        displayManager.registerDisplayListener(this, handler)
        registerUsbReceiver()
        syncAutoModeState()
    }

    fun onResume() {
        if (!started) {
            start()
            return
        }
        syncAutoModeState()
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
        } else if (controlStarted) {
            controlStarted = false
            controlClient.stop()
            tracker.reset()
            routedDisplayId = -1
            lastAppliedLayout = -1
        }
    }

    fun stop(restoreSettings: Boolean) {
        handler.removeCallbacks(evaluateRunnable)
        if (!started) return
        started = false
        displayManager.unregisterDisplayListener(this)
        unregisterUsbReceiver()
        if (controlStarted) {
            controlStarted = false
            controlClient.stop()
        }
        if (restoreSettings && savedSettings != null) {
            restoreSavedSettings(forceFlat = false)
        }
        tracker.reset()
        routedDisplayId = -1
        lastAppliedLayout = -1
        lastAppliedWidth = 0
        lastAppliedHeight = 0
    }

    override fun onDisplayAdded(displayId: Int) {
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    override fun onDisplayRemoved(displayId: Int) {
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    override fun onDisplayChanged(displayId: Int) {
        controlClient.requestImmediatePoll()
        scheduleEvaluate()
    }

    private fun scheduleEvaluate() {
        handler.removeCallbacks(evaluateRunnable)
        handler.postDelayed(evaluateRunnable, EVALUATE_DEBOUNCE_MS)
    }

    private fun findXrealDisplay(snapshot: XrealControlSnapshot): Display? {
        val displays = secondaryDisplay.availableDisplays
        if (displays.isEmpty()) return null

        displays.firstOrNull { XrealProtocol.isXrealDisplayName(it.name) }?.let { return it }

        // Samsung/Android often labels USB-C DP Alt Mode displays "HDMI Screen". Fall back to the
        // external display when an XREAL USB device or One-series TCP control link is present.
        if (!snapshot.linkActive && !controlClient.hasXrealUsbDevice()) {
            return null
        }

        displays.firstOrNull { looksLikeXrealResolution(it) }?.let { return it }
        return if (displays.size == 1) displays.first() else null
    }

    private fun looksLikeXrealResolution(display: Display): Boolean {
        val mode = display.mode
        val w = mode.physicalWidth
        val h = mode.physicalHeight
        val fhd = w in 1900..1940 && h in 1060..1220
        val fullSbs = w in 3800..3880 && h in 1060..1220
        return fhd || fullSbs
    }

    private fun evaluateNow() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!XrealPrefs.isAutoModeEnabled(appContext)) return

        val snapshot = controlClient.currentSnapshot()
        val xrealDisplay = findXrealDisplay(snapshot)
        val width = xrealDisplay?.mode?.physicalWidth ?: 0
        val height = xrealDisplay?.mode?.physicalHeight ?: 0

        val observation = XrealObservation(
            xrealConnected = xrealDisplay != null,
            displayWidth = width,
            displayHeight = height,
            stereoState = snapshot.stereoState,
            ultrawideState = snapshot.ultrawideState,
            edidMode = snapshot.edidMode
        )

        val settings = CitraSettings.activeSettings
        val currentStereo = StereoMode.from(settings.get(IntSetting.STEREOSCOPIC_3D_MODE))
        val currentWhich = StereoWhichDisplay.from(settings.get(IntSetting.RENDER_3D_WHICH_DISPLAY))
        val currentDepth = settings.get(IntSetting.STEREOSCOPIC_3D_DEPTH)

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
            applyTransition(transition, xrealDisplay)
        } else if (resolutionChanged || layoutChanged) {
            if (layoutChanged) {
                settings.setByCurrentState(IntSetting.SECONDARY_DISPLAY_LAYOUT, configuredLayout)
            }
            secondaryDisplay.updateDisplay()
            NativeLibrary.reloadSettings()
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

    private fun applyTransition(transition: XrealTransition, xrealDisplay: Display?) {
        val settings = CitraSettings.activeSettings

        if (transition.routeToGlasses && xrealDisplay != null) {
            if (savedSettings == null) {
                savedSettings = SavedSettings(
                    secondaryEnabled = settings.get(BooleanSetting.ENABLE_SECONDARY_DISPLAY),
                    secondaryLayout = settings.get(IntSetting.SECONDARY_DISPLAY_LAYOUT),
                    stereoMode = settings.get(IntSetting.STEREOSCOPIC_3D_MODE),
                    whichDisplay = settings.get(IntSetting.RENDER_3D_WHICH_DISPLAY)
                )
            }
            secondaryDisplay.preferredDisplayId = xrealDisplay.displayId
            settings.setByCurrentState(BooleanSetting.ENABLE_SECONDARY_DISPLAY, true)
            settings.setByCurrentState(
                IntSetting.SECONDARY_DISPLAY_LAYOUT,
                XrealPrefs.glassesLayout(appContext)
            )
            secondaryDisplay.updateDisplay()
        }

        if (transition.routeToPrimary) {
            restoreSavedSettings(forceFlat = true)
            return
        }

        if (transition.updateStereo) {
            settings.setByCurrentState(
                IntSetting.STEREOSCOPIC_3D_MODE,
                transition.targetStereoMode.int
            )
            settings.setByCurrentState(
                IntSetting.RENDER_3D_WHICH_DISPLAY,
                transition.targetWhichDisplay.int
            )
            transition.targetFactor3d?.let { restoredDepth ->
                settings.setByCurrentState(IntSetting.STEREOSCOPIC_3D_DEPTH, restoredDepth)
            }
            NativeLibrary.reloadSettings()
            NativeLibrary.updateFramebuffer(NativeLibrary.isPortraitMode())
        }
    }

    private fun restoreSavedSettings(forceFlat: Boolean) {
        val settings = CitraSettings.activeSettings
        val saved = savedSettings
        savedSettings = null

        secondaryDisplay.preferredDisplayId = -1
        if (saved != null) {
            settings.setByCurrentState(
                BooleanSetting.ENABLE_SECONDARY_DISPLAY,
                if (forceFlat) false else saved.secondaryEnabled
            )
            settings.setByCurrentState(IntSetting.SECONDARY_DISPLAY_LAYOUT, saved.secondaryLayout)
            settings.setByCurrentState(
                IntSetting.STEREOSCOPIC_3D_MODE,
                if (forceFlat) StereoMode.OFF.int else saved.stereoMode
            )
            settings.setByCurrentState(
                IntSetting.RENDER_3D_WHICH_DISPLAY,
                if (forceFlat) StereoWhichDisplay.NONE.int else saved.whichDisplay
            )
        } else if (forceFlat) {
            settings.setByCurrentState(BooleanSetting.ENABLE_SECONDARY_DISPLAY, false)
            settings.setByCurrentState(IntSetting.STEREOSCOPIC_3D_MODE, StereoMode.OFF.int)
            settings.setByCurrentState(
                IntSetting.RENDER_3D_WHICH_DISPLAY,
                StereoWhichDisplay.NONE.int
            )
        }

        secondaryDisplay.updateDisplay()
        NativeLibrary.reloadSettings()
        NativeLibrary.updateFramebuffer(NativeLibrary.isPortraitMode())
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
