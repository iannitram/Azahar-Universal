// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#6).
//
// Synthetic times and devices only (M14).

package org.citra.citra_emu.saverelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConflictTest {
    private val server = "2026-12-14T10:00:00Z"
    private val earlier = "2026-12-14T09:00:00Z"
    private val later = "2026-12-14T11:00:00Z"

    private fun side(time: String) = RelaySide("console", time, 3L)

    @Test
    fun theNewerLocalCopyWins() {
        assertEquals(
            SyncEngine.KEEP_LOCAL,
            Conflict.resolve(side(server), RelaySide("tablet", later, null))
        )
    }

    @Test
    fun theNewerServiceCopyWins() {
        assertEquals(
            SyncEngine.KEEP_SERVER,
            Conflict.resolve(side(server), RelaySide("tablet", earlier, null))
        )
    }

    @Test
    fun aTieGoesToTheServiceCopy() {
        assertEquals(
            SyncEngine.KEEP_SERVER,
            Conflict.resolve(side(server), RelaySide("tablet", server, null))
        )
    }

    @Test
    fun anUnreadableTimeGoesToTheServiceCopy() {
        assertEquals(
            SyncEngine.KEEP_SERVER,
            Conflict.resolve(side("not a time"), RelaySide("tablet", later, null))
        )
        assertEquals(SyncEngine.KEEP_SERVER, Conflict.resolve(null, null))
    }

    @Test
    fun whitespacePaddedTimestampsResolveCorrectly() {
        assertEquals(
            SyncEngine.KEEP_LOCAL,
            Conflict.resolve(side("  $server  "), RelaySide("tablet", " $later\n", null))
        )
        assertEquals(
            SyncEngine.KEEP_SERVER,
            Conflict.resolve(side(" $later "), RelaySide("tablet", " $server ", null))
        )
    }

    @Test
    fun backupsAreReadNewestFirstWithoutTheCurrentSave() {
        val line = """{"ok":true,"command":"history","data":{"game":"3ds-0004000000f0e100",""" +
            """"current":"current","entries":[""" +
            """{"entry":"current","device":"console","time":"$server",""" +
            """"current":true,"card":null},""" +
            """{"entry":"b2","device":"tablet","time":"$later","current":false,""" +
            """"card":{"format":1,"device":"tablet","time":"$later","place":"Chapter 1"}},""" +
            """{"entry":"b1","device":"console","time":"$earlier","current":false,"card":null}""" +
            "]}}"

        val backups = BackupList.parse(line)!!

        assertEquals(listOf("b2", "b1"), backups.map { it.entry })
        assertEquals("tablet", backups[0].device)
        assertEquals("tablet, 2026-12-14 11:00:00 UTC", backups[0].label())
    }

    @Test
    fun anErrorAnswerOrANonJsonLineHasNoBackups() {
        val error = """{"ok":false,"command":"history","error":{"code":"io","message":"x"}}"""
        assertNull(BackupList.parse(error))
        assertNull(BackupList.parse("not json"))
        assertNull(BackupList.parse(""))
    }
}
