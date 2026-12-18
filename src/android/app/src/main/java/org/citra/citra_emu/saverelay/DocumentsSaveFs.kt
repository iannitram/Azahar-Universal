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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.citra.citra_emu.model.CheapDocument

/**
 * [SaveFs] over Azahar's user folder, the Storage Access Framework tree the player picked
 * (`PermissionsHandler.citraDirectory`, the same root `CitraApplication.documentsTree` is given).
 *
 * It asks the documents provider on every call instead of going through `DocumentsTree`:
 * that class refuses every path outside `/config/`, `/log/` and `/gpu_drivers/` in the vanilla
 * build, and it caches folder listings that the running game's own writes leave stale. Names
 * match without regard to case, as `DocumentsTree` matches them.
 */
class DocumentsSaveFs(private val resolver: ContentResolver, private val treeUri: Uri) : SaveFs {
    private val root: Uri = DocumentsContract.buildDocumentUriUsingTree(
        treeUri,
        DocumentsContract.getTreeDocumentId(treeUri)
    )

    private fun validateSegment(name: String) {
        if (name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.code < 0x20 }
        ) {
            throw FileNotFoundException("unsafe path segment")
        }
    }

    private fun segments(path: String): List<String> =
        path.split('/').filter { it.isNotEmpty() }.onEach { validateSegment(it) }

    private fun listChildren(parent: Uri): List<CheapDocument> {
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(parent)
        )
        val cursor = resolver.query(childrenUri, columns, null, null, null)
            ?: throw IOException("documents provider returned null cursor")
        val results = ArrayList<CheapDocument>()
        cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIdx < 0 || nameIdx < 0) {
                throw IOException("documents provider missing required columns")
            }
            while (c.moveToNext()) {
                val docId = c.getString(idIdx) ?: continue
                val name = c.getString(nameIdx) ?: continue
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) ?: "" else ""
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                results += CheapDocument(name, mime, docUri)
            }
        }
        return results
    }

    private fun child(parent: Uri, name: String): CheapDocument? {
        val children = listChildren(parent)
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
        return listChildren(uri).map { it.filename }.sorted()
    }

    override fun size(path: String): Long = column(path, DocumentsContract.Document.COLUMN_SIZE)

    override fun lastModifiedMillis(path: String): Long =
        column(path, DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    override fun openInput(path: String): InputStream =
        resolver.openInputStream(require(path)) ?: throw FileNotFoundException(path)

    override fun openOutput(path: String): OutputStream {
        val names = segments(path)
        if (names.isEmpty()) throw FileNotFoundException("cannot open root for writing")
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
        return try {
            resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException(path)
        } catch (e: Exception) {
            if (existing == null) {
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            }
            throw e
        }
    }

    override fun rename(path: String, newName: String) {
        if (segments(path).isEmpty()) throw FileNotFoundException("cannot rename root")
        validateSegment(newName)
        DocumentsContract.renameDocument(resolver, require(path), newName)
            ?: throw FileNotFoundException("cannot rename '$path' to '$newName'")
    }

    override fun deleteTree(path: String) {
        if (segments(path).isEmpty()) throw FileNotFoundException("cannot delete root")
        val uri = resolve(path)?.first ?: return
        if (!DocumentsContract.deleteDocument(resolver, uri)) {
            throw FileNotFoundException("cannot delete '$path'")
        }
    }
}
