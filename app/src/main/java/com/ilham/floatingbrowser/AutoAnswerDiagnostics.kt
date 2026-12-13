package com.ilham.floatingbrowser

/**
 * Stage 17.7.1: diagnosis kegagalan Automatic Answer dari ekstraksi sampai pencocokan (Kotlin murni).
 *
 * Tujuan: membedakan penyebab kegagalan dan menyediakan satu baris log ringkas (soal, opsi, respons mentah, kandidat parser,
 * hasil pencocokan, alasan). Tidak ditampilkan di UI utama (UI hanya memakai kode singkat di `detail`); tidak disimpan ke
 * penyimpanan apa pun, hanya dikirim ke `host.log` yang sudah ada dan dipotong agar ringkas.
 */
enum class AutoAnswerFailureCode {
    /** Soal/opsi tidak dapat diekstrak atau prompt tidak dapat dibentuk. */
    EXTRACTION_FAILED,
    /** Respons AI kosong / tidak mengandung jawaban yang dapat diurai. */
    PARSE_FAILED,
    /** Jawaban ada, tetapi isinya tidak cocok dengan opsi mana pun. */
    NO_MATCH,
    /** Lebih dari satu kemungkinan, atau label dan isi saling bertentangan. */
    AMBIGUOUS,
    /** Kunci jawaban tidak tersedia pada soal aktif. */
    INVALID_LABEL,
    /** AI menyatakan tidak dapat menentukan jawaban. */
    CANNOT_DETERMINE
}

object AutoAnswerDiagnostics {
    /** Kode kegagalan untuk hasil parser; null bila parser menghasilkan jawaban (ANSWER). */
    fun codeOf(p: AutoAnswerParse): AutoAnswerFailureCode? = when (p.status) {
        AutoAnswerParseStatus.ANSWER -> null
        AutoAnswerParseStatus.EMPTY -> AutoAnswerFailureCode.PARSE_FAILED
        AutoAnswerParseStatus.CANNOT_DETERMINE -> AutoAnswerFailureCode.CANNOT_DETERMINE
        AutoAnswerParseStatus.UNKNOWN_LABEL -> AutoAnswerFailureCode.INVALID_LABEL
        AutoAnswerParseStatus.AMBIGUOUS ->
            // Label ada tetapi isi tidak sama dengan opsi mana pun = tidak cocok, bukan ambigu.
            if (p.notes.any { it.startsWith("content_mismatch:") } && p.notes.none { it.startsWith("label_text_conflict:") || it.startsWith("multiple_") })
                AutoAnswerFailureCode.NO_MATCH else AutoAnswerFailureCode.AMBIGUOUS
        AutoAnswerParseStatus.NO_MATCH ->
            if ("options_unavailable" in p.notes) AutoAnswerFailureCode.EXTRACTION_FAILED else AutoAnswerFailureCode.PARSE_FAILED
    }

    /** Kode untuk berhentinya batch pada tahap sebelum pencocokan (ekstraksi / pembentukan prompt / parsing soal). */
    fun codeOf(reason: AutoStopReason): AutoAnswerFailureCode? = when (reason) {
        AutoStopReason.EXTRACTION_FAILED, AutoStopReason.EXTRACTION_TIMEOUT,
        AutoStopReason.PARSE_INVALID, AutoStopReason.PARSE_NEEDS_REVIEW, AutoStopReason.PROMPT_FAILED -> AutoAnswerFailureCode.EXTRACTION_FAILED
        AutoStopReason.MATCH_AMBIGUOUS -> AutoAnswerFailureCode.AMBIGUOUS
        AutoStopReason.MATCH_NONE -> AutoAnswerFailureCode.NO_MATCH
        else -> null
    }

    private fun clip(s: String?, max: Int): String {
        val t = (s ?: "").replace(Regex("\\s+"), " ").trim()
        return if (t.length <= max) t else t.substring(0, max) + "~"
    }

    /**
     * Satu baris log diagnosis. Dibatasi: soal 100 karakter, tiap opsi 40, respons mentah 240. Dipanggil hanya saat
     * pencocokan gagal; tidak dipanggil untuk jawaban yang berhasil.
     */
    fun report(parsed: ParsedQuestion, rawResponse: String?, p: AutoAnswerParse, match: AnswerMatchResult): String {
        val keys = AutoAnswerPrompt.keysOf(parsed)
        val opts = parsed.options.mapIndexed { i, o -> "${keys[i]}=${clip(o.optionText, 40)}" }.joinToString(" | ")
        val code = codeOf(p) ?: match.matchStatus.name
        return "Auto diag: code=$code match=${match.matchStatus} parser=${p.status}/${p.method} candidate=${p.key ?: "-"} " +
            "notes=${p.notes} labeled=${!parsed.isUnlabeled} q='${clip(parsed.questionText, 100)}' opts=[$opts] raw='${clip(rawResponse, 240)}'"
    }
}
