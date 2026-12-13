package com.ilham.floatingbrowser

/**
 * Stage 17.7 / 17.7.1: parser respons AI khusus Automatic Answer (Kotlin murni).
 *
 * Posisi dalam alur:
 *   Prompt Builder ([AutoAnswerPrompt]) -> AI Provider (Stage 12) -> **parser ini** -> Answer Matching (Stage 15)
 *   -> Option-to-Control Association -> UI Interaction.
 *
 * Kontrak respons: satu baris "[Kunci]. [Isi jawaban]" (mis. "B. Goldfish", "B. 2"). Parser ini
 *  1. membersihkan link/sumber/markdown,
 *  2. mencari jawaban akhir (format kontrak lebih dulu; lalu penanda "Jawaban: ..."; lalu baris berkunci; lalu isi opsi saja),
 *  3. memvalidasi kunci terhadap opsi yang BENAR-BENAR ada pada soal aktif dan mencocokkan isi jawaban dengan teks opsi,
 *  4. menolak (tanpa menebak) bila kosong, tidak ada jawaban, label tidak tersedia, atau lebih dari satu kandidat.
 *
 * Hanya status [AutoAnswerParseStatus.ANSWER] yang diteruskan ke [AnswerMatcher] ([resolve]); status lain tidak pernah
 * menjadi pilihan jawaban dan tidak pernah memicu klik. Parser tidak memakai hasil soal lain: seluruh keputusan hanya
 * berdasarkan [ParsedQuestion] yang diberikan.
 */
enum class AutoAnswerParseStatus {
    /** Tepat satu opsi teridentifikasi dan konsisten. */
    ANSWER,
    /** Respons kosong (atau hanya link/sumber). */
    EMPTY,
    /** AI menyatakan tidak dapat menentukan jawaban. */
    CANNOT_DETERMINE,
    /** Lebih dari satu opsi, kunci/isi saling bertentangan, ragu-ragu, atau jawaban dengan pernyataan "tidak dapat menentukan". */
    AMBIGUOUS,
    /** Kunci jawaban tidak ada pada soal aktif. */
    UNKNOWN_LABEL,
    /** Ada teks tetapi tidak ada jawaban yang dapat dipastikan / tidak cocok dengan opsi mana pun. */
    NO_MATCH
}

enum class AutoAnswerParseMethod { FORMAT_LINE, BARE_KEY, CUE_KEY, KEY_LINE, TEXT_ONLY, NONE }

class AutoAnswerParse(
    val status: AutoAnswerParseStatus,
    val method: AutoAnswerParseMethod,
    /** Indeks pada [ParsedQuestion.options]; hanya terisi bila [status] == ANSWER. */
    val optionIndex: Int?,
    val key: String?,
    /** Teks baku yang diteruskan ke Answer Matching (hanya ANSWER). */
    val matcherText: String?,
    /** Kode alasan singkat untuk log/diagnosis. */
    val notes: List<String>,
    /** Respons setelah pembersihan (link/sumber dibuang). */
    val cleaned: String
) {
    val isAnswer: Boolean get() = status == AutoAnswerParseStatus.ANSWER
    override fun toString() = "AutoAnswerParse[$status ${key ?: "-"} $method notes=$notes]"
}

object AutoAnswerResponseParser {

    // ------------------------------------------------------------------ pola

    private val MD_LINK = Regex("\\[([^\\]]*)]\\((?:https?://|www\\.)[^)]*\\)")
    private val URL = Regex("(?:https?://|www\\.)\\S+")
    private val CITE = Regex("(?<=\\S)\\[\\d{1,3}]")
    private val SOURCE_HEADER = Regex(
        "(?i)^[\\s\\-*#>]*(?:sumber|sources?|referensi|references?|tautan|link|baca\\s+(?:selengkapnya|lebih\\s+lanjut)|" +
            "lihat\\s+(?:juga|selengkapnya)|pelajari\\s+lebih\\s+lanjut|learn\\s+more)\\b.*"
    )
    private val EMPTY_LINE = Regex("^[\\s\\-*\u2022\u00b7>|_.]*$")
    private val STATUS_TOKEN = Regex("(?i)^[\\s*\"'\\[(]*(AMBIGUOUS|CANNOT[_ ]DETERMINE)[\\s*\"'\\])!.:]*$")

