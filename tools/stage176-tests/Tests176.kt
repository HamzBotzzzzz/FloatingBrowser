package com.ilham.floatingbrowser

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Tes JVM Stage 17.6 (tanpa Android): Question Structure, Dynamic Option Extraction, Answer Control Detection,
 * Option-to-Control Association. Hanya komponen yang diubah; regresi penuh Stage 17.5C tidak diulang.
 */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}
private fun P(raw: String) = QuestionParser.parse(raw, 1L, "q")
private fun ParsedQuestion.d() = "[$parsingStatus $issues q='$questionText' opts=${options.map { it.optionLabel + '|' + it.optionText }} scheme=$labelScheme removed=$removedNoise]"
private val T = AtomicLong(3_000_000L)

private const val VOLLEY_Q = "Permainan bola volley dimainkan di lapangan yang berbentuk persegi panjang dengan ukuran panjang 18 m dan lebar 9 m dan dibatasi net. Lapangan untuk 1 regu dibagi 2 bagian yaitu ...."
private val VOLLEY_OPTS = listOf(
    "Daerah pertahanan dan daerah belakang", "Daerah penyerangan dan daerah depan",
    "Daerah serang dan daerah bertahan", "Daerah smash dan daerah block", "Daerah servis dan daerah netral")

/** Layar simulasi: teks opsi (non-interaktif) terpisah dari deretan tombol jawaban; tombol Next di bawah. */
private class RailSim(val optionTexts: List<String>, var controlLabels: List<String>, val qText: String = VOLLEY_Q, val prefix: Boolean = true) {
    var selected = -1
    var clicks = 0
    var onRead: (() -> Unit)? = null
    fun controls(): List<UiNode> = controlLabels.mapIndexed { i, l ->
        UiNode(l, NavBounds(60 + i * 190, 1500, 220 + i * 190, 1620), true, true, true, false, selected == i, "android.widget.Button")
    }
    fun nav() = UiNode("Next", NavBounds(650, 1800, 1000, 1920), true, true, true, false, false, "android.widget.Button")
    fun line(i: Int) = if (prefix) "${'A' + i}. ${optionTexts[i]}" else optionTexts[i]
    fun textNodes(): List<UiTextNode> = listOf(UiTextNode(qText, NavBounds(50, 200, 1030, 420))) +
        optionTexts.indices.map { UiTextNode(line(it), NavBounds(50, 500 + it * 150, 1030, 620 + it * 150)) }
    fun texts(): List<String> = listOf("Soal 3 dari 10", qText) + optionTexts.indices.map { line(it) } + controlLabels + listOf("Next")
    fun extraction() = texts().joinToString("\n")
    fun snapshot() = UiScreenSnapshot(controls() + nav(), texts(), 1080, 2400, T.get(), textNodes())
    fun reader() = UiScreenReader { T.addAndGet(5); onRead?.invoke(); UiScreenRead.Snapshot(snapshot()) }
    fun clicker() = UiClicker { t ->
        val all = controls() + nav()
        val hit = all.firstOrNull { it.text == t.text && it.bounds!!.iou(t.bounds) >= 0.9 } ?: return@UiClicker ClickOutcome.NODE_NOT_FOUND
        val idx = controlLabels.indexOf(hit.text)
        if (hit.text != "Next" && idx >= 0) { clicks++; selected = idx }
        ClickOutcome.CLICKED
    }
}

