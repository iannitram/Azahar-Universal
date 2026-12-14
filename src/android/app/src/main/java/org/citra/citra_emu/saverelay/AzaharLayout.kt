// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file. Portions copyright the Tandem contributors
// (https://github.com/YoruDev-Ryland/Tandem), used under Tandem's GPL-3.0 licence.
//
// Adapted from Tandem's android/app/src/main/kotlin/dev/tandem/app/modules/azahar/AzaharModule.kt
// and the Paths helper in modules/EmulatorModule.kt, at commit
// 2459b0a0b70b493a44a967e7da52208adc001fd9 (GPL-3.0). Changes: runs inside Azahar, so the user
// folder is given rather than searched for; always the all-zeros <id0>/<id1> pair Azahar itself
// reads; save data only (no save states, config or ROM header reading); the 00000001.metadata
// file is named and left out of the save; plain-JVM file access through SaveFs so the same code
// serves the user folder and unit tests.

package org.citra.citra_emu.saverelay

import java.io.InputStream
import java.io.OutputStream

/** A title's save folder could not be named safely. */
class LayoutException(message: String) : Exception(message)

/**
 * The little file access the save map needs. The app uses [DocumentsSaveFs] over Azahar's user
 * folder; tests use java.io.File. Paths are '/'-separated and relative to the user folder.
 */
interface SaveFs {
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean

    /** Names of the direct children of [path], or an empty list when it is not a folder. */
    fun list(path: String): List<String>

    /** Size in bytes of the file at [path]. */
    fun size(path: String): Long

    /** Modification time of the file at [path], milliseconds since the Unix epoch. */
    fun lastModifiedMillis(path: String): Long

    fun openInput(path: String): InputStream

    /** Creates or truncates the file at [path], making any missing parent folders. */
    fun openOutput(path: String): OutputStream

    /** Renames the file or folder at [path] to [newName], in the same folder. */
    fun rename(path: String, newName: String)

    /** Deletes the file or folder at [path] with everything in it; nothing when it is missing. */
    fun deleteTree(path: String)
}

/**
 * One title's save on this device. [files] are relative to [saveDir] (`.../data/00000001`),
 * sorted; Azahar's `00000001.metadata` is never one of them ([hasMetadata] says whether it is
 * there).
 */
data class SaveFolder(
    val titleId: String,
    val saveDir: String,
    val files: List<String>,
    val hasMetadata: Boolean
) {
    /** save-relay's game id for this title, shared with the console app (save-relay#341). */
    val relayGame: String get() = AzaharLayout.relayGame(titleId)
}

/**
 * Where Azahar keeps a title's save under its user folder, as Azahar's own
 * `src/core/file_sys/archive_source_sd_savedata.cpp` writes it:
 *
 * `sdmc/Nintendo 3DS/<32 zeros>/<32 zeros>/title/<high8>/<low8>/data/00000001/` (the save files)
 * and `.../data/00000001.metadata` (16 bytes of archive format info that Azahar writes when a game
 * formats its save; the console has no such file, so a pulled save keeps the tablet's own copy and
 * is refused when there is none: [SaveMap.writeSave]).
 */
object AzaharLayout {
    /** Azahar's SYSTEM_ID and SDCARD_ID are both 32 zeros; it never reads another pair. */
    const val ZERO_ID = "00000000000000000000000000000000"
    const val TITLE_ROOT = "sdmc/Nintendo 3DS/$ZERO_ID/$ZERO_ID/title"

    /** High half of an application title id; updates (0004000e) and DLC (0004008c) have no save. */
    const val APPLICATION_HIGH = "00040000"
    const val SAVE_ARCHIVE = "00000001"
    const val METADATA_FILE = "$SAVE_ARCHIVE.metadata"

    /**
     * SD extdata, as `src/core/file_sys/archive_extsavedata.cpp` writes it: one folder per
     * extdata id, named `{:08X}` (upper case), under the high half `00000000`. Inside it, `user/`
     * holds the files the game reads (the archive the console app opens), `metadata` the same
     * 16-byte format info as a save's and `icon` the game's icon; `boss/` holds SpotPass
     * downloads, a separate archive.
     */
    const val EXTDATA_ROOT = "sdmc/Nintendo 3DS/$ZERO_ID/$ZERO_ID/extdata/00000000"
    const val EXTDATA_USER = "user"
    const val EXTDATA_METADATA = "metadata"

