// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pure-JVM tests for the Android 3DS Game Library installer (#733 / X25).
 * Synthetic fixtures only (e.g. `3ds-test-title-a`, dummy bytes; M14).
 */
class GameLibraryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeGameLibraryClient(override val isAvailable: Boolean = true) :
        GameLibraryClient {
        val planResponses = mutableMapOf<String, String>()
        val installedResponses = mutableMapOf<String, String>()
        var downloadHandler: ((String, String, String) -> String)? = null
        var progressResponse: String = """{"ok":true,"command":"game-files-progress","data":null}"""
        var cancelRunning: Boolean = false
        var downloadCalls: Int = 0
        var cancelCalls: Int = 0
        var cleanupCalls: Int = 0
        var listResponse: String = listEnvelope()
        var planCalls: Int = 0

        override fun gameFilesList(): String = listResponse

        override fun gameFilesPlan(appId: String, destDir: String, stateDir: String): String {
            planCalls++
            return planResponses[appId]
                ?: errorEnvelope("not_found", "not_yet_uploaded", "not found")
        }

        override fun gameFilesInstalled(appId: String, destDir: String, stateDir: String): String =
            installedResponses[appId] ?: installedEnvelope(appId, ready = false)

        override fun gameFilesDownload(appId: String, destDir: String, stateDir: String): String {
            downloadCalls++
            return downloadHandler?.invoke(appId, destDir, stateDir)
                ?: downloadCompleteEnvelope(appId, filesTotal = 1L, bytesTotal = 1024L)
        }

        override fun gameFilesProgress(): String = progressResponse

        override fun gameFilesCancel(): String {
            cancelCalls++
            return """{"ok":true,"command":"game-files-cancel","data":{"running":$cancelRunning}}"""
        }

        override fun gameFilesCleanup(stateDir: String): String {
            cleanupCalls++
            return """{"ok":true,"command":"game-files-cleanup","data":{}}"""
        }
    }

    @Test
    fun listReportsInstalledNotInstalledUpdateSizesAndFreeSpace() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val client = FakeGameLibraryClient()

        client.installedResponses["3ds-test-title-a"] =
            installedEnvelope("3ds-test-title-a", ready = true)
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 10_000L,
            bytesToFetch = 0L,
            filesMissing = 0L,
            bytesFree = 50_000L
        )

        client.installedResponses["3ds-test-title-b"] =
            installedEnvelope("3ds-test-title-b", ready = false)
        client.planResponses["3ds-test-title-b"] = planEnvelope(
            appId = "3ds-test-title-b",
            bytesTotal = 80_000L,
            bytesPartial = 20_000L,
            bytesToFetch = 60_000L,
            filesMissing = 1L,
            bytesFree = 50_000L
        )

        client.installedResponses["3ds-test-title-c"] =
            installedEnvelope("3ds-test-title-c", ready = true)
        client.planResponses["3ds-test-title-c"] = planEnvelope(
            appId = "3ds-test-title-c",
            bytesTotal = 30_000L,
            bytesToFetch = 5_000L,
            filesMissing = 1L,
            bytesFree = 50_000L
        )

        val controller = GameLibraryController(client)
        val entries = controller.list(
            publishedGames = listOf(
                PublishedGame("3ds-test-title-a", "Test Title A"),
                PublishedGame("3ds-test-title-b", "Test Title B"),
                PublishedGame("3ds-test-title-c", "Test Title C"),
                PublishedGame("../escape", "Invalid")
            ),
            gamesRootDir = gamesRoot,
            stateRootDir = stateRoot
        )

        assertEquals(3, entries.size)

        val a = entries[0]
        assertEquals(GameInstallStatus.INSTALLED, a.status)
        assertEquals(10_000L, a.totalBytes)
        assertEquals(0L, a.remainingBytes)
        assertTrue(a.hasEnoughSpace)
        assertFalse(a.canResume)

        val b = entries[1]
        assertEquals(GameInstallStatus.NOT_INSTALLED, b.status)
        assertEquals(80_000L, b.totalBytes)
        assertEquals(60_000L, b.remainingBytes)
        assertEquals(20_000L, b.partialBytes)
        assertFalse(b.hasEnoughSpace)
        assertTrue(b.canResume)

        val c = entries[2]
        assertEquals(GameInstallStatus.UPDATE, c.status)
        assertEquals(30_000L, c.totalBytes)
        assertEquals(5_000L, c.remainingBytes)
        assertTrue(c.hasEnoughSpace)
    }

    @Test
    fun installDownloadsIntoGamesFolderAndReportsProgress() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val client = FakeGameLibraryClient()
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 4_096L,
            bytesToFetch = 4_096L,
            filesMissing = 1L,
            bytesFree = 100_000L
        )
        client.downloadHandler = { appId, dest, _ ->
            File(dest, "synthetic.cci").writeBytes(ByteArray(32) { 0x5A })
            downloadCompleteEnvelope(appId, filesTotal = 1L, bytesTotal = 4_096L)
        }

        val controller = GameLibraryController(client)
        var reported: GameInstallProgress? = null
        val result = controller.install("3ds-test-title-a", destDir, stateDir) { reported = it }

        assertTrue(result is GameInstallResult.Complete)
        val complete = result as GameInstallResult.Complete
        assertEquals("3ds-test-title-a", complete.appId)
        assertEquals(4_096L, complete.bytesTotal)
        assertTrue(File(destDir, "synthetic.cci").isFile)
        assertNotNull(reported)
        assertEquals(GameLibraryController.STATE_COMPLETE, reported?.state)
    }

    @Test
    fun resumeContinuesPartialDownloadAndCompletes() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val client = FakeGameLibraryClient()
        client.installedResponses["3ds-test-title-a"] =
            installedEnvelope("3ds-test-title-a", ready = false)
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 10_000L,
            bytesPartial = 6_000L,
            bytesToFetch = 4_000L,
            filesMissing = 1L,
            bytesFree = 50_000L
        )
        client.downloadHandler = { appId, dest, _ ->
            File(dest, "synthetic.3ds").writeBytes(ByteArray(16) { 0x11 })
            downloadCompleteEnvelope(appId, filesTotal = 1L, bytesTotal = 10_000L)
        }

        val controller = GameLibraryController(client)
        val listed = controller.list(
            listOf(PublishedGame("3ds-test-title-a")),
            gamesRoot,
            stateRoot
        ).single()
        assertTrue(listed.canResume)
        assertEquals(4_000L, listed.remainingBytes)

        val result = controller.install("3ds-test-title-a", destDir, stateDir)
        assertTrue(result is GameInstallResult.Complete)
        assertEquals(1, client.downloadCalls)
    }

    @Test
    fun cloudDownFailsOverToSecondaryCloudForListAndInstall() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val primary = FakeGameLibraryClient()
        primary.planResponses["3ds-test-title-a"] =
            errorEnvelope("server_unreachable", "retryable", "primary cloud down")
        primary.downloadHandler = { _, _, _ ->
            errorEnvelope("server_unreachable", "retryable", "primary cloud down")
        }

        val secondary = FakeGameLibraryClient()
        secondary.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 8_192L,
            bytesToFetch = 8_192L,
            filesMissing = 1L,
            bytesFree = 100_000L
        )
        secondary.downloadHandler = { appId, dest, _ ->
            File(dest, "from-mirror.cia").writeBytes(ByteArray(16) { 0x22 })
            downloadCompleteEnvelope(appId, filesTotal = 1L, bytesTotal = 8_192L)
        }

        val controller = GameLibraryController(client = primary, fallbackClient = secondary)

        val entries = controller.list(
            listOf(PublishedGame("3ds-test-title-a", "Test Title A")),
            gamesRoot,
            stateRoot
        )
        assertEquals(1, entries.size)
        assertEquals(8_192L, entries.single().totalBytes)
        assertEquals(GameInstallStatus.NOT_INSTALLED, entries.single().status)

        val result = controller.install("3ds-test-title-a", destDir, stateDir)
        assertTrue(result is GameInstallResult.Complete)
        assertEquals(0, primary.downloadCalls)
        assertEquals(1, secondary.downloadCalls)
        assertTrue(File(destDir, "from-mirror.cia").isFile)
    }

    @Test
    fun noSpaceFailsBeforeStartingDownload() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val client = FakeGameLibraryClient()
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 500_000L,
            bytesToFetch = 500_000L,
            filesMissing = 1L,
            bytesFree = 100_000L
        )

        val controller = GameLibraryController(client)
        val result = controller.install("3ds-test-title-a", destDir, stateDir)

        assertTrue(result is GameInstallResult.Failed)
        val failed = result as GameInstallResult.Failed
        assertEquals(GameLibraryController.ERROR_NO_SPACE, failed.code)
        assertTrue(failed.message.contains("Not enough free space"))
        assertEquals(0, client.downloadCalls)
    }

    @Test
    fun storageFullFromEngineMapsToNoSpace() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val client = FakeGameLibraryClient()
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 10_000L,
            bytesToFetch = 10_000L,
            filesMissing = 1L,
            bytesFree = null
        )
        client.downloadHandler = { _, _, _ ->
            errorEnvelope("storage_full", "fatal", "disk full")
        }

        val controller = GameLibraryController(client, freeSpaceProvider = { null })
        val result = controller.install("3ds-test-title-a", destDir, stateDir)

        assertTrue(result is GameInstallResult.Failed)
        assertEquals(
            GameLibraryController.ERROR_NO_SPACE,
            (result as GameInstallResult.Failed).code
        )
    }

    @Test
    fun cancelStopsInProgressDownloadAndAllowsResume() {
        val gamesRoot = tempFolder.newFolder("games")
        val stateRoot = tempFolder.newFolder("state")
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
        val stateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")

        val client = FakeGameLibraryClient()
        client.cancelRunning = true
        client.planResponses["3ds-test-title-a"] = planEnvelope(
            appId = "3ds-test-title-a",
            bytesTotal = 20_000L,
            bytesToFetch = 20_000L,
            filesMissing = 2L,
            bytesFree = 100_000L
        )
        client.downloadHandler = { appId, _, _ ->
            if (client.downloadCalls == 1) {
                downloadCancelledEnvelope(appId, bytesDone = 8_000L, bytesTotal = 20_000L)
            } else {
                downloadCompleteEnvelope(appId, filesTotal = 2L, bytesTotal = 20_000L)
            }
        }

        val controller = GameLibraryController(client)
        assertTrue(controller.cancel())
        assertEquals(1, client.cancelCalls)

        val first = controller.install("3ds-test-title-a", destDir, stateDir)
        assertTrue(first is GameInstallResult.Cancelled)
        assertEquals(8_000L, (first as GameInstallResult.Cancelled).bytesDone)

        val resumed = controller.install("3ds-test-title-a", destDir, stateDir)
        assertTrue(resumed is GameInstallResult.Complete)
        assertEquals(2, client.downloadCalls)
    }

    @Test
    fun removeDeletesOnlyGameFolderLeavingSiblingsAndSavesUntouched() {
        val baseDir = tempFolder.newFolder("azahar")
        val gamesRoot = File(baseDir, "games").apply { mkdirs() }
        val stateRoot = File(baseDir, "state").apply { mkdirs() }

        val targetGameDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-a")
            .apply { mkdirs() }
        File(targetGameDir, "synthetic.cci").writeBytes(ByteArray(32) { 0x01 })

        val targetStateDir = GameLibraryController.gameStateDir(stateRoot, "3ds-test-title-a")
            .apply { mkdirs() }
        File(targetStateDir, "installed.json").writeText("""{"ready":true}""")

        val siblingGameDir = GameLibraryController.gameInstallDir(gamesRoot, "3ds-test-title-b")
            .apply { mkdirs() }
        val siblingRom = File(siblingGameDir, "sibling.cci").apply {
            writeBytes(ByteArray(16) { 0x02 })
        }

        val sdmcSave = File(
            baseDir,
            "sdmc/Nintendo 3DS/00000000000000000000000000000000/" +
                "title/00040000/00000001/data/00000001/save.bin"
        ).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(24) { 0x7F })
        }
        val relaySaveDir = File(baseDir, "save-sync/3ds-0004000000000001").apply { mkdirs() }
        val relaySaveFile = File(relaySaveDir, "main.sav").apply {
            writeBytes(ByteArray(12) { 0x33 })
        }

        val client = FakeGameLibraryClient()
        val controller = GameLibraryController(client)
        val result = controller.remove(
            gameInstallDir = targetGameDir,
            stateDir = targetStateDir,
            allowedRoot = gamesRoot
        )

        assertTrue(result is GameRemoveResult.Removed)
        assertFalse(targetGameDir.exists())
        assertFalse(targetStateDir.exists())
        assertEquals(1, client.cleanupCalls)

        assertTrue(siblingGameDir.isDirectory)
        assertTrue(siblingRom.isFile)
        assertTrue(sdmcSave.isFile)
        assertTrue(relaySaveFile.isFile)
    }

    @Test
    fun removeRefusesProtectedSaveDirAndRootGamesDir() {
        val baseDir = tempFolder.newFolder("azahar-safe")
        val gamesRoot = File(baseDir, "games").apply { mkdirs() }
        val sdmcDir = File(baseDir, "sdmc/Nintendo 3DS/title").apply { mkdirs() }
        val saveFile = File(sdmcDir, "save.bin").apply { writeBytes(ByteArray(8)) }

        val controller = GameLibraryController(FakeGameLibraryClient())

        val rootResult = controller.remove(gamesRoot, allowedRoot = gamesRoot)
        assertTrue(rootResult is GameRemoveResult.Refused)
        assertTrue(gamesRoot.isDirectory)

        val saveResult = controller.remove(sdmcDir)
        assertTrue(saveResult is GameRemoveResult.Refused)
        assertTrue(saveFile.isFile)
    }

    @Test
    fun removeRejectsInvalidAppIdInControllerAndViewModel() {
        val gamesRoot = tempFolder.newFolder("games-invalid")
        val stateRoot = tempFolder.newFolder("state-invalid")
        val nonGameDir = File(gamesRoot, "other-folder").apply { mkdirs() }
        val keepFile = File(nonGameDir, "keep.txt").apply { writeText("keep") }

        val controller = GameLibraryController(FakeGameLibraryClient())
        val directResult = controller.remove(nonGameDir, allowedRoot = gamesRoot)
        assertEquals(GameRemoveResult.Refused(GameLibraryWords.INVALID_APP_ID), directResult)
        assertTrue(keepFile.isFile)

        val viewModel = GameLibraryViewModel(controller, gamesRoot, stateRoot)
        val traversalResult = viewModel.remove("../escape")
        assertEquals(GameRemoveResult.Refused(GameLibraryWords.INVALID_APP_ID), traversalResult)
        val nonGameResult = viewModel.remove("other-folder")
        assertEquals(GameRemoveResult.Refused(GameLibraryWords.INVALID_APP_ID), nonGameResult)
        assertTrue(keepFile.isFile)
    }

    @Test
    fun installAndRemoveRejectProtectedSavePaths() {
        val baseDir = tempFolder.newFolder("azahar-protected")
        val gamesRoot = File(baseDir, "games").apply { mkdirs() }
        val stateDir = File(baseDir, "state/3ds-test-title-a").apply { mkdirs() }
        val sdmcDir = File(baseDir, "sdmc/Nintendo 3DS/title").apply { mkdirs() }
        val extdataDir = File(baseDir, "extdata/3ds-test-title-a").apply { mkdirs() }
        val nestedDir = File(gamesRoot, "3ds-test-title-a").apply { mkdirs() }
        val nestedSdmc = File(nestedDir, "sdmc").apply { mkdirs() }

        val client = FakeGameLibraryClient()
        val controller = GameLibraryController(client)

        val installResult = controller.install("3ds-test-title-a", sdmcDir, stateDir)
        assertTrue(installResult is GameInstallResult.Failed)
        val failed = installResult as GameInstallResult.Failed
        assertEquals(GameLibraryController.ERROR_PROTECTED_PATH, failed.code)
        assertEquals(GameLibraryWords.PROTECTED_PATH, failed.message)
        assertEquals(0, client.downloadCalls)

        val extdataRemove = controller.remove(extdataDir)
        assertEquals(GameRemoveResult.Refused(GameLibraryWords.PROTECTED_PATH), extdataRemove)
        assertTrue(extdataDir.isDirectory)

        val nestedRemove = controller.remove(nestedDir, allowedRoot = gamesRoot)
        assertEquals(GameRemoveResult.Refused(GameLibraryWords.PROTECTED_PATH), nestedRemove)
        assertTrue(nestedSdmc.isDirectory)
    }

    @Test
    fun errorMessageNeverLeaksRawBackendMessage() {
        val raw = "internal-stacktrace-token-9999"
        val unknown = GameLibraryWords.errorMessage("unmapped_code", "fatal", raw)
        assertEquals("The download did not finish. Try again.", unknown)
        assertFalse(unknown.contains(raw))

        val nullCode = GameLibraryWords.errorMessage(null, null, raw)
        assertEquals("The download did not finish. Try again.", nullCode)
        assertFalse(nullCode.contains(raw))
    }

    @Test
    fun viewModelHandlesUnavailableBuildCleanly() {
        val gamesRoot = tempFolder.newFolder("games-noop")
        val stateRoot = tempFolder.newFolder("state-noop")
        val controller = GameLibraryController(NoOpGameLibraryClient)
        val viewModel = GameLibraryViewModel(controller, gamesRoot, stateRoot)

        assertFalse(viewModel.isAvailable)
        val ui = viewModel.refresh()
        assertTrue(ui.entries.isEmpty())

        val result = viewModel.install("3ds-test-title-a")
        assertTrue(result is GameInstallResult.Failed)
        assertEquals(
            GameLibraryController.ERROR_NOT_AVAILABLE,
            (result as GameInstallResult.Failed).code
        )
        assertEquals(GameLibraryWords.NOT_AVAILABLE, viewModel.state.lastError)
    }

    @Test
    fun progressPollsActiveFailoverClientDuringFallbackDownload() {
        val gamesRoot = tempFolder.newFolder("games-failover-progress")
        val stateRoot = tempFolder.newFolder("state-failover-progress")
        val appId = "3ds-test-failover-prog"
        val destDir = GameLibraryController.gameInstallDir(gamesRoot, appId)
        val stateDir = GameLibraryController.gameStateDir(stateRoot, appId)
        val primary = FakeGameLibraryClient()
        val secondary = FakeGameLibraryClient()
        primary.planResponses[appId] = planEnvelope(
            appId = appId,
            bytesTotal = 1000L,
            bytesToFetch = 1000L,
            filesMissing = 1L
        )
        primary.downloadHandler = { _, _, _ ->
            errorEnvelope("network", "retryable", "primary offline")
        }
        primary.progressResponse = """{"ok":true,"command":"game-files-progress","data":{""" +
            """"app_id":"$appId","state":"running","files_done":0,"files_total":1,""" +
            """"bytes_done":10,"bytes_total":1000,"current":"p.bin"}}"""
        secondary.progressResponse = """{"ok":true,"command":"game-files-progress","data":{""" +
            """"app_id":"$appId","state":"running","files_done":0,"files_total":1,""" +
            """"bytes_done":500,"bytes_total":1000,"current":"s.bin"}}"""
        var observedDuringFallback: GameInstallProgress? = null
        val controller = GameLibraryController(
            client = primary,
            fallbackClient = secondary,
            freeSpaceProvider = { 10_000_000L }
        )
        secondary.downloadHandler = { _, _, _ ->
            observedDuringFallback = controller.progress()
            downloadCompleteEnvelope(appId, filesTotal = 1L, bytesTotal = 1000L)
        }

        val result = controller.install(appId, destDir, stateDir)
        assertTrue(result is GameInstallResult.Complete)
        assertNotNull(observedDuringFallback)
        assertEquals(500L, observedDuringFallback!!.bytesDone)
        assertEquals("s.bin", observedDuringFallback!!.currentFile)
    }

    /** An install as the screen leaves it: the game's folder and its app-private state. */
    private fun installedHere(
        client: FakeGameLibraryClient,
        gamesRoot: File,
        stateRoot: File,
        appId: String
    ) {
        File(gamesRoot, appId).apply { mkdirs() }.resolve("synthetic.cci")
            .writeBytes(ByteArray(8))
        File(stateRoot, appId).mkdirs()
        client.installedResponses[appId] = installedEnvelope(appId, ready = true)
    }

    private data class Screen(
        val viewModel: GameLibraryViewModel,
        val gamesRoot: File,
        val stateRoot: File
    )

    private fun screenOf(client: FakeGameLibraryClient, name: String): Screen {
        val gamesRoot = tempFolder.newFolder("games-$name")
        val stateRoot = tempFolder.newFolder("state-$name")
        val viewModel =
            GameLibraryViewModel(GameLibraryController(client), gamesRoot, stateRoot)
        return Screen(viewModel, gamesRoot, stateRoot)
    }

    @Test
    fun refreshShowsWhatTheListSaysIsPublished() {
        val client = FakeGameLibraryClient()
        client.listResponse = listEnvelope("3ds-test-title-a", "3ds-test-title-b")
        client.planResponses["3ds-test-title-a"] =
            planEnvelope("3ds-test-title-a", 10L, 10L, 1L)
        client.planResponses["3ds-test-title-b"] =
            planEnvelope("3ds-test-title-b", 20L, 20L, 1L)
        val (viewModel, _, _) = screenOf(client, "list")

        val ui = viewModel.refresh()

        assertEquals(listOf("3ds-test-title-a", "3ds-test-title-b"), ui.entries.map { it.appId })
        assertEquals("3ds-test-title-a", ui.entries[0].title)
        assertEquals(20L, ui.entries[1].totalBytes)
        assertEquals(GameInstallStatus.NOT_INSTALLED, ui.entries[1].status)
        assertNull(ui.listNotice)
    }

    @Test
    fun anIdFromTheListThatIsNotAGameIdNeverBecomesAPath() {
        val client = FakeGameLibraryClient()
        client.listResponse = listEnvelope("../escape", "other-app", "3ds-A/b", "3ds-ok")
        client.planResponses["3ds-ok"] = planEnvelope("3ds-ok", 10L, 10L, 1L)
        val (viewModel, _, _) = screenOf(client, "ids")

        assertEquals(listOf("3ds-ok"), viewModel.refresh().entries.map { it.appId })
        assertEquals(1, client.planCalls)
    }

    @Test
    fun aCloudThatDidNotAnswerOrWantsSignInIsNamedBesideTheOthersGames() {
        val client = FakeGameLibraryClient()
        client.listResponse = listEnvelope(
            "3ds-test-title-a",
            unreachable = listOf("nextcloud"),
            reauthNeeded = listOf("gdrive")
        )
        client.planResponses["3ds-test-title-a"] =
            planEnvelope("3ds-test-title-a", 10L, 10L, 1L)
        val (viewModel, _, _) = screenOf(client, "partial")

        val ui = viewModel.refresh()

        assertEquals(1, ui.entries.size)
        assertEquals(
            GameLibraryWords.cloudUnreachable("Nextcloud") + "\n" +
                GameLibraryWords.cloudNeedsSignIn("Google Drive"),
            ui.listNotice
        )
    }

    @Test
    fun installedGamesStayListedAndRemovableWhenTheListCannotBeFetched() {
        val client = FakeGameLibraryClient()
        client.listResponse = errorEnvelope("server_unreachable", "retryable", "offline")
        val (viewModel, gamesRoot, stateRoot) = screenOf(client, "offline")
        installedHere(client, gamesRoot, stateRoot, "3ds-test-title-a")
        // A folder of the player's own, which the library has no record of, is not offered.
        File(gamesRoot, "3ds-my-own-roms").mkdirs()

        val ui = viewModel.refresh()

        val entry = ui.entries.single()
        assertEquals("3ds-test-title-a", entry.appId)
        assertEquals(GameInstallStatus.INSTALLED, entry.status)
        assertNull(entry.errorMessage)
        assertEquals("Nothing is asked of the cloud per game", 0, client.planCalls)
        assertEquals(GameLibraryWords.listError("server_unreachable", "retryable"), ui.listNotice)

        assertTrue(viewModel.remove(entry.appId) is GameRemoveResult.Removed)
        assertTrue(viewModel.refresh().entries.isEmpty())
        assertTrue(File(gamesRoot, "3ds-my-own-roms").isDirectory)
    }

    @Test
    fun anInstalledGameTheListLacksStaysListed() {
        val client = FakeGameLibraryClient()
        client.listResponse =
            listEnvelope("3ds-test-title-b", unreachable = listOf("dropbox"))
        client.planResponses["3ds-test-title-b"] =
            planEnvelope("3ds-test-title-b", 10L, 10L, 1L)
        val (viewModel, gamesRoot, stateRoot) = screenOf(client, "mixed")
        installedHere(client, gamesRoot, stateRoot, "3ds-test-title-a")

        val ui = viewModel.refresh()

        assertEquals(listOf("3ds-test-title-a", "3ds-test-title-b"), ui.entries.map { it.appId })
        assertEquals(GameInstallStatus.INSTALLED, ui.entries[0].status)
        assertEquals(1, client.planCalls)
    }

    @Test
    fun listErrorsSayWhatThePlayerCanDo() {
        assertEquals(
            "Sign in again in Save sync to see your games.",
            GameLibraryWords.listError("reauth_needed", "reauth_needed")
        )
        assertEquals(
            "Could not reach your cloud right now. Try again in a moment.",
            GameLibraryWords.listError("server_unreachable", "retryable")
        )
        assertEquals(
            "Could not check published games. Try again.",
            GameLibraryWords.listError("protocol", "fatal")
        )
    }

    @Test
    fun anUnreadableListIsAnErrorAndNotAnEmptyLibrary() {
        val client = FakeGameLibraryClient()
        val (viewModel, _, _) = screenOf(client, "unreadable")
        for (line in listOf("", "not json", """{"ok":true,"command":"game-files-list"}""")) {
            client.listResponse = line
            assertEquals(
                GameLibraryWords.listError("unreadable", "fatal"),
                viewModel.refresh().listNotice
            )
        }
    }

    private companion object {
        fun listEnvelope(
            vararg appIds: String,
            unreachable: List<String> = emptyList(),
            reauthNeeded: List<String> = emptyList()
        ): String {
            fun strings(items: List<String>) = items.joinToString(",") { "\"$it\"" }
            val games = appIds.joinToString(",") {
                """{"app_id":"$it","clouds":["dropbox"]}"""
            }
            return """{"ok":true,"command":"game-files-list","data":{"games":[$games],""" +
                """"unreachable":[${strings(unreachable)}],""" +
                """"reauth_needed":[${strings(reauthNeeded)}]}}"""
        }

        fun planEnvelope(
            appId: String,
            bytesTotal: Long,
            bytesToFetch: Long,
            filesMissing: Long,
            bytesPartial: Long = 0L,
            bytesFree: Long? = 1_000_000L
        ): String {
            val freeJson = bytesFree?.toString() ?: "null"
            return """{"ok":true,"command":"game-files-plan","data":{""" +
                """"app_id":"$appId",""" +
                """"remote_root":"game-files/$appId/android",""" +
                """"build_id":"build-1",""" +
                """"files_total":1,""" +
                """"bytes_total":$bytesTotal,""" +
                """"files_present":0,""" +
                """"bytes_present":0,""" +
                """"files_partial":${if (bytesPartial > 0L) 1 else 0},""" +
                """"bytes_partial":$bytesPartial,""" +
                """"files_missing":$filesMissing,""" +
                """"bytes_to_fetch":$bytesToFetch,""" +
                """"conflicts":[],""" +
                """"conflict_count":0,""" +
                """"bytes_free":$freeJson}}"""
        }

        fun installedEnvelope(appId: String, ready: Boolean): String =
            """{"ok":true,"command":"game-files-installed","data":{""" +
                """"app_id":"$appId","ready":$ready,"busy":false,"verified":false}}"""

        fun downloadCompleteEnvelope(appId: String, filesTotal: Long, bytesTotal: Long): String =
            """{"ok":true,"command":"game-files-download","data":{""" +
                """"app_id":"$appId","state":"complete",""" +
                """"files_done":$filesTotal,"files_total":$filesTotal,""" +
                """"bytes_done":$bytesTotal,"bytes_total":$bytesTotal,"current":null}}"""

        fun downloadCancelledEnvelope(appId: String, bytesDone: Long, bytesTotal: Long): String =
            """{"ok":true,"command":"game-files-download","data":{""" +
                """"app_id":"$appId","state":"cancelled",""" +
                """"files_done":0,"files_total":2,""" +
                """"bytes_done":$bytesDone,"bytes_total":$bytesTotal,"current":"part.bin"}}"""

        fun errorEnvelope(code: String, errorClass: String, message: String): String =
            """{"ok":false,"command":"game-files","error":{""" +
                """"code":"$code","class":"$errorClass","message":"$message"}}"""
    }
}
