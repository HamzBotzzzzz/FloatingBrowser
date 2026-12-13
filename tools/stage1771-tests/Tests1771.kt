package com.ilham.floatingbrowser

import java.io.File

/**
 * Tes JVM Stage 17.7.1 (tanpa Android): hanya yang membuktikan perubahan utama. Argumen 0 = spec_instruction.txt.
 * Data dua kegagalan nyata Stage 17.7 (screenshot soal nomor 5 dan nomor 3) direproduksi. Teks mentah halaman pada tes
 * ini DIREKONSTRUKSI dari screenshot (log mentah perangkat tidak tersedia); lihat laporan untuk batasannya.
 */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private fun PQ(q: String, opts: List<String>, labels: List<String>? = null, unlabeled: Boolean = false, id: String = "q1"): ParsedQuestion {
    val ls = labels ?: opts.indices.map { ('A' + it).toString() }
    val options = opts.mapIndexed { i, t -> AnswerOption("$id-o$i", if (unlabeled) "" else ls[i], t, i) }
    val raw = (listOf(q) + options.map { it.toString() }).joinToString("\n")
    return ParsedQuestion(id, q, options, ParsingStatus.VALID, 1L, raw, labelScheme = if (unlabeled) "NONE" else "A")
}

private fun ai(q: ParsedQuestion, body: String) = AiResponseResult(q.questionId, body, AiProcessStatus.SUCCESS, null, 0L)
private fun parse(q: ParsedQuestion, body: String?) = AutoAnswerResponseParser.parse(q, body)
private fun isAns(r: AutoAnswerParse, key: String) = r.status == AutoAnswerParseStatus.ANSWER && r.key == key
private fun d(r: AutoAnswerParse) = "-> $r cleaned='${r.cleaned.replace("\n", "|")}'"

private const val HEAD3 = "Soal nomor\n3\n/\n35\nShe buys some ... and ... at the fishmonger.\nPilih jawaban berikut :\n"
private const val HEAD5 = "Soal nomor\n5\n/\n35\nThe situation in market is very ...\nPilih jawaban berikut :\n"
private const val NAVTAIL = "\n\u2190 Sebelumnya\n\u2192 Selanjutnya"

