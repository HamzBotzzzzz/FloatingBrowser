package com.ilham.floatingbrowser

import android.os.SystemClock

/** Label status singkat untuk satu [A11yProcessState]. [toast] false = dicatat saja (sudah ditampilkan mekanisme lain). */
data class A11yStatusView(val text: String, val toast: Boolean)

object A11yStatusLabels {
    const val READING = "Membaca teks…"
    const val UNCHANGED = "Konten tidak berubah"
    const val FAILED = "Gagal membaca"
    const val PROCESSING = "Memproses…"
    const val DONE = "✓ Selesai"

    /**
     * Pemetaan state Task 1 -> label. Tidak semua state ditampilkan:
     *  - IDLE / RESULT_SEEN: tidak ada label (membersihkan status).
     *  - CONTENT_AVAILABLE: transisi singkat yang langsung disusul PROCESSING atau READ_FAILED; tidak ditampilkan.
     *  - READ_FAILED: pesan rinci sudah ditampilkan failAndRetry() di FloatingService (mekanisme status Pointer yang ada);
     *    label hanya dicatat agar tidak muncul dua pesan kegagalan berurutan.
     */
    fun forState(state: A11yProcessState): A11yStatusView? = when (state) {
        A11yProcessState.IDLE, A11yProcessState.RESULT_SEEN, A11yProcessState.CONTENT_AVAILABLE -> null
        A11yProcessState.DETECTING -> A11yStatusView(READING, true)
        A11yProcessState.CONTENT_UNCHANGED -> A11yStatusView(UNCHANGED, true)
        A11yProcessState.READ_FAILED -> A11yStatusView(FAILED, false)
        A11yProcessState.PROCESSING -> A11yStatusView(PROCESSING, true)
        A11yProcessState.RESULT_READY -> A11yStatusView(DONE, true)
    }
}

/**
 * Task 2: meneruskan state dari [A11yCoordinator] ke mekanisme status Pointer yang sudah ada (pesan singkat lewat Toast di
 * FloatingService; PointerOverlay tidak punya area teks status dan tidak diubah). Kelas ini TIDAK menyentuh WindowManager/View.
 *
 * Jaminan (semua di main thread):
 *  - Update yang sudah basi saat tiba (state/trigger berbeda dari state koordinator SAAT INI) dibuang; update dengan
 *    trigger lebih lama dari yang pernah terlihat dibuang.
 *  - Label yang sama untuk (state, trigger) yang sama tidak ditampilkan dua kali.
 *  - IDLE/RESULT_SEEN membersihkan tampilan dan status tertunda.
 *  - Bila Pointer flow tidak aktif, label terakhir disimpan (hanya yang terakhir) dan ditampilkan oleh [onPointerShown]
 *    bila masih segar dan masih cocok dengan state saat ini. "Aktif" di sini hanya status internal, bukan bukti overlay terlihat.
 */
class A11yStatusPresenter(
    private val isPointerActive: () -> Boolean,
    private val display: (String) -> Unit,
    private val clearDisplay: () -> Unit,
    private val liveSnapshot: () -> A11ySnapshot = { A11yCoordinator.snapshot() },
    private val uptime: () -> Long = { SystemClock.uptimeMillis() }
) {
    private class Pending(val text: String, val state: A11yProcessState, val trigger: Long, val at: Long)

    private var lastKey: Pair<A11yProcessState, Long>? = null
    private var highestTrigger = 0L
    private var pending: Pending? = null
    private var lastShownText: String? = null
    private var lastShownAt = 0L

    /** Teks status terakhir yang dihitung (untuk diagnosis); null setelah dibersihkan. */
    var lastStatusText: String? = null
        private set

    fun onUpdate(update: A11yUpdate) {
        val snap = update.snapshot
        val live = liveSnapshot()
        // Callback terlambat: state sudah berubah sejak update ini dibuat; update yang lebih baru akan menyusul.
        if (snap.state != live.state || snap.triggerId != live.triggerId) return
        if (snap.triggerId != 0L) {
            if (snap.triggerId < highestTrigger) return
            highestTrigger = snap.triggerId
        }
        val key = snap.state to snap.triggerId
        if (key == lastKey) return
        lastKey = key

        val view = A11yStatusLabels.forState(snap.state)
        if (view == null) {
            if (snap.state == A11yProcessState.IDLE || snap.state == A11yProcessState.RESULT_SEEN) clear()
            return
        }
        lastStatusText = view.text
        if (!view.toast) { pending = null; return }
        if (isPointerActive()) {
            pending = null
            present(view.text)
        } else {
            pending = Pending(view.text, snap.state, snap.triggerId, uptime())
        }
    }

    /** Dipanggil setelah overlay Pointer berhasil dipasang: tampilkan status tertunda bila masih relevan. */
    fun onPointerShown() {
        val p = pending ?: return
        pending = null
        if (uptime() - p.at > PENDING_TTL_MS) return
        val live = liveSnapshot()
        if (live.state != p.state || live.triggerId != p.trigger) return
        present(p.text)
    }

    /** Catat pesan sama yang baru ditampilkan komponen lain (mis. toast awal beginCapture) agar tidak dobel. */
    fun noteExternalShown(text: String) {
        lastShownText = text
        lastShownAt = uptime()
    }

    /** Bersihkan tampilan dan status tertunda (sesi dibatalkan/service berhenti). */
    fun clear() {
        pending = null
        lastStatusText = null
        clearDisplay()
    }

    private fun present(text: String) {
        val now = uptime()
        if (text == lastShownText && now - lastShownAt < DEDUP_MS) return
        lastShownText = text
        lastShownAt = now
        display(text)
    }

    private companion object {
        const val DEDUP_MS = 4_000L
        const val PENDING_TTL_MS = 10_000L
    }
}
