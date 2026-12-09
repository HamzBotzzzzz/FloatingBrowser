package com.ilham.floatingbrowser

import android.content.Context

/**
 * Penyimpanan sesi paling sederhana: hanya URL https terakhir, di SharedPreferences privat.
 * Dipakai untuk memulihkan halaman setelah proses mati atau WebView harus dibuat ulang.
 * Scroll dan isi form TIDAK disimpan; itu hanya terjaga selama WebView yang sama masih hidup.
 */
class SessionStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun lastUrl(): String? = prefs.getString(KEY_LAST_URL, null)?.takeIf { isRestorable(it) }

    fun saveUrl(url: String?) {
        if (url == null || !isRestorable(url)) return
        if (url == prefs.getString(KEY_LAST_URL, null)) return
        prefs.edit().putString(KEY_LAST_URL, url).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_LAST_URL).apply()
    }

    private fun isRestorable(url: String): Boolean =
        url.length <= MAX_URL_LENGTH && url.startsWith("https://", ignoreCase = true)

    private companion object {
        const val PREFS_NAME = "floating_browser_session"
        const val KEY_LAST_URL = "last_url"
        const val MAX_URL_LENGTH = 4096
    }
}
