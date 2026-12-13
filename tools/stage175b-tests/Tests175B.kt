package com.ilham.floatingbrowser

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Tes JVM Stage 17.5B (tanpa Android): hanya komponen yang diubah + kasus yang sebelumnya bermasalah. */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}
private fun P(raw: String) = QuestionParser.parse(raw, 1L, "q")
private fun ParsedQuestion.d() = "[$parsingStatus $issues q='$questionText' opts=${options.map { it.optionLabel + '|' + it.optionText }} scheme=$labelScheme]"

// ---------------------------------------------------------------------------------------------- Parser
private fun parserTests() {
    // 1. Jumlah opsi dinamis
    run {
        val p = P("Apa ibu kota Jepang?\nA. Osaka\nB. Kyoto\nC. Tokyo\nD. Nagoya\nE. Sapporo\nF. Kobe")
        check("6 opsi A-F VALID", p.isValid && p.options.size == 6 && p.options[5].optionText == "Kobe" && p.labelScheme == "A", p::d)
        val p3 = P("Bumi itu bulat?\nA. Benar\nB. Salah\nC. Tidak tahu")
        check("3 opsi VALID", p3.isValid && p3.options.size == 3, p3::d)
        val p2 = P("Bumi itu bulat?\nA. Benar\nB. Salah")
        check("2 opsi VALID", p2.isValid && p2.options.size == 2, p2::d)
        val p9 = P("Pilih yang genap\n" + (1..9).joinToString("\n") { "${'A' + it - 1}. nilai $it" })
        check("9 opsi A-I VALID (I tidak dianggap romawi)", p9.isValid && p9.options.size == 9 && p9.options[8].optionLabel == "I", p9::d)
    }
    // 2. Label angka / huruf kecil / romawi / kata penanda
    run {
        val d = P("Hasil 2 + 3 adalah?\n1. 4\n2. 5\n3. 6\n4. 7")
        check("label angka", d.isValid && d.options.map { it.optionText } == listOf("4", "5", "6", "7") && d.labelScheme == "1", d::d)
        val l = P("Ibu kota Jawa Barat?\na) Bandung\nb) Bogor\nc) Cirebon")
        check("label huruf kecil a)", l.isValid && l.options.size == 3 && l.labelScheme == "a", l::d)
        val r = P("Ibu kota Jawa Barat?\nI. Bandung\nII. Bogor\nIII. Cirebon\nIV. Depok")
        check("label romawi I-IV", r.isValid && r.options.size == 4 && r.labelScheme == "I", r::d)
        val w = P("Ibu kota Jawa Barat?\nOpsi A: Bandung\nOpsi B: Bogor\nOpsi C: Cirebon")
        check("kata penanda 'Opsi A:'", w.isValid && w.options.size == 3 && w.options[0].optionText == "Bandung", w::d)
    }
    // 3. Opsi tanpa label
    run {
        val u = P("Apa ibu kota Indonesia?\nJakarta\nBandung\nSurabaya\nMedan")
        check("opsi tanpa label VALID", u.isValid && u.isUnlabeled && u.options.map { it.optionText } == listOf("Jakarta", "Bandung", "Surabaya", "Medan") &&
            u.options.all { it.optionLabel.isEmpty() && it.optionId.startsWith("q:") }, u::d)
        val un = P("Apa ibu kota Indonesia?\nJakarta\nBandung\nNext\nSoal 3 dari 10")
        check("tanpa label + tombol & progres dibuang", un.isValid && un.options.size == 2, un::d)
        check("paragraf biasa BUKAN soal", !P("Ini hanya paragraf biasa\nyang tidak berisi pertanyaan\nsama sekali").isValid)
        check("hanya pertanyaan tanpa opsi -> INVALID", P("Apa ibu kota Indonesia?").parsingStatus == ParsingStatus.INVALID)
        check("pertanyaan + 1 baris -> INVALID", P("Apa ibu kota Indonesia?\nJakarta").parsingStatus == ParsingStatus.INVALID)
        val long = P("Jelaskan?\n" + "x".repeat(200) + "\n" + "y".repeat(200))
        check("baris panjang tanpa label tidak ditebak", !long.isValid, long::d)
    }
    // 4. Opsi multi-baris
    run {
        val m = P("Manakah pernyataan yang benar?\nA. Matahari terbit di timur\ndan terbenam di barat\nB. Bulan lebih besar\ndari matahari\nC. Bumi datar\nD. Air mendidih pada\n100 derajat Celsius\ndi permukaan laut")
        check("opsi multi-baris (terakhir 3 baris) VALID", m.isValid && m.options.size == 4 && m.options[3].optionText == "Air mendidih pada 100 derajat Celsius di permukaan laut" &&
            m.options[0].optionText == "Matahari terbit di timur dan terbenam di barat", m::d)
        // Semua opsi panjang (4 baris) -> opsi terakhir 5 baris wajar; sebelumnya ditolak karena batas tetap 3 baris.
        fun opt(l: Char, n: Int) = (1..n).joinToString("\n") { i -> (if (i == 1) "$l. " else "") + "baris $l$i" }
        val all = P("Pernyataan yang benar?\n" + opt('A', 4) + "\n" + opt('B', 4) + "\n" + opt('C', 4) + "\n" + opt('D', 5))
        check("semua opsi panjang: batas mengikuti opsi lain", all.isValid && all.options.size == 4, all::d)
    }
    // 5. SUSPICIOUS_TRAILING_TEXT: penyebab (teks UI) diperbaiki, bukan validasi dilonggarkan
    run {
        val raw = "Soal 3 dari 10\nWaktu tersisa 12:30\nApa ibu kota Indonesia?\nPilih salah satu jawaban\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan\n" +
            "Klik Next untuk melanjutkan\nSimpan & Lanjut\nSkor: 10"
        val p = P(raw)
        check("instruksi/timer/progres/tombol dibuang -> VALID", p.isValid && p.options.size == 4 && p.options[3].optionText == "Medan" &&
            p.questionText == "Apa ibu kota Indonesia?" && ParseIssue.SUSPICIOUS_TRAILING_TEXT !in p.issues, p::d)
        val f = P("Apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan\n\n© 2026 Sekolah Contoh\nhttps://sekolah.example")
        check("footer dikenali dipangkas -> VALID", f.isValid && f.options[3].optionText == "Medan", f::d)
        val u = P("Apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan\n\nPerhatikan bahwa jawaban yang salah mengurangi nilai Anda secara otomatis")
        check("paragraf tambahan TIDAK dikenal tetap ditolak (tidak menebak)", ParseIssue.SUSPICIOUS_TRAILING_TEXT in u.issues && !u.isValid, u::d)
        val lines = P("Apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung\nC. Surabaya\nD. a\nb\nc\nd\ne\nf\ng\nh\ni")
        check("opsi terakhir sangat panjang (di atas batas keras) tetap dicurigai", ParseIssue.SUSPICIOUS_TRAILING_TEXT in lines.issues, lines::d)
        val q = P("Pilih jawaban yang benar\nA. Ya\nB. Tidak")
        check("soal yang isinya HANYA kalimat instruksi tidak hilang", q.isValid && q.questionText.contains("Pilih jawaban"), q::d)
    }
    // 6. Penanda di dalam isi opsi bukan opsi baru
    run {
        val v = P("Vitamin untuk tulang?\nA. Vitamin C.\nB. Vitamin D.\nC. Vitamin A.\nD. Vitamin B.")
        check("'Vitamin C.' di akhir opsi tidak memicu DUPLICATE_LABELS", v.isValid && v.options.size == 4 && v.options[1].optionText == "Vitamin D.", v::d)
    }
    // 7. Perilaku lama yang harus tetap
    run {
        check("A, B, D tanpa C tetap bermasalah", !P("Soal apa?\nA. satu\nB. dua\nD. empat").isValid)
        check("hanya satu penanda -> bukan VALID", !P("Soal apa ini?\nA. satu").isValid)
        check("teks kosong -> INVALID", P("  ").parsingStatus == ParsingStatus.INVALID)
        val c = P("Apa ibu kota Indonesia?\nA. Jakarta\nB. Bandung")
        val again = P(c.toCanonicalText())
        check("idempoten", again.isValid && again.options.map { it.optionText } == c.options.map { it.optionText })
    }
    // 8. Sidik jari
    run {
        val a = P("Apa ibu kota?\nA. Jakarta\nB. Bandung")
        val same = P("apa  ibu kota?\nA.  jakarta\nB. BANDUNG")
        val diff = P("Apa ibu kota?\nA. Jakarta\nB. Bogor")
        check("fingerprint stabil terhadap spasi/kapitalisasi", a.fingerprint == same.fingerprint)
        check("fingerprint berubah bila opsi berubah", a.fingerprint != diff.fingerprint)
    }
}

