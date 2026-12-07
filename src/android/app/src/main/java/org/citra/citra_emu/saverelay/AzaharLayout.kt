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
// file is named; plain-JVM file access through SaveFs so the same code serves DocumentsTree and
// unit tests.

package org.citra.citra_emu.saverelay

/** A title's save folder could not be named safely. */
class LayoutException(message: String) : Exception(message)

/**
 * The little file access the layout needs. Production wraps Azahar's DocumentsTree (#3);
 * tests wrap java.io.File. Paths are '/'-separated and relative to the user folder.
 */
interface SaveFs {
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean

    /** Names of the direct children of [path], or an empty list when it is not a folder. */
    fun list(path: String): List<String>
}

/** One title's save on this device: [files] are relative to [dataDir], sorted. */
data class SaveFolder(val titleId: String, val dataDir: String, val files: List<String>) {
    /** save-relay's game id for this title, shared with the console app (save-relay#341). */
    val relayGame: String get() = AzaharLayout.relayGame(titleId)
}

/**
 * Where Azahar keeps a title's save under its user folder, as Azahar's own
 * `src/core/file_sys/archive_source_sd_savedata.cpp` writes it:
 *
 * `sdmc/Nintendo 3DS/<32 zeros>/<32 zeros>/title/<high8>/<low8>/data/00000001/` (the save files)
 * and `.../data/00000001.metadata` (16 bytes of archive format info that Azahar writes when a game
 * formats its save; the console has no such file, so a save arriving from the console needs one
 * kept or made: #3).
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
     * created). [SaveFolder.files] are relative to `data/`: the save files under `00000001/` plus
     * `00000001.metadata` when present.
     */
    fun saveFolder(fs: SaveFs, titleId: String): SaveFolder? {
        val id = normalizeTitleId(titleId)
        val data = dataDir(id)
        if (!fs.isDirectory("$data/$SAVE_ARCHIVE")) return null
        val files = ArrayList<String>()
        walk(fs, data, SAVE_ARCHIVE, files)
        if (files.isEmpty()) return null
        if (fs.exists("$data/$METADATA_FILE") && !fs.isDirectory("$data/$METADATA_FILE")) {
            files += METADATA_FILE
        }
        return SaveFolder(id, data, files.sorted())
    }

    private fun walk(fs: SaveFs, base: String, rel: String, out: MutableList<String>) {
        for (name in fs.list("$base/$rel")) {
            requireSafeSegment(name)
            val child = "$rel/$name"
            if (fs.isDirectory("$base/$child")) walk(fs, base, child, out) else out += child
        }
    }

    /** A save file path received from the service, checked before it is joined onto [dataDir]. */
    fun requireSafeRelative(path: String) {
        if (path.startsWith("/")) throw LayoutException("absolute path not allowed: '$path'")
        path.split('/').forEach { requireSafeSegment(it) }
        if (path != METADATA_FILE && !path.startsWith("$SAVE_ARCHIVE/")) {
            throw LayoutException("not part of a save: '$path'")
        }
    }

    private fun requireSafeSegment(s: String) {
        val badChar = s.any { it == '/' || it == '\\' || it == '\u0000' }
        if (s.isEmpty() || s == "." || s == ".." || badChar) {
            throw LayoutException("unsafe path segment: '${s.replace('\u0000', '?')}'")
        }
    }
}
