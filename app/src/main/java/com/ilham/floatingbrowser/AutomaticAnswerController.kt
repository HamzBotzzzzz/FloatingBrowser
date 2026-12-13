package com.ilham.floatingbrowser

/**
 * Stage 17: orkestrator batch Automatic Answer. Kotlin murni; semua mesin Stage 11-16 disuntikkan lewat [AutoAnswerPorts].
 *
 *   Start -> Extract (11) -> Parse (13) -> Send to AI (12) -> Receive -> Match (15) -> Select + Verify (16)
 *         -> Navigate + Verify (16, deteksi Stage 14) -> pertanyaan berikutnya, sampai batas batch.
 *
 * Aturan:
 *  - Satu tahap aktif pada satu waktu; setiap tahap hanya dimulai setelah tahap sebelumnya selesai.
 *  - Event hanya diterima bila cocok dengan tahap + pertanyaan aktif (event ganda / basi diabaikan).
 *  - [completed] hanya bertambah bila Stage 16 melapor COMPLETED dengan pilihan terverifikasi, navigasi terverifikasi, dan
 *    pertanyaan baru terbaca. Respons AI saja tidak pernah dihitung.
 *  - Kegagalan sementara (ekstraksi kosong/timeout, respons AI timeout/kosong/basi) dicoba ulang paling banyak
 *    [AutoAnswerConfig.maxRetries] kali. Jawaban ambigu, tidak cocok, tidak terverifikasi, pertanyaan sama berulang, atau
 *    kegagalan UI menghentikan batch (tidak pernah lanjut membabi buta; UI tidak pernah dicoba ulang).
 *  - Stop aman: tahap non-UI dibatalkan seketika; saat Stage 16 berjalan, siklus dihentikan pada titik pemeriksaan berikutnya
 *    (klik yang sudah terkirim tidak dapat ditarik; jumlahnya dilaporkan di detail).
 *  - Tidak ada Pause/Resume: siklus Stage 16 bersifat tunggal dan tidak dapat dijeda di tengah klik.
 *
 * Semua fungsi publik dipanggil dari main thread. State yang dibaca dari thread Stage 16 ditandai @Volatile.
 */
