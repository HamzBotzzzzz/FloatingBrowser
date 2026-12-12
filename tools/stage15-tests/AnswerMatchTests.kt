package com.ilham.floatingbrowser

/** Tes JVM Stage 15 (tanpa Android). Dijalankan oleh tools/stage15-tests/run_tests.sh. */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private const val QID = "q-1"

private fun parsed(vararg texts: String, labels: List<String>? = null, status: ParsingStatus = ParsingStatus.VALID, qid: String = QID): ParsedQuestion {
    val ls = labels ?: listOf("A", "B", "C", "D", "E", "F").take(texts.size)
    val opts = texts.mapIndexed { i, t -> AnswerOption("$qid:${i + 1}", ls[i], t, i + 1) }
    return ParsedQuestion(qid, "Pertanyaan?", opts, status, 0L, "Pertanyaan?\n" + opts.joinToString("\n"))
}

private fun ai(text: String, qid: String = QID, status: AiProcessStatus = AiProcessStatus.SUCCESS, failure: AiFailure? = null) =
    AiResponseResult(qid, text, status, failure, 0L)

private val CITIES = parsed("Jakarta", "Bandung", "Surabaya", "Medan")

private fun m(p: ParsedQuestion, text: String, cfg: AnswerMatchConfig = AnswerMatchConfig()) = AnswerMatcher.match(p, ai(text), cfg, 5L)

private fun expectMatch(name: String, p: ParsedQuestion, text: String, label: String, method: AnswerMatchMethod? = null) {
    val r = m(p, text)
    check(name, r.matchStatus == AnswerMatchStatus.MATCHED && r.matchedOptionLabel == label && (method == null || r.matchMethod == method)) { "-> $r" }
}

private fun expectStatus(name: String, p: ParsedQuestion, text: String, st: AnswerMatchStatus, cfg: AnswerMatchConfig = AnswerMatchConfig()) {
    val r = m(p, text, cfg)
    check(name, r.matchStatus == st && r.matchedOptionId == null.takeIf { st != AnswerMatchStatus.MATCHED }) { "-> $r" }
}

