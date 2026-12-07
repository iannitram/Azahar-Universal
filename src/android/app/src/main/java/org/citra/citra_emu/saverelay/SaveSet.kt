// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file.

package org.citra.citra_emu.saverelay

import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * One file of a save set, as save-relay's `scan::FileEntry` writes it: [path] is `/`-separated
 * and relative to the save set's root, [mtime] is whole seconds since the Unix epoch and
 * [sha256] is 64 lowercase hex digits.
 */
@Serializable
data class FileEntry(val path: String, val size: Long, val mtime: Long, val sha256: String)

/** All of one title's save files on one device, sorted by path (save-relay's `scan::SaveSet`). */
@Serializable
data class SaveSet(val files: List<FileEntry>) {
    /** Same paths with the same hashes; `mtime` is ignored (save-relay's `same_content`). */
    fun sameContent(other: SaveSet): Boolean = files.size == other.files.size &&
        files.zip(other.files).all { (a, b) -> a.path == b.path && a.sha256 == b.sha256 }

    fun toJson(): String = SaveMap.json.encodeToString(this)

    companion object {
        fun fromJson(text: String): SaveSet = SaveMap.json.decodeFromString(text)
    }
}

/**
 * A revision as save-relay keeps it on the service (`state::ServerState`, `state.json`): who
 * pushed it ([device]), when ([time], RFC 3339) and each file's hash. The console app
 * (save-relay#341) pushes through the same engine, so its snapshot of a title is one of these.
 */
@Serializable
data class RelayRevision(
    val format: Int,
    val game: String,
    val revision: Long,
    val device: String,
    val time: String,
    val entry: String,
    val files: List<FileEntry>
) {
    fun saveSet(): SaveSet = SaveSet(files)

    companion object {
        fun fromJson(text: String): RelayRevision = SaveMap.json.decodeFromString(text)
    }
}

/** A title's save on this device, as the save map sees it. */
sealed class LocalSave {
    /** No `data/00000001/` folder: the title was never started here. Nothing is created. */
    object NoFolder : LocalSave()

    /** The folder is there but holds no files. */
    object Empty : LocalSave()

    /** The save set, and whether Azahar's `00000001.metadata` is there. */
    data class Present(val saveSet: SaveSet, val hasMetadata: Boolean) : LocalSave()
}

/** One file of a pulled save: its save-set path, expected size and hash, and its bytes. */
class IncomingFile(
    val path: String,
    val size: Long,
    val sha256: String,
    val open: () -> InputStream
)

/** A pulled save was not written; the save folder is as it was. */
open class SaveWriteException(message: String) : Exception(message)

/**
 * The title has no `00000001.metadata`, so Azahar would report its save as unformatted and the
 * game would format it, deleting what was written. The person starts the game once (which
 * formats the save and writes the metadata) and then pulls.
 */
class SaveNotFormattedException(val titleId: String) :
    SaveWriteException(
        "no save format info for $titleId yet: start the game once in Azahar, then pull again"
    )

/**
 * Maps a title's save folder to save-relay's save set and back.
 *
 * The save set of relay game `3ds-<title id>` holds the files of
 * `.../title/00040000/<low>/data/00000001/` under [SAVEDATA_PREFIX], file for file:
 * `data/00000001/a/b.bin` is `savedata/a/b.bin`. The console app reads the same files at the save
 * archive's root (`/a/b.bin`) and uses the same prefix, so a console save lands in the same
 * place. Extdata will sit beside it under its own prefix (#16). Azahar's `00000001.metadata` is
 * never in the set.
 *
 * Hashing matches save-relay's `scan`: SHA-256 of the file's bytes as lowercase hex, size in
 * bytes, mtime in whole seconds, files sorted by the UTF-8 bytes of their path, and a name
 * starting with `.save-relay-` never counted.
 */
object SaveMap {
    const val SAVEDATA_PREFIX = "savedata/"

    /** save-relay's reserved names (`card::RESERVED_PREFIX`): never part of a save set. */
    const val RESERVED_PREFIX = ".save-relay-"

