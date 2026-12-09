package com.ilham.floatingbrowser

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Provider kecil (hanya framework, tanpa AndroidX) yang mengubah file di shared storage menjadi
 * URI content:// untuk WebView. WebView berjalan di proses aplikasi ini, jadi provider tidak
 * perlu diekspor.
 *
 * Hanya file biasa di dalam shared storage yang dilayani, hanya mode baca.
 * Path dikanonikalkan agar "../" atau symlink tidak bisa keluar dari shared storage.
 */
class UploadFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = fileFor(uri)?.let { mimeOf(it) }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = fileFor(uri) ?: return null
        val columns: Array<out String> =
            projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = arrayOfNulls<Any?>(columns.size)
        for (i in columns.indices) {
            row[i] = when (columns[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("Hanya mode baca")
        val file = fileFor(uri) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    private fun fileFor(uri: Uri): File? {
        val segments = uri.pathSegments
        if (segments.size < 2 || segments[0] != PATH_PREFIX) return null
        return try {
            val requested = File("/" + segments.drop(1).joinToString("/")).canonicalFile
            val root = Environment.getExternalStorageDirectory().canonicalFile
            if (requested.path.startsWith(root.path + "/") && requested.isFile) requested else null
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        private const val PATH_PREFIX = "f"

        fun authority(context: Context): String = context.packageName + ".uploadfiles"

        /** content://<authority>/f/<segmen path file>. Nama file tetap menjadi segmen terakhir. */
        fun uriFor(context: Context, file: File): Uri {
            val builder = Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(PATH_PREFIX)
            file.absolutePath.split('/').filter { it.isNotEmpty() }.forEach { builder.appendPath(it) }
            return builder.build()
        }

        fun mimeOf(file: File): String {
            val ext = file.name.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
        }
    }
}
