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
    /** Neither a `data/00000001/` folder nor an extdata folder: never started here. */
    object NoFolder : LocalSave()

    /**
     * The folders are there but hold no save files. Extdata without a save is no save set:
     * save-relay's 3DS contract (`threeds::layout::check_set`) refuses it on the local set before
     * any sync, pull included.
     */
    object Empty : LocalSave()

    /**
     * The save set, whether Azahar's `00000001.metadata` is there, whether the title's extdata
     * folder is there with its `metadata` (so a pulled extdata can be written), and whether the
     * extdata in the set is a pulled copy still waiting for that folder ([SaveMap.PENDING_NAME]).
     */
    data class Present(
        val saveSet: SaveSet,
        val hasMetadata: Boolean,
        val extdataFormatted: Boolean,
        val extdataPending: Boolean = false
    ) : LocalSave()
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
 * The pulled save carries extdata, and this device has the title's extdata folder but without
 * Azahar's `metadata` file (copied in by hand, or half made). Writing into it would leave the
 * game an unformatted archive, so nothing is written.
 */
class ExtdataNotCreatedException(val titleId: String, val extdataId: Long) :
    SaveWriteException(
        "the extra data folder of $titleId (extdata ${"%08x".format(extdataId)}) has no format " +
            "info: start the game once in Azahar so it sets up its extra data, then pull again"
    )

/**
 * What a pull did. When [extdataPendingId] is set the save was written but this device has no
 * extdata folder yet, so the pulled extdata is kept beside the save and written by
 * [SaveMap.retryPendingExtdata] once the game has made the folder.
 */
data class PullResult(val titleId: String, val extdataPendingId: Long? = null) {
    val extdataPending: Boolean get() = extdataPendingId != null

    /** A line for the person, naming the game as [gameName]; null when nothing is pending. */
    fun note(gameName: String): String? = if (extdataPending) {
        "Save synced. Start $gameName and use the feature that creates its extra data once; " +
            "its extra data from the other device is then added at the next sync."
    } else {
        null
    }
}

/**
 * Maps a title's save folder and extdata to save-relay's save set and back.
 *
 * The save set of relay game `3ds-<title id>` holds, file for file:
 * - the files of `.../title/00040000/<low>/data/00000001/` under [SAVEDATA_PREFIX]:
 *   `data/00000001/a/b.bin` is `savedata/a/b.bin`;
 * - the files of the title's extdata, `.../extdata/00000000/<ID>/user/`, under
 *   `extdata/<id, 8 lowercase hex>/` ([EXTDATA_PREFIX]): `user/c.dat` is
 *   `extdata/0000f0e1/c.dat`.
 *
 * The console app reads the same files at the root of the save archive and of the extdata
 * archive and uses the same prefixes, so a console save lands in the same place. Azahar's
 * bookkeeping (`00000001.metadata`, the extdata's `metadata` and `icon`) and SpotPass `boss/`
 * data are never in the set. Shared extdata never is either.
 *
 * Hashing matches save-relay's `scan`: SHA-256 of the file's bytes as lowercase hex, size in
 * bytes, mtime in whole seconds, files sorted by the UTF-8 bytes of their path, and a name
 * starting with `.save-relay-` never counted.
 */
object SaveMap {
    const val SAVEDATA_PREFIX = "savedata/"
    const val EXTDATA_PREFIX = "extdata/"

    /** save-relay's reserved names (`card::RESERVED_PREFIX`): never part of a save set. */
    const val RESERVED_PREFIX = ".save-relay-"

    /** Suffixes for the folder an incoming copy is staged in and the copy it replaces. */
    const val STAGING_SUFFIX = ".save-relay-incoming"
    const val REPLACED_SUFFIX = ".save-relay-replaced"

    /** Written next to `00000001/` once every staged file is checked; [recover] then finishes. */
    const val COMMIT_NAME = "${AzaharLayout.SAVE_ARCHIVE}.save-relay-commit"

    /** In the commit mark: the pending extdata is written, so [recover] deletes it. */
    private const val DROP_PENDING = "drop-pending"

    /**
     * Next to `00000001/`: pulled extdata waiting for its folder, as `<id, 8 hex>/<file>`. It
     * counts as this device's extdata in [localSave] until [retryPendingExtdata] writes it.
     */
    const val PENDING_NAME = "${AzaharLayout.SAVE_ARCHIVE}.save-relay-extdata-pending"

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

