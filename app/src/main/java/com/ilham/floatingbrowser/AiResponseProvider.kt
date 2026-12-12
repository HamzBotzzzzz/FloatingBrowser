package com.ilham.floatingbrowser

import android.os.Handler
import android.os.SystemClock
import android.util.Log

/**
 * Stage 12: penghubung Extract -> Prepare -> Send -> Wait -> Receive -> Validate.
 *
 * Tidak membuat WebView dan tidak mengirim pertanyaan sendiri: pengiriman tetap oleh
 * FloatingService.sendToAiMode (navigasi URL AI Mode pada WebView yang sama). Provider hanya
 *   1. [begin]   mencatat dokumen yang tampil sebelum pengiriman (baseline, untuk membedakan respons lama),
 *   2. [onSent]  mulai memantau setelah navigasi dimulai,
 *   3. memantau lewat polling evaluateJavascript (tanpa addJavascriptInterface), memakai
 *      [AiResponseMonitor] dan [AiResponseValidator],
 *   4. melaporkan tepat satu [AiResponseResult] per proses lewat [Listener].
 *
 * Satu proses aktif; [begin] baru menggantikan proses lama (hasil lama tidak pernah dilaporkan).
 * Semua dipanggil dari main thread. Semua callback/timer terikat pada proses (Run) dan dibersihkan di
 * [cancel]/[release]; callback evaluateJavascript yang terlambat diabaikan.
 *
 * Tidak mencocokkan jawaban dengan opsi dan tidak mengklik apa pun (tahap berikutnya).
 */
