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

class AnswerOption(val label: String, val text: String) {
    override fun toString() = "$label. $text"
}

/**
 * Satu pertanyaan beserta pilihan jawabannya, dikirim sebagai satu kesatuan.
 * [rawText] adalah teks hasil ekstraksi Stage 11 apa adanya dan itulah yang dikirim ke AI
 * (perilaku Stage 9.2 tidak berubah); [questionText] dan [options] adalah hasil pemisahan
 * best-effort untuk tahap berikutnya.
 */
class QuestionPayload(
    val id: String,
    val questionText: String,
    val options: List<AnswerOption>,
    val rawText: String,
    val createdAtMs: Long
) {
    companion object {
        // Penanda opsi "A." / "A)" / "(A)" yang tidak menempel pada huruf/angka sebelumnya.
        private val MARKER = Regex("(?<![\\p{L}\\p{N}])\\(?([A-Ea-e])[.)]\\s+")

        fun fromExtractedText(
            raw: String,
            nowMs: Long = System.currentTimeMillis(),
            id: String = UUID.randomUUID().toString()
        ): QuestionPayload {
            val text = raw.trim()
            val markers = MARKER.findAll(text).toList()

            // Pilih "A" TERAKHIR yang diikuti B (lalu C, D, E berurutan): menghindari "A." di dalam soal.
            var run: List<MatchResult> = emptyList()
            for (i in markers.indices.reversed()) {
                if (markers[i].groupValues[1].uppercase() != "A") continue
                val candidate = arrayListOf(markers[i])
                var expected = 'B'
                for (j in i + 1 until markers.size) {
                    if (markers[j].groupValues[1].uppercase()[0] == expected) {
                        candidate.add(markers[j]); expected++
                    }
                }
                if (candidate.size >= 2) { run = candidate; break }
            }
            if (run.isEmpty()) return QuestionPayload(id, text, emptyList(), text, nowMs)

            val options = ArrayList<AnswerOption>(run.size)
            for (k in run.indices) {
                val start = run[k].range.last + 1
                val end = if (k + 1 < run.size) run[k + 1].range.first else text.length
                val label = run[k].groupValues[1].uppercase()
                options.add(AnswerOption(label, AiResponseExtractor.normalize(text.substring(start, end))))
            }
            val question = text.substring(0, run[0].range.first).trim().ifEmpty { text }
            return QuestionPayload(id, question, options, text, nowMs)
        }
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
    /** Kegagalan baca berturut-turut sebelum EXTRACTION_FAILURE. */
    val maxExtractionErrors: Int = 5,
    val rootSelectors: List<String> = listOf("main", "[role=\"main\"]"),
    val busySelectors: List<String> = listOf("[aria-busy=\"true\"]", "[role=\"progressbar\"]"),
    val maxTextChars: Int = 30_000,
    /** Panjang ekor pertanyaan yang dicari di halaman untuk memisahkan gema pertanyaan dari jawaban. */
    val anchorChars: Int = 60,
    /** Baris yang cocok penuh dengan salah satu pola ini dibuang dari respons (mis. teks UI). */
    val ignoreLinePatterns: List<Regex> = emptyList()
)
