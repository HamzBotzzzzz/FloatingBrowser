package com.ilham.floatingbrowser

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File

/**
 * Izin dan lokasi penyimpanan untuk File Manager.
 *
 * Android 11+ : MANAGE_EXTERNAL_STORAGE ("Akses semua file"), diberikan pengguna lewat
 *               halaman pengaturan khusus. Tidak bisa diminta lewat dialog biasa.
 * Android 10- : READ_EXTERNAL_STORAGE (izin runtime biasa).
 *
 * Izin yang sudah diberikan TIDAK berarti semua folder terbaca: Android/data dan Android/obb
 * tetap dibatasi sistem di Android 11+.
 */
object StorageAccess {

    /** Root shared storage, biasanya /storage/emulated/0 (alias /sdcard). */
    fun root(): File = Environment.getExternalStorageDirectory()

    fun hasAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Buka halaman pengaturan izin untuk aplikasi ini. Hanya dipanggil dari tindakan pengguna
     * (menekan tombol). Mengembalikan false bila tidak ada halaman yang bisa dibuka.
     */
    fun openSettings(context: Context): Boolean {
        val packageUri = Uri.parse("package:${context.packageName}")
        val candidates = ArrayList<Intent>(3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            candidates.add(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri))
            candidates.add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
        candidates.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))

        for (intent in candidates) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: ActivityNotFoundException) {
                // Coba halaman berikutnya.
            } catch (_: SecurityException) {
            }
        }
        return false
    }

    /**
     * Izin URI sisa Tahap 6 / 6.5 (pemilih sistem dan pemilih folder) tidak dipakai lagi
     * dan dilepas agar tidak menumpuk.
     */
    fun releaseLegacyUriPermissions(resolver: ContentResolver) {
        for (permission in resolver.persistedUriPermissions) {
            var flags = 0
            if (permission.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (permission.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (flags == 0) continue
            try {
                resolver.releasePersistableUriPermission(permission.uri, flags)
            } catch (_: SecurityException) {
                // Sudah tidak ada; abaikan.
            }
        }
    }
}