// ---------------------------------------------------------------------------------------------- Matcher
private fun ai(q: ParsedQuestion, text: String) = AiResponseResult(q.questionId, text, AiProcessStatus.SUCCESS, null, 5L)
private fun M(q: ParsedQuestion, text: String) = AnswerMatcher.match(q, ai(q, text), AnswerMatchConfig(), 10L)

private fun matcherTests() {
    val six = P("Apa ibu kota Jepang?\nA. Osaka\nB. Kyoto\nC. Tokyo\nD. Nagoya\nE. Sapporo\nF. Kobe")
    run {
        val m = M(six, "Jawaban: F")
        check("label F (opsi ke-6)", m.isMatched && m.matchedOptionLabel == "F" && m.matchedOptionText == "Kobe", m::toString)
        val lower = M(six, "jawaban: c")
        check("label huruf kecil 'jawaban: c'", lower.isMatched && lower.matchedOptionLabel == "C", lower::toString)
        val t = M(six, "  Jawaban   yang BENAR  adalah   tokyo. ")
        check("teks opsi: spasi & kapitalisasi dinormalisasi", t.isMatched && t.matchedOptionLabel == "C", t::toString)
        val o = M(six, "Opsi B salah karena itu Osaka. Opsi C benar.")
        check("'Opsi B salah ... Opsi C benar' -> C", o.isMatched && o.matchedOptionLabel == "C", o::toString)
        val amb = M(six, "Jawaban: A atau C")
        check("jawaban ganda -> AMBIGUOUS, tidak dipaksa", amb.matchStatus == AnswerMatchStatus.AMBIGUOUS && amb.matchedOptionId == null, amb::toString)
        val unk = M(six, "Jawaban: G")
        check("label di luar opsi -> NO_MATCH", unk.matchStatus == AnswerMatchStatus.NO_MATCH && unk.matchedOptionId == null, unk::toString)
        val byId = M(six, "Pilihan saya ${six.options[4].optionId}")
        check("optionId eksplisit dipakai", byId.isMatched && byId.matchedOptionLabel == "E", byId::toString)
        val idPrefix = P("Apa?\nA. a1\nB. b1\nC. c1\nD. d1\nE. e1\nF. f1\nG. g1\nH. h1\nI. i1\nJ. j1")
        val id1 = M(idPrefix, "id ${idPrefix.options[9].optionId}")
        check("optionId ':10' tidak dibaca sebagai ':1'", id1.isMatched && id1.matchedOptionLabel == "J", id1::toString)
    }
    // Tanpa label
    run {
        val u = P("Apa ibu kota Indonesia?\nJakarta\nBandung\nSurabaya\nMedan")
        val byText = M(u, "Jawabannya adalah Bandung.")
        check("tanpa label: cocok lewat teks", byText.isMatched && byText.matchedOptionText == "Bandung", byText::toString)
        val byLetter = M(u, "Jawaban: B")
        check("tanpa label: 'B' TIDAK dipaksa jadi opsi kedua", !byLetter.isMatched && byLetter.matchedOptionId == null, byLetter::toString)
        val num = P("Hasil 2 + 2?\nTiga\nEmpat\nLima")
        val byNum = M(num, "Jawaban: 2")
        check("tanpa label: angka tidak dipaksa jadi posisi", !byNum.isMatched, byNum::toString)
    }
    // Hasil lama tidak dipakai bila soal/opsi berubah
    run {
        val a = P("Apa ibu kota?\nA. Jakarta\nB. Bandung")
        val m = M(a, "Jawaban: A")
        val store = AnswerMatchStore(); store.update(m)
        check("store: soal sama -> hasil tersedia", store.forQuestion(a)?.isMatched == true)
        val changed = QuestionParser.parse("Apa ibu kota?\nA. Jakarta\nB. Bogor", 1L, "q") // questionId sama, opsi B berubah
        check("store: opsi berubah (id sama) -> hasil lama TIDAK dipakai", store.forQuestion(changed) == null)
        check("store: hasil basi dibuang", store.latest() == null)
        check("isStillValid: soal sama", AnswerMatcher.isStillValid(m, a))
        check("isStillValid: opsi berubah -> false", !AnswerMatcher.isStillValid(m, changed))
        check("isStillValid: questionId lain -> false", !AnswerMatcher.isStillValid(m, QuestionParser.parse("Apa ibu kota?\nA. Jakarta\nB. Bandung", 1L, "lain")))
    }
}

