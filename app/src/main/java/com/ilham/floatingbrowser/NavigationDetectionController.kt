package com.ilham.floatingbrowser

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Hasil pembacaan satu sumber (Accessibility atau OCR) sebelum klasifikasi. */
sealed class NavigationRead {
    class Snapshot(val snapshot: NavScreenSnapshot) : NavigationRead()
    /** Sumber tidak tersedia (Accessibility mati/tidak terhubung, capture tidak aktif). */
    object Unavailable : NavigationRead()
}

/** Penjadwal main thread (diimplementasikan dengan Handler di FloatingService; palsu di tes). */
interface NavigationMainPoster {
    fun post(r: Runnable)
    fun postDelayed(r: Runnable, delayMs: Long)
    fun remove(r: Runnable)
}

/**
 * Stage 14: orkestrator deteksi navigasi. BERDIRI SENDIRI: tidak bergantung pada Stage 12 (AI) atau Stage 13
 * (parser); dapat dipanggil kapan saja, termasuk setelah respons AI.
 *
 *   Accessibility (Stage 11, dibaca dua kali untuk memastikan tampilan stabil)
 *        |-- tidak tersedia / tidak ada tombol --> OCR (Stage 11, bila sesi capture aktif) -- digabung
 *        v
 *   NavigationDetector.detect -> NavigationStore.update -> Listener.onResult
 *
 * Hanya MEMBACA. Tidak ada klik, gestur, atau perpindahan halaman.
 *
 * Jaminan: satu deteksi aktif (panggilan kedua ditolak); tepat satu hasil per deteksi; callback di main
 * thread; [cancel] membuat semua hasil susulan diabaikan; timeout menghasilkan FAILED, bukan hasil palsu.
 * Panggil fungsi publik dari main thread.
 */
