// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.citra.citra_emu.R
import org.citra.citra_emu.utils.GameHelper

/**
 * Material3 dialog for the Android 3DS Game Library installer (#733 / X25).
 *
 * Shows published 3DS titles (`Installed` / `Not installed` / `Update available`), size and free
 * space, live download progress, Install / Resume / Update / Cancel / Remove actions, and
 * plain-word error messages. Guards `activity.isFinishing || activity.isDestroyed` on every UI
 * update and never touches save folders.
 */
object GameLibraryDialog {
    private const val CLIENT_CLASS = "org.citra.citra_emu.saverelay.SaveRelayGameLibrary"
    private const val STATE_DIR_NAME = "game-library-state"
    private const val DEFAULT_GAMES_DIR_NAME = "games"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GameLibrary").apply { isDaemon = true }
    }

    private val cancelWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GameLibraryCancel").apply { isDaemon = true }
    }

    /** Creates the linked [GameLibraryClient], falling back to [NoOpGameLibraryClient]. */
    fun createClient(context: Context): GameLibraryClient {
        if (!SaveSync.isLinked) return NoOpGameLibraryClient
        return try {
            Class.forName(CLIENT_CLASS)
                .getConstructor(Context::class.java)
                .newInstance(context.applicationContext) as GameLibraryClient
        } catch (e: Throwable) {
            NoOpGameLibraryClient
        }
    }

    /**
     * Resolves a local filesystem directory inside Azahar's games folder where save-relay's native
     * downloader can write `.3ds`/`.cci`/`.cia`/`.3dsx` titles without a separate folder grant.
     */
    fun resolveGamesDir(context: Context): File {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val raw = prefs.getString(GameHelper.KEY_GAME_PATH, "").orEmpty().trim()
        if (raw.isNotEmpty()) {
            val candidate = when {
                raw.startsWith("file://") -> Uri.parse(raw).path?.let { File(it) }
                raw.startsWith("/") -> File(raw)
                else -> null
            }
            if (candidate != null &&
                !GameLibraryController.isProtectedSavePath(candidate) &&
                (candidate.isDirectory || candidate.mkdirs())
            ) {
                return candidate
            }
        }
        val fallbackBase = context.getExternalFilesDir(null) ?: context.filesDir
        return File(fallbackBase, DEFAULT_GAMES_DIR_NAME).apply { mkdirs() }
    }

    /** App-private checkpoint/state folder, separate from both games and saves. */
    fun resolveStateDir(context: Context): File =
        File(context.filesDir, STATE_DIR_NAME).apply { mkdirs() }

    /**
     * Displays the Game Library dialog for [publishedGames]. Calls [onLibraryChanged] on the UI
     * thread after an install or removal completes so the games list can refresh.
     */
    fun show(
        activity: Activity,
        publishedGames: List<PublishedGame> = emptyList(),
        onLibraryChanged: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val client = createClient(activity)
        if (!client.isAvailable) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.game_library_title)
                .setMessage(R.string.game_library_unavailable)
                .setPositiveButton(R.string.game_library_action_close, null)
                .show()
            return
        }
        if (!SaveSync.isSignedIn(activity)) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.game_library_title)
                .setMessage(R.string.game_library_not_signed_in)
                .setPositiveButton(R.string.game_library_action_close, null)
                .show()
            return
        }

        val gamesRoot = resolveGamesDir(activity)
        val stateRoot = resolveStateDir(activity)
        val controller = GameLibraryController(client)
        val viewModel = GameLibraryViewModel(controller, gamesRoot, stateRoot)

        val density = activity.resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        val gap = (8 * density).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        val freeSpaceView = TextView(activity).apply {
            visibility = View.GONE
            setPadding(0, 0, 0, gap)
        }
        val statusView = TextView(activity).apply {
            setText(R.string.game_library_loading)
            setPadding(0, 0, 0, gap)
        }
        val progressBar = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            visibility = View.GONE
            max = 1000
        }
        val cancelButton = Button(activity).apply {
            setText(R.string.game_library_action_cancel)
            visibility = View.GONE
            setOnClickListener {
                cancelWorker.execute { viewModel.cancel() }
            }
        }
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(freeSpaceView)
        root.addView(statusView)
        root.addView(progressBar)
        root.addView(cancelButton)
        root.addView(listContainer)

        val scroll = ScrollView(activity).apply { addView(root) }

        lateinit var refreshAction: () -> Unit

        fun render(ui: GameLibraryUiState) {
            if (activity.isFinishing || activity.isDestroyed) return

            if (ui.freeBytes != null) {
                freeSpaceView.text = activity.getString(
                    R.string.game_library_free_space,
                    GameLibraryWords.formatBytes(ui.freeBytes)
                )
                freeSpaceView.visibility = View.VISIBLE
            } else {
                freeSpaceView.visibility = View.GONE
            }

            val active = ui.activeDownload
            if (active != null && active.state == GameLibraryController.STATE_RUNNING) {
                statusView.text = activity.getString(
                    R.string.game_library_downloading,
                    active.appId,
                    GameLibraryWords.formatBytes(active.bytesDone),
                    GameLibraryWords.formatBytes(active.bytesTotal)
                )
                statusView.visibility = View.VISIBLE
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = active.bytesTotal <= 0L
                if (active.bytesTotal > 0L) {
                    val permille = ((active.bytesDone * 1000L) / active.bytesTotal)
                        .toInt()
                        .coerceIn(0, 1000)
                    progressBar.progress = permille
                }
                cancelButton.visibility = View.VISIBLE
            } else {
                progressBar.visibility = View.GONE
                cancelButton.visibility = View.GONE
                when {
                    ui.isLoading -> {
                        statusView.setText(R.string.game_library_loading)
                        statusView.visibility = View.VISIBLE
                    }

                    ui.lastError != null -> {
                        statusView.text = ui.lastError
                        statusView.visibility = View.VISIBLE
                    }

                    ui.lastNotice != null -> {
                        statusView.text = ui.lastNotice
                        statusView.visibility = View.VISIBLE
                    }

                    ui.entries.isEmpty() -> {
                        statusView.setText(R.string.game_library_empty)
                        statusView.visibility = View.VISIBLE
                    }

                    else -> statusView.visibility = View.GONE
                }
            }

            listContainer.removeAllViews()
            val busy = active != null && active.state == GameLibraryController.STATE_RUNNING
            ui.entries.forEach { entry ->
                listContainer.addView(
                    buildEntryRow(
                        activity = activity,
                        entry = entry,
                        busy = busy,
                        gap = gap,
                        onInstall = {
                            startInstall(
                                activity,
                                viewModel,
                                entry,
                                ::render,
                                onLibraryChanged
                            ) {
                                refreshAction()
                            }
                        },
                        onRemove = {
                            confirmRemove(activity, viewModel, entry, ::render, onLibraryChanged) {
                                refreshAction()
                            }
                        }
                    )
                )
            }
        }

        refreshAction = {
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        render(viewModel.state.copy(isLoading = true))
                    }
                }
                worker.execute {
                    val updated = viewModel.refresh(publishedGames)
                    activity.runOnUiThread { render(updated) }
                }
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.game_library_title)
            .setView(scroll)
            .setNeutralButton(R.string.game_library_action_refresh, null)
            .setPositiveButton(R.string.game_library_action_close, null)
            .show()

        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            refreshAction()
        }

        refreshAction()
    }

    private fun startInstall(
        activity: Activity,
        viewModel: GameLibraryViewModel,
        entry: GameLibraryEntry,
        render: (GameLibraryUiState) -> Unit,
        onLibraryChanged: (() -> Unit)?,
        refresh: () -> Unit
    ) {
        worker.execute {
            val result = viewModel.install(entry.appId) { progress ->
                activity.runOnUiThread {
                    render(viewModel.state.copy(activeDownload = progress))
                }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                render(viewModel.state)
                if (result is GameInstallResult.Complete) {
                    onLibraryChanged?.invoke()
                }
                if (result !is GameInstallResult.Failed) {
                    refresh()
                }
            }
        }
    }

    private fun confirmRemove(
        activity: Activity,
        viewModel: GameLibraryViewModel,
        entry: GameLibraryEntry,
        render: (GameLibraryUiState) -> Unit,
        onLibraryChanged: (() -> Unit)?,
        refresh: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.game_library_confirm_remove_title, entry.title))
            .setMessage(R.string.game_library_confirm_remove_message)
            .setPositiveButton(R.string.game_library_action_remove) { _, _ ->
                worker.execute {
                    val result = viewModel.remove(entry.appId)
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        render(viewModel.state)
                        if (result is GameRemoveResult.Removed) {
                            onLibraryChanged?.invoke()
                        }
                        if (result is GameRemoveResult.Removed) {
                            refresh()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.game_library_action_cancel, null)
            .show()
    }

    private fun buildEntryRow(
        activity: Activity,
        entry: GameLibraryEntry,
        busy: Boolean,
        gap: Int,
        onInstall: () -> Unit,
        onRemove: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, gap, 0, gap)
        }
        val titleView = TextView(activity).apply {
            text = entry.title
            textSize = 16f
        }
        val statusText = when (entry.status) {
            GameInstallStatus.INSTALLED ->
                activity.getString(R.string.game_library_status_installed)

            GameInstallStatus.UPDATE ->
                activity.getString(R.string.game_library_status_update)

            GameInstallStatus.NOT_INSTALLED ->
                activity.getString(R.string.game_library_status_not_installed)
        }
        val details = buildString {
            append(statusText)
            if (entry.totalBytes > 0L) {
                append(" · ")
                append(
                    activity.getString(
                        R.string.game_library_size,
                        GameLibraryWords.formatBytes(entry.totalBytes)
                    )
                )
            }
            if (entry.remainingBytes > 0L && entry.remainingBytes < entry.totalBytes) {
                append(" · ")
                append(
                    activity.getString(
                        R.string.game_library_remaining,
                        GameLibraryWords.formatBytes(entry.remainingBytes)
                    )
                )
            }
        }
        val detailView = TextView(activity).apply { text = details }

        row.addView(titleView)
        row.addView(detailView)

        if (entry.errorMessage != null) {
            row.addView(TextView(activity).apply { text = entry.errorMessage })
        }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, 0)
        }

        if (entry.status != GameInstallStatus.INSTALLED) {
            val labelRes = when {
                entry.canResume -> R.string.game_library_action_resume
                entry.status == GameInstallStatus.UPDATE -> R.string.game_library_action_update
                else -> R.string.game_library_action_install
            }
            val installBtn = Button(activity).apply {
                setText(labelRes)
                isEnabled = !busy
                setOnClickListener { onInstall() }
            }
            actions.addView(installBtn)
        }

        if (entry.status == GameInstallStatus.INSTALLED ||
            entry.status == GameInstallStatus.UPDATE
        ) {
            val removeBtn = Button(activity).apply {
                setText(R.string.game_library_action_remove)
                isEnabled = !busy
                setOnClickListener { onRemove() }
            }
            actions.addView(removeBtn)
        }

        row.addView(actions)
        return row
    }
}
