package com.ilham.floatingbrowser

/**
 * Stage 17.5A: format prompt ke Google AI Mode (Kotlin murni).
 *
 * Isi persis sama dengan yang dibangun `sendToAiMode` pada Stage 9.2 (kalimat pembuka + teks soal apa adanya).
 * Pointer Hybrid memakai ini untuk teks ekstraksi terpadu (soal + pertanyaan + seluruh opsi, TANPA parsing);
 * Automatic Answer memakai format yang sama untuk teks mentah soal yang sudah diparse. Ini hanya format data,
 * bukan logika: tidak ada parsing, pencocokan, atau navigasi di sini.
 */
object AiModePrompt {
    const val MAX_QUESTION_CHARS = 1500
    const val PREFIX = "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\n"

    class Built(val prompt: String, val truncated: Boolean)

    /** Teks dipotong ke [MAX_QUESTION_CHARS] (perilaku Stage 9.2); selebihnya dikirim apa adanya. */
    fun build(question: String): Built {
        val truncated = question.length > MAX_QUESTION_CHARS
        val body = if (truncated) question.take(MAX_QUESTION_CHARS) else question
        return Built(PREFIX + body, truncated)
    }
}
