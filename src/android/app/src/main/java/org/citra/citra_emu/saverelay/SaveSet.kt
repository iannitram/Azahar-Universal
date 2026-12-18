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
 * What a pull did. When [extdataPendingIds] is not empty the save was written but this device
 * has no extdata folder yet for those ids, so their pulled extdata is kept beside the save and
 * written by [SaveMap.retryPendingExtdata] once the game has made the folders.
 */
data class PullResult(val titleId: String, val extdataPendingIds: List<Long> = emptyList()) {
    /** The first pending id, or null when nothing waits. */
    val extdataPendingId: Long? get() = extdataPendingIds.firstOrNull()

    val extdataPending: Boolean get() = extdataPendingIds.isNotEmpty()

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

    /** In the commit mark: the pending extdata is all written, so [recover] deletes it. */
    private const val DROP_PENDING = "drop-pending"

    /** In the commit mark, one line per extdata id whose `user/` the write swaps. */
    private const val MARK_EXTDATA = "extdata "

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
     * The title's save and extdata as one save set. [extdataIds] default to the one the title id
     * gives ([AzaharLayout.defaultExtdataIds]); the sync hooks pass every id the game's exheader
     * names. An empty list leaves extdata out, except pulled extdata still waiting for its folder
     * ([PENDING_NAME]), which always counts, so a push never drops it. A missing or empty folder
     * is reported, never created; a title without extdata yields its save alone. Call [recover]
     * first if a pull may have been cut short.
     */
    fun localSave(
        fs: SaveFs,
        titleId: String,
        extdataIds: List<Long> = AzaharLayout.defaultExtdataIds(titleId)
    ): LocalSave {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val save = AzaharLayout.saveDir(id)
        val ownIds = extdataIds.map { AzaharLayout.requireExtdataId(it) }.distinct()
        val ids = (ownIds + pendingIds(fs, id)).distinct()
        val sources = ids.mapNotNull { e ->
            extdataSource(fs, id, e, e in ownIds)?.let { e to it }
        }
        if (!fs.isDirectory(save) && sources.isEmpty()) return LocalSave.NoFolder
        val entries = scan(fs, save, SAVEDATA_PREFIX) +
            sources.flatMap { (e, source) -> scan(fs, source.first, extdataPrefix(e)) }
        if (entries.none { it.path.startsWith(SAVEDATA_PREFIX) }) return LocalSave.Empty
        val formatted = ids.isNotEmpty() && ids.all { e ->
            AzaharLayout.extdataDir(fs, e)?.let { AzaharLayout.hasExtdataMetadata(fs, it) } == true
        }
        return LocalSave.Present(
            SaveSet(entries.sortedWith(compareBy(pathOrder) { it.path })),
            AzaharLayout.hasMetadata(fs, id),
            formatted,
            sources.any { it.second.second }
        )
    }

    /**
     * Where one extdata id's files are read from: its `user/` folder when it belongs to this title,
     * has Azahar's `metadata` and already holds player files (so newer game data is never shadowed
     * by an older pending copy), else its pending copy when there is one, else its `user/` folder.
     * The flag says whether it is the pending copy. Null when neither exists.
     */
    private fun extdataSource(
        fs: SaveFs,
        titleId: String,
        extdataId: Long,
        owned: Boolean
    ): Pair<String, Boolean>? {
        val dir = AzaharLayout.extdataDir(fs, extdataId)
        if (
            owned &&
            dir != null &&
            AzaharLayout.hasExtdataMetadata(fs, dir) &&
            hasExtdataUserFiles(fs, dir)
        ) {
            return "$dir/${AzaharLayout.EXTDATA_USER}" to false
        }
        val pending = pendingDir(titleId, extdataId)
        if (fs.isDirectory(pending)) return pending to true
        if (!owned || dir == null) return null
        return "$dir/${AzaharLayout.EXTDATA_USER}" to false
    }

    /** True when the extdata folder [dir] has player files in its `user/` folder. */
    private fun hasExtdataUserFiles(fs: SaveFs, dir: String): Boolean =
        AzaharLayout.filesUnder(fs, "$dir/${AzaharLayout.EXTDATA_USER}")
            .any { rel -> rel.split('/').none { it.startsWith(RESERVED_PREFIX) } }

