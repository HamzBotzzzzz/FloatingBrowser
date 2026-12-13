package com.ilham.floatingbrowser

/**
 * Stage 17.5A: AutomaticAnswerEngine — pemilik orkestrasi Automatic Answer (Kotlin murni, dapat diuji di JVM).
 *
 *   Hasil ekstraksi Stage 11 (lewat [AutoExtractionResult])
 *      -> Stage 13 Question & Option Parser
 *      -> Stage 12 AI Response Synchronization (milik engine, lewat [AiSyncPort])
 *      -> Stage 15 Answer Matching
 *      -> Stage 16 UI Interaction & Verification (+ Stage 14 Navigation Detection)
 *      -> soal berikutnya, sampai batas batch.
 *
 * Engine memiliki: [AutomaticAnswerController] (state machine, lifecycle, counter, retry, timeout, duplicate guard),
 * [NavigationStore]+[NavigationDetectionController] (14), [AnswerMatchStore] (15), [UiActionController] (16),
 * pasangan soal yang sedang diproses, dan sinkronisasi AI (12). Semua modul Stage 12-16 yang sudah ada dipakai ulang.
 *
 * Yang BUKAN milik engine (disediakan [AutomaticAnswerHost]): hal yang terikat Android — jendela, WebView, Accessibility,
 * capture/OCR, koneksi internet. Pointer Hybrid tidak memakai engine ini sama sekali.
 *
 * Semua fungsi publik dipanggil dari main thread.
 */

/** Penghubung ke dunia Android. Diimplementasikan FloatingService; tidak ada logika Automatic Answer di dalamnya. */
interface AutomaticAnswerHost {
    val main: NavigationMainPoster

    fun accessibilityReady(): Boolean
    /** True bila Pointer Mode / izin capture tertunda / ekstraksi sedang dipakai fitur lain. */
    fun otherFeatureBusy(): Boolean
    fun hasInternet(): Boolean
    /** Ukuran layar nyata (lebar, tinggi) dalam piksel. */
    fun screenSize(): Pair<Int, Int>

    fun prepareForExtraction()
    /** Mulai SATU ekstraksi Stage 11 (mekanisme yang sama dengan Pointer; tidak ada ekstraksi baru). False bila sibuk. */
    fun startExtraction(): Boolean
    fun cancelExtraction()

    /** Buka Google AI Mode dengan [prompt] di WebView service. Hanya navigasi/tampilan; Stage 12 dikelola engine. */
    fun openAiMode(prompt: String): AutoSendOutcome

    fun prepareForInteraction()
    fun onFinished()

    // Sumber data Stage 14/16 (Accessibility / OCR). Dipanggil di thread latar (kecuali dinyatakan lain).
    fun readUiScreen(w: Int, h: Int): UiScreenRead
    fun clickUiTarget(target: ClickTarget, w: Int, h: Int): ClickOutcome
    fun readNavigation(w: Int, h: Int): NavigationRead
    fun runNavigationOcr(session: NavigationDetectionController.Session, w: Int, h: Int, done: (NavigationRead) -> Unit)

    // Umpan balik untuk jalur manual (adb) yang sudah ada sejak Stage 14/16.
    fun onNavigationNotice(result: NavigationDetectionResult, manual: Boolean)
    fun onManualUiResult(result: UiInteractionResult)
    fun log(message: String)
}

/** Sinkronisasi respons AI (Stage 12). Adapter Android membungkus [AiResponseProvider]; tes memakai palsu. */
interface AiSyncPort {
    val isActive: Boolean
    fun begin(payload: QuestionPayload, prompt: String)
    fun onSent()
    fun cancel()
    fun onNavigationError(message: String)
    fun release()
}

interface AiSyncListener {
    fun onStatus(questionId: String, status: AiProcessStatus)
    fun onResult(result: AiResponseResult)
}

/**
 * Antarmuka hasil ekstraksi untuk Automatic Answer. Diisi oleh adapter dari hasil Stage 11 TANPA mengubah teksnya
 * dan tanpa memengaruhi hasil yang dipakai Pointer Hybrid.
 */
sealed class AutoExtractionResult {
    class Success(val text: String) : AutoExtractionResult()
    class Failure(val reason: AutoExtractFailure) : AutoExtractionResult()
}

enum class ManualUiOutcome { STARTED, BUSY, NO_ANSWER, BATCH_ACTIVE }

