// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file.
//
// Synthetic files, an invented title id and an invented device only: no real save, extdata,
// game file or key (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtdataMapTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fs by lazy { FileSaveFs(tmp.root) }
    private val id = "0004000000f0e100"
    private val extId = 0xf0e1L
    private val data = AzaharLayout.dataDir(id)
    private val save = AzaharLayout.saveDir(id)
    private val ext = "${AzaharLayout.EXTDATA_ROOT}/0000F0E1"

    private val metadata = ByteArray(16) { it.toByte() }
    private val extMetadata = ByteArray(16) { (it + 100).toByte() }
    private val icon = ByteArray(64) { 7 }
    private val main = "synthetic main save".toByteArray()
    private val a = "synthetic extdata a".toByteArray()
    private val b = ByteArray(1000) { (it % 13).toByte() }

    private fun put(rel: String, bytes: ByteArray) {
        File(tmp.root, rel).also {
            it.parentFile!!.mkdirs()
            it.writeBytes(bytes)
        }
    }

    private fun file(rel: String) = File(tmp.root, rel)

    private fun hash(bytes: ByteArray) = SaveMap.sha256(bytes.inputStream())

    private fun incoming(path: String, bytes: ByteArray) =
        IncomingFile(path, bytes.size.toLong(), hash(bytes)) { bytes.inputStream() }

    /** A title as Azahar leaves it after a boot that made its save and its extdata. */
    private fun formattedTitle() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        put("$ext/metadata", extMetadata)
        put("$ext/icon", icon)
        put("$ext/user/local-only.dat", byteArrayOf(1))
        put("$ext/boss/spotpass.bin", byteArrayOf(2))
    }

    private val pulled get() = listOf(
        incoming("savedata/main", main),
        incoming("extdata/0000f0e1/a.dat", a),
        incoming("extdata/0000f0e1/sub/b.dat", b)
    )

    @Test
    fun extdataIdComesFromTheTitleIdAndSharedIdsAreRefused() {
        assertEquals(extId, AzaharLayout.defaultExtdataId(id))
        assertEquals(0x1234L, AzaharLayout.defaultExtdataId("0004000000123400"))
        assertNull(AzaharLayout.defaultExtdataId("0004000000000042"))
        assertEquals("0000f0e1", AzaharLayout.extdataKey(extId))
        listOf(0L, -1L, 0xF000000BL, 0xF000000EL, 0xFFFFFFFFL, 0x1_0000_0000L).forEach { bad ->
            assertThrows(LayoutException::class.java) { AzaharLayout.requireExtdataId(bad) }
        }
        put("${AzaharLayout.EXTDATA_ROOT}/F000000B/user/shared.dat", a)
        assertThrows(LayoutException::class.java) { SaveMap.localSave(fs, id, listOf(0xF000000BL)) }
    }

    @Test
    fun saveSetHoldsSaveAndExtdataUnderSeparatePrefixes() {
        formattedTitle()
        put("$save/main", main)
        put("$ext/user/a.dat", a)
        put("$ext/user/sub/b.dat", b)
        file("$ext/user/local-only.dat").delete()
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertEquals(
            listOf("extdata/0000f0e1/a.dat", "extdata/0000f0e1/sub/b.dat", "savedata/main"),
            local.saveSet.files.map { it.path }
        )
        assertEquals(listOf(hash(a), hash(b), hash(main)), local.saveSet.files.map { it.sha256 })
        assertTrue(local.hasMetadata)
        assertTrue(local.extdataFormatted)
    }

    @Test
    fun extdataFolderIsFoundWhateverItsCase() {
        put("$save/main", main)
        put("${AzaharLayout.EXTDATA_ROOT}/0000f0e1/user/a.dat", a)
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertEquals(
            listOf("extdata/0000f0e1/a.dat", "savedata/main"),
            local.saveSet.files.map { it.path }
        )
        assertFalse(local.extdataFormatted)
    }

    @Test
    fun aTitleWithoutExtdataYieldsItsSaveAlone() {
        put("$save/main", main)
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertEquals(listOf("savedata/main"), local.saveSet.files.map { it.path })
        assertFalse(file(AzaharLayout.EXTDATA_ROOT).exists())

        put("$ext/user/a.dat", a)
        val noExt = SaveMap.localSave(fs, id, extdataIds = emptyList()) as LocalSave.Present
        assertEquals(listOf("savedata/main"), noExt.saveSet.files.map { it.path })
    }

    @Test
    fun extdataWithoutASaveIsNoSaveSet() {
        put("$ext/metadata", extMetadata)
        put("$ext/user/a.dat", a)
        assertEquals(LocalSave.Empty, SaveMap.localSave(fs, id))
    }

    @Test
    fun incomingExtdataPathsAreCheckedLikeSavePaths() {
        AzaharLayout.requireSafeRelative("extdata/0000f0e1/a.dat")
        AzaharLayout.requireSafeRelative("extdata/0000f0e1/sub/b.dat")
        listOf(
            "extdata/",
            "extdata/0000f0e1",
            "extdata/0000f0e1/",
            "extdata/0000F0E1/a.dat",
            "extdata/f0e1/a.dat",
            "extdata/00000000/a.dat",
            "extdata/f000000b/a.dat",
            "extdata/0000f0e1/../../x",
            "extdata/0000f0e1/./a",
            "extdata/0000f0e1/.save-relay-part",
            "extdata/0000f0e1\\a",
            "/extdata/0000f0e1/a"
        ).forEach { bad ->
            assertThrows(LayoutException::class.java) { AzaharLayout.requireSafeRelative(bad) }
        }
    }

    @Test
    fun matchesTheConsoleSnapshotWithExtdata() {
        val snapshot = RelayRevision.fromJson(
            """
            {"format": 1, "game": "3ds-$id", "revision": 2, "device": "example-console",
             "time": "2026-12-05T20:15:00Z", "entry": "20261205T201500Z-example-console",
             "files": [
               {"path": "extdata/0000f0e1/a.dat", "size": ${a.size}, "mtime": 1,
                "sha256": "${hash(a)}"},
               {"path": "extdata/0000f0e1/sub/b.dat", "size": ${b.size}, "mtime": 1,
                "sha256": "${hash(b)}"},
               {"path": "savedata/main", "size": ${main.size}, "mtime": 1,
                "sha256": "${hash(main)}"}
             ]}
            """.trimIndent()
        )
        put("$save/main", main)
        put("$ext/user/a.dat", a)
        put("$ext/user/sub/b.dat", b)
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertTrue(local.saveSet.sameContent(snapshot.saveSet()))
    }

    @Test
    fun pullReplacesUserFilesAndKeepsMetadataIconAndBoss() {
        formattedTitle()
        SaveMap.writeSave(fs, id, pulled)
        assertArrayEquals(main, file("$save/main").readBytes())
        assertArrayEquals(a, file("$ext/user/a.dat").readBytes())
        assertArrayEquals(b, file("$ext/user/sub/b.dat").readBytes())
        assertFalse(file("$ext/user/local-only.dat").exists())
        assertArrayEquals(metadata, file("$data/${AzaharLayout.METADATA_FILE}").readBytes())
        assertArrayEquals(extMetadata, file("$ext/metadata").readBytes())
        assertArrayEquals(icon, file("$ext/icon").readBytes())
        assertArrayEquals(byteArrayOf(2), file("$ext/boss/spotpass.bin").readBytes())
        assertEquals(listOf("boss", "icon", "metadata", "user"), file(ext).list()!!.sorted())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun withNoExtdataFolderTheSaveIsWrittenAndTheExtdataWaits() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        val result = SaveMap.writeSave(fs, id, pulled)
        assertEquals(extId, result.extdataPendingId)
        assertTrue(result.note("Example Game")!!.contains("Start Example Game"))
        assertArrayEquals(main, file("$save/main").readBytes())
        assertFalse(file(AzaharLayout.EXTDATA_ROOT).exists())

        // The pending copy is this device's extdata until it is written, so a push keeps it.
        val waiting = SaveMap.localSave(fs, id) as LocalSave.Present
        assertTrue(waiting.extdataPending)
        assertFalse(waiting.extdataFormatted)
        assertEquals(
            listOf("extdata/0000f0e1/a.dat", "extdata/0000f0e1/sub/b.dat", "savedata/main"),
            waiting.saveSet.files.map { it.path }
        )
        assertEquals(listOf(hash(a), hash(b), hash(main)), waiting.saveSet.files.map { it.sha256 })

        // Still no folder, then a folder without its metadata: it keeps waiting.
        assertFalse(SaveMap.retryPendingExtdata(fs, id))
        put("$ext/user/game-made.dat", byteArrayOf(3))
        assertFalse(SaveMap.retryPendingExtdata(fs, id))
        assertArrayEquals(byteArrayOf(3), file("$ext/user/game-made.dat").readBytes())

        // The game has made its extdata: the next sync writes the pending copy.
        put("$ext/metadata", extMetadata)
        put("$ext/icon", icon)
        assertTrue(SaveMap.retryPendingExtdata(fs, id))
        assertArrayEquals(a, file("$ext/user/a.dat").readBytes())
        assertArrayEquals(b, file("$ext/user/sub/b.dat").readBytes())
        assertFalse(file("$ext/user/game-made.dat").exists())
        assertArrayEquals(extMetadata, file("$ext/metadata").readBytes())
        assertArrayEquals(icon, file("$ext/icon").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
        assertEquals(listOf("icon", "metadata", "user"), file(ext).list()!!.sorted())
        val done = SaveMap.localSave(fs, id) as LocalSave.Present
        assertFalse(done.extdataPending)
        assertTrue(done.saveSet.sameContent(waiting.saveSet))
        assertFalse(SaveMap.retryPendingExtdata(fs, id))
    }

    @Test
    fun aPendingPullIsStillWholeOrNothing() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        val bad = IncomingFile("extdata/0000f0e1/a.dat", a.size.toLong(), hash(b)) {
            a.inputStream()
        }
        assertThrows(SaveWriteException::class.java) {
            SaveMap.writeSave(fs, id, listOf(incoming("savedata/main", main), bad))
        }
        assertArrayEquals("local".toByteArray(), file("$save/main").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun aLaterPullIntoTheMadeFolderDropsTheStalePendingCopy() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        SaveMap.writeSave(fs, id, pulled)
        put("$ext/metadata", extMetadata)
        val newer = "newer extdata".toByteArray()
        SaveMap.writeSave(
            fs,
            id,
            listOf(incoming("savedata/main", main), incoming("extdata/0000f0e1/a.dat", newer))
        )
        assertArrayEquals(newer, file("$ext/user/a.dat").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
        assertFalse(SaveMap.retryPendingExtdata(fs, id))
        assertArrayEquals(newer, file("$ext/user/a.dat").readBytes())
    }

    @Test
    fun anExtdataFolderWithoutMetadataIsRefused() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        put("$ext/user/old.dat", byteArrayOf(5)) // a folder copied in by hand, no metadata
        val e = assertThrows(ExtdataNotCreatedException::class.java) {
            SaveMap.writeSave(fs, id, pulled)
        }
        assertEquals(extId, e.extdataId)
        assertArrayEquals(byteArrayOf(5), file("$ext/user/old.dat").readBytes())
        assertArrayEquals("local".toByteArray(), file("$save/main").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun anotherTitlesOrSharedExtdataIsRefused() {
        formattedTitle()
        listOf(
            listOf(incoming("savedata/main", main), incoming("extdata/0000abcd/a.dat", a)),
            listOf(incoming("savedata/main", main), incoming("extdata/f000000b/a.dat", a))
        ).forEach { files ->
            assertThrows(Exception::class.java) { SaveMap.writeSave(fs, id, files) }
        }
        assertThrows(SaveWriteException::class.java) {
            SaveMap.writeSave(fs, id, pulled, extdataIds = emptyList())
        }
        assertArrayEquals("local".toByteArray(), file("$save/main").readBytes())
        assertArrayEquals(byteArrayOf(1), file("$ext/user/local-only.dat").readBytes())
    }

    @Test
    fun aPullWithoutExtdataLeavesLocalExtdataAlone() {
        formattedTitle()
        SaveMap.writeSave(fs, id, listOf(incoming("savedata/main", main)))
        assertArrayEquals(main, file("$save/main").readBytes())
        assertArrayEquals(byteArrayOf(1), file("$ext/user/local-only.dat").readBytes())
    }

    @Test
    fun recoverFinishesACommittedPullAndUndoesAnUncommittedOne() {
        formattedTitle()
        put("$data/00000001${SaveMap.STAGING_SUFFIX}/main", main)
        put("$ext/user${SaveMap.STAGING_SUFFIX}/a.dat", a)
        put("$data/${SaveMap.COMMIT_NAME}", ByteArray(0))
        // Cut short after the save was swapped in but before the extdata was.
        file(save).renameTo(file("$data/00000001${SaveMap.REPLACED_SUFFIX}"))
        file("$data/00000001${SaveMap.STAGING_SUFFIX}").renameTo(file(save))
        SaveMap.recover(fs, id)
        assertArrayEquals(main, file("$save/main").readBytes())
        assertEquals(listOf("a.dat"), file("$ext/user").list()!!.toList())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
        assertEquals(listOf("boss", "icon", "metadata", "user"), file(ext).list()!!.sorted())

        // A committed pull into the pending folder is finished too.
        file(ext).deleteRecursively()
        put("$data/${SaveMap.PENDING_NAME}${SaveMap.STAGING_SUFFIX}/0000f0e1/a.dat", a)
        put("$data/${SaveMap.COMMIT_NAME}", ByteArray(0))
        SaveMap.recover(fs, id)
        assertArrayEquals(a, file("$data/${SaveMap.PENDING_NAME}/0000f0e1/a.dat").readBytes())
        assertEquals(
            listOf("00000001", "00000001.metadata", SaveMap.PENDING_NAME),
            file(data).list()!!.sorted()
        )
        formattedTitle()
        file("$ext/user/local-only.dat").delete()
        put("$ext/user/a.dat", a)

        // Without the mark, a half-staged pull is thrown away and the old copy put back.
        file("$ext/user").renameTo(file("$ext/user${SaveMap.REPLACED_SUFFIX}"))
        put("$ext/user${SaveMap.STAGING_SUFFIX}/half.dat", b)
        SaveMap.recover(fs, id)
        assertEquals(listOf("a.dat"), file("$ext/user").list()!!.toList())
        assertEquals(listOf("boss", "icon", "metadata", "user"), file(ext).list()!!.sorted())
    }

    @Test
    fun partialRollbackDeletesNewlyCreatedPendingExtdata() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        var failOnce = true
        val failingFs = object : SaveFs by fs {
            override fun deleteTree(path: String) {
                if (failOnce && path == "$data/${SaveMap.COMMIT_NAME}") {
                    failOnce = false
                    throw IllegalStateException("cut short after swap")
                }
                fs.deleteTree(path)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            SaveMap.writeSave(failingFs, id, pulled)
        }
        assertArrayEquals("local".toByteArray(), file("$save/main").readBytes())
        assertFalse(file("$data/${SaveMap.PENDING_NAME}").exists())
        assertTrue(SaveMap.pendingIds(fs, id).isEmpty())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun partialRollbackPreservesPreExistingPendingExtdata() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "local".toByteArray())
        val previousPending = "previous pending extdata".toByteArray()
        put("$data/${SaveMap.PENDING_NAME}/0000f0e1/a.dat", previousPending)
        var failOnce = true
        val failingFs = object : SaveFs by fs {
            override fun deleteTree(path: String) {
                if (failOnce && path == "$data/${SaveMap.COMMIT_NAME}") {
                    failOnce = false
                    throw IllegalStateException("cut short after swap")
                }
                fs.deleteTree(path)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            SaveMap.writeSave(failingFs, id, pulled)
        }
        assertArrayEquals("local".toByteArray(), file("$save/main").readBytes())
        assertArrayEquals(
            previousPending,
            file("$data/${SaveMap.PENDING_NAME}/0000f0e1/a.dat").readBytes()
        )
        assertEquals(
            listOf("00000001", "00000001.metadata", SaveMap.PENDING_NAME),
            file(data).list()!!.sorted()
        )
    }
}
