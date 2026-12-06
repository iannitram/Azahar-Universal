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

    private val hex8 = Regex("^[0-9A-Fa-f]{8}$")
    private val hex16 = Regex("^[0-9A-Fa-f]{16}$")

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

    private fun walk(fs: SaveFs, base: String, rel: String?, out: MutableList<String>) {
        for (name in fs.list(if (rel == null) base else "$base/$rel")) {
            requireSafeSegment(name)
            val child = if (rel == null) name else "$rel/$name"
            if (fs.isDirectory("$base/$child")) walk(fs, base, child, out) else out += child
        }
    }

    /**
     * A save-set path received from the service (`savedata/<file>`, [SaveMap.SAVEDATA_PREFIX]),
     * checked before it is joined onto [saveDir]. The metadata file is never accepted: it is
     * Azahar's own, not save content.
     */
    fun requireSafeRelative(path: String) {
        if (path.startsWith("/")) throw LayoutException("absolute path not allowed: '$path'")
        path.split('/').forEach { requireSafeSegment(it) }
        if (!path.startsWith(SaveMap.SAVEDATA_PREFIX)) {
            throw LayoutException("not part of a save: '$path'")
        }
        if (path.split('/').any { it.startsWith(SaveMap.RESERVED_PREFIX) }) {
            throw LayoutException("reserved name in a save path: '$path'")
        }
    }

    internal fun requireSafeName(s: String) = requireSafeSegment(s)

    private fun requireSafeSegment(s: String) {
        val badChar = s.any { it == '/' || it == '\\' || it == '\u0000' }
        if (s.isEmpty() || s == "." || s == ".." || badChar) {
            throw LayoutException("unsafe path segment: '${s.replace('\u0000', '?')}'")
        }
    }
}
