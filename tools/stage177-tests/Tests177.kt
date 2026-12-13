package com.ilham.floatingbrowser

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tes JVM Stage 17.7 (tanpa Android): prompt default Automatic Answer, response parser, integrasi Answer Matching,
 * konfigurasi sinkronisasi respons singkat, pemisahan dari Pointer. Hanya bagian yang diubah; regresi penuh Stage 17.6 tidak diulang.
 * Argumen 0 = path berkas spec_instruction.txt (kalimat instruksi persis dari spesifikasi).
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

private val FISH = PQ("Ikan hias berwarna oranye yang populer di akuarium adalah ....", listOf("Guppy", "Goldfish", "Cupang", "Arwana"))
private val NUM = PQ("Berapa hasil 1 + 1?", listOf("1", "2", "3", "4"))
private val VOLLEY_Q = "Permainan bola volley dimainkan di lapangan yang berbentuk persegi panjang dengan ukuran panjang 18 m dan lebar 9 m. Lapangan untuk 1 regu dibagi 2 bagian yaitu ...."
private val VOLLEY = PQ(VOLLEY_Q, listOf("Daerah pertahanan dan daerah belakang", "Daerah penyerangan dan daerah depan",
    "Daerah serang dan daerah bertahan", "Daerah smash dan daerah block"))

private fun ai(q: ParsedQuestion, body: String) = AiResponseResult(q.questionId, body, AiProcessStatus.SUCCESS, null, 0L)
private fun parse(q: ParsedQuestion, body: String?) = AutoAnswerResponseParser.parse(q, body)
private fun isAns(r: AutoAnswerParse, key: String) = r.status == AutoAnswerParseStatus.ANSWER && r.key == key
private fun d(r: AutoAnswerParse) = "-> $r cleaned='${r.cleaned.replace("\n", "|")}'"

private class FakePoster : NavigationMainPoster {
    val scheduled = CopyOnWriteArrayList<Pair<Runnable, Long>>()
    override fun post(r: Runnable) { r.run() }
    override fun postDelayed(r: Runnable, delayMs: Long) { scheduled.add(r to delayMs) }
    override fun remove(r: Runnable) { scheduled.removeAll { it.first === r } }
}

private class FakeAiSync(val listener: AiSyncListener, val calls: MutableList<String>) : AiSyncPort {
    var active = false
    var lastPayload: QuestionPayload? = null
    var lastPrompt: String? = null
    override val isActive: Boolean get() = active
    override fun begin(payload: QuestionPayload, prompt: String) { calls.add("ai.begin"); active = true; lastPayload = payload; lastPrompt = prompt }
    override fun onSent() { calls.add("ai.onSent") }
    override fun cancel() { calls.add("ai.cancel"); active = false }
    override fun onNavigationError(message: String) {}
    override fun release() { active = false }
}

private class FakeHost : AutomaticAnswerHost {
    val poster = FakePoster()
    override val main: NavigationMainPoster get() = poster
    val calls = CopyOnWriteArrayList<String>()
    var openedPrompt: String? = null
    var openCount = 0
    override fun accessibilityReady() = true
    override fun otherFeatureBusy() = false
    override fun hasInternet() = true
    override fun screenSize() = Pair(1080, 2400)
    override fun prepareForExtraction() {}
    override fun startExtraction(): Boolean { calls.add("host.startExtraction"); return true }
    override fun cancelExtraction() {}
    override fun openAiMode(prompt: String): AutoSendOutcome { calls.add("host.openAiMode"); openedPrompt = prompt; openCount++; return AutoSendOutcome.SENT }
    override fun prepareForInteraction() { calls.add("host.prepareForInteraction") }
    override fun onFinished() { calls.add("host.onFinished") }
    override fun readUiScreen(w: Int, h: Int): UiScreenRead = UiScreenRead.Unavailable(permissionRevoked = false)
    override fun clickUiTarget(target: ClickTarget, w: Int, h: Int) = ClickOutcome.SERVICE_UNAVAILABLE
    override fun readNavigation(w: Int, h: Int): NavigationRead = NavigationRead.Unavailable
    override fun runNavigationOcr(session: NavigationDetectionController.Session, w: Int, h: Int, done: (NavigationRead) -> Unit) { done(NavigationRead.Unavailable) }
    override fun onNavigationNotice(result: NavigationDetectionResult, manual: Boolean) {}
    override fun onManualUiResult(result: UiInteractionResult) {}
    override fun log(message: String) {}
}

