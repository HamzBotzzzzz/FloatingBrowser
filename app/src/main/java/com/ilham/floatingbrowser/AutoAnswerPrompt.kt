package com.ilham.floatingbrowser

/**
 * Stage 17.7: kontrak prompt KHUSUS Automatic Answer (Kotlin murni).
 *
 * Dipisahkan dari [AiModePrompt] (prompt Pointer Stage 9.2/11). Pointer tidak memakai file ini; Automatic Answer tidak
 * memakai [AiModePrompt]. Tidak ada satu prompt global yang dipakai kedua mode.
 *
 * Payload (SATU permintaan AI untuk soal + seluruh opsi):
 *
 *   <INSTRUCTION>
 *
 *   Soal:
 *   <teks soal>
 *
 *   Opsi:
 *   A. <teks opsi A>
 *   B. <teks opsi B>
 *   ... (jumlah opsi dinamis, urutan asli dipertahankan)
 *
 * Data soal/opsi diambil apa adanya dari [ParsedQuestion] hasil Question Parser + Option Association (Stage 17.6);
 * tombol UI / navigasi sudah dipisahkan oleh tahap itu dan tidak pernah masuk ke sini.
 */
object AutoAnswerPrompt {
    /** Instruksi default Stage 17.7. JANGAN diubah (diuji persis terhadap teks spesifikasi). */
    const val INSTRUCTION: String =
        "Jawab soal berikut. Langsung berikan jawaban akhirnya saja tanpa penjelasan, tanpa langkah-langkah, " +
            "tanpa basa-basi. Format jawaban: \"[Kunci]. [Isi jawaban]\" — contoh: \"B. 2\""

    const val QUESTION_HEADER = "Soal:"
    const val OPTIONS_HEADER = "Opsi:"

    enum class Status { OK, NO_QUESTION, NO_OPTIONS }

    /**
     * [keys] = kunci yang ditampilkan ke AI untuk tiap opsi (urutan sama dengan [ParsedQuestion.options]).
     * Untuk soal berlabel, sama dengan label asli opsi; untuk soal tanpa label hanya penomoran huruf pada prompt
     * (bukan label di layar) sehingga AI punya kunci untuk dijawab. Parser respons memakai daftar yang sama.
     */
    class Built(val status: Status, val prompt: String, val keys: List<String>) {
        val isOk: Boolean get() = status == Status.OK
        val optionCount: Int get() = keys.size
    }

    /** Kunci tampilan per opsi: label asli bila ada, selain itu huruf berdasarkan posisi (A..Z, lalu angka). */
    fun keysOf(parsed: ParsedQuestion): List<String> = parsed.options.mapIndexed { i, o ->
        if (o.optionLabel.isNotBlank()) o.optionLabel.trim() else if (i < 26) ('A' + i).toString() else (i + 1).toString()
    }

    fun build(parsed: ParsedQuestion): Built {
        val keys = keysOf(parsed)
        val question = parsed.questionText.trim()
        if (question.isEmpty()) return Built(Status.NO_QUESTION, "", keys)
        if (parsed.options.size < MIN_OPTIONS) return Built(Status.NO_OPTIONS, "", keys)
        val sb = StringBuilder(INSTRUCTION)
        sb.append("\n\n").append(QUESTION_HEADER).append('\n').append(question)
        sb.append("\n\n").append(OPTIONS_HEADER)
        parsed.options.forEachIndexed { i, o ->
            // Satu opsi = satu baris; isi opsi tidak dipotong (hanya spasi/baris baru di dalamnya dipadatkan).
            val text = o.optionText.replace(Regex("\\s+"), " ").trim()
            sb.append('\n').append(keys[i]).append(". ").append(text)
        }
        return Built(Status.OK, sb.toString(), keys)
    }

    const val MIN_OPTIONS = 2

    /**
     * Konfigurasi sinkronisasi respons (Stage 12) untuk Automatic Answer. Jawaban kontrak sangat pendek ("B. 2"),
     * sehingga:
     *  - batas minimal karakter respons diturunkan ke 1 (default 12 menolak "B. 2" sebagai respons kosong);
     *  - pemeriksaan "gema pertanyaan" (jawaban termuat dalam prompt) hanya untuk teks panjang, karena jawaban yang
     *    sah memang salinan teks salah satu opsi yang ada di prompt;
     *  - pemeriksaan "jawaban identik dengan soal sebelumnya" hanya untuk teks panjang (jawaban pendek seperti "B. 2"
     *    wajar sama pada dua soal berbeda; kepemilikan halaman tetap dicek lewat docId + parameter q).
     * Dipakai hanya oleh [AiResponseSyncAdapter] milik engine; Pointer tidak memakai Stage 12.
     */
    val RESPONSE_CONFIG = AiResponseConfig(
        minResponseChars = 1,
        echoMinChars = 120,
        staleDuplicateMinChars = 60
    )
}
