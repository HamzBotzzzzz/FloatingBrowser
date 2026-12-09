package com.ilham.floatingbrowser

import android.content.Context
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import java.util.Date

/**
 * Satu baris di File Manager: folder atau file.
 * [uri] adalah URI dokumen (content://) yang aman dibaca lewat ContentResolver.
 * [treeUri] dan [docId] dipakai untuk menelusuri isi folder.
 */
class FileEntry(
    val treeUri: Uri,
    val docId: String,
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val modified: Long,
    val isDir: Boolean
)

/** Adapter daftar sederhana (ListView bawaan framework, tanpa dependensi tambahan). */
class FileManagerAdapter(context: Context) : BaseAdapter() {

    private val appContext: Context = context
    private val inflater = LayoutInflater.from(context)
    private val dateFormat = DateFormat.getMediumDateFormat(context)
    private var items: List<FileEntry> = emptyList()

    fun submit(list: List<FileEntry>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): FileEntry = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = convertView
            ?: inflater.inflate(R.layout.item_file_entry, parent, false).also { it.tag = Holder(it) }
        val holder = row.tag as Holder
        val entry = items[position]

        holder.icon.setImageResource(iconFor(entry))
        holder.name.text = entry.name
        holder.info.text = infoFor(entry)
        return row
    }

    private fun infoFor(entry: FileEntry): String {
        if (entry.isDir) return appContext.getString(R.string.fm_folder_label)
        val parts = ArrayList<String>(2)
        if (entry.size >= 0) parts.add(Formatter.formatShortFileSize(appContext, entry.size))
        if (entry.modified > 0) parts.add(dateFormat.format(Date(entry.modified)))
        return parts.joinToString(" · ")
    }

    private fun iconFor(entry: FileEntry): Int {
        if (entry.isDir) return R.drawable.fm_ic_folder
        val mime = entry.mime.lowercase()
        val ext = entry.name.substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("image/") || ext in IMAGE_EXT -> R.drawable.fm_ic_image
            mime == "application/pdf" ||
                mime.startsWith("text/") ||
                mime.contains("word") ||
                mime.contains("excel") ||
                mime.contains("powerpoint") ||
                mime.contains("spreadsheet") ||
                mime.contains("presentation") ||
                mime.contains("officedocument") ||
                ext in DOC_EXT -> R.drawable.fm_ic_doc
            else -> R.drawable.fm_ic_file
        }
    }

    private class Holder(row: View) {
        val icon: ImageView = row.findViewById(R.id.fm_item_icon)
        val name: TextView = row.findViewById(R.id.fm_item_name)
        val info: TextView = row.findViewById(R.id.fm_item_info)
    }

    private companion object {
        val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
        val DOC_EXT = setOf("pdf", "txt", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "rtf", "odt")
    }
}
