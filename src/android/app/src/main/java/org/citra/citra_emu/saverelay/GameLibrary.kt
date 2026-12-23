// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.io.File
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The save-relay game-files calls used by the 3DS Game Library installer (#733 / X25).
 * Each method returns save-relay's standard JSON envelope (`ok`, `command`, `data` / `error`).
 *
 * The `saveRelay` source set implements this via `SaveRelayGameLibrary` delegating to
 * `SaveRelayLink.shared(context)` and `GameFilesDownloadJob`; when `-PsaveRelay=off` is
 * built, `GameLibraryDialog.createClient` falls back to [NoOpGameLibraryClient] with
 * [isAvailable] = false.
 */
interface GameLibraryClient {
    /** True when save-relay game-files support is linked into this build. */
    val isAvailable: Boolean

    /**
     * What is published for Android on the signed-in clouds (save-relay#733): `data.games` (each
     * `app_id` with its `clouds`), `data.unreachable` and `data.reauth_needed`. An error envelope
     * means that no cloud gave a usable list. Makes network requests.
     */
    fun gameFilesList(): String

    fun gameFilesPlan(appId: String, destDir: String, stateDir: String): String

    fun gameFilesInstalled(appId: String, destDir: String, stateDir: String): String

    fun gameFilesDownload(appId: String, destDir: String, stateDir: String): String

    fun gameFilesProgress(): String

    fun gameFilesCancel(): String

    fun gameFilesCleanup(stateDir: String): String

    /**
     * Optional Android background job entry point (`GameFilesDownloadJob` / foreground service).
     * Returns true if a background job was scheduled; false when the caller should run
     * [gameFilesDownload] directly on its worker thread.
     */
    fun startDownloadJob(
        appId: String,
        destDir: String,
        stateDir: String,
        onProgress: (GameInstallProgress) -> Unit,
        onFinish: (fail: String?, interrupted: Boolean) -> Unit
    ): Boolean = false
}

/** No-op [GameLibraryClient] used when save-relay is not linked (`-PsaveRelay=off`). */
object NoOpGameLibraryClient : GameLibraryClient {
    private const val UNAVAILABLE =
        """{"ok":false,"error":{"code":"not_available","class":"fatal",""" +
            """"message":"Game library is not available right now."}}"""

    override val isAvailable: Boolean = false

    override fun gameFilesList(): String = UNAVAILABLE

    override fun gameFilesPlan(appId: String, destDir: String, stateDir: String): String =
        UNAVAILABLE

    override fun gameFilesInstalled(appId: String, destDir: String, stateDir: String): String =
        UNAVAILABLE

    override fun gameFilesDownload(appId: String, destDir: String, stateDir: String): String =
        UNAVAILABLE

    override fun gameFilesProgress(): String = UNAVAILABLE

    override fun gameFilesCancel(): String = UNAVAILABLE

    override fun gameFilesCleanup(stateDir: String): String = UNAVAILABLE
}

/** Installation status of a published 3DS game on this device. */
enum class GameInstallStatus {
    INSTALLED,
    NOT_INSTALLED,
    UPDATE
}

/** A 3DS title published for Android (`game-files/<app-id>/android/manifest.json`). */
data class PublishedGame(val appId: String, val title: String = appId)

/** One row in the Game Library list: status, sizes, free-space check, and any error notice. */
data class GameLibraryEntry(
    val appId: String,
    val title: String,
    val status: GameInstallStatus,
    val totalBytes: Long,
    val remainingBytes: Long,
    val partialBytes: Long,
    val freeBytes: Long?,
    val hasEnoughSpace: Boolean,
    val canResume: Boolean,
    val buildId: String? = null,
    val remoteRoot: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

/** The Game Library's rows, and what the player should know when the list is not whole. */
data class GameCatalog(val entries: List<GameLibraryEntry>, val notice: String? = null)

/** Parsed view of a `gameFilesList` JSON envelope; [unreachable] and [reauthNeeded] name clouds. */
data class GameFilesListAnswer(
    val ok: Boolean,
    val appIds: List<String> = emptyList(),
    val unreachable: List<String> = emptyList(),
    val reauthNeeded: List<String> = emptyList(),
    val errorCode: String? = null,
    val errorClass: String? = null
)

/** Live or final progress snapshot of a game-files download (`gameFilesProgress`). */
data class GameInstallProgress(
    val appId: String,
    val state: String,
    val filesDone: Long,
    val filesTotal: Long,
    val bytesDone: Long,
    val bytesTotal: Long,
    val currentFile: String? = null
)

/** Outcome of [GameLibraryController.install]. */
sealed class GameInstallResult {
    data class Complete(val appId: String, val bytesTotal: Long, val filesTotal: Long) :
        GameInstallResult()

    data class Cancelled(val appId: String, val bytesDone: Long, val bytesTotal: Long) :
        GameInstallResult()

    data class Failed(
        val appId: String,
        val code: String,
        val message: String,
        val retryable: Boolean = false
    ) : GameInstallResult()
}

/** Outcome of [GameLibraryController.remove]. */
sealed class GameRemoveResult {
    data class Removed(val gameDir: File) : GameRemoveResult()

    data class Refused(val reason: String) : GameRemoveResult()
}

/** Parsed view of a `gameFilesPlan` JSON envelope. */
data class GameFilesPlanAnswer(
    val ok: Boolean,
    val appId: String? = null,
    val remoteRoot: String? = null,
    val buildId: String? = null,
    val filesTotal: Long = 0L,
    val bytesTotal: Long = 0L,
    val filesPresent: Long = 0L,
    val bytesPresent: Long = 0L,
    val filesPartial: Long = 0L,
    val bytesPartial: Long = 0L,
    val filesMissing: Long = 0L,
    val bytesToFetch: Long = 0L,
    val conflicts: List<String> = emptyList(),
    val bytesFree: Long? = null,
    val errorCode: String? = null,
    val errorClass: String? = null,
    val errorMessage: String? = null
)

/** Parsed view of a `gameFilesInstalled` JSON envelope. */
data class GameFilesInstalledAnswer(
    val ok: Boolean,
    val appId: String? = null,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val verified: Boolean = false,
    val missing: String? = null,
    val changed: String? = null,
    val hint: String? = null,
    val errorCode: String? = null,
    val errorClass: String? = null,
    val errorMessage: String? = null
)

/** Parsed view of a `gameFilesDownload` JSON envelope. */
data class GameFilesDownloadAnswer(
    val ok: Boolean,
    val progress: GameInstallProgress? = null,
    val errorCode: String? = null,
    val errorClass: String? = null,
    val errorMessage: String? = null
)

/**
 * Pure-JVM controller for the Android 3DS Game Library installer (#733 / X25).
 *
 * Installs published 3DS titles (`game-files/<app-id>/android/manifest.json`) into Azahar's own
 * games folder so `.3ds`/`.cci`/`.cia`/`.3dsx` titles appear automatically without a separate
 * folder grant. Never reads keys, seeds, or `boot9`, never decrypts or converts titles, and
 * never touches save folders (`sdmc/Nintendo 3DS/...` or `3ds-<title-id>` saves).
 */
class GameLibraryController(
    private val client: GameLibraryClient,
    private val fallbackClient: GameLibraryClient? = null,
    private val freeSpaceProvider: (File) -> Long? = { dir -> defaultFreeBytes(dir) }
) {
    @Volatile
    private var activeDownloadClient: GameLibraryClient? = null

    /** True when at least one game-library client is available in this build. */
    val isAvailable: Boolean
        get() = client.isAvailable || fallbackClient?.isAvailable == true

    /**
     * The library screen's rows: the games `gameFilesList` says are published, and the games
     * installed here that it does not name, so they stay visible and removable when a cloud, or
     * every cloud, cannot say. Those are not looked up on a cloud. An id that is not a game's
     * app id is left out before it is ever used as a path.
     */
    fun catalog(gamesRootDir: File, stateRootDir: File): GameCatalog {
        if (!isAvailable) return GameCatalog(emptyList())
        val source = if (client.isAvailable) client else fallbackClient!!
        val answer = try {
            GameLibraryJson.parseList(source.gameFilesList())
        } catch (e: Exception) {
            GameFilesListAnswer(ok = false)
        }
        val published = answer.appIds.filter { isValidAppId(it) }.toSet()
        val local = installedHere(source, gamesRootDir, stateRootDir) - published
        val entries = (published + local).sorted().map { appId ->
            val game = PublishedGame(appId)
            if (appId in published) {
                inspectGame(game, gamesRootDir, stateRootDir)
            } else {
                installedEntry(game, freeSpaceProvider(gamesRootDir))
            }
        }
        val notice = if (answer.ok) {
            val lines = answer.unreachable.map {
                GameLibraryWords.cloudUnreachable(cloudName(it))
            } + answer.reauthNeeded.map {
                GameLibraryWords.cloudNeedsSignIn(cloudName(it))
            }
            lines.joinToString("\n").ifEmpty { null }
        } else {
            GameLibraryWords.listError(answer.errorCode, answer.errorClass)
        }
        return GameCatalog(entries, notice)
    }

    /**
     * The app ids with a folder in [gamesRootDir] that the library itself calls installed. Only an
     * id with a state folder in app-private storage is asked about, so a folder the player made
     * is never offered for removal.
     */
    private fun installedHere(
        source: GameLibraryClient,
        gamesRootDir: File,
        stateRootDir: File
    ): Set<String> = stateRootDir.list().orEmpty().filter { appId ->
        val destDir = gameInstallDir(gamesRootDir, appId)
        isValidAppId(appId) && destDir.isDirectory && GameLibraryJson.parseInstalled(
            source.gameFilesInstalled(appId, destDir.path, gameStateDir(stateRootDir, appId).path)
        ).let { it.ok && it.ready }
    }.toSet()

    private fun installedEntry(game: PublishedGame, freeBytes: Long?) = GameLibraryEntry(
        appId = game.appId,
        title = game.title,
        status = GameInstallStatus.INSTALLED,
        totalBytes = 0L,
        remainingBytes = 0L,
        partialBytes = 0L,
        freeBytes = freeBytes,
        hasEnoughSpace = true,
        canResume = false
    )

    private fun cloudName(key: String): String = SyncService.fromKey(key)?.title ?: key

    /**
     * Evaluates each published 3DS game against local install state and the remote Android
     * manifest, returning status (`INSTALLED`, `NOT_INSTALLED`, `UPDATE`), sizes, and free space.
     */
    fun list(
        publishedGames: List<PublishedGame>,
        gamesRootDir: File,
        stateRootDir: File
    ): List<GameLibraryEntry> {
        if (!isAvailable) return emptyList()
        return publishedGames.mapNotNull { game ->
            if (!isValidAppId(game.appId)) return@mapNotNull null
            inspectGame(game, gamesRootDir, stateRootDir)
        }
    }

    /**
     * Installs or resumes [appId] into [destDir] with checkpoints in [stateDir].
     *
     * Checks free space before starting and returns [GameInstallResult.Failed] with
     * [ERROR_NO_SPACE] without invoking download when free space is insufficient. Automatically
     * fails over to [fallbackClient] (or save-relay's mirrored source) when the primary cloud is
     * unreachable or returns a transient/cloud-down error.
     */
    fun install(
        appId: String,
        destDir: File,
        stateDir: File,
        onProgress: ((GameInstallProgress) -> Unit)? = null
    ): GameInstallResult {
        if (!isValidAppId(appId)) {
            return GameInstallResult.Failed(
                appId = appId,
                code = ERROR_INVALID_APP_ID,
                message = GameLibraryWords.INVALID_APP_ID
            )
        }
        if (!isAvailable) {
            return GameInstallResult.Failed(
                appId = appId,
                code = ERROR_NOT_AVAILABLE,
                message = GameLibraryWords.NOT_AVAILABLE
            )
        }
        if (isProtectedSavePath(destDir) || isProtectedSavePath(stateDir)) {
            return GameInstallResult.Failed(
                appId = appId,
                code = ERROR_PROTECTED_PATH,
                message = GameLibraryWords.PROTECTED_PATH
            )
        }

        val (activeClient, plan) = planWithFailover(appId, destDir.path, stateDir.path)
        if (!plan.ok) {
            val code = normalizeErrorCode(plan.errorCode)
            return GameInstallResult.Failed(
                appId = appId,
                code = code,
                message = GameLibraryWords.errorMessage(code, plan.errorClass, plan.errorMessage),
                retryable = plan.errorClass == "retryable"
            )
        }

        val freeBytes = plan.bytesFree ?: freeSpaceProvider(destDir)
        if (freeBytes != null && plan.bytesToFetch > freeBytes) {
            return GameInstallResult.Failed(
                appId = appId,
                code = ERROR_NO_SPACE,
                message = GameLibraryWords.noSpace(plan.bytesToFetch, freeBytes),
                retryable = false
            )
        }

        destDir.mkdirs()
        stateDir.mkdirs()

        val download = downloadWithFailover(activeClient, appId, destDir.path, stateDir.path)
        if (!download.ok) {
            val code = normalizeErrorCode(download.errorCode)
            val message = if (code == ERROR_NO_SPACE) {
                GameLibraryWords.noSpace(plan.bytesToFetch, freeBytes)
            } else {
                GameLibraryWords.errorMessage(code, download.errorClass, download.errorMessage)
            }
            return GameInstallResult.Failed(
                appId = appId,
                code = code,
                message = message,
                retryable = download.errorClass == "retryable"
            )
        }

        val progress = download.progress ?: GameInstallProgress(
            appId = appId,
            state = STATE_COMPLETE,
            filesDone = plan.filesTotal,
            filesTotal = plan.filesTotal,
            bytesDone = plan.bytesTotal,
            bytesTotal = plan.bytesTotal
        )
        onProgress?.invoke(progress)
        return if (progress.state == STATE_CANCELLED) {
            GameInstallResult.Cancelled(appId, progress.bytesDone, progress.bytesTotal)
        } else {
            GameInstallResult.Complete(appId, progress.bytesTotal, progress.filesTotal)
        }
    }

    /** Returns the latest download progress from the active client, or null when idle. */
    fun progress(): GameInstallProgress? {
        if (!isAvailable) return null
        val active = activeDownloadClient?.takeIf { it.isAvailable }
            ?: if (client.isAvailable) client else fallbackClient
        val raw = active?.gameFilesProgress().orEmpty()
        return GameLibraryJson.parseProgress(raw)
    }

    /**
     * Cancels any running download after its current chunk is durable so a later [install]
     * resumes from the checkpoint. Returns true if a download was running.
     */
    fun cancel(): Boolean {
        var cancelled = false
        if (client.isAvailable) {
            cancelled = GameLibraryJson.parseCancelRunning(client.gameFilesCancel()) || cancelled
        }
        if (fallbackClient?.isAvailable == true) {
            cancelled = GameLibraryJson.parseCancelRunning(fallbackClient.gameFilesCancel()) ||
                cancelled
        }
        return cancelled
    }

    /** Removes download checkpoints and `.part` files in [stateDir] (never game files). */
    fun cleanup(stateDir: File): Boolean {
        if (!isAvailable) return false
        val target = if (client.isAvailable) client else fallbackClient ?: return false
        return GameLibraryJson.parseOk(target.gameFilesCleanup(stateDir.path))
    }

    /**
     * Deletes ONLY [gameInstallDir] created by the installer, never touching sibling game folders
     * or save folders (`sdmc/Nintendo 3DS/...` and `3ds-<title-id>` saves).
     *
     * When [allowedRoot] is supplied, [gameInstallDir] must be a direct or nested child strictly
     * inside [allowedRoot] (never [allowedRoot] itself or outside it).
     */
    fun remove(
        gameInstallDir: File,
        stateDir: File? = null,
        allowedRoot: File? = null,
        allowedStateRoot: File? = null
    ): GameRemoveResult {
        val target = gameInstallDir.canonicalFile
        if (!target.exists() || !target.isDirectory) {
            return GameRemoveResult.Refused(GameLibraryWords.REMOVE_NOT_FOUND)
        }
        if (isProtectedSavePath(target)) {
            return GameRemoveResult.Refused(GameLibraryWords.PROTECTED_PATH)
        }
        if (allowedRoot != null) {
            val root = allowedRoot.canonicalFile
            val rootPath = root.path.trimEnd(File.separatorChar) + File.separatorChar
            if (target == root || !target.path.startsWith(rootPath)) {
                return GameRemoveResult.Refused(GameLibraryWords.REMOVE_OUTSIDE_ROOT)
            }
        }
        if (!isValidAppId(target.name)) {
            return GameRemoveResult.Refused(GameLibraryWords.INVALID_APP_ID)
        }
        if (containsProtectedSaveDir(target)) {
            return GameRemoveResult.Refused(GameLibraryWords.PROTECTED_PATH)
        }

        val deleted = target.deleteRecursively()
        if (!deleted || target.exists()) {
            return GameRemoveResult.Refused(GameLibraryWords.REMOVE_FAILED)
        }
        if (stateDir != null) {
            val canonicalState = stateDir.canonicalFile
            val stateInsideRoot = if (allowedStateRoot != null) {
                val stateRoot = allowedStateRoot.canonicalFile
                val stateRootPath =
                    stateRoot.path.trimEnd(File.separatorChar) + File.separatorChar
                canonicalState != stateRoot && canonicalState.path.startsWith(stateRootPath)
            } else {
                true
            }
            if (
                stateInsideRoot &&
                canonicalState.exists() &&
                !isProtectedSavePath(canonicalState) &&
                !containsProtectedSaveDir(canonicalState)
            ) {
                cleanup(canonicalState)
                canonicalState.deleteRecursively()
            }
        }
        return GameRemoveResult.Removed(target)
    }

    private fun inspectGame(
        game: PublishedGame,
        gamesRootDir: File,
        stateRootDir: File
    ): GameLibraryEntry {
        val destDir = gameInstallDir(gamesRootDir, game.appId)
        val stateDir = gameStateDir(stateRootDir, game.appId)
        val installedClient = if (client.isAvailable) client else fallbackClient!!
        val installed = GameLibraryJson.parseInstalled(
            installedClient.gameFilesInstalled(game.appId, destDir.path, stateDir.path)
        )
        val (_, plan) = planWithFailover(game.appId, destDir.path, stateDir.path)
        val freeBytes = plan.bytesFree ?: freeSpaceProvider(gamesRootDir)

        if (!plan.ok) {
            val code = normalizeErrorCode(plan.errorCode)
            val status = if (installed.ok && installed.ready) {
                GameInstallStatus.INSTALLED
            } else {
                GameInstallStatus.NOT_INSTALLED
            }
            return GameLibraryEntry(
                appId = game.appId,
                title = game.title,
                status = status,
                totalBytes = 0L,
                remainingBytes = 0L,
                partialBytes = 0L,
                freeBytes = freeBytes,
                hasEnoughSpace = true,
                canResume = false,
                errorCode = code,
                errorMessage = GameLibraryWords.errorMessage(
                    code,
                    plan.errorClass,
                    plan.errorMessage
                )
            )
        }

        val status = when {
            installed.ok && installed.ready && plan.bytesToFetch == 0L && plan.filesMissing == 0L ->
                GameInstallStatus.INSTALLED

            installed.ok && installed.ready -> GameInstallStatus.UPDATE

            else -> GameInstallStatus.NOT_INSTALLED
        }
        val hasEnoughSpace = freeBytes == null || freeBytes >= plan.bytesToFetch
        return GameLibraryEntry(
            appId = game.appId,
            title = game.title,
            status = status,
            totalBytes = plan.bytesTotal,
            remainingBytes = plan.bytesToFetch,
            partialBytes = plan.bytesPartial,
            freeBytes = freeBytes,
            hasEnoughSpace = hasEnoughSpace,
            canResume = plan.bytesPartial > 0L && status != GameInstallStatus.INSTALLED,
            buildId = plan.buildId,
            remoteRoot = plan.remoteRoot
        )
    }

    private fun planWithFailover(
        appId: String,
        destDir: String,
        stateDir: String
    ): Pair<GameLibraryClient, GameFilesPlanAnswer> {
        if (client.isAvailable) {
            val primary = GameLibraryJson.parsePlan(client.gameFilesPlan(appId, destDir, stateDir))
            if (primary.ok || !shouldFailover(primary.errorCode, primary.errorClass)) {
                return client to primary
            }
            val backup = fallbackClient?.takeIf { it.isAvailable } ?: return client to primary
            val secondary = GameLibraryJson.parsePlan(
                backup.gameFilesPlan(appId, destDir, stateDir)
            )
            return backup to secondary
        }
        val backup = fallbackClient?.takeIf { it.isAvailable }
            ?: return client to GameFilesPlanAnswer(
                ok = false,
                errorCode = ERROR_NOT_AVAILABLE,
                errorClass = "fatal"
            )
        return backup to GameLibraryJson.parsePlan(backup.gameFilesPlan(appId, destDir, stateDir))
    }

    private fun downloadWithFailover(
        preferred: GameLibraryClient,
        appId: String,
        destDir: String,
        stateDir: String
    ): GameFilesDownloadAnswer {
        activeDownloadClient = preferred
        return try {
            val first = GameLibraryJson.parseDownload(
                preferred.gameFilesDownload(appId, destDir, stateDir)
            )
            if (first.ok || !shouldFailover(first.errorCode, first.errorClass)) {
                return first
            }
            val other = when {
                preferred === client -> fallbackClient?.takeIf { it.isAvailable }
                client.isAvailable -> client
                else -> null
            } ?: return first
            activeDownloadClient = other
            GameLibraryJson.parseDownload(other.gameFilesDownload(appId, destDir, stateDir))
        } finally {
            activeDownloadClient = null
        }
    }

    companion object {
        const val THREEDS_APP_PREFIX = "3ds-"
        const val THREEDS_ROOT_APP_ID = "3ds"
        const val ANDROID_MANIFEST_SUFFIX = "/android/manifest.json"
        const val ERROR_NO_SPACE = "NO_SPACE"
        const val ERROR_NOT_AVAILABLE = "not_available"
        const val ERROR_INVALID_APP_ID = "invalid_app_id"
        const val ERROR_PROTECTED_PATH = "protected_path"
        const val STATE_RUNNING = "running"
        const val STATE_COMPLETE = "complete"
        const val STATE_CANCELLED = "cancelled"

        private val APP_ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{0,127}$")
        private val FAILOVER_CODES = setOf(
            "server_unreachable",
            "server_error",
            "rate_limited",
            "not_found",
            "not_yet_uploaded",
            "auth_failed",
            "reauth_needed",
            "download_host_blocked"
        )
        private val PROTECTED_SEGMENTS = setOf("sdmc", "nintendo 3ds", "sysdata", "extdata")

        /** Remote manifest path on either cloud for a 3DS Android game package. */
        fun remoteManifestPath(appId: String): String = "game-files/$appId$ANDROID_MANIFEST_SUFFIX"

        /** Per-game install directory inside Azahar's scanned games folder. */
        fun gameInstallDir(gamesRootDir: File, appId: String): File = File(gamesRootDir, appId)

        /** Per-game checkpoint/state directory inside app-private storage (apart from saves). */
        fun gameStateDir(stateRootDir: File, appId: String): File = File(stateRootDir, appId)

        /** True when [appId] is a valid 3DS game-files app id (safe single path segment). */
        fun isValidAppId(appId: String): Boolean {
            if (!APP_ID_PATTERN.matches(appId)) return false
            if (appId == "." || appId == ".." || appId.contains("..")) return false
            return appId == THREEDS_ROOT_APP_ID || appId.startsWith(THREEDS_APP_PREFIX)
        }

        internal fun shouldFailover(code: String?, errorClass: String?): Boolean =
            code in FAILOVER_CODES || errorClass == "retryable" || errorClass == "reauth_needed"

        internal fun normalizeErrorCode(code: String?): String = when (code) {
            "storage_full", ERROR_NO_SPACE -> ERROR_NO_SPACE
            null, "" -> "unknown"
            else -> code
        }

        internal fun isProtectedSavePath(dir: File): Boolean {
            val resolved = runCatching { dir.canonicalFile.path }.getOrDefault(dir.path)
            val segments = resolved
                .split('/', '\\')
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
            return segments.any { it in PROTECTED_SEGMENTS }
        }

        private fun containsProtectedSaveDir(dir: File): Boolean {
            if (!dir.isDirectory) return false
            return dir.walkTopDown().any { entry ->
                entry != dir &&
                    entry.isDirectory &&
                    entry.name.lowercase(Locale.ROOT) in PROTECTED_SEGMENTS
            }
        }

        private fun defaultFreeBytes(dir: File): Long? {
            var probe: File? = dir
            while (probe != null && !probe.exists()) {
                probe = probe.parentFile
            }
            val usable = probe?.usableSpace ?: return null
            return if (usable >= 0L) usable else null
        }
    }
}

/** Snapshot of UI state managed by [GameLibraryViewModel]. */
data class GameLibraryUiState(
    val entries: List<GameLibraryEntry> = emptyList(),
    val freeBytes: Long? = null,
    val activeDownload: GameInstallProgress? = null,
    val isLoading: Boolean = false,
    val lastNotice: String? = null,
    val lastError: String? = null,
    val listNotice: String? = null
)

/**
 * Pure-JVM state holder around [GameLibraryController] so both unit tests and Android UI
 * (`GameLibraryDialog`) drive the same state transitions without requiring an Android `Context`.
 */
class GameLibraryViewModel(
    private val controller: GameLibraryController,
    private val gamesRootDir: File,
    private val stateRootDir: File
) {
    @Volatile
    var state: GameLibraryUiState = GameLibraryUiState()
        private set

    val isAvailable: Boolean get() = controller.isAvailable

    /** Fetches the list and re-checks each game; makes network requests. */
    fun refresh(): GameLibraryUiState {
        state = state.copy(isLoading = true, lastError = null)
        val catalog = controller.catalog(gamesRootDir, stateRootDir)
        val freeBytes = catalog.entries.firstNotNullOfOrNull { it.freeBytes }
        state = state.copy(
            entries = catalog.entries,
            listNotice = catalog.notice,
            freeBytes = freeBytes,
            isLoading = false
        )
        return state
    }

    fun install(
        appId: String,
        onProgress: ((GameInstallProgress) -> Unit)? = null
    ): GameInstallResult {
        val destDir = GameLibraryController.gameInstallDir(gamesRootDir, appId)
        val stateDir = GameLibraryController.gameStateDir(stateRootDir, appId)
        val result = controller.install(appId, destDir, stateDir) { progress ->
            state = state.copy(activeDownload = progress)
            onProgress?.invoke(progress)
        }
        state = when (result) {
            is GameInstallResult.Complete -> state.copy(
                activeDownload = null,
                lastError = null,
                lastNotice = GameLibraryWords.installed(appId)
            )

            is GameInstallResult.Cancelled -> state.copy(
                activeDownload = null,
                lastError = null,
                lastNotice = GameLibraryWords.DOWNLOAD_CANCELLED
            )

            is GameInstallResult.Failed -> state.copy(
                activeDownload = null,
                lastError = result.message
            )
        }
        return result
    }

    fun cancel(): Boolean = controller.cancel()

    fun remove(appId: String): GameRemoveResult {
        if (!GameLibraryController.isValidAppId(appId)) {
            val refused = GameRemoveResult.Refused(GameLibraryWords.INVALID_APP_ID)
            state = state.copy(lastError = refused.reason)
            return refused
        }
        val destDir = GameLibraryController.gameInstallDir(gamesRootDir, appId)
        val stateDir = GameLibraryController.gameStateDir(stateRootDir, appId)
        val result = controller.remove(
            destDir,
            stateDir,
            allowedRoot = gamesRootDir,
            allowedStateRoot = stateRootDir
        )
        state = when (result) {
            is GameRemoveResult.Removed -> state.copy(
                lastError = null,
                lastNotice = GameLibraryWords.removed(appId)
            )

            is GameRemoveResult.Refused -> state.copy(lastError = result.reason)
        }
        return result
    }
}

/** Plain-word notices and size formatting for the Game Library (no technical jargon). */
object GameLibraryWords {
    const val NOT_AVAILABLE = "Game library is not available right now."
    const val INVALID_APP_ID = "This game cannot be installed because its ID is not valid."
    const val PROTECTED_PATH = "Refused to touch a save folder. Your saves are untouched."
    const val DOWNLOAD_CANCELLED = "Download paused. Tap Resume to continue."
    const val REMOVE_NOT_FOUND = "This game is not installed."
    const val REMOVE_OUTSIDE_ROOT = "Cannot remove a folder outside the games directory."
    const val REMOVE_FAILED = "Could not remove the game files. Try again."

    fun installed(title: String): String = "$title is installed."

    fun cloudUnreachable(cloud: String): String =
        "$cloud did not answer, so games that are only there are not listed."

    fun cloudNeedsSignIn(cloud: String): String =
        "Sign in to $cloud again in Save sync. Games that are only there are not listed."

    /** Why there is no list at all. */
    fun listError(code: String?, errorClass: String?): String = when {
        errorClass == "reauth_needed" || code == "reauth_needed" || code == "auth_failed" ->
            "Sign in again in Save sync to see your games."

        code == "not_set_up" -> errorMessage(code)

        errorClass == "retryable" ->
            "Could not reach your cloud right now. Try again in a moment."

        else -> "Could not check published games. Try again."
    }

    fun removed(title: String): String = "$title was removed. Your saves are untouched."

    fun noSpace(neededBytes: Long, freeBytes: Long?): String = if (freeBytes != null) {
        "Not enough free space: need ${formatBytes(neededBytes)}, " +
            "only ${formatBytes(freeBytes)} free."
    } else {
        "Not enough free space to install this game (need ${formatBytes(neededBytes)})."
    }

    fun errorMessage(
        code: String?,
        errorClass: String? = null,
        @Suppress("UNUSED_PARAMETER") rawMessage: String? = null
    ): String {
        if (errorClass == "reauth_needed" || code == "reauth_needed" || code == "auth_failed") {
            return "Sign in again in Save sync to download games."
        }
        return when (code) {
            GameLibraryController.ERROR_NO_SPACE, "storage_full" ->
                "Not enough free space to install this game."

            "busy" -> "Another download is already running. Wait for it to finish or cancel it."

            "not_set_up" -> "Sign in to Save sync before downloading games."

            "not_yet_uploaded", "not_found" ->
                "This game has not been published for Android yet."

            "server_unreachable", "server_error", "rate_limited" ->
                "Could not reach your cloud right now. Try again in a moment."

            "download_host_blocked" ->
                "This network blocked the download. Try a different network."

            "destination_conflict" ->
                "Existing files are in the way. Remove the old copy before installing."

            "not_available" -> NOT_AVAILABLE

            else -> "The download did not finish. Try again."
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = if (bytes < 0L) 0L else bytes
        return when {
            safe >= 1_073_741_824L ->
                String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)

            safe >= 1_048_576L ->
                String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)

            safe >= 1_024L ->
                String.format(Locale.US, "%.1f KB", safe / 1_024.0)

            else -> "$safe B"
        }
    }
}

/** Envelope parser for save-relay's `game-files-*` JSON answers. */
internal object GameLibraryJson {
    fun parseList(line: String): GameFilesListAnswer {
        val unreadable =
            GameFilesListAnswer(ok = false, errorCode = "unreadable", errorClass = "fatal")
        val root = parseObject(line) ?: return unreadable
        if (root.bool("ok") != true) {
            val err = root.obj("error") ?: return unreadable
            return GameFilesListAnswer(
                ok = false,
                errorCode = err.text("code"),
                errorClass = err.text("class")
            )
        }
        val data = root.obj("data") ?: return unreadable
        val games = data["games"] as? JsonArray ?: return unreadable
        fun strings(key: String): List<String> = (data[key] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return GameFilesListAnswer(
            ok = true,
            appIds = games.mapNotNull { (it as? JsonObject)?.text("app_id") },
            unreachable = strings("unreachable"),
            reauthNeeded = strings("reauth_needed")
        )
    }

    fun parsePlan(line: String): GameFilesPlanAnswer {
        val root = parseObject(line) ?: return GameFilesPlanAnswer(
            ok = false,
            errorCode = "unreadable",
            errorClass = "fatal"
        )
        val ok = root.bool("ok") ?: false
        if (!ok) {
            val err = root.obj("error")
            return GameFilesPlanAnswer(
                ok = false,
                errorCode = err?.text("code") ?: "unknown",
                errorClass = err?.text("class"),
                errorMessage = err?.text("message")
            )
        }
        val data = root.obj("data") ?: JsonObject(emptyMap())
        val conflicts = (data["conflicts"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
        return GameFilesPlanAnswer(
            ok = true,
            appId = data.text("app_id"),
            remoteRoot = data.text("remote_root"),
            buildId = data.text("build_id"),
            filesTotal = data.long("files_total") ?: 0L,
            bytesTotal = data.long("bytes_total") ?: 0L,
            filesPresent = data.long("files_present") ?: 0L,
            bytesPresent = data.long("bytes_present") ?: 0L,
            filesPartial = data.long("files_partial") ?: 0L,
            bytesPartial = data.long("bytes_partial") ?: 0L,
            filesMissing = data.long("files_missing") ?: 0L,
            bytesToFetch = data.long("bytes_to_fetch") ?: 0L,
            conflicts = conflicts,
            bytesFree = data.long("bytes_free")
        )
    }

    fun parseInstalled(line: String): GameFilesInstalledAnswer {
        val root = parseObject(line) ?: return GameFilesInstalledAnswer(
            ok = false,
            errorCode = "unreadable",
            errorClass = "fatal"
        )
        val ok = root.bool("ok") ?: false
        if (!ok) {
            val err = root.obj("error")
            return GameFilesInstalledAnswer(
                ok = false,
                errorCode = err?.text("code") ?: "unknown",
                errorClass = err?.text("class"),
                errorMessage = err?.text("message")
            )
        }
        val data = root.obj("data") ?: JsonObject(emptyMap())
        return GameFilesInstalledAnswer(
            ok = true,
            appId = data.text("app_id"),
            ready = data.bool("ready") ?: false,
            busy = data.bool("busy") ?: false,
            verified = data.bool("verified") ?: false,
            missing = data.text("missing"),
            changed = data.text("changed"),
            hint = data.text("hint")
        )
    }

    fun parseDownload(line: String): GameFilesDownloadAnswer {
        val root = parseObject(line) ?: return GameFilesDownloadAnswer(
            ok = false,
            errorCode = "unreadable",
            errorClass = "fatal"
        )
        val ok = root.bool("ok") ?: false
        if (!ok) {
            val err = root.obj("error")
            return GameFilesDownloadAnswer(
                ok = false,
                errorCode = err?.text("code") ?: "unknown",
                errorClass = err?.text("class"),
                errorMessage = err?.text("message")
            )
        }
        val data = root.obj("data")
        return GameFilesDownloadAnswer(ok = true, progress = data?.let { readProgress(it) })
    }

    fun parseProgress(line: String): GameInstallProgress? {
        val root = parseObject(line) ?: return null
        if (root.bool("ok") != true) return null
        val data = root.obj("data") ?: return null
        return readProgress(data)
    }

    fun parseCancelRunning(line: String): Boolean {
        val root = parseObject(line) ?: return false
        if (root.bool("ok") != true) return false
        return root.obj("data")?.bool("running") ?: false
    }

    fun parseOk(line: String): Boolean = parseObject(line)?.bool("ok") == true

    private fun readProgress(data: JsonObject): GameInstallProgress = GameInstallProgress(
        appId = data.text("app_id").orEmpty(),
        state = data.text("state").orEmpty(),
        filesDone = data.long("files_done") ?: 0L,
        filesTotal = data.long("files_total") ?: 0L,
        bytesDone = data.long("bytes_done") ?: 0L,
        bytesTotal = data.long("bytes_total") ?: 0L,
        currentFile = data.text("current")
    )

    private fun parseObject(line: String): JsonObject? = try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.obj(key: String): JsonObject? {
        val element = this[key]
        return if (element is JsonObject) element else null
    }

    private fun JsonObject.text(key: String): String? {
        val element = this[key]
        return if (element is JsonNull) null else (element as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
