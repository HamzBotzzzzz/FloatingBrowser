package com.ilham.floatingbrowser

import java.text.Normalizer
import java.util.Locale

/** Stage 15: normalisasi & kemiripan teks. Kotlin murni. */
object AnswerText {

    /**
     * Huruf kecil, tanpa diakritik, tanda baca/simbol -> spasi, spasi ganda diringkas. Titik/koma di antara
     * dua angka dipertahankan sebagai titik ("3,14" == "3.14"). '%' dipertahankan sebagai "pct".
     */
    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val s = Normalizer.normalize(raw, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        val sb = StringBuilder(s.length)
        for (i in s.indices) {
            val c = s[i]
            when {
                c.isLetterOrDigit() -> sb.append(c)
                (c == '.' || c == ',') && i > 0 && i < s.lastIndex && s[i - 1].isDigit() && s[i + 1].isDigit() -> sb.append('.')
                c == '%' -> sb.append(" pct ")
                else -> sb.append(' ')
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    /** True bila [needle] (ternormalisasi) muncul sebagai rangkaian kata utuh di [haystack] (ternormalisasi). */
    fun containsWords(haystack: String, needle: String): Boolean =
        needle.isNotEmpty() && " $haystack ".contains(" $needle ")

    private fun bigrams(s: String): Map<String, Int> {
        val m = HashMap<String, Int>()
        val t = s.replace(" ", "")
        for (i in 0 until t.length - 1) m.merge(t.substring(i, i + 2), 1, Int::plus)
        return m
    }

    /** Koefisien Dice atas bigram karakter, 0..1. */
    fun dice(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val ba = bigrams(a); val bb = bigrams(b)
        if (ba.isEmpty() || bb.isEmpty()) return 0.0
        var inter = 0
        for ((k, v) in ba) inter += minOf(v, bb[k] ?: 0)
        return 2.0 * inter / (ba.values.sum() + bb.values.sum())
    }

    private val NUM = Regex("\\d+(?:\\.\\d+)?")

    /**
     * Kemiripan untuk PENCOCOKAN jawaban: bila deretan angka berbeda, 0 (angka yang beda berarti jawaban
     * yang beda, meski hurufnya mirip: "Pasal 5" vs "Pasal 6").
     */
    fun matchSimilarity(a: String, b: String): Double {
        if (a == b) return if (a.isEmpty()) 0.0 else 1.0
        val na = NUM.findAll(a).map { it.value }.toList()
        val nb = NUM.findAll(b).map { it.value }.toList()
        if (na != nb) return 0.0
        return dice(a, b)
    }
}

/**
 * Stage 15: Answer Matching. Mencocokkan respons AI (Stage 12) dengan opsi hasil parsing (Stage 13) melalui
 * questionId. Prioritas bukti: label eksplisit > label polos > baris verdict > teks opsi (frasa jawaban,
 * tebal, persis) > penyebutan dalam penjelasan > kemiripan. Hanya MENGHASILKAN KEPUTUSAN; tidak ada klik.
 *
 * Prinsip: tidak memaksakan. Kemiripan tinggi saja tidak pernah cukup; beberapa jawaban / bukti yang
 * bertentangan -> AMBIGUOUS; petunjuk lemah atau ragu -> NEEDS_REVIEW; matchedOption* hanya terisi bila MATCHED.
 */
object AnswerMatcher {

    private enum class Tier(val strong: Boolean, val base: Double) {
        CUE_LABEL(true, 0.95), BARE_LABEL(true, 0.90), VERDICT(true, 0.85), CUE_TEXT(true, 0.85),
        BOLD_TEXT(true, 0.80), EXACT_TEXT(true, 0.92), MENTION(false, 0.60), SIMILARITY(false, 0.70)
    }

    /** Satu bukti: tier, himpunan indeks opsi yang ditunjuk (>1 = tafsir ganda), baris sumber, catatan. */
    private class Ev(val tier: Tier, val idxs: Set<Int>, val line: String, val partial: Boolean = false,
                     val byPosition: Boolean = false, val exact: Boolean = false)

    private val CUE = Regex("(?i)(?:jawaban(?:nya)?(?:\\s+yang)?(?:\\s+paling)?(?:\\s+(?:benar|tepat))?|" +
        "the\\s+(?:correct\\s+)?answer|correct\\s+(?:answer|option|choice)|answer|" +
        "pilihan\\s+(?:yang\\s+)?(?:benar|tepat)|opsi\\s+(?:yang\\s+)?(?:benar|tepat)|yang\\s+benar|" +
        "(?:opsi|option|pilihan|choice)(?=\\s+(?:[A-Za-z]|\\d{1,2})(?![A-Za-z0-9])))" +
        "\\s*(?:adalah|ialah|yaitu|is|are|=|:|->|→|–|—|-)?\\s*")
    private val LABEL_TOKEN = Regex("^[*(\\[\"“_]*(?:\\(([a-z])\\)|([A-Z])(?![A-Za-z])|([a-z])(?=\\))|(\\d{1,2})(?!\\d)(?![.,]\\d)|([a-z])(?![A-Za-z0-9]))[)\\]\"”_*]*")
    private val CONNECTOR = Regex("(?i)^\\s*(?:,|/|&|\\bdan\\b|\\batau\\b|\\band\\b|\\bor\\b)\\s*")
    private val LINE_LABEL = Regex("^\\s*(?:[-*•]\\s*)?[*_]*\\(?(?:([A-Z])|([a-z])|(\\d{1,2}))[.)\\]:][*_]*\\s+(.+)$")
    private val BARE = Regex("^[\\s*_\"“(\\[]*(?:([A-Za-z])|(\\d{1,2}))[\\s)\\].:*_\"”]*$")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*|__(.+?)__")
    private val NEG = Regex("(?i)\\b(salah|incorrect|wrong|bukan|tidak benar|tidak tepat|not correct|keliru|false)\\b|[✗❌✘×]")
    private val POS = Regex("(?i)\\b(benar|correct|tepat|right|true)\\b|[✓✔✅]")
    private val HEDGE = Regex("(?i)\\b(mungkin|kemungkinan|sepertinya|tampaknya|probably|likely|might|perhaps|possibly|maybe|i think|saya kira)\\b")
    private val DECLINE = Regex("(?i)(tidak (?:dapat|bisa) menentukan|tidak ada jawaban|belum cukup informasi|informasi (?:yang diberikan )?tidak cukup|" +
        "cannot determine|can't determine|not enough information|unable to (?:answer|determine)|none of the (?:above|options)|tidak ada (?:satupun |satu )?opsi)")
    private val PHRASE_CUT = Regex("(?i)\\s+(?:karena|because|since|sebab|dimana|di mana|yaitu|which)\\b|\\s[—–]\\s|\\s*\\(|[.;!?](?:\\s|$)")

    fun match(
        parsed: ParsedQuestion,
        ai: AiResponseResult,
        cfg: AnswerMatchConfig = AnswerMatchConfig(),
        nowMs: Long = System.currentTimeMillis()
    ): AnswerMatchResult {
        val original = ai.responseText
        fun fail(status: AnswerMatchStatus, vararg notes: String) = AnswerMatchResult(
            parsed.questionId, null, null, null, 0.0, AnswerMatchMethod.NONE, status, original, nowMs, emptyList(), notes.toList(),
            parsed.fingerprint)

        if (ai.questionId != parsed.questionId) return fail(AnswerMatchStatus.QUESTION_ID_MISMATCH, "ai_question_id:${ai.questionId}")
        if (!ai.isSuccess) return fail(AnswerMatchStatus.INVALID_RESPONSE, "ai_status:${ai.status}", "ai_failure:${ai.failure}")
        if (original.isBlank()) return fail(AnswerMatchStatus.INVALID_RESPONSE, "empty_response")
        val options = parsed.options
        if (options.size < cfg.minOptions || parsed.parsingStatus == ParsingStatus.INVALID) {
            return fail(AnswerMatchStatus.NEEDS_REVIEW, "options_unavailable")
        }

        val optNorm = options.map { AnswerText.normalize(it.optionText) }
        val plainLines = original.replace(Regex("[`#]+"), "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val plainLinesNoEmph = plainLines.map { it.replace("**", "").replace("__", "") }
        val notes = ArrayList<String>()
        val ev = ArrayList<Ev>()

        // ---- CUE: "Jawaban: B" / "Answer is B. Jakarta" / "Jawaban: Jakarta"
        var cuePhraseSeen = false
        val unmatchedPhrases = ArrayList<String>()
        var unknownLabel: String? = null
        for (line in plainLinesNoEmph) {
            for (cue in CUE.findAll(line)) {
                val rest = line.substring(cue.range.last + 1).replace(Regex("^(?i)\\s*(?:mungkin|kemungkinan|probably|likely|maybe|perhaps)\\s+"), "")
                val labels = parseLabels(rest)
                if (labels.isNotEmpty()) {
                    for (lab in labels) {
                        if (isNegated(lab.after)) { notes.add("negated_label:${lab.token}"); continue }
                        val res = resolveLabel(lab.token, options, optNorm)
                        if (res.idxs.isEmpty()) { if (!lab.bareLower) unknownLabel = unknownLabel ?: lab.token; continue }
                        var idxs = res.idxs
                        // "B. Jakarta": teks yang menyertai harus sejalan dengan opsi berlabel itu.
                        val tail = lab.after
                        if (tail.isNotBlank() && idxs.size == 1) {
                            val conflict = textConflict(tail, idxs.first(), optNorm)
                            if (conflict != null) idxs = idxs + conflict
                        }
                        ev.add(Ev(Tier.CUE_LABEL, idxs, line, byPosition = res.byPosition))
                    }
                    continue
                }
                val phrase = cutPhrase(rest)
                if (phrase.isBlank()) continue
                cuePhraseSeen = true
                val pe = matchPhrase(phrase, line, optNorm, cfg)
                if (pe != null) ev.add(pe) else unmatchedPhrases.add(phrase)
            }
        }

        // ---- optionId eksplisit (Stage 17.5B): bila respons memuat id opsi milik soal AKTIF, itu bukti label kuat.
        for ((i, o) in options.withIndex()) {
            if (o.optionId.isNotEmpty() && containsId(original, o.optionId)) ev.add(Ev(Tier.CUE_LABEL, setOf(i), original))
        }

        // ---- LABEL polos: seluruh respons hanya label
        if (plainLines.size == 1) {
            BARE.find(plainLines[0])?.also { m ->
                val tok = if (m.groupValues[1].isNotEmpty()) m.groupValues[1] else m.groupValues[2]
                val res = resolveLabel(tok, options, optNorm)
                if (res.idxs.isNotEmpty()) ev.add(Ev(Tier.BARE_LABEL, res.idxs, plainLines[0], byPosition = res.byPosition))
                else if (unknownLabel == null && tok.length == 1 && tok[0].isLetter() && tok[0].isUpperCase()) unknownLabel = tok
            }
        }

        // ---- "B. Jakarta" di awal baris (tanpa cue) hanya dihitung bila teksnya cocok opsi berlabel itu
        // Beberapa baris berlabel = daftar opsi yang digemakan AI; baris pertamanya bukan jawaban.
        val labeledLines = plainLinesNoEmph.count { l ->
            LINE_LABEL.find(l)?.let { mm -> resolveLabel(mm.groupValues[1].ifEmpty { mm.groupValues[2].ifEmpty { mm.groupValues[3] } }, options, optNorm).idxs.size == 1 } == true
        }
        for (line in plainLinesNoEmph) {
            val m = LINE_LABEL.find(line) ?: continue
            val tok = m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
            val tail = m.groupValues[4]
            val res = resolveLabel(tok, options, optNorm)
            if (res.idxs.size != 1) continue
            val idx = res.idxs.first()
            val tn = AnswerText.normalize(tail)
            val pos = POS.containsMatchIn(tail); val neg = NEG.containsMatchIn(tail)
            val textOk = optNorm[idx].isNotEmpty() && (tn == optNorm[idx] || AnswerText.containsWords(tn, optNorm[idx]))
            // Baris verdict: positif tanpa negatif. Untuk label angka wajib ada teks opsi agar langkah "1. ..." tidak salah baca.
            if (pos && !neg && (textOk || tok[0].isLetter() && tok[0].isUpperCase())) ev.add(Ev(Tier.VERDICT, setOf(idx), line))
            else if (!pos && !neg && textOk && labeledLines == 1 && line === plainLinesNoEmph.first() && (tn == optNorm[idx] || optNorm[idx].length >= 3)) {
                // Baris pertama "B. Jakarta ...": jawaban ringkas berformat opsi.
                ev.add(Ev(Tier.CUE_LABEL, setOf(idx), line, byPosition = res.byPosition))
            }
        }

        // ---- Tebal: seluruh segmen tebal persis sama dengan teks opsi (hanya bila belum ada bukti kuat lain)
        val boldEv = ArrayList<Ev>()
        for (m in BOLD.findAll(original)) {
            val seg = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val after = original.substring(m.range.last + 1).take(40).substringBefore('\n')
            if (isNegated(after)) continue
            val sn = AnswerText.normalize(seg)
            val i = optNorm.indexOfFirst { it.isNotEmpty() && it == sn }
            if (i >= 0) boldEv.add(Ev(Tier.BOLD_TEXT, setOf(i), seg, exact = true))
        }

        // ---- Seluruh respons persis sama dengan satu opsi
        val wholeNorm = AnswerText.normalize(plainLinesNoEmph.joinToString(" ").removeSuffix("."))
        val wholeIdx = optNorm.indexOfFirst { it.isNotEmpty() && it == wholeNorm }
        val exactEv = if (wholeIdx >= 0) listOf(Ev(Tier.EXACT_TEXT, setOf(wholeIdx), original, exact = true)) else emptyList()

        val primary = ev.filter { it.tier.strong }
        val strongAll: List<Ev> = if (primary.isNotEmpty()) primary else boldEv + exactEv
        if (strongAll.isNotEmpty()) {
            return decideStrong(strongAll, parsed, options, optNorm, original, nowMs, cfg, notes)
        }

        // ---- Tanpa bukti kuat: tolak/ragu/kemiripan/penyebutan
        if (unknownLabel != null) {
            notes.add("unknown_label:$unknownLabel")
            return result(parsed, options, optNorm, null, 0.0, AnswerMatchMethod.LABEL_EXPLICIT, AnswerMatchStatus.NO_MATCH, original, nowMs, emptyList(), notes)
        }
        if (DECLINE.containsMatchIn(original)) {
            notes.add("ai_no_clear_answer")
            return result(parsed, options, optNorm, null, 0.0, AnswerMatchMethod.NONE, AnswerMatchStatus.NO_MATCH, original, nowMs, emptyList(), notes)
        }

        // Kemiripan: terhadap frasa jawaban bila ada, jika tidak terhadap respons pendek.
        val simTarget: String? = when {
            unmatchedPhrases.isNotEmpty() -> unmatchedPhrases.first()
            original.trim().length <= cfg.similarityMaxResponseChars && plainLines.size == 1 -> plainLinesNoEmph[0]
            else -> null
        }
        val simScores = if (simTarget != null) {
            val tn = AnswerText.normalize(simTarget)
            optNorm.map { AnswerText.matchSimilarity(tn, it) }
        } else emptyList()
        val order = simScores.indices.sortedByDescending { simScores[it] }
        val best = order.firstOrNull()?.let { simScores[it] } ?: 0.0
        val second = if (order.size > 1) simScores[order[1]] else 0.0

        if (simTarget != null && best >= cfg.similarityMin) {
            val cands = order.filter { simScores[it] >= cfg.similarityMin }.map { candidate(options[it], simScores[it], "similarity") }
            if (best - second < cfg.similarityMargin) {
                notes.add("similar_options")
                return result(parsed, options, optNorm, null, 0.0, AnswerMatchMethod.SIMILARITY, AnswerMatchStatus.AMBIGUOUS, original, nowMs,
                    cands.sortedBy { options.indexOfFirst { o -> o.optionId == it.optionId } }, notes)
            }
            val idx = order[0]
            val conf = minOf(Tier.SIMILARITY.base, best)
            if (cfg.allowSimilarityMatched && best >= cfg.similarityMatchedMin && best - second >= 2 * cfg.similarityMargin &&
                parsed.parsingStatus == ParsingStatus.VALID) {
                return result(parsed, options, optNorm, idx, best, AnswerMatchMethod.SIMILARITY, AnswerMatchStatus.MATCHED, original, nowMs, emptyList(), notes)
            }
            notes.add("similarity_only")
            return result(parsed, options, optNorm, null, conf, AnswerMatchMethod.SIMILARITY, AnswerMatchStatus.NEEDS_REVIEW, original, nowMs,
                listOf(candidate(options[idx], best, "similarity")), notes)
        }

        // Penyebutan teks opsi dalam penjelasan (tanpa penanda jawaban).
        val mentions = mentionedOptions(plainLinesNoEmph, options, optNorm, cfg)
        if (mentions.size > 1) {
            notes.add("multiple_options_mentioned")
            return result(parsed, options, optNorm, null, 0.0, AnswerMatchMethod.OPTION_TEXT_MENTION, AnswerMatchStatus.AMBIGUOUS, original, nowMs,
                mentions.map { candidate(options[it], 0.4, "mentioned") }, notes)
        }
        if (mentions.size == 1) {
            notes.add("mention_without_answer_cue")
            val i = mentions.first()
            return result(parsed, options, optNorm, null, Tier.MENTION.base, AnswerMatchMethod.OPTION_TEXT_MENTION, AnswerMatchStatus.NEEDS_REVIEW, original, nowMs,
                listOf(candidate(options[i], 0.6, "mentioned_once")), notes)
        }

        notes.add(if (cuePhraseSeen) "answer_not_in_options" else "no_answer_found")
        return result(parsed, options, optNorm, null, 0.0, AnswerMatchMethod.NONE, AnswerMatchStatus.NO_MATCH, original, nowMs, emptyList(), notes)
    }

    // ------------------------------------------------------------------ Keputusan bukti kuat

    private fun decideStrong(
        evs: List<Ev>, parsed: ParsedQuestion, options: List<AnswerOption>, optNorm: List<String>,
        original: String, nowMs: Long, cfg: AnswerMatchConfig, notes: MutableList<String>
    ): AnswerMatchResult {
        val union = evs.flatMapTo(LinkedHashSet<Int>()) { it.idxs }
        val first = evs.minByOrNull { it.tier.ordinal }!!
        val method = methodOf(first)

        if (union.size > 1) {
            notes.add(if (evs.any { it.idxs.size > 1 }) "conflicting_interpretations" else "multiple_answers")
            val cands = union.sorted().map { candidate(options[it], 0.5, "answer_evidence") }
            return result(parsed, options, optNorm, null, 0.0, method, AnswerMatchStatus.AMBIGUOUS, original, nowMs, cands, notes)
        }
        val idx = union.first()

        // Kecocokan non-persis berbasis teks: opsi lain yang nyaris sama membuatnya ambigu.
        val textBased = first.tier == Tier.CUE_TEXT || first.tier == Tier.BOLD_TEXT
        if (textBased && !first.exact) {
            val twins = options.indices.filter { it != idx && AnswerText.dice(optNorm[idx], optNorm[it]) >= cfg.nearDuplicateSimilarity }
            if (twins.isNotEmpty()) {
                notes.add("similar_options")
                val cands = (listOf(idx) + twins).sorted().map { candidate(options[it], 0.5, "near_duplicate") }
                return result(parsed, options, optNorm, null, 0.0, method, AnswerMatchStatus.AMBIGUOUS, original, nowMs, cands, notes)
            }
        }

        var conf = first.tier.base
        if (first.tier == Tier.CUE_TEXT && first.exact) conf = 0.92
        if (first.partial) { conf = 0.75; notes.add("partial_text") }
        if (first.byPosition) { conf -= 0.10; notes.add("label_by_position") }
        val agreeing = evs.map { it.tier }.distinct().size - 1
        conf += 0.03 * agreeing
        if (HEDGE.containsMatchIn(first.line)) { conf -= cfg.hedgePenalty; notes.add("hedged") }
        conf = conf.coerceIn(0.0, 0.99)

        var status = if (conf >= cfg.matchThreshold && "hedged" !in notes) AnswerMatchStatus.MATCHED else AnswerMatchStatus.NEEDS_REVIEW
        if (parsed.parsingStatus != ParsingStatus.VALID && status == AnswerMatchStatus.MATCHED) {
            status = AnswerMatchStatus.NEEDS_REVIEW; notes.add("parse_not_valid")
        }
        val cands = if (status == AnswerMatchStatus.MATCHED) emptyList() else listOf(candidate(options[idx], conf, "answer_evidence"))
        return result(parsed, options, optNorm, if (status == AnswerMatchStatus.MATCHED) idx else null, conf, method, status, original, nowMs, cands, notes)
    }

    /** [id] muncul utuh (tidak diikuti huruf/angka, mis. ":1" bukan awal ":10"). */
    private fun containsId(text: String, id: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(id, from)
            if (at < 0) return false
            val after = at + id.length
            val before = if (at == 0) ' ' else text[at - 1]
            if ((after >= text.length || !text[after].isLetterOrDigit()) && !before.isLetterOrDigit()) return true
            from = at + 1
        }
    }

    /**
     * Stage 17.5B: apakah [result] masih sah untuk soal [parsed] yang sekarang aktif. Hasil lama tidak dipakai bila
     * questionId, sidik jari soal/opsi, atau opsi yang dipilih (id + label + teks) berbeda.
     */
    fun isStillValid(result: AnswerMatchResult, parsed: ParsedQuestion): Boolean {
        if (!result.isMatched || result.questionId != parsed.questionId) return false
        if (result.questionFingerprint.isNotEmpty() && result.questionFingerprint != parsed.fingerprint) return false
        val o = parsed.options.firstOrNull { it.optionId == result.matchedOptionId } ?: return false
        return o.optionLabel == result.matchedOptionLabel &&
            AnswerText.normalize(o.optionText) == AnswerText.normalize(result.matchedOptionText)
    }

    private fun methodOf(e: Ev) = when (e.tier) {
        Tier.CUE_LABEL -> AnswerMatchMethod.LABEL_EXPLICIT
        Tier.BARE_LABEL -> AnswerMatchMethod.LABEL_BARE
        Tier.VERDICT -> AnswerMatchMethod.VERDICT_LINE
        Tier.EXACT_TEXT -> AnswerMatchMethod.OPTION_TEXT_EXACT
        Tier.CUE_TEXT -> if (e.exact) AnswerMatchMethod.OPTION_TEXT_EXACT else AnswerMatchMethod.OPTION_TEXT_CONTAINED
        Tier.BOLD_TEXT -> AnswerMatchMethod.OPTION_TEXT_EXACT
        Tier.MENTION -> AnswerMatchMethod.OPTION_TEXT_MENTION
        Tier.SIMILARITY -> AnswerMatchMethod.SIMILARITY
    }

    private fun result(
        parsed: ParsedQuestion, options: List<AnswerOption>, @Suppress("UNUSED_PARAMETER") optNorm: List<String>,
        idx: Int?, conf: Double, method: AnswerMatchMethod, status: AnswerMatchStatus,
        original: String, nowMs: Long, cands: List<AnswerCandidate>, notes: List<String>
    ): AnswerMatchResult {
        val o = if (status == AnswerMatchStatus.MATCHED) idx?.let { options[it] } else null
        return AnswerMatchResult(parsed.questionId, o?.optionId, o?.optionLabel, o?.optionText,
            Math.round(conf * 100.0) / 100.0, method, status, original, nowMs, cands, notes, parsed.fingerprint)
    }

    private fun candidate(o: AnswerOption, score: Double, reason: String) =
        AnswerCandidate(o.optionId, o.optionLabel, o.optionText, Math.round(score * 100.0) / 100.0, reason)

    // ------------------------------------------------------------------ Pembantu parsing

    private class Lab(val token: String, val after: String, val bareLower: Boolean = false)

    /** Label (dan daftar "A atau B") yang langsung mengikuti cue; [Lab.after] = teks setelah label sampai akhir kalimat. */
    private fun parseLabels(restIn: String): List<Lab> {
        var rest = restIn
        val out = ArrayList<Lab>()
        while (true) {
            val m = LABEL_TOKEN.find(rest) ?: break
            val tok = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: break
            var after = rest.substring(m.range.last + 1)
            val boundaryOk = after.isEmpty() || after[0] in ".,;:!)]*_" || after[0].isWhitespace()
            if (!boundaryOk) break
            // Kata berikutnya harus bagian dari kalimat penjelas yang dikenal; "Answer: A cat" ditolak.
            val next = after.trimStart(' ', '.', ':', ')', ']').take(16).lowercase(Locale.ROOT)
            val conn = CONNECTOR.find(after)
            val okFollow = after.isBlank() || after[0] in ".,;:!)]*_" || next.isEmpty() || conn != null ||
                Regex("^(karena|because|since|yaitu|which|sebab|salah|benar|tepat|keliru|wrong|incorrect|correct|bukan|is\\b|adalah|-|–|—|\\()").containsMatchIn(next)
            if (!okFollow) break
            val tailAll = after.trimStart(' ', '.', ':', ')', ']', '-', '–', '—', '*', '_')
            val sentenceEnd = Regex("[.;!?](?:\\s|$)").find(tailAll)?.range?.first ?: tailAll.length
            out.add(Lab(tok, tailAll.substring(0, sentenceEnd), m.groupValues[5].isNotEmpty()))
            if (conn == null) break
            rest = after.substring(conn.range.last + 1)
        }
        return out
    }

    private fun isNegated(after: String): Boolean = NEG.containsMatchIn(after.substringBefore('.').take(40))

    private class Res(val idxs: Set<Int>, val byPosition: Boolean)

    /** Terjemahkan token label ke indeks opsi. Angka juga diperiksa sebagai posisi dan sebagai nilai teks opsi. */
    private fun resolveLabel(token: String, options: List<AnswerOption>, optNorm: List<String>): Res {
        val exact = options.indices.filter { options[it].optionLabel == token }
        val byLabel = exact.ifEmpty { options.indices.filter { options[it].optionLabel.equals(token, ignoreCase = true) } }
        val idxs = LinkedHashSet<Int>(byLabel)
        var byPos = false
        if (token.all { it.isDigit() }) {
            val n = token.toInt()
            if (byLabel.isEmpty() && n in 1..options.size && options.none { it.optionLabel.all { c -> c.isDigit() } }) {
                idxs.add(n - 1); byPos = true
            }
            val valueIdx = options.indices.filter { optNorm[it] == token }
            if (valueIdx.isNotEmpty() && (idxs.isNotEmpty())) idxs.addAll(valueIdx) // label vs nilai: tafsir ganda
            if (idxs.isEmpty() && valueIdx.isNotEmpty()) idxs.addAll(valueIdx)
        }
        return Res(idxs, byPos && idxs.size == 1)
    }

    /** Teks yang menyertai label bertentangan bila persis sama dengan opsi LAIN; mengembalikan indeks itu. */
    private fun textConflict(tail: String, labeledIdx: Int, optNorm: List<String>): Int? {
        val tn = AnswerText.normalize(tail)
        if (tn.isEmpty()) return null
        if (optNorm[labeledIdx].isNotEmpty() && (tn == optNorm[labeledIdx] || AnswerText.containsWords(tn, optNorm[labeledIdx]))) return null
        val other = optNorm.indices.firstOrNull { it != labeledIdx && optNorm[it].length >= 3 && tn == optNorm[it] }
        return other
    }

    private fun cutPhrase(rest: String): String {
        var s = rest.trim()
        PHRASE_CUT.find(s)?.let { s = s.substring(0, it.range.first) }
        return s.trim(' ', '"', '“', '”', '*', '_', ':', '-', '–', '—', '.', ',')
    }

    /** Cocokkan frasa jawaban dengan teks opsi: persis > memuat opsi (yang paling spesifik) > termuat dalam opsi. */
    private fun matchPhrase(phrase: String, line: String, optNorm: List<String>, cfg: AnswerMatchConfig): Ev? {
        val pn = AnswerText.normalize(phrase)
        if (pn.isEmpty()) return null
        val exact = optNorm.indices.filter { optNorm[it].isNotEmpty() && optNorm[it] == pn }
        if (exact.isNotEmpty()) return Ev(Tier.CUE_TEXT, exact.toSet(), line, exact = true)
        val contained = optNorm.indices.filter { optNorm[it].isNotEmpty() && AnswerText.containsWords(pn, optNorm[it]) }
        if (contained.isNotEmpty()) return Ev(Tier.CUE_TEXT, dropSubsumed(contained, optNorm).toSet(), line)
        if (pn.length >= cfg.minMentionChars) {
            val partial = optNorm.indices.filter { AnswerText.containsWords(optNorm[it], pn) }
            if (partial.isNotEmpty()) return Ev(Tier.CUE_TEXT, partial.toSet(), line, partial = true)
        }
        return null
    }

    /** Opsi yang teksnya hanya bagian dari opsi lain yang ikut tercakup dibuang ("Jakarta" vs "Jakarta Selatan"). */
    private fun dropSubsumed(idxs: List<Int>, optNorm: List<String>): List<Int> =
        idxs.filter { i -> idxs.none { j -> j != i && optNorm[j].length > optNorm[i].length && AnswerText.containsWords(optNorm[j], optNorm[i]) } }

    /** Opsi yang teksnya disebut dalam penjelasan; baris daftar-opsi (gema) tanpa verdict dilewati. */
    private fun mentionedOptions(lines: List<String>, options: List<AnswerOption>, optNorm: List<String>, cfg: AnswerMatchConfig): List<Int> {
        val body = lines.filterNot { l -> LINE_LABEL.containsMatchIn(l) }.joinToString(" ")
        val bn = AnswerText.normalize(body)
        val hits = options.indices.filter { optNorm[it].length >= cfg.minMentionChars && AnswerText.containsWords(bn, optNorm[it]) }
        return dropSubsumed(hits, optNorm)
    }
}