    /** `extdata/<id>/`, the save-set prefix of one extdata id. */
    fun extdataPrefix(extdataId: Long): String =
        "$EXTDATA_PREFIX${AzaharLayout.extdataKey(extdataId)}/"

    /**
     * The title's save and extdata as one save set. [extdataId] defaults to the one the title id
     * gives ([AzaharLayout.defaultExtdataId]); null leaves extdata out. A missing or empty folder
     * is reported, never created; a title without extdata yields its save alone. Call [recover]
     * first if a pull may have been cut short.
     */
    fun localSave(
        fs: SaveFs,
        titleId: String,
        extdataId: Long? = AzaharLayout.defaultExtdataId(titleId)
    ): LocalSave {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val save = AzaharLayout.saveDir(id)
        val ext = extdataId?.let { AzaharLayout.extdataDir(fs, it) }
        val pending = extdataId?.let { pendingDir(id, it) }?.takeIf { fs.isDirectory(it) }
        if (!fs.isDirectory(save) && ext == null && pending == null) return LocalSave.NoFolder
        val extSource = pending ?: ext?.let { "$it/${AzaharLayout.EXTDATA_USER}" }
        val entries = scan(fs, save, SAVEDATA_PREFIX) +
            (extSource?.let { scan(fs, it, extdataPrefix(extdataId!!)) } ?: emptyList())
        if (entries.none { it.path.startsWith(SAVEDATA_PREFIX) }) return LocalSave.Empty
        return LocalSave.Present(
            SaveSet(entries.sortedWith(compareBy(pathOrder) { it.path })),
            AzaharLayout.hasMetadata(fs, id),
            ext != null && AzaharLayout.hasExtdataMetadata(fs, ext),
            pending != null
        )
    }

    private fun scan(fs: SaveFs, dir: String, prefix: String): List<FileEntry> =
        AzaharLayout.filesUnder(fs, dir)
            .filterNot { rel -> rel.split('/').any { it.startsWith(RESERVED_PREFIX) } }
            .map { rel ->
                val path = "$dir/$rel"
                FileEntry(
                    path = prefix + rel,
                    size = fs.size(path),
                    mtime = fs.lastModifiedMillis(path) / 1000,
                    sha256 = fs.openInput(path).use { sha256(it) }
                )
            }

    /**
     * save-relay's game manifest for the title: the launcher (this app) names the folder, and
     * only `savedata/` and `extdata/` paths are accepted (`strict_scope`), so a revision carrying
     * anything else is refused before any file moves. `format` is the string "2", as save-relay
     * writes a strict-scope manifest, so an older client refuses it rather than ignore the scope.
     */
    fun relayManifestJson(titleId: String, name: String): String {
        val manifest = buildJsonObject {
            put("format", "2")
            put("id", AzaharLayout.relayGame(titleId))
            put("name", name.ifBlank { AzaharLayout.normalizeTitleId(titleId) })
            putJsonObject("saves") {}
            put("saves_from", "launcher")
            putJsonArray("include") {
                add("${SAVEDATA_PREFIX}**")
                add("${EXTDATA_PREFIX}**")
            }
            putJsonArray("exclude") {}
            put("strict_scope", true)
        }
        return json.encodeToString(manifest)
    }

    /** One folder a pull replaces whole: `<parent>/<name>`, staged beside it. */
    private class Swap(val parent: String, val name: String, val prefix: String) {
        val target get() = "$parent/$name"
        val staging get() = "$parent/$name$STAGING_SUFFIX"
        val replaced get() = "$parent/$name$REPLACED_SUFFIX"
        fun stagedPath(savePath: String) = "$staging/${savePath.removePrefix(prefix)}"
    }

    private fun saveSwap(titleId: String) =
        Swap(AzaharLayout.dataDir(titleId), AzaharLayout.SAVE_ARCHIVE, SAVEDATA_PREFIX)

    private fun extdataSwap(dir: String, extdataId: Long) =
        Swap(dir, AzaharLayout.EXTDATA_USER, extdataPrefix(extdataId))

    /** The pending extdata as a whole folder: staged paths keep their `<id>/` part. */
    private fun pendingSwap(titleId: String) =
        Swap(AzaharLayout.dataDir(titleId), PENDING_NAME, EXTDATA_PREFIX)

