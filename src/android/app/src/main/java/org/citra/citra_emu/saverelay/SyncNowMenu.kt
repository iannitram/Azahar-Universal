// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: per-game manual "Sync now" action (S2).

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.R
import org.citra.citra_emu.model.Game

/**
 * Runs a manual per-game save sync from the game's menu (S2) with a progress dialog,
 * re-entrancy guard, and plain-word completion notice.
 */
object SyncNowMenu {
    private val syncing = AtomicBoolean(false)

    fun run(context: Context, game: Game) {
        if (!syncing.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val ref = WeakReference(context)
        val progress: AlertDialog? = if (isActivityAlive(context)) {
            runCatching {
                val density = context.resources.displayMetrics.density
                val padH = (24 * density).toInt()
                val padV = (16 * density).toInt()
                val gap = (16 * density).toInt()
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(padH, padV, padH, padV)
                    addView(ProgressBar(context).apply { isIndeterminate = true })
                    addView(
                        TextView(context).apply {
                            setText(R.string.save_sync_syncing_now)
                            setPadding(gap, 0, 0, 0)
                        }
                    )
                }
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.save_sync_now)
                    .setView(row)
                    .setCancelable(false)
                    .show()
            }.getOrNull()
        } else {
            null
        }
        try {
            SaveSync.syncNow(game) { result ->
                syncing.set(false)
                runCatching { progress?.dismiss() }
                val uiContext = ref.get()
                if (result.needsSignIn && uiContext != null && isActivityAlive(uiContext)) {
                    runCatching {
                        MaterialAlertDialogBuilder(uiContext)
                            .setTitle(R.string.save_sync)
                            .setMessage(result.notice ?: Words.signInAgainManual(game.title))
                            .setPositiveButton(R.string.save_sync_sign_in_again) { _, _ ->
                                SaveSyncScreen.startSignInAgain(uiContext)
                            }
                            .setNegativeButton(android.R.string.ok, null)
                            .show()
                    }
                } else {
                    result.notice?.let { toast(appContext, it) }
                }
            }
        } catch (t: Throwable) {
            syncing.set(false)
            runCatching { progress?.dismiss() }
            throw t
        }
    }

    private fun isActivityAlive(context: Context): Boolean {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return !current.isFinishing && !current.isDestroyed
            }
            current = current.baseContext
        }
        return false
    }

    private fun toast(context: Context, text: String) {
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
    }
}
