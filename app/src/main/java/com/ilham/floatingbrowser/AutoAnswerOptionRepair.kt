package com.ilham.floatingbrowser

/**
 * Stage 17.7.1: perbaikan struktur opsi KHUSUS Automatic Answer (Kotlin murni). Pointer tidak memakai berkas ini;
 * [QuestionParser] (Stage 13/17.6) tidak diubah.
 *
 * Masalah nyata (soal nomor 3, label A, B, C, E): tombol label polos ("A" "B" "C" "E") tidak berurutan penuh sehingga tidak
 * dikenali sebagai rel kontrol dan ikut menjadi OPSI. Daftar opsi menjadi "A, Goldfish and crab, B, Goldfish and cuttlefish, ..."
 * dan kunci pada prompt bergeser (opsi ke-2 = "Goldfish and crab" berkunci B). Jawaban AI "B. Goldfish and cuttlefish" lalu
 * dinilai bertentangan (label B != isi) dan batch berhenti AMBIGUOUS.
 *
 * Perbaikan hanya menata ulang opsi yang JELAS rusak; selain itu soal dikembalikan apa adanya:
 *  - Pola X, berselang-seling:  [label, isi, label, isi, ...]
 *  - Pola Y, rel lalu isi:      [label, label, ..., isi, isi, ...]
 *  - Pola Z, opsi terakhir menelan label berikutnya yang melompat ("... E. crowded")
 * Label harus huruf/angka tunggal yang MENAIK ketat (boleh melompat, mis. A B C E), isi bukan label, dan jumlah isi sama
 * dengan jumlah label. Satu sisa baris di ujung (mis. judul "Jawaban" dari halaman) boleh dibuang. Isi opsi tidak diubah.
 */
object AutoAnswerOptionRepair {
    private val TOKEN = Regex("^\\(?([A-Za-z]|\\d{1,2})[.):]?$")
    private val TRAILING_LABEL = Regex("^(.*?)\\s+([A-Z])[.)]\\s+(\\S.*)$", RegexOption.DOT_MATCHES_ALL)

    private fun tokenOf(text: String): String? = TOKEN.matchEntire(text.trim())?.groupValues?.get(1)

    private fun ascending(tokens: List<String>): Boolean {
        if (tokens.size < 2) return false
        val digits = tokens.all { it[0].isDigit() }
        val letters = tokens.all { it.length == 1 && it[0].isLetter() }
        if (!digits && !letters) return false
        val keys = tokens.map { if (digits) it.toInt() else it.uppercase()[0].code }
        return keys.zipWithNext().all { (a, b) -> b > a }
    }

    private fun rebuild(
        p: ParsedQuestion, labels: List<String>, texts: List<String>, scheme: String,
        status: ParsingStatus = p.parsingStatus, issues: List<ParseIssue> = p.issues
    ): ParsedQuestion {
        val opts = labels.indices.map { AnswerOption("${p.questionId}:${it + 1}", labels[it], texts[it].trim(), it + 1) }
        return ParsedQuestion(p.questionId, p.questionText, opts, status, p.sourceTimestamp, p.rawText, issues, p.removedNoise, scheme)
    }

    /** Hasil perbaikan; sama persis ([parsed] itu sendiri) bila tidak ada yang perlu diperbaiki. */
    fun repair(p: ParsedQuestion): ParsedQuestion {
        val o = p.options
        if (p.isUnlabeled && o.size >= 4) {
            val toks = o.map { tokenOf(it.optionText) }
            // Pola X: label, isi, label, isi, ...
            run {
                var k = 0
                val labels = ArrayList<String>(); val texts = ArrayList<String>()
                while (2 * k + 1 < o.size && toks[2 * k] != null && toks[2 * k + 1] == null) {
                    labels.add(toks[2 * k]!!); texts.add(o[2 * k + 1].optionText); k++
                }
                val tail = o.size - 2 * k
                if (k >= 2 && tail <= 1 && ascending(labels)) return rebuild(p, labels, texts, if (labels[0][0].isDigit()) "1" else "A")
            }
            // Pola Y: rel label dulu, lalu isi
            run {
                var k = 0
                while (k < o.size && toks[k] != null) k++
                val labels = toks.take(k).map { it!! }
                val rest = o.drop(k)
                if (k >= 2 && rest.size >= k && rest.size - k <= 1 && rest.take(k).all { tokenOf(it.optionText) == null } && ascending(labels)) {
                    return rebuild(p, labels, rest.take(k).map { it.optionText }, if (labels[0][0].isDigit()) "1" else "A")
                }
            }
            return p
        }
        // Pola Z: opsi berlabel huruf, opsi terakhir menelan label berikutnya yang melompat (mis. "... E. crowded").
        if (!p.isUnlabeled && o.size >= 2 && o.all { it.optionLabel.length == 1 && it.optionLabel[0].isUpperCase() }) {
            val last = o.last()
            val m = TRAILING_LABEL.matchEntire(last.optionText.trim())
            if (m != null) {
                val nl = m.groupValues[2]
                if (nl[0] > last.optionLabel[0] && m.groupValues[1].isNotBlank()) {
                    val labels = o.map { it.optionLabel } + nl
                    val texts = o.dropLast(1).map { it.optionText } + m.groupValues[1] + m.groupValues[3]
                    // Satu-satunya catatan parser adalah label yang melompat (INCOMPLETE_OPTIONS) dan lompatan itu kini terisi:
                    // status VALID dipulihkan. Catatan lain (mis. teks sisa mencurigakan) tetap membuat soal perlu ditinjau.
                    val onlyGap = p.parsingStatus == ParsingStatus.NEEDS_REVIEW && p.issues.isNotEmpty() && p.issues.all { it == ParseIssue.INCOMPLETE_OPTIONS }
                    return rebuild(p, labels, texts, p.labelScheme,
                        if (onlyGap) ParsingStatus.VALID else p.parsingStatus, p.issues.filter { it != ParseIssue.INCOMPLETE_OPTIONS })
                }
            }
        }
        return p
    }
}
