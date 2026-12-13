package com.ilham.floatingbrowser

import java.util.UUID

/**
 * Stage 13: Question & Option Parser.
 *
 * Mengubah teks hasil ekstraksi Stage 11 (OCR / Accessibility) menjadi pertanyaan + pilihan
 * jawaban terstruktur. Tidak ada dependensi Android di file ini (mudah diuji di JVM).
 *
 * Prinsip: TIDAK MENEBAK. Bila struktur tidak jelas (opsi bolong, label ganda, format campur,
 * struktur ambigu, dsb.) hasilnya INVALID atau NEEDS_REVIEW, dan hanya VALID yang boleh
 * diteruskan ke Stage 12. Pencocokan jawaban / klik / Next berada di luar cakupan.
 */

/** Hasil penilaian parsing. Hanya [VALID] yang boleh diteruskan ke AI Request (Stage 12). */
enum class ParsingStatus { VALID, NEEDS_REVIEW, INVALID }

/** Alasan sebuah hasil tidak VALID (atau catatan yang perlu ditinjau). */
enum class ParseIssue {
    /** Teks kosong. -> INVALID */
    EMPTY_INPUT,
    /** Tidak ada teks pertanyaan sebelum opsi pertama. -> INVALID */
    EMPTY_QUESTION,
    /** Tidak ditemukan daftar opsi yang berurutan. -> INVALID */
    NO_OPTIONS,
    /** Hanya satu penanda opsi ditemukan. -> NEEDS_REVIEW */
    SINGLE_OPTION,
    /** Ada opsi tanpa isi. */
    EMPTY_OPTION,
    /** Label sama muncul lebih dari sekali (mis. dua "B."). */
    DUPLICATE_LABELS,
    /** Dua opsi atau lebih berisi teks yang sama. */
    DUPLICATE_OPTION_TEXT,
    /** Ada penanda opsi di luar urutan (mis. A, B, D tanpa C) -> daftar mungkin terpotong. */
    INCOMPLETE_OPTIONS,
    /** Urutan dimulai bukan dari opsi pertama (mis. B, C, D tanpa A). */
    MISSING_FIRST_OPTION,
    /** Format penanda bercampur (mis. "A." lalu "B)"). */
    MIXED_FORMAT,
    /** Lebih dari satu daftar berurutan saling tumpang tindih (mis. huruf dan angka). */
    AMBIGUOUS_STRUCTURE,
    /** Opsi terakhir terlalu panjang/berparagraf: kemungkinan ada teks UI/lain ikut terbawa. */
    SUSPICIOUS_TRAILING_TEXT,
    /** Teks melebihi batas panjang; dipotong akan merusak opsi, jadi tidak dianggap valid. */
    TOO_LONG
}

/** Satu pilihan jawaban. [position] mulai dari 1 mengikuti urutan sumber. */
class AnswerOption(
    val optionId: String,
    val optionLabel: String,
    val optionText: String,
    val position: Int
) {
    /** Alias kenyamanan (dipakai kode Stage 12). */
    val label: String get() = optionLabel
    val text: String get() = optionText
    /** Opsi tanpa label (Stage 17.5B): label kosong, hanya teks. */
    override fun toString() = if (optionLabel.isEmpty()) optionText else "$optionLabel. $optionText"
}

/**
 * Hasil parsing satu teks hasil ekstraksi. [questionId] adalah ID yang SAMA yang dipakai
 * Stage 12 ([QuestionPayload.id] / [AiResponseResult.questionId]).
 */
