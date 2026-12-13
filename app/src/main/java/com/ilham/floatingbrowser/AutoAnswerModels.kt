package com.ilham.floatingbrowser

/**
 * Stage 17: model data Automatic Answer. Kotlin murni (tanpa android.*) agar inti dapat diuji di JVM.
 *
 * Automatic Answer adalah orkestrator di ATAS Stage 11-16. Tidak ada mekanisme ekstraksi, parsing, sinkronisasi AI,
 * pencocokan, atau interaksi UI baru di sini: semuanya dipakai ulang lewat [AutoAnswerPorts].
 */

/** Status keseluruhan satu batch. */
enum class AutoRunState {
    IDLE, RUNNING, STOPPING, COMPLETED, STOPPED, NEEDS_REVIEW, FAILED;

    /** True selama batch masih memegang proses (tombol Start dikunci, limit tidak boleh diubah). */
    val isActive: Boolean get() = this == RUNNING || this == STOPPING
}

/** Tahap yang sedang dikerjakan untuk SATU pertanyaan. */
enum class AutoPhase { IDLE, EXTRACTING, PARSING, WAITING_AI, MATCHING, INTERACTING, BETWEEN_QUESTIONS }

/** Status satu baris proses di UI. */
enum class AutoStep { PENDING, ACTIVE, DONE, FAILED }

/** Alasan batch berhenti. [isProblem] false = bukan masalah (tidak ditampilkan sebagai error). */
enum class AutoStopReason(val isProblem: Boolean) {
    NONE(false), USER_STOP(false), LIMIT_REACHED(false),
    NOT_READY_ACCESSIBILITY(true), BUSY_OTHER_FEATURE(true), NO_INTERNET(true), BROWSER_UNAVAILABLE(true),
    EXTRACTION_FAILED(true), EXTRACTION_TIMEOUT(true),
    PARSE_INVALID(true), PARSE_NEEDS_REVIEW(true), DUPLICATE_QUESTION(true),
    AI_FAILED(true), AI_TIMEOUT(true), PROMPT_FAILED(true),
    MATCH_AMBIGUOUS(true), MATCH_NONE(true),
    UI_FAILED(true), UI_NEEDS_REVIEW(true), UI_TIMEOUT(true),
    INTERNAL_ERROR(true)
}

/** Kegagalan ekstraksi Stage 11 yang dipetakan FloatingService (agar controller tidak bergantung pada kelas Android). */
enum class AutoExtractFailure {
    /** OCR dan/atau Accessibility tidak menemukan teks yang cukup. Boleh dicoba ulang. */
    NOTHING_READABLE,
    /** Accessibility mati / belum terhubung. Tidak ada gunanya dicoba ulang. */
    A11Y_UNAVAILABLE,
    /** Pembacaan Accessibility melewati batas waktu. Boleh dicoba ulang. */
    A11Y_TIMEOUT
}

/** Stage 17.7: [PROMPT_FAILED] = prompt Automatic Answer tidak dapat dibentuk (soal kosong / opsi tidak tersedia); tidak ada yang dikirim. */
enum class AutoSendOutcome { SENT, NO_INTERNET, BROWSER_UNAVAILABLE, FAILED, PROMPT_FAILED }

class AutoAnswerConfig(
    val batchOptions: List<Int> = listOf(5, 10, 15, 30),
    val defaultLimit: Int = 5,
    /** Percobaan ulang otomatis per tahap (ekstraksi / pengiriman AI) untuk kegagalan sementara. UI tidak pernah dicoba ulang. */
    val maxRetries: Int = 1,
    /** Jaring pengaman per tahap; mesin Stage 11/12/16 punya timeout sendiri (16 s / 90 s / 30 s). */
    val extractTimeoutMs: Long = 25_000L,
    val aiTimeoutMs: Long = 110_000L,
    val uiTimeoutMs: Long = 45_000L,
    /** Jeda antar pertanyaan agar halaman baru selesai tergambar sebelum dibaca. */
    val interQuestionDelayMs: Long = 800L
)

/** Salinan keadaan controller untuk UI. Selalu dibentuk dari state controller yang sebenarnya. */
data class AutoAnswerSnapshot(
    val state: AutoRunState,
    val phase: AutoPhase,
    val limit: Int,
    /** Jumlah pertanyaan yang benar-benar selesai (lihat aturan di [AutomaticAnswerController]). */
    val completed: Int,
    val aiSync: AutoStep,
    val detection: AutoStep,
    val matching: AutoStep,
    val selection: AutoStep,
    val navigation: AutoStep,
    val stopReason: AutoStopReason,
    /** Info teknis singkat (kode UiReason / AiFailure / status pencocokan / daftar masalah parser). */
    val detail: String?
)

/**
 * Semua aksi ke dunia luar. Implementasi Android ada di FloatingService dan hanya MENYAMBUNG ke mesin Stage 11-16
 * yang sudah ada. Hasil dikembalikan ke controller lewat fungsi `on...` (semua dipanggil di main thread).
 */
interface AutoAnswerPorts {
    /**
     * Null bila batch boleh berjalan. Selain itu alasan penolakan: Accessibility belum siap (dibutuhkan Stage 16),
     * atau Pointer Mode / ekstraksi / pemantauan AI sedang dipakai fitur lain.
     */
    fun startBlocker(): AutoStopReason?

    /** Siapkan layar agar teks aplikasi target terbaca (sembunyikan jendela AI / jendela sendiri bila perlu). */
    fun prepareForExtraction()

    /** Mulai satu ekstraksi Stage 11. False bila mesin ekstraksi sedang sibuk. Hasil: onExtractionSuccess / onExtractionFailure. */
    fun startExtraction(): Boolean
    fun cancelExtraction()

    /** Stage 13: parse teks hasil ekstraksi (konfigurasi parser tetap milik FloatingService). */
    fun parse(text: String): ParsedQuestion

    /** Stage 12: kirim ke Google AI Mode. Hasil: onAiResult. */
    fun sendToAi(parsed: ParsedQuestion): AutoSendOutcome
    fun cancelAi()

    /** Stage 15: cocokkan respons AI dengan opsi (dan simpan ke AnswerMatchStore). */
    fun match(parsed: ParsedQuestion, ai: AiResponseResult): AnswerMatchResult

    /** Munculkan kembali aplikasi target (sembunyikan jendela AI Mode) sebelum Stage 16. */
    fun prepareForInteraction()

    /** Stage 16: satu siklus pilih -> verifikasi -> Next -> verifikasi. False bila siklus lain masih berjalan. */
    fun startInteraction(parsed: ParsedQuestion, match: AnswerMatchResult, activeQuestionId: () -> String?): Boolean
    fun cancelInteraction()

    /** Batch berakhir (selesai / berhenti / gagal): kembalikan tampilan (bubble, jendela) ke keadaan normal. */
    fun onFinished()
}