    private val KEYLINE = Regex("^[\\s\"\u201c'(\\[]*([A-Za-z0-9]{1,4})\\s*[.)\\]:]+(?:\\s+|$)(.*)$")
    private val BARE = Regex("^[\\s\"\u201c'(\\[]*([A-Za-z0-9]{1,4})[\\s)\\].:\"\u201d']*$")
    private val MULTI_LABEL = Regex(
        "^[\\s\"\u201c'(\\[]*([A-Za-z0-9]{1,2})[)\\].]*\\s*(?:,|/|&|\\bdan\\b|\\batau\\b|\\band\\b|\\bor\\b)\\s*\\(?([A-Za-z0-9]{1,2})(?![A-Za-z0-9])"
    )
    private val CONNECTOR = Regex("(?i)^\\s*(?:,|/|&|\\bdan\\b|\\batau\\b|\\band\\b|\\bor\\b)\\s*")
    private val CUE = Regex(
        "(?i)(?:jawaban(?:nya)?(?:\\s+(?:akhir|final|yang\\s+(?:paling\\s+)?(?:benar|tepat)))?|kunci(?:\\s+jawaban)?|" +
            "final\\s+answer|the\\s+(?:correct\\s+)?answer|correct\\s+answer|answer|" +
            "pilihan\\s+(?:yang\\s+)?(?:benar|tepat)|opsi\\s+(?:yang\\s+)?(?:benar|tepat))\\b" +
            "\\s*(?:adalah|ialah|yaitu|is|are|=|:|->|\u2192|\u2013|\u2014|-)?\\s*"
    )
    private val TOKEN_AT_START = Regex("^([A-Za-z0-9]{1,4})(?![A-Za-z0-9])")
    private val NEG = Regex(
        "(?i)\\b(salah|incorrect|wrong|bukan|tidak\\s+benar|tidak\\s+tepat|not\\s+correct|keliru|false)\\b|[\u2717\u274c\u2718\u00d7]"
    )
    private val NEG_START = Regex("(?i)^(?:bukan|not|tidak|non)\\b")
    private val HEDGE = Regex(
        "(?i)\\b(mungkin|kemungkinan|sepertinya|tampaknya|probably|likely|might|perhaps|possibly|maybe|i\\s+think|saya\\s+kira|sepertinya)\\b"
    )
    private val HEDGE_START = Regex("(?i)^\\s*(?:mungkin|kemungkinan|sepertinya|tampaknya|probably|likely|maybe|perhaps|possibly)\\b")
    private val DECLINE = Regex(
        "(?i)(tidak\\s+(?:dapat|bisa)\\s+(?:di)?tentukan|tidak\\s+(?:dapat|bisa)\\s+menentukan|tidak\\s+cukup\\s+informasi|" +
            "informasi\\s+(?:yang\\s+(?:diberikan|tersedia)\\s+)?(?:tidak|kurang)\\s+cukup|belum\\s+cukup\\s+informasi|" +
            "cannot\\s+determine|can'?t\\s+determine|not\\s+enough\\s+information|insufficient\\s+information|" +
            "unable\\s+to\\s+(?:answer|determine)|tidak\\s+ada\\s+(?:satu(?:pun)?\\s+)?(?:opsi|pilihan)\\s+(?:yang\\s+)?(?:benar|tepat)|" +
            "tidak\\s+ada\\s+jawaban\\s+yang\\s+(?:benar|tepat)|none\\s+of\\s+the\\s+(?:above|options))"
    )
    private val PHRASE_CUT = Regex("(?i)\\s+(?:karena|because|since|sebab|dimana|di mana|yaitu|which)\\b|\\s[\u2014\u2013]\\s|\\s*\\(|[.;!?](?:\\s|$)")

    /**
     * Stage 17.7.1: kalimat percakapan lanjutan yang kadang ditambahkan AI ("Apakah Anda ingin melanjutkan ke soal nomor 6 ...?",
     * "Silakan kirim soal selanjutnya"). Bukan jawaban dan bukan kandidat jawaban; dibuang sebelum penguraian.
     */
    private val OPTION_LINE = Regex("^[\\s\"'\u201c(\\[]*[A-Za-z0-9]{1,2}\\s*[.)\\]:]\\s")
    private val FOLLOWUP = Regex(
        "(?i)^[\\s\"'\u201c(\\[]*(?:apakah|apa\\s+anda|mau\\s+saya|ingin\\s+saya|perlu\\s+saya|silakan|silahkan|semoga|" +
            "jika\\s+(?:anda|ada|kamu)|kalau\\s+(?:anda|ada|kamu)|ada\\s+(?:soal|yang\\s+(?:lain|ingin))|do\\s+you|would\\s+you|" +
            "want\\s+me|let\\s+me\\s+know|if\\s+you|feel\\s+free|please\\s+(?:send|let|share)|hope\\s+this|need\\s+(?:any\\s+)?(?:more|further))\\b"
    )

