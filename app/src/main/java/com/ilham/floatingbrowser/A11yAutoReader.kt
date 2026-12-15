package com.ilham.floatingbrowser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Task 2: pembacaan node tree otomatis KHUSUS paket di [A11yAllowList], tanpa Pointer Mode.
 *
 * Alur (semua state memakai [A11yCoordinator]/[A11yStateMachine] yang sudah ada; tidak ada state machine baru):
 *   event (sudah lolos allow-list + [A11yEventFilter]) -> [onTrigger] (debounce + batas interval)
 *   -> [A11yCoordinator.onReadStarted] (IDLE/..->DETECTING, trigger baru membuat trigger lama basi)
 *   -> [AccessibilityReaderService.readAllowedPackage] (background) -> kecukupan teks ([TextQuality])
 *   -> [A11yCoordinator.onReadFinished] (validasi + fingerprint: UNCHANGED = berhenti, tidak ada pemrosesan/Toast)
 *   -> PROCESSING -> ringkasan (tidy + [QuestionParser], murni, tanpa jaringan/UI) -> main thread
 *   -> RESULT_READY -> Toast -> RESULT_SEEN.
 *
 * Tidak ada klik/interaksi, tidak ada window/overlay baru, tidak membuka AI Mode. Isi teks tidak dicatat dan tidak
 * ditampilkan di Toast (hanya jumlah baris/karakter dan jenis hasil parsing).
 * Semua fungsi publik dipanggil dari main thread (callback AccessibilityService).
 */
