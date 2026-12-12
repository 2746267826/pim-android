package com.pim.app.notes

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.io.File
import java.io.FileNotFoundException

/**
 * Debug-only endpoint for the L11 launcher acceptance. It behaves like a real
 * DocumentsProvider over an isolated app-private directory so the formal
 * CreateDocument(image/png) flow can create, list and delete documents through
 * DocumentsContract without depending on the interactive system picker.
 */
class L11ExportTestProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun directory(): File {
        val dir = File(requireNotNull(context).filesDir, "l11-export-test")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create L11 export directory" }
        return dir
    }

    private fun fileOf(uri: Uri): File {
        val name = uri.lastPathSegment ?: throw FileNotFoundException("Missing export file name")
        require(
            name == File(name).name &&
                name !in setOf(".", "..") &&
                name == name.substringAfterLast('/'),
        ) { "Invalid export file name" }
        return File(directory(), name)
    }

    private fun documentIdOf(uri: Uri): String? {
        val segments = uri.pathSegments
        val index = segments.indexOf("document")
        val id = if (index >= 0 && index + 1 < segments.size) segments[index + 1] else null
        val safeId = id ?: return null
        return safeId.takeIf { it.isNotBlank() && it != ROOT_ID }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = fileOf(uri)
        // The write-failure regression arms this by making the target read-only semantics:
        // a "fail-<name>" sentinel file next to it makes the next write open fail.
        if ("w" in mode && File(file.parentFile, "fail-${file.name}").isFile) {
            throw java.io.IOException("L11 simulated provider write failure")
        }
        val flags = if ("w" in mode) {
            ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE
        } else {
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_ONLY
        }
        return ParcelFileDescriptor.open(file, flags)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val cursor = MatrixCursor(columns)
        val documentId = documentIdOf(uri)
        val files = if (documentId == null) {
            directory().listFiles()?.filter { it.isFile } ?: emptyList()
        } else {
            listOfNotNull(File(directory(), documentId).takeIf { it.isFile })
        }
        for (file in files) {
            val row = cursor.newRow()
            for (column in columns) {
                when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(file.name)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> row.add(file.name)
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add("image/png")
                    DocumentsContract.Document.COLUMN_SIZE -> row.add(file.length())
                    DocumentsContract.Document.COLUMN_FLAGS -> row.add(0)
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(file.lastModified())
                    else -> row.add(null)
                }
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String = "image/png"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        // Like a real DocumentsProvider: plain delete() is not supported (final on Android 14).
        throw UnsupportedOperationException("Delete not supported")
    }

    private fun deleteByDocumentId(documentId: String?): Boolean {
        DELETE_CALLS++
        DELETE_DOCUMENT_IDS.add(documentId)
        if (documentId.isNullOrBlank() || documentId == ROOT_ID) return false
        LAST_DELETE_ID = documentId
        val name = documentId.substringAfterLast('/')
        val target = File(directory(), name)
        val deleted = runCatching { target.delete() }.getOrDefault(false)
        android.util.Log.i("PimL11Delete", "provider delete name=$name deleted=$deleted existsAfter=${target.exists()} dir=${target.absolutePath}")
        return deleted
    }

    private fun documentIdFromExtras(extras: android.os.Bundle?): String? {
        if (extras == null) return null
        extras.getString("documentId")?.let { return it }
        for (key in listOf("documentUri", "document", "uri", "tree_document_uri")) {
            (extras.getParcelable<Uri>(key))?.lastPathSegment?.let { return it }
        }
        for (value in extras.keySet()) {
            (extras.getParcelable<Uri>(value))?.lastPathSegment?.let { return it }
            extras.getString(value)?.let { if (it.contains('/')) return it.substringAfterLast('/') }
        }
        return null
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
        android.util.Log.i("PimL11Delete", "provider call() method=$method arg=$arg extrasKeys=${extras?.keySet()?.joinToString(",")}")
        // DocumentsContract.deleteDocument calls METHOD_DELETE_DOCUMENT ("deleteDocument")
        // with the document URI in extras[EXTRA_DOCUMENT_URI] on the documents authority URI.
        if (method == "android:deleteDocument" || method == "deleteDocument") {
            val deleted = deleteByDocumentId(documentIdFromExtras(extras) ?: arg)
            return android.os.Bundle().apply { putBoolean("deleted", deleted) }
        }
        return super.call(method, arg, extras)
    }

    companion object {
        const val ROOT_ID = "root"
        @Volatile var RECEIVING_ACTIVITY: android.app.Activity? = null
        @Volatile var DELETE_CALLS = 0
        @Volatile var LAST_DELETE_ID: String? = null
        val DELETE_DOCUMENT_IDS: MutableList<String?> = java.util.Collections.synchronizedList(mutableListOf())
    }
}
