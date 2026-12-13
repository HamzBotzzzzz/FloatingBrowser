package com.ilham.floatingbrowser

/**
 * Stage 17.7 / 17.7.1: kontrak prompt KHUSUS Automatic Answer (Kotlin murni).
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
    /**
     * Instruksi default STRICT (Stage 17.7.1): satu jawaban akhir "[Kunci]. [Isi jawaban]", tanpa penjelasan, referensi, link,
     * atau pertanyaan lanjutan; CANNOT_DETERMINE / AMBIGUOUS bila tidak pasti. JANGAN diubah (diuji persis terhadap spesifikasi).
     */
    const val INSTRUCTION: String =
        "Jawab soal berikut. Langsung berikan satu jawaban akhirnya saja tanpa penjelasan, tanpa langkah-langkah, tanpa basa-basi, tanpa referensi, tanpa link, dan tanpa pertanyaan lanjutan.\n" +
            "\n" +
            "WAJIB mengikuti format satu baris:\n" +
            "[Kunci]. [Isi jawaban]\n" +
            "\n" +
            "Contoh:\n" +
            "B. 2\n" +
            "\n" +
            "ATURAN KETAT:\n" +
            "- Hanya berikan satu jawaban akhir.\n" +
            "- Jangan menulis kalimat pembuka.\n" +
            "- Jangan memberikan penjelasan.\n" +
            "- Jangan memberikan langkah penyelesaian.\n" +
            "- Jangan menyertakan sumber atau referensi.\n" +
            "- Jangan menyertakan link.\n" +
            "- Jangan menawarkan pembahasan lanjutan.\n" +
            "- Jangan menanyakan apakah pengguna ingin membahas soal berikutnya.\n" +
            "- Jangan menambahkan kalimat penutup.\n" +
            "- Jangan mengulang soal.\n" +
            "- Jangan memberikan alternatif jawaban.\n" +
            "- Jangan menggunakan Markdown atau format dekoratif.\n" +
            "\n" +
            "Jika jawaban tidak dapat dipastikan, berikan:\n" +
            "CANNOT_DETERMINE\n" +
            "\n" +
            "Jika terdapat lebih dari satu kemungkinan jawaban yang sama-sama masuk akal, berikan:\n" +
            "AMBIGUOUS\n" +
            "\n" +
            "Jangan menebak hanya untuk menghasilkan jawaban."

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
        staleDuplicateMinChars = 60,
        // Stage 17.7.1: jawaban "D. crowded" identik dengan satu baris opsi di prompt; jangan dibuang sebagai gema (lihat AiResponseConfig).
        dropPromptEchoLines = false
    )
}