    /** Extdata ids from here up are shared or system extdata (`0xF000000B` and the like). */
    const val SHARED_EXTDATA_FIRST = 0xF0000000L

    private val hex8 = Regex("^[0-9A-Fa-f]{8}$")
    private val hex16 = Regex("^[0-9A-Fa-f]{16}$")
    private val hex8lower = Regex("^[0-9a-f]{8}$")

    /**
     * The title id as save-relay and the console app write it: 16 lowercase hex digits.
     * Refuses anything that is not a 3DS application title id.
     */
    fun normalizeTitleId(titleId: String): String {
        requireSafeSegment(titleId)
        if (!hex16.matches(titleId)) throw LayoutException("not a 3DS title id: '$titleId'")
        val id = titleId.lowercase()
        if (!id.startsWith(APPLICATION_HIGH)) throw LayoutException("not a 3DS application: '$id'")
        return id
    }

    fun titleId(programId: Long): String = normalizeTitleId("%016x".format(programId))

    /** save-relay's game id for a title: `3ds-<title id>`. */
    fun relayGame(titleId: String): String = "3ds-" + normalizeTitleId(titleId)

    /** `.../title/<high8>/<low8>/data`, relative to the user folder; both halves are {:08x}. */
    fun dataDir(titleId: String): String {
        val id = normalizeTitleId(titleId)
        return "$TITLE_ROOT/${id.substring(0, 8)}/${id.substring(8)}/data"
    }

    /** The folder holding the save files themselves. */
    fun saveDir(titleId: String): String = "${dataDir(titleId)}/$SAVE_ARCHIVE"

    fun metadataPath(titleId: String): String = "${dataDir(titleId)}/$METADATA_FILE"

    /** Every application title with a non-empty save, sorted by title id. */
    fun saveFolders(fs: SaveFs): List<SaveFolder> {
        val appRoot = "$TITLE_ROOT/$APPLICATION_HIGH"
        return fs.list(appRoot)
            .filter { hex8.matches(it) && fs.isDirectory("$appRoot/$it") }
            .mapNotNull { low -> saveFolder(fs, APPLICATION_HIGH + low) }
            .sortedBy { it.titleId }
    }

    /**
     * One title's save, or null when it has no save files (a missing folder is reported, never
     * created). [SaveFolder.files] are the save files under `00000001/`, relative to it;
     * `00000001.metadata` is Azahar's bookkeeping, not save content, so it is not listed.
     */
    fun saveFolder(fs: SaveFs, titleId: String): SaveFolder? {
        val id = normalizeTitleId(titleId)
        val save = saveDir(id)
        if (!fs.isDirectory(save)) return null
        val files = ArrayList<String>()
        walk(fs, save, null, files)
        if (files.isEmpty()) return null
        return SaveFolder(id, save, files.sortedWith(SaveMap.pathOrder), hasMetadata(fs, id))
    }

    /** True when Azahar's `00000001.metadata` is there as a file. */
    fun hasMetadata(fs: SaveFs, titleId: String): Boolean {
        val path = metadataPath(titleId)
        return fs.exists(path) && !fs.isDirectory(path)
    }

    /**
     * The extdata id a title's id gives: the low half without its variation byte (`low >> 8`,
     * the unique id). Azahar's own "Open extra data" menu uses this, and so do console save
     * managers. The game's exheader may name another id; only the game files say so. Null when
     * that id cannot be a title's own extdata.
     */
    fun defaultExtdataId(titleId: String): Long? {
        val low = normalizeTitleId(titleId).substring(8).toLong(16)
        return (low ushr 8).takeIf { isOwnExtdataId(it) }
    }

    /** [defaultExtdataId] as a list: empty when the title id gives none. */
    fun defaultExtdataIds(titleId: String): List<Long> = listOfNotNull(defaultExtdataId(titleId))

