// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: per-game manual "Sync now" action (S2).

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.R as MaterialR
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textview.MaterialTextView
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.R
import org.citra.citra_emu.model.Game

/**
 * Runs a manual per-game save sync from the game's menu (S2) with a lifecycle-safe progress
 * dialog, re-entrancy guard, and plain-word completion notice.
 */
object SyncNowMenu {
    private val syncing = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun run(context: Context, game: Game) {
        val appContext = context.applicationContext
        if (!syncing.compareAndSet(false, true)) {
            toast(appContext, appContext.getString(R.string.save_sync_syncing_now))
            return
        }
        val ref = WeakReference(context)
        val aliveActivity = findAliveActivity(context)
        val lifecycleOwner = aliveActivity as? LifecycleOwner
        val progress: AlertDialog? = if (aliveActivity != null) {
            runCatching {
                val density = context.resources.displayMetrics.density
                val padH = (24 * density).toInt()
                val padV = (16 * density).toInt()
                val gap = (16 * density).toInt()
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(padH, padV, padH, padV)
                    addView(
                        CircularProgressIndicator(context).apply {
                            isIndeterminate = true
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                    )
                    addView(
                        MaterialTextView(context).apply {
                            setText(R.string.save_sync_syncing_now)
                            setTextAppearance(
                                MaterialR.style.TextAppearance_Material3_BodyMedium
                            )
                            setPaddingRelative(gap, 0, 0, 0)
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                            layoutParams = LinearLayout.LayoutParams(
                                0,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                1f
                            )
                        }
                    )
                }
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.save_sync_now)
                    .setView(row)
                    .setCancelable(true)
                    .setNegativeButton(R.string.save_sync_hide, null)
                    .show()
            }.getOrNull()
        } else {
            null
        }
        val observer = if (progress != null && lifecycleOwner != null) {
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    runCatching { progress.dismiss() }
                    owner.lifecycle.removeObserver(this)
                }
            }.also { lifecycleOwner.lifecycle.addObserver(it) }
        } else {
            null
        }
        val cleanup = {
            syncing.set(false)
            if (observer != null && lifecycleOwner != null) {
                runCatching { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            runCatching { progress?.dismiss() }
        }
        try {
            val prompter = SyncNowPrompter { message, options, onAnswer ->
                mainHandler.post { askConflict(ref.get(), message, options, onAnswer) }
            }
            SaveSync.syncNow(game, prompter) { result ->
                cleanup()
                val activity = ref.get()?.let(::findAliveActivity)
                if (result.needsSignIn && activity != null) {
                    val message = result.notice ?: Words.signInAgainManual(game.title)
                    runCatching {
                        MaterialAlertDialogBuilder(activity)
                            .setTitle(R.string.save_sync)
                            .setMessage(message)
                            .setPositiveButton(R.string.save_sync_sign_in_again) { _, _ ->
                                SaveSyncScreen.startSignInAgain(activity)
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }.onFailure {
                        toast(appContext, message)
                    }
                } else {
                    val text = result.notice ?: if (result.needsSignIn) {
                        Words.signInAgainManual(game.title)
                    } else {
                        null
                    }
                    text?.let { toast(appContext, it) }
                }
            }
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
    }

    /**
     * On the main thread: shows the conflict question over the game list. It goes unanswered when
     * the screen is not in view, or leaves it (another app, a rotation, a game started from a
     * shortcut), so the sync worker never waits on a dialog no one can see.
     */
    private fun askConflict(
        context: Context?,
        message: String,
        options: List<String>,
        onAnswer: (Int?) -> Unit
    ) {
        val activity = context?.let(::findAliveActivity)
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        if (activity == null || lifecycle == null ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        ) {
            onAnswer(null)
            return
        }
        try {
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.save_sync)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton(options[0]) { _, _ -> onAnswer(0) }
                .setNeutralButton(options[1]) { _, _ -> onAnswer(1) }
                .setNegativeButton(options[2]) { _, _ -> onAnswer(2) }
                .create()
            val observer = object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    onAnswer(null)
                    runCatching { dialog.dismiss() }
                }
            }
            dialog.setOnDismissListener {
                lifecycle.removeObserver(observer)
                onAnswer(null)
            }
            dialog.show()
            lifecycle.addObserver(observer)
        } catch (_: Exception) {
            onAnswer(null)
        }
    }

    private fun findAliveActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return current.takeIf {
                    !it.isFinishing && !it.isDestroyed && !it.isChangingConfigurations
                }
            }
            current = current.baseContext
        }
        return null
    }

    private fun toast(context: Context, text: String) {
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
    }
}
