package com.ilham.floatingbrowser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebChromeClient

/**
 * Activity transparan tanpa UI. Overlay tidak bisa memanggil pemilih file langsung, jadi
 * activity ini meluncurkan Storage Access Framework (ACTION_OPEN_DOCUMENT), menerima hasilnya,
 * meneruskannya ke UploadBridge, lalu menutup diri.
 *
 * Tidak butuh izin storage: pengguna memilih file lewat pemilih sistem dan aplikasi hanya
 * menerima URI untuk file yang dipilih.
 */
@Suppress("DEPRECATION")
class FilePickerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val request = UploadBridge.currentRequest()
        if (request == null) {
            // Tidak ada upload yang menunggu (mis. activity dipulihkan setelah proses mati).
            finish()
            return
        }
        UploadBridge.attach(this)

        // Dibuat ulang oleh sistem: pemilih sudah berjalan, tunggu hasilnya di onActivityResult.
        if (savedInstanceState != null) return

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
            val types = request.mimeTypes
            if (types.size == 1) {
                type = types[0]
            } else {
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            }
            if (request.allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }

        try {
            startActivityForResult(intent, UploadBridge.REQUEST_PICK)
        } catch (_: ActivityNotFoundException) {
            UploadBridge.deliver(null)
            finish()
        } catch (_: SecurityException) {
            UploadBridge.deliver(null)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != UploadBridge.REQUEST_PICK) return

        var uris: Array<Uri>? = if (resultCode == RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        } else {
            null
        }

        val request = UploadBridge.currentRequest()
        if (uris != null && request != null && !request.allowMultiple && uris.size > 1) {
            uris = arrayOf(uris[0])
        }
        if (uris != null && uris.isEmpty()) uris = null

        if (uris != null) UploadBridge.takePermissions(contentResolver, uris)
        UploadBridge.deliver(uris)
        finish()
    }

    override fun onDestroy() {
        // Bila activity mati tanpa hasil, callback tetap diselesaikan (null) oleh detach().
        UploadBridge.detach(this)
        super.onDestroy()
    }
}
