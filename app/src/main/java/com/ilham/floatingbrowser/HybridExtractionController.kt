package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Stage 11: orkestrator Hybrid Smart Extraction.
 *
 *   ✓ -> PRIMER (MediaProjection + OCR, disuplai FloatingService) -> teks cukup? -> kirim ke AI Mode
 *                                   | tidak
 *                                   v
 *        FALLBACK (Accessibility UI Reader) -> teks cukup? -> kirim ke AI Mode
 *                                   | tidak
 *                                   v
 *                                 galat (satu kali)
 *
 * Jaminan:
 *  - Hanya satu permintaan aktif; [start] saat sibuk ditolak (✓ ganda tidak membuat dua pengiriman).
 *  - Tepat satu hasil per permintaan: [Listener.onSuccess] ATAU [Listener.onFailure], tidak pernah keduanya,
 *    dan hasil OCR serta Aksesibilitas tidak pernah dikirim bersamaan (fallback hanya jalan bila primer gagal).
 *  - Semua callback Listener di main thread. Pembacaan Aksesibilitas di thread terpisah dengan timeout.
 *  - [cancel] (mis. pindah mode) membuat semua hasil susulan diabaikan.
 *
 * Kelas ini tidak menyentuh UI, WebView, atau pengiriman ke AI; itu tetap di FloatingService (Stage 9.2).
 * Panggil semua fungsi publik dari main thread.
 */
class HybridExtractionController(
    context: Context,
    private val mainHandler: Handler,
    /**
     * Mesin primer. Wajib memanggil `done` tepat satu kali (dari thread mana pun), kecuali bila
     * `session.cancelled` sudah true. Controller menangani timeout dan hasil susulan yang basi.
     */
    private val primary: (RectF, HybridExtractionController.Session, (HybridExtractionController.PrimaryOutcome) -> Unit) -> Unit,
    private val listener: Listener
) {
    enum class Source { OCR, ACCESSIBILITY }

    enum class Failure {
        /** Kedua metode gagal; Aksesibilitas aktif tetapi tidak ada teks di region. */
        NOTHING_READABLE,
        /** OCR tidak cukup dan Layanan Aksesibilitas belum diaktifkan pengguna. */
        NOTHING_READABLE_A11Y_OFF,
        /** Layanan diaktifkan di pengaturan tetapi belum/tidak terhubung ke sistem. */
        A11Y_NOT_CONNECTED,
        /** Pembacaan Aksesibilitas melewati batas waktu. */
        A11Y_TIMEOUT
    }

    sealed class PrimaryOutcome {
        class Text(val text: String) : PrimaryOutcome()
        /** Capture gagal, frame kosong/seragam (mis. konten terlindungi), OCR error, atau timeout. */
        class Unusable(val why: String) : PrimaryOutcome()
    }

    enum class Stage { PRIMARY, FALLBACK }

    interface Listener {
        fun onSuccess(text: String, source: Source)
        fun onFailure(reason: Failure)
    }

    class Session internal constructor(val region: RectF) {
        @Volatile var cancelled = false
            internal set
        internal var stage = Stage.PRIMARY
        internal var primaryTimeout: Runnable? = null
        internal var fallbackTimeout: Runnable? = null
        /** Task 1: id trigger koordinator state untuk pembacaan node tree sesi ini (0 = belum/ tidak ada). */
        internal var a11yTrigger = 0L
    }

    private val appContext: Context = context.applicationContext
    private var session: Session? = null
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HybridExtraction").apply { isDaemon = true }
    }

    val isBusy: Boolean get() = session != null

    /**
     * Mulai satu ekstraksi untuk [region] (koordinat layar fisik). [usePrimary] false bila sesi
     * MediaProjection tidak ada: langsung ke Aksesibilitas. Mengembalikan false bila sedang sibuk.
     */
    fun start(region: RectF, usePrimary: Boolean): Boolean {
        if (session != null) return false
        val s = Session(RectF(region))
        session = s
        if (!usePrimary) {
            startFallback(s)
            return true
        }
        val timeout = Runnable { onPrimaryDone(s, PrimaryOutcome.Unusable("timeout")) }
        s.primaryTimeout = timeout
        mainHandler.postDelayed(timeout, PRIMARY_TIMEOUT_MS)
        try {
            primary(s.region, s) { outcome -> mainHandler.post { onPrimaryDone(s, outcome) } }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Mesin primer melempar exception", e)
            onPrimaryDone(s, PrimaryOutcome.Unusable("exception"))
        }
        return true
    }

    /** Batalkan permintaan aktif tanpa hasil apa pun (pindah mode, service berhenti). */
    fun cancel() {
        val s = session ?: return
        s.cancelled = true
        clearTimeouts(s)
        session = null
        if (s.a11yTrigger != 0L) A11yCoordinator.onReadCancelled(s.a11yTrigger, "hybrid_cancelled")
    }

    fun release() {
        cancel()
        executor.shutdownNow()
    }

    // ---------------------------------------------------------------- Primer

    private fun onPrimaryDone(s: Session, outcome: PrimaryOutcome) {
        if (s !== session || s.cancelled || s.stage != Stage.PRIMARY) return
        s.primaryTimeout?.let { mainHandler.removeCallbacks(it) }
        s.primaryTimeout = null

        if (outcome is PrimaryOutcome.Text && TextQuality.isSufficient(outcome.text)) {
            val text = TextQuality.tidy(outcome.text)
            finish(s) { listener.onSuccess(text, Source.OCR) }
        } else {
            val why = if (outcome is PrimaryOutcome.Unusable) outcome.why else "insufficient_text"
            Log.i(TAG, "Primer tidak memadai ($why); mencoba Aksesibilitas")
            startFallback(s)
        }
    }

    // ---------------------------------------------------------------- Fallback Aksesibilitas

    private fun startFallback(s: Session) {
        s.stage = Stage.FALLBACK
        if (!AccessibilityReaderService.isEnabled(appContext)) {
            fail(s, Failure.NOTHING_READABLE_A11Y_OFF)
            return
        }
        val service = AccessibilityReaderService.instance
        if (service == null) {
            fail(s, Failure.A11Y_NOT_CONNECTED)
            return
        }

        s.a11yTrigger = A11yCoordinator.onReadStarted()
        val timeout = Runnable {
            A11yCoordinator.onReadFinished(s.a11yTrigger, NodeTreeValidation.failed(FALLBACK_TIMEOUT_MS, true, "timeout"), null, "timeout")
            fail(s, Failure.A11Y_TIMEOUT)
        }
        s.fallbackTimeout = timeout
        mainHandler.postDelayed(timeout, FALLBACK_TIMEOUT_MS)

        val r = s.region
        val rect = Rect(floor(r.left).toInt(), floor(r.top).toInt(), ceil(r.right).toInt(), ceil(r.bottom).toInt())
        try {
            executor.execute {
                if (s.cancelled) return@execute
                val t0 = android.os.SystemClock.uptimeMillis()
                var validation: NodeTreeValidation? = null
                val result: AccessibilityReaderService.ReadResult? = try {
                    val (r, v) = service.readRegionValidated(rect)
                    validation = v
                    r
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Pembacaan Aksesibilitas gagal", e)
                    validation = NodeTreeValidation.failed(android.os.SystemClock.uptimeMillis() - t0, false, e.javaClass.simpleName)
                    null
                }
                // Validasi + fingerprint dilaporkan ke koordinator (trigger basi diabaikan di sana). Teks tidak disimpan.
                if (!s.cancelled && validation != null) {
                    A11yCoordinator.onReadFinished(
                        s.a11yTrigger, validation, (result as? AccessibilityReaderService.ReadResult.Text)?.text,
                        "$rect"
                    )
                }
                mainHandler.post { onFallbackDone(s, result) }
            }
        } catch (e: RejectedExecutionException) {
            fail(s, Failure.A11Y_NOT_CONNECTED)
        }
    }

    private fun onFallbackDone(s: Session, result: AccessibilityReaderService.ReadResult?) {
        if (s !== session || s.cancelled || s.stage != Stage.FALLBACK) return
        val text = (result as? AccessibilityReaderService.ReadResult.Text)?.text
        if (text != null && TextQuality.isSufficient(text)) {
            val tidy = TextQuality.tidy(text)
            finish(s) { listener.onSuccess(tidy, Source.ACCESSIBILITY) }
        } else {
            fail(s, Failure.NOTHING_READABLE)
        }
    }

    // ---------------------------------------------------------------- Penyelesaian (tepat satu kali)

    private fun fail(s: Session, reason: Failure) = finish(s) { listener.onFailure(reason) }

    private fun finish(s: Session, deliver: () -> Unit) {
        if (s !== session) return
        clearTimeouts(s)
        session = null
        deliver()
    }

    private fun clearTimeouts(s: Session) {
        s.primaryTimeout?.let { mainHandler.removeCallbacks(it) }
        s.fallbackTimeout?.let { mainHandler.removeCallbacks(it) }
        s.primaryTimeout = null
        s.fallbackTimeout = null
    }

    private companion object {
        const val TAG = "HybridExtraction"
        const val PRIMARY_TIMEOUT_MS = 12_000L
        const val FALLBACK_TIMEOUT_MS = 4_000L
    }
}

