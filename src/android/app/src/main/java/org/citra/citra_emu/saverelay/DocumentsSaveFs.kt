// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
//
// Azahar-Universal fork file.

package org.citra.citra_emu.saverelay

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import org.citra.citra_emu.model.CheapDocument
import org.citra.citra_emu.utils.FileUtil

/**
 * [SaveFs] over Azahar's user folder, the Storage Access Framework tree the player picked
 * (`PermissionsHandler.citraDirectory`, the same root `CitraApplication.documentsTree` is given).
 *
 * It asks the documents provider on every call instead of going through `DocumentsTree`:
 * that class refuses every path outside `/config/`, `/log/` and `/gpu_drivers/` in the vanilla
 * build, and it caches folder listings that the running game's own writes leave stale. Names
 * match without regard to case, as `DocumentsTree` matches them.
 */
class DocumentsSaveFs(private val resolver: ContentResolver, treeUri: Uri) : SaveFs {
    private val root: Uri = DocumentsContract.buildDocumentUriUsingTree(
        treeUri,
        DocumentsContract.getTreeDocumentId(treeUri)
    )

    private fun segments(path: String) = path.split('/').filter { it.isNotEmpty() }

    private fun child(parent: Uri, name: String): CheapDocument? {
        val children = FileUtil.listFiles(parent)
        return children.firstOrNull { it.filename == name }
            ?: children.firstOrNull { it.filename.equals(name, ignoreCase = true) }
    }

    /** The document at [path], with whether it is a folder; null when it is not there. */
    private fun resolve(path: String): Pair<Uri, Boolean>? {
        var uri = root
        var isDir = true
        for (name in segments(path)) {
            if (!isDir) return null
            val doc = child(uri, name) ?: return null
            uri = doc.uri
            isDir = doc.isDirectory
        }
        return uri to isDir
    }

    private fun require(path: String): Uri =
        resolve(path)?.first ?: throw FileNotFoundException(path)

    private fun ensureFolder(names: List<String>): Uri {
        var uri = root
        for (name in names) {
            val doc = child(uri, name)
            uri = when {
                doc == null -> DocumentsContract.createDocument(
                    resolver,
                    uri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    name
                ) ?: throw FileNotFoundException("cannot create folder '$name'")

                doc.isDirectory -> doc.uri

                else -> throw FileNotFoundException("'$name' is a file, not a folder")
            }
        }
        return uri
    }

    private fun column(path: String, name: String): Long {
        val uri = require(path)
        resolver.query(uri, arrayOf(name), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        throw FileNotFoundException("no $name for $path")
    }

    override fun exists(path: String): Boolean = resolve(path) != null

    override fun isDirectory(path: String): Boolean = resolve(path)?.second == true

    override fun list(path: String): List<String> {
        val (uri, isDir) = resolve(path) ?: return emptyList()
        if (!isDir) return emptyList()
        return FileUtil.listFiles(uri).map { it.filename }.sorted()
    }

    override fun size(path: String): Long = column(path, DocumentsContract.Document.COLUMN_SIZE)

    override fun lastModifiedMillis(path: String): Long =
        column(path, DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    override fun openInput(path: String): InputStream =
        resolver.openInputStream(require(path)) ?: throw FileNotFoundException(path)

    override fun openOutput(path: String): OutputStream {
        val names = segments(path)
        val parent = ensureFolder(names.dropLast(1))
        val existing = child(parent, names.last())
        val uri = when {
            existing == null -> DocumentsContract.createDocument(
                resolver,
                parent,
                "application/octet-stream",
                names.last()
            ) ?: throw FileNotFoundException("cannot create '$path'")

            existing.isDirectory -> throw FileNotFoundException("'$path' is a folder")

            else -> existing.uri
        }
        return resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException(path)
    }

    override fun rename(path: String, newName: String) {
        DocumentsContract.renameDocument(resolver, require(path), newName)
            ?: throw FileNotFoundException("cannot rename '$path' to '$newName'")
    }

    override fun deleteTree(path: String) {
        val uri = resolve(path)?.first ?: return
        if (!DocumentsContract.deleteDocument(resolver, uri)) {
            throw FileNotFoundException("cannot delete '$path'")
        }
    }
}