class ParsedQuestion(
    val questionId: String,
    val questionText: String,
    val options: List<AnswerOption>,
    val parsingStatus: ParsingStatus,
    val sourceTimestamp: Long,
    /** Teks hasil ekstraksi apa adanya (sudah di-trim) — inilah yang dikirim ke AI. */
    val rawText: String,
    val issues: List<ParseIssue> = emptyList(),
    /** Baris teks UI yang dikenali dan dibuang sebelum parsing (info; tidak memengaruhi status). */
    val removedNoise: List<String> = emptyList(),
    /** Stage 17.5B: skema label opsi yang dipakai sumber ("A", "a", "1", "I", "i", atau "NONE" = tanpa label). */
    val labelScheme: String = ""
) {
    val isValid: Boolean get() = parsingStatus == ParsingStatus.VALID

    /** Opsi tidak berlabel: pencocokan jawaban tidak boleh memakai label huruf/angka. */
    val isUnlabeled: Boolean get() = labelScheme == "NONE"

    /**
     * Stage 17.5B: sidik jari isi soal (teks pertanyaan + label + teks opsi, huruf kecil, spasi diringkas).
     * Hasil pencocokan hanya sah untuk soal dengan sidik jari yang sama; soal/opsi berubah -> sidik jari berubah.
     */
    val fingerprint: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        QuestionParser.fingerprintOf(questionText, options)
    }

    /** Bentuk baku "pertanyaan + opsi"; dipakai untuk uji idempotensi parsing. */
    fun toCanonicalText(): String =
        (listOf(questionText) + options.map { it.toString() }).joinToString("\n")
}

