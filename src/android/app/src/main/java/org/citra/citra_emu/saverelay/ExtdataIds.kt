// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

package org.citra.citra_emu.saverelay

/**
 * Which extdata ids a title syncs (M13, #16; PM ruling on PR #23: every non-zero id the exheader
 * names, one `extdata/<id>/` folder each).
 *
 * The exheader's storage info (`ExHeader_StorageInfo` in `core/file_sys/ncch_container.h`) names
 * them in one of two ways:
 * - plain access: one 64-bit `ext_save_data_id`;
 * - extended save data access (`other_attributes >> 1` set): up to six 20-bit ids,
 *   `extdata_id0..5`, packed into `ext_save_data_id` and `storage_accessible_unique_ids`.
 *   Azahar's own `NCCHContainer::ReadExtdataId` returns only the first non-zero one of these.
 *
 * Shared and system extdata (`0xF0000000` and up) and anything over 32 bits are never synced.
 * When the exheader cannot be read (homebrew, a file Azahar cannot decrypt, a game opened through
 * a one-shot file descriptor), the id the title id gives is used, as Azahar's own "Open extra
 * data" menu does ([AzaharLayout.defaultExtdataId]).
 */
object ExtdataIds {
    /** Index of each field in [ExheaderReader.storageInfo]'s array. */
    const val EXTENDED = 0
    const val EXT_SAVE_DATA_ID = 1
    const val FIRST_EXTENDED_ID = 2
    const val FIELDS = 8

    fun choose(titleId: String, storageInfo: LongArray?): List<Long> {
        if (storageInfo == null || storageInfo.size < FIELDS) {
            return AzaharLayout.defaultExtdataIds(titleId)
        }
        val named = if (storageInfo[EXTENDED] != 0L) {
            (FIRST_EXTENDED_ID until FIELDS).map { storageInfo[it] }
        } else {
            listOf(storageInfo[EXT_SAVE_DATA_ID])
        }
        return named.filter { it in 1 until AzaharLayout.SHARED_EXTDATA_FIRST }.distinct()
    }
}

/** Reads a game file's exheader through Azahar's `NCCHContainer` (`jni/save_sync.cpp`). */
object ExheaderReader {
    /**
     * `{extended, ext_save_data_id, extdata_id0..5}` for the game at [path], or null when it has
     * no readable exheader. A `fd://` path is a descriptor the game itself needs, so it is not
     * read here.
     */
    fun storageInfo(path: String): LongArray? {
        if (path.isEmpty() || path.startsWith("fd://")) return null
        return try {
            nativeStorageInfo(path)
        } catch (e: UnsatisfiedLinkError) {
            null
        }
    }

    private external fun nativeStorageInfo(path: String): LongArray?
}
