package com.ilham.floatingbrowser

/**
 * Stage 15: model hasil Answer Matching. Kotlin murni (tanpa android.*).
 * Stage 15 HANYA memutuskan opsi mana yang dimaksud respons AI. Tidak ada klik, tidak ada navigasi.
 */

enum class AnswerMatchStatus {
    /** Satu opsi jelas dan bukti cukup kuat. Hanya status ini yang mengisi matchedOption*. */
    MATCHED,
    /** Lebih dari satu opsi mungkin (beberapa jawaban, label/teks bertentangan, opsi bermirip). */
    AMBIGUOUS,
    /** Respons memberi jawaban/tidak, tetapi tidak ada opsi yang cocok (atau label tidak dikenal). */
    NO_MATCH,
    /** Respons AI gagal/kosong, sehingga tidak ada yang dapat dicocokkan. */
    INVALID_RESPONSE,
    /** questionId respons AI tidak sama dengan questionId pertanyaan. */
    QUESTION_ID_MISMATCH,
    /** Ada petunjuk tetapi tidak meyakinkan (kemiripan saja, ragu-ragu, opsi tidak lengkap). */
    NEEDS_REVIEW
}

enum class AnswerMatchMethod {
    /** Label opsi disebut eksplisit ("Jawaban: B", "Answer is (C)", "B. Jakarta" yang cocok teksnya). */
    LABEL_EXPLICIT,
    /** Seluruh respons hanyalah label ("B", "(b)", "**C**"). */
    LABEL_BARE,
    /** Baris per-opsi dengan penanda benar/salah (mis. "A. ... salah", "B. ... benar"). */
    VERDICT_LINE,
    /** Teks opsi persis sama (setelah normalisasi) dengan frasa jawaban / seluruh respons. */
    OPTION_TEXT_EXACT,
    /** Teks opsi termuat dalam frasa jawaban atau tebal (bold), tanpa persis sama. */
    OPTION_TEXT_CONTAINED,
    /** Teks opsi hanya disebut di dalam penjelasan tanpa penanda jawaban. */
    OPTION_TEXT_MENTION,
    /** Hanya kemiripan teks; tidak pernah dianggap pasti (kecuali dikonfigurasi). */
    SIMILARITY,
    NONE
}

/** Calon opsi untuk peninjauan manusia / tahap berikutnya, dalam urutan opsi aslinya. */
class AnswerCandidate(
    val optionId: String,
    val optionLabel: String,
    val optionText: String,
    /** Skor relatif 0..1 (bukan probabilitas). */
    val score: Double,
    val reason: String
)

class AnswerMatchResult(
    val questionId: String,
    val matchedOptionId: String?,
    val matchedOptionLabel: String?,
    val matchedOptionText: String?,
    /** 0..1. Skor heuristik untuk membandingkan bukti; BUKAN probabilitas akurasi yang terkalibrasi. */
    val confidence: Double,
    val matchMethod: AnswerMatchMethod,
    val matchStatus: AnswerMatchStatus,
    /** Respons AI apa adanya, untuk pemeriksaan. */
    val originalAiResponse: String,
    val timestamp: Long,
    /** Opsi yang masih mungkin (kosong bila MATCHED atau tidak ada petunjuk). */
    val candidates: List<AnswerCandidate> = emptyList(),
    /** Kode alasan singkat untuk log/diagnosis, mis. multiple_answers, unknown_label:E, hedged. */
    val notes: List<String> = emptyList(),
    /**
     * Stage 17.5B: sidik jari soal ([ParsedQuestion.fingerprint]) saat pencocokan dibuat. Kosong = tidak diketahui
     * (kompatibilitas). Hasil hanya sah untuk soal dengan sidik jari yang sama.
     */
    val questionFingerprint: String = ""
) {
    val isMatched: Boolean get() = matchStatus == AnswerMatchStatus.MATCHED
    override fun toString() = "AnswerMatch[$questionId $matchStatus ${matchedOptionLabel ?: "-"} " +
        "conf=${"%.2f".format(confidence)} $matchMethod notes=$notes]"
}

/** Ambang yang mudah disetel. Semua angka heuristik awal, belum dikalibrasi pada data nyata. */
class AnswerMatchConfig(
    /** Keyakinan minimal agar MATCHED; di bawahnya NEEDS_REVIEW. */
    val matchThreshold: Double = 0.75,
    val minOptions: Int = 2,
    /** Kemiripan teks minimal agar sebuah opsi dianggap petunjuk. */
    val similarityMin: Double = 0.75,
    /** Selisih minimal skor tertinggi dan kedua; di bawahnya AMBIGUOUS. */
    val similarityMargin: Double = 0.15,
    /** Dua opsi dengan kemiripan >= ini dianggap bermirip: kecocokan non-persis di antaranya ambigu. */
    val nearDuplicateSimilarity: Double = 0.85,
    /** Panjang minimal teks opsi agar penyebutannya di dalam penjelasan dihitung. */
    val minMentionChars: Int = 4,
    val hedgePenalty: Double = 0.20,
    /** Respons lebih panjang dari ini tidak dibandingkan keseluruhan pada tahap kemiripan. */
    val similarityMaxResponseChars: Int = 200,
    /** Default false: kemiripan saja tidak pernah MATCHED (selalu NEEDS_REVIEW). */
    val allowSimilarityMatched: Boolean = false,
    val similarityMatchedMin: Double = 0.93
)

/**
 * Paket untuk Stage 16: keputusan pencocokan + informasi navigasi Stage 14 (bila ada dan masih segar).
 * Hanya data; tidak berisi aksi. [readyForInteraction] adalah petunjuk, bukan izin untuk mengklik.
 */
class AnswerDecision(
    val match: AnswerMatchResult,
    val navigation: NavigationDetectionResult?
) {
    val readyForInteraction: Boolean
        get() = match.isMatched && navigation?.primaryNavigation != null && navigation.needsReview.not()
}

/** Penyimpanan hasil pencocokan terakhir (memori). Pola sama dengan [NavigationStore]. */
class AnswerMatchStore {
    @Volatile private var latestResult: AnswerMatchResult? = null

    fun latest(): AnswerMatchResult? = latestResult

    /** Hasil untuk pertanyaan tertentu, atau null bila yang tersimpan milik pertanyaan lain. */
    fun forQuestion(questionId: String): AnswerMatchResult? = latestResult?.takeIf { it.questionId == questionId }

    /**
     * Stage 17.5B: hasil untuk soal [parsed] hanya bila questionId DAN sidik jari soal/opsi sama. Hasil basi
     * (soal atau opsi berubah) tidak dikembalikan dan dibuang agar tidak dipakai ulang.
     */
    fun forQuestion(parsed: ParsedQuestion): AnswerMatchResult? {
        val r = latestResult ?: return null
        if (r.questionId != parsed.questionId) return null
        if (r.questionFingerprint.isNotEmpty() && r.questionFingerprint != parsed.fingerprint) {
            latestResult = null
            return null
        }
        return r
    }

    fun update(result: AnswerMatchResult): AnswerMatchResult { latestResult = result; return result }

    fun clear() { latestResult = null }

    /** Gabungkan dengan navigasi segar dari [navigationStore] untuk Stage 16. Null bila belum ada hasil. */
    fun decision(navigationStore: NavigationStore, nowMs: Long): AnswerDecision? =
        latestResult?.let { AnswerDecision(it, navigationStore.fresh(nowMs)) }
}
