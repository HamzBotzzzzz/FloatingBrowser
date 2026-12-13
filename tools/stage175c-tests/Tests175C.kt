package com.ilham.floatingbrowser

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stage 17.5C: tes integrasi end-to-end (JVM, tanpa Android). AutomaticAnswerEngine SUNGGUHAN + QuestionParser (17.5B),
 * AnswerMatcher, NavigationDetector, UiActionController sungguhan. Yang palsu: aplikasi ujian (Sim), ekstraksi (teks layar Sim),
 * dan sinkronisasi AI (jawaban ditentukan tes). Menguji alur penuh:
 *   Extraction -> Parser -> AI -> Matching -> Navigation -> UI Interaction -> Verification -> soal berikutnya
 */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private class Poster : NavigationMainPoster {
    val scheduled = CopyOnWriteArrayList<Pair<Runnable, Long>>()
    override fun post(r: Runnable) { r.run() }
    override fun postDelayed(r: Runnable, delayMs: Long) { scheduled.add(r to delayMs) }
    override fun remove(r: Runnable) { scheduled.removeAll { it.first === r } }
    fun fire(ms: Long) { val d = scheduled.filter { it.second == ms }; scheduled.removeAll(d); d.forEach { it.first.run() } }
}

/** Aplikasi ujian simulasi: 10 soal, 4 opsi berlabel, noise timer/progres, tombol Next (atau Finish di soal terakhir). */
private class ExamApp(val totalPages: Int = 10) {
    var page = 1
    var selected = -1
    var optionClicks = 0
    var navClicks = 0
    var navClickIgnored = false
    var preselectOnNewPage = -1
    var onRead: (() -> Unit)? = null
    val chosenByPage = HashMap<Int, Int>()
    fun question() = "Soal tentang topik $page: manakah pernyataan yang paling tepat mengenai kasus $page?"
    fun options() = listOf("Alpha $page", "Bravo $page", "Charlie $page", "Delta $page")
    fun label(i: Int) = "${'A' + i}. ${options()[i]}"
    fun navLabel() = if (page >= totalPages) "Finish" else "Next"
    fun nodes(): List<UiNode> {
        val out = ArrayList<UiNode>()
        options().indices.forEach { i ->
            out.add(UiNode(label(i), NavBounds(50, 500 + i * 150, 1000, 620 + i * 150), true, true, true, true, selected == i, "android.widget.RadioButton"))
        }
        out.add(UiNode(navLabel(), NavBounds(650, 1800, 1000, 1920), true, true, true, false, false, "android.widget.Button"))
        return out
    }
    fun texts(): List<String> =
        listOf("Sisa waktu 12:34", "Soal $page dari $totalPages", question()) + options().indices.map { label(it) } + listOf(navLabel())
    fun extractionText() = texts().joinToString("\n")
    fun reader() = UiScreenReader {
        onRead?.invoke()
        UiScreenRead.Snapshot(UiScreenSnapshot(nodes(), texts(), 1080, 2400, System.currentTimeMillis()))
    }
    fun click(t: ClickTarget): ClickOutcome {
        val hit = nodes().firstOrNull { it.text == t.text && it.bounds!!.iou(t.bounds) >= 0.9 } ?: return ClickOutcome.NODE_NOT_FOUND
        val idx = options().indices.firstOrNull { label(it) == hit.text }
        if (idx != null) { optionClicks++; selected = idx; chosenByPage[page] = idx; return ClickOutcome.CLICKED }
        navClicks++
        if (!navClickIgnored && page < totalPages) { page++; selected = preselectOnNewPage }
        return ClickOutcome.CLICKED
    }
}

private class FakeAi(val listener: AiSyncListener, val log: MutableList<String>) : AiSyncPort {
    var active = false
    var payload: QuestionPayload? = null
    override val isActive get() = active
    override fun begin(payload: QuestionPayload, prompt: String) { log.add("ai.begin"); active = true; this.payload = payload }
    override fun onSent() { log.add("ai.onSent") }
    override fun cancel() { log.add("ai.cancel"); active = false }
    override fun onNavigationError(message: String) {}
    override fun release() { active = false }
}

