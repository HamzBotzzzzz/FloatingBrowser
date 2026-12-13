package com.ilham.floatingbrowser

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Stage 16: orkestrator SATU siklus interaksi tervalidasi. Murni Kotlin; baca layar dan klik disuntikkan.
 *
 *   READY -> SELECTING (cari + validasi + baca ulang + klik SATU kali) -> VERIFYING_SELECTION -> SELECTED
 *         -> NAVIGATING (deteksi Stage 14 + validasi + baca ulang + klik SATU kali) -> VERIFYING_NAVIGATION -> COMPLETED
 *   Kapan pun: FAILED atau NEEDS_REVIEW (siklus berhenti; tidak ada langkah berikutnya, tidak ada klik ulang).
 *
 * Jaminan: satu siklus aktif (panggilan kedua ditolak); satu klik per langkah dan per pertanyaan (klik ulang untuk
 * pertanyaan yang sama ditolak sebagai DUPLICATE_ACTION); selang minimum antar klik; pembatalan ([cancel]) dihormati di
 * setiap titik pemeriksaan; tepat satu hasil per siklus (di main thread). Tidak ada batch / loop (Stage 17).
 * Panggil fungsi publik dari main thread.
 */
class UiActionController(
    private val main: NavigationMainPoster,
    private val clock: () -> Long,
    private val reader: UiScreenReader,
    private val clicker: UiClicker,
    private val sleeper: UiSleeper,
    private val navigationStore: NavigationStore?,
    private val cfg: UiInteractionConfig,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(questionId: String, status: UiInteractionStatus)
        fun onResult(result: UiInteractionResult)
    }

    private val selectionHandler = AnswerSelectionHandler(cfg)
    private val selectionVerifier = SelectionVerifier()
    private val navHandler = NavigationActionHandler(cfg)
    private val navVerifier = NavigationVerifier()

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "UiAction").apply { isDaemon = true } }
    @Volatile private var running = false
    @Volatile private var cancelled = false
    @Volatile private var released = false
    private val selectionClicked = ConcurrentHashMap.newKeySet<String>()
    private val navigationClicked = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastClickAt = Long.MIN_VALUE

    val isBusy: Boolean get() = running

    /**
     * Mulai satu siklus. False bila siklus lain sedang berjalan.
     * @param activeQuestionId id pertanyaan aktif saat ini; dibaca ulang di setiap titik pemeriksaan.
     * @param navigate false = berhenti setelah pilihan terverifikasi (SELECTED); true = lanjut klik navigasi.
     */
    fun run(question: ParsedQuestion, match: AnswerMatchResult?, activeQuestionId: () -> String?, navigate: Boolean): Boolean {
        if (released || running) return false
        running = true
        cancelled = false
        try {
            executor.execute {
                val result = try {
                    Cycle(question, match, activeQuestionId, navigate).execute()
                } catch (e: RuntimeException) {
                    UiInteractionResult(question.questionId, UiInteractionStatus.FAILED, UiReason.CLICK_REJECTED,
                        timestamp = clock(), notes = listOf("exception:${e.javaClass.simpleName}"))
                }
                running = false
                main.post(Runnable { if (!released) listener.onResult(result) })
            }
        } catch (e: RejectedExecutionException) {
            running = false
            return false
        }
        return true
    }

    /** Hentikan secepatnya. Klik yang sudah terkirim tidak dapat ditarik; hasil akhir melaporkan jumlah klik. */
    fun cancel() { cancelled = true }

    fun release() {
        released = true
        cancelled = true
        executor.shutdownNow()
    }

    /** Lupakan riwayat klik (mis. saat sesi baru dimulai oleh pengguna). */
    fun resetHistory() { selectionClicked.clear(); navigationClicked.clear(); lastClickAt = Long.MIN_VALUE }

    // ------------------------------------------------------------------------------------------------

    private inner class Cycle(
        val q: ParsedQuestion,
        val match: AnswerMatchResult?,
        val activeId: () -> String?,
        val navigate: Boolean
    ) {
        val startedAt = clock()
        var clicks = 0
        var selectedOption: AnswerOption? = null
        var selectionConfirmed = false
        var navElement: NavigationElement? = null
        var navConfirmed = false
        var newQuestion = false
        val notes = ArrayList<String>()

        fun status(s: UiInteractionStatus) {
            main.post(Runnable { if (!released) listener.onStatus(q.questionId, s) })
        }

        fun done(status: UiInteractionStatus, reason: UiReason?): UiInteractionResult {
            status(status)
            return UiInteractionResult(
                questionId = q.questionId, status = status, reason = reason,
                selectedOptionId = selectedOption?.optionId, selectedOptionLabel = selectedOption?.optionLabel,
                selectionConfirmed = selectionConfirmed,
                navigationElementId = navElement?.elementId, navigationType = navElement?.navigationType,
                navigationConfirmed = navConfirmed, newQuestionAvailable = newQuestion,
                clicksDispatched = clicks, timestamp = clock(), notes = notes
            )
        }

        /** Null bila boleh lanjut; selain itu hasil penghentian (dibatalkan / timeout / pertanyaan tidak aktif lagi). */
        fun checkpoint(): UiInteractionResult? {
            if (cancelled) return done(UiInteractionStatus.FAILED, UiReason.CANCELLED)
            if (clock() - startedAt > cfg.cycleTimeoutMs) return done(UiInteractionStatus.FAILED, UiReason.TIMEOUT)
            if (activeId() != q.questionId) return done(UiInteractionStatus.NEEDS_REVIEW, UiReason.QUESTION_NOT_ACTIVE)
            return null
        }

        /** Tidur dalam potongan kecil agar [cancel] cepat dihormati. */
        fun pause(ms: Long) {
            var left = ms
            while (left > 0 && !cancelled) {
                val step = minOf(left, 50L)
                sleeper.sleep(step)
                left -= step
            }
        }

        fun read(): UiScreenRead = reader.read()

        /** Klik dengan jaminan selang minimum. Mengembalikan null bila terkirim, atau hasil penghentian. */
        fun dispatch(target: ClickTarget, bookkeeping: MutableSet<String>, afterClick: Boolean): Pair<UiInteractionResult?, Long> {
            val now = clock()
            if (bookkeeping.contains(q.questionId) || (lastClickAt != Long.MIN_VALUE && now - lastClickAt in 0 until cfg.minClickGapMs)) {
                return Pair(done(if (afterClick) UiInteractionStatus.NEEDS_REVIEW else UiInteractionStatus.FAILED, UiReason.DUPLICATE_ACTION), now)
            }
            bookkeeping.add(q.questionId) // dicatat SEBELUM klik: kegagalan di tengah tidak boleh membuka klik kedua
            lastClickAt = now
            val outcome = clicker.click(target)
            val failure = when (outcome) {
                ClickOutcome.CLICKED -> null
                ClickOutcome.NODE_NOT_FOUND -> UiReason.NODE_UNAVAILABLE
                ClickOutcome.NODE_AMBIGUOUS -> UiReason.OPTION_AMBIGUOUS
                ClickOutcome.NOT_CLICKABLE -> UiReason.NOT_CLICKABLE
                ClickOutcome.DISABLED -> UiReason.TARGET_DISABLED
                ClickOutcome.ACTION_REJECTED -> UiReason.CLICK_REJECTED
                ClickOutcome.SERVICE_UNAVAILABLE -> UiReason.SERVICE_UNAVAILABLE
            }
            if (failure != null) {
                // Klik tidak terkirim; bookkeeping tetap agar tidak diulang membabi buta dalam sesi ini.
                return Pair(done(UiInteractionStatus.FAILED, failure), now)
            }
            clicks++
            return Pair(null, now)
        }

        fun unavailable(r: UiScreenRead.Unavailable, afterClick: Boolean): UiInteractionResult =
            done(if (afterClick) UiInteractionStatus.NEEDS_REVIEW else UiInteractionStatus.FAILED,
                if (r.permissionRevoked) UiReason.SERVICE_UNAVAILABLE else UiReason.SCREEN_UNAVAILABLE)

        fun execute(): UiInteractionResult {
            status(UiInteractionStatus.READY)
            checkpoint()?.let { return it }

            // 1) Prasyarat jawaban (Stage 15)
            val option = when (val g = selectionHandler.prepare(q, match, activeId(), clock())) {
                is Gate.Stop -> return done(g.status, g.reason)
                is Gate.Ok -> g.option
            }
            selectedOption = option

            // 2) Cari + validasi target pada tampilan terbaru
            status(UiInteractionStatus.SELECTING)
            checkpoint()?.let { return it }
            val first = when (val r = read()) {
                is UiScreenRead.Unavailable -> return unavailable(r, false)
                is UiScreenRead.Snapshot -> r.snapshot
            }
            val firstLoc = when (val l = selectionHandler.locate(q, option, first, clock())) {
                is Located.Stop -> return done(l.status, l.reason)
                is Located.Ok -> l
            }
            val located = firstLoc.node
            // Stage 17.6: catat kontrol yang dipakai (mis. "control=B via LABEL_RAIL"); bukan sekadar mencari tombol berdasarkan huruf.
            notes.add("control=${located.text} via ${firstLoc.method ?: "-"}")

            var clickTs = 0L
            var clicked = false
            if (cfg.skipClickIfAlreadySelected && selectionVerifier.alreadySelected(q, option, first)) {
                notes.add("already_selected_no_click")
            } else if (!cfg.overridePreselected && selectionVerifier.otherSelected(q, option, first)) {
                // Stage 17.5B: jawaban lain sudah dipilih sebelumnya; jangan menimpanya secara otomatis.
                return done(UiInteractionStatus.NEEDS_REVIEW, UiReason.PRESELECTED_OTHER)
            } else {
                // 3) Baca ulang tepat sebelum klik: target harus sama dan tidak bergeser
                checkpoint()?.let { return it }
                val second = when (val r = read()) {
                    is UiScreenRead.Unavailable -> return unavailable(r, false)
                    is UiScreenRead.Snapshot -> r.snapshot
                }
                val secondLoc = when (val l = selectionHandler.locate(q, option, second, clock())) {
                    is Located.Stop -> return done(l.status, l.reason)
                    is Located.Ok -> l
                }
                val relocated = secondLoc.node
                selectionHandler.stable(located, relocated)?.let { return done(UiInteractionStatus.FAILED, it) }
                // Stage 17.6: hubungan opsi -> kontrol harus sama pada dua pembacaan; bila struktur UI berubah, tidak diklik.
                if (firstLoc.signature != secondLoc.signature) return done(UiInteractionStatus.NEEDS_REVIEW, UiReason.ASSOCIATION_CHANGED)
                checkpoint()?.let { return it }

                // 4) Satu klik
                val bounds = relocated.bounds ?: return done(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)
                val (stop, ts) = dispatch(ClickTarget(relocated.text, bounds), selectionClicked, false)
                if (stop != null) return stop
                clickTs = ts
                clicked = true
            }

            // 5) Verifikasi pilihan pada tampilan terbaru
            status(UiInteractionStatus.VERIFYING_SELECTION)
            pause(if (clicked) cfg.settleMs else 0L)
            val sel = verifySelection(option, if (clicked) clickTs else 0L, clicked)
            if (sel != null) return sel
            selectionConfirmed = true
            status(UiInteractionStatus.SELECTED)
            if (!navigate) return done(UiInteractionStatus.SELECTED, null)

            return navigation(option)
        }

        /** Null bila terkonfirmasi; selain itu hasil penghentian. */
        fun verifySelection(option: AnswerOption, minTs: Long, afterClick: Boolean): UiInteractionResult? {
            val deadline = clock() + cfg.verifyTimeoutMs
            var last: SelectionVerdict? = null
            while (true) {
                if (cancelled) return done(UiInteractionStatus.FAILED, UiReason.CANCELLED)
                val snap = when (val r = read()) {
                    is UiScreenRead.Unavailable -> return unavailable(r, afterClick)
                    is UiScreenRead.Snapshot -> r.snapshot
                }
                val v = selectionVerifier.verify(q, option, snap, minTs)
                when (v.kind) {
                    SelectionVerdict.Kind.CONFIRMED -> return null
                    SelectionVerdict.Kind.FINAL -> { notes.addAll(v.notes); return done(v.status, v.reason) }
                    SelectionVerdict.Kind.NOT_YET -> last = v
                }
                if (clock() >= deadline) break
                pause(cfg.pollMs)
            }
            val v = last!!
            notes.addAll(v.notes)
            return done(v.status, v.reason)
        }

        fun navigation(option: AnswerOption): UiInteractionResult {
            status(UiInteractionStatus.NAVIGATING)
            checkpoint()?.let { return it }

            val n1 = when (val r = read()) {
                is UiScreenRead.Unavailable -> return unavailable(r, true)
                is UiScreenRead.Snapshot -> r.snapshot
            }
            // Konteks halaman masih sama dan pilihan masih terpilih sebelum maju.
            val ctx = selectionVerifier.verify(q, option, n1, 0L)
            if (ctx.kind != SelectionVerdict.Kind.CONFIRMED) {
                notes.addAll(ctx.notes)
                return done(UiInteractionStatus.NEEDS_REVIEW, UiReason.SCREEN_CHANGED)
            }
            val gate1 = when (val g = navHandler.locate(n1, navigationStore?.latest(), clock(), q)) {
                is NavGate.Stop -> { notes.addAll(g.notes); return done(g.status, g.reason) }
                is NavGate.Ok -> g
            }
            navElement = gate1.element

            checkpoint()?.let { return it }
            val n2 = when (val r = read()) {
                is UiScreenRead.Unavailable -> return unavailable(r, true)
                is UiScreenRead.Snapshot -> r.snapshot
            }
            val gate2 = when (val g = navHandler.locate(n2, navigationStore?.latest(), clock(), q)) {
                is NavGate.Stop -> { notes.addAll(g.notes); return done(g.status, g.reason) }
                is NavGate.Ok -> g
            }
            navHandler.stable(gate1.element, gate2.element)?.let { return done(UiInteractionStatus.FAILED, it) }
            navElement = gate2.element
            checkpoint()?.let { return it }

            val b = gate2.element.bounds ?: return done(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)
            val preKey = UiText.screenKey(n2)
            val (stop, clickTs) = dispatch(ClickTarget(gate2.element.label, b), navigationClicked, true)
            if (stop != null) return stop

            status(UiInteractionStatus.VERIFYING_NAVIGATION)
            pause(cfg.settleMs)
            val deadline = clock() + cfg.navVerifyTimeoutMs
            var last: NavigationVerdict? = null
            while (true) {
                if (cancelled) return done(UiInteractionStatus.FAILED, UiReason.CANCELLED)
                val snap = when (val r = read()) {
                    is UiScreenRead.Unavailable -> return unavailable(r, true)
                    is UiScreenRead.Snapshot -> r.snapshot
                }
                val v = navVerifier.verify(q, preKey, snap, clickTs, clock())
                if (v.kind == NavigationVerdict.Kind.CONFIRMED) {
                    navConfirmed = true
                    newQuestion = true
                    return done(UiInteractionStatus.COMPLETED, null)
                }
                last = v
                if (clock() >= deadline) break
                pause(cfg.pollMs)
            }
            val v = last!!
            navConfirmed = v.pageChanged
            return done(v.status, v.reason)
        }
    }
}