    private fun pendingDir(titleId: String, extdataId: Long) =
        "${AzaharLayout.dataDir(titleId)}/$PENDING_NAME/${AzaharLayout.extdataKey(extdataId)}"

    private fun markPath(titleId: String) = "${AzaharLayout.dataDir(titleId)}/$COMMIT_NAME"

    /**
     * Writes a pulled save into the title's save folder and extdata, whole or not at all.
     *
     * Azahar's `00000001.metadata` and the extdata's `metadata` and `icon` are kept as they are.
     * When the save's metadata is missing nothing is written ([SaveNotFormattedException]): its
     * values are what the game passed when it formatted its save, which only the game knows, and
     * without the file the game formats the save, deleting the pulled files.
     *
     * Pulled extdata needs this device's extdata folder with its `metadata`; only the game makes
     * it, with its size limits and icon. When there is no such folder at all, the save is still
     * written and the extdata is kept in [PENDING_NAME] for [retryPendingExtdata]; the result
     * says so ([PullResult.note]). When the folder is there without its `metadata`, nothing is
     * written ([ExtdataNotCreatedException]).
     *
     * Extdata paths must name [extdataId]. A pull without extdata leaves this device's extdata
     * (and any pending copy) as it is. Files go to `<folder>.save-relay-incoming/` first and are
     * checked against their sizes and hashes; then a commit mark is written and the staged
     * folders replace `00000001/` and `user/` (or the pending folder). A cut-short write is
     * finished or undone by [recover]. Files the pulled save lacks are gone afterwards.
     */
    fun writeSave(
        fs: SaveFs,
        titleId: String,
        incoming: List<IncomingFile>,
        extdataId: Long? = AzaharLayout.defaultExtdataId(titleId)
    ): PullResult {
        val id = AzaharLayout.normalizeTitleId(titleId)
        checkIncoming(incoming)
        val extFiles = incoming.filter { it.path.startsWith(EXTDATA_PREFIX) }
        extFiles.map { AzaharLayout.extdataIdOf(it.path) }.distinct().forEach { got ->
            if (got != extdataId) {
                val want = extdataId?.let { "%08x".format(it) } ?: "none"
                throw SaveWriteException(
                    "the pulled extdata ${"%08x".format(got)} is not this title's ($want)"
                )
            }
        }
        recover(fs, id, extdataId)
        if (!AzaharLayout.hasMetadata(fs, id)) throw SaveNotFormattedException(id)

        val swaps = mutableListOf(saveSwap(id))
        var pendingId: Long? = null
        if (extFiles.isNotEmpty()) {
            val dir = AzaharLayout.extdataDir(fs, extdataId!!)
            when {
                dir == null -> {
                    swaps += pendingSwap(id)
                    pendingId = extdataId
                }

                !AzaharLayout.hasExtdataMetadata(fs, dir) ->
                    throw ExtdataNotCreatedException(id, extdataId)

                else -> swaps += extdataSwap(dir, extdataId)
            }
        }
        val swapOf = { path: String -> swaps.first { path.startsWith(it.prefix) } }
        val written = extFiles.isNotEmpty() && pendingId == null
        stageAndCommit(fs, id, swaps, written) {
            incoming.map { file ->
                Triple(file, swapOf(file.path).stagedPath(file.path), file.open)
            }
        }
        try {
            recover(fs, id, extdataId)
        } catch (e: Exception) {
            // Put the old save back now: a game started with no `00000001/` formats it. Without
            // the commit mark recover() undoes the swap instead of finishing it.
            runCatching {
                fs.deleteTree(markPath(id))
                recover(fs, id, extdataId)
            }.exceptionOrNull()?.let { e.addSuppressed(it) }
            throw e
        }
        return PullResult(id, pendingId)
    }