    /** The ids that have pulled extdata waiting in [PENDING_NAME], sorted. */
    fun pendingIds(fs: SaveFs, titleId: String): List<Long> {
        val dir = "${AzaharLayout.dataDir(AzaharLayout.normalizeTitleId(titleId))}/$PENDING_NAME"
        return fs.list(dir)
            .filter { hex8lower.matches(it) && fs.isDirectory("$dir/$it") }
            .map { it.toLong(16) }
            .filter { it in 1 until AzaharLayout.SHARED_EXTDATA_FIRST }
            .sorted()
    }

    private val hex8lower = Regex("^[0-9a-f]{8}$")

    /**
     * Every file of the local save set with the user-folder path it is read from, as
     * [localSave] counts them; for copying the set out (the sync hooks stage it for save-relay).
     */
    fun localFiles(
        fs: SaveFs,
        titleId: String,
        extdataIds: List<Long> = AzaharLayout.defaultExtdataIds(titleId)
    ): List<Pair<FileEntry, String>> {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val ownIds = extdataIds.map { AzaharLayout.requireExtdataId(it) }.distinct()
        val ids = (ownIds + pendingIds(fs, id)).distinct()
        val save = AzaharLayout.saveDir(id)
        val withSource = { dir: String, prefix: String ->
            scan(fs, dir, prefix).map { it to "$dir/${it.path.removePrefix(prefix)}" }
        }
        return (
            withSource(save, SAVEDATA_PREFIX) +
                ids.flatMap { e ->
                    extdataSource(fs, id, e, e in ownIds)?.let {
                        withSource(it.first, extdataPrefix(e))
                    } ?: emptyList()
                }
            ).sortedWith(compareBy(pathOrder) { it.first.path })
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
    private class Swap(
        val parent: String,
        val name: String,
        val prefix: String,
        val extdataId: Long? = null
    ) {
        val target get() = "$parent/$name"
        val staging get() = "$parent/$name$STAGING_SUFFIX"
        val replaced get() = "$parent/$name$REPLACED_SUFFIX"
        fun stagedPath(savePath: String) = "$staging/${savePath.removePrefix(prefix)}"
    }

    private fun saveSwap(titleId: String) =
        Swap(AzaharLayout.dataDir(titleId), AzaharLayout.SAVE_ARCHIVE, SAVEDATA_PREFIX)

    private fun extdataSwap(dir: String, extdataId: Long) =
        Swap(dir, AzaharLayout.EXTDATA_USER, extdataPrefix(extdataId), extdataId)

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
     * it, with its size limits and icon. When an id has no such folder at all, the save is still
     * written and that id's extdata is kept in [PENDING_NAME] for [retryPendingExtdata]; the
     * result says so ([PullResult.note]). When the folder is there without its `metadata`,
     * nothing is written ([ExtdataNotCreatedException]).
     *
     * Extdata paths must name one of [extdataIds]. An id the pull does not carry keeps this
     * device's extdata (and any pending copy) as it is. Files go to `<folder>.save-relay-incoming/`
     * first and are checked against their sizes and hashes; then a commit mark is written and the
     * staged folders replace `00000001/`, each written id's `user/` and the pending folder. A
     * cut-short write is finished or undone by [recover]. Files the pulled save lacks are gone
     * afterwards.
     */
    fun writeSave(
        fs: SaveFs,
        titleId: String,
        incoming: List<IncomingFile>,
        extdataIds: List<Long> = AzaharLayout.defaultExtdataIds(titleId),
        pendingOnlyExtdataIds: List<Long> = emptyList()
    ): PullResult {
        val id = AzaharLayout.normalizeTitleId(titleId)
        checkIncoming(incoming)
        val ids = extdataIds.map { AzaharLayout.requireExtdataId(it) }.distinct()
        val pendingOnly = pendingOnlyExtdataIds
            .map { AzaharLayout.requireExtdataId(it) }
            .filter { it !in ids }
            .distinct()
        val byId = incoming.filter { it.path.startsWith(EXTDATA_PREFIX) }
            .groupBy { AzaharLayout.extdataIdOf(it.path) }
        byId.keys.forEach { got ->
            val allowedPendingOnly = got in pendingOnly && AzaharLayout.extdataDir(fs, got) == null
            if (got !in ids && !allowedPendingOnly) {
                val want = ids.joinToString { "%08x".format(it) }.ifEmpty { "none" }
                throw SaveWriteException(
                    "the pulled extdata ${"%08x".format(got)} is not this title's ($want)"
                )
            }
        }
        recover(fs, id, ids)
        if (!AzaharLayout.hasMetadata(fs, id)) throw SaveNotFormattedException(id)

        val save = saveSwap(id)
        val staged = incoming.filter { it.path.startsWith(SAVEDATA_PREFIX) }
            .map { Triple(it, save.stagedPath(it.path), it.open) }.toMutableList()
        val swaps = mutableListOf(save)
        val newPending = mutableListOf<IncomingFile>()
        val pendingIds = mutableListOf<Long>()
        for ((e, files) in byId.entries.sortedBy { it.key }) {
            if (e !in ids) {
                newPending += files
                pendingIds += e
                continue
            }
            val dir = AzaharLayout.extdataDir(fs, e)
            when {
                dir == null -> {
                    newPending += files
                    pendingIds += e
                }

                !AzaharLayout.hasExtdataMetadata(fs, dir) -> throw ExtdataNotCreatedException(id, e)

                else -> {
                    val swap = extdataSwap(dir, e)
                    swaps += swap
                    staged += files.map { Triple(it, swap.stagedPath(it.path), it.open) }
                }
            }
        }
        // The pending folder is replaced whole: the newly pending ids plus the ones the pull does
        // not carry, which stay as they were.
        val kept = pendingIds(fs, id).filter { it !in byId.keys }
        val hadPending = fs.exists(pendingSwap(id).target)
        val dropPending = reshapePending(fs, id, newPending, kept, swaps, staged)
        stageAndCommit(fs, id, swaps, dropPending, staged)
        try {
            recover(fs, id, ids)
        } catch (e: Exception) {
            // Put every old folder back now: a game started with no `00000001/` formats it, and a
            // partial multi-folder swap must not leave save and extdata on different revisions.
            runCatching {
                rollbackSwaps(fs, id, ids, createdPending = !hadPending)
            }.exceptionOrNull()?.let { e.addSuppressed(it) }
            throw e
        }
        return PullResult(id, pendingIds)
    }

    /**
     * Adds the pending folder to a write when it changes: staged with [newPending] and copies of
     * the [kept] ids' pending files. Returns true when the write empties it (the commit mark
     * then says to delete it), false otherwise.
     */
    private fun reshapePending(
        fs: SaveFs,
        titleId: String,
        newPending: List<IncomingFile>,
        kept: List<Long>,
        swaps: MutableList<Swap>,
        staged: MutableList<Triple<IncomingFile, String, () -> InputStream>>
    ): Boolean {
        val before = pendingIds(fs, titleId)
        if (newPending.isEmpty() && kept.size == before.size) return false
        if (newPending.isEmpty() && kept.isEmpty()) return true
        val swap = pendingSwap(titleId)
        swaps += swap
        staged += newPending.map { Triple(it, swap.stagedPath(it.path), it.open) }
        for (e in kept) {
            val dir = pendingDir(titleId, e)
            val prefix = extdataPrefix(e)
            staged += scan(fs, dir, prefix).map { entry ->
                val source = "$dir/${entry.path.removePrefix(prefix)}"
                val file =
                    IncomingFile(entry.path, entry.size, entry.sha256) { fs.openInput(source) }
                Triple(file, swap.stagedPath(entry.path), file.open)
            }
        }
        return false
    }

    /**
     * Copies each file to its staged path, checks every staged file's size and hash, then writes
     * the commit mark (naming the extdata ids it swaps, and saying whether the pending extdata is
     * now all written). On any failure the staged folders are deleted and nothing else has
     * changed.
     */
    private fun stageAndCommit(
        fs: SaveFs,
        titleId: String,
        swaps: List<Swap>,
        dropPending: Boolean,
        staged: List<Triple<IncomingFile, String, () -> InputStream>>
    ) {
        swaps.forEach { fs.deleteTree(it.staging) }
        try {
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
            val lines = swaps.mapNotNull { it.extdataId }
                .map { "$MARK_EXTDATA${AzaharLayout.extdataKey(it)}" } +
                listOfNotNull(DROP_PENDING.takeIf { dropPending })
            fs.openOutput(markPath(titleId)).use {
                it.write(lines.joinToString("\n").toByteArray())
            }
        } catch (e: Exception) {
            runCatching { fs.deleteTree(markPath(titleId)) }
            swaps.forEach { runCatching { fs.deleteTree(it.staging) } }
            throw e
        }
    }

    /**
     * The pending extdata ids that are ready to install: each is in [extdataIds] and this device
     * already has its extdata folder with Azahar's `metadata`, so [retryPendingExtdata] can write
     * it. Pending data whose folder is still missing is not ready. The sync hooks ask this before
     * a checkpoint, because [localFiles] reads a pending copy in preference to the real folder.
     */
    fun readyPendingExtdata(fs: SaveFs, titleId: String, extdataIds: List<Long>): List<Long> {
        val ids = extdataIds.map { AzaharLayout.requireExtdataId(it) }.distinct()
        return pendingIds(fs, titleId).filter { pendingReady(fs, it, ids) }
    }

    /** True when pending extdata [e] names one of [ids] and its folder has Azahar's `metadata`. */
    private fun pendingReady(fs: SaveFs, e: Long, ids: List<Long>): Boolean =
        e in ids && AzaharLayout.extdataDir(fs, e)?.let {
            AzaharLayout.hasExtdataMetadata(fs, it)
        } == true

    /**
     * Writes extdata a pull left pending, once the game has made the title's extdata folder with
     * its `metadata`: for each such id the pending files replace `user/` whole, as a pull would,
     * and that id's pending copy is then deleted; ids whose folder (or `metadata`) is still
     * missing stay pending for next time. When [keepExisting] is true (#61), an id whose `user/`
     * folder already has player files written by the game is kept as is and its superseded pending
     * copy is discarded instead of overwriting the game's data. Returns true when it wrote any.
     */
    fun retryPendingExtdata(
        fs: SaveFs,
        titleId: String,
        extdataIds: List<Long> = AzaharLayout.defaultExtdataIds(titleId),
        keepExisting: Boolean = false
    ): Boolean {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val ids = extdataIds.map { AzaharLayout.requireExtdataId(it) }.distinct()
        recover(fs, id, ids)
        val pending = pendingIds(fs, id)
        val ready = pending.filter { pendingReady(fs, it, ids) }
        if (ready.isEmpty()) return false
        val toInstall = if (keepExisting) {
            ready.filter { e -> !hasExtdataUserFiles(fs, AzaharLayout.extdataDir(fs, e)!!) }
        } else {
            ready
        }
        val swaps = mutableListOf<Swap>()
        val staged = mutableListOf<Triple<IncomingFile, String, () -> InputStream>>()
        for (e in toInstall) {
            val swap = extdataSwap(AzaharLayout.extdataDir(fs, e)!!, e)
            swaps += swap
            val dir = pendingDir(id, e)
            val prefix = extdataPrefix(e)
            staged += scan(fs, dir, prefix).map { entry ->
                val source = "$dir/${entry.path.removePrefix(prefix)}"
                val file =
                    IncomingFile(entry.path, entry.size, entry.sha256) { fs.openInput(source) }
                Triple(file, swap.stagedPath(entry.path), file.open)
            }
        }
        val dropPending =
            reshapePending(fs, id, emptyList(), pending - ready.toSet(), swaps, staged)
        stageAndCommit(fs, id, swaps, dropPending, staged)
        try {
            recover(fs, id, ids + toInstall)
        } catch (e: Exception) {
            runCatching {
                rollbackSwaps(fs, id, ids + toInstall)
            }.exceptionOrNull()?.let { e.addSuppressed(it) }
            throw e
        }
        return toInstall.isNotEmpty()
    }

    /**
     * Finishes or undoes a [writeSave] or [retryPendingExtdata] that was cut short. With the
     * commit mark, every staged folder is swapped in (and the pending extdata deleted when the
     * mark says it is all written); without it, a replaced copy goes back where its folder is
     * missing. Left-over staged and replaced folders and the mark are then deleted. The extdata
     * ids looked at are [extdataIds] and the ones the mark names. Never touches Azahar's
     * metadata or icon files.
     */
    fun recover(
        fs: SaveFs,
        titleId: String,
        extdataIds: List<Long> = AzaharLayout.defaultExtdataIds(titleId)
    ) {
        val id = AzaharLayout.normalizeTitleId(titleId)
        val mark = markPath(id)
        val committed = fs.exists(mark)
        val lines = if (committed) {
            fs.openInput(mark).use { String(it.readBytes()) }.lines().map { it.trim() }
        } else {
            emptyList()
        }
        val dropPending = DROP_PENDING in lines
        val markIds = lines.filter { it.startsWith(MARK_EXTDATA) }
            .mapNotNull { it.removePrefix(MARK_EXTDATA).toLongOrNull(16) }
            .filter { it in 1 until AzaharLayout.SHARED_EXTDATA_FIRST }
        val ids = (extdataIds.map { AzaharLayout.requireExtdataId(it) } + markIds).distinct()
        val swaps = listOf(saveSwap(id), pendingSwap(id)) +
            ids.mapNotNull { e -> AzaharLayout.extdataDir(fs, e)?.let { extdataSwap(it, e) } }
        // Pass 1: perform all renames without deleting any replaced backups, so a failure
        // partway through a multi-folder swap can still roll back every earlier folder.
        for (s in swaps) {
            if (committed && fs.isDirectory(s.staging)) {
                if (fs.exists(s.target)) {
                    fs.deleteTree(s.replaced)
                    fs.rename(s.target, s.name + REPLACED_SUFFIX)
                }
                fs.rename(s.staging, s.name)
            } else if (!committed && !fs.exists(s.target) && fs.isDirectory(s.replaced)) {
                fs.rename(s.replaced, s.name)
            }
        }
        // Pass 2: delete replaced backups, leftover staging dirs, pending dir, and commit mark
        // only after every swap rename succeeded.
        for (s in swaps) {
            fs.deleteTree(s.staging)
            fs.deleteTree(s.replaced)
        }
        if (dropPending) fs.deleteTree("${AzaharLayout.dataDir(id)}/$PENDING_NAME")
        fs.deleteTree(mark)
    }

    /**
     * Rolls back an interrupted multi-folder swap before removing the commit mark: restores every
     * folder that has a [REPLACED_SUFFIX] backup (removing any newly swapped-in target first), then
     * cleans up all staging folders and the commit mark.
     */
    private fun rollbackSwaps(
        fs: SaveFs,
        titleId: String,
        extdataIds: List<Long>,
        createdPending: Boolean = false
    ) {
        val mark = markPath(titleId)
        val markIds = if (fs.exists(mark)) {
            runCatching {
                fs.openInput(mark).use { String(it.readBytes()) }.lines()
                    .map { it.trim() }
                    .filter { it.startsWith(MARK_EXTDATA) }
                    .mapNotNull { it.removePrefix(MARK_EXTDATA).toLongOrNull(16) }
                    .filter { it in 1 until AzaharLayout.SHARED_EXTDATA_FIRST }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val ids = (extdataIds.map { AzaharLayout.requireExtdataId(it) } + markIds).distinct()
        val swaps = listOf(saveSwap(titleId), pendingSwap(titleId)) +
            ids.mapNotNull { e -> AzaharLayout.extdataDir(fs, e)?.let { extdataSwap(it, e) } }
        var firstError: Exception? = null
        for (s in swaps) {
            try {
                if (fs.isDirectory(s.replaced)) {
                    if (fs.exists(s.target) && !fs.isDirectory(s.staging)) {
                        fs.deleteTree(s.target)
                    }
                    if (!fs.exists(s.target)) {
                        fs.rename(s.replaced, s.name)
                    }
                } else if (createdPending && s.name == PENDING_NAME &&
                    fs.exists(s.target) && !fs.isDirectory(s.staging)
                ) {
                    fs.deleteTree(s.target)
                }
                fs.deleteTree(s.staging)
                if (fs.exists(s.target)) {
                    fs.deleteTree(s.replaced)
                }
            } catch (e: Exception) {
                if (firstError == null) firstError = e else firstError.addSuppressed(e)
            }
        }
        try {
            fs.deleteTree(mark)
        } catch (e: Exception) {
            if (firstError == null) firstError = e else firstError.addSuppressed(e)
        }
        firstError?.let { throw it }
    }

    private fun checkIncoming(incoming: List<IncomingFile>) {
        if (incoming.isEmpty()) throw SaveWriteException("a pulled save has no files")
        val paths = incoming.map { it.path }
        paths.forEach { AzaharLayout.requireSafeRelative(it) }
        if (paths.none { it.startsWith(SAVEDATA_PREFIX) }) {
            throw SaveWriteException("a pulled save has no save data")
        }
        paths.firstOrNull {
            (!it.startsWith(SAVEDATA_PREFIX) && !it.startsWith(EXTDATA_PREFIX)) ||
                it.split('/').any { seg -> seg.startsWith(RESERVED_PREFIX) }
        }?.let {
            throw SaveWriteException("'$it' is outside savedata/ and extdata/ or reserved")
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