class ParserConfig(
    val minOptions: Int = 2,
    val maxChars: Int = 1_500,
    /** Opsi terakhir dengan lebih banyak baris tak-kosong dari ini dianggap mencurigakan. */
    val maxLastOptionLines: Int = 3,
    val minQuestionChars: Int = 3,
    /** Baris yang cocok PENUH dengan salah satu pola ini dibuang (teks UI). */
    val noiseLinePatterns: List<Regex> = DEFAULT_NOISE,
    /**
     * Stage 17.5B: instruksi UI umum ("Pilih salah satu jawaban", "Klik Next untuk lanjut"). Dibuang hanya bila
     * pertanyaan tetap tersisa; bila tidak, baris itu dianggap isi soal (mis. soal yang memang berbunyi demikian).
     */
    val instructionLinePatterns: List<Regex> = DEFAULT_INSTRUCTIONS,
    /** Baris di bawah opsi terakhir yang dikenali sebagai footer/info (bukan bagian opsi) dipangkas. */
    val trailerLinePatterns: List<Regex> = DEFAULT_TRAILERS,
    /** Batas keras jumlah baris satu opsi (opsi multi-baris yang sah diizinkan sampai batas ini). */
    val maxOptionLinesHard: Int = 8,
    /** Opsi tanpa label: jumlah maksimum opsi dan panjang maksimum tiap baris opsi. */
    val maxUnlabeledOptions: Int = 10,
    val maxUnlabeledLineChars: Int = 120,
    /**
     * Stage 17.6: baris yang hanya berisi label tombol jawaban polos berurutan ("A" "B" "C" "D" "E" atau "1 2 3 4")
     * adalah kontrol UI, bukan isi soal/opsi. Dibuang sebelum parsing; bila hasilnya jadi tidak valid, parsing diulang tanpa membuangnya.
     */
    val stripControlRails: Boolean = true
) {
    companion object {
        private const val ARROWS = "[<>«»‹›→←↑↓▶◀\\s]*"
        private const val NAVWORD = "next|previous|prev|back|submit|skip|finish|continue|" +
            "lanjut|lanjutkan|selanjutnya|berikutnya|sebelumnya|kembali|kirim|selesai|lewati|serahkan|kumpulkan|akhiri|selesaikan"
        private const val NAVFILL = "(?:\\s+(?:question|soal|pertanyaan|page|halaman|quiz|kuis|ujian|test|tes|exam|attempt|percobaan|answers?|jawaban))*"
        val DEFAULT_NOISE: List<Regex> = listOf(
            // Tombol navigasi, termasuk "Next question", "Soal berikutnya", "Simpan & Lanjut", "Submit quiz".
            Regex("(?i)$ARROWS(?:(?:save|simpan)\\s*(?:&|and|dan)?\\s*)?($NAVWORD)$NAVFILL$ARROWS"),
            Regex("(?i)$ARROWS(?:soal|question|pertanyaan|halaman|page)\\s+(?:next|previous|prev|berikutnya|selanjutnya|sebelumnya)$ARROWS"),
            // Penanda kemajuan: "Soal 3 dari 10", "Question 3 of 10", "Halaman 2/5", "3 / 10", "Soal 3".
            Regex("(?i)(soal|question|pertanyaan|halaman|page|slide|step|langkah|no\\.?|nomor|q)\\s*\\d{1,3}\\s*(dari|of|/)\\s*\\d{1,3}"),
            Regex("(?i)(soal|question|pertanyaan|halaman|page|nomor)\\s*\\d{1,3}\\s*[:.]?"),
            // Pewaktu.
            Regex("\\d{1,2}:\\d{2}(:\\d{2})?"),
            Regex("(?i)(sisa\\s+waktu|waktu(\\s+tersisa)?|time(\\s+(left|remaining))?|remaining)\\s*[:=]?\\s*\\d{1,2}(:\\d{2}){0,2}(\\s*(menit|detik|jam|min|mins|minutes?|sec|secs|seconds?|s|m|h))?"),
            // Informasi tambahan: skor / bobot / status jawaban.
            Regex("(?i)(skor|score|poin|points?|bobot|nilai|marks?)\\s*[:=]?\\s*\\d+([.,]\\d+)?(\\s*(/|dari|of)\\s*\\d+([.,]\\d+)?)?"),
            Regex("(?i)\\d+([.,]\\d+)?\\s*(poin|points?|pts|marks?)"),
            Regex("(?i)(belum\\s+dijawab|not\\s+yet\\s+answered|sudah\\s+dijawab|answered|jawaban\\s+tersimpan|answer\\s+saved|tersimpan|saved|wajib(\\s+diisi)?|required)"),
            Regex("(?i)(tandai|flag|bookmark)(\\s+(soal|pertanyaan|question))?")
        )
        /** Instruksi UI umum; hanya dibuang bila pertanyaan tetap tersisa (lihat [instructionLinePatterns]). */
        val DEFAULT_INSTRUCTIONS: List<Regex> = listOf(
            Regex("(?i)(pilih|select|choose|pick)\\s+(salah\\s+satu|satu|one|only\\s+one)(\\s+(jawaban|answer|option|opsi|pilihan))?(\\s+(yang\\s+)?(paling\\s+)?(benar|tepat|correct|best))?\\s*[:.]?"),
            Regex("(?i)(pilih|select|choose|pick)\\s+(the\\s+)?(jawaban|answer|opsi|option|pilihan)(\\s+(yang|that\\s+is))?\\s*(paling\\s+)?(benar|tepat|correct|best|right)?\\s*[:.]?"),
            Regex("(?i)(pilih|select|choose|pick)\\s+(the\\s+)?(correct|best|right)\\s+(answer|option|choice)\\s*[:.]?"),
            Regex("(?i)(select|choose)\\s+one(\\s+of\\s+the\\s+following)?\\s*[:.]?"),
            Regex("(?i)(klik|tekan|ketuk|tap|click|press|gunakan)\\b.*\\b($NAVWORD)\\b.*"),
            Regex("(?i)(jawab|answer)\\s+(semua|all)\\s+(pertanyaan|soal|questions?)\\s*[:.]?"),
            Regex("(?i)(ketuk|tap|klik|click)\\s+(untuk|to)\\s+(memilih|select|choose).*")
        )
        /** Footer / info di bawah opsi terakhir. */
        val DEFAULT_TRAILERS: List<Regex> = listOf(
            Regex("(?i)(©|\\(c\\)|copyright|hak\\s+cipta|all\\s+rights\\s+reserved|powered\\s+by).*"),
            Regex("(?i)(terakhir\\s+disimpan|last\\s+saved|auto-?save\\w*|menyimpan|saving)\\b.*"),
            Regex("(?i)(https?://\\S+|www\\.\\S+)"),
            Regex("(?i)(halaman|page)\\s*\\d{1,3}(\\s*(dari|of|/)\\s*\\d{1,3})?"),
            Regex("(?i)(offline|online|terhubung|connected|tidak\\s+ada\\s+koneksi|no\\s+connection)")
        )
    }
}

object QuestionParser {

