// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).
//
// Newest wins on a conflict, the other copy kept as a backup, and the backups restored. Synthetic
// files, an invented title id and invented devices only (M14).

package org.citra.citra_emu.saverelay

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveBackupsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val user by lazy { tmp.newFolder("user") }
    private val work by lazy { tmp.newFolder("work") }
    private val fs by lazy { FileSaveFs(user) }

    private val id = "0004000000f0e100"
    private val extId = 0xf0e1L
    private val title = SyncTitle(id, "Example Game", listOf(extId))
    private val data = AzaharLayout.dataDir(id)
    private val save = AzaharLayout.saveDir(id)
    private val ext = "${AzaharLayout.EXTDATA_ROOT}/0000F0E1"

    private val service = FakeService()
    private val relay = FakeRelay(service)
    private val engine by lazy {
        SyncEngine(relay, fs, work, conflicts = ConflictRule.NEWEST_WINS)
    }

    private fun put(rel: String, bytes: ByteArray) {
        File(user, rel).also {
            it.parentFile!!.mkdirs()
            it.writeBytes(bytes)
        }
    }

    private fun read(rel: String) = File(user, rel).readBytes()

    private fun bootedOnce() {
        put("$data/${AzaharLayout.METADATA_FILE}", ByteArray(16) { it.toByte() })
        put("$save/main", "fresh empty save".toByteArray())
        put("$ext/metadata", ByteArray(16) { (it + 1).toByte() })
        put("$ext/icon", ByteArray(8) { 3 })
    }

    /**
     * The state every test starts from: the console has pushed a save, this device has synced it
     * and then changed its own save, and the console pushed again, so both sides changed since
     * this device's last sync. The tablet's copy is "tablet change 2".
     */
    private fun bothChanged(console: ByteArray = "console change".toByteArray()) {
        service.pushFrom(
            "console",
            mapOf(
                "savedata/main" to "console rev 1".toByteArray(),
                "extdata/0000f0e1/a.dat" to ByteArray(4)
            )
        )
        bootedOnce()
        engine.launch(title, FakePrompter())
        put("$save/main", "tablet change".toByteArray())
        engine.quit(title)
        service.pushFrom(
            "console",
            mapOf("savedata/main" to console, "extdata/0000f0e1/a.dat" to ByteArray(4))
        )
        put("$save/main", "tablet change 2".toByteArray())
    }

    @Test
    fun newerLocalWinsAndTheServiceCopyIsKeptAsABackup() {
        bothChanged()
        relay.localSavedAt = service.now + 1000
        val backupsBefore = service.backups.size
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertEquals("pushed", launch.outcome)
        assertEquals(0, ui.conflictAsked)
        assertArrayEquals(
            "tablet change 2".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertArrayEquals(
            "console change".toByteArray(),
            service.backups[backupsBefore].files["savedata/main"]
        )
        assertTrue(ui.notices.contains(Words.conflictKept(title.name, keptLocal = true)))
    }

    @Test
    fun newerServiceWinsAndTheLocalCopyIsKeptAsABackup() {
        bothChanged()
        relay.localSavedAt = service.now - 1000
        val backupsBefore = service.backups.size
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertEquals("pulled", launch.outcome)
        assertEquals(0, ui.conflictAsked)
        assertArrayEquals("console change".toByteArray(), read("$save/main"))
        assertArrayEquals(
            "tablet change 2".toByteArray(),
            service.backups[backupsBefore].files["savedata/main"]
        )
        assertTrue(ui.notices.contains(Words.conflictKept(title.name, keptLocal = false)))
    }

    @Test
    fun aTieGoesToTheServiceCopy() {
        bothChanged()
        relay.localSavedAt = service.now
        val ui = FakePrompter()

        assertEquals("pulled", engine.launch(title, ui).outcome)
        assertArrayEquals("console change".toByteArray(), read("$save/main"))
        assertTrue(
            ui.notices.contains(Words.conflictKept(title.name, keptLocal = false, tied = true))
        )
        assertFalse(ui.notices.any { it.contains("is newer") })
    }

    @Test
    fun anUnparseableTimestampKeepsTheServiceCopyWithoutSayingNewer() {
        bothChanged()
        relay.localSavedAt = service.now + 1000
        val brokenTimeRelay = object : RelayClient by relay {
            override fun pull(manifestJson: String, savesDir: String, resolve: String?): String {
                val raw = relay.pull(manifestJson, savesDir, resolve)
                return if (resolve == null) {
                    raw.replace(service.stamp(service.current!!.time), "not a time")
                } else {
                    raw
                }
            }
        }
        val badTimeEngine =
            SyncEngine(brokenTimeRelay, fs, work, conflicts = ConflictRule.NEWEST_WINS)
        val ui = FakePrompter()

        assertEquals("pulled", badTimeEngine.launch(title, ui).outcome)
        assertArrayEquals("console change".toByteArray(), read("$save/main"))
        assertTrue(
            ui.notices.contains(Words.conflictKept(title.name, keptLocal = false, tied = true))
        )
        assertFalse(ui.notices.any { it.contains("is newer") })
    }

    @Test
    fun conflictTieDetectionHandlesOffsetsAndUnparseableTimes() {
        val utc = RelaySide("console", "2026-12-14T15:31:12Z", 3L)
        val offsetSame = RelaySide("tablet", "2026-12-14T08:31:12-07:00", 2L)
        val later = RelaySide("tablet", "2026-12-14T16:00:00Z", 2L)
        val invalid = RelaySide("tablet", "not a time", 2L)

        assertTrue(Conflict.isTieOrUnparseable(utc, offsetSame))
        assertTrue(Conflict.isTieOrUnparseable(utc, invalid))
        assertTrue(Conflict.isTieOrUnparseable(null, later))
        assertFalse(Conflict.isTieOrUnparseable(utc, later))
        assertTrue(Words.conflictKept(title.name, keptLocal = false).contains("is newer"))
        assertFalse(
            Words.conflictKept(title.name, keptLocal = false, tied = true).contains("is newer")
        )
    }

    @Test
    fun equalContentOnBothSidesIsNotAConflict() {
        bothChanged(console = "tablet change 2".toByteArray())
        val backupsBefore = service.backups.size
        val ui = FakePrompter()

        val launch = engine.launch(title, ui)

        assertEquals("adopted", launch.outcome)
        assertEquals(0, ui.conflictAsked)
        assertEquals(backupsBefore, service.backups.size)
        assertFalse(ui.notices.any { it.startsWith("Both changed") })
    }

    @Test
    fun aBackupIsListedAndRestoredAndTheReplacedSaveIsKeptInTurn() {
        bothChanged()
        relay.localSavedAt = service.now - 1000
        val backupEntry = "b${service.backups.size}"
        engine.launch(title, FakePrompter())
        assertArrayEquals("console change".toByteArray(), read("$save/main"))

        val backups = engine.backups(title)!!
        val kept = backups.single { it.entry == backupEntry }
        assertEquals("tablet", kept.device)
        assertFalse(backups.any { it.entry == "current" })

        val ui = FakePrompter()
        assertTrue(engine.restoreBackup(title, kept.entry, ui))

        assertArrayEquals("tablet change 2".toByteArray(), read("$save/main"))
        assertArrayEquals(
            "tablet change 2".toByteArray(),
            service.current!!.files["savedata/main"]
        )
        assertTrue(
            service.backups.any {
                it.files["savedata/main"]?.contentEquals("console change".toByteArray()) == true
            }
        )
        assertTrue(ui.notices.contains(Words.restored(title.name)))
    }

    @Test
    fun aRestoreSaveRefusedLeavesTheSaveHereUnchanged() {
        bothChanged()
        engine.launch(title, FakePrompter())
        val before = read("$save/main")
        val ui = FakePrompter()

        assertFalse(engine.restoreBackup(title, "b999", ui))

        assertArrayEquals(before, read("$save/main"))
        assertEquals(1, ui.notices.size)
        assertTrue(ui.notices.single().startsWith("Couldn't restore"))
    }

    @Test
    fun backupLabelNormalizesRfc3339OffsetsAndHandlesBlankFields() {
        assertEquals(
            "tablet, 2026-12-14 11:00:00 UTC",
            Backup("b1", "tablet", "2026-12-14T11:00:00Z").label()
        )
        assertEquals(
            "tablet, 2026-12-14 18:00:00 UTC",
            Backup("b2", "tablet", "2026-12-14T11:00:00-07:00").label()
        )
        assertEquals(
            "console, 2026-12-14 16:30:00 UTC",
            Backup("b3", "console", "2026-12-14T18:30:00+02:00").label()
        )
        assertEquals(
            "2026-12-14 11:00:00 UTC",
            Backup("b4", "", "2026-12-14T11:00:00Z").label()
        )
        assertEquals("tablet", Backup("b5", "tablet", "").label())
        assertEquals("tablet, not a time", Backup("b6", "tablet", "not a time").label())
        assertEquals("b7", Backup("b7", "", "").label())
    }

    @Test
    fun backupListCapsAtTenNewestBackups() {
        repeat(13) { i ->
            service.pushFrom(
                "console",
                mapOf(
                    "savedata/main" to "console rev $i".toByteArray(),
                    "extdata/0000f0e1/a.dat" to ByteArray(4)
                )
            )
        }

        val backups = engine.backups(title)!!

        assertEquals(BackupList.MAX_BACKUPS, backups.size)
        assertEquals((11 downTo 2).map { "b$it" }, backups.map { it.entry })
        assertFalse(backups.any { it.entry == "current" })
    }
}