class AutomaticAnswerController(
    private val main: NavigationMainPoster,
    private val ports: AutoAnswerPorts,
    private val cfg: AutoAnswerConfig = AutoAnswerConfig(),
    private val onChanged: (AutoAnswerSnapshot) -> Unit
) {
    @Volatile private var state = AutoRunState.IDLE
    private var phase = AutoPhase.IDLE
    private var limit = cfg.defaultLimit
    private var completed = 0
    private var aiSync = AutoStep.PENDING
    private var detection = AutoStep.PENDING
    private var matching = AutoStep.PENDING
    private var selection = AutoStep.PENDING
    private var navigation = AutoStep.PENDING
    private var stopReason = AutoStopReason.NONE
    private var detail: String? = null
    @Volatile private var current: ParsedQuestion? = null
    private var extractRetries = 0
    private var aiRetries = 0
    private var lastCompletedFingerprint: String? = null
    private var timeout: Runnable? = null
    private var nextQuestion: Runnable? = null
    private var released = false

    val isActive: Boolean get() = state.isActive

    fun snapshot(): AutoAnswerSnapshot = AutoAnswerSnapshot(
        state, phase, limit, completed, aiSync, detection, matching, selection, navigation, stopReason, detail
    )

    /** Ubah batas batch. Ditolak saat batch aktif atau nilai bukan salah satu pilihan. */
    fun setLimit(n: Int): Boolean {
        if (released || state.isActive || n !in cfg.batchOptions) return false
        limit = n
        publish()
        return true
    }

    /** Mulai batch baru. False bila sudah aktif atau tidak boleh mulai (alasan ada di snapshot). */
    fun start(): Boolean {
        if (released || state.isActive) return false
        completed = 0
        stopReason = AutoStopReason.NONE
        detail = null
        current = null
        lastCompletedFingerprint = null
        resetSteps()
        phase = AutoPhase.IDLE
        state = AutoRunState.RUNNING
        beginQuestion()
        return state == AutoRunState.RUNNING
    }

    /** Henti aman. Aman dipanggil kapan saja dan berulang. */
    fun stop() {
        if (released || !state.isActive || state == AutoRunState.STOPPING) return
        if (phase == AutoPhase.INTERACTING) {
            // activeQuestionId menjadi null -> Stage 16 berhenti di titik pemeriksaan berikutnya; hasilnya masih tiba lewat onUiResult.
            state = AutoRunState.STOPPING
            ports.cancelInteraction()
            publish()
            return
        }
        ports.cancelExtraction()
        ports.cancelAi()
        finish(AutoRunState.STOPPED, AutoStopReason.USER_STOP, null)
    }

    /** Service berhenti: lepas semua timer tanpa melaporkan apa pun. */
    fun release() {
        released = true
        clearTimeout()
        clearNext()
        state = AutoRunState.IDLE
        phase = AutoPhase.IDLE
    }

    // ------------------------------------------------------------------------------------------ Event dari mesin Stage 11-16

    fun onExtractionSuccess(text: String) {
        if (state != AutoRunState.RUNNING || phase != AutoPhase.EXTRACTING) return
        clearTimeout()
        phase = AutoPhase.PARSING
        val parsed = try {
            ports.parse(text)
        } catch (e: RuntimeException) {
            detection = AutoStep.FAILED
            finish(AutoRunState.FAILED, AutoStopReason.INTERNAL_ERROR, "parse_exception")
            return
        }
        when (parsed.parsingStatus) {
            ParsingStatus.VALID -> Unit
            ParsingStatus.NEEDS_REVIEW -> {
                detection = AutoStep.FAILED
                finish(AutoRunState.NEEDS_REVIEW, AutoStopReason.PARSE_NEEDS_REVIEW, issuesOf(parsed))
                return
            }
            ParsingStatus.INVALID -> {
                if (extractRetries < cfg.maxRetries) {
                    extractRetries++
                    startExtractionStage()
                } else {
                    detection = AutoStep.FAILED
                    finish(AutoRunState.FAILED, AutoStopReason.PARSE_INVALID, issuesOf(parsed))
                }
                return
            }
        }
        if (fingerprint(parsed) == lastCompletedFingerprint) {
            // Layar tidak berpindah (atau soal identik): jangan kirim ulang pertanyaan yang sama.
            detection = AutoStep.FAILED
            finish(AutoRunState.NEEDS_REVIEW, AutoStopReason.DUPLICATE_QUESTION, null)
            return
        }
        detection = AutoStep.DONE
        current = parsed
        sendStage()
    }

    fun onExtractionFailure(reason: AutoExtractFailure) {
        if (state != AutoRunState.RUNNING || phase != AutoPhase.EXTRACTING) return
        clearTimeout()
        val retryable = reason != AutoExtractFailure.A11Y_UNAVAILABLE
        if (retryable && extractRetries < cfg.maxRetries) {
            extractRetries++
            startExtractionStage()
            return
        }
        detection = AutoStep.FAILED
        val why = when (reason) {
            AutoExtractFailure.A11Y_UNAVAILABLE -> AutoStopReason.NOT_READY_ACCESSIBILITY
            AutoExtractFailure.A11Y_TIMEOUT -> AutoStopReason.EXTRACTION_TIMEOUT
            AutoExtractFailure.NOTHING_READABLE -> AutoStopReason.EXTRACTION_FAILED
        }
        finish(AutoRunState.FAILED, why, reason.name)
    }

    fun onAiResult(result: AiResponseResult) {
        val q = current
        if (state != AutoRunState.RUNNING || phase != AutoPhase.WAITING_AI || q == null || q.questionId != result.questionId) return
        clearTimeout()
        if (!result.isSuccess) {
            val failure = result.failure
            if (isTransient(failure) && aiRetries < cfg.maxRetries) {
                aiRetries++
                ports.cancelAi()
                sendStage()
                return
            }
            aiSync = AutoStep.FAILED
            val why = if (failure == AiFailure.SENDING_TIMEOUT || failure == AiFailure.RESPONSE_TIMEOUT) {
                AutoStopReason.AI_TIMEOUT
            } else {
                AutoStopReason.AI_FAILED
            }
            finish(AutoRunState.FAILED, why, failure?.name ?: result.status.name)
            return
        }
        aiSync = AutoStep.DONE
        phase = AutoPhase.MATCHING
        matching = AutoStep.ACTIVE
        val match = try {
            ports.match(q, result)
        } catch (e: RuntimeException) {
            matching = AutoStep.FAILED
            finish(AutoRunState.FAILED, AutoStopReason.INTERNAL_ERROR, "match_exception")
            return
        }
        if (match.matchStatus != AnswerMatchStatus.MATCHED) {
            matching = AutoStep.FAILED
            val why = when (match.matchStatus) {
                AnswerMatchStatus.AMBIGUOUS, AnswerMatchStatus.NEEDS_REVIEW -> AutoStopReason.MATCH_AMBIGUOUS
                else -> AutoStopReason.MATCH_NONE
            }
            finish(AutoRunState.NEEDS_REVIEW, why, match.matchStatus.name + (match.notes.firstOrNull { it.startsWith("parser:") }?.let { ":" + it.removePrefix("parser:") } ?: ""))
            return
        }
        matching = AutoStep.DONE
        phase = AutoPhase.INTERACTING
        selection = AutoStep.ACTIVE
        ports.prepareForInteraction()
        armTimeout(AutoPhase.INTERACTING, cfg.uiTimeoutMs)
        val started = ports.startInteraction(q, match) {
            if (state == AutoRunState.RUNNING) current?.questionId else null
        }
        if (!started) {
            selection = AutoStep.FAILED
            finish(AutoRunState.FAILED, AutoStopReason.INTERNAL_ERROR, "ui_busy")
            return
        }
        publish()
    }

    fun onUiStatus(questionId: String, status: UiInteractionStatus) {
        if (!state.isActive || phase != AutoPhase.INTERACTING || current?.questionId != questionId) return
        when (status) {
            UiInteractionStatus.READY, UiInteractionStatus.SELECTING, UiInteractionStatus.VERIFYING_SELECTION ->
                selection = AutoStep.ACTIVE
            UiInteractionStatus.SELECTED -> selection = AutoStep.DONE
            UiInteractionStatus.NAVIGATING, UiInteractionStatus.VERIFYING_NAVIGATION -> {
                selection = AutoStep.DONE
                navigation = AutoStep.ACTIVE
            }
            else -> return // terminal: ditangani onUiResult
        }
        publish()
    }

    fun onUiResult(result: UiInteractionResult) {
        val q = current
        if (!state.isActive || phase != AutoPhase.INTERACTING || q == null || q.questionId != result.questionId) return
        clearTimeout()
        val success = result.status == UiInteractionStatus.COMPLETED &&
            result.selectionConfirmed && result.navigationConfirmed && result.newQuestionAvailable
        if (success) {
            completed++
            lastCompletedFingerprint = fingerprint(q)
            selection = AutoStep.DONE
            navigation = AutoStep.DONE
        }
        if (state == AutoRunState.STOPPING) {
            if (!success) {
                selection = if (result.selectionConfirmed) AutoStep.DONE else selection
            }
            finish(AutoRunState.STOPPED, AutoStopReason.USER_STOP, "clicks=${result.clicksDispatched}")
            return
        }
        if (success) {
            if (completed >= limit) {
                finish(AutoRunState.COMPLETED, AutoStopReason.LIMIT_REACHED, null)
            } else {
                phase = AutoPhase.BETWEEN_QUESTIONS
                publish()
                scheduleNext()
            }
            return
        }
        selection = if (result.selectionConfirmed) AutoStep.DONE else AutoStep.FAILED
        navigation = AutoStep.FAILED
        val note = "${result.reason?.name ?: result.status.name} klik=${result.clicksDispatched}"
        when {
            result.status == UiInteractionStatus.FAILED && result.reason == UiReason.TIMEOUT ->
                finish(AutoRunState.FAILED, AutoStopReason.UI_TIMEOUT, note)
            result.status == UiInteractionStatus.FAILED ->
                finish(AutoRunState.FAILED, AutoStopReason.UI_FAILED, note)
            else -> // NEEDS_REVIEW, atau SELECTED/COMPLETED tanpa bukti lengkap: tidak pernah dihitung berhasil
                finish(AutoRunState.NEEDS_REVIEW, AutoStopReason.UI_NEEDS_REVIEW, note)
        }
    }

    // ------------------------------------------------------------------------------------------ Tahap

    private fun beginQuestion() {
        if (state != AutoRunState.RUNNING) return
        val blocker = ports.startBlocker()
        if (blocker != null) {
            finish(AutoRunState.FAILED, blocker, null)
            return
        }
        current = null
        extractRetries = 0
        aiRetries = 0
        resetSteps()
        startExtractionStage()
    }

    private fun startExtractionStage() {
        phase = AutoPhase.EXTRACTING
        detection = AutoStep.ACTIVE
        ports.prepareForExtraction()
        if (!ports.startExtraction()) {
            detection = AutoStep.FAILED
            finish(AutoRunState.FAILED, AutoStopReason.BUSY_OTHER_FEATURE, "extraction_busy")
            return
        }
        armTimeout(AutoPhase.EXTRACTING, cfg.extractTimeoutMs)
        publish()
    }

    private fun sendStage() {
        val q = current
        if (q == null) {
            finish(AutoRunState.FAILED, AutoStopReason.INTERNAL_ERROR, "no_question")
            return
        }
        phase = AutoPhase.WAITING_AI
        aiSync = AutoStep.ACTIVE
        when (ports.sendToAi(q)) {
            AutoSendOutcome.SENT -> {
                armTimeout(AutoPhase.WAITING_AI, cfg.aiTimeoutMs)
                publish()
            }
            AutoSendOutcome.NO_INTERNET -> {
                aiSync = AutoStep.FAILED
                finish(AutoRunState.FAILED, AutoStopReason.NO_INTERNET, null)
            }
            AutoSendOutcome.BROWSER_UNAVAILABLE -> {
                aiSync = AutoStep.FAILED
                finish(AutoRunState.FAILED, AutoStopReason.BROWSER_UNAVAILABLE, null)
            }
            AutoSendOutcome.FAILED -> {
                aiSync = AutoStep.FAILED
                finish(AutoRunState.FAILED, AutoStopReason.AI_FAILED, "send_failed")
            }
            AutoSendOutcome.PROMPT_FAILED -> {
                aiSync = AutoStep.FAILED
                finish(AutoRunState.FAILED, AutoStopReason.PROMPT_FAILED, "prompt_failed")
            }
        }
    }

    private fun onStageTimeout(armed: AutoPhase) {
        timeout = null
        if (!state.isActive || phase != armed) return
        when (armed) {
            AutoPhase.EXTRACTING -> {
                ports.cancelExtraction()
                if (state == AutoRunState.RUNNING && extractRetries < cfg.maxRetries) {
                    extractRetries++
                    startExtractionStage()
                } else {
                    detection = AutoStep.FAILED
                    finish(AutoRunState.FAILED, AutoStopReason.EXTRACTION_TIMEOUT, null)
                }
            }
            AutoPhase.WAITING_AI -> {
                ports.cancelAi()
                if (aiRetries < cfg.maxRetries) {
                    aiRetries++
                    sendStage()
                } else {
                    aiSync = AutoStep.FAILED
                    finish(AutoRunState.FAILED, AutoStopReason.AI_TIMEOUT, "controller_timeout")
                }
            }
            AutoPhase.INTERACTING -> {
                ports.cancelInteraction()
                if (state == AutoRunState.STOPPING) {
                    finish(AutoRunState.STOPPED, AutoStopReason.USER_STOP, "ui_unresponsive")
                } else {
                    finish(AutoRunState.FAILED, AutoStopReason.UI_TIMEOUT, "controller_timeout")
                }
            }
            else -> Unit
        }
    }

    private fun scheduleNext() {
        clearNext()
        val r = Runnable {
            nextQuestion = null
            if (state == AutoRunState.RUNNING && phase == AutoPhase.BETWEEN_QUESTIONS) beginQuestion()
        }
        nextQuestion = r
        main.postDelayed(r, cfg.interQuestionDelayMs)
    }

    // ------------------------------------------------------------------------------------------ Utilitas

    private fun finish(newState: AutoRunState, reason: AutoStopReason, detailText: String?) {
        clearTimeout()
        clearNext()
        val failed = newState == AutoRunState.FAILED || newState == AutoRunState.NEEDS_REVIEW
        fun settle(s: AutoStep): AutoStep = if (s == AutoStep.ACTIVE) (if (failed) AutoStep.FAILED else AutoStep.PENDING) else s
        detection = settle(detection)
        aiSync = settle(aiSync)
        matching = settle(matching)
        selection = settle(selection)
        navigation = settle(navigation)
        state = newState
        stopReason = reason
        detail = detailText
        phase = AutoPhase.IDLE
        publish()
        ports.onFinished()
    }

    private fun resetSteps() {
        detection = AutoStep.PENDING
        aiSync = AutoStep.PENDING
        matching = AutoStep.PENDING
        selection = AutoStep.PENDING
        navigation = AutoStep.PENDING
    }

    private fun armTimeout(armed: AutoPhase, ms: Long) {
        clearTimeout()
        val r = Runnable { onStageTimeout(armed) }
        timeout = r
        main.postDelayed(r, ms)
    }

    private fun clearTimeout() {
        timeout?.let { main.remove(it) }
        timeout = null
    }

    private fun clearNext() {
        nextQuestion?.let { main.remove(it) }
        nextQuestion = null
    }

    private fun publish() {
        if (!released) onChanged(snapshot())
    }

    private fun issuesOf(p: ParsedQuestion): String? =
        p.issues.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name }

    private fun isTransient(f: AiFailure?): Boolean = when (f) {
        AiFailure.SENDING_TIMEOUT, AiFailure.RESPONSE_TIMEOUT, AiFailure.EMPTY_RESPONSE,
        AiFailure.EXTRACTION_FAILURE, AiFailure.STALE_RESPONSE -> true
        else -> false
    }

    companion object {
        /** Sidik jari pertanyaan (teks soal + teks opsi, dinormalkan) untuk mendeteksi soal yang sama berulang. */
        fun fingerprint(q: ParsedQuestion): String {
            fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()
            return norm(q.questionText) + "|" + q.options.joinToString("|") { norm(it.optionText) }
        }
    }
}
