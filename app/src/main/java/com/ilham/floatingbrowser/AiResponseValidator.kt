package com.ilham.floatingbrowser

/**
 * Stage 12: validasi kepemilikan dan kelayakan respons.
 *
 *  - [ownership]: apakah snapshot berasal dari halaman milik proses yang sedang aktif
 *    (dokumen baru, bukan respons lama; parameter q = pertanyaan yang kita kirim).
 *  - [validate]: apakah teks jawaban layak diteruskan (tidak kosong, bukan gema pertanyaan,
 *    bukan salinan respons pertanyaan sebelumnya).
 *
 * "Sudah selesai diproses" ditentukan [AiResponseMonitor] (stabil + selesai dimuat); validator
 * dipanggil setelah itu.
 */
class AiResponseValidator(private val cfg: AiResponseConfig) {

    enum class Ownership {
        OWNED,
        /** Masih dokumen yang sama dengan sebelum pengiriman (respons lama). */
        OLD_DOCUMENT,
        /** Halaman AI Mode, tetapi untuk pertanyaan lain. */
        OTHER_QUESTION,
        /** Bukan halaman AI Mode (mis. persetujuan, captcha, hasil pencarian biasa, galat). */
        OFF_PAGE
    }

    sealed class Verdict {
        object Valid : Verdict()
        class Invalid(val failure: AiFailure) : Verdict()
    }

    fun isAiModePage(url: String): Boolean = url.contains("udm=50")

    /** Halaman yang hampir pasti menghalangi AI Mode sampai pengguna bertindak. */
    fun isBlockingPage(url: String): Boolean =
        url.contains("consent.google.") || url.contains("/sorry/") || url.contains("accounts.google.com")

    fun ownership(s: AiSnapshot, p: AiProcess): Ownership {
        if (!isAiModePage(s.url)) return Ownership.OFF_PAGE
        if (p.baselineDocId != null && s.docId == p.baselineDocId) return Ownership.OLD_DOCUMENT
        if (p.baselineDocId == null && p.baselineHash != null &&
            AiResponseExtractor.normalize(s.text).hashCode() == p.baselineHash
        ) return Ownership.OLD_DOCUMENT
        if (!queryMatches(s.query, p.prompt)) return Ownership.OTHER_QUESTION
        return Ownership.OWNED
    }

    /**
     * q pada URL sama dengan prompt yang dikirim. Toleran terhadap pemotongan di ujung
     * (dibandingkan sampai 200 karakter pertama, minimal 40 karakter atau seluruh prompt).
     */
    fun queryMatches(query: String?, prompt: String): Boolean {
        if (query.isNullOrBlank()) return false
        val a = AiResponseExtractor.normalize(query)
        val b = AiResponseExtractor.normalize(prompt)
        if (a.length < minOf(b.length, 40)) return false
        val n = minOf(200, a.length, b.length)
        return n > 0 && a.take(n) == b.take(n)
    }

    /**
     * @param previousAccepted pasangan (prompt ternormalisasi, hash jawaban) dari respons terakhir yang
     * diterima; jawaban yang identik untuk prompt BERBEDA pasti respons lama.
     */
    fun validate(
        answer: String,
        s: AiSnapshot,
        p: AiProcess,
        previousAccepted: Pair<String, Int>?
    ): Verdict {
        val answerNorm = AiResponseExtractor.normalize(answer)
        if (answerNorm.length < cfg.minResponseChars) return Verdict.Invalid(AiFailure.EMPTY_RESPONSE)
        if (ownership(s, p) != Ownership.OWNED) return Verdict.Invalid(AiFailure.STALE_RESPONSE)

        val promptNorm = AiResponseExtractor.normalize(p.prompt)
        // Hanya potongan pertanyaan yang terbaca ulang: bukan jawaban.
        if (answerNorm.length >= cfg.echoMinChars && promptNorm.contains(answerNorm)) return Verdict.Invalid(AiFailure.INVALID_RESPONSE)

        if (previousAccepted != null &&
            answerNorm.length >= cfg.staleDuplicateMinChars &&
            previousAccepted.first != promptNorm &&
            previousAccepted.second == answerNorm.hashCode()
        ) return Verdict.Invalid(AiFailure.STALE_RESPONSE)

        return Verdict.Valid
    }
}