/** Penilaian kecukupan teks hasil ekstraksi (dipakai kedua mesin). */
object TextQuality {
    private const val MIN_MEANINGFUL_CHARS = 6
    private const val MIN_MEANINGFUL_RATIO = 0.4

    fun normalize(s: String): String = s.replace(Regex("\\s+"), " ").trim()

    /** Cukup bila ada minimal beberapa huruf/angka dan bukan sekadar simbol/derau. */
    fun isSufficient(s: String): Boolean {
        val n = normalize(s)
        val nonSpace = n.count { !it.isWhitespace() }
        if (nonSpace == 0) return false
        val meaningful = n.count { it.isLetterOrDigit() }
        return meaningful >= MIN_MEANINGFUL_CHARS && meaningful.toDouble() / nonSpace >= MIN_MEANINGFUL_RATIO
    }

    /** Rapikan: baris kosong beruntun diringkas, spasi tepi dibuang. */
    fun tidy(s: String): String = s.replace(Regex("[ \\t]+\\n"), "\n").replace(Regex("\\n{3,}"), "\n\n").trim()
}

/** Pemeriksaan kualitas frame capture. */
object FrameQuality {
    /**
     * True bila seluruh piksel nyaris sama (selisih luma <= [tolerance]): frame hitam dari konten
     * terlindungi, atau area kosong. Seluruh piksel dipindai (berhenti begitu ada variasi) agar teks
     * tipis di latar polos tidak terlewat. Panggil dari background thread.
     */
    fun isUniform(bitmap: Bitmap, tolerance: Int = 6): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val row = IntArray(w)
        var min = 255
        var max = 0
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (c in row) {
                val luma = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                if (luma < min) min = luma
                if (luma > max) max = luma
                if (max - min > tolerance) return false
            }
        }
        return true
    }
}
