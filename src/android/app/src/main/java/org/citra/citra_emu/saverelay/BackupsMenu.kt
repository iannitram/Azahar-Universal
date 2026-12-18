// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.citra.citra_emu.R
import org.citra.citra_emu.model.Game

/**
 * The game's save backups, listed and restored from its menu (#6): a list of the backups, then a
 * question before any restore. The lists are read and restored on the sync worker (`SaveSync`).
 */
object BackupsMenu {
    fun show(context: Context, game: Game) {
        SaveSync.listBackups(game) { backups ->
            when {
                backups == null -> toast(context, Words.backupsFailed(game.title))

                backups.isEmpty() -> toast(context, Words.noBackups(game.title))

                else -> {
                    if (!isActivityAlive(context)) return@listBackups
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.save_backups)
                        .setItems(backups.map { it.label() }.toTypedArray()) { _, which ->
                            confirm(context, game, backups[which])
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }
    }

    private fun confirm(context: Context, game: Game, backup: Backup) {
        if (!isActivityAlive(context)) return
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.save_backups)
            .setMessage(Words.restoreAsk(game.title, backup.label()))
            .setPositiveButton(R.string.save_backups_restore) { _, _ ->
                SaveSync.restoreBackup(game, backup.entry)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
