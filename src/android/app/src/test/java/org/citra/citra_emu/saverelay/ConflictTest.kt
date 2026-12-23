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

    private fun ruled(data: String) = """{"ok":true,"command":"resolve-conflict","data":$data}"""

    @Test
    fun theSharedRulesChoiceIsReadFromItsAnswer() {
        assertEquals(SyncEngine.KEEP_LOCAL, Conflict.choice(ruled("\"keep-local\"")))
        assertEquals(SyncEngine.KEEP_SERVER, Conflict.choice(ruled("\"keep-server\"")))
    }

    @Test
    fun aNullOrUnreadableAnswerMeansAskThePlayer() {
        assertNull(Conflict.choice(ruled("null")))
        assertNull(Conflict.choice(ruled("\"keep-both\"")))
        assertNull(Conflict.choice(ruled("{}")))
        assertNull(Conflict.choice("""{"ok":true,"command":"resolve-conflict"}"""))
        assertNull(
            Conflict.choice(
                """{"ok":false,"command":"resolve-conflict","data":"keep-local",""" +
                    """"error":{"code":"usage","message":"x"}}"""
            )
        )
        assertNull(Conflict.choice("not json"))
        assertNull(Conflict.choice(""))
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