    // Skema label: huruf A..Z (besar/kecil), angka 1..20, romawi i..x. Jumlah opsi dinamis (tidak terikat lima).
    private enum class Scheme { UPPER, LOWER, DIGIT, ROMAN_UPPER, ROMAN_LOWER }
    private enum class Style(val regex: Regex) {
        DOT(mk("", "\\.")),
        PAREN_R(mk("", "\\)")),
        PAREN_BOTH(mk("\\(", "\\)")),
        BRACKET(mk("\\[", "\\]")),
        COLON(mk("", ":")),
        /** "Opsi A", "Option B:", "Pilihan 3." (kata penanda di depan label). */
        WORD(Regex("(?<![^\\s])(?i:opsi|option|pilihan|choice)\\s+([A-Za-z]|[0-9]{1,2})(?:\\s*[.):\\-–])?(?=\\s|$)"))
    }

    private class Marker(
        val scheme: Scheme, val style: Style, val ordinal: Int,
        val label: String, val start: Int, val end: Int
    ) {
        val group: Int get() = scheme.ordinal * 10 + style.ordinal
    }

    private val ROMAN_LOWER = listOf("i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x")
    private const val MAX_DIGIT = 20

    private fun mk(open: String, close: String) =
        Regex("(?<![^\\s])$open([A-Za-z]|[0-9]{1,2}|[ivxIVX]{2,4})$close(?=\\s|$)")

    /** Satu token bisa bermakna lebih dari satu skema ("I" = huruf ke-9 atau romawi 1); run berurutan menentukan. */
    private fun interpret(token: String): List<Pair<Scheme, Int>> {
        val c = token[0]
        val out = ArrayList<Pair<Scheme, Int>>(2)
        if (token.length == 1 && c in 'A'..'Z') out.add(Scheme.UPPER to (c - 'A' + 1))
        if (token.length == 1 && c in 'a'..'z') out.add(Scheme.LOWER to (c - 'a' + 1))
        if (c.isDigit()) {
            if (token.length == 2 && c == '0') return emptyList()
            val n = token.toIntOrNull() ?: return emptyList()
            if (n in 1..MAX_DIGIT) out.add(Scheme.DIGIT to n)
            return out
        }
        val low = token.lowercase()
        if (low in ROMAN_LOWER) {
            if (token == low) out.add(Scheme.ROMAN_LOWER to ROMAN_LOWER.indexOf(low) + 1)
            else if (token == token.uppercase()) out.add(Scheme.ROMAN_UPPER to ROMAN_LOWER.indexOf(low) + 1)
        }
        return out
    }

    private fun scan(text: String): List<Marker> {
        val out = ArrayList<Marker>()
        for (style in Style.values()) {
            for (m in style.regex.findAll(text)) {
                val token = m.groupValues[1]
                for ((scheme, ord) in interpret(token)) {
                    out.add(Marker(scheme, style, ord, token, m.range.first, m.range.last + 1))
                }
            }
        }
        // "Opsi A:" -> hanya penanda WORD; penanda "A:" di dalamnya adalah bagian yang sama.
        val words = out.filter { it.style == Style.WORD }
        if (words.isNotEmpty()) out.removeAll { m -> m.style != Style.WORD && words.any { w -> m.start >= w.start && m.end <= w.end } }
        out.sortBy { it.start }
        return out
    }

    /** Run = penanda berurutan ordinal 1,2,3,... dalam satu (skema, gaya), minimal 2. */
    private fun buildRuns(all: List<Marker>): List<List<Marker>> {
        val runs = ArrayList<List<Marker>>()
        for ((_, ms) in all.groupBy { it.group }) {
            for (i in ms.indices) {
                if (ms[i].ordinal != 1) continue
                val run = arrayListOf(ms[i])
                var expected = 2
                for (j in i + 1 until ms.size) {
                    if (ms[j].ordinal == expected && ms[j].start >= run.last().end) { run.add(ms[j]); expected++ }
                }
                if (run.size >= 2) runs.add(run)
            }
        }
        return runs
    }

    private fun tidyLines(s: String): String =
        s.lines().map { it.trim().replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() }
            .joinToString("\n")

    private fun collapse(s: String): String = s.trim().replace(Regex("\\s+"), " ")

