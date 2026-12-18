// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: unsafe-title skip list tests (S1). Synthetic ids only (M14).

package org.citra.citra_emu.saverelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnsafeTitlesTest {
    @Test
    fun syntheticListMatchesNormalizedHexAndProgramId() {
        val list = UnsafeTitleList(
            mapOf("000400000000ABCD" to "Uses online servers for its save data.")
        )

        assertTrue(list.isSkipped("000400000000abcd"))
        assertTrue(list.isSkipped("000400000000ABCD"))
        assertTrue(list.isSkipped(0x000400000000ABCDL))
        assertEquals(
            "Uses online servers for its save data.",
            list.reasonFor(0x000400000000ABCDL)
        )
        assertFalse(list.isSkipped("0004000000000001"))
        assertNull(list.reasonFor(0x0004000000000001L))
    }

    @Test
    fun ignoresInvalidOrNonApplicationTitleIdsAndBlankReasons() {
        val list = UnsafeTitleList(
            mapOf(
                "0004000e00000001" to "Update title should be ignored",
                "not-hex" to "Bad id should be ignored",
                "0004000000000002" to "   ",
                "0004000000000003" to "Valid plain reason."
            )
        )

        assertEquals(1, list.size)
        assertNull(list.reasonFor("not-hex"))
        assertNull(list.reasonFor(0L))
        assertNull(list.reasonFor("0004000e00000001"))
        assertNull(list.reasonFor("0004000000000002"))
        assertEquals("Valid plain reason.", list.reasonFor("0004000000000003"))
    }

    @Test
    fun defaultSkipListReturnsPlainWordReason() {
        val reason = UnsafeTitles.reasonFor("00040000000c9b00")
        assertNotNull(reason)
        assertTrue(UnsafeTitles.isSkipped(0x00040000000C9B00L))
        assertFalse(UnsafeTitles.isSkipped("0004000000000001"))
        val notice = Words.skippedUnsafeTitle("Test Game", reason!!)
        assertTrue(notice.contains("Test Game"))
        assertTrue(notice.contains(reason))
    }

    @Test
    fun trimsWhitespaceAndDeduplicatesCaseInsensitiveKeys() {
        val list = UnsafeTitleList(
            mapOf(
                "  000400000000abcd  " to "First reason.",
                "000400000000ABCD" to "Second reason."
            )
        )

        assertEquals(1, list.size)
        assertTrue(list.isSkipped(" 000400000000abcd "))
        assertEquals("Second reason.", list.reasonFor("  000400000000AbCd  "))
    }
}