    private fun isOwnExtdataId(id: Long) = id in 1 until SHARED_EXTDATA_FIRST

    /** Refuses an id that is not a title's own SD extdata: 0, over 32 bits, or shared. */
    fun requireExtdataId(id: Long): Long {
        if (!isOwnExtdataId(id)) {
            throw LayoutException("not a title's own extdata id: 0x${"%x".format(id)}")
        }
        return id
    }

    /** The id as the save set writes it: 8 lowercase hex digits. */
    fun extdataKey(id: Long): String = "%08x".format(requireExtdataId(id))

    /**
     * The title's extdata folder as it is on disk, or null when there is none. Azahar names it
     * in upper case; the name is matched without regard to case.
     */
    fun extdataDir(fs: SaveFs, id: Long): String? {
        val name = "%08X".format(requireExtdataId(id))
        val found = fs.list(EXTDATA_ROOT).firstOrNull { it.equals(name, ignoreCase = true) }
            ?: return null
        val dir = "$EXTDATA_ROOT/$found"
        return dir.takeIf { fs.isDirectory(it) }
    }

    /** True when the extdata folder [dir] has Azahar's `metadata` file. */
    fun hasExtdataMetadata(fs: SaveFs, dir: String): Boolean {
        val path = "$dir/$EXTDATA_METADATA"
        return fs.exists(path) && !fs.isDirectory(path)
    }

    /** Every file under [dir], relative to it, sorted; empty when [dir] is not a folder. */
    fun filesUnder(fs: SaveFs, dir: String): List<String> {
        if (!fs.isDirectory(dir)) return emptyList()
        val files = ArrayList<String>()
        walk(fs, dir, null, files)
        return files.sortedWith(SaveMap.pathOrder)
    }

    private fun walk(fs: SaveFs, base: String, rel: String?, out: MutableList<String>) {
        for (name in fs.list(if (rel == null) base else "$base/$rel")) {
            requireSafeSegment(name)
            val child = if (rel == null) name else "$rel/$name"
            if (fs.isDirectory("$base/$child")) walk(fs, base, child, out) else out += child
        }
    }

    /**
     * A save-set path received from the service, checked before it is joined onto a folder:
     * `savedata/<file>` ([SaveMap.SAVEDATA_PREFIX]) or `extdata/<id, 8 lowercase hex>/<file>`
     * ([SaveMap.EXTDATA_PREFIX]) for a title's own extdata, never shared extdata. Azahar's
     * metadata and icon files are never accepted: they are not save content.
     */
    fun requireSafeRelative(path: String) {
        if (path.startsWith("/")) throw LayoutException("absolute path not allowed: '$path'")
        val parts = path.split('/')
        parts.forEach { requireSafeSegment(it) }
        if (parts.any { it.startsWith(SaveMap.RESERVED_PREFIX) }) {
            throw LayoutException("reserved name in a save path: '$path'")
        }
        when {
            path.startsWith(SaveMap.SAVEDATA_PREFIX) -> Unit

            path.startsWith(SaveMap.EXTDATA_PREFIX) -> {
                if (parts.size < 3 || !hex8lower.matches(parts[1])) {
                    throw LayoutException("not an extdata path: '$path'")
                }
                requireExtdataId(parts[1].toLong(16))
            }

            else -> throw LayoutException("not part of a save: '$path'")
        }
    }

    /** The extdata id of an `extdata/<id>/...` path checked by [requireSafeRelative]. */
    fun extdataIdOf(path: String): Long = path.split('/')[1].toLong(16)

    // save-relay's 3DS contract (docs/3ds-layouts.md): names are printable ASCII, 0x20-0x7E, so the
    // console can write every set the service holds. save-relay refuses others at push; this refuses
    // them here first.
    private fun requireSafeSegment(s: String) {
        val badChar = s.any { it == '/' || it == '\\' || it.code !in 0x20..0x7E }
        if (s.isEmpty() || s == "." || s == ".." || badChar) {
            val shown = s.map { if (it.code in 0x20..0x7E) it else '?' }.joinToString("")
            throw LayoutException("unsafe path segment: '$shown'")
        }
    }
}