fun main() {
    // ---- Normalisasi & kemiripan
    check("norm kapital/tanda baca", AnswerText.normalize("  JAKARTA!! ") == "jakarta")
    check("norm diakritik", AnswerText.normalize("Café") == "cafe")
    check("norm desimal", AnswerText.normalize("3,14") == AnswerText.normalize("3.14") && AnswerText.normalize("3,14") == "3.14")
    check("norm persen", AnswerText.normalize("25%") == "25 pct")
    check("sim angka beda = 0", AnswerText.matchSimilarity("pasal 5", "pasal 6") == 0.0)
    check("sim identik", AnswerText.matchSimilarity("jakarta", "jakarta") == 1.0)

    // ---- Label A/B/C/D
    expectMatch("label polos 'B'", CITIES, "B", "B", AnswerMatchMethod.LABEL_BARE)
    expectMatch("label polos '(c)'", CITIES, "(c)", "C", AnswerMatchMethod.LABEL_BARE)
    expectMatch("label polos '**D**'", CITIES, "**D**", "D")
    expectMatch("label polos 'b.'", CITIES, "b.", "B")
    expectMatch("Jawaban: B", CITIES, "Jawaban: B", "B", AnswerMatchMethod.LABEL_EXPLICIT)
    expectMatch("Jawabannya adalah C", CITIES, "Jawabannya adalah C.", "C")
    expectMatch("Jawaban yang benar adalah (B)", CITIES, "Jawaban yang benar adalah (B).", "B")
    expectMatch("The correct answer is A", CITIES, "The correct answer is A.", "A")
    expectMatch("Answer: D", CITIES, "Answer: D", "D")
    expectMatch("**Jawaban: B**", CITIES, "**Jawaban: B**", "B")
    expectMatch("label + teks sejalan", CITIES, "Jawaban: B. Bandung", "B")
    expectMatch("Jawaban B karena", CITIES, "Jawaban B karena Bandung adalah ibu kota Jawa Barat.", "B")
    expectMatch("baris pertama 'B. Bandung'", CITIES, "B. Bandung\n\nBandung adalah ibu kota Jawa Barat.", "B")
    expectMatch("label + penjelasan panjang", CITIES,
        "Mari kita analisis. Jakarta adalah ibu kota negara, bukan jawaban untuk soal ini. Surabaya ada di Jawa Timur.\n\nJadi, jawaban yang benar adalah C. Surabaya.", "C")
    expectMatch("label menyebut opsi lain di penjelasan", CITIES,
        "Opsi A salah karena Jakarta bukan ibu kota Jawa Timur. Opsi B juga salah.\nJawaban: C", "C")
    expectMatch("kapital 'JAWABAN: b' huruf kecil bukan label biasa", CITIES, "JAWABAN: B", "B")

    expectMatch("markdown **Jawaban: B. Bandung**", CITIES, "**Jawaban: B. Bandung**", "B")
    expectMatch("jawaban benar adalah **B**", CITIES, "Jawaban yang benar adalah **B**.", "B")
    expectMatch("gema daftar opsi lalu jawaban", CITIES, "A. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan\n\nJawaban: B", "B")
    expectMatch("heading + jawaban", CITIES, "### Jawaban\nJawaban: **C**\nPenjelasan: Surabaya di Jawa Timur.", "C")
    expectStatus("gema daftar opsi tanpa jawaban", CITIES, "A. Jakarta\nB. Bandung\nC. Surabaya\nD. Medan", AnswerMatchStatus.NO_MATCH)

    // ---- Angka
    val nums = parsed("4", "9", "16", "25", labels = listOf("1", "2", "3", "4"))
    expectMatch("label angka '3' (tanpa tumpang tindih)", parsed("alpha", "beta", "gamma", "delta", labels = listOf("1", "2", "3", "4")), "Jawaban: 3", "3")
    expectMatch("label angka polos '2'", parsed("alpha", "beta", "gamma", "delta", labels = listOf("1", "2", "3", "4")), "2", "2")
    expectMatch("opsi berlabel huruf, jawaban posisi 2", parsed("alpha", "beta", "gamma", "delta"), "Jawaban: 2", "B")
    run {
        val r = m(parsed("alpha", "beta", "gamma", "delta"), "Jawaban: 2")
        check("posisi: keyakinan lebih rendah & dicatat", "label_by_position" in r.notes)
    }
    expectStatus("angka = label sekaligus nilai opsi lain -> AMBIGUOUS", nums, "Jawaban: 4", AnswerMatchStatus.AMBIGUOUS)
    expectMatch("angka sama label & nilai (opsi sama)", parsed("1", "2", "3", "4", labels = listOf("A", "B", "C", "D")), "Jawaban: 2", "B")
    expectMatch("nilai 16 bukan label -> teks opsi", nums, "Jawaban: 16", "3")
    expectStatus("angka di luar opsi", parsed("alpha", "beta", "gamma", "delta"), "Jawaban: 7", AnswerMatchStatus.NO_MATCH)

    // ---- Teks opsi
    expectMatch("teks persis", CITIES, "Bandung", "B", AnswerMatchMethod.OPTION_TEXT_EXACT)
    expectMatch("teks kapital & tanda baca", CITIES, "  SURABAYA!! ", "C")
    expectMatch("Jawaban: <teks>", CITIES, "Jawaban: Medan", "D")
    expectMatch("Jawabannya adalah Bandung karena ...", CITIES, "Jawabannya adalah Bandung karena kota itu ibu kota Jawa Barat.", "B")
    expectMatch("answer is <teks>", CITIES, "The answer is Surabaya.", "C")
    expectMatch("teks dalam bold", CITIES, "Ibu kota Jawa Barat adalah **Bandung**. Kota lain seperti Medan ada di Sumatra.", "B")
    expectMatch("spesifik menang atas subsumed", parsed("Jakarta", "Jakarta Selatan", "Bogor", "Depok"), "Jawaban: Jakarta Selatan", "B")
    expectMatch("persis 'Jakarta' (opsi lain lebih panjang)", parsed("Jakarta", "Jakarta Selatan", "Bogor", "Depok"), "Jawaban: Jakarta", "A")

    // ---- Penjelasan panjang / verdict
    expectMatch("verdict per baris", CITIES,
        "A. Jakarta — salah\nB. Bandung — benar\nC. Surabaya — salah\nD. Medan — salah", "B", AnswerMatchMethod.VERDICT_LINE)
    expectMatch("verdict dengan tanda", CITIES, "A. Jakarta ❌\nB. Bandung ✅\nC. Surabaya ❌\nD. Medan ❌", "B")
    expectStatus("dua verdict benar -> AMBIGUOUS", CITIES, "A. Jakarta — benar\nB. Bandung — benar\nC. Surabaya — salah", AnswerMatchStatus.AMBIGUOUS)
    expectMatch("langkah bernomor tidak dibaca label", parsed("alpha", "beta", "gamma", "delta"),
        "1. Pertama kita hitung nilai x.\n2. Lalu substitusi.\n3. Hasil akhirnya adalah\nJawaban: C", "C")

    // ---- Penjelasan tanpa cue
    run {
        val r = m(CITIES, "Ibu kota Jawa Barat adalah Bandung, yang terletak di dataran tinggi.")
        check("penyebutan tunggal tanpa cue -> NEEDS_REVIEW", r.matchStatus == AnswerMatchStatus.NEEDS_REVIEW && r.matchedOptionId == null &&
            r.candidates.size == 1 && r.candidates[0].optionLabel == "B" && r.confidence < AnswerMatchConfig().matchThreshold) { "-> $r" }
    }
    expectStatus("beberapa opsi disebut tanpa cue -> AMBIGUOUS", CITIES,
        "Jakarta adalah ibu kota negara, sedangkan Bandung ada di Jawa Barat.", AnswerMatchStatus.AMBIGUOUS)

    // ---- Ambigu / banyak jawaban
    expectStatus("A atau B", CITIES, "Jawaban: A atau B", AnswerMatchStatus.AMBIGUOUS)
    expectStatus("A dan C", CITIES, "Jawaban yang benar adalah A dan C.", AnswerMatchStatus.AMBIGUOUS)
    expectStatus("dua cue berbeda", CITIES, "Jawaban: A\nNamun jawaban yang benar adalah C", AnswerMatchStatus.AMBIGUOUS)
    expectStatus("label vs teks bertentangan", CITIES, "Jawaban: B. Surabaya", AnswerMatchStatus.AMBIGUOUS)
    run {
        val r = m(CITIES, "Jawaban: A atau B")
        check("ambigu: kandidat berurutan opsi & tanpa matched", r.candidates.map { it.optionLabel } == listOf("A", "B") && r.matchedOptionLabel == null)
    }

    // ---- Tidak cocok
    expectStatus("jawaban tidak ada di opsi", CITIES, "Jawaban: Yogyakarta", AnswerMatchStatus.NO_MATCH)
    expectStatus("label tidak dikenal 'E'", CITIES, "Jawaban: E", AnswerMatchStatus.NO_MATCH)
    expectStatus("label polos tidak dikenal", CITIES, "G", AnswerMatchStatus.NO_MATCH)
    run {
        val r = m(CITIES, "Jawaban: E"); check("catatan unknown_label", "unknown_label:E" in r.notes)
        val r2 = m(CITIES, "Jawaban: Yogyakarta"); check("catatan answer_not_in_options", "answer_not_in_options" in r2.notes)
    }
    expectStatus("AI menolak menentukan", CITIES, "Saya tidak dapat menentukan jawabannya karena informasinya kurang.", AnswerMatchStatus.NO_MATCH)
    expectStatus("not enough information", CITIES, "There is not enough information to answer this question.", AnswerMatchStatus.NO_MATCH)
    expectStatus("teks tanpa jawaban sama sekali", CITIES, "Pertanyaan ini menarik dan membutuhkan analisis lebih lanjut mengenai geografi.", AnswerMatchStatus.NO_MATCH)
    expectStatus("kalimat 'Answer a question' bukan label", CITIES, "Please answer a question about geography first, then continue the lesson.", AnswerMatchStatus.NO_MATCH)
    expectStatus("label ternegasi diabaikan", CITIES, "Jawaban: A salah.", AnswerMatchStatus.NO_MATCH)

    // ---- Ragu-ragu
    run {
        val r = m(CITIES, "Jawaban: B (kemungkinan)")
        check("hedge -> NEEDS_REVIEW", r.matchStatus == AnswerMatchStatus.NEEDS_REVIEW && "hedged" in r.notes && r.matchedOptionId == null) { "-> $r" }
        val r2 = m(CITIES, "Jawaban mungkin B.")
        check("hedge 2", r2.matchStatus == AnswerMatchStatus.NEEDS_REVIEW) { "-> $r2" }
    }

    // ---- Kemiripan (tidak dianggap pasti)
    run {
        val r = m(CITIES, "Jawaban: Surabya")
        check("typo: SIMILARITY -> NEEDS_REVIEW, bukan MATCHED", r.matchStatus == AnswerMatchStatus.NEEDS_REVIEW &&
            r.matchMethod == AnswerMatchMethod.SIMILARITY && r.matchedOptionId == null && r.candidates.single().optionLabel == "C") { "-> $r" }
        val r2 = m(CITIES, "Jawaban: Surabya", AnswerMatchConfig(allowSimilarityMatched = true, similarityMatchedMin = 0.75))
        check("kemiripan boleh MATCHED bila dikonfigurasi", r2.matchStatus == AnswerMatchStatus.MATCHED && r2.matchedOptionLabel == "C") { "-> $r2" }
    }
    val near = parsed("Pasal 5 ayat 1", "Pasal 5 ayat 2", "Pasal 6 ayat 1", "Pasal 7 ayat 3")
    expectMatch("angka berbeda tidak dianggap mirip: persis", near, "Jawaban: Pasal 5 ayat 2", "B")
    expectStatus("angka tak ada di opsi -> bukan kemiripan", near, "Jawaban: Pasal 5 ayat 9", AnswerMatchStatus.NO_MATCH)
    val twins = parsed("Pemerintah daerah provinsi", "Pemerintah daerah provinsi.", "Pemerintah pusat", "Dewan")
    expectStatus("opsi nyaris identik, jawaban non-persis -> AMBIGUOUS", parsed("Peraturan pemerintah daerah", "Peraturan pemerintah daerah khusus", "Undang undang", "Dekrit"),
        "Jawaban: peraturan pemerintah daerah khu", AnswerMatchStatus.AMBIGUOUS)
    run {
        val p = parsed("Hak asasi manusia universal", "Hak asasi manusia universal*", "Kewajiban", "Kebebasan")
        val r = m(p, "Jawaban: Hak asasi manusia univ")
        check("opsi bermirip: jawaban parsial -> AMBIGUOUS/NEEDS_REVIEW (tidak MATCHED)", r.matchStatus != AnswerMatchStatus.MATCHED) { "-> $r" }
        check("twins tetap utuh", twins.options.size == 4)
    }

    // ---- Validasi masukan
    run {
        val r = AnswerMatcher.match(CITIES, ai("Jawaban: B", qid = "lain"), nowMs = 9L)
        check("Question ID mismatch", r.matchStatus == AnswerMatchStatus.QUESTION_ID_MISMATCH && r.matchedOptionId == null &&
            r.questionId == QID && r.originalAiResponse == "Jawaban: B" && r.timestamp == 9L && "ai_question_id:lain" in r.notes)
    }
    expectStatus("respons kosong", CITIES, "   ", AnswerMatchStatus.INVALID_RESPONSE)
    run {
        val r = AnswerMatcher.match(CITIES, ai("", status = AiProcessStatus.TIMEOUT, failure = AiFailure.RESPONSE_TIMEOUT))
        check("AI gagal -> INVALID_RESPONSE", r.matchStatus == AnswerMatchStatus.INVALID_RESPONSE && r.notes.any { it.startsWith("ai_failure") })
        val r2 = AnswerMatcher.match(CITIES, ai("Jawaban: B", status = AiProcessStatus.FAILED, failure = AiFailure.INVALID_RESPONSE))
        check("status gagal walau teks ada -> INVALID_RESPONSE", r2.matchStatus == AnswerMatchStatus.INVALID_RESPONSE)
    }
    expectStatus("opsi tidak ada", parsed(), "Jawaban: B", AnswerMatchStatus.NEEDS_REVIEW)
    expectStatus("opsi hanya satu", parsed("Jakarta"), "Jawaban: A", AnswerMatchStatus.NEEDS_REVIEW)
    run {
        val r = m(parsed("Jakarta", "Bandung", "Surabaya", "Medan", status = ParsingStatus.NEEDS_REVIEW), "Jawaban: B")
        check("parse NEEDS_REVIEW -> hasil NEEDS_REVIEW, tanpa matched", r.matchStatus == AnswerMatchStatus.NEEDS_REVIEW &&
            "parse_not_valid" in r.notes && r.matchedOptionId == null && r.candidates.single().optionLabel == "B") { "-> $r" }
        val r2 = m(parsed("Jakarta", "Bandung", status = ParsingStatus.INVALID), "Jawaban: B")
        check("parse INVALID", r2.matchStatus == AnswerMatchStatus.NEEDS_REVIEW && "options_unavailable" in r2.notes)
    }

    // ---- Integritas hasil
    run {
        val text = "Jawaban: B"
        val r = m(CITIES, text)
        check("MATCHED mengisi id/label/teks/asli/timestamp", r.matchedOptionId == "$QID:2" && r.matchedOptionLabel == "B" &&
            r.matchedOptionText == "Bandung" && r.originalAiResponse == text && r.timestamp == 5L && r.questionId == QID &&
            r.confidence in 0.75..0.99 && r.candidates.isEmpty())
        check("urutan opsi tidak berubah", CITIES.options.map { it.optionLabel } == listOf("A", "B", "C", "D"))
    }
    run {
        val concurrent = (1..8).map { k -> Thread { repeat(50) { if (m(CITIES, "Jawaban: Bandung").matchedOptionLabel != "B") failed++ } } }
        concurrent.forEach { it.start() }; concurrent.forEach { it.join() }
        check("aman dipakai beberapa thread", true)
    }

    // ---- Store & keputusan untuk Stage 16
    run {
        val store = AnswerMatchStore(); val nav = NavigationStore()
        check("store kosong", store.latest() == null && store.decision(nav, 0L) == null)
        val r = store.update(m(CITIES, "Jawaban: B"))
        check("forQuestion", store.forQuestion(QID) === r && store.forQuestion("x") == null)
        val d0 = store.decision(nav, 1000L)!!
        check("decision tanpa navigasi: belum siap", d0.navigation == null && !d0.readyForInteraction)
        val btn = NavCandidate("Next", NavBounds(640, 2150, 1040, 2290), NavigationSource.ACCESSIBILITY, "android.widget.Button", true, true, true, true)
        nav.update(NavigationDetector.detect(NavScreenSnapshot(listOf(btn), emptyList(), 1080, 2400), 1000L))
        val d1 = store.decision(nav, 1500L)!!
        check("decision + navigasi segar: siap (hanya petunjuk)", d1.navigation?.primaryNavigation != null && d1.readyForInteraction)
        check("navigasi basi tidak ikut", store.decision(nav, 1000L + NavigationStore.DEFAULT_MAX_AGE_MS + 1)!!.navigation == null)
        store.update(m(CITIES, "Jawaban: A atau B"))
        check("ambigu: tidak siap walau ada navigasi", !store.decision(nav, 1500L)!!.readyForInteraction)
    }

    println("\nStage 15 tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}