    /** Stage 17.5B: sidik jari isi soal, stabil antar proses (FNV-1a 64-bit). */
    fun fingerprintOf(questionText: String, options: List<AnswerOption>): String {
        fun n(x: String) = x.lowercase().replace(Regex("\\s+"), " ").trim()
        val key = n(questionText) + "\u0001" + options.joinToString("\u0002") { n(it.optionLabel) + "\u0003" + n(it.optionText) }
        var h = -0x340d631b7bdddcdbL
        for (ch in key) { h = h xor ch.code.toLong(); h *= 0x100000001b3L }
        return java.lang.Long.toHexString(h)
    }

    private fun schemeName(m: Marker): String = when (m.scheme) {
        Scheme.UPPER -> "A"; Scheme.LOWER -> "a"; Scheme.DIGIT -> "1"; Scheme.ROMAN_UPPER -> "I"; Scheme.ROMAN_LOWER -> "i"
    }

    fun parse(
        raw: String,
        nowMs: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
        cfg: ParserConfig = ParserConfig()
    ): ParsedQuestion {
        // Baris instruksi UI dibuang lebih dulu; bila pertanyaan jadi kosong karenanya, ulangi tanpa membuangnya
        // (soal yang memang berbunyi "Pilih jawaban yang benar" tidak boleh hilang).
        val rails = cfg.stripControlRails
        val withStrip = parseOnce(raw, nowMs, id, cfg, stripInstructions = true, stripRails = rails)
        if (withStrip.issues.contains(ParseIssue.EMPTY_QUESTION) && cfg.instructionLinePatterns.isNotEmpty()) {
            val keep = parseOnce(raw, nowMs, id, cfg, stripInstructions = false, stripRails = rails)
            if (keep.parsingStatus != ParsingStatus.INVALID) return keep
        }
        // Stage 17.6: bila membuang "baris label tombol" membuat soal tidak valid, baris itu mungkin isi soal yang sah (mis. opsi "A", "B").
        if (rails && withStrip.removedNoise.isNotEmpty() && withStrip.parsingStatus == ParsingStatus.INVALID) {
            val keep = parseOnce(raw, nowMs, id, cfg, stripInstructions = true, stripRails = false)
            if (keep.parsingStatus != ParsingStatus.INVALID) return keep
        }
        return withStrip
    }

    /**
     * Stage 17.6: indeks baris (pada [lines]) yang membentuk deretan label tombol jawaban polos. Deretan = baris-baris
     * berurutan (baris kosong dilewati) yang tiap barisnya hanya berisi token polos (huruf tunggal atau angka 1-2 digit,
     * TANPA tanda baca) dan seluruh token membentuk urutan A,B,C,.. / a,b,c,.. / 1,2,3,.. mulai dari yang pertama, minimal 2.
     * Satu huruf yang berdiri sendiri di dalam soal TIDAK dibuang; label berpenanda ("A.", "B)") adalah opsi, bukan tombol.
     */
    internal fun controlRailIndices(lines: List<String>): Set<Int> {
        val out = HashSet<Int>()
        var runIdx = ArrayList<Int>()
        var tokens = ArrayList<String>()
        fun flush() {
            if (tokens.size >= 2 && isOrdinalRun(tokens)) out.addAll(runIdx)
            runIdx = ArrayList(); tokens = ArrayList()
        }
        for ((i, l) in lines.withIndex()) {
            val t = l.trim()
            if (t.isEmpty()) continue
            val parts = t.split(Regex("\\s+"))
            if (parts.all { Regex("^(?:[A-Za-z]|[0-9]{1,2})$").matches(it) }) { runIdx.add(i); tokens.addAll(parts) } else flush()
        }
        flush()
        return out
    }

    private fun isOrdinalRun(tokens: List<String>): Boolean {
        val first = tokens[0]
        val next: (String) -> String? = when {
            first == "A" -> { s: String -> if (s.length == 1 && s[0] in 'A'..'Y') (s[0] + 1).toString() else null }
            first == "a" -> { s: String -> if (s.length == 1 && s[0] in 'a'..'y') (s[0] + 1).toString() else null }
            first == "1" -> { s: String -> s.toIntOrNull()?.let { (it + 1).toString() } }
            else -> return false
        }
        for (k in 1 until tokens.size) if (tokens[k] != next(tokens[k - 1])) return false
        return true
    }