// ---------------------------------------------------------------------------------------------- Navigasi
private fun nodeBtn(t: String, l: Int, top: Int, r: Int, b: Int, enabled: Boolean = true) =
    UiNode(t, NavBounds(l, top, r, b), true, enabled, true, false, false, "android.widget.Button")

private fun navTests() {
    fun cand(t: String, l: Int, top: Int, r: Int, b: Int, enabled: Boolean = true) =
        NavCandidate(t, NavBounds(l, top, r, b), NavigationSource.ACCESSIBILITY, "android.widget.Button", true, enabled)
    val H = NavigationDetector
    run {
        val r = H.detect(NavScreenSnapshot(listOf(cand("Next", 650, 1700, 1000, 1820), cand("Selesai", 650, 1850, 1000, 1970)), emptyList(), 1080, 2200), 1L)
        check("Next + Selesai tanpa progres -> Next", r.detectionStatus == NavigationDetectionStatus.FOUND && r.primaryNavigation?.navigationType == NavigationType.NEXT, { r.toString() })
    }
    run {
        val r = H.detect(NavScreenSnapshot(listOf(cand("Next", 650, 1700, 1000, 1820, enabled = false), cand("Submit", 650, 1850, 1000, 1970)),
            listOf("Soal 10 dari 10"), 1080, 2200), 1L)
        check("soal terakhir: Next nonaktif + Submit -> SUBMIT terdeteksi", r.primaryNavigation?.navigationType == NavigationType.SUBMIT, { r.toString() })
        val handler = NavigationActionHandler(UiInteractionConfig())
        val snap = UiScreenSnapshot(listOf(nodeBtn("Next", 650, 1700, 1000, 1820, false), nodeBtn("Submit", 650, 1850, 1000, 1970)),
            listOf("Soal 10 dari 10", "Apa?", "A. a", "B. b", "Next", "Submit"), 1080, 2200, 100L)
        val g = handler.locate(snap, null, 100L)
        check("SUBMIT tidak diklik otomatis (NAV_UNSAFE_TYPE)", g is NavGate.Stop && g.reason == UiReason.NAV_UNSAFE_TYPE, { g.javaClass.simpleName })
    }
    run {
        // Tombol "Selesai" di header (di atas isi soal) + "Berikutnya" di bawah
        val q = P("Apa ibu kota?\nA. Jakarta\nB. Bandung")
        val snap = UiScreenSnapshot(listOf(
            nodeBtn("Selesai", 800, 60, 1050, 180),
            UiNode("A. Jakarta", NavBounds(50, 600, 1000, 720), true, true, true, true, false, "android.widget.RadioButton"),
            UiNode("B. Bandung", NavBounds(50, 760, 1000, 880), true, true, true, true, false, "android.widget.RadioButton"),
            nodeBtn("Berikutnya", 650, 1700, 1000, 1820)),
            listOf("Apa ibu kota?", "A. Jakarta", "B. Bandung"), 1080, 2200, 100L)
        val g = NavigationActionHandler(UiInteractionConfig()).locate(snap, null, 100L, q)
        check("header 'Selesai' diabaikan; 'Berikutnya' dipilih", g is NavGate.Ok && g.element.navigationType == NavigationType.NEXT, { (g as? NavGate.Stop)?.reason.toString() })
    }
    run {
        // Opsi yang teksnya "Selesai" bukan tombol navigasi
        val q = P("Status tugas?\nA. Selesai\nB. Belum")
        val snap = UiScreenSnapshot(listOf(
            UiNode("A. Selesai", NavBounds(50, 600, 1000, 720), true, true, true, true, false, "android.widget.RadioButton"),
            UiNode("Selesai", NavBounds(60, 605, 990, 715), true, true, true, true, false, "android.widget.RadioButton"),
            UiNode("B. Belum", NavBounds(50, 760, 1000, 880), true, true, true, true, false, "android.widget.RadioButton"),
            nodeBtn("Next", 650, 1700, 1000, 1820)),
            listOf("Status tugas?", "A. Selesai", "B. Belum"), 1080, 2200, 100L)
        val g = NavigationActionHandler(UiInteractionConfig()).locate(snap, null, 100L, q)
        check("opsi bertuliskan 'Selesai' bukan navigasi", g is NavGate.Ok && g.element.navigationType == NavigationType.NEXT, { (g as? NavGate.Stop)?.reason.toString() })
    }
    run {
        check("'Simpan & Lanjut' -> CONTINUE", NavigationLabels.classify("Simpan & Lanjut")?.type == NavigationType.CONTINUE)
        check("'Skip' / 'Lewati' bukan navigasi maju", NavigationLabels.classify("Skip") == null && NavigationLabels.classify("Lewati") == null)
        check("kalimat biasa bukan tombol", NavigationLabels.classify("Click next to continue the lesson") == null)
        check("'Simpan' saja bukan navigasi", NavigationLabels.classify("Simpan") == null)
        check("'Submit and finish' -> SUBMIT (terminal)", NavigationLabels.classify("Submit and finish")?.type == NavigationType.SUBMIT)
    }
}

