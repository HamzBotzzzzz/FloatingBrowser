package com.ilham.floatingbrowser

import android.graphics.RectF
import android.os.Handler
import android.os.Looper

/**
 * Jembatan satu arah antara alur capture (CapturePermissionActivity, ScreenCaptureService)
 * dan FloatingService. Semua callback selalu dikirim di main thread. Hanya ada satu
 * permintaan capture dalam satu waktu.
 */
object CaptureBridge {
    sealed class Result {
        /** Pengguna menolak dialog izin screen capture. Selection bisa dilanjutkan/diulang. */
        object PermissionDenied : Result()
        /** Capture + crop selesai; [fileName] ada di cacheDir. */
        data class Saved(val fileName: String) : Result()
        /** Capture gagal setelah izin diberikan. */
        data class Failed(val reason: String) : Result()
    }

    private val main = Handler(Looper.getMainLooper())

    /** Selection (koordinat layar fisik) yang menunggu izin/capture. Null = tidak ada permintaan. */
    @Volatile var pendingRect: RectF? = null
        private set
    private var listener: ((Result) -> Unit)? = null

    fun begin(rect: RectF, onResult: (Result) -> Unit) {
        pendingRect = RectF(rect)
        listener = onResult
    }

    fun deliver(result: Result) {
        val l = listener
        pendingRect = null
        listener = null
        if (l != null) main.post { l(result) }
    }

    /** Dipanggil saat FloatingService berhenti / Pointer Mode ditutup tanpa hasil. */
    fun clear() {
        pendingRect = null
        listener = null
    }
}
