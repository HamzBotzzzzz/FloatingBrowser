package com.ilham.floatingbrowser

/**
 * Tes JVM Stage 17 (tanpa Android): port palsu + penjadwal palsu menggerakkan AutomaticAnswerController sungguhan.
 * Yang diuji adalah orkestrasi (urutan tahap, penghitung, duplikasi, pembatalan, timeout, penanganan error), bukan mesin
 * Stage 11-16 itu sendiri (sudah punya tes sendiri) dan bukan UI/Android.
 */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private class FakePoster : NavigationMainPoster {
    val scheduled = ArrayList<Pair<Runnable, Long>>()
    override fun post(r: Runnable) { r.run() }
    override fun postDelayed(r: Runnable, delayMs: Long) { scheduled.add(r to delayMs) }
    override fun remove(r: Runnable) { scheduled.removeAll { it.first === r } }
    /** Jalankan semua runnable terjadwal dengan penundaan [ms]. */
    fun fire(ms: Long) {
        val due = scheduled.filter { it.second == ms }
        scheduled.removeAll(due)
        due.forEach { it.first.run() }
    }
}

private class FakePorts : AutoAnswerPorts {
    var blocker: AutoStopReason? = null
    var extractBusy = false
    var extractStarts = 0
    var extractCancels = 0
    val sent = ArrayList<ParsedQuestion>()
    var sendOutcome = AutoSendOutcome.SENT
    var matchStatus = AnswerMatchStatus.MATCHED
    var uiStartOk = true
    var uiStarts = 0
    var uiCancels = 0
    var aiCancels = 0
    var finished = 0
    var prepExtract = 0
    var prepInteract = 0
    var activeId: (() -> String?)? = null

    override fun startBlocker() = blocker
    override fun prepareForExtraction() { prepExtract++ }
    override fun startExtraction(): Boolean { if (extractBusy) return false; extractStarts++; return true }
    override fun cancelExtraction() { extractCancels++ }
    override fun parse(text: String): ParsedQuestion = QuestionParser.parse(text)
    override fun sendToAi(parsed: ParsedQuestion): AutoSendOutcome { sent.add(parsed); return sendOutcome }
    override fun cancelAi() { aiCancels++ }
    override fun match(parsed: ParsedQuestion, ai: AiResponseResult): AnswerMatchResult {
        val opt = parsed.options[1]
        val ok = matchStatus == AnswerMatchStatus.MATCHED
        return AnswerMatchResult(
            parsed.questionId, if (ok) opt.optionId else null, if (ok) opt.optionLabel else null,
            if (ok) opt.optionText else null, if (ok) 0.9 else 0.0, AnswerMatchMethod.LABEL_EXPLICIT, matchStatus, ai.responseText, 0L
        )
    }
    override fun prepareForInteraction() { prepInteract++ }
    override fun startInteraction(parsed: ParsedQuestion, match: AnswerMatchResult, activeQuestionId: () -> String?): Boolean {
        if (!uiStartOk) return false
        uiStarts++
        activeId = activeQuestionId
        return true
    }
    override fun cancelInteraction() { uiCancels++ }
    override fun onFinished() { finished++ }
}

private class H {
    val poster = FakePoster()
    val ports = FakePorts()
    val cfg = AutoAnswerConfig()
    val snaps = ArrayList<AutoAnswerSnapshot>()
    val c = AutomaticAnswerController(poster, ports, cfg) { snaps.add(it) }
    val s get() = c.snapshot()

    fun text(n: Int) = "Soal nomor $n: manakah jawaban yang benar untuk kasus $n?\nA. Alpha $n\nB. Bravo $n\nC. Charlie $n\nD. Delta $n"
    fun ai(q: ParsedQuestion, ok: Boolean = true, failure: AiFailure? = null, status: AiProcessStatus? = null) =
        AiResponseResult(q.questionId, if (ok) "Jawaban: B" else "", status ?: if (ok) AiProcessStatus.SUCCESS else AiProcessStatus.FAILED,
            if (ok) null else failure, 0L)
    fun ui(q: ParsedQuestion, status: UiInteractionStatus = UiInteractionStatus.COMPLETED, reason: UiReason? = null,
           sel: Boolean = true, nav: Boolean = true, next: Boolean = true) =
        UiInteractionResult(q.questionId, status, reason, selectedOptionLabel = "B", selectionConfirmed = sel,
            navigationConfirmed = nav, newQuestionAvailable = next, clicksDispatched = 2)

