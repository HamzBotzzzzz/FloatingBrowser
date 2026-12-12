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
    override fun toString() = "$optionLabel. $optionText"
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
    val removedNoise: List<String> = emptyList()
) {
    val isValid: Boolean get() = parsingStatus == ParsingStatus.VALID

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
    val noiseLinePatterns: List<Regex> = DEFAULT_NOISE
) {
    companion object {
        private const val ARROWS = "[<>«»‹›→←↑↓▶◀\\s]*"
        val DEFAULT_NOISE: List<Regex> = listOf(
            Regex("(?i)$ARROWS(next|previous|prev|back|submit|skip|finish|continue|" +
                "lanjut|lanjutkan|selanjutnya|berikutnya|sebelumnya|kembali|kirim|selesai|lewati)$ARROWS"),
            Regex("(?i)(soal|question|no\\.?|nomor)\\s*\\d{1,3}\\s*(dari|of|/)\\s*\\d{1,3}"),
            Regex("\\d{1,2}:\\d{2}(:\\d{2})?")
        )
    }
}

object QuestionParser {

    private enum class Scheme { UPPER, LOWER, DIGIT, ROMAN_UPPER, ROMAN_LOWER }
    private enum class Style(val regex: Regex) {
        DOT(mk("", "\\.")),
        PAREN_R(mk("", "\\)")),
        PAREN_BOTH(mk("\\(", "\\)")),
        BRACKET(mk("\\[", "\\]")),
        COLON(mk("", ":"))
    }

    private class Marker(
        val scheme: Scheme, val style: Style, val ordinal: Int,
        val label: String, val start: Int, val end: Int
    ) {
        val group: Int get() = scheme.ordinal * 10 + style.ordinal
    }

    private val ROMAN_LOWER = listOf("i", "ii", "iii", "iv", "v", "vi", "vii", "viii")

    private fun mk(open: String, close: String) =
        Regex("(?<![^\\s])$open([A-Ha-h]|[0-9]{1,2}|[ivxIVX]{1,4})$close(?=\\s|$)")

    /** Satu token bisa bermakna lebih dari satu skema (mis. "1" hanya DIGIT; "i" hanya romawi). */
    private fun interpret(token: String): List<Pair<Scheme, Int>> {
        val c = token[0]
        return when {
            token.length == 1 && c in 'A'..'H' -> listOf(Scheme.UPPER to (c - 'A' + 1))
            token.length == 1 && c in 'a'..'h' -> listOf(Scheme.LOWER to (c - 'a' + 1))
            c.isDigit() -> {
                if (token.length == 2 && c == '0') return emptyList()
                val n = token.toIntOrNull() ?: return emptyList()
                if (n in 1..10) listOf(Scheme.DIGIT to n) else emptyList()
            }
            token == token.lowercase() && token in ROMAN_LOWER ->
                listOf(Scheme.ROMAN_LOWER to ROMAN_LOWER.indexOf(token) + 1)
            token == token.uppercase() && token.lowercase() in ROMAN_LOWER ->
                listOf(Scheme.ROMAN_UPPER to ROMAN_LOWER.indexOf(token.lowercase()) + 1)
            else -> emptyList()
        }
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
                    if (ms[j].ordinal == expected) { run.add(ms[j]); expected++ }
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

    fun parse(
        raw: String,
        nowMs: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
        cfg: ParserConfig = ParserConfig()
    ): ParsedQuestion {
        val issues = LinkedHashSet<ParseIssue>()
        val rawTrim = raw.trim()
        if (rawTrim.isEmpty()) {
            issues.add(ParseIssue.EMPTY_INPUT)
            return ParsedQuestion(id, "", emptyList(), ParsingStatus.INVALID, nowMs, rawTrim, issues.toList())
        }
        if (rawTrim.length > cfg.maxChars) issues.add(ParseIssue.TOO_LONG)

        // 1) Buang baris teks UI yang dikenali (Stage 11 sudah menyaring; ini lapisan tambahan).
        val removed = ArrayList<String>()
        val kept = ArrayList<String>()
        for (line in rawTrim.lines()) {
            val t = line.trim()
            if (t.isNotEmpty() && cfg.noiseLinePatterns.any { it.matches(t) }) removed.add(t) else kept.add(line.trimEnd())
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
            diagnoseNoRun(markers, text, issues)
            return finish(id, tidyLines(text), emptyList(), issues, nowMs, rawTrim, removed, cfg)
        }

        // Pilih daftar yang dimulai paling akhir (penanda "A." di dalam soal diabaikan); seri -> terpanjang.
        val chosen = runs.maxWithOrNull(compareBy<List<Marker>>({ it[0].start }, { it.size }))!!
        val first = chosen[0]
        val group = first.group

        // 3) Deteksi ambiguitas / ketidaklengkapan.
        for (r in runs) {
            if (r === chosen) continue
            val disjointBefore = r.last().start < first.start
            if (r[0].group == group) {
                if (disjointBefore && r.size >= 3) issues.add(ParseIssue.AMBIGUOUS_STRUCTURE)
            } else if (!disjointBefore) {
                issues.add(ParseIssue.AMBIGUOUS_STRUCTURE)
            }
        }
        for (m in markers) {
            if (m.start <= first.start || chosen.any { it === m }) continue
            if (m.group == group) {
                issues.add(if (m.ordinal <= chosen.size) ParseIssue.DUPLICATE_LABELS else ParseIssue.INCOMPLETE_OPTIONS)
            } else if (m.scheme == first.scheme && m.ordinal <= chosen.size + 1) {
                issues.add(ParseIssue.MIXED_FORMAT)
            }
        }

        // 4) Bangun opsi sesuai urutan sumber.
        val options = ArrayList<AnswerOption>(chosen.size)
        var lastSegment = ""
        for (k in chosen.indices) {
            val end = if (k + 1 < chosen.size) chosen[k + 1].start else text.length
            val seg = text.substring(chosen[k].end, end)
            val body = collapse(seg)
            if (body.isEmpty()) issues.add(ParseIssue.EMPTY_OPTION)
            options.add(AnswerOption("$id:${k + 1}", chosen[k].label, body, k + 1))
            if (k == chosen.size - 1) lastSegment = seg
        }
        val lastLines = lastSegment.lines().count { it.isNotBlank() }
        val blankGap = Regex("\\n\\s*\\n\\s*\\S").containsMatchIn(lastSegment.trim())
        if (lastLines > cfg.maxLastOptionLines || blankGap) issues.add(ParseIssue.SUSPICIOUS_TRAILING_TEXT)
        if (options.map { it.optionText.lowercase() }.toSet().size < options.size) {
            issues.add(ParseIssue.DUPLICATE_OPTION_TEXT)
        }

        val question = tidyLines(text.substring(0, first.start))
        return finish(id, question, options, issues, nowMs, rawTrim, removed, cfg)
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
        id: String, question: String, options: List<AnswerOption>,
        issues: MutableSet<ParseIssue>, nowMs: Long, raw: String,
        removed: List<String>, cfg: ParserConfig
    ): ParsedQuestion {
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
        return ParsedQuestion(id, question, options, status, nowMs, raw, issues.toList(), removed)
    }
}