private fun runCycle(sim: RailSim, q: ParsedQuestion, m: AnswerMatchResult?, active: () -> String? = { q.questionId }): UiInteractionResult {
    val latch = CountDownLatch(1)
    var res: UiInteractionResult? = null
    val poster = object : NavigationMainPoster {
        override fun post(r: Runnable) { r.run() }
        override fun postDelayed(r: Runnable, delayMs: Long) { r.run() }
        override fun remove(r: Runnable) {}
    }
    val c = UiActionController(poster, { T.get() }, sim.reader(), sim.clicker(), { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(),
        object : UiActionController.Listener {
            override fun onStatus(questionId: String, status: UiInteractionStatus) {}
            override fun onResult(result: UiInteractionResult) { res = result; latch.countDown() }
        })
    check("siklus berjalan", c.run(q, m, active, false))
    check("siklus selesai tepat waktu", latch.await(10, TimeUnit.SECONDS))
    c.release()
    return res!!
}

private fun matchFor(q: ParsedQuestion, ai: String) =
    AnswerMatcher.match(q, AiResponseResult(q.questionId, ai, AiProcessStatus.SUCCESS, null, T.get()), AnswerMatchConfig(), T.get())

private fun parserTests() {
    // 1. Empat teks pilihan + lima tombol A-E: tombol bukan opsi, bukan bagian teks opsi D.
    run {
        val sim = RailSim(VOLLEY_OPTS.take(4), listOf("A", "B", "C", "D", "E"))
        val p = P(sim.extraction())
        check("4 teks + 5 tombol: tepat 4 opsi, VALID", p.isValid && p.options.size == 4, p::d)
        check("opsi D tidak membawa label tombol", p.options[3].optionText == "Daerah smash dan daerah block", p::d)
        check("teks soal tidak membawa label tombol", p.questionText == VOLLEY_Q, p::d)
        check("label tombol dicatat sebagai teks UI yang dibuang", p.removedNoise.containsAll(listOf("A", "B", "C", "D", "E")), p::d)
    }
    // 2. Lima teks pilihan + lima tombol
    run {
        val p = P(RailSim(VOLLEY_OPTS, listOf("A", "B", "C", "D", "E")).extraction())
        check("5 teks + 5 tombol: 5 opsi VALID", p.isValid && p.options.size == 5 && p.options[4].optionLabel == "E", p::d)
    }
    // Tombol berderet dalam satu baris dan di ATAS opsi
    run {
        val p = P("Apa ibu kota Jepang?\nA B C D E\nA. Osaka\nB. Kyoto\nC. Tokyo\nD. Nagoya")
        check("deretan tombol satu baris dibuang, 4 opsi", p.isValid && p.options.size == 4 && p.questionText == "Apa ibu kota Jepang?", p::d)
    }
    // Satu huruf berdiri sendiri di dalam soal bukan tombol
    run {
        val p = P("Vitamin yang larut dalam lemak adalah vitamin\nK\nA. A dan D\nB. B dan C")
        check("satu huruf sendirian tidak dibuang", p.questionText.contains("K") && p.options.size == 2, p::d)
    }
    // Opsi yang sah berupa huruf polos tanpa tanda baca tidak hilang (fallback)
    run {
        val p = P("Huruf pertama alfabet adalah?\nA\nB\nC")
        check("deretan A,B,C yang SATU-SATUNYA isi opsi tidak hilang (fallback)", p.options.map { it.optionText } == listOf("A", "B", "C"), p::d)
    }
    // 3. Opsi multiline + tombol
    run {
        val raw = "Manakah pernyataan yang benar?\nA. Matahari terbit di timur\ndan terbenam di barat\nB. Bulan lebih besar\ndari matahari\nC. Bumi datar\nD. Air mendidih pada\n100 derajat Celsius\nA\nB\nC\nD\nE"
        val p = P(raw)
        check("multiline + tombol: 4 opsi, teks D tidak tercampur tombol",
            p.isValid && p.options.size == 4 && p.options[3].optionText == "Air mendidih pada 100 derajat Celsius" &&
                p.options[0].optionText == "Matahari terbit di timur dan terbenam di barat", p::d)
    }
    // 4. Label tidak standar
    run {
        val a = P("Ibu kota Jawa Barat?\nOpsi A: Bandung\nOpsi B: Bogor\nOpsi C: Cirebon\nA\nB\nC\nD")
        check("'Opsi A:' + tombol", a.isValid && a.options.size == 3 && a.options[2].optionText == "Cirebon", a::d)
        val n = P("Hasil 2 + 3 adalah?\n1. 4\n2. 5\n3. 6\n4. 7\n1\n2\n3\n4\n5")
        check("label angka + tombol angka", n.isValid && n.options.size == 4 && n.options[3].optionText == "7" && n.labelScheme == "1", n::d)
        val r = P("Ibu kota Jawa Barat?\nI. Bandung\nII. Bogor\nIII. Cirebon")
        check("label romawi tetap berfungsi", r.isValid && r.options.size == 3, r::d)
    }
    // 6. Instruksi UI & 7. tombol navigasi bukan opsi
    run {
        val p = P("Soal 3 dari 10\nSisa waktu 12:34\nPilih salah satu jawaban yang benar\nApa ibu kota Jepang?\nA. Osaka\nB. Kyoto\nC. Tokyo\nA\nB\nC\nD\nE\nKlik Next untuk lanjut\nPrevious\nNext")
        check("instruksi + navigasi + progres + tombol tidak masuk opsi/soal",
            p.isValid && p.options.size == 3 && p.questionText == "Apa ibu kota Jepang?" && p.options[2].optionText == "Tokyo", p::d)
    }
}

private fun associationTests() {
    val opts4 = VOLLEY_OPTS.take(4)
    // 1. 4 opsi + 5 tombol: A-D terhubung, E tidak terpetakan
    run {
        val sim = RailSim(opts4, listOf("A", "B", "C", "D", "E"))
        val q = P(sim.extraction())
        val a = OptionControlAssociator.associate(q, sim.snapshot())
        check("4+5: status ASSOCIATED", a.status == AssociationStatus.ASSOCIATED, { "${a.status} ${a.notes}" })
        check("4+5: A..D -> tombol A..D (LABEL_RAIL)", q.options.all { o ->
            val b = a.bindingOf(o.optionId)
            b != null && b.method == AssociationMethod.LABEL_RAIL && (b.location as? OptionLocation.Found)?.node?.text == o.optionLabel
        }, { a.bindings.values.joinToString { "${it.optionId}:${it.method}:${it.controlLabel}" } })
        check("4+5: tombol E tidak terpetakan & bukan opsi kelima", a.unmapped.map { it.token } == listOf("E") && q.options.size == 4, { a.unmapped.map { it.token }.toString() })
        check("4+5: asosiasi sah hanya untuk soal ini", a.isValidFor(q))
    }
    // 2. 5 opsi + 5 tombol
    run {
        val sim = RailSim(VOLLEY_OPTS, listOf("A", "B", "C", "D", "E"))
        val q = P(sim.extraction())
        val a = OptionControlAssociator.associate(q, sim.snapshot())
        check("5+5: semua terhubung, tidak ada sisa", a.status == AssociationStatus.ASSOCIATED && a.unmapped.isEmpty(), { "${a.status} ${a.notes}" })
    }
    // Tombol jawaban + klik end-to-end: opsi C dipilih lewat kontrol C, 1 klik, E tidak disentuh, Next tidak disentuh
    run {
        val sim = RailSim(opts4, listOf("A", "B", "C", "D", "E"))
        val q = P(sim.extraction())
        val r = runCycle(sim, q, matchFor(q, "Jawaban: C"))
        check("klik via kontrol: C terpilih, 1 klik, terverifikasi", r.status == UiInteractionStatus.SELECTED && r.selectionConfirmed && r.clicksDispatched == 1 && sim.selected == 2 && sim.clicks == 1, { r.toString() })
        check("catatan memuat kontrol & metode", r.notes.any { it.contains("control=C") && it.contains("LABEL_RAIL") }, { r.notes.toString() })
    }
    // AI menjawab E pada soal 4 opsi: tidak ada klik
    run {
        val sim = RailSim(opts4, listOf("A", "B", "C", "D", "E"))
        val q = P(sim.extraction())
        val r = runCycle(sim, q, matchFor(q, "Jawaban: E"))
        check("jawaban E (bukan opsi) -> tanpa klik", r.clicksDispatched == 0 && sim.clicks == 0 && !r.isSuccess, { r.toString() })
    }
    // Tombol E sudah terpilih sebelumnya: jawaban lain tidak ditimpa
    run {
        val sim = RailSim(opts4, listOf("A", "B", "C", "D", "E")); sim.selected = 4
        val q = P(sim.extraction())
        val r = runCycle(sim, q, matchFor(q, "Jawaban: B"))
        check("kontrol tak terpetakan sudah terpilih -> NEEDS_REVIEW tanpa klik", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.PRESELECTED_OTHER && sim.clicks == 0, { r.toString() })
    }
    // 4. label tidak standar: opsi tanpa awalan huruf di layar tetapi diberi label oleh parser ("Opsi A:")
    run {
        val sim = RailSim(listOf("Bandung", "Bogor", "Cirebon"), listOf("A", "B", "C", "D"), "Ibu kota Jawa Barat?", prefix = false)
        val raw = "Ibu kota Jawa Barat?\nOpsi A: Bandung\nOpsi B: Bogor\nOpsi C: Cirebon\nA\nB\nC\nD"
        val q = P(raw)
        val a = OptionControlAssociator.associate(q, sim.snapshot())
        check("'Opsi A:' + tombol A-D: 3 opsi terhubung, D tidak terpetakan", a.status == AssociationStatus.ASSOCIATED && a.unmapped.map { it.token } == listOf("D"), { "${a.status} ${a.notes}" })
    }
    // 5. Opsi terpisah secara visual: tombol sebaris dengan teks opsi (kolom kanan)
    run {
        val q = P("Apa ibu kota Jepang?\nA. Osaka\nB. Kyoto\nC. Tokyo\nA\nB\nC")
        fun snap(ctrlLabels: List<String>) = UiScreenSnapshot(
            ctrlLabels.mapIndexed { i, l -> UiNode(l, NavBounds(900, 500 + i * 150, 1020, 620 + i * 150), true, true, true, false, false, "android.widget.Button") },
            listOf("Apa ibu kota Jepang?", "A. Osaka", "B. Kyoto", "C. Tokyo") + ctrlLabels, 1080, 2400, 100L,
            listOf(UiTextNode("Apa ibu kota Jepang?", NavBounds(50, 200, 1030, 420)), UiTextNode("A. Osaka", NavBounds(50, 500, 850, 620)),
                UiTextNode("B. Kyoto", NavBounds(50, 650, 850, 770)), UiTextNode("C. Tokyo", NavBounds(50, 800, 850, 920))))
        val ok = OptionControlAssociator.associate(q, snap(listOf("A", "B", "C")))
        check("tombol sebaris: ROW_ALIGNED, tiap opsi ke tombol segarisnya",
            ok.status == AssociationStatus.ASSOCIATED && q.options.all { ok.bindingOf(it.optionId)?.method == AssociationMethod.ROW_ALIGNED }, { "${ok.status} ${ok.notes}" })
        // Label tombol tidak sama dengan label opsi pada baris yang sama -> tidak dipaksa
        val bad = OptionControlAssociator.associate(q, snap(listOf("B", "A", "C")))
        check("label tombol bentrok dengan baris -> ambigu (tanpa klik)",
            bad.locationOf(q.options[0].optionId) is OptionLocation.Ambiguous && bad.locationOf(q.options[1].optionId) is OptionLocation.Ambiguous, { bad.notes.toString() })
    }
    // 8. Asosiasi ambigu: label ganda / urutan rail tidak sesuai / rail terlalu besar -> tanpa klik
    run {
        val dup = RailSim(opts4, listOf("A", "B", "C", "D")); val q = P(dup.extraction()); dup.controlLabels = listOf("A", "B", "B", "D")
        val r = runCycle(dup, q, matchFor(q, "Jawaban: B"))
        check("tombol berlabel ganda -> tanpa klik", dup.clicks == 0 && r.clicksDispatched == 0 && !r.isSuccess, { r.toString() })
        val order = RailSim(opts4, listOf("A", "B", "C", "D")); val q2 = P(order.extraction()); order.controlLabels = listOf("B", "A", "C", "D")
        val r2 = runCycle(order, q2, matchFor(q2, "Jawaban: A"))
        check("urutan tombol tidak sesuai label -> ASSOCIATION_UNCERTAIN, tanpa klik", order.clicks == 0 && r2.reason == UiReason.ASSOCIATION_UNCERTAIN, { r2.toString() })
        val big = RailSim(opts4, listOf("A", "B", "C", "D")); val q3 = P(big.extraction()); big.controlLabels = listOf("A", "B", "C", "D", "E", "F", "G", "H")
        val r3 = runCycle(big, q3, matchFor(q3, "Jawaban: A"))
        check("rail jauh lebih besar dari jumlah opsi -> tanpa klik", big.clicks == 0 && !r3.isSuccess, { r3.toString() })
        val none = RailSim(opts4, listOf("A", "B", "C", "D")); val q4 = P(none.extraction()); none.controlLabels = emptyList()
        val r4 = runCycle(none, q4, matchFor(q4, "Jawaban: A"))
        check("tidak ada kontrol sama sekali -> tanpa klik", none.clicks == 0 && !r4.isSuccess, { r4.toString() })
    }
    // 9. Perubahan soal membuat asosiasi lama tidak sah
    run {
        val s1 = RailSim(opts4, listOf("A", "B", "C", "D", "E")); val q1 = P(s1.extraction())
        val a1 = OptionControlAssociator.associate(q1, s1.snapshot())
        val s2 = RailSim(listOf("Merkurius", "Venus", "Bumi", "Mars"), listOf("A", "B", "C", "D", "E"), "Planet ketiga dari matahari adalah ....")
        val q2 = QuestionParser.parse(s2.extraction(), 2L, "q2")
        check("asosiasi soal 1 tidak sah untuk soal 2", a1.isValidFor(q1) && !a1.isValidFor(q2))
        val stale = OptionControlAssociator.associate(q1, s2.snapshot())
        check("soal 1 pada layar soal 2: tidak ada hubungan", stale.status == AssociationStatus.NONE && stale.bindings.values.none { it.location is OptionLocation.Found }, { "${stale.status} ${stale.notes}" })
        val r = runCycle(s2, q1, matchFor(q1, "Jawaban: C"))
        check("hasil lama pada layar soal baru -> tanpa klik", s2.clicks == 0 && r.clicksDispatched == 0 && !r.isSuccess, { r.toString() })
        // Struktur UI berubah di antara dua pembacaan -> tidak diklik
        val s3 = RailSim(opts4, listOf("A", "B", "C", "D", "E")); val q3 = P(s3.extraction())
        var reads = 0
        s3.onRead = { reads++; if (reads == 2) s3.controlLabels = listOf("B", "A", "C", "D", "E") }
        val r3 = runCycle(s3, q3, matchFor(q3, "Jawaban: C"))
        check("struktur tombol berubah di antara dua pembacaan -> tanpa klik", s3.clicks == 0 && r3.clicksDispatched == 0 && !r3.isSuccess, { r3.toString() })
    }
    // 7. Kontrol navigasi tidak pernah menjadi kontrol jawaban / opsi, dan kontrol jawaban bukan kandidat navigasi
    run {
        val sim = RailSim(opts4, listOf("A", "B", "C", "D", "E")); val q = P(sim.extraction())
        val inv = AnswerControlDetector.inventory(sim.snapshot(), q.labelScheme)
        check("inventori: 5 kontrol jawaban, Next = navigasi", inv.answerControls.size == 5 && inv.navigationControls.map { it.text } == listOf("Next"), { inv.navigationControls.toString() })
        val g = NavigationActionHandler(UiInteractionConfig()).locate(
            UiScreenSnapshot(sim.controls() + sim.nav(), sim.texts(), 1080, 2400, 100L, sim.textNodes()), null, 100L, q)
        check("navigasi tetap menemukan Next (E bukan kandidat)", g is NavGate.Ok && g.element.navigationType == NavigationType.NEXT, { (g as? NavGate.Stop)?.reason.toString() })
    }
    // Kompatibilitas Stage 16/17.5B: opsi sebagai node interaktif langsung tetap DIRECT_NODE
    run {
        val q = P("Apa ibu kota?\nA. Jakarta\nB. Bandung")
        val snap = UiScreenSnapshot(listOf(
            UiNode("A. Jakarta", NavBounds(50, 600, 1000, 720), true, true, true, true, false, "android.widget.RadioButton"),
            UiNode("B. Bandung", NavBounds(50, 760, 1000, 880), true, true, true, true, false, "android.widget.RadioButton")),
            listOf("Apa ibu kota?", "A. Jakarta", "B. Bandung"), 1080, 2200, 100L)
        val a = OptionControlAssociator.associate(q, snap)
        check("opsi interaktif langsung -> DIRECT_NODE", a.status == AssociationStatus.ASSOCIATED && q.options.all { a.bindingOf(it.optionId)?.method == AssociationMethod.DIRECT_NODE })
    }
}

fun main() {
    parserTests()
    associationTests()
    println("Stage 17.6: lulus=$passed gagal=$failed")
    if (failed > 0) System.exit(1)
}
