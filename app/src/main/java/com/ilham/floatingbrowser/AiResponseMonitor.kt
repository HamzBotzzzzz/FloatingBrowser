package com.ilham.floatingbrowser

/**
 * Stage 12: mesin status satu proses menunggu respons AI. Murni logika: tidak menyentuh Android,
 * WebView, atau thread. Pemanggil ([AiResponseProvider]) memberi snapshot dan waktu; monitor memutuskan
 * langkah berikutnya. Semua panggilan harus dari satu thread.
 *
 *   SENDING -> (halaman milik proses ini muncul) -> WAITING_RESPONSE -> (teks mulai ada) -> RECEIVING
 *           -> (teks stabil + halaman selesai) -> VALIDATING -> SUCCESS | FAILED
 *   timeout/gagal di tahap mana pun -> TIMEOUT | FAILED
 *
 * "Selesai" = teks jawaban tidak berubah selama [AiResponseConfig.stablePolls] polling berturut-turut
 * DAN document.readyState == complete (diperpanjang bila indikator loading masih terlihat). Ini
 * heuristik, bukan sinyal resmi dari Google; respons yang jeda sangat lama di tengah streaming bisa
 * dianggap selesai terlalu cepat (sesuaikan stablePolls bila perlu).
 */
class AiResponseMonitor(
    private val cfg: AiResponseConfig,
    private val validator: AiResponseValidator,
    private val process: AiProcess,
    private val sentAtMs: Long,
    private val previousAccepted: Pair<String, Int>?,
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    sealed class Step {
        class Progress(val status: AiProcessStatus) : Step()
        class Done(val result: AiResponseResult) : Step()
    }

    var status: AiProcessStatus = AiProcessStatus.SENDING
        private set

    private var finished = false
    private var lockedDocId: String? = null
    private var lastNonOwned = AiResponseValidator.Ownership.OLD_DOCUMENT
    private var mismatches = 0
    private var lastHash: Int? = null
    private var stable = 0
    private var blankStable = 0
    private var sawContent = false
    private var extractionErrors = 0

    /** Pembacaan DOM berhasil. */
    fun onSnapshot(s: AiSnapshot, nowMs: Long): Step {
        if (finished) return Step.Progress(status)
        extractionErrors = 0

        val own = validator.ownership(s, process)
        if (lockedDocId == null) {
            if (own != AiResponseValidator.Ownership.OWNED) {
                lastNonOwned = own
                if (own == AiResponseValidator.Ownership.OFF_PAGE && validator.isBlockingPage(s.url)) {
                    return fail(AiFailure.NAVIGATION_FAILURE)
                }
                return timeoutStep(nowMs) ?: Step.Progress(status)
            }
            lockedDocId = s.docId
            status = AiProcessStatus.WAITING_RESPONSE
        } else if (s.docId != lockedDocId || own != AiResponseValidator.Ownership.OWNED) {
            // Halaman berganti di bawah kita (pengguna menavigasi, pengalihan): jangan baca jawabannya.
            mismatches++
            if (mismatches >= 2) return fail(AiFailure.STALE_RESPONSE)
            return timeoutStep(nowMs) ?: Step.Progress(status)
        } else {
            mismatches = 0
        }

        val answer = AiResponseExtractor.answerFrom(s.text, process.prompt, cfg)
        if (answer.trim().length < cfg.minResponseChars) {
            stable = 0
            lastHash = null
            blankStable = if (s.ready && !s.busy) blankStable + 1 else 0
            if (blankStable >= cfg.emptyStablePolls) return fail(AiFailure.EMPTY_RESPONSE)
            return timeoutStep(nowMs) ?: Step.Progress(status)
        }

        sawContent = true
        blankStable = 0
        status = AiProcessStatus.RECEIVING
        val hash = AiResponseExtractor.normalize(answer).hashCode()
        if (hash == lastHash) stable++ else { stable = 0; lastHash = hash }

        val needed = cfg.stablePolls + if (s.busy) cfg.busyExtraPolls else 0
        if (s.ready && stable >= needed) {
            status = AiProcessStatus.VALIDATING
            return when (val verdict = validator.validate(answer, s, process, previousAccepted)) {
                is AiResponseValidator.Verdict.Valid -> {
                    finished = true
                    status = AiProcessStatus.SUCCESS
                    Step.Done(AiResponseResult(process.questionId, answer.trim(), AiProcessStatus.SUCCESS, null, wallClock()))
                }
                is AiResponseValidator.Verdict.Invalid -> fail(verdict.failure)
            }
        }
        return timeoutStep(nowMs) ?: Step.Progress(status)
    }

    /** Pembacaan DOM gagal / tidak ada hasil dari WebView. */
    fun onExtractionProblem(nowMs: Long): Step {
        if (finished) return Step.Progress(status)
        extractionErrors++
        if (extractionErrors >= cfg.maxExtractionErrors) return fail(AiFailure.EXTRACTION_FAILURE)
        return timeoutStep(nowMs) ?: Step.Progress(status)
    }

    /** Pemeriksaan waktu saja (dipanggil tiap polling, juga saat tidak ada snapshot). */
    fun onTick(nowMs: Long): Step {
        if (finished) return Step.Progress(status)
        return timeoutStep(nowMs) ?: Step.Progress(status)
    }

    /** Navigasi utama WebView gagal (jaringan/SSL). */
    fun onNavigationError(): Step {
        if (finished) return Step.Progress(status)
        return fail(AiFailure.NAVIGATION_FAILURE)
    }

    private fun timeoutStep(nowMs: Long): Step? {
        val elapsed = nowMs - sentAtMs
        if (lockedDocId == null) {
            if (elapsed >= cfg.sendTimeoutMs) {
                return if (lastNonOwned == AiResponseValidator.Ownership.OFF_PAGE) fail(AiFailure.NAVIGATION_FAILURE)
                else fail(AiFailure.SENDING_TIMEOUT)
            }
        } else if (!sawContent) {
            if (elapsed >= cfg.responseTimeoutMs) return fail(AiFailure.RESPONSE_TIMEOUT)
        } else if (elapsed >= cfg.maxTotalMs) {
            return fail(AiFailure.RESPONSE_TIMEOUT)
        }
        return null
    }

    private fun fail(failure: AiFailure): Step {
        finished = true
        val terminal = when (failure) {
            AiFailure.SENDING_TIMEOUT, AiFailure.RESPONSE_TIMEOUT -> AiProcessStatus.TIMEOUT
            else -> AiProcessStatus.FAILED
        }
        status = terminal
        return Step.Done(AiResponseResult(process.questionId, "", terminal, failure, wallClock()))
    }
}
