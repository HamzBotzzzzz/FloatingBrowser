package com.ilham.floatingbrowser.supabase

import android.content.Context
import java.security.SecureRandom

/**
 * Installation ID acak untuk pembatasan perangkat (Stage 11B).
 *
 * - Dibuat sekali dengan SecureRandom (192 bit) dan disimpan lokal di SharedPreferences privat.
 * - BUKAN IMEI, serial number, Android ID, atau pengenal hardware permanen.
 * - Hilang saat aplikasi di-uninstall / data dibersihkan; itu disengaja. Server hanya menyimpan HASH-nya,
 *   dan slot perangkat lama dapat dibebaskan admin atau otomatis bila lama tidak terlihat.
 */
internal object InstallationId {

    private const val PREFS_NAME = "floating_browser_installation"
    private const val KEY_ID = "installation_id"
    private val VALID = Regex("^[A-Za-z0-9_-]{32,64}$")

    @Synchronized
    fun get(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_ID, null)
        if (existing != null && VALID.matches(existing)) return existing

        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val fresh = bytes.joinToString("") { "%02x".format(it) } // 48 karakter hex
        prefs.edit().putString(KEY_ID, fresh).commit()
        return fresh
    }
}
