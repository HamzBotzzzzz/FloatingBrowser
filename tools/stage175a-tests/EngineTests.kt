package com.ilham.floatingbrowser

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tes JVM Stage 17.5A (tanpa Android). AutomaticAnswerEngine SUNGGUHAN menjalankan modul Stage 12-16 sungguhan
 * (QuestionParser, AnswerMatcher, UiActionController, NavigationDetectionController, controller Stage 17); hanya hal yang
 * terikat Android (host) dan sinkronisasi AI (WebView) yang palsu. Yang diuji: kepemilikan orkestrasi oleh engine, lifecycle,
 * urutan Stage 12 (begin -> buka AI Mode -> onSent), batch config, error, stop, release, jalur manual, antarmuka ekstraksi,
 * dan format prompt Pointer Hybrid (Stage 9.2).
 */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private class FakePoster : NavigationMainPoster {
    val scheduled = CopyOnWriteArrayList<Pair<Runnable, Long>>()
    override fun post(r: Runnable) { r.run() }
    override fun postDelayed(r: Runnable, delayMs: Long) { scheduled.add(r to delayMs) }
    override fun remove(r: Runnable) { scheduled.removeAll { it.first === r } }
    fun fire(ms: Long) {
        val due = scheduled.filter { it.second == ms }
        scheduled.removeAll(due)
        due.forEach { it.first.run() }
    }
}

private class FakeAiSync(val listener: AiSyncListener, val calls: MutableList<String>) : AiSyncPort {
    var active = false
    var lastPayload: QuestionPayload? = null
    var lastPrompt: String? = null
    var navErrors = 0
    var released = false
    override val isActive: Boolean get() = active
    override fun begin(payload: QuestionPayload, prompt: String) { calls.add("ai.begin"); active = true; lastPayload = payload; lastPrompt = prompt }
    override fun onSent() { calls.add("ai.onSent") }
    override fun cancel() { calls.add("ai.cancel"); active = false }
    override fun onNavigationError(message: String) { navErrors++ }
    override fun release() { released = true; active = false }
}

private class FakeHost : AutomaticAnswerHost {
    val poster = FakePoster()
    override val main: NavigationMainPoster get() = poster
    val calls = CopyOnWriteArrayList<String>()
    var a11y = true
    var otherBusy = false
    var internet = true
    var extractOk = true
    var openOutcome = AutoSendOutcome.SENT
    var screen = Pair(1080, 2400)
    val uiReads = CopyOnWriteArrayList<Pair<Int, Int>>()
    val navReads = CopyOnWriteArrayList<Pair<Int, Int>>()
    val navNotices = CopyOnWriteArrayList<Pair<NavigationDetectionStatus, Boolean>>()
    val manualUiResults = CopyOnWriteArrayList<UiInteractionStatus>()
    var openedPrompt: String? = null

    override fun accessibilityReady() = a11y
    override fun otherFeatureBusy() = otherBusy
    override fun hasInternet() = internet
    override fun screenSize() = screen
    override fun prepareForExtraction() { calls.add("host.prepareForExtraction") }
    override fun startExtraction(): Boolean { calls.add("host.startExtraction"); return extractOk }
    override fun cancelExtraction() { calls.add("host.cancelExtraction") }
    override fun openAiMode(prompt: String): AutoSendOutcome { calls.add("host.openAiMode"); openedPrompt = prompt; return openOutcome }
    override fun prepareForInteraction() { calls.add("host.prepareForInteraction") }
    override fun onFinished() { calls.add("host.onFinished") }
    override fun readUiScreen(w: Int, h: Int): UiScreenRead { uiReads.add(w to h); return UiScreenRead.Unavailable(permissionRevoked = false) }
    override fun clickUiTarget(target: ClickTarget, w: Int, h: Int) = ClickOutcome.SERVICE_UNAVAILABLE
    override fun readNavigation(w: Int, h: Int): NavigationRead { navReads.add(w to h); return NavigationRead.Unavailable }
    override fun runNavigationOcr(session: NavigationDetectionController.Session, w: Int, h: Int, done: (NavigationRead) -> Unit) {
        done(NavigationRead.Unavailable)
    }
    override fun onNavigationNotice(result: NavigationDetectionResult, manual: Boolean) { navNotices.add(result.detectionStatus to manual) }
    override fun onManualUiResult(result: UiInteractionResult) { manualUiResults.add(result.status) }
    override fun log(message: String) {}
}