// ---------------------------------------------------------------------------------------------- UI interaction
private val T = AtomicLong(2_000_000L)
private class Sim(val options: MutableList<String>, val labeled: Boolean = true, val qText: String = "Apa ibu kota Jepang?") {
    var selected = -1
    var navLabel = "Next"
    var navClickIgnored = false
    var page = 1
    var optionClicks = 0; var navClicks = 0
    var onRead: (() -> Unit)? = null
    var text = { i: Int, t: String -> if (labeled) "${'A' + i}. $t" else t }
    var nextQ = "Soal berikutnya tentang planet nomor 2?"
    var nextOptions = listOf("Merkurius", "Venus", "Bumi")

    fun nodes(): List<UiNode> {
        val out = ArrayList<UiNode>()
        options.forEachIndexed { i, t -> out.add(UiNode(text(i, t), NavBounds(50, 400 + i * 150, 1000, 520 + i * 150), true, true, true, true, selected == i, "android.widget.RadioButton")) }
        out.add(UiNode(navLabel, NavBounds(650, 1700, 1000, 1820), true, true, true, false, false, "android.widget.Button"))
        return out
    }
    fun texts(): List<String> = listOf("Soal $page dari 10", qText) + options.mapIndexed { i, t -> text(i, t) } + listOf(navLabel)
    fun reader() = UiScreenReader { T.addAndGet(5); onRead?.invoke(); UiScreenRead.Snapshot(UiScreenSnapshot(nodes(), texts(), 1080, 2200, T.get())) }
    fun clicker() = UiClicker { t ->
        val hit = nodes().firstOrNull { it.text == t.text && it.bounds!!.iou(t.bounds) >= 0.9 } ?: return@UiClicker ClickOutcome.NODE_NOT_FOUND
        val idx = options.indices.firstOrNull { text(it, options[it]) == hit.text }
        if (idx != null) { optionClicks++; selected = idx; return@UiClicker ClickOutcome.CLICKED }
        navClicks++
        if (!navClickIgnored) { page++; selected = -1; (this as Any).let { }; }
        ClickOutcome.CLICKED
    }
}

