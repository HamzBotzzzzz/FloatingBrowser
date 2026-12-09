package com.ilham.floatingbrowser

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.lang.ref.WeakReference

/**
 * Izin akses folder (Storage Access Framework) untuk FileManagerWindow.
 *
 * Android 13 tidak mengizinkan membaca "/sdcard/" secara bebas tanpa MANAGE_EXTERNAL_STORAGE,
 * jadi pengguna memilih folder sekali lewat ACTION_OPEN_DOCUMENT_TREE. Izin disimpan permanen
 * (persistable) dan FileManagerWindow menelusuri folder itu lewat ContentResolver.
 *
 * Layar pemilih folder milik sistem hanya bisa dibuka oleh Activity, sehingga
 * [FolderAccessActivity] dipakai sebagai relay transparan, hanya untuk langkah ini.
 *
 * Semua fungsi dipanggil dari main thread.
 */
object FolderAccess {

    const val REQUEST_TREE = 4108

    enum class Result { GRANTED, CANCELED, FAILED }

    /** Satu folder yang sudah diizinkan pengguna. */
    class Root(val treeUri: Uri, val docId: String)

    /** Diisi FloatingService selama hidup dan dikosongkan saat berhenti. */
    var listener: ((Result) -> Unit)? = null

    private var activity: WeakReference<Activity>? = null
    private var pending = false

    fun isPending(): Boolean = pending

    /**
     * Buka relay Activity. Harus dipanggil selagi overlay masih terlihat (izin SYSTEM_ALERT_WINDOW
     * mengizinkan service memulai activity). Mengembalikan false bila gagal.
     */
    fun launch(context: Context): Boolean {
        if (pending) return true
        pending = true
        return try {
            context.startActivity(
                Intent(context, FolderAccessActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: RuntimeException) {
            pending = false
            false
        }
    }

    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    /** Dipanggil dari onDestroy relay. Bila belum ada hasil, dianggap dibatalkan. */
    fun detach(activity: Activity) {
        if (this.activity?.get() !== activity) return
        this.activity = null
        complete(Result.CANCELED)
    }

    /** Hasil dari relay. [uri] null berarti pengguna membatalkan. */
    fun finish(resolver: ContentResolver, uri: Uri?) {
        val result = when {
            uri == null -> Result.CANCELED
            takeGrant(resolver, uri) -> Result.GRANTED
            else -> Result.FAILED
        }
        complete(result)
    }

    /** Batalkan dan tutup relay (mis. service berhenti saat pemilih folder terbuka). */
    fun cancel() {
        val relay = activity?.get()
        activity = null
        complete(Result.CANCELED)
        relay?.let {
            it.finishActivity(REQUEST_TREE)
            it.finish()
        }
    }

    private fun complete(result: Result) {
        if (!pending) return
        pending = false
        listener?.invoke(result)
    }

    private fun takeGrant(resolver: ContentResolver, uri: Uri): Boolean {
        if (!DocumentsContract.isTreeUri(uri)) return false
        return try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (e: SecurityException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /** Daftar folder yang masih punya izin baca. */
    fun roots(resolver: ContentResolver): List<Root> {
        val result = ArrayList<Root>()
        for (permission in resolver.persistedUriPermissions) {
            if (!permission.isReadPermission || !DocumentsContract.isTreeUri(permission.uri)) continue
            try {
                result.add(Root(permission.uri, DocumentsContract.getTreeDocumentId(permission.uri)))
            } catch (e: IllegalArgumentException) {
                // URI rusak; lewati.
            }
        }
        return result
    }

    /**
     * Izin file tunggal sisa Tahap 6 (pemilih sistem) tidak dipakai lagi dan dilepas.
     * Izin folder (tree) TIDAK disentuh karena itu satu-satunya cara File Manager membaca file.
     */
    fun releaseLegacyPermissions(resolver: ContentResolver) {
        for (permission in resolver.persistedUriPermissions) {
            if (DocumentsContract.isTreeUri(permission.uri)) continue
            var flags = 0
            if (permission.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (permission.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (flags == 0) continue
            try {
                resolver.releasePersistableUriPermission(permission.uri, flags)
            } catch (e: SecurityException) {
                // Sudah tidak ada; abaikan.
            }
        }
    }
}