    private fun parseOnce(raw: String, nowMs: Long, id: String, cfg: ParserConfig, stripInstructions: Boolean, stripRails: Boolean = false): ParsedQuestion {
        val issues = LinkedHashSet<ParseIssue>()
        val rawTrim = raw.trim()
        if (rawTrim.isEmpty()) {
            issues.add(ParseIssue.EMPTY_INPUT)
            return ParsedQuestion(id, "", emptyList(), ParsingStatus.INVALID, nowMs, rawTrim, issues.toList())
        }
        if (rawTrim.length > cfg.maxChars) issues.add(ParseIssue.TOO_LONG)

        // 1) Buang baris teks UI (tombol navigasi, kemajuan, pewaktu, skor, instruksi) sebelum parsing.
        val removed = ArrayList<String>()
        val kept = ArrayList<String>()
        for (line in rawTrim.lines()) {
            val t = line.trim()
            val isNoise = t.isNotEmpty() && (cfg.noiseLinePatterns.any { it.matches(t) } ||
                (stripInstructions && cfg.instructionLinePatterns.any { it.matches(t) }))
            if (isNoise) removed.add(t) else kept.add(line.trimEnd())
        }
        if (stripRails) {
            val railIdx = controlRailIndices(kept)
            if (railIdx.isNotEmpty()) {
                val keptNoRail = ArrayList<String>(kept.size)
                for ((i, l) in kept.withIndex()) if (i in railIdx) removed.add(l.trim()) else keptNoRail.add(l)
                kept.clear(); kept.addAll(keptNoRail)
            }
        }
        val text = kept.joinToString("\n").trim()
        if (text.isEmpty()) {
            issues.add(ParseIssue.EMPTY_INPUT)
            return ParsedQuestion(id, "", emptyList(), ParsingStatus.INVALID, nowMs, rawTrim, issues.toList(), removed)
        }

        // 2) Cari penanda dan daftar opsi berurutan.
        val markers = scan(text)
        val runs = buildRuns(markers)

        if (runs.isEmpty()) {
            // Tanpa penanda sama sekali: coba daftar opsi tak berlabel (hanya bila struktur pertanyaan jelas).
            if (markers.isEmpty()) parseUnlabeled(text, cfg)?.let { (q, opts) ->
                return finish(id, q, opts, issues, nowMs, rawTrim, removed, cfg, "NONE")
            }
            diagnoseNoRun(markers, text, issues)
            return finish(id, tidyLines(text), emptyList(), issues, nowMs, rawTrim, removed, cfg, "")
        }

        // Pilih daftar yang dimulai paling akhir (penanda "A." di dalam soal diabaikan); seri -> terpanjang.
        // Daftar bertumpuk (setiap penanda di awal baris) diutamakan atas daftar yang penandanya kebetulan muncul di
        // tengah kalimat ("... Vitamin A." diikuti "B." di baris berikutnya bukan awal daftar).
        fun atLineStart(m: Marker) = m.start == 0 || text[m.start - 1] == '\n'
        val stackedRuns = runs.filter { r -> r.all { atLineStart(it) } }
        val candidates = if (stackedRuns.isNotEmpty()) stackedRuns else runs
        val chosen = candidates.maxWithOrNull(compareBy<List<Marker>>({ it[0].start }, { it.size }))!!
        val first = chosen[0]
        val group = first.group

        // 3) Deteksi ambiguitas / ketidaklengkapan.
        for (r in runs) {
            if (r === chosen) continue
            val disjointBefore = r.last().start < first.start
            if (r[0].group == group) {
                if (disjointBefore && r.size >= 3) issues.add(ParseIssue.AMBIGUOUS_STRUCTURE)
            } else if (!disjointBefore) {
                // "I" bisa huruf ke-9 maupun romawi: run lain yang berhimpit penuh pada posisi sama bukan ambiguitas baru.
                if (!r.all { m -> chosen.any { it.start == m.start } }) issues.add(ParseIssue.AMBIGUOUS_STRUCTURE)
            }
        }
        // Tata letak bertumpuk: semua penanda opsi berada di awal baris. Penanda yang kebetulan muncul di tengah
        // baris (mis. "... vitamin C.") adalah isi opsi, bukan penanda baru.
        val stacked = chosen.all { m -> m.start == 0 || text[m.start - 1] == '\n' }
        for (m in markers) {
            if (m.start <= first.start || chosen.any { it === m }) continue
            if (m.group == group) {
                if (stacked && !(m.start == 0 || text[m.start - 1] == '\n')) continue
                issues.add(if (m.ordinal <= chosen.size) ParseIssue.DUPLICATE_LABELS else ParseIssue.INCOMPLETE_OPTIONS)
            } else if (m.scheme == first.scheme && m.ordinal <= chosen.size + 1) {
                if (stacked && !(m.start == 0 || text[m.start - 1] == '\n')) continue
                issues.add(ParseIssue.MIXED_FORMAT)
            }
        }

        // 4) Bangun opsi. Baris footer/info di bawah opsi terakhir dikenali dan dipangkas (bukan isi opsi).
        val segs = ArrayList<String>(chosen.size)
        for (k in chosen.indices) {
            val end = if (k + 1 < chosen.size) chosen[k + 1].start else text.length
            segs.add(text.substring(chosen[k].end, end))
        }
        val lastLinesAll = segs.last().lines().toMutableList()
        while (lastLinesAll.isNotEmpty()) {
            val t = lastLinesAll.last().trim()
            if (t.isEmpty()) { lastLinesAll.removeAt(lastLinesAll.size - 1); continue }
            if (lastLinesAll.size > 1 && cfg.trailerLinePatterns.any { it.matches(t) }) {
                removed.add(t); lastLinesAll.removeAt(lastLinesAll.size - 1)
            } else break
        }
        segs[segs.size - 1] = lastLinesAll.joinToString("\n")

        val options = ArrayList<AnswerOption>(chosen.size)
        for (k in chosen.indices) {
            val body = collapse(segs[k])
            if (body.isEmpty()) issues.add(ParseIssue.EMPTY_OPTION)
            options.add(AnswerOption("$id:${k + 1}", chosen[k].label, body, k + 1))
        }

        // Opsi multi-baris yang sah diizinkan: batas dinamis mengikuti opsi lain, dengan batas keras.
        fun nonBlank(x: String) = x.lines().count { it.isNotBlank() }
        val others = if (segs.size > 1) segs.dropLast(1).maxOf { nonBlank(it) } else 1
        val allowed = minOf(cfg.maxOptionLinesHard, maxOf(cfg.maxLastOptionLines, others + 1))
        val lastSegment = segs.last()
        val lastLines = nonBlank(lastSegment)
        // Paragraf kedua yang terpisah baris kosong, kecuali opsi lain juga berparagraf, dianggap teks tambahan.
        val gapInLast = Regex("\\n\\s*\\n\\s*\\S").containsMatchIn(lastSegment.trim())
        val gapInOthers = segs.dropLast(1).any { Regex("\\n\\s*\\n\\s*\\S").containsMatchIn(it.trim()) }
        if (lastLines > allowed || (gapInLast && !gapInOthers)) issues.add(ParseIssue.SUSPICIOUS_TRAILING_TEXT)
        if (options.map { it.optionText.lowercase() }.toSet().size < options.size) {
            issues.add(ParseIssue.DUPLICATE_OPTION_TEXT)
        }

        val question = tidyLines(text.substring(0, first.start))
        return finish(id, question, options, issues, nowMs, rawTrim, removed, cfg, schemeName(first))
    }