private fun runCycle(sim: Sim, q: ParsedQuestion, m: AnswerMatchResult?, navigate: Boolean = false, cfg: UiInteractionConfig = UiInteractionConfig(),
                     active: () -> String? = { q.questionId }): UiInteractionResult {
    val latch = CountDownLatch(1)
    var res: UiInteractionResult? = null
    val poster = object : NavigationMainPoster {
        override fun post(r: Runnable) { r.run() }
        override fun postDelayed(r: Runnable, delayMs: Long) { r.run() }
        override fun remove(r: Runnable) {}
    }
    val c = UiActionController(poster, { T.get() }, sim.reader(), sim.clicker(), { ms -> T.addAndGet(ms) }, null, cfg,
        object : UiActionController.Listener {
            override fun onStatus(questionId: String, status: UiInteractionStatus) {}
            override fun onResult(result: UiInteractionResult) { res = result; latch.countDown() }
        })
    check("siklus berjalan", c.run(q, m, active, navigate))
    check("siklus selesai tepat waktu", latch.await(10, TimeUnit.SECONDS))
    c.release()
    return res!!
}

private fun uiTests() {
    val opts = mutableListOf("Osaka", "Kyoto", "Tokyo", "Nagoya", "Sapporo", "Kobe")
    fun parsed(sim: Sim) = QuestionParser.parse(sim.texts().joinToString("\n"), T.get(), "uq")
    // Enam opsi: opsi ke-6 dipilih dan diverifikasi
    run {
        val sim = Sim(opts.toMutableList()); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: F", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r = runCycle(sim, q, m)
        check("6 opsi: opsi F dipilih & diverifikasi, 1 klik", r.status == UiInteractionStatus.SELECTED && r.selectionConfirmed && r.clicksDispatched == 1 && sim.selected == 5 && r.selectedOptionLabel == "F", { r.toString() })
    }
    // Tanpa label: node = teks opsi
    run {
        val sim = Sim(mutableListOf("Jakarta", "Bandung", "Surabaya"), labeled = false, qText = "Apa ibu kota Indonesia?"); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawabannya Surabaya", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r = runCycle(sim, q, m)
        check("tanpa label: terpilih & terverifikasi", q.isUnlabeled && r.status == UiInteractionStatus.SELECTED && sim.selected == 2 && r.clicksDispatched == 1, { q.d() + r })
    }
    // Opsi berubah di layar sebelum klik -> batal tanpa klik
    run {
        val sim = Sim(opts.toMutableList()); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        sim.options.clear(); sim.options.addAll(listOf("Osaka", "Hiroshima", "Nara", "Sendai", "Fukuoka", "Kobe")) // 4 dari 6 opsi berganti
        val r = runCycle(sim, q, m)
        check("opsi berubah di layar -> OPTIONS_CHANGED, 0 klik", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.OPTIONS_CHANGED && r.clicksDispatched == 0 && sim.optionClicks == 0, { r.toString() })
    }
    // Hanya opsi target yang hilang -> gagal jelas (OPTION_NOT_FOUND), tanpa klik
    run {
        val sim = Sim(opts.toMutableList()); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        sim.options[2] = "Yokohama"
        val r = runCycle(sim, q, m)
        check("target hilang -> OPTION_NOT_FOUND, 0 klik", r.reason == UiReason.OPTION_NOT_FOUND && r.clicksDispatched == 0, { r.toString() })
    }
    // Hasil matching lama (soal sama id, opsi berbeda) tidak dipakai
    run {
        val sim = Sim(opts.toMutableList()); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val q2 = QuestionParser.parse((listOf(sim.qText, "A. Osaka", "B. Kyoto", "C. Hiroshima")).joinToString("\n"), T.get(), q.questionId)
        val r = runCycle(sim, q2, m)
        check("sidik jari berbeda -> ditolak tanpa klik", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.OPTIONS_CHANGED && sim.optionClicks == 0, { r.toString() })
    }
    // Parse tidak VALID
    run {
        val sim = Sim(opts.toMutableList())
        val bad = QuestionParser.parse("Soal?\nA. satu\nB. dua\n\nParagraf tambahan yang tidak dikenal oleh parser sama sekali", T.get(), "uq")
        val m = AnswerMatchResult(bad.questionId, bad.options[0].optionId, "A", "satu", 0.95, AnswerMatchMethod.LABEL_EXPLICIT, AnswerMatchStatus.MATCHED, "A", T.get(), questionFingerprint = bad.fingerprint)
        val r = runCycle(sim, bad, m)
        check("parse NEEDS_REVIEW -> PARSE_NOT_VALID, 0 klik", !bad.isValid && r.reason == UiReason.PARSE_NOT_VALID && sim.optionClicks == 0, { r.toString() })
    }
    // Opsi lain sudah terpilih
    run {
        val sim = Sim(opts.toMutableList()); sim.selected = 1; val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r = runCycle(sim, q, m)
        check("opsi lain sudah terpilih -> PRESELECTED_OTHER, 0 klik", r.reason == UiReason.PRESELECTED_OTHER && sim.optionClicks == 0 && sim.selected == 1, { r.toString() })
        val sim2 = Sim(opts.toMutableList()); sim2.selected = 1; val q2 = parsed(sim2)
        val m2 = AnswerMatcher.match(q2, AiResponseResult(q2.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r2 = runCycle(sim2, q2, m2, cfg = UiInteractionConfig(overridePreselected = true))
        check("overridePreselected=true: boleh menimpa, terverifikasi", r2.selectionConfirmed && sim2.selected == 2 && r2.clicksDispatched == 1, { r2.toString() })
    }
    // Target sudah terpilih: tidak klik ulang
    run {
        val sim = Sim(opts.toMutableList()); sim.selected = 2; val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r = runCycle(sim, q, m)
        check("sudah terpilih -> tidak diklik ulang", r.selectionConfirmed && r.clicksDispatched == 0 && sim.optionClicks == 0, { r.toString() })
    }
    // Soal berganti saat siklus berjalan -> batal
    run {
        val sim = Sim(opts.toMutableList()); val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: C", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        var active: String? = q.questionId
        sim.onRead = { if (sim.optionClicks == 0) active = "q-lain" }
        val r = runCycle(sim, q, m, active = { active })
        check("soal aktif berganti -> NEEDS_REVIEW tanpa klik", r.reason == UiReason.QUESTION_NOT_ACTIVE && sim.optionClicks == 0, { r.toString() })
    }
    // Navigasi: klik "berhasil" tetapi halaman tidak pindah -> bukan sukses
    run {
        val sim = Sim(opts.toMutableList()); sim.navClickIgnored = true; val q = parsed(sim)
        val m = AnswerMatcher.match(q, AiResponseResult(q.questionId, "Jawaban: B", AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())
        val r = runCycle(sim, q, m, navigate = true)
        check("klik Next tanpa perpindahan halaman -> tidak COMPLETED", r.status != UiInteractionStatus.COMPLETED && !r.navigationConfirmed && r.clicksDispatched == 2 && sim.navClicks == 1, { r.toString() })
    }
}

fun main() {
    parserTests(); matcherTests(); navTests(); uiTests()
    println("\nStage 17.5B tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}