class AutomaticAnswerEngine(
    private val host: AutomaticAnswerHost,
    aiSyncFactory: (AiSyncListener) -> AiSyncPort,
    private val cfg: AutoAnswerConfig = AutoAnswerConfig(),
    private val parserConfig: ParserConfig = ParserConfig(maxChars = AiModePrompt.MAX_QUESTION_CHARS),
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Dipanggil (main thread) setiap state engine berubah; sumber tunggal untuk Automatic Answer UI. */
    private val onSnapshot: (AutoAnswerSnapshot) -> Unit
) {
    val batchOptions: List<Int> get() = cfg.batchOptions

    @Volatile private var released = false
    private val navigationStore = NavigationStore()
    private val answerStore = AnswerMatchStore()
    @Volatile private var pendingParsed: ParsedQuestion? = null
    @Volatile private var navW = 0
    @Volatile private var navH = 0
    private var navManual = false

    private val aiSync: AiSyncPort = aiSyncFactory(object : AiSyncListener {
        override fun onStatus(questionId: String, status: AiProcessStatus) {
            host.log("AI [$questionId] -> $status")
        }

        override fun onResult(result: AiResponseResult) {
            if (released) return
            controller.onAiResult(result) // controller menolak bila bukan fase/soal aktif (hasil basi/ganda)
        }
    })

    private val navigationController: NavigationDetectionController = NavigationDetectionController(
        main = host.main,
        clock = clock,
        accessibilitySource = { host.readNavigation(navW, navH) },
        ocrSource = { session, done -> host.runNavigationOcr(session, navW, navH, done) },
        store = navigationStore,
        listener = { r ->
            val manual = navManual
            navManual = false
            if (!released) host.onNavigationNotice(r, manual)
        }
    )

    private val uiController: UiActionController = UiActionController(
        main = host.main,
        clock = clock,
        reader = UiScreenReader { host.readUiScreen(navW, navH) },
        clicker = UiClicker { target -> host.clickUiTarget(target, navW, navH) },
        sleeper = UiSleeper { ms ->
            try { Thread.sleep(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        },
        navigationStore = navigationStore,
        cfg = UiInteractionConfig(),
        listener = object : UiActionController.Listener {
            override fun onStatus(questionId: String, status: UiInteractionStatus) {
                host.log("UI [$questionId] -> $status")
                if (!released && controller.isActive) controller.onUiStatus(questionId, status)
            }

            override fun onResult(result: UiInteractionResult) {
                if (released) return
                if (controller.isActive) controller.onUiResult(result) else host.onManualUiResult(result)
            }
        }
    )

    /** Seluruh Stage 12-16 dijalankan lewat port ini; controller hanya mengurus urutan dan state. */
    private val ports: AutoAnswerPorts = object : AutoAnswerPorts {
        override fun startBlocker(): AutoStopReason? = when {
            !host.accessibilityReady() -> AutoStopReason.NOT_READY_ACCESSIBILITY
            host.otherFeatureBusy() || aiSync.isActive || uiController.isBusy -> AutoStopReason.BUSY_OTHER_FEATURE
            else -> null
        }

        override fun prepareForExtraction() = host.prepareForExtraction()
        override fun startExtraction(): Boolean = host.startExtraction()
        override fun cancelExtraction() = host.cancelExtraction()

        // Stage 13
        // Stage 17.7.1: hanya struktur opsi yang jelas rusak (label tidak berurutan terbaca sebagai opsi) yang ditata ulang;
        // QuestionParser dan jalur Pointer tidak diubah.
        override fun parse(text: String): ParsedQuestion = AutoAnswerOptionRepair.repair(QuestionParser.parse(text, cfg = parserConfig))

        // Stage 12: baseline dicatat SEBELUM navigasi, pemantauan dimulai SETELAH navigasi.
        override fun sendToAi(parsed: ParsedQuestion): AutoSendOutcome {
            if (!host.hasInternet()) return AutoSendOutcome.NO_INTERNET
            // Stage 17.7: prompt khusus Automatic Answer (instruksi default + soal + SELURUH opsi, satu permintaan).
            // Prompt Pointer ([AiModePrompt]) tidak dipakai di sini.
            val built = AutoAnswerPrompt.build(parsed)
            if (!built.isOk) {
                host.log("Auto: prompt gagal dibentuk (${built.status})")
                return AutoSendOutcome.PROMPT_FAILED
            }
            val prompt = built.prompt
            pendingParsed = parsed
            aiSync.begin(QuestionPayload.fromParsed(parsed), prompt)
            val outcome = try {
                host.openAiMode(prompt)
            } catch (e: RuntimeException) {
                AutoSendOutcome.FAILED
            }
            if (outcome == AutoSendOutcome.SENT) aiSync.onSent() else aiSync.cancel()
            return outcome
        }

        override fun cancelAi() = aiSync.cancel()

        // Stage 15
        override fun match(parsed: ParsedQuestion, ai: AiResponseResult): AnswerMatchResult {
            // Stage 17.7: respons hanya sah untuk soal+opsi yang prompt-nya dikirim; selebihnya basi.
            // Respons diparse dulu (AutoAnswerResponseParser); hanya jawaban terverifikasi yang diteruskan ke AnswerMatcher.
            val sent = pendingParsed
            val am = if (sent == null || sent.questionId != parsed.questionId || sent.fingerprint != parsed.fingerprint) {
                AutoAnswerResponseParser.stale(parsed, ai, clock())
            } else {
                AutoAnswerResponseParser.resolve(parsed, ai, nowMs = clock())
            }
            answerStore.update(am)
            host.log("Auto: pencocokan $am")
            // Stage 17.7.1: diagnosis ringkas hanya saat pencocokan gagal (log saja; tidak masuk UI utama).
            if (am.matchStatus != AnswerMatchStatus.MATCHED) {
                host.log(AutoAnswerDiagnostics.report(parsed, ai.responseText, AutoAnswerResponseParser.parse(parsed, ai.responseText), am))
            }
            return am
        }

        override fun prepareForInteraction() = host.prepareForInteraction()

        // Stage 16 (memakai deteksi Stage 14 lewat navigationStore)
        override fun startInteraction(parsed: ParsedQuestion, match: AnswerMatchResult, activeQuestionId: () -> String?): Boolean {
            if (uiController.isBusy) return false
            refreshScreenSize()
            return uiController.run(parsed, match, activeQuestionId, true)
        }

        override fun cancelInteraction() = uiController.cancel()
        override fun onFinished() = host.onFinished()
    }

    private val controller: AutomaticAnswerController = AutomaticAnswerController(host.main, ports, cfg) { snapshot -> onSnapshot(snapshot) }

    // ------------------------------------------------------------------------------------------ API untuk UI

    val isActive: Boolean get() = !released && controller.isActive
    fun snapshot(): AutoAnswerSnapshot = controller.snapshot()
    fun start(): Boolean = controller.start()
    fun stop() = controller.stop()
    fun setLimit(n: Int): Boolean = controller.setLimit(n)

    // ------------------------------------------------------------------------------------------ Input dari Stage 11 / WebView

    /** Hasil ekstraksi Stage 11 untuk batch. Diabaikan bila batch tidak aktif atau tidak sedang menunggu ekstraksi. */
    fun onExtraction(result: AutoExtractionResult) {
        if (released) return
        when (result) {
            is AutoExtractionResult.Success -> controller.onExtractionSuccess(result.text)
            is AutoExtractionResult.Failure -> controller.onExtractionFailure(result.reason)
        }
    }

    /** Galat halaman utama WebView -> pemantau respons AI (hook Stage 12). Aman tanpa proses AI aktif. */
    fun onBrowserNavigationError(message: String) { if (!released) aiSync.onNavigationError(message) }

    // ------------------------------------------------------------------------------------------ Jalur manual (adb) Stage 14/16

    /** Stage 14 manual: hanya membaca layar, tidak mengklik. */
    fun detectNavigationManual() {
        if (released || navigationController.isBusy) return
        refreshScreenSize()
        navManual = true
        navigationController.detect()
    }

    /** Stage 16 manual: satu siklus untuk soal terakhir yang diproses engine ini. Ditolak saat batch aktif. */
    fun runManualUiCycle(navigate: Boolean): ManualUiOutcome {
        if (released) return ManualUiOutcome.BUSY
        if (controller.isActive) return ManualUiOutcome.BATCH_ACTIVE
        if (uiController.isBusy) return ManualUiOutcome.BUSY
        val pq = pendingParsed
        val am = pq?.let { answerStore.forQuestion(it) }
        if (pq == null || am == null) return ManualUiOutcome.NO_ANSWER
        refreshScreenSize()
        return if (uiController.run(pq, am, { pendingParsed?.questionId }, navigate)) ManualUiOutcome.STARTED else ManualUiOutcome.BUSY
    }

    fun cancelManualUiCycle() { uiController.cancel() }

    /** Keputusan pencocokan terakhir + navigasi segar (Stage 15 -> 16). Hanya data. */
    fun latestAnswerDecision(): AnswerDecision? = answerStore.decision(navigationStore, clock())
    fun latestNavigation(): NavigationDetectionResult? = navigationStore.latest()

    // ------------------------------------------------------------------------------------------ Lifecycle

    /** Service berhenti: hentikan batch/timer/siklus dan lepas modul Stage 12-16 milik engine. */
    fun release() {
        if (released) return
        controller.stop()
        controller.release()
        released = true
        navigationController.release()
        uiController.release()
        aiSync.release()
    }

    private fun refreshScreenSize() {
        val (w, h) = host.screenSize()
        navW = w
        navH = h
    }
}