    /**
     * Copies each file to its staged path, checks every staged file's size and hash, then writes
     * the commit mark (saying whether pending extdata is now written). On any failure the staged
     * folders are deleted and nothing else has changed.
     */
    private fun stageAndCommit(
        fs: SaveFs,
        titleId: String,
        swaps: List<Swap>,
        dropPending: Boolean,
        files: () -> List<Triple<IncomingFile, String, () -> InputStream>>
    ) {
        swaps.forEach { fs.deleteTree(it.staging) }
        try {
            val staged = files()
            for ((_, target, open) in staged) {
                open().use { input -> fs.openOutput(target).use { input.copyTo(it) } }
            }
            for ((file, target, _) in staged) {
                val size = fs.size(target)
                val hash = fs.openInput(target).use { sha256(it) }
                if (size != file.size || hash != file.sha256.lowercase()) {
                    throw SaveWriteException("'${file.path}' does not match its size and hash")
                }
            }
            fs.openOutput(markPath(titleId)).use {
                if (dropPending) it.write(DROP_PENDING.toByteArray())
            }
        } catch (e: Exception) {
            swaps.forEach { fs.deleteTree(it.staging) }
            throw e
        }
    }

    /**
     * Writes extdata a pull left pending, once the game has made the title's extdata folder with
     * its `metadata`: the pending files replace `user/` whole, as a pull would, and the pending
     * copy is then deleted. Returns true when it wrote them; false when nothing is pending or the
     * folder (or its `metadata`) is still missing, in which case the copy stays for next time.
     */
    fun retryPendingExtdata(
        fs: SaveFs,
        titleId: String,
        extdataId: Long? = AzaharLayout.defaultExtdataId(titleId)
    ): Boolean {
        val id = AzaharLayout.normalizeTitleId(titleId)
        if (extdataId == null) return false
        recover(fs, id, extdataId)
        val pending = pendingDir(id, extdataId)
        if (!fs.isDirectory(pending)) return false
        val dir = AzaharLayout.extdataDir(fs, extdataId) ?: return false
        if (!AzaharLayout.hasExtdataMetadata(fs, dir)) return false
        val swap = extdataSwap(dir, extdataId)
        val prefix = extdataPrefix(extdataId)
        stageAndCommit(fs, id, listOf(swap), dropPending = true) {
            scan(fs, pending, prefix).map { e ->
                val source = "$pending/${e.path.removePrefix(prefix)}"
                val file = IncomingFile(e.path, e.size, e.sha256) { fs.openInput(source) }
                Triple(file, swap.stagedPath(e.path), file.open)
            }
        }
        recover(fs, id, extdataId)
        return true
    }

    /**
     * Finishes or undoes a [writeSave] or [retryPendingExtdata] that was cut short. With the
     * commit mark, every staged folder is swapped in (and the pending extdata deleted when the
     * mark says it is written); without it, a replaced copy goes back where its folder is
     * missing. Left-over staged and replaced folders and the mark are then deleted. Never
     * touches Azahar's metadata or icon files.
     */
    fun recover(
        fs: SaveFs,
        titleId: String,
        extdataId: Long? = AzaharLayout.defaultExtdataId(titleId)
    ) {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val swaps = listOfNotNull(
            saveSwap(id),
            pendingSwap(id),
            extdataId?.let { e -> AzaharLayout.extdataDir(fs, e)?.let { extdataSwap(it, e) } }
        )
        val mark = markPath(id)
        val committed = fs.exists(mark)
        val dropPending = committed &&
            fs.openInput(mark).use { String(it.readBytes()) }.trim() == DROP_PENDING
        for (s in swaps) {
            if (committed && fs.isDirectory(s.staging)) {
                fs.deleteTree(s.replaced)
                if (fs.exists(s.target)) fs.rename(s.target, s.name + REPLACED_SUFFIX)
                fs.rename(s.staging, s.name)
            } else if (!committed && !fs.exists(s.target) && fs.isDirectory(s.replaced)) {
                fs.rename(s.replaced, s.name)
            }
            fs.deleteTree(s.staging)
            fs.deleteTree(s.replaced)
        }
        if (dropPending) fs.deleteTree("${AzaharLayout.dataDir(id)}/$PENDING_NAME")
        fs.deleteTree(mark)
    }

    private fun checkIncoming(incoming: List<IncomingFile>) {
        if (incoming.isEmpty()) throw SaveWriteException("a pulled save has no files")
        val paths = incoming.map { it.path }
        paths.forEach { AzaharLayout.requireSafeRelative(it) }
        if (paths.none { it.startsWith(SAVEDATA_PREFIX) }) {
            throw SaveWriteException("a pulled save has no save data")
        }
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
