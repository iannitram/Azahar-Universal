// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file.
//
// Synthetic files, an invented title id and an invented device only: no real save, game file or
// key (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveMapTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fs by lazy { FileSaveFs(tmp.root) }
    private val id = "0004000000f0e100"
    private val data = AzaharLayout.dataDir(id)
    private val save = AzaharLayout.saveDir(id)

    /** 16 bytes laid out as Azahar's ArchiveFormatInfo; the values are made up. */
    private val metadata: ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x20000).putInt(4).putInt(8).put(1).array()

    private val main = "synthetic main save".toByteArray()
    private val extra = ByteArray(70_000) { (it % 251).toByte() } // spans two 64 KiB reads

    private fun put(rel: String, bytes: ByteArray, mtimeSeconds: Long = 1_700_000_000) {
        File(tmp.root, rel).also {
            it.parentFile!!.mkdirs()
            it.writeBytes(bytes)
            it.setLastModified(mtimeSeconds * 1000)
        }
    }

    private fun file(rel: String) = File(tmp.root, rel)

    private fun hash(bytes: ByteArray) = SaveMap.sha256(bytes.inputStream())

    private fun incoming(path: String, bytes: ByteArray, sha: String = hash(bytes)) =
        IncomingFile(path, bytes.size.toLong(), sha) { bytes.inputStream() }

    /** What the console app would push for the title: a revision in save-relay's format. */
    private val consoleSnapshot = """
        {
          "format": 1,
          "game": "3ds-$id",
          "revision": 3,
          "device": "example-console",
          "time": "2026-12-05T20:15:00Z",
          "entry": "20261205T201500Z-example-console",
          "files": [
            {"path": "savedata/main", "size": ${main.size}, "mtime": 1764965700,
             "sha256": "${hash(main)}"},
            {"path": "savedata/sub/extra.bin", "size": ${extra.size}, "mtime": 1764965700,
             "sha256": "${hash(extra)}"}
          ]
        }
    """.trimIndent()

    @Test
    fun hashIsSaveRelaysSha256() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hash("abc".toByteArray())
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hash(ByteArray(0))
        )
        val set = SaveSet(listOf(FileEntry("savedata/main", 3, 1_700_000_000, hash(byteArrayOf()))))
        assertEquals(
            """{"files":[{"path":"savedata/main","size":3,"mtime":1700000000,""" +
                """"sha256":"${hash(byteArrayOf())}"}]}""",
            set.toJson()
        )
        assertEquals(set, SaveSet.fromJson(set.toJson()))
    }

    @Test
    fun pathsSortByUtf8BytesAsSaveRelayDoes() {
        val fullwidth = "savedata/～" // UTF-8 EF BD 9E
        val emoji = "savedata/😀" // UTF-8 F0 9F 98 80, but UTF-16 D83D < FF5E
        assertTrue(emoji < fullwidth)
        assertEquals(
            listOf(fullwidth, emoji),
            listOf(emoji, fullwidth).sortedWith(SaveMap.pathOrder)
        )
        assertEquals(
            listOf("a", "a/b", "ab"),
            listOf("ab", "a/b", "a").sortedWith(SaveMap.pathOrder)
        )
    }

    @Test
    fun saveFolderMapsFileForFileWithHashes() {
        put("$save/main", main, 1_700_000_001)
        put("$save/sub/extra.bin", extra, 1_700_000_002)
        put("$save/.save-relay-part", byteArrayOf(9))
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        val local = SaveMap.localSave(fs, id.uppercase()) as LocalSave.Present
        assertTrue(local.hasMetadata)
        assertEquals(
            listOf(
                FileEntry("savedata/main", main.size.toLong(), 1_700_000_001, hash(main)),
                FileEntry("savedata/sub/extra.bin", extra.size.toLong(), 1_700_000_002, hash(extra))
            ),
            local.saveSet.files
        )
        assertEquals("3ds-$id", AzaharLayout.relayGame(id))
    }

    @Test
    fun missingOrEmptySaveIsReportedNotCreated() {
        assertEquals(LocalSave.NoFolder, SaveMap.localSave(fs, id))
        assertFalse(file(data).exists())
        file(save).mkdirs()
        assertEquals(LocalSave.Empty, SaveMap.localSave(fs, id))
        put("$save/.save-relay-part", byteArrayOf(1))
        assertEquals(LocalSave.Empty, SaveMap.localSave(fs, id))
    }

    @Test
    fun matchesTheConsoleSnapshot() {
        val snapshot = RelayRevision.fromJson(consoleSnapshot)
        assertEquals(AzaharLayout.relayGame(id), snapshot.game)
        put("$save/main", main)
        put("$save/sub/extra.bin", extra)
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertTrue(local.saveSet.sameContent(snapshot.saveSet()))
        put("$save/main", "changed".toByteArray())
        val changed = SaveMap.localSave(fs, id) as LocalSave.Present
        assertFalse(changed.saveSet.sameContent(snapshot.saveSet()))
    }

    @Test
    fun pullKeepsTheMetadataAndReplacesTheSaveWhole() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "first boot".toByteArray())
        put("$save/only-here", byteArrayOf(7))
        val snapshot = RelayRevision.fromJson(consoleSnapshot)
        val bytes = mapOf("savedata/main" to main, "savedata/sub/extra.bin" to extra)
        SaveMap.writeSave(fs, id, snapshot.files.map { incoming(it.path, bytes.getValue(it.path)) })

        assertArrayEquals(metadata, file("$data/${AzaharLayout.METADATA_FILE}").readBytes())
        assertArrayEquals(main, file("$save/main").readBytes())
        assertArrayEquals(extra, file("$save/sub/extra.bin").readBytes())
        assertFalse(file("$save/only-here").exists())
        assertEquals(
            listOf("00000001", "00000001.metadata"),
            file(data).list()!!.sorted()
        )
        val local = SaveMap.localSave(fs, id) as LocalSave.Present
        assertTrue(local.saveSet.sameContent(snapshot.saveSet()))
    }

    @Test
    fun pullWithoutMetadataIsRefusedAndWritesNothing() {
        val e = assertThrows(SaveNotFormattedException::class.java) {
            SaveMap.writeSave(fs, id, listOf(incoming("savedata/main", main)))
        }
        assertEquals(id, e.titleId)
        assertFalse(file(data).exists())

        put("$save/main", "kept".toByteArray()) // a save copied in by hand, never formatted
        assertThrows(SaveNotFormattedException::class.java) {
            SaveMap.writeSave(fs, id, listOf(incoming("savedata/main", main)))
        }
        assertArrayEquals("kept".toByteArray(), file("$save/main").readBytes())
        assertFalse(file("$data/${AzaharLayout.METADATA_FILE}").exists())
    }

    @Test
    fun badBytesLeaveTheSaveAsItWas() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "old".toByteArray())
        assertThrows(SaveWriteException::class.java) {
            SaveMap.writeSave(fs, id, listOf(incoming("savedata/main", main, hash(extra))))
        }
        assertArrayEquals("old".toByteArray(), file("$save/main").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun badIncomingPathsAreRefusedBeforeAnyWrite() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        listOf(
            emptyList(),
            listOf(incoming("00000001.metadata", ByteArray(16))),
            listOf(incoming("savedata/../00000001.metadata", ByteArray(16))),
            listOf(incoming("savedata/a", main), incoming("savedata/a", main)),
            listOf(incoming("savedata/a", main), incoming("savedata/a/b", main)),
            listOf(incoming("extdata/0000f0e1/a", main)),
            listOf(IncomingFile("savedata/a", 1, "nothex") { main.inputStream() })
        ).forEach { files ->
            assertThrows(Exception::class.java) { SaveMap.writeSave(fs, id, files) }
        }
        assertFalse(file(save).exists())
        assertArrayEquals(metadata, file("$data/${AzaharLayout.METADATA_FILE}").readBytes())
    }

    @Test
    fun recoverPutsBackACutShortSwap() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$data/00000001${SaveMap.REPLACED_SUFFIX}/main", "old".toByteArray())
        put("$data/00000001${SaveMap.STAGING_SUFFIX}/main", "half".toByteArray())
        SaveMap.recover(fs, id)
        assertArrayEquals("old".toByteArray(), file("$save/main").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())

        put("$data/00000001${SaveMap.REPLACED_SUFFIX}/main", "older".toByteArray())
        SaveMap.recover(fs, id)
        assertArrayEquals("old".toByteArray(), file("$save/main").readBytes())
        assertFalse(file("$data/00000001${SaveMap.REPLACED_SUFFIX}").exists())
    }

    @Test
    fun aFailedSwapPutsTheOldSaveBackAtOnce() {
        put("$data/${AzaharLayout.METADATA_FILE}", metadata)
        put("$save/main", "old".toByteArray())
        val failing = object : SaveFs by fs {
            override fun rename(path: String, newName: String) {
                if (path.endsWith(SaveMap.STAGING_SUFFIX)) throw FileNotFoundException(path)
                fs.rename(path, newName)
            }
        }
        assertThrows(FileNotFoundException::class.java) {
            SaveMap.writeSave(failing, id, listOf(incoming("savedata/main", main)))
        }
        assertArrayEquals("old".toByteArray(), file("$save/main").readBytes())
        assertEquals(listOf("00000001", "00000001.metadata"), file(data).list()!!.sorted())
    }

    @Test
    fun relayManifestTakesSaveDataAndExtdata() {
        assertEquals(
            """{"format":"2","id":"3ds-$id","name":"Example","saves":{},""" +
                """"saves_from":"launcher","include":["savedata/**","extdata/**"],""" +
                """"exclude":[],""" +
                """"strict_scope":true}""",
            SaveMap.relayManifestJson(id.uppercase(), "Example")
        )
    }
}