fun main(args: Array<String>) {
    val spec = File(args[0]).readText(Charsets.UTF_8).trim()

    // ---- 1. Prompt strict ----
    val fish = PQ("Ikan hias berwarna oranye yang populer di akuarium adalah ....", listOf("Guppy", "Goldfish", "Cupang", "Arwana"))
    val built = AutoAnswerPrompt.build(fish)
    check("1.1 INSTRUCTION persis spesifikasi", AutoAnswerPrompt.INSTRUCTION == spec)
    check("1.2 instruksi menjadi bagian pertama prompt", built.prompt.startsWith(spec))
    check("1.3 soal dan SELURUH opsi dalam satu payload setelah instruksi",
        built.prompt.substring(spec.length).trim().startsWith("Soal:\nIkan hias") &&
            listOf("A. Guppy", "B. Goldfish", "C. Cupang", "D. Arwana").all { built.prompt.contains(it) })
    val five = PQ("Soal lima opsi?", listOf("a1", "b2", "c3", "d4", "e5"))
    check("1.4 jumlah opsi dinamis (5)", AutoAnswerPrompt.build(five).prompt.contains("E. e5") && AutoAnswerPrompt.build(five).optionCount == 5)
    check("1.5 kalimat kunci strict ada",
        listOf("Jangan menanyakan apakah pengguna ingin membahas soal berikutnya.", "CANNOT_DETERMINE", "AMBIGUOUS",
            "Jangan menebak hanya untuk menghasilkan jawaban.", "tanpa referensi, tanpa link, dan tanpa pertanyaan lanjutan").all { spec.contains(it) })
    check("1.6 Pointer tidak memakai prompt ini: AiModePrompt tidak memuat instruksi strict",
        !AiModePrompt.build("Soal teks\nA. x\nB. y").prompt.contains("ATURAN KETAT"))

    // ---- 2-4. AI patuh / tidak patuh ----
    check("2 satu jawaban tanpa teks tambahan", isAns(parse(fish, "B. Goldfish"), "B"))
    check("2b whitespace/kapitalisasi", isAns(parse(fish, "  b.   goldfish  \n"), "B"))
    val fu = parse(fish, "B. Goldfish\n\nApakah Anda ingin membahas soal nomor berikutnya?")
    check("3 jawaban + pertanyaan lanjutan -> jawaban diambil, lanjutan diabaikan", isAns(fu, "B"), { d(fu) })
    val fu2 = parse(fish, "B. Goldfish\nApakah sudah cukup?\nSilakan kirim soal selanjutnya.\nMau saya bahas lebih lanjut?")
    check("3b beberapa kalimat lanjutan", isAns(fu2, "B"), { d(fu2) })
    val lk = parse(fish, "B. Goldfish\nSumber: https://www.google.com/search?q=goldfish\nhttps://id.wikipedia.org/wiki/Ikan_mas_koki")
    check("3c link dan referensi diabaikan", isAns(lk, "B"), { d(lk) })
    val ex = parse(fish, "B. Goldfish\nJawaban yang tepat adalah B karena goldfish berwarna oranye.")
    check("3d jawaban + penjelasan", isAns(ex, "B"), { d(ex) })
    check("3e hanya pertanyaan lanjutan -> bukan jawaban (PARSE_FAILED)",
        parse(fish, "Apakah Anda ingin melanjutkan ke soal nomor 6?").let { it.status == AutoAnswerParseStatus.EMPTY && AutoAnswerDiagnostics.codeOf(it) == AutoAnswerFailureCode.PARSE_FAILED })
    val optEcho = parse(fish, "B. Goldfish\nA. Guppy\nB. Goldfish\nC. Cupang\nD. Arwana")
    check("3f respons yang mengulang seluruh daftar opsi tidak dipaksa menjadi jawaban (AMBIGUOUS)", optEcho.status == AutoAnswerParseStatus.AMBIGUOUS, { d(optEcho) })
    val allOpts = parse(fish, "A. Guppy\nB. Goldfish\nC. Cupang\nD. Arwana")
    check("3g daftar seluruh opsi tanpa pemilihan -> bukan jawaban", allOpts.status == AutoAnswerParseStatus.AMBIGUOUS, { d(allOpts) })
    val clash = parse(fish, "B. Goldfish\nC. Cupang")
    check("4a dua jawaban bertentangan -> AMBIGUOUS (tidak dipaksa)", clash.status == AutoAnswerParseStatus.AMBIGUOUS, { d(clash) })
    val clash2 = parse(fish, "B. Goldfish\nJawaban yang benar adalah C")
    check("4b jawaban lalu penanda jawaban lain -> AMBIGUOUS", clash2.status == AutoAnswerParseStatus.AMBIGUOUS, { d(clash2) })
    check("4c kosong -> EMPTY / PARSE_FAILED", parse(fish, "   ").let { it.status == AutoAnswerParseStatus.EMPTY && AutoAnswerDiagnostics.codeOf(it) == AutoAnswerFailureCode.PARSE_FAILED })
    val longOpt = PQ("Pilih yang benar?", listOf("Daerah pertahanan dan daerah belakang", "Daerah serang dan daerah bertahan", "Apa itu?", "Tidak ada"))
    check("4d opsi panjang dan opsi bertanda tanya tetap sah", isAns(parse(longOpt, "B. Daerah serang dan daerah bertahan"), "B") && isAns(parse(longOpt, "C. Apa itu?"), "C"))

    // ---- 5. Status khusus & label ----
    check("5a CANNOT_DETERMINE -> bukan jawaban", parse(fish, "CANNOT_DETERMINE").status == AutoAnswerParseStatus.CANNOT_DETERMINE &&
        AutoAnswerDiagnostics.codeOf(parse(fish, "CANNOT_DETERMINE")) == AutoAnswerFailureCode.CANNOT_DETERMINE)
    check("5b AMBIGUOUS -> bukan jawaban", parse(fish, "AMBIGUOUS").status == AutoAnswerParseStatus.AMBIGUOUS)
    val bad = parse(fish, "F. Arwana")
    check("5c label tidak tersedia ditolak (INVALID_LABEL)", bad.status == AutoAnswerParseStatus.UNKNOWN_LABEL && AutoAnswerDiagnostics.codeOf(bad) == AutoAnswerFailureCode.INVALID_LABEL, { d(bad) })
    val rCant = AutoAnswerResponseParser.resolve(fish, ai(fish, "CANNOT_DETERMINE"))
    val rAmb = AutoAnswerResponseParser.resolve(fish, ai(fish, "AMBIGUOUS"))
    val rBad = AutoAnswerResponseParser.resolve(fish, ai(fish, "F. Arwana"))
    check("5d resolve: CANNOT_DETERMINE/AMBIGUOUS/label salah tidak pernah MATCHED (tidak diteruskan ke matching)",
        !rCant.isMatched && !rAmb.isMatched && !rBad.isMatched && rCant.matchedOptionId == null && rAmb.matchedOptionId == null && rBad.matchedOptionId == null)
    check("5e kode diagnosis di notes (INVALID_LABEL)", rBad.notes.firstOrNull() == "parser:INVALID_LABEL", { rBad.notes.toString() })

    // ---- KASUS A: soal nomor 5 (NO_MATCH). Opsi A-D berurutan -> rel dibuang; kunci posisional A-D ----
    val rawA = HEAD5 + "A\nB\nC\nD\ncrowd\ncrowding\ncrowds\ncrowded" + NAVTAIL
    val pA = AutoAnswerOptionRepair.repair(QuestionParser.parse(rawA))
    check("A.0 opsi tidak berubah oleh perbaikan (rel A-D berurutan sudah benar)", pA.options.map { it.optionText } == listOf("crowd", "crowding", "crowds", "crowded"), { pA.options.map { it.optionText }.toString() })
    val promptA = AutoAnswerPrompt.build(pA).prompt
    check("A.1 prompt memuat baris persis \"D. crowded\" (sama dengan jawaban AI)", promptA.lines().contains("D. crowded"))
    // Halaman AI Mode: bubble prompt terpotong (ekor prompt tidak ditemukan) -> jalur cadangan ekstraksi.
    val pageA = "AI Mode\nJawab soal berikut.\nLangsung berikan satu jawab\u2026\n\nD. crowded\n\nApakah Anda ingin melanjutkan ke soal nomor 6 atau membahas teks bacaan terkait soal ini?\nTanya apa saja"
    val oldCfg = AiResponseConfig(minResponseChars = 1, echoMinChars = 120, staleDuplicateMinChars = 60)   // perilaku 17.7
    val ansOld = AiResponseExtractor.answerFrom(pageA, promptA, oldCfg)
    check("A.2 AKAR MASALAH 17.7: filter gema membuang baris jawaban \"D. crowded\"", !ansOld.lines().any { it.trim() == "D. crowded" }, { ansOld })
    val parseOld = parse(pA, ansOld)
    check("A.3 hasil 17.7 reproduksi persis: NO_MATCH tanpa jawaban ditemukan", parseOld.status == AutoAnswerParseStatus.EMPTY || parseOld.status == AutoAnswerParseStatus.NO_MATCH, { d(parseOld) })
    val ansNew = AiResponseExtractor.answerFrom(pageA, promptA, AutoAnswerPrompt.RESPONSE_CONFIG)
    check("A.4 konfigurasi 17.7.1 mempertahankan baris jawaban", ansNew.lines().any { it.trim() == "D. crowded" }, { ansNew })
    val parseNew = parse(pA, ansNew)
    check("A.5 parser 17.7.1: D. crowded -> ANSWER D (lanjutan & UI diabaikan)", isAns(parseNew, "D"), { d(parseNew) })
    val resA = AutoAnswerResponseParser.resolve(pA, ai(pA, ansNew))
    check("A.6 Answer Matching: MATCHED pada opsi D (crowded)", resA.isMatched && resA.matchedOptionText == "crowded", { resA.toString() })
    // Bubble prompt LENGKAP ikut tertulis (gema blok) lalu jawaban yang sama dengan baris terakhir blok gema.
    val echoPage = "Jawab soal berikut.\n" + promptA + "\nD. crowded\nApakah Anda ingin melanjutkan ke soal nomor 6?"
    val ansEcho = AiResponseExtractor.answerFrom(echoPage, "tidak-ditemukan-di-halaman-" + promptA.takeLast(10), AutoAnswerPrompt.RESPONSE_CONFIG)
    val parseEcho = parse(pA, ansEcho)
    check("A.7 blok gema prompt penuh + jawaban yang sama dengan baris gema terakhir -> ANSWER D", isAns(parseEcho, "D"), { d(parseEcho) })
    val onlyEcho = parse(pA, promptA)
    check("A.8 hanya gema prompt (tanpa jawaban) -> bukan jawaban", onlyEcho.status != AutoAnswerParseStatus.ANSWER, { d(onlyEcho) })

    // ---- KASUS B: soal nomor 3 (AMBIGUOUS). Label A, B, C, E tidak berurutan ----
    val optsB = listOf("Goldfish and crab", "Goldfish and cuttlefish", "Cuttlefish and shrimp", "Crab and squid")
    val rawsB = mapOf(
        "rel A,B,C,E lalu isi" to HEAD3 + "A\nB\nC\nE\n" + optsB.joinToString("\n") + NAVTAIL,
        "berselang-seling" to HEAD3 + "A\n${optsB[0]}\nB\n${optsB[1]}\nC\n${optsB[2]}\nE\n${optsB[3]}" + NAVTAIL,
        "berselang-seling + judul Jawaban" to HEAD3 + "A\n${optsB[0]}\nB\n${optsB[1]}\nC\n${optsB[2]}\nE\n${optsB[3]}\nJawaban" + NAVTAIL,
        "inline, E menempel ke opsi C" to HEAD3 + "A. ${optsB[0]}\nB. ${optsB[1]}\nC. ${optsB[2]}\nE. ${optsB[3]}" + NAVTAIL
    )
    // bukti akar masalah 17.7: tanpa perbaikan, opsi rusak -> label/isi bertentangan -> AMBIGUOUS
    val broken = QuestionParser.parse(rawsB.getValue("berselang-seling"))
    val brokenRes = parse(broken, "B. Goldfish and cuttlefish")
    check("B.0 AKAR MASALAH 17.7: tanpa perbaikan opsi (huruf label jadi opsi) -> AMBIGUOUS label_text_conflict",
        brokenRes.status == AutoAnswerParseStatus.AMBIGUOUS && brokenRes.notes.any { it.startsWith("label_text_conflict") }, { d(brokenRes) })
    for ((name, raw) in rawsB) {
        val p = AutoAnswerOptionRepair.repair(QuestionParser.parse(raw))
        check("B.1 [$name] 4 opsi berkunci A,B,C,E", AutoAnswerPrompt.keysOf(p) == listOf("A", "B", "C", "E") && p.options.map { it.optionText } == optsB && p.isValid, { "keys=${AutoAnswerPrompt.keysOf(p)} opts=${p.options.map { it.optionText }} st=${p.parsingStatus}" })
        val r = parse(p, "B. Goldfish and cuttlefish")
        check("B.2 [$name] parser: B. Goldfish and cuttlefish -> tepat satu kandidat ANSWER B", isAns(r, "B"), { d(r) })
        val m = AutoAnswerResponseParser.resolve(p, ai(p, "B. Goldfish and cuttlefish"))
        check("B.3 [$name] Answer Matching: MATCHED opsi B", m.isMatched && m.matchedOptionLabel == "B" && m.matchedOptionText == "Goldfish and cuttlefish", { m.toString() })
        val m2 = AutoAnswerResponseParser.resolve(p, ai(p, "E. Crab and squid\nApakah Anda ingin membahas soal nomor berikutnya?"))
        check("B.4 [$name] label E (bukan D) valid", m2.isMatched && m2.matchedOptionLabel == "E", { m2.toString() })
        check("B.5 [$name] D tidak tersedia -> ditolak", parse(p, "D. Crab and squid").status == AutoAnswerParseStatus.UNKNOWN_LABEL)
    }
    check("B.6 label tidak sesuai isi tetap ditolak (standar tidak diturunkan)",
        parse(AutoAnswerOptionRepair.repair(QuestionParser.parse(rawsB.getValue("rel A,B,C,E lalu isi"))), "A. Goldfish and cuttlefish").status == AutoAnswerParseStatus.AMBIGUOUS)

    // ---- Perbaikan opsi tidak mengubah soal normal ----
    val normalRaw = "Ibu kota Prancis adalah ....\nA. Paris\nB. Lyon\nC. Nice\nD. Lille"
    val n0 = QuestionParser.parse(normalRaw)
    check("R.1 soal berlabel normal tidak diubah (objek sama)", AutoAnswerOptionRepair.repair(n0) === n0)
    val u0 = QuestionParser.parse("Warna langit cerah adalah ....\nBiru\nMerah\nHijau")
    check("R.2 soal tanpa label tidak diubah", AutoAnswerOptionRepair.repair(u0) === u0)
    val real = QuestionParser.parse("Pilih nomor genap?\n1\n2\n3\n4")
    val rl = AutoAnswerOptionRepair.repair(real)
    check("R.3 daftar opsi angka murni tidak dirakit ulang", rl.options.map { it.optionText } == real.options.map { it.optionText })

    // ---- Diagnosis ----
    val failMatch = AutoAnswerResponseParser.resolve(broken, ai(broken, "B. Goldfish and cuttlefish"))
    val rep = AutoAnswerDiagnostics.report(broken, "B. Goldfish and cuttlefish", parse(broken, "B. Goldfish and cuttlefish"), failMatch)
    check("D.1 laporan memuat kode, soal, opsi, respons mentah, kandidat, alasan",
        rep.contains("code=AMBIGUOUS") && rep.contains("q='") && rep.contains("opts=[") && rep.contains("raw='B. Goldfish and cuttlefish'") &&
            rep.contains("candidate=") && rep.contains("notes=["), { rep })
    val bigRaw = "x".repeat(2000)
    check("D.2 laporan dipotong (tidak menyimpan lebih dari perlu)", AutoAnswerDiagnostics.report(broken, bigRaw, parse(broken, bigRaw), failMatch).length < 1500)
    check("D.3 kode EXTRACTION_FAILED untuk kegagalan ekstraksi/prompt", AutoAnswerDiagnostics.codeOf(AutoStopReason.PROMPT_FAILED) == AutoAnswerFailureCode.EXTRACTION_FAILED &&
        AutoAnswerDiagnostics.codeOf(AutoStopReason.EXTRACTION_FAILED) == AutoAnswerFailureCode.EXTRACTION_FAILED)
    check("D.4 enam kode diagnosis lengkap", AutoAnswerFailureCode.values().map { it.name }.toSet() ==
        setOf("EXTRACTION_FAILED", "PARSE_FAILED", "NO_MATCH", "AMBIGUOUS", "INVALID_LABEL", "CANNOT_DETERMINE"))

    // ---- Pointer: konfigurasi default Stage 12 tidak berubah ----
    check("P.1 AiResponseConfig() default tetap membuang baris gema (perilaku Stage 12/Pointer)", AiResponseConfig().dropPromptEchoLines)
    val ptr = AiResponseExtractor.answerFrom("AI Mode\nDaerah serang dan daerah bertahan\nJawaban Pointer panjang di sini", "soal Daerah serang dan daerah bertahan", AiResponseConfig())
    check("P.2 Pointer: baris yang termuat dalam prompt masih dibuang seperti dulu", !ptr.contains("Daerah serang dan daerah bertahan"), { ptr })

    println("Tes 17.7.1: lulus=$passed gagal=$failed")
    if (failed > 0) System.exit(1)
}