    /** Satu pertanyaan sukses penuh sampai hasil Stage 16. */
    fun fullQuestion(n: Int) {
        c.onExtractionSuccess(text(n))
        val q = ports.sent.last()
        c.onAiResult(ai(q))
        c.onUiResult(ui(q))
        poster.fire(cfg.interQuestionDelayMs)
    }
}

fun main() {
    // 1. Keadaan awal + batch limit
    run {
        val h = H()
        check("awal IDLE", h.s.state == AutoRunState.IDLE && h.s.completed == 0 && h.s.limit == 5)
        check("limit 10 diterima", h.c.setLimit(10) && h.s.limit == 10)
        check("limit 7 ditolak", !h.c.setLimit(7) && h.s.limit == 10)
        for (n in listOf(5, 10, 15, 30)) check("limit $n valid", h.c.setLimit(n) && h.s.limit == n)
        h.c.start()
        check("limit ditolak saat aktif", !h.c.setLimit(5) && h.s.limit == 30)
    }

    // 2. Start diblokir (Accessibility belum siap / fitur lain aktif)
    run {
        val h = H(); h.ports.blocker = AutoStopReason.NOT_READY_ACCESSIBILITY
        check("start diblokir -> false", !h.c.start())
        check("diblokir: FAILED + alasan", h.s.state == AutoRunState.FAILED && h.s.stopReason == AutoStopReason.NOT_READY_ACCESSIBILITY)
        check("diblokir: tidak ada ekstraksi", h.ports.extractStarts == 0 && h.ports.finished == 1)
        val h2 = H(); h2.ports.extractBusy = true
        check("ekstraksi sibuk -> FAILED BUSY_OTHER_FEATURE", !h2.c.start() && h2.s.stopReason == AutoStopReason.BUSY_OTHER_FEATURE)
    }

    // 3. Start ganda tidak memulai dua siklus
    run {
        val h = H()
        check("start pertama", h.c.start() && h.s.phase == AutoPhase.EXTRACTING && h.s.detection == AutoStep.ACTIVE)
        check("start kedua ditolak", !h.c.start() && h.ports.extractStarts == 1 && h.ports.prepExtract == 1)
    }

    // 4. Satu pertanyaan penuh: counter hanya naik setelah Stage 16 COMPLETED
    run {
        val h = H(); h.c.start()
        h.c.onExtractionSuccess(h.text(1))
        check("setelah parse: kirim ke AI, menunggu", h.s.phase == AutoPhase.WAITING_AI && h.s.detection == AutoStep.DONE &&
            h.s.aiSync == AutoStep.ACTIVE && h.ports.sent.size == 1)
        val q = h.ports.sent[0]
        h.c.onAiResult(h.ai(q))
        check("respons AI SAJA tidak menambah counter", h.s.completed == 0 && h.s.phase == AutoPhase.INTERACTING &&
            h.s.aiSync == AutoStep.DONE && h.s.matching == AutoStep.DONE && h.ports.uiStarts == 1 && h.ports.prepInteract == 1)
        h.c.onUiStatus(q.questionId, UiInteractionStatus.SELECTED)
        check("status UI: pilihan selesai", h.s.selection == AutoStep.DONE)
        h.c.onUiStatus(q.questionId, UiInteractionStatus.VERIFYING_NAVIGATION)
        check("status UI: navigasi aktif", h.s.navigation == AutoStep.ACTIVE)
        h.c.onUiResult(h.ui(q))
        check("counter naik setelah COMPLETED", h.s.completed == 1 && h.s.phase == AutoPhase.BETWEEN_QUESTIONS && h.s.state == AutoRunState.RUNNING)
        check("pertanyaan berikutnya baru dimulai setelah jeda", h.ports.extractStarts == 1)
        h.poster.fire(h.cfg.interQuestionDelayMs)
        check("soal berikutnya: ekstraksi ke-2", h.ports.extractStarts == 2 && h.s.phase == AutoPhase.EXTRACTING && h.s.aiSync == AutoStep.PENDING)
    }

    // 5. Batch berhenti otomatis di limit
    run {
        val h = H(); h.c.setLimit(5); h.c.start()
        for (n in 1..5) h.fullQuestion(n)
        check("batch 5: COMPLETED + LIMIT_REACHED", h.s.state == AutoRunState.COMPLETED && h.s.stopReason == AutoStopReason.LIMIT_REACHED && h.s.completed == 5)
        check("tidak ada soal ke-6", h.ports.extractStarts == 5 && h.poster.scheduled.isEmpty() && h.ports.sent.size == 5)
        check("onFinished dipanggil sekali", h.ports.finished == 1)
        check("start ulang mereset counter", h.c.start() && h.s.completed == 0 && h.s.state == AutoRunState.RUNNING)
    }

    // 6. Kegagalan AI: retry sekali untuk sementara; tidak untuk INVALID
    run {
        val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1)); val q = h.ports.sent[0]
        h.c.onAiResult(h.ai(q, ok = false, failure = AiFailure.RESPONSE_TIMEOUT, status = AiProcessStatus.TIMEOUT))
        check("timeout AI: dicoba ulang sekali", h.s.state == AutoRunState.RUNNING && h.ports.sent.size == 2 && h.ports.aiCancels == 1)
        h.c.onAiResult(h.ai(q, ok = false, failure = AiFailure.RESPONSE_TIMEOUT, status = AiProcessStatus.TIMEOUT))
        check("timeout AI kedua: FAILED AI_TIMEOUT", h.s.state == AutoRunState.FAILED && h.s.stopReason == AutoStopReason.AI_TIMEOUT && h.s.completed == 0 && h.ports.sent.size == 2)
        val h2 = H(); h2.c.start(); h2.c.onExtractionSuccess(h2.text(1)); val q2 = h2.ports.sent[0]
        h2.c.onAiResult(h2.ai(q2, ok = false, failure = AiFailure.INVALID_RESPONSE))
        check("INVALID_RESPONSE tidak dicoba ulang", h2.s.state == AutoRunState.FAILED && h2.s.stopReason == AutoStopReason.AI_FAILED && h2.ports.sent.size == 1)
    }

    // 7. Event duplikat / basi diabaikan
    run {
        val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1)); val q = h.ports.sent[0]
        h.c.onExtractionSuccess(h.text(2))
        check("ekstraksi ganda diabaikan (tidak kirim kedua)", h.ports.sent.size == 1)
        h.c.onAiResult(AiResponseResult("id-lain", "Jawaban: B", AiProcessStatus.SUCCESS, null, 0L))
        check("respons AI id lain diabaikan", h.s.phase == AutoPhase.WAITING_AI && h.ports.uiStarts == 0)
        h.c.onAiResult(h.ai(q)); h.c.onAiResult(h.ai(q))
        check("respons AI ganda tidak memulai UI dua kali", h.ports.uiStarts == 1)
        h.c.onUiResult(h.ui(q)); h.c.onUiResult(h.ui(q))
        check("hasil UI ganda tidak menambah counter dua kali", h.s.completed == 1)
        h.c.onExtractionSuccess(h.text(3))
        check("ekstraksi di luar tahap diabaikan", h.ports.sent.size == 1)
    }

    // 8. Pencocokan tidak MATCHED -> berhenti, UI tidak disentuh
    run {
        for ((st, why) in listOf(
            AnswerMatchStatus.AMBIGUOUS to AutoStopReason.MATCH_AMBIGUOUS,
            AnswerMatchStatus.NEEDS_REVIEW to AutoStopReason.MATCH_AMBIGUOUS,
            AnswerMatchStatus.NO_MATCH to AutoStopReason.MATCH_NONE,
            AnswerMatchStatus.QUESTION_ID_MISMATCH to AutoStopReason.MATCH_NONE
        )) {
            val h = H(); h.ports.matchStatus = st; h.c.start(); h.c.onExtractionSuccess(h.text(1)); h.c.onAiResult(h.ai(h.ports.sent[0]))
            check("match $st -> NEEDS_REVIEW $why", h.s.state == AutoRunState.NEEDS_REVIEW && h.s.stopReason == why &&
                h.s.matching == AutoStep.FAILED && h.ports.uiStarts == 0 && h.s.completed == 0, { "-> ${h.s}" })
        }
    }

    // 9. Hasil Stage 16 selain sukses penuh tidak dihitung dan menghentikan batch
    run {
        fun go(r: (H, ParsedQuestion) -> UiInteractionResult, state: AutoRunState, why: AutoStopReason, name: String) {
            val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1)); val q = h.ports.sent[0]; h.c.onAiResult(h.ai(q))
            h.c.onUiResult(r(h, q))
            check(name, h.s.state == state && h.s.stopReason == why && h.s.completed == 0 && h.poster.scheduled.none { it.second == h.cfg.interQuestionDelayMs },
                { "-> ${h.s}" })
        }
        go({ h, q -> h.ui(q, UiInteractionStatus.NEEDS_REVIEW, UiReason.SELECTION_STATE_UNKNOWN, nav = false, next = false) },
            AutoRunState.NEEDS_REVIEW, AutoStopReason.UI_NEEDS_REVIEW, "UI NEEDS_REVIEW")
        go({ h, q -> h.ui(q, UiInteractionStatus.FAILED, UiReason.WRONG_OPTION_SELECTED, sel = false, nav = false, next = false) },
            AutoRunState.FAILED, AutoStopReason.UI_FAILED, "UI FAILED")
        go({ h, q -> h.ui(q, UiInteractionStatus.FAILED, UiReason.TIMEOUT, sel = false, nav = false, next = false) },
            AutoRunState.FAILED, AutoStopReason.UI_TIMEOUT, "UI TIMEOUT")
        go({ h, q -> h.ui(q, UiInteractionStatus.COMPLETED, next = false) },
            AutoRunState.NEEDS_REVIEW, AutoStopReason.UI_NEEDS_REVIEW, "COMPLETED tanpa soal baru tidak dihitung")
        go({ h, q -> h.ui(q, UiInteractionStatus.COMPLETED, nav = false) },
            AutoRunState.NEEDS_REVIEW, AutoStopReason.UI_NEEDS_REVIEW, "COMPLETED tanpa navigasi terverifikasi tidak dihitung")
        go({ h, q -> h.ui(q, UiInteractionStatus.SELECTED, nav = false, next = false) },
            AutoRunState.NEEDS_REVIEW, AutoStopReason.UI_NEEDS_REVIEW, "SELECTED (tanpa navigasi) tidak dihitung")
    }

    // 10. Soal yang sama terbaca lagi setelah selesai -> berhenti, tidak dikirim ulang
    run {
        val h = H(); h.c.start(); h.fullQuestion(1)
        h.c.onExtractionSuccess(h.text(1))
        check("soal sama berulang -> NEEDS_REVIEW DUPLICATE_QUESTION", h.s.state == AutoRunState.NEEDS_REVIEW &&
            h.s.stopReason == AutoStopReason.DUPLICATE_QUESTION && h.ports.sent.size == 1 && h.s.completed == 1)
    }

    // 11. Kegagalan ekstraksi
    run {
        val h = H(); h.c.start()
        h.c.onExtractionFailure(AutoExtractFailure.NOTHING_READABLE)
        check("NOTHING_READABLE dicoba ulang sekali", h.s.state == AutoRunState.RUNNING && h.ports.extractStarts == 2)
        h.c.onExtractionFailure(AutoExtractFailure.NOTHING_READABLE)
        check("kedua kali: FAILED EXTRACTION_FAILED", h.s.state == AutoRunState.FAILED && h.s.stopReason == AutoStopReason.EXTRACTION_FAILED && h.s.detection == AutoStep.FAILED)
        val h2 = H(); h2.c.start(); h2.c.onExtractionFailure(AutoExtractFailure.A11Y_UNAVAILABLE)
        check("A11Y_UNAVAILABLE tidak dicoba ulang", h2.s.stopReason == AutoStopReason.NOT_READY_ACCESSIBILITY && h2.ports.extractStarts == 1)
        val h3 = H(); h3.c.start(); h3.c.onExtractionFailure(AutoExtractFailure.A11Y_TIMEOUT); h3.c.onExtractionFailure(AutoExtractFailure.A11Y_TIMEOUT)
        check("A11Y_TIMEOUT -> EXTRACTION_TIMEOUT", h3.s.stopReason == AutoStopReason.EXTRACTION_TIMEOUT)
        val h4 = H(); h4.c.start(); h4.c.onExtractionSuccess("x"); h4.c.onExtractionSuccess("x")
        check("parse INVALID: retry sekali lalu FAILED", h4.s.state == AutoRunState.FAILED && h4.s.stopReason == AutoStopReason.PARSE_INVALID && h4.ports.sent.isEmpty() && h4.ports.extractStarts == 2,
            { "-> ${h4.s} ${h4.ports.extractStarts}" })
    }

    // 12. Timeout jaring pengaman per tahap
    run {
        val h = H(); h.c.start()
        h.poster.fire(h.cfg.extractTimeoutMs)
        check("timeout ekstraksi: cancel + retry", h.ports.extractCancels == 1 && h.ports.extractStarts == 2 && h.s.state == AutoRunState.RUNNING)
        h.poster.fire(h.cfg.extractTimeoutMs)
        check("timeout ekstraksi kedua: FAILED", h.s.stopReason == AutoStopReason.EXTRACTION_TIMEOUT && h.s.state == AutoRunState.FAILED)
        val h2 = H(); h2.c.start(); h2.c.onExtractionSuccess(h2.text(1))
        h2.poster.fire(h2.cfg.aiTimeoutMs)
        check("timeout AI: kirim ulang sekali", h2.ports.sent.size == 2 && h2.ports.aiCancels == 1)
        h2.poster.fire(h2.cfg.aiTimeoutMs)
        check("timeout AI kedua: FAILED AI_TIMEOUT", h2.s.stopReason == AutoStopReason.AI_TIMEOUT && h2.s.state == AutoRunState.FAILED)
        val h3 = H(); h3.c.start(); h3.c.onExtractionSuccess(h3.text(1)); h3.c.onAiResult(h3.ai(h3.ports.sent[0]))
        h3.poster.fire(h3.cfg.uiTimeoutMs)
        check("timeout UI: cancel + FAILED UI_TIMEOUT", h3.ports.uiCancels == 1 && h3.s.stopReason == AutoStopReason.UI_TIMEOUT && h3.s.state == AutoRunState.FAILED)
        val q = h3.ports.sent[0]; h3.c.onUiResult(h3.ui(q))
        check("hasil UI terlambat setelah timeout diabaikan", h3.s.completed == 0 && h3.s.state == AutoRunState.FAILED)
    }

    // 13. Stop aman di setiap tahap
    run {
        val h = H(); h.c.start(); h.c.stop()
        check("stop saat EXTRACTING", h.s.state == AutoRunState.STOPPED && h.s.stopReason == AutoStopReason.USER_STOP && h.ports.extractCancels == 1)
        h.c.onExtractionSuccess(h.text(1))
        check("ekstraksi susulan setelah stop diabaikan", h.ports.sent.isEmpty())
        h.c.stop()
        check("stop berulang aman", h.ports.finished == 1)

        val h2 = H(); h2.c.start(); h2.c.onExtractionSuccess(h2.text(1)); val q2 = h2.ports.sent[0]; h2.c.stop()
        check("stop saat WAITING_AI: cancel AI", h2.s.state == AutoRunState.STOPPED && h2.ports.aiCancels == 1)
        h2.c.onAiResult(h2.ai(q2))
        check("respons AI susulan setelah stop diabaikan", h2.ports.uiStarts == 0 && h2.s.state == AutoRunState.STOPPED)

        val h3 = H(); h3.c.start(); h3.c.onExtractionSuccess(h3.text(1)); val q3 = h3.ports.sent[0]; h3.c.onAiResult(h3.ai(q3))
        check("activeId = id soal sebelum stop", h3.ports.activeId?.invoke() == q3.questionId)
        h3.c.stop()
        check("stop saat INTERACTING: STOPPING + cancel UI", h3.s.state == AutoRunState.STOPPING && h3.ports.uiCancels == 1 && h3.c.isActive)
        check("activeId null setelah stop (Stage 16 berhenti)", h3.ports.activeId?.invoke() == null)
        check("start saat STOPPING ditolak", !h3.c.start())
        h3.c.onUiResult(h3.ui(q3, UiInteractionStatus.FAILED, UiReason.CANCELLED, sel = false, nav = false, next = false))
        check("hasil Stage 16 setelah stop -> STOPPED (+ klik di detail)", h3.s.state == AutoRunState.STOPPED &&
            h3.s.detail == "clicks=2" && h3.s.completed == 0 && !h3.c.isActive)

        val h4 = H(); h4.c.start(); h4.fullQuestion(1)
        check("jeda antar soal terjadwal? (sudah dieksekusi di fullQuestion)", h4.ports.extractStarts == 2)
        val h5 = H(); h5.c.start(); h5.c.onExtractionSuccess(h5.text(1)); val q5 = h5.ports.sent[0]; h5.c.onAiResult(h5.ai(q5)); h5.c.onUiResult(h5.ui(q5))
        check("BETWEEN_QUESTIONS", h5.s.phase == AutoPhase.BETWEEN_QUESTIONS && h5.poster.scheduled.isNotEmpty())
        h5.c.stop()
        h5.poster.fire(h5.cfg.interQuestionDelayMs)
        check("stop di antara soal membatalkan soal berikutnya", h5.s.state == AutoRunState.STOPPED && h5.ports.extractStarts == 1 && h5.s.completed == 1)
    }

    // 14. Hasil sukses yang tiba saat STOPPING tetap dihitung jujur
    run {
        val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1)); val q = h.ports.sent[0]; h.c.onAiResult(h.ai(q)); h.c.stop()
        h.c.onUiResult(h.ui(q))
        check("COMPLETED saat STOPPING: dihitung, lalu STOPPED", h.s.completed == 1 && h.s.state == AutoRunState.STOPPED)
    }

    // 15. Kegagalan pengiriman
    run {
        for ((o, why) in listOf(
            AutoSendOutcome.NO_INTERNET to AutoStopReason.NO_INTERNET,
            AutoSendOutcome.BROWSER_UNAVAILABLE to AutoStopReason.BROWSER_UNAVAILABLE,
            AutoSendOutcome.FAILED to AutoStopReason.AI_FAILED
        )) {
            val h = H(); h.ports.sendOutcome = o; h.c.start(); h.c.onExtractionSuccess(h.text(1))
            check("kirim $o -> FAILED $why", h.s.state == AutoRunState.FAILED && h.s.stopReason == why && h.s.aiSync == AutoStep.FAILED)
        }
        val h = H(); h.ports.uiStartOk = false; h.c.start(); h.c.onExtractionSuccess(h.text(1)); h.c.onAiResult(h.ai(h.ports.sent[0]))
        check("UI sibuk -> FAILED INTERNAL_ERROR", h.s.state == AutoRunState.FAILED && h.s.stopReason == AutoStopReason.INTERNAL_ERROR)
    }

    // 16. Blocker muncul di tengah batch (mis. izin Accessibility dicabut)
    run {
        val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1)); val q = h.ports.sent[0]; h.c.onAiResult(h.ai(q)); h.c.onUiResult(h.ui(q))
        h.ports.blocker = AutoStopReason.NOT_READY_ACCESSIBILITY
        h.poster.fire(h.cfg.interQuestionDelayMs)
        check("blocker di soal ke-2: FAILED, counter tetap 1", h.s.state == AutoRunState.FAILED && h.s.completed == 1 && h.ports.extractStarts == 1)
    }

    // 17. Snapshot selalu konsisten dengan state controller + release
    run {
        val h = H(); h.c.start(); h.c.onExtractionSuccess(h.text(1))
        check("snapshot terakhir = state sekarang", h.snaps.last() == h.s)
        val n = h.snaps.size
        h.c.release()
        h.c.stop(); h.c.onAiResult(h.ai(h.ports.sent[0]))
        check("setelah release: tidak ada publikasi/aksi", h.snaps.size == n && h.ports.uiStarts == 0 && h.poster.scheduled.isEmpty())
    }

    // 18. Sidik jari pertanyaan
    run {
        val a = QuestionParser.parse("Apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung")
        val b = QuestionParser.parse("apa  ibu kota indonesia?\nA. JAKARTA\nB. bandung")
        val c = QuestionParser.parse("Apa ibu kota Jepang?\nA. Tokyo\nB. Osaka")
        check("fingerprint normalisasi spasi/huruf besar", AutomaticAnswerController.fingerprint(a) == AutomaticAnswerController.fingerprint(b))
        check("fingerprint beda soal", AutomaticAnswerController.fingerprint(a) != AutomaticAnswerController.fingerprint(c))
    }

    println("Stage 17 tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}