private class E {
    val host = FakeHost()
    lateinit var ai: FakeAiSync
    val engine = AutomaticAnswerEngine(host, { l -> FakeAiSync(l, host.calls).also { ai = it } }) { }
    val s get() = engine.snapshot()
    fun text(n: Int) = "Soal nomor $n: manakah jawaban yang benar untuk kasus $n?\nA. Alpha $n\nB. Bravo $n\nC. Charlie $n\nD. Delta $n"
    fun ok(qid: String, body: String) = AiResponseResult(qid, body, AiProcessStatus.SUCCESS, null, 0L)
    fun begin(n: Int = 1): String { engine.start(); engine.onExtraction(AutoExtractionResult.Success(text(n))); return ai.lastPayload!!.id }
}

fun main(args: Array<String>) {
    val spec = File(args[0]).readText(Charsets.UTF_8).trimEnd('\n', '\r')

    // ================================================================ 1. Prompt default persis
    check("INSTRUCTION identik dengan kalimat spesifikasi", AutoAnswerPrompt.INSTRUCTION == spec, { "const='${AutoAnswerPrompt.INSTRUCTION}' spec='$spec'" })
    val specPayload = spec + "\n\nSoal:\n" + VOLLEY_Q + "\n\nOpsi:\n" +
        "A. Daerah pertahanan dan daerah belakang\nB. Daerah penyerangan dan daerah depan\nC. Daerah serang dan daerah bertahan\nD. Daerah smash dan daerah block"
    val volleyBuilt = AutoAnswerPrompt.build(VOLLEY)
    check("payload contoh volley identik dengan contoh spesifikasi", volleyBuilt.isOk && volleyBuilt.prompt == specPayload, { "\n${volleyBuilt.prompt}\n---\n$specPayload" })
    check("urutan payload: instruksi, soal, opsi", volleyBuilt.prompt.indexOf(spec) == 0 &&
        volleyBuilt.prompt.indexOf("Soal:") < volleyBuilt.prompt.indexOf("Opsi:") && volleyBuilt.prompt.indexOf(VOLLEY_Q) < volleyBuilt.prompt.indexOf("A. Daerah"))
    check("instruksi tidak meminta penjelasan/langkah/link/pertanyaan lanjutan (kontrak tunggal)",
        !AutoAnswerPrompt.INSTRUCTION.contains("jelaskan", true) && !AutoAnswerPrompt.INSTRUCTION.contains("http"))

    // ================================================================ 2/3. Satu payload, semua opsi, jumlah dinamis
    for (n in listOf(2, 3, 4, 5, 6, 9, 12)) {
        val opts = (0 until n).map { "Isi opsi ke-${it + 1}" }
        val b = AutoAnswerPrompt.build(PQ("Soal uji?", opts))
        val optionLines = b.prompt.substringAfter("Opsi:\n").lines()
        check("jumlah opsi dinamis n=$n: semua opsi ada, berurutan, satu prompt", b.isOk && b.optionCount == n && optionLines.size == n &&
            optionLines.withIndex().all { (i, l) -> l == "${'A' + i}. Isi opsi ke-${i + 1}" }, { b.prompt })
    }
    check("opsi lebih dari A-E (J, K, L) tidak dipotong", AutoAnswerPrompt.build(PQ("Q?", (0 until 12).map { "x$it" })).prompt.contains("L. x11"))
    val multi = PQ("Q?", listOf("baris satu\nbaris dua", "  spasi   ganda  "))
    val multiB = AutoAnswerPrompt.build(multi)
    check("teks opsi multiline/spasi dipadatkan jadi satu baris tanpa kehilangan teks", multiB.prompt.endsWith("A. baris satu baris dua\nB. spasi ganda"), { multiB.prompt })
    val unl = AutoAnswerPrompt.build(PQ("Q?", listOf("Kucing", "Anjing"), unlabeled = true))
    check("soal tanpa label: kunci huruf dibuat dari posisi hanya pada prompt", unl.isOk && unl.prompt.endsWith("A. Kucing\nB. Anjing"))
    check("label asli (angka) dipertahankan", AutoAnswerPrompt.build(PQ("Q?", listOf("a", "b"), labels = listOf("1", "2"))).prompt.endsWith("1. a\n2. b"))
    check("soal kosong -> NO_QUESTION", AutoAnswerPrompt.build(PQ("  ", listOf("a", "b"))).status == AutoAnswerPrompt.Status.NO_QUESTION)
    check("opsi < 2 -> NO_OPTIONS, tanpa prompt", AutoAnswerPrompt.build(PQ("Q?", listOf("a"))).let { it.status == AutoAnswerPrompt.Status.NO_OPTIONS && it.prompt.isEmpty() })
    check("opsi tidak diciptakan: jumlah baris opsi = jumlah opsi parser", volleyBuilt.optionCount == VOLLEY.options.size)

    // ================================================================ 4. Pointer independen
    val ptr = AiModePrompt.build("teks ekstraksi terpadu")
    check("Pointer: prompt Stage 9.2 tidak berubah", ptr.prompt == "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\nteks ekstraksi terpadu")
    check("Pointer: tidak memuat instruksi Automatic Answer", !ptr.prompt.contains("Jawab soal berikut") && !ptr.prompt.contains("[Kunci]"))
    check("Automatic Answer: tidak memuat prefix Pointer", !volleyBuilt.prompt.contains("Tolong bantu jawab dan jelaskan"))
    check("RESPONSE_CONFIG hanya untuk Automatic Answer; default Stage 12 tidak berubah",
        AiResponseConfig().minResponseChars == 12 && AiResponseConfig().echoMinChars == 0 && AiResponseConfig().staleDuplicateMinChars == 0 &&
            AutoAnswerPrompt.RESPONSE_CONFIG.minResponseChars == 1)

    // ================================================================ 5-9. Parsing respons
    var r = parse(FISH, "B. Goldfish")
    check("'B. Goldfish' diparse", isAns(r, "Goldfish".let { "B" }) && r.method == AutoAnswerParseMethod.FORMAT_LINE && r.optionIndex == 1, { d(r) })
    r = parse(NUM, "B. 2")
    check("'B. 2' diparse", isAns(r, "B") && r.optionIndex == 1, { d(r) })
    check("'B. 2' lolos Answer Matching (MATCHED, opsi '2')", AutoAnswerResponseParser.resolve(NUM, ai(NUM, "B. 2")).let { it.isMatched && it.matchedOptionLabel == "B" && it.matchedOptionText == "2" }, { "${AutoAnswerResponseParser.resolve(NUM, ai(NUM, "B. 2"))}" })
    check("'B. Goldfish' lolos Answer Matching", AutoAnswerResponseParser.resolve(FISH, ai(FISH, "B. Goldfish")).let { it.isMatched && it.matchedOptionText == "Goldfish" })
    val volleyR = AutoAnswerResponseParser.resolve(VOLLEY, ai(VOLLEY, "C. Daerah serang dan daerah bertahan"))
    check("'C. Daerah serang dan daerah bertahan' MATCHED ke C", volleyR.isMatched && volleyR.matchedOptionLabel == "C", { "$volleyR" })

    for ((name, text) in listOf(
        "whitespace berlebih" to "B.   Goldfish", "whitespace di awal/akhir + baris kosong" to "\n\n   B.   Goldfish   \n\n",
        "huruf kecil" to "b. goldfish", "huruf besar semua" to "B. GOLDFISH", "markdown tebal" to "**B. Goldfish**",
        "kurung" to "(B) Goldfish", "tanda kurung tutup" to "B) Goldfish", "titik dua" to "B: Goldfish", "titik akhir" to "B. Goldfish.",
        "CRLF" to "B. Goldfish\r\n"
    )) {
        r = parse(FISH, text)
        check("variasi format: $name", isAns(r, "B"), { d(r) })
    }

    val longResp = "B. Goldfish\n\nPenjelasan: Goldfish adalah ikan hias air tawar berwarna oranye. Guppy berukuran kecil, Cupang suka bertarung, dan Arwana ikan besar."
    r = parse(FISH, longResp)
    check("respons panjang berpenjelasan: jawaban akhir tetap B", isAns(r, "B"), { d(r) })
    r = parse(FISH, "Tentu! Berikut jawabannya:\n\nB. Goldfish\n\nKarena goldfish berwarna oranye.")
    check("pembuka basa-basi sebelum jawaban: tetap B", isAns(r, "B"), { d(r) })
    r = parse(FISH, "Jawaban yang benar adalah B. Goldfish karena warnanya oranye, sedangkan Guppy dan Cupang berbeda.")
    check("kalimat 'Jawaban yang benar adalah B. ...'", isAns(r, "B") && r.method == AutoAnswerParseMethod.CUE_KEY, { d(r) })
    r = parse(FISH, "Jawaban: B")
    check("'Jawaban: B'", isAns(r, "B"), { d(r) })
    r = parse(FISH, "B")
    check("kunci polos 'B'", isAns(r, "B") && r.method == AutoAnswerParseMethod.BARE_KEY, { d(r) })
    r = parse(FISH, "Jawabannya Goldfish")
    check("hanya isi opsi setelah penanda", isAns(r, "B"), { d(r) })
    r = parse(FISH, "Goldfish")
    check("hanya isi opsi tanpa label (#8)", isAns(r, "B") && r.method == AutoAnswerParseMethod.TEXT_ONLY, { d(r) })
    r = parse(FISH, "goldfish.")
    check("isi opsi tanpa label, beda kapitalisasi + titik", isAns(r, "B"), { d(r) })
    r = parse(NUM, "2")
    check("angka polos = nilai opsi '2' (bukan posisi)", isAns(r, "B"), { d(r) })
    r = parse(FISH, "A. Guppy salah\nB. Goldfish benar\nC. Cupang salah\nD. Arwana salah")
    check("daftar verdict: hanya yang tidak salah", r.status == AutoAnswerParseStatus.AMBIGUOUS || isAns(r, "B"), { d(r) })
    r = parse(FISH, "Jawaban: B. Goldfish\nA. Guppy salah\nC. Cupang salah\nD. Arwana salah")
    check("jawaban + verdict opsi lain 'salah' diabaikan", isAns(r, "B"), { d(r) })

    // link / referensi
    r = parse(FISH, "B. Goldfish\n\nSumber:\nhttps://id.wikipedia.org/wiki/Ikan_mas_koki\n- Kompas.com")
    check("link + bagian Sumber dibuang", isAns(r, "B") && !r.cleaned.contains("http") && !r.cleaned.contains("Kompas"), { d(r) })
    r = parse(FISH, "B. Goldfish [1]\nhttps://en.wikipedia.org/wiki/Goldfish\nLearn more")
    check("sitasi [1] + URL + 'Learn more' dibuang", isAns(r, "B") && !r.cleaned.contains("http"), { d(r) })
    r = parse(FISH, "[Goldfish](https://en.wikipedia.org/wiki/Goldfish)")
    check("markdown link -> teks tautan dipakai", isAns(r, "B") && !r.cleaned.contains("http"), { d(r) })
    r = parse(FISH, "B. Goldfish www.contoh.com/ikan")
    check("URL tanpa skema dibuang dari isi", isAns(r, "B"), { d(r) })
    r = parse(FISH, "Sumber: https://a.com\nB. Goldfish")
    check("header Sumber di baris pertama: baris itu dilewati, jawaban tetap terbaca", isAns(r, "B"), { d(r) })

    // ================================================================ 6/7/10/11. Gagal / ambigu / label tidak tersedia
    for ((name, text) in listOf("kosong" to "", "spasi saja" to "   \n  ", "null-like (hanya tanda)" to "- \n *", "hanya link" to "https://contoh.com/x", "hanya sumber" to "Sumber:\nhttps://a.com")) {
        r = parse(FISH, text)
        check("respons $name -> EMPTY", r.status == AutoAnswerParseStatus.EMPTY, { d(r) })
    }
    check("respons null -> EMPTY", parse(FISH, null).status == AutoAnswerParseStatus.EMPTY)
    r = parse(FISH, "E. Goldfish")
    check("label E tidak tersedia (A-D) -> UNKNOWN_LABEL walau isi cocok opsi", r.status == AutoAnswerParseStatus.UNKNOWN_LABEL && r.optionIndex == null, { d(r) })
    check("label E tidak tersedia: tidak ada opsi terpilih saat resolve", AutoAnswerResponseParser.resolve(FISH, ai(FISH, "E. Goldfish")).let { it.matchStatus == AnswerMatchStatus.NO_MATCH && it.matchedOptionId == null })
    r = parse(FISH, "E")
    check("kunci polos E -> UNKNOWN_LABEL", r.status == AutoAnswerParseStatus.UNKNOWN_LABEL, { d(r) })
    r = parse(FISH, "Jawaban: E")
    check("'Jawaban: E' -> UNKNOWN_LABEL", r.status == AutoAnswerParseStatus.UNKNOWN_LABEL, { d(r) })
    r = parse(FISH, "5. Goldfish")
    check("kunci angka 5 tidak tersedia (label huruf) -> UNKNOWN_LABEL", r.status == AutoAnswerParseStatus.UNKNOWN_LABEL, { d(r) })

    for ((name, text) in listOf(
        "B atau C" to "B atau C", "B dan C" to "B dan C", "B, C" to "B, C", "Jawaban: B atau C" to "Jawaban: B atau C",
        "isi + alternatif" to "B. Goldfish atau C. Cupang", "dua baris berformat" to "B. Goldfish\nC. Cupang",
        "daftar seluruh opsi" to "A. Guppy\nB. Goldfish\nC. Cupang\nD. Arwana",
        "dua penanda berbeda" to "B. Goldfish\n\nJawaban akhir: C",
        "label dan isi bertentangan" to "B. Cupang",
        "ragu-ragu" to "Jawabannya mungkin B", "ragu-ragu berformat" to "Mungkin B. Goldfish",
        "token AMBIGUOUS" to "AMBIGUOUS"
    )) {
        r = parse(FISH, text)
        check("ambigu ditolak: $name", r.status == AutoAnswerParseStatus.AMBIGUOUS && r.optionIndex == null && r.matcherText == null, { d(r) })
        val rr = AutoAnswerResponseParser.resolve(FISH, ai(FISH, text))
        check("ambigu tidak diteruskan ke matching (tidak MATCHED): $name", !rr.isMatched && rr.matchedOptionId == null, { "$rr" })
    }
    for ((name, text) in listOf("CANNOT_DETERMINE" to "CANNOT_DETERMINE", "tidak dapat menentukan" to "Maaf, informasi tidak cukup untuk menentukan jawaban.",
        "cannot determine" to "I cannot determine the answer.")) {
        r = parse(FISH, text)
        check("tidak dapat ditentukan: $name -> CANNOT_DETERMINE (bukan jawaban)", r.status == AutoAnswerParseStatus.CANNOT_DETERMINE && !AutoAnswerResponseParser.resolve(FISH, ai(FISH, text)).isMatched, { d(r) })
    }
    r = parse(FISH, "Saya tidak tahu.")
    check("teks tanpa jawaban -> NO_MATCH", r.status == AutoAnswerParseStatus.NO_MATCH, { d(r) })
    r = parse(FISH, "Jawaban bukan B, melainkan C")
    check("jawaban dinegasi tidak dipilih", r.status != AutoAnswerParseStatus.ANSWER, { d(r) })
    r = parse(FISH, "Menurut saya Guppy atau Goldfish. Keduanya mungkin benar.")
    check("beberapa isi opsi disebut -> tidak dipilih", r.status != AutoAnswerParseStatus.ANSWER, { d(r) })
    r = parse(FISH, "Ikan mas koki yang oranye itu pilihan B, bukan A karena Guppy kecil.")
    check("huruf di dalam penjelasan bukan kunci", r.status != AutoAnswerParseStatus.ANSWER, { d(r) })
    r = parse(FISH, "a. Ikan kecil berwarna-warni\nPenjelasan lain tanpa kunci.")
    check("baris berkunci tapi isi bukan teks opsi -> tidak dipilih", r.status == AutoAnswerParseStatus.AMBIGUOUS, { d(r) })
    r = parse(FISH, "a. Guppy kecil dan berwarna-warni")
    check("kunci + isi diawali teks opsi itu (AI menambah kata) -> tetap A", isAns(r, "A"), { d(r) })

    // Soal tanpa label
    val unlQ = PQ("Hewan apa yang mengeong?", listOf("Kucing", "Anjing", "Burung"), unlabeled = true)
    r = parse(unlQ, "A. Kucing")
    check("soal tanpa label: 'A. Kucing' (kunci prompt) diterima via isi", isAns(r, "A"), { d(r) })
    check("soal tanpa label: Answer Matching MATCHED lewat teks", AutoAnswerResponseParser.resolve(unlQ, ai(unlQ, "A. Kucing")).let { it.isMatched && it.matchedOptionText == "Kucing" }, { "${AutoAnswerResponseParser.resolve(unlQ, ai(unlQ, "A. Kucing"))}" })
    check("soal tanpa label: kunci polos tidak cukup", parse(unlQ, "A").status != AutoAnswerParseStatus.ANSWER)
    check("soal tanpa label: kunci bertentangan dengan isi ditolak", parse(unlQ, "A. Anjing").status == AutoAnswerParseStatus.AMBIGUOUS)

    // Dukungan label non-standar
    val lower = PQ("Q?", listOf("x1", "y2", "z3"), labels = listOf("a", "b", "c"))
    check("label huruf kecil: 'b. y2'", isAns(parse(lower, "b. y2"), "b"))
    val numLab = PQ("Q?", listOf("Merah", "Biru"), labels = listOf("1", "2"))
    check("label angka: '2. Biru'", isAns(parse(numLab, "2. Biru"), "2"))
    check("label angka: bukan pilihan '3. Biru' -> UNKNOWN_LABEL", parse(numLab, "3. Biru").status == AutoAnswerParseStatus.UNKNOWN_LABEL)
    val many = PQ("Q?", (0 until 12).map { "opsi$it" })
    check("12 opsi: 'J. opsi9' diterima", isAns(parse(many, "J. opsi9"), "J"))
    check("12 opsi: 'M. opsi9' tidak tersedia", parse(many, "M. opsi9").status == AutoAnswerParseStatus.UNKNOWN_LABEL)

    // ================================================================ Answer Matching: hanya ANSWER yang diteruskan; respons asli dipertahankan
    val orig = "B. Goldfish\n\nSumber: https://x.com"
    val mr = AutoAnswerResponseParser.resolve(FISH, ai(FISH, orig))
    check("respons asli dipertahankan di hasil, MATCHED, questionId/optionId existing", mr.isMatched && mr.originalAiResponse == orig &&
        mr.questionId == FISH.questionId && mr.matchedOptionId == FISH.options[1].optionId && mr.questionFingerprint == FISH.fingerprint, { "$mr" })
    check("gagal AI (status != SUCCESS) -> INVALID_RESPONSE", AutoAnswerResponseParser.resolve(FISH,
        AiResponseResult(FISH.questionId, "", AiProcessStatus.TIMEOUT, AiFailure.RESPONSE_TIMEOUT, 0L)).matchStatus == AnswerMatchStatus.INVALID_RESPONSE)
    check("respons soal lain (questionId beda) -> QUESTION_ID_MISMATCH", AutoAnswerResponseParser.resolve(FISH,
        AiResponseResult("q-lain", "B. Goldfish", AiProcessStatus.SUCCESS, null, 0L)).matchStatus == AnswerMatchStatus.QUESTION_ID_MISMATCH)
    // Soal sama id tapi opsi berubah -> respons lama (jawaban sesuai soal lama) tidak boleh dipakai lewat stale guard
    val staleR = AutoAnswerResponseParser.stale(FISH, ai(FISH, "B. Goldfish"))
    check("stale(): tidak MATCHED, tanpa opsi", staleR.matchStatus == AnswerMatchStatus.QUESTION_ID_MISMATCH && staleR.matchedOptionId == null)
    val fish2 = PQ("Ikan hias berwarna oranye yang populer di akuarium adalah ....", listOf("Guppy", "Cupang", "Arwana", "Lele"))
    check("opsi berubah -> sidik jari beda", FISH.fingerprint != fish2.fingerprint)

    // ================================================================ Sinkronisasi respons singkat (Stage 12) dengan RESPONSE_CONFIG
    fun runMonitor(cfg: AiResponseConfig, built: AutoAnswerPrompt.Built, answerText: String, prev: Pair<String, Int>? = null): AiResponseResult {
        val validator = AiResponseValidator(cfg)
        val proc = AiProcess("q1", built.prompt, "doc-lama", null)
        val mon = AiResponseMonitor(cfg, validator, proc, 0L, prev, { 123L })
        val page = "Mode AI\n" + built.prompt + "\n" + answerText
        val snap = AiSnapshot("doc-baru", "https://www.google.com/search?udm=50&q=x", built.prompt, true, false, page)
        var last: AiResponseMonitor.Step = AiResponseMonitor.Step.Progress(AiProcessStatus.SENDING)
        for (i in 1..6) {
            last = mon.onSnapshot(snap, i * 1000L)
            if (last is AiResponseMonitor.Step.Done) break
        }
        return (last as? AiResponseMonitor.Step.Done)?.result
            ?: AiResponseResult("q1", "", AiProcessStatus.WAITING_RESPONSE, null, 0L)
    }
    val fishB = AutoAnswerPrompt.build(FISH)
    var mres = runMonitor(AutoAnswerPrompt.RESPONSE_CONFIG, fishB, "B. Goldfish")
    check("monitor + RESPONSE_CONFIG: 'B. Goldfish' (jawaban salinan opsi di prompt) diterima", mres.isSuccess && mres.responseText == "B. Goldfish", { "${mres.status} ${mres.failure} '${mres.responseText}'" })
    val numB = AutoAnswerPrompt.build(NUM)
    mres = runMonitor(AutoAnswerPrompt.RESPONSE_CONFIG, numB, "B. 2")
    check("monitor + RESPONSE_CONFIG: 'B. 2' (4 karakter) diterima", mres.isSuccess && mres.responseText == "B. 2", { "${mres.status} ${mres.failure}" })
    mres = runMonitor(AiResponseConfig(), numB, "B. 2")
    check("(bukti bug sebelum 17.7) konfigurasi default Stage 12 TIDAK menerima 'B. 2'", !mres.isSuccess)
    mres = runMonitor(AutoAnswerPrompt.RESPONSE_CONFIG, numB, "B. 2", prev = AiResponseExtractor.normalize("prompt soal lain") to AiResponseExtractor.normalize("B. 2").hashCode())
    check("monitor + RESPONSE_CONFIG: jawaban pendek sama dengan soal sebelumnya tidak dianggap basi", mres.isSuccess, { "${mres.failure}" })
    mres = runMonitor(AiResponseConfig(), numB, "B. Goldfish dipilih karena sesuai", prev = AiResponseExtractor.normalize("prompt soal lain") to AiResponseExtractor.normalize("B. Goldfish dipilih karena sesuai").hashCode())
    check("default Stage 12 tetap menolak jawaban identik dari prompt lain (perilaku lama utuh)", mres.failure == AiFailure.STALE_RESPONSE, { "${mres.failure}" })
    val echoOnly = "Soal:\n" + FISH.questionText
    mres = runMonitor(AutoAnswerPrompt.RESPONSE_CONFIG, fishB, "xx")
    check("respons 'xx' tidak bermakna lolos sinkronisasi tapi akan ditolak parser", !AutoAnswerResponseParser.parse(FISH, "xx").isAnswer)

    // ================================================================ Integrasi engine (modul 12-16 nyata + host/AI palsu)
    run {
        val e = E()
        val qid = e.begin(1)
        val parsedQ = QuestionParser.parse(e.text(1), 1L, "tmp")
        val expected = AutoAnswerPrompt.build(parsedQ).prompt
        check("engine: prompt yang dibuka di AI Mode = prompt Automatic Answer", e.host.openedPrompt == expected && e.ai.lastPrompt == expected, { "${e.host.openedPrompt}" })
        check("engine: prompt memuat instruksi default + SEMUA opsi sekali (satu permintaan)",
            expected.startsWith(spec) && e.host.openCount == 1 && listOf("A. Alpha 1", "B. Bravo 1", "C. Charlie 1", "D. Delta 1").all { expected.contains(it) })
        check("engine: bukan prompt Pointer", !expected.startsWith("Tolong bantu"))
        e.ai.listener.onResult(e.ok(qid, "B. Bravo 1"))
        check("engine: 'B. Bravo 1' -> MATCHED, lanjut interaksi", e.engine.latestAnswerDecision()?.match?.let { it.isMatched && it.matchedOptionLabel == "B" } == true && e.host.calls.contains("host.prepareForInteraction"), { "${e.engine.latestAnswerDecision()?.match}" })
        Thread.sleep(300)
    }
    for ((name, resp, reason) in listOf(
        Triple("ambigu 'B atau C'", "B atau C", AutoStopReason.MATCH_AMBIGUOUS),
        Triple("dua jawaban", "B. Bravo 1\nC. Charlie 1", AutoStopReason.MATCH_AMBIGUOUS),
        Triple("label tidak tersedia", "E. Alpha 1", AutoStopReason.MATCH_NONE),
        Triple("respons kosong (sukses tapi isi hanya link)", "https://contoh.com", AutoStopReason.MATCH_NONE),
        Triple("tidak dapat ditentukan", "CANNOT_DETERMINE", AutoStopReason.MATCH_AMBIGUOUS),
        Triple("tanpa jawaban", "Hmm, entahlah.", AutoStopReason.MATCH_NONE)
    )) {
        val e = E(); val qid = e.begin(1)
        e.ai.listener.onResult(e.ok(qid, resp))
        check("engine: $name -> berhenti NEEDS_REVIEW, tidak ada interaksi/klik",
            e.s.state == AutoRunState.NEEDS_REVIEW && e.s.stopReason == reason && !e.host.calls.contains("host.prepareForInteraction") &&
                e.engine.latestAnswerDecision()?.match?.matchedOptionId == null, { "state=${e.s.state} reason=${e.s.stopReason} detail=${e.s.detail}" })
        check("engine: $name -> detail memuat kode parser", e.s.detail?.contains(":") == true || reason == AutoStopReason.MATCH_NONE, { "${e.s.detail}" })
    }
    run { // respons lama tidak dipakai pada soal baru
        val e = E()
        val q1 = e.begin(1)
        e.ai.listener.onResult(e.ok("id-soal-lama", "B. Bravo 1"))
        check("engine: respons milik soal lain diabaikan (tetap menunggu)", e.s.phase == AutoPhase.WAITING_AI && e.engine.latestAnswerDecision() == null)
        e.ai.listener.onResult(e.ok(q1, "B. Bravo 1"))
        check("engine: respons soal aktif dipakai", e.engine.latestAnswerDecision()?.match?.isMatched == true)
        Thread.sleep(300)
    }
    run { // stop saat AI memproses -> respons terlambat tidak memicu apa pun
        val e = E(); val qid = e.begin(1)
        e.engine.stop()
        e.ai.listener.onResult(e.ok(qid, "B. Bravo 1"))
        check("engine: respons setelah stop/invalidasi diabaikan (tidak ada keputusan, tidak ada interaksi)",
            e.engine.latestAnswerDecision() == null && !e.host.calls.contains("host.prepareForInteraction"))
    }
    run { // prompt tidak dapat dibentuk
        val q = PQ("  ", listOf("a", "b"))
        check("prompt gagal dibentuk (soal kosong) tidak menghasilkan payload", !AutoAnswerPrompt.build(q).isOk && AutoAnswerPrompt.build(q).prompt.isEmpty())
        check("PROMPT_FAILED punya alasan stop sendiri (masalah)", AutoStopReason.PROMPT_FAILED.isProblem)
    }

    println("Stage 17.7: lulus=$passed gagal=$failed")
    if (failed > 0) System.exit(1)
}
