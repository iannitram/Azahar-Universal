// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file. Portions copyright the Tandem contributors
// (https://github.com/YoruDev-Ryland/Tandem), used under Tandem's GPL-3.0 licence.
//
// Modelled on Tandem's
// android/app/src/test/kotlin/dev/tandem/app/modules/azahar/AzaharModuleTest.kt
// at commit 2459b0a0b70b493a44a967e7da52208adc001fd9 (GPL-3.0). Synthetic files and invented
// title ids only: no real save, game file or key (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AzaharLayoutTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fs by lazy { FileSaveFs(tmp.root) }
    private val zeros = "sdmc/Nintendo 3DS/${"0".repeat(32)}/${"0".repeat(32)}"

    private fun put(rel: String, bytes: ByteArray = byteArrayOf(1, 2, 3)) {
        File(tmp.root, rel).also { it.parentFile!!.mkdirs() }.writeBytes(bytes)
    }

    @Test
    fun pathsMatchAzahar() {
        val dir = "$zeros/title/00040000/0017e100/data"
        assertEquals(dir, AzaharLayout.dataDir("000400000017E100"))
        assertEquals("$dir/00000001", AzaharLayout.saveDir("000400000017e100"))
        assertEquals(
            "$zeros/title/00040000/0017e100/data/00000001.metadata",
            AzaharLayout.metadataPath("000400000017e100")
        )
        assertEquals("3ds-000400000017e100", AzaharLayout.relayGame("000400000017E100"))
        assertEquals("000400000017e100", AzaharLayout.titleId(0x000400000017E100L))
    }

    @Test
    fun refusesBadTitleIds() {
        val bad = listOf(
            "../../x",
            "0004000000",
            "000400000017E10G",
            "000400000017e100\n",
            "0004000e0017e100",
            "0004008c0017e100",
            ""
        )
        bad.forEach { id ->
            assertThrows(LayoutException::class.java) { AzaharLayout.dataDir(id) }
        }
    }

    @Test
    fun listsSaveFilesButNotMetadata() {
        put("$zeros/title/00040000/0017e100/data/00000001/main")
        put("$zeros/title/00040000/0017e100/data/00000001/sub/x.bin")
        put("$zeros/title/00040000/0017e100/data/00000001.metadata", ByteArray(16))
        put("$zeros/title/00040000/0017e100/content/00000000.app")
        put("$zeros/title/00040000/0017e200/content/00000000.app") // installed, never saved
        val s = AzaharLayout.saveFolders(fs).single()
        assertEquals("000400000017e100", s.titleId)
        assertEquals("3ds-000400000017e100", s.relayGame)
        assertEquals("$zeros/title/00040000/0017e100/data/00000001", s.saveDir)
        assertEquals(listOf("main", "sub/x.bin"), s.files)
        assertTrue(s.hasMetadata)
    }

    @Test
    fun missingOrEmptySaveIsNullAndNotCreated() {
        assertNull(AzaharLayout.saveFolder(fs, "000400000017e300"))
        assertEquals(false, File(tmp.root, AzaharLayout.dataDir("000400000017e300")).exists())
        File(tmp.root, AzaharLayout.saveDir("000400000017e400")).mkdirs()
        assertNull(AzaharLayout.saveFolder(fs, "000400000017e400"))
    }

    @Test
    fun onlyTheZeroPairCounts() {
        val other = "sdmc/Nintendo 3DS/${"a".repeat(32)}/${"b".repeat(32)}"
        put("$other/title/00040000/00000001/data/00000001/a")
        put("$zeros/title/00040000/00000002/data/00000001/b")
        assertEquals(listOf("0004000000000002"), AzaharLayout.saveFolders(fs).map { it.titleId })
    }

    @Test
    fun incomingPathsAreChecked() {
        AzaharLayout.requireSafeRelative("savedata/main")
        AzaharLayout.requireSafeRelative("savedata/sub/x.bin")
        AzaharLayout.requireSafeRelative("savedata/My Save (1) [v2], #3!.bin")
        listOf(
            "savedata/caf\u00e9.bin",
            "savedata/\u30bb\u30fc\u30d6.bin",
            "savedata/a\tb",
            "savedata/a\nb",
            "savedata/a\u007fb",
            "",
            "/abs",
            "savedata",
            "savedata/",
            "savedata//a",
            "savedata/../../x",
            "savedata/./a",
            "savedata/\u0000",
            "savedata/.save-relay-part",
            "00000001/main",
            "00000001.metadata",
            "savedata/00000001.metadata/../x",
            "other/file",
            "..",
            "savedata\\a"
        ).forEach { bad ->
            assertThrows(LayoutException::class.java) { AzaharLayout.requireSafeRelative(bad) }
        }
    }
}

/** SaveFs over a plain folder, for tests. */
class FileSaveFs(private val root: File) : SaveFs {
    private fun f(path: String) = File(root, path)
    override fun exists(path: String) = f(path).exists()
    override fun isDirectory(path: String) = f(path).isDirectory
    override fun list(path: String): List<String> = f(path).list()?.sorted() ?: emptyList()
    override fun size(path: String) = f(path).length()
    override fun lastModifiedMillis(path: String) = f(path).lastModified()
    override fun openInput(path: String): InputStream = f(path).inputStream()
    override fun openOutput(path: String): OutputStream =
        f(path).also { it.parentFile!!.mkdirs() }.outputStream()

    override fun rename(path: String, newName: String) {
        val from = f(path)
        if (!from.renameTo(File(from.parentFile, newName))) throw FileNotFoundException(path)
    }

    override fun deleteTree(path: String) {
        f(path).deleteRecursively()
    }
}
