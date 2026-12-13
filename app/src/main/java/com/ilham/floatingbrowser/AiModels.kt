package com.ilham.floatingbrowser

import java.util.UUID

/**
 * Stage 12: model data AI Response Synchronization.
 * Tidak ada dependensi Android di file ini (mudah diuji di JVM).
 */

/** Status proses satu siklus Extract -> Send -> Wait -> Receive -> Validate. */
enum class AiProcessStatus {
    IDLE, PREPARING, SENDING, WAITING_RESPONSE, RECEIVING, VALIDATING, SUCCESS, TIMEOUT, FAILED
}

/** Penyebab kegagalan (dipisahkan agar UI/controller tahap berikutnya bisa bereaksi berbeda). */
enum class AiFailure {
    /** Halaman AI Mode untuk pertanyaan ini tidak pernah muncul dalam batas waktu kirim. */
    SENDING_TIMEOUT,
    /** AI tidak menyelesaikan respons dalam batas waktu. */
    RESPONSE_TIMEOUT,
    /** Halaman sudah stabil dan selesai dimuat tetapi tidak ada teks respons. */
    EMPTY_RESPONSE,
    /** Teks tidak dapat dibaca dari WebView (JS gagal / WebView tidak merespons / tidak ada). */
    EXTRACTION_FAILURE,
    /** WebView gagal memuat halaman utama, atau diarahkan ke halaman persetujuan/captcha. */
    NAVIGATION_FAILURE,
    /** Konten milik dokumen/pertanyaan lain (respons lama, halaman berganti). */
    STALE_RESPONSE,
    /** Konten ada tetapi bukan jawaban (mis. hanya gema pertanyaan). */
    INVALID_RESPONSE
}

/**
 * Satu pertanyaan beserta pilihan jawabannya, dikirim sebagai satu kesatuan.
 * [rawText] adalah teks hasil ekstraksi Stage 11 apa adanya dan itulah yang dikirim ke AI
 * (perilaku Stage 9.2 tidak berubah). [questionText] / [options] / [parsingStatus] berasal dari
 * [QuestionParser] (Stage 13); [AnswerOption] kini didefinisikan di QuestionParser.kt.
 * [id] SAMA dengan [ParsedQuestion.questionId] sehingga terhubung ke [AiResponseResult.questionId].
 */
class QuestionPayload(
    val id: String,
    val questionText: String,
    val options: List<AnswerOption>,
    val rawText: String,
    val createdAtMs: Long,
    val parsingStatus: ParsingStatus
) {
    companion object {
        /** Stage 13: payload dari hasil parsing; ID pertanyaan dipertahankan. */
        fun fromParsed(parsed: ParsedQuestion): QuestionPayload = QuestionPayload(
            parsed.questionId, parsed.questionText, parsed.options,
            parsed.rawText, parsed.sourceTimestamp, parsed.parsingStatus
        )

        /** Jalur kompatibilitas Stage 12: parse lalu bungkus (tanpa gerbang status). */
        fun fromExtractedText(
            raw: String,
            nowMs: Long = System.currentTimeMillis(),
            id: String = UUID.randomUUID().toString()
        ): QuestionPayload = fromParsed(QuestionParser.parse(raw, nowMs, id))
    }
}

/** Hasil akhir satu proses. Untuk kegagalan, [responseText] kosong dan [failure] terisi. */
class AiResponseResult(
    val questionId: String,
    val responseText: String,
    val status: AiProcessStatus,
    val failure: AiFailure?,
    val receivedAtMs: Long
) {
    val isSuccess: Boolean get() = status == AiProcessStatus.SUCCESS
}

/** Identitas proses aktif; dipakai untuk memastikan respons milik pertanyaan yang sedang berjalan. */
class AiProcess(
    val questionId: String,
    val prompt: String,
    /** docId halaman yang tampil SEBELUM pengiriman (respons lama); null bila tidak terbaca. */
    val baselineDocId: String?,
    /** Hash teks halaman sebelum pengiriman; cadangan bila [baselineDocId] tidak ada. */
    val baselineHash: Int?
)

/** Satu pembacaan DOM WebView. */
class AiSnapshot(
    val docId: String,
    val url: String,
    /** Parameter q pada URL halaman saat ini (sudah didekode), atau null. */
    val query: String?,
    /** document.readyState == "complete". */
    val ready: Boolean,
    /** Ada indikator loading yang terlihat (aria-busy / progressbar). */
    val busy: Boolean,
    val text: String
)

/**
 * Semua angka dan selector yang mungkin perlu disetel ada di sini. Struktur DOM Google AI Mode
 * tidak dijamin tetap: bila berubah, sesuaikan [rootSelectors], [busySelectors],
 * [ignoreLinePatterns] tanpa menyentuh logika lainnya.
 */
class AiResponseConfig(
    val pollIntervalMs: Long = 1_000L,
    /** Batas menunggu halaman AI Mode milik pertanyaan ini muncul (sejak terkirim). */
    val sendTimeoutMs: Long = 10_000L,
    /** Batas menunggu teks respons pertama (sejak terkirim); "timeout awal ~30 detik". */
    val responseTimeoutMs: Long = 30_000L,
    /** Batas total sampai respons selesai bila teks sudah mulai mengalir. */
    val maxTotalMs: Long = 90_000L,
    /** Jumlah polling berturut-turut tanpa perubahan teks agar respons dianggap selesai. */
    val stablePolls: Int = 3,
    /** Tambahan polling stabil bila indikator loading masih terlihat. */
    val busyExtraPolls: Int = 3,
    /** Polling berturut-turut halaman selesai + tidak sibuk + tanpa respons -> EMPTY_RESPONSE. */
    val emptyStablePolls: Int = 10,
    val minResponseChars: Int = 12,
    /**
     * Stage 17.7: respons yang lebih pendek dari ini TIDAK diperiksa sebagai "gema pertanyaan" (termuat dalam prompt).
     * 0 = selalu diperiksa (perilaku Stage 12). Automatic Answer menaikkannya karena jawabannya salinan teks opsi.
     */
    val echoMinChars: Int = 0,
    /** Stage 17.7: pemeriksaan "jawaban identik dengan soal sebelumnya" hanya untuk respons sepanjang ini atau lebih. 0 = selalu. */
    val staleDuplicateMinChars: Int = 0,
    /** Kegagalan baca berturut-turut sebelum EXTRACTION_FAILURE. */
    val maxExtractionErrors: Int = 5,
    val rootSelectors: List<String> = listOf("main", "[role=\"main\"]"),
    val busySelectors: List<String> = listOf("[aria-busy=\"true\"]", "[role=\"progressbar\"]"),
    val maxTextChars: Int = 30_000,
    /** Panjang ekor pertanyaan yang dicari di halaman untuk memisahkan gema pertanyaan dari jawaban. */
    val anchorChars: Int = 60,
    /** Baris yang cocok penuh dengan salah satu pola ini dibuang dari respons (mis. teks UI). */
    val ignoreLinePatterns: List<Regex> = emptyList(),
    /**
     * Stage 17.7.1: bila halaman tidak memuat ekor prompt (bubble prompt terpotong), perilaku Stage 12 membuang SETIAP baris
     * yang termuat dalam prompt. Jawaban Automatic Answer ("D. crowded") identik dengan satu baris opsi pada prompt, sehingga
     * ikut terbuang. Default true = perilaku Stage 12 (Pointer). Automatic Answer menyetel false; gema prompt dibuang oleh
     * [AutoAnswerResponseParser] yang mengenali blok gema dan mempertahankan jawaban tunggal.
     */
    val dropPromptEchoLines: Boolean = true
)
