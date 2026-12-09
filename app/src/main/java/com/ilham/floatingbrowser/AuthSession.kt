package com.ilham.floatingbrowser

/**
 * Status sesi password. Hanya di memori proses: tidak pernah ditulis ke disk.
 *
 * - grant()  : dipanggil setelah password benar.
 * - reset()  : dipanggil saat FloatingService berhenti (STOP/OFF), saat MainActivity ditutup
 *              tanpa service aktif, dan saat proses dimatikan Android (otomatis, karena memori).
 *
 * Minimize / restore / pindah aplikasi TIDAK menyentuh sesi ini.
 */
object AuthSession {
    @Volatile
    private var authenticated = false

    val isValid: Boolean get() = authenticated

    fun grant() {
        authenticated = true
    }

    fun reset() {
        authenticated = false
    }
}
