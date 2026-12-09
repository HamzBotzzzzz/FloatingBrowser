package com.ilham.floatingbrowser

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import java.lang.ref.WeakReference

/**
 * Jembatan antara WebChromeClient.onShowFileChooser() dan FilePickerActivity.
 * Menyimpan SATU callback upload yang sedang menunggu dan menjamin callback itu diselesaikan
 * tepat satu kali (dengan hasil atau null), apa pun yang terjadi.
 *
 * Semua fungsi dipanggil dari main thread.
 */
object UploadBridge {

    const val REQUEST_PICK = 4107

    class Request(val mimeTypes: List<String>, val allowMultiple: Boolean)

    private var callback: ValueCallback<Array<Uri>>? = null
    private var request: Request? = null
    private var onFinished: (() -> Unit)? = null
    private var picker: WeakReference<Activity>? = null

    fun hasPending(): Boolean = callback != null

    /** Permintaan aktif untuk FilePickerActivity, atau null bila tidak ada yang menunggu. */
    fun currentRequest(): Request? = if (callback != null) request else null

    /**
     * Daftarkan callback baru. Callback lama (jika ada) diselesaikan dengan null lebih dulu,
     * karena WebView hanya boleh punya satu file chooser aktif.
     * [finished] dipanggil sekali saat permintaan ini selesai (dipilih, dibatalkan, atau gagal).
     */
    fun begin(cb: ValueCallback<Array<Uri>>, req: Request, finished: () -> Unit) {
        cancel(notify = false)
        callback = cb
        request = req
        onFinished = finished
    }

    fun attach(activity: Activity) {
        picker = WeakReference(activity)
    }

    /** Dipanggil dari onDestroy picker. Bila callback masih menggantung, selesaikan dengan null. */
    fun detach(activity: Activity) {
        if (picker?.get() !== activity) return
        picker = null
        complete(null, notify = true)
    }

    /** Hasil dari picker. [uris] null berarti dibatalkan. */
    fun deliver(uris: Array<Uri>?) {
        complete(uris, notify = true)
    }

    /**
     * Batalkan permintaan yang menggantung dan tutup picker (termasuk layar pemilih sistem di atasnya).
     * [notify] false dipakai bila pemanggil sendiri yang mengurus tampilan setelahnya.
     */
    fun cancel(notify: Boolean = true) {
        val activity = picker?.get()
        picker = null
        complete(null, notify)
        activity?.let {
            it.finishActivity(REQUEST_PICK)
            it.finish()
        }
    }

    private fun complete(uris: Array<Uri>?, notify: Boolean) {
        val cb = callback ?: return
        val done = onFinished
        callback = null
        request = null
        onFinished = null
        if (notify) done?.invoke()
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

    /**
     * Izin dari result intent biasa hilang begitu FilePickerActivity selesai, padahal WebView
     * membaca file saat form dikirim. Karena itu izin dijadikan persistable bila provider mengizinkan.
     */
    fun takePermissions(resolver: ContentResolver, uris: Array<Uri>) {
        for (uri in uris) {
            try {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Provider tidak menawarkan izin persistable; pakai izin sementara saja.
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    /** Lepas semua izin persistable milik aplikasi ini (hanya dipakai oleh fitur upload). */
    fun releasePermissions(resolver: ContentResolver) {
        for (permission in resolver.persistedUriPermissions) {
            try {
                resolver.releasePersistableUriPermission(
                    permission.uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
        }
    }
}