    /**
     * Opsi tanpa label: baris-baris SETELAH baris pertanyaan terakhir (berakhiran '?', ':' atau elipsis). Hanya dipakai
     * bila 2..[ParserConfig.maxUnlabeledOptions] baris pendek menyusul, supaya paragraf biasa tidak dianggap soal.
     * Opsi multi-baris tanpa label tidak dapat dipisahkan dengan pasti, jadi baris panjang menggagalkan jalur ini.
     */
    private fun parseUnlabeled(text: String, cfg: ParserConfig): Pair<String, List<AnswerOption>>? {
        val lines = text.lines().map { collapse(it) }.filter { it.isNotEmpty() }
        if (lines.size < 3) return null
        fun terminator(l: String) = l.endsWith("?") || l.endsWith("？") || l.endsWith(":") || l.endsWith("…") || l.endsWith("...")
        var qEnd = -1
        for (i in 0 until lines.size - 2) if (terminator(lines[i])) qEnd = i
        if (qEnd < 0) return null
        val optLines = lines.drop(qEnd + 1)
        if (optLines.size < 2 || optLines.size > cfg.maxUnlabeledOptions) return null
        if (optLines.any { it.length > cfg.maxUnlabeledLineChars || terminator(it) && it.length > 40 }) return null
        if (optLines.map { it.lowercase() }.toSet().size < optLines.size) return null
        val q = lines.subList(0, qEnd + 1).joinToString("\n")
        // Id opsi diisi di finish() bila perlu; di sini dibuat dari posisi (id soal ditambahkan pemanggil).
        return q to optLines.mapIndexed { k, t -> AnswerOption("", "", t, k + 1) }
    }

