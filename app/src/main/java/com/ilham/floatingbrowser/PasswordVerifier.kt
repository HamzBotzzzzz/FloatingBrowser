package com.ilham.floatingbrowser

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Verifikasi password lokal dengan PBKDF2-HMAC-SHA256 + salt. Password asli tidak ada di
 * source; hanya salt dan hasil hash. Ini pengunci pribadi, bukan keamanan yang tahan
 * pembongkaran APK. Password tidak pernah dicatat ke Logcat atau dikirim ke jaringan.
 */
object PasswordVerifier {
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val SALT_HEX = "7c2e91b4d05a38f6a1c94e27b8d3f05e"
    private const val HASH_HEX = "5f7531e4fd8acd132cbf22393fe6f354e3d46a22ccfc6585926a485be096f05f"

    /** Berat (ratusan ms): panggil dari thread latar. */
    fun verify(input: String): Boolean {
        val chars = input.trim().toCharArray()
        val spec = PBEKeySpec(chars, hexToBytes(SALT_HEX), ITERATIONS, KEY_BITS)
        return try {
            val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            MessageDigest.isEqual(actual, hexToBytes(HASH_HEX))
        } catch (e: Exception) {
            false
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