class AiResponseProvider(
    private val handler: Handler,
    /** Jalankan JS di WebView saat ini; callback menerima hasil (JSON-literal) atau null. Boleh melempar. */
    private val evaluate: (script: String, callback: (String?) -> Unit) -> Unit,
    private val listener: Listener,
    private val config: AiResponseConfig = AiResponseConfig(),
    private val uptime: () -> Long = { SystemClock.uptimeMillis() },
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    interface Listener {
        fun onStatus(questionId: String, status: AiProcessStatus)
        fun onResult(result: AiResponseResult)
    }

    var status: AiProcessStatus = AiProcessStatus.IDLE
        private set

    /** Hasil terakhir (sukses atau gagal); bahan untuk tahap berikutnya. */
    var lastResult: AiResponseResult? = null
        private set

    private val validator = AiResponseValidator(config)
    private var previousAccepted: Pair<String, Int>? = null
    private var run: Run? = null

    private inner class Run(val payload: QuestionPayload, val prompt: String) {
        var baselineDocId: String? = null
        var baselineHash: Int? = null
        var sentAt = -1L
        var monitor: AiResponseMonitor? = null
        var inFlight = false
        var inFlightSince = 0L
        val pollRunnable = Runnable { poll(this) }
    }

    val isActive: Boolean get() = run != null

    /**
     * Siapkan proses baru SEBELUM navigasi dimulai: baca dokumen yang sedang tampil sebagai baseline.
     * Panggilan ini tidak menunda navigasi.
     */
    fun begin(payload: QuestionPayload, prompt: String) {
        cancel()
        val r = Run(payload, prompt)
        run = r
        setStatus(r, AiProcessStatus.PREPARING)
        try {
            evaluate(AiResponseExtractor.buildSnapshotScript(prompt, config)) { raw -> onBaseline(r, raw) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Baseline tidak terbaca", e) // lanjut tanpa baseline; kepemilikan tetap dicek lewat q
        }
    }

    /** Navigasi ke AI Mode sudah dimulai: mulai menunggu respons. */
    fun onSent() {
        val r = run ?: return
        if (r.sentAt >= 0) return
        // Waktu kirim dicatat sekarang. Monitor dibuat saat polling pertama (bukan di sini) karena
        // callback baseline evaluateJavascript baru tiba setelah fungsi ini; baseline harus sudah ada.
        r.sentAt = uptime()
        setStatus(r, AiProcessStatus.SENDING)
        handler.postDelayed(r.pollRunnable, config.pollIntervalMs)
    }

    private fun monitorOf(r: Run): AiResponseMonitor? {
        if (r.sentAt < 0) return null
        r.monitor?.let { return it }
        return AiResponseMonitor(
            config, validator,
            AiProcess(r.payload.id, r.prompt, r.baselineDocId, r.baselineHash),
            r.sentAt, previousAccepted, wallClock
        ).also { r.monitor = it }
    }

    /** Dari BrowserWindow.onMainFrameError: halaman utama gagal dimuat (jaringan/SSL). */
    fun onNavigationError(message: String) {
        val r = run ?: return
        val monitor = monitorOf(r) ?: return // belum terkirim: galat milik halaman sebelumnya
        Log.w(TAG, "Galat navigasi utama: $message")
        apply(r, monitor.onNavigationError())
    }

    /** Hentikan proses aktif tanpa melaporkan hasil (pengguna beralih ke pertanyaan lain / gagal kirim). */
    fun cancel() {
        val r = run ?: return
        run = null
        handler.removeCallbacks(r.pollRunnable)
        status = AiProcessStatus.IDLE
    }

    fun release() = cancel()

    // ------------------------------------------------------------------ internal

    private fun onBaseline(r: Run, raw: String?) {
        if (r !== run || r.monitor != null) return // proses berganti, atau pemantauan sudah berjalan
        val parsed = AiResponseExtractor.parseSnapshot(raw)
        if (parsed is AiResponseExtractor.Parsed.Ok) {
            r.baselineDocId = parsed.snapshot.docId
            r.baselineHash = AiResponseExtractor.normalize(parsed.snapshot.text).hashCode()
        }
    }

    private fun poll(r: Run) {
        if (r !== run) return
        val monitor = monitorOf(r) ?: return
        val now = uptime()

        if (r.inFlight && now - r.inFlightSince > STUCK_EVALUATE_MS) {
            // WebView tidak menjawab (mis. dijeda saat jendela browser disembunyikan).
            r.inFlight = false
            apply(r, monitor.onExtractionProblem(now))
            if (r !== run) return
        }
        if (!r.inFlight) {
            r.inFlight = true
            r.inFlightSince = now
            try {
                evaluate(AiResponseExtractor.buildSnapshotScript(r.prompt, config)) { raw -> onSnapshot(r, raw) }
            } catch (e: RuntimeException) {
                r.inFlight = false
                Log.w(TAG, "evaluateJavascript gagal", e)
                apply(r, monitor.onExtractionProblem(uptime()))
            }
            if (r !== run) return
        }
        apply(r, monitor.onTick(uptime()))
        if (r === run) handler.postDelayed(r.pollRunnable, config.pollIntervalMs)
    }

    private fun onSnapshot(r: Run, raw: String?) {
        r.inFlight = false
        if (r !== run) return // callback terlambat milik proses lama
        val monitor = monitorOf(r) ?: return
        val now = uptime()
        val step = when (val parsed = AiResponseExtractor.parseSnapshot(raw)) {
            is AiResponseExtractor.Parsed.Ok -> monitor.onSnapshot(parsed.snapshot, now)
            is AiResponseExtractor.Parsed.Error -> {
                Log.w(TAG, "Skrip pembaca gagal: ${parsed.message}")
                monitor.onExtractionProblem(now)
            }
            is AiResponseExtractor.Parsed.Empty -> monitor.onExtractionProblem(now)
        }
        apply(r, step)
    }

    private fun apply(r: Run, step: AiResponseMonitor.Step) {
        if (r !== run) return
        when (step) {
            is AiResponseMonitor.Step.Progress -> setStatus(r, step.status)
            is AiResponseMonitor.Step.Done -> finish(r, step.result)
        }
    }

    private fun finish(r: Run, result: AiResponseResult) {
        if (r !== run) return
        // Respons yang sampai ke tahap validasi (teks sudah mengalir lalu stabil) melewati VALIDATING.
        if (status == AiProcessStatus.RECEIVING) setStatus(r, AiProcessStatus.VALIDATING)
        run = null
        handler.removeCallbacks(r.pollRunnable)
        if (result.isSuccess) {
            previousAccepted = AiResponseExtractor.normalize(r.prompt) to
                AiResponseExtractor.normalize(result.responseText).hashCode()
        }
        lastResult = result
        status = result.status
        listener.onStatus(result.questionId, result.status)
        listener.onResult(result)
    }

    private fun setStatus(r: Run, s: AiProcessStatus) {
        if (r !== run || status == s) return
        status = s
        listener.onStatus(r.payload.id, s)
    }

    private companion object {
        const val TAG = "AiResponseProvider"
        const val STUCK_EVALUATE_MS = 5_000L
    }
}