    /** Tidak ada daftar berurutan: tentukan alasan paling informatif (tanpa menebak opsi). */
    private fun diagnoseNoRun(markers: List<Marker>, text: String, issues: MutableSet<ParseIssue>) {
        var specific = false
        for (scheme in Scheme.values()) {
            val ms = markers.filter { it.scheme == scheme }
            // Format campur: ordinal 1,2,.. berurutan bila gaya diabaikan.
            var expected = 1
            for (m in ms) if (m.ordinal == expected) expected++
            if (expected > 2) { issues.add(ParseIssue.MIXED_FORMAT); specific = true; continue }
            // Mulai bukan dari pertama: ada ordinal o dan o+1 berurutan di gaya yang sama, o > 1.
            for ((_, g) in ms.groupBy { it.style }) {
                val ords = g.map { it.ordinal }
                if (ords.any { o -> o > 1 && ords.indexOf(o) >= 0 && ords.lastIndexOf(o + 1) > ords.indexOf(o) }) {
                    issues.add(ParseIssue.MISSING_FIRST_OPTION); specific = true
                }
            }
        }
        if (!specific) {
            val lone = markers.any { it.ordinal == 1 && (it.start == 0 || text[it.start - 1] == '\n') }
            issues.add(if (lone) ParseIssue.SINGLE_OPTION else ParseIssue.NO_OPTIONS)
        }
        if (specific) issues.add(ParseIssue.NO_OPTIONS)
    }

    private fun finish(
        id: String, question: String, optionsIn: List<AnswerOption>,
        issues: MutableSet<ParseIssue>, nowMs: Long, raw: String,
        removed: List<String>, cfg: ParserConfig, scheme: String
    ): ParsedQuestion {
        // Opsi tak berlabel dibuat tanpa id soal; beri id di sini.
        val options = optionsIn.map { if (it.optionId.isEmpty()) AnswerOption("$id:${it.position}", it.optionLabel, it.optionText, it.position) else it }
        if (options.isNotEmpty()) {
            if (question.count { !it.isWhitespace() } < cfg.minQuestionChars) issues.add(ParseIssue.EMPTY_QUESTION)
            if (options.size < cfg.minOptions) issues.add(ParseIssue.NO_OPTIONS)
        }
        val invalid = issues.any {
            it == ParseIssue.EMPTY_INPUT || it == ParseIssue.EMPTY_QUESTION || it == ParseIssue.NO_OPTIONS
        }
        val status = when {
            invalid -> ParsingStatus.INVALID
            issues.isNotEmpty() -> ParsingStatus.NEEDS_REVIEW
            else -> ParsingStatus.VALID
        }
        return ParsedQuestion(id, question, options, status, nowMs, raw, issues.toList(), removed, scheme)
    }
}