private class E(configure: FakeHost.() -> Unit = {}) {
    val host = FakeHost().apply(configure)
    val snaps = CopyOnWriteArrayList<AutoAnswerSnapshot>()
    lateinit var ai: FakeAiSync
    val aiCalls = host.calls // urutan gabungan host + ai
    val engine = AutomaticAnswerEngine(host, { l -> FakeAiSync(l, aiCalls).also { ai = it } }) { snaps.add(it) }
    val s get() = engine.snapshot()
    fun text(n: Int) = "Soal nomor $n: manakah jawaban yang benar untuk kasus $n?\nA. Alpha $n\nB. Bravo $n\nC. Charlie $n\nD. Delta $n"
    fun aiOk(questionId: String, body: String = "Jawaban: B") =
        AiResponseResult(questionId, body, AiProcessStatus.SUCCESS, null, 0L)
    fun aiFail(questionId: String, f: AiFailure) =
        AiResponseResult(questionId, "", AiProcessStatus.FAILED, f, 0L)
}

private fun waitUntil(ms: Long = 5000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
    return cond()
}

fun main() {
    // 1. Lifecycle: start / start ganda / stop / stop ganda
    run {
        val e = E()
        check("awal IDLE, tidak aktif, host tidak disentuh", e.s.state == AutoRunState.IDLE && !e.engine.isActive && e.host.calls.isEmpty())
        check("start -> true, aktif, EXTRACTING", e.engine.start() && e.engine.isActive && e.s.phase == AutoPhase.EXTRACTING)
        check("start memanggil host: prepare lalu startExtraction", e.host.calls.take(2) == listOf("host.prepareForExtraction", "host.startExtraction"), { "${e.host.calls}" })
        check("start ganda ditolak, ekstraksi tidak ganda", !e.engine.start() && e.host.calls.count { it == "host.startExtraction" } == 1)
        e.engine.stop()
        check("stop -> STOPPED/USER_STOP, tidak aktif", e.s.state == AutoRunState.STOPPED && e.s.stopReason == AutoStopReason.USER_STOP && !e.engine.isActive)
        check("stop membatalkan ekstraksi + AI dan memanggil onFinished sekali",
            e.host.calls.contains("host.cancelExtraction") && e.host.calls.contains("ai.cancel") && e.host.calls.count { it == "host.onFinished" } == 1, { "${e.host.calls}" })
        e.engine.stop()
        check("stop kedua aman (tanpa onFinished ganda)", e.host.calls.count { it == "host.onFinished" } == 1)
        check("UI menerima snapshot dari state engine", e.snaps.isNotEmpty() && e.snaps.last().state == AutoRunState.STOPPED)
    }

    // 2. Batch configuration diteruskan ke engine
    run {
        val e = E()
        check("batchOptions = 5/10/15/30", e.engine.batchOptions == listOf(5, 10, 15, 30))
        check("limit 15 diteruskan ke state engine", e.engine.setLimit(15) && e.s.limit == 15 && e.snaps.last().limit == 15)
        check("limit tidak valid ditolak", !e.engine.setLimit(8) && e.s.limit == 15)
        e.engine.start()
        check("limit terkunci saat berjalan", !e.engine.setLimit(5) && e.s.limit == 15)
    }

    // 3. Pemblokir start (engine yang memutuskan, host hanya melapor fakta)
    run {
        val e = E { a11y = false }
        check("Accessibility belum siap -> FAILED NOT_READY_ACCESSIBILITY", !e.engine.start() && e.s.stopReason == AutoStopReason.NOT_READY_ACCESSIBILITY && !e.host.calls.contains("host.startExtraction"))
        val e2 = E { otherBusy = true }
        check("fitur lain (Pointer) sibuk -> BUSY_OTHER_FEATURE", !e2.engine.start() && e2.s.stopReason == AutoStopReason.BUSY_OTHER_FEATURE)
        val e3 = E { extractOk = false }
        check("ekstraksi tidak bisa mulai -> BUSY_OTHER_FEATURE", !e3.engine.start() && e3.s.stopReason == AutoStopReason.BUSY_OTHER_FEATURE)
    }

    // 4. Ekstraksi -> Parser (13) -> Stage 12 (begin, buka AI Mode, onSent) dengan urutan yang benar
    run {
        val e = E(); e.engine.start()
        val raw = e.text(1)
        e.engine.onExtraction(AutoExtractionResult.Success(raw))
        val parsed = QuestionParser.parse(raw)
        check("parser Stage 13 dijalankan engine: deteksi DONE, menunggu AI", e.s.detection == AutoStep.DONE && e.s.phase == AutoPhase.WAITING_AI && e.s.aiSync == AutoStep.ACTIVE)
        val order = e.host.calls.filter { it.startsWith("ai.") || it == "host.openAiMode" }
        check("urutan Stage 12: begin -> openAiMode -> onSent", order == listOf("ai.begin", "host.openAiMode", "ai.onSent"), { "$order" })
        check("payload memuat soal + opsi hasil parser", e.ai.lastPayload?.options?.size == 4 && e.ai.lastPayload?.rawText == parsed.rawText)
        // Stage 17.7: Automatic Answer memakai prompt kontraknya sendiri (bukan prompt Pointer Stage 9.2).
        check("prompt ke AI Mode = prompt Automatic Answer Stage 17.7", e.host.openedPrompt == AutoAnswerPrompt.build(parsed).prompt && e.ai.lastPrompt == e.host.openedPrompt)
        check("AI sync engine aktif", e.ai.isActive)
    }

    // 5. Kegagalan pengiriman
    run {
        val e = E { internet = false }; e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        check("tanpa internet -> NO_INTERNET, AI Mode tidak dibuka, Stage 12 tidak dimulai",
            e.s.stopReason == AutoStopReason.NO_INTERNET && !e.host.calls.contains("host.openAiMode") && !e.host.calls.contains("ai.begin"))
        val e2 = E { openOutcome = AutoSendOutcome.FAILED }; e2.engine.start()
        e2.engine.onExtraction(AutoExtractionResult.Success(e2.text(1)))
        check("buka AI Mode gagal -> AI_FAILED, Stage 12 dibatalkan (bukan onSent)",
            e2.s.state == AutoRunState.FAILED && e2.s.stopReason == AutoStopReason.AI_FAILED && e2.host.calls.contains("ai.cancel") && !e2.host.calls.contains("ai.onSent"), { "${e2.host.calls}" })
        val e3 = E { openOutcome = AutoSendOutcome.BROWSER_UNAVAILABLE }; e3.engine.start()
        e3.engine.onExtraction(AutoExtractionResult.Success(e3.text(1)))
        check("browser tidak tersedia -> BROWSER_UNAVAILABLE", e3.s.stopReason == AutoStopReason.BROWSER_UNAVAILABLE)
    }

    // 6. Parse bermasalah tidak pernah dikirim ke AI
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success("hanya satu kalimat tanpa opsi"))
        // INVALID -> dicoba ekstraksi ulang sekali
        check("parse INVALID dicoba ulang sekali, tidak dikirim ke AI", e.s.phase == AutoPhase.EXTRACTING && !e.host.calls.contains("ai.begin") && e.host.calls.count { it == "host.startExtraction" } == 2)
        e.engine.onExtraction(AutoExtractionResult.Success("masih tanpa opsi"))
        check("parse INVALID lagi -> FAILED PARSE_INVALID", e.s.state == AutoRunState.FAILED && e.s.stopReason == AutoStopReason.PARSE_INVALID && !e.host.calls.contains("ai.begin"))
    }

    // 7. Respons AI (lewat listener Stage 12 milik engine) -> Match (15) -> Stage 16 (+14) melalui engine, modul nyata
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        val q = e.ai.lastPayload!!
        e.ai.listener.onResult(e.aiOk(q.id))
        check("pencocokan Stage 15 oleh engine: MATCHED, lanjut ke interaksi", e.s.matching == AutoStep.DONE && e.host.calls.contains("host.prepareForInteraction"))
        check("keputusan pencocokan tersimpan di store engine", e.engine.latestAnswerDecision()?.match?.matchedOptionLabel == "B")
        // Stage 16 nyata berjalan di thread latar dengan pembaca palsu (layar tidak tersedia) -> hasil kembali ke engine
        check("Stage 16 nyata menghubungi host dengan ukuran layar dari host", waitUntil { e.host.uiReads.isNotEmpty() } && e.host.uiReads[0] == (1080 to 2400))
        check("hasil Stage 16 kembali ke engine: batch berhenti dengan alasan UI, counter 0, tidak aktif",
            waitUntil { !e.engine.isActive } && e.s.completed == 0 && e.s.stopReason.isProblem &&
                (e.s.stopReason == AutoStopReason.UI_FAILED || e.s.stopReason == AutoStopReason.UI_NEEDS_REVIEW || e.s.stopReason == AutoStopReason.UI_TIMEOUT),
            { "state=${e.s.state} reason=${e.s.stopReason} detail=${e.s.detail}" })
        check("onFinished dipanggil tepat sekali", waitUntil { e.host.calls.count { it == "host.onFinished" } == 1 })
    }

    // 8. Respons AI basi / ganda / gagal
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        val q = e.ai.lastPayload!!
        e.ai.listener.onResult(e.aiOk("id-lain"))
        check("respons milik soal lain diabaikan", e.s.phase == AutoPhase.WAITING_AI && e.s.matching == AutoStep.PENDING)
        e.ai.listener.onResult(e.aiFail(q.id, AiFailure.INVALID_RESPONSE))
        check("kegagalan AI non-sementara -> FAILED AI_FAILED", e.s.state == AutoRunState.FAILED && e.s.stopReason == AutoStopReason.AI_FAILED)
        e.ai.listener.onResult(e.aiOk(q.id))
        check("respons susulan setelah selesai diabaikan", e.s.state == AutoRunState.FAILED && e.s.matching != AutoStep.DONE)
        val e2 = E(); e2.engine.start()
        e2.engine.onExtraction(AutoExtractionResult.Success(e2.text(1)))
        val q2 = e2.ai.lastPayload!!
        e2.ai.listener.onResult(e2.aiFail(q2.id, AiFailure.RESPONSE_TIMEOUT))
        check("kegagalan AI sementara dicoba ulang sekali (Stage 12 dimulai lagi via engine)",
            e2.s.phase == AutoPhase.WAITING_AI && e2.host.calls.count { it == "ai.begin" } == 2 && e2.host.calls.count { it == "host.openAiMode" } == 2)
    }

    // 9. Jawaban tidak cocok -> berhenti, tidak ada klik
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        val q = e.ai.lastPayload!!
        e.ai.listener.onResult(e.aiOk(q.id, "Saya tidak yakin."))
        check("tidak ada kecocokan -> NEEDS_REVIEW dan Stage 16 tidak dijalankan",
            e.s.state == AutoRunState.NEEDS_REVIEW && !e.host.calls.contains("host.prepareForInteraction") && e.host.uiReads.isEmpty(), { "${e.s.state} ${e.s.stopReason}" })
    }

    // 10. Kegagalan ekstraksi (antarmuka ekstraksi) -> alasan yang tepat
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Failure(AutoExtractFailure.A11Y_UNAVAILABLE))
        check("A11Y_UNAVAILABLE tidak dicoba ulang -> NOT_READY_ACCESSIBILITY", e.s.state == AutoRunState.FAILED && e.s.stopReason == AutoStopReason.NOT_READY_ACCESSIBILITY && e.host.calls.count { it == "host.startExtraction" } == 1)
        val e2 = E(); e2.engine.start()
        e2.engine.onExtraction(AutoExtractionResult.Failure(AutoExtractFailure.NOTHING_READABLE))
        check("NOTHING_READABLE dicoba ulang sekali", e2.s.phase == AutoPhase.EXTRACTING && e2.host.calls.count { it == "host.startExtraction" } == 2)
        val e3 = E()
        e3.engine.onExtraction(AutoExtractionResult.Success(e3.text(1)))
        check("hasil ekstraksi saat tidak aktif diabaikan (tidak menyentuh AI/host)", e3.host.calls.isEmpty() && e3.s.state == AutoRunState.IDLE)
    }

    // 11. Stop di tengah fase menunggu AI
    run {
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        e.engine.stop()
        check("stop saat WAITING_AI: STOPPED, AI sync dibatalkan, tidak aktif", e.s.state == AutoRunState.STOPPED && !e.ai.isActive && !e.engine.isActive)
        e.ai.listener.onResult(e.aiOk(e.ai.lastPayload!!.id))
        check("respons AI setelah stop diabaikan", e.s.state == AutoRunState.STOPPED && e.s.matching == AutoStep.PENDING)
    }

    // 12. Jalur manual Stage 14/16 dimiliki engine
    run {
        val e = E()
        check("siklus UI manual tanpa jawaban -> NO_ANSWER", e.engine.runManualUiCycle(true) == ManualUiOutcome.NO_ANSWER)
        e.engine.detectNavigationManual()
        check("deteksi navigasi manual: membaca layar via host (ukuran dari host) lalu melapor manual=true",
            waitUntil { e.host.navNotices.isNotEmpty() } && e.host.navNotices[0].second && e.host.navReads.isNotEmpty() && e.host.navReads[0] == (1080 to 2400), { "${e.host.navNotices}" })
        e.engine.start()
        check("siklus UI manual ditolak saat batch aktif", e.engine.runManualUiCycle(true) == ManualUiOutcome.BATCH_ACTIVE)
        e.engine.cancelManualUiCycle()
    }

    // 13. Forward galat WebView + release
    run {
        val e = E(); e.engine.start()
        e.engine.onBrowserNavigationError("net::ERR")
        check("galat halaman utama diteruskan ke sinkronisasi AI milik engine", e.ai.navErrors == 1)
        e.engine.release()
        check("release: batch berhenti, AI sync dilepas, tidak aktif", e.ai.released && !e.engine.isActive)
        val before = e.host.calls.size
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(1)))
        e.engine.onBrowserNavigationError("x")
        e.ai.listener.onResult(e.aiOk("x"))
        check("setelah release semua input diabaikan", e.host.calls.size == before && e.ai.navErrors == 1)
        e.engine.release() // aman dipanggil dua kali
        check("release ganda aman", true)
    }

    // 14. Antarmuka ekstraksi: teks diteruskan apa adanya (tidak dimodifikasi untuk kebutuhan parser)
    run {
        val raw = "  Soal?  \n\nA.  satu \nB.  dua\n"
        val r = AutoExtractionResult.Success(raw)
        check("AutoExtractionResult.Success membawa teks identik", r.text === raw && r.text == raw)
        val e = E(); e.engine.start()
        e.engine.onExtraction(AutoExtractionResult.Success(e.text(3)))
        check("engine mem-parse teks mentah itu sendiri (adaptasi di sisi Automatic Answer)", e.ai.lastPayload?.rawText?.contains("Soal nomor 3") == true)
    }

    // 15. Pointer Hybrid (Stage 9.2): format prompt teks terpadu. Tidak ada parsing: soal + opsi tetap satu kesatuan.
    run {
        val unified = "Soal nomor 7: apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan"
        val b = AiModePrompt.build(unified)
        check("prompt Pointer persis format Stage 9.2",
            b.prompt == "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\n$unified" && !b.truncated)
        check("soal + pertanyaan + SEMUA opsi utuh dan berurutan dalam satu prompt",
            b.prompt.contains("apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan"))
        val long = "x".repeat(1600)
        val bl = AiModePrompt.build(long)
        check("teks > 1500 dipotong seperti Stage 9.2 dan ditandai", bl.truncated && bl.prompt == AiModePrompt.PREFIX + "x".repeat(1500))
        val exact = AiModePrompt.build("y".repeat(1500))
        check("tepat 1500 tidak dipotong", !exact.truncated)
        check("teks tanpa opsi (esai) tetap dikirim apa adanya oleh Pointer (tidak ada gerbang parser)", !AiModePrompt.build("Jelaskan fotosintesis.").truncated)
    }

    // 16. Engine tidak menyentuh siapa pun bila tidak dijalankan (Pointer independen dari engine)
    run {
        val e = E()
        e.engine.stop(); e.engine.setLimit(10); e.engine.cancelManualUiCycle()
        check("membuat/mengoperasikan engine yang idle tidak memanggil host sama sekali", e.host.calls.isEmpty() && e.host.uiReads.isEmpty() && e.host.navReads.isEmpty())
    }

    println("\nStage 17.5A tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
    System.exit(0)
}