class A11yAutoReader(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "A11yAutoRead").apply { isDaemon = true } }

    // Seluruh field di bawah hanya disentuh dari main thread.
    private var shutDown = false
    private var pendingPackage: String? = null
    private var firstPendingAt = NONE
    private var inFlightTrigger = 0L
    private var timeoutRunnable: Runnable? = null
    private var lastReadStartAt = NONE
    private var lastToastAt = NONE

    private val fire = Runnable { onFire() }

    /** Dipanggil untuk event WINDOW_STATE/CONTENT yang sudah lolos allow-list dan filter. Hanya menjadwalkan; tidak membaca. */
    fun onTrigger(packageName: String) {
        if (shutDown || !A11yAllowList.isAllowed(packageName)) return
        val now = SystemClock.uptimeMillis()
        pendingPackage = packageName
        if (firstPendingAt == NONE) firstPendingAt = now
        // Debounce trailing, dengan batas tunggu maksimum agar aliran event terus-menerus tidak menunda selamanya.
        val maxWaitLeft = (firstPendingAt + MAX_WAIT_MS - now).coerceAtLeast(0L)
        main.removeCallbacks(fire)
        main.postDelayed(fire, minOf(DEBOUNCE_MS, maxWaitLeft))
    }

    private fun onFire() {
        if (shutDown) return
        val pkg = pendingPackage ?: return
        if (!A11yAllowList.isAllowed(pkg)) { pendingPackage = null; firstPendingAt = NONE; return }
        val now = SystemClock.uptimeMillis()
        val sinceLast = now - lastReadStartAt
        // Satu pembacaan aktif sekaligus, dan jarak minimum antar pembacaan (scroll/event berulang tidak membanjiri).
        if (inFlightTrigger != 0L) { reschedule(DEBOUNCE_MS); return }
        if (lastReadStartAt != NONE && sinceLast < MIN_READ_INTERVAL_MS) { reschedule(MIN_READ_INTERVAL_MS - sinceLast); return }
        // Pembacaan Pointer Mode (trigger milik jalur lain) sedang berjalan: jangan menimpanya; coba lagi nanti.
        if (A11yCoordinator.snapshot().state == A11yProcessState.DETECTING) { reschedule(DEBOUNCE_MS); return }

        pendingPackage = null
        firstPendingAt = NONE
        lastReadStartAt = now
        val trigger = A11yCoordinator.onReadStarted()
        inFlightTrigger = trigger
        val timeout = Runnable { onTimeout(trigger) }
        timeoutRunnable = timeout
        main.postDelayed(timeout, READ_TIMEOUT_MS)
        Log.i(TAG, "AUTO_READ_STARTED trigger=$trigger pkg=$pkg")
        try {
            executor.execute { readAndProcess(trigger, pkg) }
        } catch (e: RejectedExecutionException) {
            A11yCoordinator.onReadFinished(trigger, NodeTreeValidation.failed(0L, false, "executor_rejected"), null, "auto:$pkg")
            finish(trigger)
        }
    }

    private fun reschedule(delayMs: Long) {
        main.removeCallbacks(fire)
        main.postDelayed(fire, delayMs.coerceAtLeast(MIN_RESCHEDULE_MS))
    }

    // ------------------------------------------------------------ Background

    private fun readAndProcess(trigger: Long, pkg: String) {
        val service = AccessibilityReaderService.instance
        val t0 = SystemClock.uptimeMillis()
        val (result, validation) = try {
            if (service == null) AccessibilityReaderService.ReadResult.Unavailable to NodeTreeValidation.failed(0L, false, "service_gone")
            else service.readAllowedPackage(pkg)
        } catch (e: RuntimeException) {
            AccessibilityReaderService.ReadResult.Unavailable to
                NodeTreeValidation.failed(SystemClock.uptimeMillis() - t0, false, e.javaClass.simpleName)
        }
        val raw = (result as? AccessibilityReaderService.ReadResult.Text)?.text
        // Validasi node tree + kecukupan teks. Teks tidak cukup -> null -> koordinator menandai READ_FAILED("no_text").
        val text = raw?.let { TextQuality.tidy(it) }?.takeIf { TextQuality.isSufficient(it) }

        // Hasil dari trigger basi ditolak oleh koordinator (state/baseline tidak tersentuh); dedup via fingerprint di sana.
        A11yCoordinator.onReadFinished(trigger, validation, text, "auto:$pkg")

        // Satu snapshot atomik; bila trigger sudah bukan trigger terkini, hasil ini basi dan dibuang tanpa efek.
        val snap = A11yCoordinator.snapshot()
        if (snap.triggerId != trigger) {
            Log.i(TAG, "AUTO_READ_STALE_DROPPED stage=after_read trigger=$trigger")
            main.post { finish(trigger) }
            return
        }
        when (snap.state) {
            A11yProcessState.CONTENT_UNCHANGED ->
                Log.i(TAG, "AUTO_READ_DUPLICATE_SKIPPED trigger=$trigger hash=${snap.contentChange?.fingerprint}")
            A11yProcessState.CONTENT_AVAILABLE -> {
                if (text == null) { main.post { finish(trigger) }; return }
                if (snap.contentChange?.kind == ContentChange.Kind.MINOR_CHANGE) {
                    Log.i(TAG, "AUTO_READ_MINOR_CHANGE_SKIPPED trigger=$trigger sim=${snap.contentChange?.similarity}")
                } else {
                    process(trigger, pkg, text)
                    return
                }
            }
            else -> Log.i(TAG, "AUTO_READ_NO_RESULT trigger=$trigger state=${snap.state}")
        }
        main.post { finish(trigger) }
    }

    private fun process(trigger: Long, pkg: String, text: String) {
        if (!A11yCoordinator.markProcessing(trigger, "auto_read_processing")) {
            Log.i(TAG, "AUTO_READ_STALE_DROPPED stage=processing trigger=$trigger")
            main.post { finish(trigger) }
            return
        }
        val summary = buildSummary(pkg, text)
        main.post { deliver(trigger, summary) }
    }

    /** Ringkasan singkat tanpa isi teks: jumlah baris/karakter + hasil parsing [QuestionParser] (pipeline yang ada). */
    private fun buildSummary(pkg: String, text: String): String {
        val lines = text.lineSequence().count { it.isNotBlank() }
        val parsed = try { QuestionParser.parse(text) } catch (e: RuntimeException) { null }
        val kind = when {
            parsed == null -> "ringkasan dasar"
            parsed.isValid -> "soal terdeteksi, ${parsed.options.size} opsi"
            else -> "teks biasa"
        }
        return "Auto-read ${pkg.substringAfterLast('.')}: $lines baris, ${text.length} karakter, $kind"
    }

    // ------------------------------------------------------------ Main thread

    private fun deliver(trigger: Long, summary: String) {
        // Callback terlambat (sesi lama, timeout, shutdown, trigger baru) tidak boleh menimpa state atau memunculkan Toast.
        if (shutDown || trigger != inFlightTrigger) {
            Log.i(TAG, "AUTO_READ_STALE_DROPPED stage=deliver trigger=$trigger")
            return
        }
        // Penjaga akhir yang atomik: transisi ditolak koordinator bila trigger sudah basi -> tidak ada Toast.
        if (!A11yCoordinator.markResultReady(trigger, "auto_read_result")) {
            Log.i(TAG, "AUTO_READ_STALE_DROPPED stage=result_ready trigger=$trigger")
            finish(trigger)
            return
        }
        val now = SystemClock.uptimeMillis()
        if (lastToastAt == NONE || now - lastToastAt >= TOAST_MIN_INTERVAL_MS) {
            lastToastAt = now
            Toast.makeText(context.applicationContext, summary, Toast.LENGTH_SHORT).show()
            A11yCoordinator.markResultSeen(trigger, "auto_read_toast_shown")
            Log.i(TAG, "AUTO_READ_TOAST_SHOWN trigger=$trigger")
        } else {
            // Anti-spam: hasil tetap RESULT_READY (belum "seen") karena Toast tidak ditampilkan.
            Log.i(TAG, "AUTO_READ_TOAST_SUPPRESSED_COOLDOWN trigger=$trigger")
        }
        finish(trigger)
    }

    private fun onTimeout(trigger: Long) {
        if (trigger != inFlightTrigger) return
        Log.w(TAG, "AUTO_READ_TIMEOUT trigger=$trigger")
        // Koordinator menolak hasil susulan trigger ini (state bukan lagi DETECTING / trigger sudah berganti).
        A11yCoordinator.onReadFinished(trigger, NodeTreeValidation.failed(READ_TIMEOUT_MS, true, "timeout"), null, "auto:timeout")
        finish(trigger)
    }

    private fun finish(trigger: Long) {
        if (inFlightTrigger != trigger) return
        inFlightTrigger = 0L
        timeoutRunnable?.let { main.removeCallbacks(it) }
        timeoutRunnable = null
    }

    /** Dipanggil saat service unbind/destroy: batalkan jadwal, hentikan eksekutor, dan jadikan hasil susulan basi. */
    fun shutdown() {
        if (shutDown) return
        shutDown = true
        main.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        val t = inFlightTrigger
        inFlightTrigger = 0L
        timeoutRunnable = null
        pendingPackage = null
        if (t != 0L) A11yCoordinator.onReadCancelled(t, "auto_read_shutdown")
    }

    private companion object {
        const val TAG = "A11yAutoRead"
        const val NONE = Long.MIN_VALUE / 2
        const val DEBOUNCE_MS = 800L
        const val MAX_WAIT_MS = 3000L
        const val MIN_READ_INTERVAL_MS = 2500L
        const val MIN_RESCHEDULE_MS = 200L
        const val READ_TIMEOUT_MS = 4000L
        const val TOAST_MIN_INTERVAL_MS = 4000L
    }
}
