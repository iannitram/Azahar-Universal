// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.citra.citra_emu.R
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.ui.SettingsActivity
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

    private val showing = AtomicBoolean(false)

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
     * Displays the Game Library dialog: the published games, fetched on the worker thread, and
     * the installed ones. Calls [onLibraryChanged] on the UI thread after an install or removal
     * completes so the games list can refresh.
     */
    fun show(activity: Activity, onLibraryChanged: (() -> Unit)? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!showing.compareAndSet(false, true)) return

        var handedOff = false
        try {
            val client = createClient(activity)
            if (!client.isAvailable) {
                runCatching {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.game_library_title)
                        .setMessage(R.string.game_library_unavailable)
                        .setPositiveButton(R.string.game_library_action_close, null)
                        .setOnDismissListener { showing.set(false) }
                        .show()
                    handedOff = true
                }
                return
            }
            if (!SaveSync.isSignedIn(activity)) {
                runCatching {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.game_library_title)
                        .setMessage(R.string.game_library_not_signed_in)
                        .setPositiveButton(R.string.save_sync_sign_in) { _, _ ->
                            SettingsActivity.launch(activity, CitraSettings.SECTION_SAVE_SYNC)
                        }
                        .setNegativeButton(R.string.game_library_action_close, null)
                        .setOnDismissListener { showing.set(false) }
                        .show()
                    handedOff = true
                }
                return
            }

            val appContext = activity.applicationContext
            val gamesRoot = resolveGamesDir(activity)
            val stateRoot = resolveStateDir(activity)
            val controller = GameLibraryController(client)
            val viewModel = GameLibraryViewModel(controller, gamesRoot, stateRoot)

            val density = activity.resources.displayMetrics.density
            val padH = (20 * density).toInt()
            val padV = (12 * density).toInt()
            val gap = (8 * density).toInt()
            val minTouch = (48 * density).toInt()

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
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val listNoticeView = TextView(activity).apply {
                visibility = View.GONE
                setPadding(0, 0, 0, gap)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val progressBar = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                visibility = View.GONE
                max = 1000
            }
            val cancelButton = MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                setText(R.string.game_library_action_cancel)
                visibility = View.GONE
                minHeight = minTouch
                setOnClickListener {
                    isEnabled = false
                    cancelWorker.execute { viewModel.cancel() }
                }
            }
            val listContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            root.addView(freeSpaceView)
            root.addView(statusView)
            root.addView(listNoticeView)
            root.addView(
                progressBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            )
            root.addView(
                cancelButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            )
            root.addView(listContainer)

            val scroll = ScrollView(activity).apply { addView(root) }

            val defaultTextColor = statusView.currentTextColor
            val secondaryTextColor = MaterialColors.getColor(
                statusView,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                defaultTextColor
            )
            val dividerColor = MaterialColors.getColor(
                statusView,
                com.google.android.material.R.attr.colorOutlineVariant,
                Color.GRAY
            )
            freeSpaceView.setTextColor(secondaryTextColor)
            val errorTextColor = MaterialColors.getColor(
                statusView,
                com.google.android.material.R.attr.colorError,
                Color.RED
            )
            listNoticeView.setTextColor(errorTextColor)
            val dismissed = AtomicBoolean(false)
            var dialogRef: AlertDialog? = null
            lateinit var refreshAction: () -> Unit

            fun isAlive(): Boolean =
                !dismissed.get() && !activity.isFinishing && !activity.isDestroyed &&
                    (dialogRef == null || dialogRef?.isShowing == true)

            fun renderProgress(active: GameInstallProgress, entries: List<GameLibraryEntry>) {
                if (!isAlive()) return
                val title = entries.firstOrNull { it.appId == active.appId }?.title ?: active.appId
                statusView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
                statusView.setTextColor(defaultTextColor)
                statusView.text = if (active.bytesTotal > 0L) {
                    activity.getString(
                        R.string.game_library_downloading,
                        title,
                        GameLibraryWords.formatBytes(active.bytesDone),
                        GameLibraryWords.formatBytes(active.bytesTotal)
                    )
                } else {
                    activity.getString(
                        R.string.game_library_downloading_indeterminate,
                        title,
                        GameLibraryWords.formatBytes(active.bytesDone)
                    )
                }
                statusView.visibility = View.VISIBLE
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = active.bytesTotal <= 0L
                progressBar.contentDescription = statusView.text
                if (active.bytesTotal > 0L) {
                    val permille = ((active.bytesDone * 1000L) / active.bytesTotal)
                        .toInt()
                        .coerceIn(0, 1000)
                    progressBar.progress = permille
                }
                val cancelLabel = activity.getString(R.string.game_library_action_cancel)
                cancelButton.contentDescription = activity.getString(
                    R.string.game_library_action_for_game,
                    cancelLabel,
                    title
                )
                cancelButton.visibility = View.VISIBLE
            }

            fun render(ui: GameLibraryUiState) {
                if (!isAlive()) return

                if (ui.freeBytes != null) {
                    freeSpaceView.text = activity.getString(
                        R.string.game_library_free_space,
                        GameLibraryWords.formatBytes(ui.freeBytes)
                    )
                    freeSpaceView.visibility = View.VISIBLE
                } else {
                    freeSpaceView.visibility = View.GONE
                }

                // Set only when it changes, so a screen reader does not repeat it on every render.
                if (listNoticeView.text.toString() != ui.listNotice.orEmpty()) {
                    listNoticeView.text = ui.listNotice.orEmpty()
                }
                listNoticeView.visibility = if (ui.listNotice != null) View.VISIBLE else View.GONE

                val active = ui.activeDownload
                val busy = active != null && active.state == GameLibraryController.STATE_RUNNING
                dialogRef?.getButton(DialogInterface.BUTTON_NEUTRAL)?.isEnabled =
                    !busy && !ui.isLoading
                if (busy && active != null) {
                    cancelButton.isEnabled = true
                    renderProgress(active, ui.entries)
                } else {
                    statusView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    progressBar.visibility = View.GONE
                    cancelButton.visibility = View.GONE
                    when {
                        ui.isLoading -> {
                            statusView.setTextColor(defaultTextColor)
                            statusView.setText(R.string.game_library_loading)
                            statusView.visibility = View.VISIBLE
                        }

                        ui.lastError != null -> {
                            statusView.setTextColor(errorTextColor)
                            statusView.text = ui.lastError
                            statusView.visibility = View.VISIBLE
                        }

                        ui.lastNotice != null -> {
                            statusView.setTextColor(defaultTextColor)
                            statusView.text = ui.lastNotice
                            statusView.visibility = View.VISIBLE
                        }

                        // With a cloud silent, an empty list does not mean nothing is published.
                        ui.entries.isEmpty() && ui.listNotice == null -> {
                            statusView.setTextColor(defaultTextColor)
                            statusView.setText(R.string.game_library_empty)
                            statusView.visibility = View.VISIBLE
                        }

                        else -> statusView.visibility = View.GONE
                    }
                }

                listContainer.removeAllViews()
                val dividerHeight = (1 * density).toInt().coerceAtLeast(1)
                ui.entries.forEachIndexed { index, entry ->
                    if (index > 0) {
                        listContainer.addView(
                            View(activity).apply {
                                setBackgroundColor(dividerColor)
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            },
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                dividerHeight
                            )
                        )
                    }
                    listContainer.addView(
                        buildEntryRow(
                            activity = activity,
                            entry = entry,
                            busy = busy || ui.isLoading,
                            gap = gap,
                            minTouch = minTouch,
                            secondaryTextColor = secondaryTextColor,
                            errorTextColor = errorTextColor,
                            onInstall = {
                                startInstall(
                                    activity = activity,
                                    appContext = appContext,
                                    controller = controller,
                                    viewModel = viewModel,
                                    entry = entry,
                                    isAlive = ::isAlive,
                                    isDismissed = { dismissed.get() },
                                    renderProgress = ::renderProgress,
                                    render = ::render,
                                    onLibraryChanged = onLibraryChanged
                                ) {
                                    refreshAction()
                                }
                            },
                            onRemove = {
                                confirmRemove(
                                    activity = activity,
                                    appContext = appContext,
                                    viewModel = viewModel,
                                    entry = entry,
                                    isAlive = ::isAlive,
                                    render = ::render,
                                    onLibraryChanged = onLibraryChanged
                                ) {
                                    refreshAction()
                                }
                            }
                        )
                    )
                }
            }

            refreshAction = {
                if (isAlive()) {
                    activity.runOnUiThread {
                        if (isAlive()) {
                            render(viewModel.state.copy(isLoading = true))
                        }
                    }
                    worker.execute {
                        val updated = try {
                            viewModel.refresh()
                        } catch (_: Exception) {
                            viewModel.state.copy(
                                isLoading = false,
                                lastError = appContext.getString(
                                    R.string.game_library_error_generic
                                )
                            )
                        }
                        activity.runOnUiThread { render(updated) }
                    }
                }
            }

            val dialog = runCatching {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.game_library_title)
                    .setView(scroll)
                    .setNeutralButton(R.string.game_library_action_refresh, null)
                    .setPositiveButton(R.string.game_library_action_close, null)
                    .show()
            }.getOrNull() ?: return
            dialogRef = dialog
            dialog.setOnDismissListener {
                dismissed.set(true)
                showing.set(false)
            }
            handedOff = true

            dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                refreshAction()
            }

            refreshAction()
        } finally {
            if (!handedOff) showing.set(false)
        }
    }

    private fun startInstall(
        activity: Activity,
        appContext: Context,
        controller: GameLibraryController,
        viewModel: GameLibraryViewModel,
        entry: GameLibraryEntry,
        isAlive: () -> Boolean,
        isDismissed: () -> Boolean,
        renderProgress: (GameInstallProgress, List<GameLibraryEntry>) -> Unit,
        render: (GameLibraryUiState) -> Unit,
        onLibraryChanged: (() -> Unit)?,
        refresh: () -> Unit
    ) {
        val initial = GameInstallProgress(
            appId = entry.appId,
            state = GameLibraryController.STATE_RUNNING,
            filesDone = 0L,
            filesTotal = 0L,
            bytesDone = (entry.totalBytes - entry.remainingBytes).coerceAtLeast(0L),
            bytesTotal = entry.totalBytes
        )
        activity.runOnUiThread {
            if (isAlive()) render(viewModel.state.copy(activeDownload = initial))
        }
        worker.execute {
            val running = AtomicBoolean(true)
            val poller = Thread(
                {
                    while (running.get() && !isDismissed()) {
                        try {
                            Thread.sleep(500L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (!running.get() || isDismissed()) break
                        val snap = runCatching { controller.progress() }.getOrNull() ?: continue
                        if (snap.state == GameLibraryController.STATE_RUNNING) {
                            activity.runOnUiThread {
                                if (isAlive()) renderProgress(snap, viewModel.state.entries)
                            }
                        }
                    }
                },
                "game-library-progress"
            ).apply {
                isDaemon = true
                start()
            }
            var threw = false
            val result = try {
                viewModel.install(entry.appId) { progress ->
                    activity.runOnUiThread {
                        if (isAlive()) renderProgress(progress, viewModel.state.entries)
                    }
                }
            } catch (_: Exception) {
                threw = true
                GameInstallResult.Failed(
                    appId = entry.appId,
                    code = "unknown",
                    message = appContext.getString(R.string.game_library_error_generic)
                )
            } finally {
                running.set(false)
                poller.interrupt()
            }
            activity.runOnUiThread {
                if (result is GameInstallResult.Complete &&
                    !activity.isFinishing && !activity.isDestroyed
                ) {
                    onLibraryChanged?.invoke()
                }
                if (!isAlive()) return@runOnUiThread
                val ui = if (threw && result is GameInstallResult.Failed) {
                    viewModel.state.copy(activeDownload = null, lastError = result.message)
                } else {
                    viewModel.state
                }
                render(ui)
                if (result !is GameInstallResult.Failed) {
                    refresh()
                }
            }
        }
    }

    private fun confirmRemove(
        activity: Activity,
        appContext: Context,
        viewModel: GameLibraryViewModel,
        entry: GameLibraryEntry,
        isAlive: () -> Boolean,
        render: (GameLibraryUiState) -> Unit,
        onLibraryChanged: (() -> Unit)?,
        refresh: () -> Unit
    ) {
        if (!isAlive()) return
        runCatching {
            MaterialAlertDialogBuilder(activity)
                .setTitle(
                    activity.getString(R.string.game_library_confirm_remove_title, entry.title)
                )
                .setMessage(R.string.game_library_confirm_remove_message)
                .setPositiveButton(R.string.game_library_action_remove) { _, _ ->
                    if (isAlive()) {
                        render(viewModel.state.copy(isLoading = true))
                    }
                    worker.execute {
                        var threw = false
                        val result = try {
                            viewModel.remove(entry.appId)
                        } catch (_: Exception) {
                            threw = true
                            GameRemoveResult.Refused(
                                appContext.getString(R.string.game_library_error_generic)
                            )
                        }
                        activity.runOnUiThread {
                            if (result is GameRemoveResult.Removed &&
                                !activity.isFinishing && !activity.isDestroyed
                            ) {
                                onLibraryChanged?.invoke()
                            }
                            if (!isAlive()) return@runOnUiThread
                            val ui = if (threw && result is GameRemoveResult.Refused) {
                                viewModel.state.copy(isLoading = false, lastError = result.reason)
                            } else {
                                viewModel.state.copy(isLoading = false)
                            }
                            render(ui)
                            if (result is GameRemoveResult.Removed) {
                                refresh()
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.game_library_action_cancel, null)
                .show()
        }
    }

    private fun buildEntryRow(
        activity: Activity,
        entry: GameLibraryEntry,
        busy: Boolean,
        gap: Int,
        minTouch: Int,
        secondaryTextColor: Int,
        errorTextColor: Int,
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
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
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
        val detailView = TextView(activity).apply {
            text = details
            setTextColor(secondaryTextColor)
        }

        row.addView(titleView)
        row.addView(detailView)

        if (entry.errorMessage != null) {
            row.addView(
                TextView(activity).apply {
                    text = entry.errorMessage
                    setTextColor(errorTextColor)
                }
            )
        }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, 0)
        }

        val showInstall = entry.status != GameInstallStatus.INSTALLED
        val showRemove = entry.status == GameInstallStatus.INSTALLED ||
            entry.status == GameInstallStatus.UPDATE
        val twoButtons = showInstall && showRemove

        if (showInstall) {
            val labelRes = when {
                entry.canResume -> R.string.game_library_action_resume
                entry.status == GameInstallStatus.UPDATE -> R.string.game_library_action_update
                else -> R.string.game_library_action_install
            }
            val label = activity.getString(labelRes)
            val installBtn = MaterialButton(activity).apply {
                text = label
                contentDescription = activity.getString(
                    R.string.game_library_action_for_game,
                    label,
                    entry.title
                )
                maxLines = 2
                minHeight = minTouch
                isEnabled = !busy
                setOnClickListener { onInstall() }
            }
            val lp = if (twoButtons) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            actions.addView(installBtn, lp)
        }

        if (showRemove) {
            val label = activity.getString(R.string.game_library_action_remove)
            val removeBtn = MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = label
                contentDescription = activity.getString(
                    R.string.game_library_action_for_game,
                    label,
                    entry.title
                )
                maxLines = 2
                minHeight = minTouch
                isEnabled = !busy
                setOnClickListener { onRemove() }
            }
            val lp = if (twoButtons) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }.apply {
                if (actions.childCount > 0) marginStart = gap
            }
            actions.addView(removeBtn, lp)
        }

        row.addView(actions)
        return row
    }
}