    // ------------------------------------------------------------------ konteks soal aktif

    private class Ctx(val parsed: ParsedQuestion) {
        val options = parsed.options
        val keys: List<String> = AutoAnswerPrompt.keysOf(parsed)
        val optNorm: List<String> = options.map { AnswerText.normalize(it.optionText) }
        val unlabeled: Boolean = parsed.isUnlabeled

        /** Indeks opsi untuk [token] (persis dulu, lalu tanpa beda kapitalisasi bila unik). Null = tidak tersedia. */
        fun indexOfKey(token: String): Int? {
            val exact = keys.indices.filter { keys[it] == token }
            if (exact.size == 1) return exact[0]
            if (exact.size > 1) return null
            val ci = keys.indices.filter { keys[it].equals(token, ignoreCase = true) }
            return if (ci.size == 1) ci[0] else null
        }

        /** Token yang tampak seperti kunci (satu huruf / 1-2 angka) meski tidak tersedia pada soal ini. */
        fun looksLikeKey(token: String): Boolean =
            (token.length == 1 && token[0].isLetterOrDigit()) || (token.length <= 2 && token.all { it.isDigit() })
    }

    private enum class V { OK, CONFLICT, MISMATCH }

    /** Isi jawaban [content] terhadap teks opsi ber-indeks [idx]. */
    private fun verify(c: Ctx, idx: Int, content: String, notes: MutableList<String>): V {
        val cn = AnswerText.normalize(content)
        if (cn.isEmpty()) return V.OK
        val on = c.optNorm[idx]
        if (on.isEmpty()) return V.OK
        if (cn == on) return V.OK
        val other = c.optNorm.indices.firstOrNull { it != idx && c.optNorm[it].isNotEmpty() && c.optNorm[it] == cn }
        if (other != null) { notes.add("label_text_conflict:${c.keys[idx]}/${c.keys[other]}"); return V.CONFLICT }
        if (AnswerText.containsWords(cn, on)) {
            if (alternativeInTail(c, idx, cn, on)) { notes.add("multiple_in_content:${c.keys[idx]}"); return V.CONFLICT }
            return V.OK
        }
        if (AnswerText.matchSimilarity(cn, on) >= 0.75) { notes.add("similar_content:${c.keys[idx]}"); return V.OK }
        notes.add("content_mismatch:${c.keys[idx]}")
        return V.MISMATCH
    }

    /**
     * "Goldfish atau C. Cupang": setelah teks opsi sendiri ada penghubung (atau/dan/or/and) yang diikuti kunci lain
     * atau teks opsi lain, berarti AI memberi lebih dari satu jawaban. Penjelasan biasa ("... karena Guppy ...") tidak terkena.
     */
    private fun alternativeInTail(c: Ctx, idx: Int, cn: String, on: String): Boolean {
        val at = (" $cn ").indexOf(" $on ")
        if (at < 0) return false
        val tail = (" $cn ").substring(at + on.length + 1).trim()
        val m = Regex("^(?:atau|or|dan|and)\\s+(.+)$").find(tail) ?: return false
        val next = m.groupValues[1]
        val first = next.substringBefore(' ')
        val keyIdx = c.indexOfKey(first.uppercase())
        // satu huruf yang valid sebagai kunci opsi lain (mis. "... atau c cupang")
        if (first.length == 1 && keyIdx != null && keyIdx != idx) return true
        return c.optNorm.indices.any { it != idx && c.optNorm[it].isNotEmpty() && (next == c.optNorm[it] || next.startsWith(c.optNorm[it] + " ")) }
    }

    /** Teks sisa setelah teks opsinya sendiri dibuang tidak boleh berisi penanda "salah/bukan". */
    private fun negated(c: Ctx, idx: Int, content: String): Boolean {
        if (Regex("[\u2717\u274c\u2718\u00d7]").containsMatchIn(content)) return true
        val cn = AnswerText.normalize(content)
        val on = c.optNorm[idx]
        val rest = if (on.isNotEmpty()) cn.replace(on, " ") else cn
        return NEG.containsMatchIn(rest)
    }

    // ------------------------------------------------------------------ pembersihan

