package com.ilham.floatingbrowser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract

/**
 * Relay transparan tanpa UI. Fungsinya hanya satu: membuka pemilih folder milik sistem
 * (ACTION_OPEN_DOCUMENT_TREE) agar pengguna dapat memberi akses folder kepada File Manager.
 *
 * Bukan layar pemilihan file. Pemilihan file terjadi di FileManagerWindow (floating window).
 * Tidak butuh izin storage dan tidak meminta MANAGE_EXTERNAL_STORAGE.
 */
@Suppress("DEPRECATION")
class FolderAccessActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!FolderAccess.isPending()) {
            // Tidak ada permintaan aktif (mis. activity dipulihkan setelah proses mati).
            finish()
            return
        }
        FolderAccess.attach(this)

        // Dibuat ulang oleh sistem: pemilih sudah berjalan, tunggu hasilnya di onActivityResult.
        if (savedInstanceState != null) return

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            // Petunjuk saja: pemilih dibuka di penyimpanan internal. Boleh diabaikan sistem.
            putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:")
            )
        }

        try {
            startActivityForResult(intent, FolderAccess.REQUEST_TREE)
        } catch (_: ActivityNotFoundException) {
            FolderAccess.finish(contentResolver, null)
            finish()
        } catch (_: SecurityException) {
            FolderAccess.finish(contentResolver, null)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FolderAccess.REQUEST_TREE) return

        val uri = if (resultCode == RESULT_OK) data?.data else null
        FolderAccess.finish(contentResolver, uri)
        finish()
    }

    override fun onDestroy() {
        // Bila activity mati tanpa hasil, permintaan dianggap dibatalkan oleh detach().
        FolderAccess.detach(this)
        super.onDestroy()
    }

    private companion object {
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    }
}
