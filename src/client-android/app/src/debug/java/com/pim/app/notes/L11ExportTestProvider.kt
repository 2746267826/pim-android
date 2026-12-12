package com.pim.app.notes

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Debug-only endpoint for the L11 launcher acceptance. It lets the real
 * CreateDocument(image/png) result write to an isolated app-private file without
 * depending on the interactive system picker.
 */
class L11ExportTestProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw FileNotFoundException("Missing export file name")
        require(
            name == File(name).name &&
                name !in setOf(".", "..") &&
                name == name.substringAfterLast('/'),
        ) { "Invalid export file name" }
        val directory = File(requireNotNull(context).filesDir, "l11-export-test")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create L11 export directory" }
        val file = File(directory, name)
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE,
        )
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "image/png"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val name = uri.lastPathSegment ?: return 0
        if (name != File(name).name || name in setOf(".", "..")) return 0
        val directory = File(requireNotNull(context).filesDir, "l11-export-test")
        val file = File(directory, name)
        return if (file.isFile && file.delete()) 1 else 0
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