    /** Buang link, sumber/referensi, penanda sitasi dan markdown ringan; hasil: baris tidak kosong. */
    fun cleanLines(response: String?): List<String> {
        if (response.isNullOrBlank()) return emptyList()
        var t = response.replace("\r", "\n").replace('\u00a0', ' ')
        t = t.replace(MD_LINK, "$1").replace(URL, " ").replace(CITE, "")
        t = t.replace("**", "").replace("__", "").replace("`", "")
        val out = ArrayList<String>()
        for (raw in t.lines()) {
            val line = raw.replace(Regex("[\\t ]+"), " ").trim()
            if (line.isEmpty() || EMPTY_LINE.matches(line)) continue
            if (out.isNotEmpty() && SOURCE_HEADER.matches(line)) break // bagian sumber/referensi: abaikan seluruh sisanya
            if (SOURCE_HEADER.matches(line)) continue
            out.add(line.trimStart('*', '-', '\u2022', ' ').let { s -> if (s.isEmpty()) line else s })
        }
        return out
    }

    // ------------------------------------------------------------------ gema prompt dan kalimat lanjutan (17.7.1)

    /**
     * Buang gema prompt dari baris respons. Halaman AI Mode dapat memuat ulang prompt (bubble pengguna) sebelum jawaban.
     * Aturan (jawaban "D. crowded" identik dengan baris opsi pada prompt, jadi pencocokan per baris saja TIDAK aman):
     *  - baris terpotong berelipsis ("Langsung berikan jawab...") yang termuat dalam prompt dibuang;
     *  - potongan panjang (>= 40 karakter) yang termuat dalam prompt tetapi bukan satu baris prompt (paragraf bubble) dibuang;
     *  - baris yang sama dengan baris prompt dibuang HANYA bila berada dalam rangkaian >= 2 baris prompt berurutan (blok gema),
     *    dan tiap baris prompt hanya dapat "dikonsumsi" sebanyak kemunculannya pada prompt. Satu baris tunggal yang kebetulan
     *    sama dengan baris opsi (jawaban sebenarnya) dipertahankan, begitu pula salinan kedua yang mengikuti blok gema.
     */
    internal fun stripPromptEcho(lines: List<String>, prompt: String): List<String> {
        if (lines.isEmpty() || prompt.isBlank()) return lines
        val promptNorm = AnswerText.normalize(prompt)
        val counts = HashMap<String, Int>()
        for (pl in prompt.lines()) { val n = AnswerText.normalize(pl); if (n.isNotEmpty()) counts.merge(n, 1, Int::plus) }
        val norm = lines.map { AnswerText.normalize(it) }
        val drop = BooleanArray(lines.size)
        val inPrompt = BooleanArray(lines.size) { norm[it].isNotEmpty() && counts.containsKey(norm[it]) }
        for (i in lines.indices) {
            val n = norm[i]
            if (n.isEmpty() || inPrompt[i]) continue
            val truncated = lines[i].endsWith("\u2026") || lines[i].endsWith("...")
            if (truncated && n.length >= 8 && promptNorm.contains(n)) drop[i] = true
            else if (n.length >= 40 && promptNorm.contains(n)) drop[i] = true
        }
        var i = 0
        while (i < lines.size) {
            if (!inPrompt[i]) { i++; continue }
            var j = i
            while (j < lines.size && inPrompt[j]) j++
            // Blok gema = >= 2 baris prompt berurutan DAN memuat minimal satu baris non-opsi (instruksi, "Soal:", teks soal,
            // "Opsi:"). Daftar baris opsi saja ("A. ..", "B. ..") adalah jawaban AI yang menyebut beberapa opsi (ambigu), bukan gema.
            val hasStructure = (i until j).any { !OPTION_LINE.containsMatchIn(lines[it]) }
            if (j - i >= 2 && hasStructure) {
                for (k in i until j) {
                    val left = counts[norm[k]] ?: 0
                    if (left > 0) { drop[k] = true; counts[norm[k]] = left - 1 }
                }
            }
            i = j
        }
        return lines.filterIndexed { idx, _ -> !drop[idx] }
    }

    /** Kalimat percakapan lanjutan (bukan jawaban). Baris berkunci valid ("B. Apa itu?") tidak pernah dianggap lanjutan. */
    private fun isFollowUp(c: Ctx, line: String): Boolean {
        val m = KEYLINE.find(line)
        if (m != null && c.indexOfKey(m.groupValues[1]) != null) return false
        if (STATUS_TOKEN.matches(line)) return false
        return FOLLOWUP.containsMatchIn(line) || line.trimEnd(' ', '"', '\u201d', '\'', ')').endsWith("?")
    }

    // ------------------------------------------------------------------ penguraian

    private class Hit(val idx: Int, val line: String, val method: AutoAnswerParseMethod)