    /** Folders next to `00000001/` for an incoming save and for the copy it replaces. */
    const val STAGING_NAME = "${AzaharLayout.SAVE_ARCHIVE}.save-relay-incoming"
    const val REPLACED_NAME = "${AzaharLayout.SAVE_ARCHIVE}.save-relay-replaced"

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** save-relay sorts paths by their UTF-8 bytes (Rust `str` order), not UTF-16 units. */
    val pathOrder: Comparator<String> = Comparator { a, b ->
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(x.size, y.size)) {
            val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
            if (c != 0) return@Comparator c
        }
        x.size - y.size
    }

    /** SHA-256 of everything [input] holds, lowercase hex, read 64 KiB at a time. */
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            digest.update(chunk, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The title's save as a save set. A missing or empty save folder is reported, never created.
     * Call [recover] first if a pull may have been cut short.
     */
    fun localSave(fs: SaveFs, titleId: String): LocalSave {
        val id = AzaharLayout.normalizeTitleId(titleId)
        if (!fs.isDirectory(AzaharLayout.saveDir(id))) return LocalSave.NoFolder
        val folder = AzaharLayout.saveFolder(fs, id) ?: return LocalSave.Empty
        val set = scan(fs, folder.saveDir, folder.files)
        if (set.files.isEmpty()) return LocalSave.Empty
        return LocalSave.Present(set, folder.hasMetadata)
    }

    private fun scan(fs: SaveFs, dir: String, files: List<String>): SaveSet = SaveSet(
        files.filterNot { rel -> rel.split('/').any { it.startsWith(RESERVED_PREFIX) } }
            .map { rel ->
                val path = "$dir/$rel"
                FileEntry(
                    path = SAVEDATA_PREFIX + rel,
                    size = fs.size(path),
                    mtime = fs.lastModifiedMillis(path) / 1000,
                    sha256 = fs.openInput(path).use { sha256(it) }
                )
            }
            .sortedWith(compareBy(pathOrder) { it.path })
    )

    /**
     * save-relay's game manifest for the title: the launcher (this app) names the folder, and
     * only `savedata/` paths are accepted (`strict_scope`), so a revision carrying anything else
     * is refused before any file moves. #16 adds extdata's prefix here.
     */
    fun relayManifestJson(titleId: String, name: String): String {
        val manifest = buildJsonObject {
            put("format", 2)
            put("id", AzaharLayout.relayGame(titleId))
            put("name", name.ifBlank { AzaharLayout.normalizeTitleId(titleId) })
            putJsonObject("saves") {}
            put("saves_from", "launcher")
            putJsonArray("include") { add("${SAVEDATA_PREFIX}**") }
            putJsonArray("exclude") {}
            put("strict_scope", true)
        }
        return json.encodeToString(manifest)
    }

    /**
     * Writes a pulled save into the title's save folder, whole or not at all.
     *
     * Azahar's `00000001.metadata` is kept as it is. When it is missing nothing is written
     * ([SaveNotFormattedException]): its values (size, file and folder counts) are what the game
     * passed when it formatted its save, which only the game knows, and without the file Azahar
     * reports the save as unformatted and the game formats it, deleting the pulled files.
     *
     * The files go to `data/00000001.save-relay-incoming/` first and are checked against their
     * sizes and hashes; only then does that folder replace `00000001/`. A cut-short write is put
     * right by [recover]. Files in the old save that the pulled one lacks are gone afterwards.
     */
    fun writeSave(fs: SaveFs, titleId: String, incoming: List<IncomingFile>) {
        val id = AzaharLayout.normalizeTitleId(titleId)
        checkIncoming(incoming)
        recover(fs, id)
        if (!AzaharLayout.hasMetadata(fs, id)) throw SaveNotFormattedException(id)

        val data = AzaharLayout.dataDir(id)
        val staging = "$data/$STAGING_NAME"
        val replaced = "$data/$REPLACED_NAME"
        fs.deleteTree(staging)
        try {
            for (file in incoming) {
                val target = "$staging/${file.path.removePrefix(SAVEDATA_PREFIX)}"
                file.open().use { input -> fs.openOutput(target).use { input.copyTo(it) } }
            }
            for (file in incoming) {
                val target = "$staging/${file.path.removePrefix(SAVEDATA_PREFIX)}"
                val size = fs.size(target)
                val hash = fs.openInput(target).use { sha256(it) }
                if (size != file.size || hash != file.sha256.lowercase()) {
                    throw SaveWriteException("'${file.path}' does not match its size and hash")
                }
            }
        } catch (e: Exception) {
            fs.deleteTree(staging)
            throw e
        }

        val save = AzaharLayout.saveDir(id)
        try {
            if (fs.exists(save)) fs.rename(save, REPLACED_NAME)
            fs.rename(staging, AzaharLayout.SAVE_ARCHIVE)
        } catch (e: Exception) {
            // Put the old save back now: a game started with no `00000001/` formats it, and
            // a later recover() would then delete the replaced copy.
            runCatching { recover(fs, id) }.exceptionOrNull()?.let { e.addSuppressed(it) }
            throw e
        }
        fs.deleteTree(replaced)
    }

    /**
     * Puts right a [writeSave] that was cut short: with no `00000001/` the replaced copy goes
     * back; a left-over incoming or replaced folder is deleted. Never touches the metadata.
     */
    fun recover(fs: SaveFs, titleId: String) {
        val data = AzaharLayout.dataDir(titleId)
        val save = AzaharLayout.saveDir(titleId)
        val replaced = "$data/$REPLACED_NAME"
        if (!fs.exists(save) && fs.isDirectory(replaced)) {
            fs.rename(replaced, AzaharLayout.SAVE_ARCHIVE)
        }
        fs.deleteTree("$data/$STAGING_NAME")
        fs.deleteTree(replaced)
    }

    private fun checkIncoming(incoming: List<IncomingFile>) {
        if (incoming.isEmpty()) throw SaveWriteException("a pulled save has no files")
        val paths = incoming.map { it.path }
        paths.forEach { AzaharLayout.requireSafeRelative(it) }
        if (paths.toSet().size != paths.size) {
            throw SaveWriteException("a path appears twice in the pulled save")
        }
        val folders = paths.flatMap { p ->
            val parts = p.split('/')
            (1 until parts.size).map { parts.take(it).joinToString("/") }
        }.toSet()
        paths.firstOrNull { it in folders }?.let {
            throw SaveWriteException("'$it' is both a file and a folder in the pulled save")
        }
        incoming.forEach {
            if (!it.sha256.matches(Regex("^[0-9a-fA-F]{64}$")) || it.size < 0) {
                throw SaveWriteException("'${it.path}' has no valid size and hash")
            }
        }
    }
}