private class Host(val app: ExamApp) : AutomaticAnswerHost {
    val poster = Poster()
    override val main: NavigationMainPoster get() = poster
    val log = CopyOnWriteArrayList<String>()
    var extractions = 0
    var openedPrompts = CopyOnWriteArrayList<String>()
    override fun accessibilityReady() = true
    override fun otherFeatureBusy() = false
    override fun hasInternet() = true
    override fun screenSize() = Pair(1080, 2400)
    override fun prepareForExtraction() {}
    override fun startExtraction(): Boolean { extractions++; log.add("extract"); return true }
    override fun cancelExtraction() { log.add("extract.cancel") }
    override fun openAiMode(prompt: String): AutoSendOutcome { openedPrompts.add(prompt); return AutoSendOutcome.SENT }
    override fun prepareForInteraction() {}
    override fun onFinished() { log.add("finished") }
    override fun readUiScreen(w: Int, h: Int) = app.reader().read()
    override fun clickUiTarget(target: ClickTarget, w: Int, h: Int) = app.click(target)
    override fun readNavigation(w: Int, h: Int): NavigationRead = NavigationRead.Unavailable
    override fun runNavigationOcr(session: NavigationDetectionController.Session, w: Int, h: Int, done: (NavigationRead) -> Unit) { done(NavigationRead.Unavailable) }
    override fun onNavigationNotice(result: NavigationDetectionResult, manual: Boolean) {}
    override fun onManualUiResult(result: UiInteractionResult) {}
    override fun log(message: String) {}
}

private class Rig(val app: ExamApp = ExamApp()) {
    val host = Host(app)
    lateinit var ai: FakeAi
    val engine = AutomaticAnswerEngine(host, { l -> FakeAi(l, host.log).also { ai = it } }) { }
    val s get() = engine.snapshot()
    /** Letter AI yang akan menjawab untuk halaman tertentu. */
    var answerFor: (Int) -> String = { p -> "Jawaban: ${"ABCD"[p % 4]}" }
    var aiMode: (ExamApp, QuestionPayload) -> AiResponseResult? = { a, q ->
        AiResponseResult(q.id, answerFor(a.page), AiProcessStatus.SUCCESS, null, 0L)
    }
    var stopWhen: ((AutoAnswerSnapshot) -> Boolean)? = null

    /** Menggerakkan engine seperti service: ekstraksi, respons AI, jeda antar soal. Mengembalikan saat batch tidak aktif. */
    fun drive(timeoutMs: Long = 60_000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        var lastExtractionHandled = 0
        var aiHandled: String? = null
        while (System.currentTimeMillis() < end) {
            if (!engine.isActive) return true
            val snap = s
            when (snap.phase) {
                AutoPhase.EXTRACTING -> if (host.extractions > lastExtractionHandled) {
                    lastExtractionHandled = host.extractions
                    engine.onExtraction(AutoExtractionResult.Success(app.extractionText()))
                }
                AutoPhase.WAITING_AI -> {
                    val q = ai.payload
                    if (q != null && ai.active && aiHandled != q.id) {
                        aiHandled = q.id
                        val r = aiMode(app, q)
                        if (r != null) { ai.active = false; ai.listener.onResult(r) } // provider asli: run=null sebelum onResult
                    }
                }
                AutoPhase.BETWEEN_QUESTIONS -> host.poster.fire(800L)
                else -> Unit
            }
            if (stopWhen?.invoke(snap) == true) { stopWhen = null; engine.stop() }
            Thread.sleep(5)
        }
        return !engine.isActive
    }
}