    fun parse(parsed: ParsedQuestion, response: String?): AutoAnswerParse {
        val cleanedAll = cleanLines(response)
        val c = Ctx(parsed)
        // 17.7.1: gema prompt dan kalimat lanjutan bukan bagian jawaban; keduanya dibuang sebelum penguraian.
        val noEcho = stripPromptEcho(cleanedAll, AutoAnswerPrompt.build(parsed).prompt)
        val lines = noEcho.filterNot { isFollowUp(c, it) }
        val cleaned = lines.joinToString("\n")
        fun res(status: AutoAnswerParseStatus, vararg notes: String) =
            AutoAnswerParse(status, AutoAnswerParseMethod.NONE, null, null, null, notes.toList(), cleaned)

        if (cleanedAll.isEmpty()) return res(AutoAnswerParseStatus.EMPTY, "empty_response")
        if (lines.isEmpty()) return res(AutoAnswerParseStatus.EMPTY, if (noEcho.isEmpty()) "only_prompt_echo" else "only_followup_text")
        if (c.options.size < AutoAnswerPrompt.MIN_OPTIONS) return res(AutoAnswerParseStatus.NO_MATCH, "options_unavailable")
        if (c.keys.distinct().size != c.keys.size) return res(AutoAnswerParseStatus.AMBIGUOUS, "duplicate_option_labels")

        STATUS_TOKEN.find(lines[0])?.let { m ->
            return if (m.groupValues[1].equals("AMBIGUOUS", true)) res(AutoAnswerParseStatus.AMBIGUOUS, "ai_reported_ambiguous")
            else res(AutoAnswerParseStatus.CANNOT_DETERMINE, "ai_reported_cannot_determine")
        }

        val notes = ArrayList<String>()
        val first = lines[0]

        // Dua kunci pada baris pertama ("B atau C"): ambigu.
        MULTI_LABEL.find(first)?.let { m ->
            val a = c.indexOfKey(m.groupValues[1]); val b = c.indexOfKey(m.groupValues[2])
            if (a != null && b != null && a != b) return res(AutoAnswerParseStatus.AMBIGUOUS, "multiple_labels:${c.keys[a]},${c.keys[b]}")
        }

        val hits = ArrayList<Hit>()
        var primary: Hit? = null

        // 1. Format kontrak pada baris pertama: "[Kunci]. [Isi]".
        // (Stage 17.7.1) Ditulis sebagai pernyataan if biasa, bukan lambda ?.let: if/else bersarang sebagai ekspresi terakhir
        // lambda memicu galat kompilasi Kotlin 1.9 "'if' must have both main and 'else' branches".
        val keyMatch = KEYLINE.find(first)
        if (keyMatch != null) {
            val tok = keyMatch.groupValues[1]; val content = keyMatch.groupValues[2].trim()
            val idx = c.indexOfKey(tok)
            if (idx == null) {
                if (c.looksLikeKey(tok)) return res(AutoAnswerParseStatus.UNKNOWN_LABEL, "unknown_label:$tok")
            } else {
                if (c.unlabeled && content.isEmpty()) return res(AutoAnswerParseStatus.AMBIGUOUS, "unlabeled_requires_text")
                if (HEDGE.containsMatchIn(first)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
                when (verify(c, idx, content, notes)) {
                    V.OK -> { primary = Hit(idx, first, AutoAnswerParseMethod.FORMAT_LINE); hits.add(primary!!) }
                    V.CONFLICT, V.MISMATCH -> return res(AutoAnswerParseStatus.AMBIGUOUS, *notes.toTypedArray())
                }
            }
        }

        // 2. Seluruh respons hanyalah satu kunci polos ("B", "(b)").
        if (primary == null && lines.size == 1) {
            BARE.matchEntire(first)?.let { m ->
                val tok = m.groupValues[1]
                val idx = c.indexOfKey(tok)
                if (idx != null && !c.unlabeled) {
                    return finish(c, Hit(idx, first, AutoAnswerParseMethod.BARE_KEY), notes, cleaned)
                }
                if (idx == null && tok.length == 1 && tok[0].isLetter()) return res(AutoAnswerParseStatus.UNKNOWN_LABEL, "unknown_label:$tok")
            }
        }

        // 3. Penanda jawaban di baris mana pun ("Jawaban: B", "Jawaban yang benar adalah B. Goldfish").
        for (line in lines) {
            for (cue in CUE.findAll(line)) {
                val rest = line.substring(cue.range.last + 1)
                if (HEDGE_START.containsMatchIn(rest)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
                when (val r = parseCueRest(c, rest, notes)) {
                    is CueRes.Keys -> {
                        if (r.idxs.size > 1) return res(AutoAnswerParseStatus.AMBIGUOUS, "multiple_labels:${r.idxs.joinToString(",") { c.keys[it] }}")
                        val i = r.idxs[0]
                        if (HEDGE.containsMatchIn(line)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
                        when (verify(c, i, r.content, notes)) {
                            V.OK -> hits.add(Hit(i, line, AutoAnswerParseMethod.CUE_KEY))
                            else -> return res(AutoAnswerParseStatus.AMBIGUOUS, *notes.toTypedArray())
                        }
                    }
                    is CueRes.Text -> {
                        if (HEDGE.containsMatchIn(line)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
                        hits.add(Hit(r.idx, line, AutoAnswerParseMethod.CUE_KEY))
                    }
                    CueRes.Unknown -> {}
                }
            }
        }

        // 4. Baris berkunci lain yang isinya cocok dengan opsinya dan tidak ditandai salah (verdict "A. ... salah" diabaikan).
        val extra = ArrayList<Hit>()
        for ((li, line) in lines.withIndex()) {
            if (li == 0 && primary != null) continue
            val m = KEYLINE.find(line) ?: continue
            val idx = c.indexOfKey(m.groupValues[1]) ?: continue
            val content = m.groupValues[2].trim()
            if (content.isEmpty()) continue
            val scratch = ArrayList<String>()
            if (verify(c, idx, content, scratch) != V.OK) continue
            if (negated(c, idx, content)) { notes.add("negated_line:${c.keys[idx]}"); continue }
            extra.add(Hit(idx, line, AutoAnswerParseMethod.KEY_LINE))
        }
        // 17.7.1: baris berkunci lain yang cocok dengan opsi LAIN selalu dihitung sebagai jawaban tandingan (AMBIGUOUS). Respons yang
        // menyebut beberapa opsi tidak pernah dipilih secara paksa. Gema prompt asli sudah dibuang lebih awal oleh [stripPromptEcho].
        hits.addAll(extra)

        val distinct = hits.map { it.idx }.distinct()
        if (distinct.size > 1) return res(AutoAnswerParseStatus.AMBIGUOUS, "multiple_answers:${distinct.joinToString(",") { c.keys[it] }}")
        if (distinct.size == 1) {
            val chosen = primary ?: hits.first { it.idx == distinct[0] }
            // Penyataan "tidak dapat menentukan" bersama jawaban yang BUKAN berformat kontrak: jangan percaya.
            if (primary == null && DECLINE.containsMatchIn(cleaned)) return res(AutoAnswerParseStatus.AMBIGUOUS, "answer_with_decline")
            return finish(c, chosen, notes, cleaned)
        }

        // 5. Hanya isi opsi (tanpa kunci).
        val textHits = ArrayList<Int>()
        for (line in lines) {
            val ln = AnswerText.normalize(line)
            if (ln.isEmpty()) continue
            val exact = c.optNorm.indices.filter { c.optNorm[it].isNotEmpty() && c.optNorm[it] == ln }
            if (exact.isNotEmpty()) { textHits.addAll(exact); continue }
            if (lines.size == 1 && line.length <= 200) {
                val contained = c.optNorm.indices.filter {
                    c.optNorm[it].isNotEmpty() && AnswerText.containsWords(ln, c.optNorm[it]) && c.optNorm[it].length >= 0.6 * ln.length
                }
                textHits.addAll(dropSubsumed(contained, c.optNorm))
            }
        }
        val textDistinct = textHits.distinct()
        if (textDistinct.size > 1) return res(AutoAnswerParseStatus.AMBIGUOUS, "multiple_answers:${textDistinct.joinToString(",") { c.keys[it] }}")
        if (textDistinct.size == 1) {
            val line = lines.firstOrNull { AnswerText.normalize(it).let { n -> n.contains(c.optNorm[textDistinct[0]]) } } ?: first
            if (HEDGE.containsMatchIn(line)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
            if (DECLINE.containsMatchIn(cleaned)) return res(AutoAnswerParseStatus.AMBIGUOUS, "answer_with_decline")
            return finish(c, Hit(textDistinct[0], line, AutoAnswerParseMethod.TEXT_ONLY), notes, cleaned)
        }

        // 6. Tidak ada jawaban.
        notes.firstOrNull { it.startsWith("unknown_label_in_cue:") }?.let { return res(AutoAnswerParseStatus.UNKNOWN_LABEL, it) }
        if (DECLINE.containsMatchIn(cleaned)) return res(AutoAnswerParseStatus.CANNOT_DETERMINE, "cannot_determine")
        if (HEDGE.containsMatchIn(cleaned)) return res(AutoAnswerParseStatus.AMBIGUOUS, "hedged")
        if (lines.size == 1) {
            val tok = AnswerText.normalize(first)
            if (tok.isNotEmpty() && tok.all { it.isDigit() } && tok.length <= 2) return res(AutoAnswerParseStatus.UNKNOWN_LABEL, "unknown_label:$tok")
        }
        return res(AutoAnswerParseStatus.NO_MATCH, *(notes + "no_answer_found").toTypedArray())
    }

    private fun dropSubsumed(idxs: List<Int>, optNorm: List<String>): List<Int> =
        idxs.filter { i -> idxs.none { j -> j != i && optNorm[j].length > optNorm[i].length && AnswerText.containsWords(optNorm[j], optNorm[i]) } }

    private sealed class CueRes {
        class Keys(val idxs: List<Int>, val content: String) : CueRes()
        class Text(val idx: Int) : CueRes()
        object Unknown : CueRes()
    }

    /** Bagian setelah penanda jawaban: kunci (boleh "B atau C"), atau isi opsi. */
    private fun parseCueRest(c: Ctx, restIn: String, notes: MutableList<String>): CueRes {
        val rest = restIn.trimStart(' ', '\t', '"', '\u201c', '\'', '(', '[')
        if (rest.isBlank() || NEG_START.containsMatchIn(rest)) return CueRes.Unknown
        val m = TOKEN_AT_START.find(rest)
        if (m != null) {
            val tok = m.groupValues[1]
            val idx = c.indexOfKey(tok)
            var after = rest.substring(m.range.last + 1)
            val boundaryOk = after.isEmpty() || after[0] in ".)]:,;\"\u201d'" || CONNECTOR.containsMatchIn(after)
            if (idx != null && boundaryOk) {
                val idxs = arrayListOf(idx)
                var guard = 0
                while (guard++ < 6) {
                    val conn = CONNECTOR.find(after) ?: break
                    val tail = after.substring(conn.range.last + 1).trimStart('(', '"', '\u201c')
                    val m2 = TOKEN_AT_START.find(tail) ?: break
                    val i2 = c.indexOfKey(m2.groupValues[1]) ?: break
                    if (i2 !in idxs) idxs.add(i2)
                    after = tail.substring(m2.range.last + 1)
                }
                val content = after.trimStart(' ', '.', ')', ']', ':', '"', '\u201d', '\'', '-', '\u2013', '\u2014')
                return CueRes.Keys(idxs, cutPhrase(content, idxs.size == 1))
            }
            // "Jawaban: B Goldfish" (tanpa pemisah): hanya bila huruf kapital dan isinya cocok dengan opsi tersebut.
            if (idx != null && tok.length == 1 && tok[0].isUpperCase()) {
                val content = after.trim()
                if (content.isNotEmpty() && AnswerText.containsWords(AnswerText.normalize(content), c.optNorm[idx]) && c.optNorm[idx].isNotEmpty()) {
                    return CueRes.Keys(listOf(idx), content)
                }
            }
            if (idx == null && boundaryOk && c.looksLikeKey(tok) && !tok[0].isDigit()) notes.add("unknown_label_in_cue:$tok")
        }
        // Isi opsi langsung setelah penanda ("Jawaban: Goldfish").
        val phrase = AnswerText.normalize(cutPhrase(rest, true))
        if (phrase.isNotEmpty()) {
            val exact = c.optNorm.indices.filter { c.optNorm[it].isNotEmpty() && c.optNorm[it] == phrase }
            if (exact.size == 1) return CueRes.Text(exact[0])
            if (exact.isEmpty()) {
                val contained = dropSubsumed(c.optNorm.indices.filter { c.optNorm[it].isNotEmpty() && AnswerText.containsWords(phrase, c.optNorm[it]) }, c.optNorm)
                if (contained.size == 1 && c.optNorm[contained[0]].length >= 0.6 * phrase.length) return CueRes.Text(contained[0])
            }
        }
        return CueRes.Unknown
    }

    /** Potong penjelasan setelah isi jawaban ("... karena ..."); bila [cut] false, kembalikan apa adanya. */
    private fun cutPhrase(s: String, cut: Boolean): String {
        var t = s.trim()
        if (cut) PHRASE_CUT.find(t)?.let { if (it.range.first > 0) t = t.substring(0, it.range.first) }
        return t.trim(' ', '"', '\u201c', '\u201d', ':', '-', '\u2013', '\u2014', ',')
    }

    private fun finish(c: Ctx, hit: Hit, notes: List<String>, cleaned: String): AutoAnswerParse {
        val key = c.keys[hit.idx]
        val text = c.options[hit.idx].optionText.replace(Regex("\\s+"), " ").trim()
        val matcherText = when {
            c.unlabeled -> "Jawaban: $text"
            text.isEmpty() -> "Jawaban: $key"
            else -> "Jawaban: $key. $text"
        }
        return AutoAnswerParse(AutoAnswerParseStatus.ANSWER, hit.method, hit.idx, key, matcherText, notes.toList(), cleaned)
    }

    // ------------------------------------------------------------------ jembatan ke Answer Matching

    private fun statusOf(s: AutoAnswerParseStatus): AnswerMatchStatus = when (s) {
        AutoAnswerParseStatus.ANSWER -> AnswerMatchStatus.MATCHED
        AutoAnswerParseStatus.EMPTY -> AnswerMatchStatus.INVALID_RESPONSE
        AutoAnswerParseStatus.CANNOT_DETERMINE -> AnswerMatchStatus.NEEDS_REVIEW
        AutoAnswerParseStatus.AMBIGUOUS -> AnswerMatchStatus.AMBIGUOUS
        AutoAnswerParseStatus.UNKNOWN_LABEL, AutoAnswerParseStatus.NO_MATCH -> AnswerMatchStatus.NO_MATCH
    }

    private fun failResult(parsed: ParsedQuestion, status: AnswerMatchStatus, original: String, nowMs: Long, notes: List<String>) =
        AnswerMatchResult(parsed.questionId, null, null, null, 0.0, AnswerMatchMethod.NONE, status, original, nowMs,
            emptyList(), notes, parsed.fingerprint)

    /** Hasil AI bukan untuk soal/prompt yang sedang aktif: tidak pernah dipakai. */
    fun stale(parsed: ParsedQuestion, ai: AiResponseResult, nowMs: Long = System.currentTimeMillis()): AnswerMatchResult =
        failResult(parsed, AnswerMatchStatus.QUESTION_ID_MISMATCH, ai.responseText, nowMs, listOf("stale_prompt", "ai_question_id:${ai.questionId}"))

    /**
     * Parse respons AI lalu, HANYA bila ANSWER, validasi ulang lewat [AnswerMatcher]. Hasil selalu [AnswerMatchResult];
     * status selain MATCHED tidak boleh memicu klik (controller sudah menolak). Respons asli dipertahankan di hasil.
     */
    fun resolve(
        parsed: ParsedQuestion,
        ai: AiResponseResult,
        cfg: AnswerMatchConfig = AnswerMatchConfig(),
        nowMs: Long = System.currentTimeMillis()
    ): AnswerMatchResult {
        val original = ai.responseText
        if (ai.questionId != parsed.questionId) return failResult(parsed, AnswerMatchStatus.QUESTION_ID_MISMATCH, original, nowMs, listOf("ai_question_id:${ai.questionId}"))
        if (!ai.isSuccess) return failResult(parsed, AnswerMatchStatus.INVALID_RESPONSE, original, nowMs, listOf("ai_status:${ai.status}", "ai_failure:${ai.failure}"))

        val p = parse(parsed, original)
        if (!p.isAnswer) {
            val code = AutoAnswerDiagnostics.codeOf(p)
            return failResult(parsed, statusOf(p.status), original, nowMs, listOf("parser:${code?.name ?: p.status}") + p.notes)
        }

        val canonical = AiResponseResult(ai.questionId, p.matcherText!!, AiProcessStatus.SUCCESS, null, ai.receivedAtMs)
        val m = AnswerMatcher.match(parsed, canonical, cfg, nowMs)
        val chosen = parsed.options[p.optionIndex!!]
        val tag = listOf("parser:${p.method}")
        if (m.isMatched && m.matchedOptionId != chosen.optionId) {
            return failResult(parsed, AnswerMatchStatus.AMBIGUOUS, original, nowMs, tag + "parser_matcher_disagree")
        }
        return AnswerMatchResult(
            m.questionId, m.matchedOptionId, m.matchedOptionLabel, m.matchedOptionText, m.confidence, m.matchMethod,
            m.matchStatus, original, m.timestamp, m.candidates, tag + p.notes + m.notes, m.questionFingerprint
        )
    }
}
