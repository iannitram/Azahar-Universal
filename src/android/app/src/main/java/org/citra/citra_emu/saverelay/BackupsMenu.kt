// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).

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
 * The game's save backups, listed and restored from its menu (#6): a list of the backups, then a
 * question before any restore. The lists are read and restored on the sync worker (`SaveSync`).
 */
object BackupsMenu {
    private val loading = AtomicBoolean(false)

    fun show(context: Context, game: Game) {
        if (!loading.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val ref = WeakReference(context)
        val cancelled = AtomicBoolean(false)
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
                            setText(R.string.save_backups_loading)
                            setPadding(gap, 0, 0, 0)
                        }
                    )
                }
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.save_backups)
                    .setView(row)
                    .setCancelable(true)
                    .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
                    .setOnCancelListener { cancelled.set(true) }
                    .show()
            }.getOrNull()
        } else {
            null
        }
        try {
            SaveSync.listBackups(game) { backups ->
                loading.set(false)
                runCatching { progress?.dismiss() }
                if (cancelled.get()) return@listBackups
                val uiContext = ref.get()
                when {
                    backups == null -> toast(appContext, Words.backupsFailed(game.title))

                    backups.isEmpty() -> toast(appContext, Words.noBackups(game.title))

                    uiContext != null && isActivityAlive(uiContext) -> {
                        runCatching {
                            MaterialAlertDialogBuilder(uiContext)
                                .setTitle(R.string.save_backups)
                                .setItems(backups.map { it.label() }.toTypedArray()) { _, which ->
                                    confirm(uiContext, game, backups[which])
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            loading.set(false)
            runCatching { progress?.dismiss() }
            throw t
        }
    }

    private fun confirm(context: Context, game: Game, backup: Backup) {
        if (!isActivityAlive(context)) return
        val appContext = context.applicationContext
        runCatching {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.save_backups)
                .setMessage(Words.restoreAsk(game.title, backup.label()))
                .setPositiveButton(R.string.save_backups_restore) { _, _ ->
                    toast(appContext, appContext.getString(R.string.save_backups_restoring))
                    SaveSync.restoreBackup(game, backup.entry)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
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
