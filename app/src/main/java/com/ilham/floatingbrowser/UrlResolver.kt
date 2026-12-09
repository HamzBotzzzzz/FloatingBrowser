package com.ilham.floatingbrowser

import android.util.Patterns
import java.net.URLEncoder

/**
 * Mengubah teks di address bar menjadi URL yang aman dimuat.
 * - "https://..."          -> dipakai apa adanya
 * - "http://..."           -> dinaikkan ke https (cleartext diblokir di manifest)
 * - "example.com/path"     -> "https://example.com/path"
 * - selain itu             -> pencarian Google
 */
object UrlResolver {

    const val DEFAULT_URL = "https://google.com"
    private const val SEARCH_URL = "https://www.google.com/search?q="

    fun resolve(raw: String): String? {
        val input = raw.trim()
        if (input.isEmpty()) return null

        val lower = input.lowercase()
        if (lower.startsWith("https://")) return input
        if (lower.startsWith("http://")) return "https://" + input.substring("http://".length)

        val hasSpace = input.any { it.isWhitespace() }
        if (!hasSpace && looksLikeHost(input)) return "https://$input"

        return SEARCH_URL + URLEncoder.encode(input, "UTF-8")
    }

    private fun looksLikeHost(input: String): Boolean {
        val host = input.substringBefore('/').substringBefore(':').lowercase()
        if (host == "localhost") return true
        return Patterns.WEB_URL.matcher(input).matches()
    }
}
