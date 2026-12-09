package com.ilham.floatingbrowser

import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback

/**
 * Jembatan antara WebChromeClient.onShowFileChooser() dan FileManagerWindow.
 * Menyimpan SATU callback upload yang sedang menunggu dan menjamin callback itu diselesaikan
 * tepat satu kali (dengan hasil atau null), apa pun yang terjadi.
 *
 * Semua fungsi dipanggil dari main thread.
 */
object UploadBridge {

    class Request(val mimeTypes: List<String>, val allowMultiple: Boolean)

    private var callback: ValueCallback<Array<Uri>>? = null
    private var request: Request? = null

    fun hasPending(): Boolean = callback != null

    /** Permintaan aktif, atau null bila tidak ada callback yang menunggu. */
    fun currentRequest(): Request? = if (callback != null) request else null

    /**
     * Daftarkan callback baru. Callback lama (jika ada) diselesaikan dengan null lebih dulu,
     * karena WebView hanya boleh punya satu file chooser aktif.
     */
    fun begin(cb: ValueCallback<Array<Uri>>, req: Request) {
        cancel()
        callback = cb
        request = req
    }

    /** Hasil pemilihan file. [uris] null berarti dibatalkan. No-op bila tidak ada callback. */
    fun deliver(uris: Array<Uri>?) {
        complete(uris)
    }

    /** Batalkan permintaan yang menggantung (callback diselesaikan dengan null). */
    fun cancel() {
        complete(null)
    }

    private fun complete(uris: Array<Uri>?) {
        val cb = callback ?: return
        // Dikosongkan SEBELUM dipanggil, sehingga callback tidak pernah diselesaikan dua kali.
        callback = null
        request = null
        cb.onReceiveValue(uris)
    }

    /**
     * Ubah accept="" dari website menjadi daftar tipe MIME.
     * Mendukung tipe wildcard gambar, "application/pdf", ".pdf", dan daftar dipisah koma.
     * Kosong atau tidak dikenali -> semua tipe.
     */
    fun normalizeMimeTypes(accept: Array<String>?): List<String> {
        val result = LinkedHashSet<String>()
        accept?.forEach { entry ->
            entry.split(',').forEach { raw ->
                val type = raw.trim().lowercase()
                if (type.startsWith(".")) {
                    MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(type.substring(1))
                        ?.let { result.add(it) }
                } else if (type.contains('/')) {
                    result.add(type)
                }
            }
        }
        if (result.isEmpty() || result.contains("*/*")) return listOf("*/*")
        return result.toList()
    }
}