fun main() {
    // 1. Batch penuh lewat seluruh alur: limit 5 -> tepat 5 soal, tiap klik = jawaban AI untuk halaman itu
    run {
        val r = Rig()
        check("limit 5 diterima", r.engine.setLimit(5))
        check("start", r.engine.start())
        val done = r.drive()
        check("batch selesai", done, { "${r.s}" })
        check("COMPLETED / LIMIT_REACHED, completed == 5", r.s.state == AutoRunState.COMPLETED && r.s.stopReason == AutoStopReason.LIMIT_REACHED && r.s.completed == 5,
            { "state=${r.s.state} reason=${r.s.stopReason} completed=${r.s.completed} detail=${r.s.detail}" })
        check("5 klik opsi + 5 klik Next (tepat satu per langkah)", r.app.optionClicks == 5 && r.app.navClicks == 5, { "opt=${r.app.optionClicks} nav=${r.app.navClicks}" })
        check("halaman maju ke 6", r.app.page == 6)
        check("opsi terpilih tiap halaman = jawaban AI halaman itu",
            (1..5).all { p -> r.app.chosenByPage[p] == p % 4 }, { "${r.app.chosenByPage}" })
        check("soal 6 tidak pernah dijawab", r.app.chosenByPage[6] == null)
        check("ekstraksi 5 kali (soal ke-6 tidak diekstrak)", r.host.extractions == 5, { "${r.host.extractions}" })
        check("prompt AI memakai teks terpadu tanpa noise timer yang memisahkan opsi (format Stage 9.2)",
            r.host.openedPrompts.size == 5 && r.host.openedPrompts.all { it.startsWith(AiModePrompt.PREFIX) && it.contains("A. Alpha") && it.contains("D. Delta") }, { "${r.host.openedPrompts.firstOrNull()}" })
        check("onFinished tepat sekali", r.host.log.count { it == "finished" } == 1)
        check("tidak ada pekerjaan lanjutan setelah selesai", run { Thread.sleep(300); r.host.extractions == 5 && r.host.poster.scheduled.isEmpty() })
    }

    // 2. Soal lama tidak dipakai untuk soal baru: jawaban AI basi (id soal lama) diabaikan
    run {
        val r = Rig(); r.engine.setLimit(5); r.engine.start()
        var first = true
        r.aiMode = { a, q ->
            if (first) { first = false; AiResponseResult("id-soal-lama", "Jawaban: A", AiProcessStatus.SUCCESS, null, 0L) } else null
        }
        // jalankan manual hingga WAITING_AI
        val end = System.currentTimeMillis() + 5000
        var fed = false
        while (System.currentTimeMillis() < end && r.s.phase != AutoPhase.WAITING_AI) {
            if (r.s.phase == AutoPhase.EXTRACTING && !fed) { fed = true; r.engine.onExtraction(AutoExtractionResult.Success(r.app.extractionText())) }
            Thread.sleep(5)
        }
        check("menunggu AI", r.s.phase == AutoPhase.WAITING_AI)
        r.ai.listener.onResult(AiResponseResult("id-soal-lama", "Jawaban: A", AiProcessStatus.SUCCESS, null, 0L))
        check("hasil milik soal lain diabaikan: tidak ada klik, masih menunggu", r.app.optionClicks == 0 && r.s.phase == AutoPhase.WAITING_AI && r.engine.isActive)
        r.engine.stop()
        check("stop setelah itu bersih", r.s.state == AutoRunState.STOPPED && !r.engine.isActive)
        r.ai.listener.onResult(AiResponseResult(r.ai.payload!!.id, "Jawaban: B", AiProcessStatus.SUCCESS, null, 0L))
        check("hasil AI datang SETELAH Stop tidak menimbulkan klik / tahap baru", r.app.optionClicks == 0 && r.s.state == AutoRunState.STOPPED && r.host.extractions == 1)
    }

    // 3. Stop saat menunggu AI
    run {
        val r = Rig(); r.engine.start()
        r.stopWhen = { it.phase == AutoPhase.WAITING_AI }
        r.aiMode = { _, _ -> null }
        check("drive selesai", r.drive(10_000))
        check("STOPPED/USER_STOP tanpa klik", r.s.state == AutoRunState.STOPPED && r.s.stopReason == AutoStopReason.USER_STOP && r.app.optionClicks == 0 && r.app.navClicks == 0, { "${r.s}" })
        check("AI dibatalkan", r.host.log.contains("ai.cancel"))
    }

    // 4. Stop saat interaksi UI berlangsung: tidak ada klik Next setelah Stop, batch tidak lanjut
    run {
        val r = Rig(); r.engine.setLimit(10); r.engine.start()
        var stopped = false
        r.app.onRead = { if (!stopped && r.app.optionClicks >= 1) { stopped = true; r.engine.stop() } }
        check("drive selesai", r.drive(30_000))
        check("STOPPED/USER_STOP", r.s.state == AutoRunState.STOPPED && r.s.stopReason == AutoStopReason.USER_STOP, { "${r.s}" })
        check("tidak ada klik Next setelah Stop", r.app.navClicks == 0, { "nav=${r.app.navClicks}" })
        check("tidak ada soal baru diekstrak setelah Stop", run { Thread.sleep(500); r.host.extractions == 1 }, { "${r.host.extractions}" })
        check("tidak ada pekerjaan terjadwal tersisa", r.host.poster.scheduled.isEmpty())
    }

    // 5. Jawaban tidak cocok / ambigu / AI gagal: berhenti aman, tanpa klik
    run {
        val r = Rig(); r.engine.start(); r.answerFor = { "Jawaban: Z" }
        r.drive(10_000)
        check("label di luar opsi -> NEEDS_REVIEW, tanpa klik", r.s.state == AutoRunState.NEEDS_REVIEW && r.app.optionClicks == 0 && r.host.extractions == 1, { "${r.s}" })
        val r2 = Rig(); r2.engine.start(); r2.answerFor = { "Jawaban: A dan B" }
        r2.drive(10_000)
        check("jawaban ganda -> berhenti, tanpa klik", !r2.engine.isActive && r2.app.optionClicks == 0 && r2.s.state != AutoRunState.COMPLETED, { "${r2.s}" })
        val r3 = Rig(); r3.engine.start()
        r3.aiMode = { _, q -> AiResponseResult(q.id, "", AiProcessStatus.FAILED, AiFailure.NAVIGATION_FAILURE, 0L) }
        r3.drive(10_000)
        check("kegagalan AI non-sementara -> FAILED, tanpa klik, tidak lanjut", r3.s.state == AutoRunState.FAILED && r3.app.optionClicks == 0 && r3.host.extractions == 1, { "${r3.s}" })
    }

    // 6. Klik Next tanpa perpindahan halaman tidak dihitung; batch berhenti
    run {
        val r = Rig(); r.app.navClickIgnored = true; r.engine.setLimit(5); r.engine.start()
        r.drive(40_000)
        check("completed 0 dan batch berhenti bermasalah", r.s.completed == 0 && r.s.state != AutoRunState.COMPLETED && !r.engine.isActive, { "${r.s}" })
        check("tidak ada klik Next berulang tak aman (<=1) dan tidak ada ekstraksi lanjutan", r.app.navClicks <= 1 && r.host.extractions == 1, { "nav=${r.app.navClicks} ext=${r.host.extractions}" })
    }

    // 7. Jawaban lama yang sudah terpilih di halaman baru tidak ditimpa diam-diam (kebijakan 17.5B)
    run {
        val r = Rig(); r.app.preselectOnNewPage = 3; r.engine.setLimit(5); r.engine.start()
        r.answerFor = { "Jawaban: A" }
        r.drive(40_000)
        check("halaman 2 sudah terpilih -> NEEDS_REVIEW sebelum klik apa pun di halaman 2", r.s.state == AutoRunState.NEEDS_REVIEW && r.app.chosenByPage[2] == null, { "${r.s} chosen=${r.app.chosenByPage}" })
    }

    // 8. Soal terakhir: Finish tidak diklik otomatis
    run {
        val app = ExamApp(totalPages = 2); val r = Rig(app); r.engine.setLimit(5); r.engine.start()
        r.drive(40_000)
        println("INFO soal-terakhir: page=${app.page} nav=${app.navClicks} opt=${app.optionClicks} ${r.s}")
        check("Finish tidak pernah diklik otomatis: hanya 1 klik Next (soal 1), halaman tetap 2", app.page == 2 && app.navClicks == 1, { "page=${app.page} nav=${app.navClicks} ${r.s}" })
        check("soal terakhir dijawab tetapi batch tidak berstatus COMPLETED penuh tanpa verifikasi navigasi", r.s.completed <= 1 && r.s.state != AutoRunState.RUNNING, { "${r.s}" })
        check("batch berhenti dan tidak aktif", !r.engine.isActive)
    }

    // 9. release() saat batch berjalan: tidak ada callback / pekerjaan lanjutan
    run {
        val r = Rig(); r.engine.start()
        r.engine.release()
        check("release -> tidak aktif", !r.engine.isActive)
        r.engine.onExtraction(AutoExtractionResult.Success(r.app.extractionText()))
        check("event setelah release diabaikan", r.host.openedPrompts.isEmpty() && r.app.optionClicks == 0)
    }

    println("\nStage 17.5C tes integrasi: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}