class NavigationDetectionController(
    private val main: NavigationMainPoster,
    private val clock: () -> Long,
    /** Dipanggil di thread latar. */
    private val accessibilitySource: () -> NavigationRead,
    /** Opsional. Wajib memanggil `done` tepat satu kali (thread mana pun) kecuali sesi dibatalkan. */
    private val ocrSource: ((Session, (NavigationRead) -> Unit) -> Unit)?,
    private val store: NavigationStore,
    private val listener: Listener
) {
    fun interface Listener { fun onResult(result: NavigationDetectionResult) }

    class Session internal constructor() {
        @Volatile var cancelled = false
            internal set
        internal var timeout: Runnable? = null
    }

    private var session: Session? = null
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NavigationDetection").apply { isDaemon = true }
    }

    val isBusy: Boolean get() = session != null

    /** False bila deteksi lain sedang berjalan. */
    fun detect(): Boolean {
        if (session != null) return false
        val s = Session()
        session = s
        val timeout = Runnable { finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.FAILED, clock(), "timeout")) }
        s.timeout = timeout
        main.postDelayed(timeout, TIMEOUT_MS)
        try {
            executor.execute { readAccessibilityStable(s) }
        } catch (e: RejectedExecutionException) {
            finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.FAILED, clock(), "executor_rejected"))
        }
        return true
    }

    fun cancel() {
        val s = session ?: return
        s.cancelled = true
        s.timeout?.let { main.remove(it) }
        session = null
    }

    fun release() {
        cancel()
        executor.shutdownNow()
    }

    // ---------------------------------------------------------------- Accessibility (thread latar)

    /** Baca dua kali; bila sidik jari berbeda (tampilan berubah), ulangi hingga [MAX_ATTEMPTS] kali. */
    private fun readAccessibilityStable(s: Session) {
        var read: NavigationRead = NavigationRead.Unavailable
        var stable = false
        var failed = false
        try {
            for (attempt in 1..MAX_ATTEMPTS) {
                if (s.cancelled) return
                val first = accessibilitySource()
                if (first !is NavigationRead.Snapshot) { read = first; stable = true; break }
                Thread.sleep(STABILITY_GAP_MS)
                if (s.cancelled) return
                val second = accessibilitySource()
                read = second
                if (second !is NavigationRead.Snapshot) { stable = true; break }
                if (stamp(first.snapshot) == stamp(second.snapshot)) { stable = true; break }
            }
        } catch (e: InterruptedException) {
            return
        } catch (e: RuntimeException) {
            failed = true
        }
        val finalRead = read
        val ok = stable
        val err = failed
        main.post(Runnable { onAccessibilityDone(s, finalRead, ok, err) })
    }

    // ---------------------------------------------------------------- Main thread

    private fun onAccessibilityDone(s: Session, read: NavigationRead, stable: Boolean, failed: Boolean) {
        if (s !== session || s.cancelled) return
        if (failed) { finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.FAILED, clock(), "exception")); return }
        if (!stable) { finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.FAILED, clock(), "screen_changed")); return }

        val a11y = (read as? NavigationRead.Snapshot)?.snapshot
        if (a11y != null) {
            val result = NavigationDetector.detect(a11y, clock(), store.latest())
            val worthOcr = result.detectionStatus == NavigationDetectionStatus.NOT_FOUND
            if (!worthOcr || ocrSource == null) { finish(s, result); return }
        } else if (ocrSource == null) {
            finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.UNAVAILABLE, clock(), "accessibility_unavailable"))
            return
        }
        runOcr(s, a11y)
    }

    private fun runOcr(s: Session, a11y: NavScreenSnapshot?) {
        val source = ocrSource ?: return
        try {
            source(s) { ocr -> main.post(Runnable { onOcrDone(s, a11y, ocr) }) }
        } catch (e: RuntimeException) {
            onOcrDone(s, a11y, NavigationRead.Unavailable)
        }
    }

    private fun onOcrDone(s: Session, a11y: NavScreenSnapshot?, ocr: NavigationRead) {
        if (s !== session || s.cancelled) return
        val ocrSnap = (ocr as? NavigationRead.Snapshot)?.snapshot
        val merged = when {
            a11y != null && ocrSnap != null -> NavScreenSnapshot(
                a11y.candidates + ocrSnap.candidates, a11y.screenTexts + ocrSnap.screenTexts,
                if (a11y.screenWidth > 0) a11y.screenWidth else ocrSnap.screenWidth,
                if (a11y.screenHeight > 0) a11y.screenHeight else ocrSnap.screenHeight)
            a11y != null -> a11y
            ocrSnap != null -> ocrSnap
            else -> {
                finish(s, NavigationDetectionResult.empty(NavigationDetectionStatus.UNAVAILABLE, clock(), "no_source_available"))
                return
            }
        }
        val result = NavigationDetector.detect(merged, clock(), store.latest())
        finish(s, if (ocrSnap != null && a11y == null) result.copy(notes = result.notes + "ocr_only") else result)
    }

    private fun finish(s: Session, result: NavigationDetectionResult) {
        if (s !== session) return
        s.timeout?.let { main.remove(it) }
        s.timeout = null
        session = null
        val stored = store.update(result)
        listener.onResult(stored)
    }

    /** Sidik jari kasar dari seluruh kandidat dan teks layar: berubah bila tampilan berpindah. */
    private fun stamp(snap: NavScreenSnapshot): String {
        val sb = StringBuilder()
        for (c in snap.candidates) {
            sb.append(NavigationLabels.normalize(c.label)).append('@')
            val b = c.bounds
            if (b != null) sb.append(b.left / 16).append(',').append(b.top / 16).append(',').append(b.right / 16).append(',').append(b.bottom / 16)
            sb.append(c.isEnabled).append(';')
        }
        for (t in snap.screenTexts) sb.append(NavigationLabels.normalize(t)).append('|')
        return sb.toString()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val STABILITY_GAP_MS = 150L
        const val MAX_ATTEMPTS = 3
    }
}
