package com.ilham.floatingbrowser

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.io.File
import kotlin.math.roundToInt

/**
 * Foreground service yang memiliki floating bubble, jendela browser, jendela File Manager,
 * dan satu-satunya WebView. Hanya ada satu instance service; memanggil start berulang kali
 * tidak membuat bubble ganda.
 *
 * Siklus browser:
 *  - Tap bubble pertama kali -> WebView + BrowserWindow dibuat (sekali).
 *  - Minimize                -> window disembunyikan, WebView tetap hidup, bubble kembali.
 *  - Tap bubble lagi         -> window yang sama ditampilkan, halaman tidak berubah.
 *  - Close / service berhenti -> WebView dihancurkan. Tap bubble berikutnya membuat yang baru.
 *
 * Siklus File Manager (jendela kedua, hanya ada selama ada permintaan upload):
 *  - Website meminta file    -> FileManagerWindow dibuka di atas BrowserWindow. Browser tetap hidup.
 *  - Pilih file              -> File Manager ditutup, URI dikirim lewat UploadBridge.
 *  - Close pada File Manager -> dianggap batal, callback diselesaikan dengan null.
 */
class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: BubbleView? = null
    private var browserWindow: BrowserWindow? = null
    private var webView: WebView? = null
    private var appOps: AppOpsManager? = null
    private val session by lazy { SessionStore(this) }
    private var lastRecoveryAt = 0L

    // Stage 10.2: konfigurasi dari Bubble Studio diterapkan ke bubble aktif tanpa restart service.
    private val bubbleStore by lazy { BubbleConfigStore(this) }
    private val applyBubbleConfig = Runnable { bubble?.applyConfig(bubbleStore.load()) }
    private val bubbleConfigListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && key.startsWith(BubbleConfig.LAST_POSITION_KEY_PREFIX)) return@OnSharedPreferenceChangeListener
        // Satu penyimpanan mengubah banyak kunci; gabungkan menjadi satu penerapan.
        mainHandler.removeCallbacks(applyBubbleConfig)
        mainHandler.postDelayed(applyBubbleConfig, BUBBLE_APPLY_DELAY_MS)
    }

    private enum class Mode { NONE, BROWSER, POINTER }
    private var activeMode = Mode.NONE
    private var modeMenu: ModeMenuWindow? = null
    // Tap di luar menu yang jatuh di bubble juga memicu klik bubble; klik itu diabaikan agar menu tidak langsung muncul lagi.
    private var menuOutsideAt = 0L
    private var pointerOverlay: PointerOverlay? = null
    // Selection (koordinat view) yang diingat selama menunggu izin capture; dipulihkan bila izin ditolak.
    private var savedSelection: RectF? = null
    private var screenGrabber: ScreenGrabber? = null
    private var pendingCaptureRect: RectF? = null
    private val ocrExecutor = Executors.newSingleThreadExecutor()

    // Stage 11: orkestrator OCR (primer) -> Accessibility (fallback). Dibuat di onCreate (butuh context service).
    private lateinit var extraction: HybridExtractionController
    // Stage 12: sinkronisasi respons Google AI Mode (pantau, ambil, validasi). Dibuat di onCreate.
    private lateinit var aiProvider: AiResponseProvider
    private val parserConfig = ParserConfig(maxChars = MAX_QUESTION_CHARS)

    // Stage 15: pencocokan jawaban AI dengan opsi (hanya keputusan; tidak mengklik). pendingParsed = pertanyaan
    // yang sedang menunggu respons; id-nya dicocokkan dengan id respons oleh AnswerMatcher.
    private val answerStore = AnswerMatchStore()
    @Volatile private var pendingParsed: ParsedQuestion? = null

    // Stage 16: satu siklus UI Interaction tervalidasi (pilih opsi -> verifikasi -> Next -> verifikasi). Dipicu manual
    // (adb / ACTION_RUN_UI_CYCLE); tidak ada loop otomatis (Stage 17). Memakai answerStore (Stage 15) + navigationStore (Stage 14).
    private lateinit var uiController: UiActionController
    private val uiListener = object : UiActionController.Listener {
        override fun onStatus(questionId: String, status: UiInteractionStatus) {
            Log.d(TAG, "UI [$questionId] -> $status")
            if (autoActive) autoController.onUiStatus(questionId, status) // Stage 17
        }

        override fun onResult(result: UiInteractionResult) {
            Log.i(TAG, "UI hasil ${result.status} alasan=${result.reason} klik=${result.clicksDispatched} " +
                "pilihan=${result.selectedOptionLabel} terkonfirmasi=${result.selectionConfirmed} " +
                "navigasi=${result.navigationType} terkonfirmasi=${result.navigationConfirmed} catatan=${result.notes}")
            if (!isRunning) return
            if (autoActive) { autoController.onUiResult(result); return } // Stage 17: batch memegang hasil; tanpa toast per soal
            val msg = when (result.status) {
                UiInteractionStatus.COMPLETED -> getString(R.string.s16_completed, result.selectedOptionLabel.orEmpty())
                UiInteractionStatus.SELECTED -> getString(R.string.s16_selected, result.selectedOptionLabel.orEmpty())
                UiInteractionStatus.NEEDS_REVIEW -> getString(R.string.s16_needs_review, result.reason?.name.orEmpty())
                else -> getString(R.string.s16_failed, result.reason?.name.orEmpty())
            }
            Toast.makeText(this@FloatingService, msg, Toast.LENGTH_LONG).show()
        }
    }

    // Stage 17: Automatic Answer. Controller/state/lifecycle sendiri (tidak bergantung pada Pointer Overlay) yang hanya
    // MENYAMBUNG ke mesin Stage 11-16 lewat autoPorts. Dibuat di onCreate, hidup selama service hidup; jendelanya terpisah.
    private lateinit var autoController: AutomaticAnswerController
    private var autoWindow: AutomaticAnswerWindow? = null
    private var autoWindowX: Int? = null
    private var autoWindowY: Int? = null
    // Area baca terakhir yang dikonfirmasi lewat Pointer (hanya DIBACA; konfigurasi Pointer tidak diubah). Null -> layar penuh.
    private var lastPointerRegion: RectF? = null
    private val autoActive: Boolean get() = ::autoController.isInitialized && autoController.isActive
    private val autoPorts = object : AutoAnswerPorts {
        override fun startBlocker(): AutoStopReason? = when {
            !AccessibilityReaderService.isReady(this@FloatingService) -> AutoStopReason.NOT_READY_ACCESSIBILITY
            activeMode == Mode.POINTER || pointerOverlay != null || pendingCaptureRect != null ||
                extraction.isBusy || aiProvider.isActive || uiController.isBusy -> AutoStopReason.BUSY_OTHER_FEATURE
            else -> null
        }

        override fun prepareForExtraction() {
            // Aplikasi target harus terlihat: jendela AI disembunyikan, bubble disembunyikan selama batch.
            if (activeMode == Mode.BROWSER) { browserWindow?.hide(); activeMode = Mode.NONE }
            bubble?.visibility = View.GONE
            mainHandler.removeCallbacks(aiCheckRunnable)
        }

        override fun startExtraction(): Boolean {
            if (extraction.isBusy) return false
            val size = realScreenSize(windowManager)
            val region = lastPointerRegion?.let { RectF(it) } ?: RectF(0f, 0f, size.x.toFloat(), size.y.toFloat())
            val usePrimary = screenGrabber?.isActive == true
            // Jendela sendiri tidak boleh ikut tertangkap OCR (Accessibility sudah melewati jendela milik aplikasi ini).
            if (usePrimary) autoWindow?.setCaptureHidden(true)
            val started = extraction.start(region, usePrimary)
            if (!started) autoWindow?.setCaptureHidden(false)
            return started
        }

        override fun cancelExtraction() {
            extraction.cancel()
            autoWindow?.setCaptureHidden(false)
        }

        override fun parse(text: String): ParsedQuestion = QuestionParser.parse(text, cfg = parserConfig)

        override fun sendToAi(parsed: ParsedQuestion): AutoSendOutcome {
            val outcome = when (dispatchToAiMode(parsed)) {
                AiDispatch.SENT -> AutoSendOutcome.SENT
                AiDispatch.NO_INTERNET -> AutoSendOutcome.NO_INTERNET
                AiDispatch.BROWSER_UNAVAILABLE -> AutoSendOutcome.BROWSER_UNAVAILABLE
                AiDispatch.FAILED -> AutoSendOutcome.FAILED
            }
            if (outcome == AutoSendOutcome.SENT) {
                raiseAutoWindow() // jendela browser baru tampil; Automatic Answer tetap di atas
            } else if (activeMode == Mode.BROWSER) {
                activeMode = Mode.NONE // pengiriman gagal setelah mode diset: jangan tertinggal di BROWSER tanpa jendela
            }
            return outcome
        }

        override fun cancelAi() { aiProvider.cancel() }

        override fun match(parsed: ParsedQuestion, ai: AiResponseResult): AnswerMatchResult {
            val am = AnswerMatcher.match(parsed, ai)
            answerStore.update(am)
            Log.i(TAG, "Auto: pencocokan $am")
            return am
        }

        override fun prepareForInteraction() {
            // Tampilkan kembali aplikasi target (WebView dipertahankan, hanya jendelanya disembunyikan).
            browserWindow?.hide()
            if (activeMode == Mode.BROWSER) activeMode = Mode.NONE
            mainHandler.removeCallbacks(aiCheckRunnable)
        }

        override fun startInteraction(parsed: ParsedQuestion, match: AnswerMatchResult, activeQuestionId: () -> String?): Boolean {
            if (uiController.isBusy) return false
            val size = realScreenSize(windowManager)
            navScreenW = size.x
            navScreenH = size.y
            return uiController.run(parsed, match, activeQuestionId, true)
        }

        override fun cancelInteraction() { if (::uiController.isInitialized) uiController.cancel() }

        override fun onFinished() {
            autoWindow?.setCaptureHidden(false)
            if (activeMode != Mode.BROWSER) revealBubble() // jendela AI yang masih tampil tetap menyembunyikan bubble seperti Browser Mode
        }
    }

    // Stage 14: deteksi elemen navigasi (hanya membaca; tidak pernah mengklik). Berdiri sendiri dari Stage 12/13.
    private val navigationStore = NavigationStore()
    private lateinit var navigationController: NavigationDetectionController
    @Volatile private var navScreenW = 0
    @Volatile private var navScreenH = 0
    private var navManual = false
    private val navigationListener = NavigationDetectionController.Listener { r ->
        Log.i(TAG, "Navigasi ${r.detectionStatus} primer=${r.primaryNavigation?.navigationType} " +
            "elemen=${r.detectedElements.size} berubah=${r.changedFromPrevious} catatan=${r.notes}")
        if (navManual && isRunning) {
            val msg = when (r.detectionStatus) {
                NavigationDetectionStatus.FOUND -> getString(R.string.s14_found, r.primaryNavigation?.label.orEmpty())
                NavigationDetectionStatus.NOT_FOUND -> getString(R.string.s14_not_found)
                NavigationDetectionStatus.AMBIGUOUS -> getString(R.string.s14_ambiguous)
                NavigationDetectionStatus.DISABLED -> getString(R.string.s14_disabled)
                NavigationDetectionStatus.NEEDS_REVIEW -> getString(R.string.s14_needs_review)
                NavigationDetectionStatus.UNAVAILABLE -> getString(R.string.s14_unavailable)
                NavigationDetectionStatus.FAILED -> getString(R.string.s14_failed)
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        navManual = false
    }
    private val aiListener = object : AiResponseProvider.Listener {
        override fun onStatus(questionId: String, status: AiProcessStatus) {
            Log.d(TAG, "AI [$questionId] -> $status")
        }

        override fun onResult(result: AiResponseResult) {
            if (!isRunning) return
            // Stage 17: bila batch Automatic Answer aktif, hasil Stage 12 menjadi miliknya (pencocokan lewat port; Stage 14 dideteksi oleh Stage 16).
            if (autoActive) { autoController.onAiResult(result); return }
            val message = if (result.isSuccess) {
                getString(R.string.s12_ok, result.responseText.length)
            } else {
                getString(when (result.failure ?: AiFailure.INVALID_RESPONSE) {
                    AiFailure.SENDING_TIMEOUT -> R.string.s12_err_sending_timeout
                    AiFailure.RESPONSE_TIMEOUT -> R.string.s12_err_response_timeout
                    AiFailure.EMPTY_RESPONSE -> R.string.s12_err_empty
                    AiFailure.EXTRACTION_FAILURE -> R.string.s12_err_extraction
                    AiFailure.NAVIGATION_FAILURE -> R.string.s12_err_navigation
                    AiFailure.STALE_RESPONSE -> R.string.s12_err_stale
                    AiFailure.INVALID_RESPONSE -> R.string.s12_err_invalid
                })
            }
            Toast.makeText(this@FloatingService, message, Toast.LENGTH_LONG).show()
            // Stage 15: cocokkan respons dengan opsi hasil parsing (Stage 13) lewat questionId.
            pendingParsed?.let { pq ->
                val am = AnswerMatcher.match(pq, result)
                answerStore.update(am)
                Log.i(TAG, "Pencocokan $am")
                if (result.isSuccess) {
                    Toast.makeText(this@FloatingService, when (am.matchStatus) {
                        AnswerMatchStatus.MATCHED -> getString(R.string.s15_matched, am.matchedOptionLabel.orEmpty())
                        AnswerMatchStatus.AMBIGUOUS -> getString(R.string.s15_ambiguous)
                        AnswerMatchStatus.NO_MATCH -> getString(R.string.s15_no_match)
                        AnswerMatchStatus.NEEDS_REVIEW -> getString(R.string.s15_needs_review)
                        AnswerMatchStatus.QUESTION_ID_MISMATCH -> getString(R.string.s15_mismatch)
                        AnswerMatchStatus.INVALID_RESPONSE -> getString(R.string.s15_invalid)
                    }, Toast.LENGTH_SHORT).show()
                }
            }
            // Stage 14: setelah respons AI sukses, deteksi tombol navigasi (hanya mencatat; tidak mengklik).
            if (result.isSuccess) requestNavigationDetection(manual = false)
        }
    }

    private val extractionListener = object : HybridExtractionController.Listener {
        override fun onSuccess(text: String, source: HybridExtractionController.Source) {
            if (!isRunning) return
            if (autoActive) { // Stage 17: hasil Stage 11 untuk batch; jalur Pointer di bawah tidak tersentuh
                autoWindow?.setCaptureHidden(false)
                autoController.onExtractionSuccess(text)
                return
            }
            if (activeMode != Mode.POINTER) return
            Log.i(TAG, "Ekstraksi berhasil via $source (${text.length} karakter)")
            // Stage 13: Ekstraksi (Stage 11) -> Question Parser -> (hanya VALID) -> AI Request (Stage 12).
            val parsed = QuestionParser.parse(text, cfg = parserConfig)
            Log.i(TAG, "Parser [${parsed.questionId}] ${parsed.parsingStatus} " +
                "opsi=${parsed.options.size} masalah=${parsed.issues}")
            if (REQUIRE_VALID_PARSE && !parsed.isValid) {
                failAndRetry(parseFailureMessage(parsed)) // tidak ada payload palsu yang dikirim
                return
            }
            sendToAiMode(parsed) // satu-satunya jalur pengiriman ke Google AI Mode (Stage 9.2)
        }

        override fun onFailure(reason: HybridExtractionController.Failure) {
            if (!isRunning) return
            if (autoActive) { // Stage 17
                autoWindow?.setCaptureHidden(false)
                autoController.onExtractionFailure(when (reason) {
                    HybridExtractionController.Failure.NOTHING_READABLE -> AutoExtractFailure.NOTHING_READABLE
                    HybridExtractionController.Failure.NOTHING_READABLE_A11Y_OFF,
                    HybridExtractionController.Failure.A11Y_NOT_CONNECTED -> AutoExtractFailure.A11Y_UNAVAILABLE
                    HybridExtractionController.Failure.A11Y_TIMEOUT -> AutoExtractFailure.A11Y_TIMEOUT
                })
                return
            }
            if (activeMode != Mode.POINTER) return
            val message = when (reason) {
                HybridExtractionController.Failure.NOTHING_READABLE -> R.string.s11_err_nothing
                HybridExtractionController.Failure.NOTHING_READABLE_A11Y_OFF -> R.string.s11_err_nothing_a11y_off
                HybridExtractionController.Failure.A11Y_NOT_CONNECTED -> R.string.s11_err_a11y_not_connected
                HybridExtractionController.Failure.A11Y_TIMEOUT -> R.string.s11_err_a11y_timeout
            }
            failAndRetry(getString(message))
        }
    }

    // File Manager. Posisi dan ukuran diingat selama service hidup; folder selalu mulai dari root.
    private var fileManager: FileManagerWindow? = null
    private var lastFileManagerBounds: Rect? = null

    // Dipanggil ketika izin overlay diubah (misalnya dicabut dari Pengaturan saat bubble aktif).
    private val overlayOpListener = AppOpsManager.OnOpChangedListener { _, _ ->
        mainHandler.post {
            if (!Settings.canDrawOverlays(this@FloatingService)) stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        extraction = HybridExtractionController(
            this, mainHandler,
            { rect, session, done -> runPrimaryEngine(rect, session, done) },
            extractionListener
        )
        aiProvider = AiResponseProvider(
            mainHandler,
            { script, callback ->
                // WebView milik service dipakai apa adanya; bila sudah dihancurkan, hasilnya null.
                val web = webView
                if (web == null) callback(null) else web.evaluateJavascript(script) { value -> callback(value) }
            },
            aiListener
        )
        navigationController = NavigationDetectionController(
            main = object : NavigationMainPoster {
                override fun post(r: Runnable) { mainHandler.post(r) }
                override fun postDelayed(r: Runnable, delayMs: Long) { mainHandler.postDelayed(r, delayMs) }
                override fun remove(r: Runnable) { mainHandler.removeCallbacks(r) }
            },
            clock = { System.currentTimeMillis() },
            accessibilitySource = {
                val svc = AccessibilityReaderService.instance
                if (svc == null || !AccessibilityReaderService.isEnabled(this)) NavigationRead.Unavailable
                else svc.readNavigation(navScreenW, navScreenH)
            },
            ocrSource = { session, done -> runNavigationOcr(session, done) },
            store = navigationStore,
            listener = navigationListener
        )
        uiController = UiActionController(
            main = object : NavigationMainPoster {
                override fun post(r: Runnable) { mainHandler.post(r) }
                override fun postDelayed(r: Runnable, delayMs: Long) { mainHandler.postDelayed(r, delayMs) }
                override fun remove(r: Runnable) { mainHandler.removeCallbacks(r) }
            },
            clock = { System.currentTimeMillis() },
            reader = UiScreenReader {
                val svc = AccessibilityReaderService.instance
                val enabled = AccessibilityReaderService.isEnabled(this)
                if (!enabled) UiScreenRead.Unavailable(permissionRevoked = true)
                else if (svc == null) UiScreenRead.Unavailable(permissionRevoked = false)
                else svc.readUiScreen(navScreenW, navScreenH)
            },
            clicker = UiClicker { target ->
                val svc = AccessibilityReaderService.instance
                if (svc == null || !AccessibilityReaderService.isEnabled(this)) ClickOutcome.SERVICE_UNAVAILABLE
                else svc.clickUiTarget(target, navScreenW, navScreenH)
            },
            sleeper = UiSleeper { ms ->
                try { Thread.sleep(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            },
            navigationStore = navigationStore,
            cfg = UiInteractionConfig(),
            listener = uiListener
        )
        autoController = AutomaticAnswerController(
            main = object : NavigationMainPoster {
                override fun post(r: Runnable) { mainHandler.post(r) }
                override fun postDelayed(r: Runnable, delayMs: Long) { mainHandler.postDelayed(r, delayMs) }
                override fun remove(r: Runnable) { mainHandler.removeCallbacks(r) }
            },
            ports = autoPorts,
            onChanged = { snapshot -> autoWindow?.render(snapshot) }
        )
        createNotificationChannel()
        // Izin URI sisa Tahap 6/6.5 (pemilih sistem dan pemilih folder) tidak dipakai lagi.
        StorageAccess.releaseLegacyUriPermissions(contentResolver)
        bubbleStore.registerChangeListener(bubbleConfigListener)
        bubbleHidden = false
        isRunning = true
        stateListener?.invoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_PROJECTION_DENIED -> { onProjectionDenied(); return stopIfNoBubble() }
            // Stage 10.4: pemulihan bubble yang disembunyikan (tombol notifikasi / MainActivity).
            ACTION_SHOW_BUBBLE -> { showHiddenBubble(); return stopIfNoBubble() }
            // Stage 14: deteksi navigasi manual (mis. adb). Hanya membaca layar; tidak mengklik apa pun.
            ACTION_DETECT_NAVIGATION -> {
                if (isRunning && bubble != null) requestNavigationDetection(manual = true)
                return stopIfNoBubble()
            }
            // Stage 16: satu siklus UI Interaction manual (mis. adb). EXTRA_UI_NAVIGATE=false -> hanya pilih opsi.
            ACTION_RUN_UI_CYCLE -> {
                if (isRunning && bubble != null) startUiCycle(intent?.getBooleanExtra(EXTRA_UI_NAVIGATE, true) ?: true)
                return stopIfNoBubble()
            }
            ACTION_STOP_UI_CYCLE -> {
                if (::uiController.isInitialized) uiController.cancel()
                return stopIfNoBubble()
            }
            // Stage 17: hentikan batch Automatic Answer (mis. adb). Aman dipanggil kapan saja.
            ACTION_STOP_AUTO_ANSWER -> {
                if (::autoController.isInitialized) autoController.stop()
                return stopIfNoBubble()
            }
            // Quick Access dari MainActivity: memakai fungsi mode yang sama dengan menu bubble.
            ACTION_OPEN_BROWSER, ACTION_OPEN_POINTER -> {
                if (isRunning && bubble != null) {
                    removeModeMenu()
                    if (intent?.action == ACTION_OPEN_BROWSER) switchToBrowser() else openPointerMode()
                }
                return stopIfNoBubble()
            }
        }
        val projectionData: Intent? = if (intent?.hasExtra(EXTRA_PROJECTION_DATA) == true) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
        } else null
        val projectionCode = intent?.getIntExtra(EXTRA_PROJECTION_CODE, 0) ?: 0

        // Wajib dipanggil cepat setelah startForegroundService(). Tipe mediaProjection hanya dipakai
        // setelah pengguna menyetujui dialog (data ada) atau saat sesi sudah aktif.
        try {
            val withProjection = projectionData != null || screenGrabber?.isActive == true
            if (withProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "startForeground gagal", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (bubble == null) {
            if (!showBubble()) {
                stopSelf()
                return START_NOT_STICKY
            }
            watchOverlayPermission()
        }
        if (projectionData != null) startProjection(projectionCode, projectionData)
        return START_NOT_STICKY
    }

    /**
     * Stage 10.5: intent aksi (show bubble, buka mode, izin ditolak) yang tiba saat service baru saja
     * dibuat tanpa bubble (mis. tombol notifikasi basi) tidak boleh meninggalkan service kosong dengan
     * isRunning=true tanpa foreground. Service yang sudah punya bubble tidak terpengaruh.
     */
    private fun stopIfNoBubble(): Int {
        if (bubble == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotasi: hitung ulang batas layar dan pastikan bubble & window tetap di dalamnya.
        // WebView tidak dibuat ulang. Dipanggil lagi sebentar kemudian karena sebagian perangkat
        // memperbarui ukuran layar sedikit terlambat; kedua pemanggilan idempotent.
        mainHandler.post { refitToScreen() }
        mainHandler.postDelayed({ refitToScreen() }, REFIT_DELAY_MS)
    }

    private fun refitToScreen() {
        removeModeMenu() // posisi menu mengikuti bubble; buka lagi setelah rotasi
        bubble?.restorePosition()
        browserWindow?.fitToScreen()
        fileManager?.fitToScreen()
        autoWindow?.refit()
    }

    override fun onDestroy() {
        bubbleStore.unregisterChangeListener(bubbleConfigListener)
        appOps?.stopWatchingMode(overlayOpListener)
        appOps = null
        mainHandler.removeCallbacksAndMessages(null)
        removeModeMenu()
        releaseAutoAnswer() // Stage 17: lepas timer batch + tutup jendela sebelum mesin yang dipakainya dilepas
        invalidateOcr()
        extraction.release()
        if (::navigationController.isInitialized) navigationController.release()
        if (::uiController.isInitialized) uiController.release()
        if (::aiProvider.isInitialized) aiProvider.release()
        ocrExecutor.shutdownNow()
        screenGrabber?.release(); screenGrabber = null
        closePointerOverlay()
        destroyBrowser()
        closeFileManager()
        removeBubble()
        isRunning = false
        bubbleHidden = false
        // STOP/OFF yang sebenarnya (tombol, notifikasi, izin overlay dicabut): sesi password hangus.
        // Minimize/close browser tidak melewati sini.
        AuthSession.reset()
        stateListener?.invoke()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- Bubble

    private fun showBubble(): Boolean {
        // Ukuran dan posisi awal ditentukan BubbleView dari konfigurasi Bubble Studio.
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val view = BubbleView(this, windowManager, params) { onBubbleTap() }
        return try {
            windowManager.addView(view, params)
            bubble = view
            true
        } catch (e: RuntimeException) {
            // BadTokenException / SecurityException, misalnya izin overlay hilang.
            Log.w(TAG, "Gagal menampilkan bubble", e)
            false
        }
    }

    private fun removeBubble() {
        val view = bubble ?: return
        bubble = null
        try {
            windowManager.removeViewImmediate(view)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Bubble sudah tidak terpasang", e)
        }
    }

    /**
     * Tap bubble membuka floating menu. Saat Stealth ON, BubbleView sendiri yang menangani tap
     * (keluar dari stealth, Stage 10.3) dan tidak pernah memanggil ini, jadi menu tidak muncul otomatis.
     */
    private fun onBubbleTap() {
        if (SystemClock.uptimeMillis() - menuOutsideAt < OUTSIDE_TAP_GUARD_MS) return
        if (modeMenu != null) { closeModeMenu(); return } // tap bubble lagi = tutup menu
        showModeMenu()
    }

    private fun showModeMenu() {
        removeModeMenu()
        val anchor = bubble?.visualBounds() ?: return
        val menu = ModeMenuWindow(this,
            onBrowser = { switchToBrowser() },
            onPointer = { openPointerMode() },
            onAutomatic = { openAutoAnswer() },
            onHide = { hideBubble() },
            onSettings = { openBubbleSettings() },
            onOutside = { menuOutsideAt = SystemClock.uptimeMillis(); closeModeMenu() },
            onClosed = { view -> if (modeMenu === view) modeMenu = null; detachMenuView(view) })
        try {
            val params = menu.buildParams(anchor, usableBounds(windowManager, resources))
            windowManager.addView(menu, params)
            modeMenu = menu
            menu.animateIn()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Mode menu gagal dibuka", e)
        }
    }

    /** Tutup menu dengan animasi (tap di luar, tap bubble lagi). */
    private fun closeModeMenu() {
        modeMenu?.dismiss()
    }

    /** Lepas menu segera tanpa animasi (service berhenti, rotasi, mode dibuka dari MainActivity). */
    private fun removeModeMenu() {
        val view = modeMenu ?: return
        modeMenu = null
        view.release()
        detachMenuView(view)
    }

    private fun detachMenuView(view: ModeMenuWindow) {
        try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { }
    }

    /** Hide Bubble: hanya menyembunyikan tampilan. FloatingService tetap berjalan. */
    private fun hideBubble() {
        bubbleHidden = true
        bubble?.visibility = View.GONE
        refreshNotification()
        stateListener?.invoke()
        Toast.makeText(this, R.string.s104_toast_hidden, Toast.LENGTH_LONG).show()
    }

    /** Pulihkan bubble yang disembunyikan. Bila browser/pointer sedang aktif, bubble muncul setelah mode itu selesai. */
    private fun showHiddenBubble() {
        if (!isRunning || bubble == null || !bubbleHidden) return
        bubbleHidden = false
        refreshNotification()
        stateListener?.invoke()
        if (activeMode == Mode.NONE) revealBubble()
    }

    /** Semua jalur yang mengembalikan bubble (minimize, close, batal pointer, dll) lewat sini agar Hide Bubble dihormati. */
    private fun revealBubble() {
        if (bubbleHidden) return
        bubble?.let { view ->
            view.visibility = View.VISIBLE
            view.restorePosition()
        }
    }

    /** Settings = Bubble Studio. Diluncurkan selagi overlay masih terlihat (izin SYSTEM_ALERT_WINDOW). */
    private fun openBubbleSettings() {
        try {
            startActivity(Intent(this, BubbleStudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Bubble Studio gagal dibuka", e)
            Toast.makeText(this, R.string.s104_toast_settings_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun switchToBrowser() {
        invalidateOcr()
        // Pointer overlay dilepas sebelum browser ditampilkan.
        pendingCaptureRect = null; savedSelection = null
        closePointerOverlay()
        activeMode = Mode.BROWSER
        openBrowser()
    }

    /** Pointer Mode: overlay langsung tampil. Sesi MediaProjection sudah disiapkan saat aktivasi. */
    private fun openPointerMode() {
        if (autoActive) { // Stage 17: ekstraksi/AI sedang dipakai batch; Pointer tidak boleh berbagi mesin yang sama
            Toast.makeText(this, R.string.s17_toast_pointer_busy, Toast.LENGTH_LONG).show()
            return
        }
        invalidateOcr()
        aiProvider.cancel() // pertanyaan baru menggantikan penantian respons sebelumnya
        closePointerOverlay()
        closeBrowserForModeSwitch()
        activeMode = Mode.POINTER
        savedSelection = null
        showPointerOverlay(null)
    }

    private fun closeBrowserForModeSwitch() {
        // File chooser UI must not remain layered over Pointer Mode.
        if (fileManager != null) cancelPick()
        // Preserve the existing WebView instance/session; only remove its visible window.
        browserWindow?.hide()
        browserWindow?.visibility = View.GONE
        revealBubble()
    }

    private fun openBrowser() {
        // File Manager yang sedang terbuka adalah jendela mandiri: tidak dibatalkan saat browser dibuka.
        val window = browserWindow ?: createBrowser()
        if (window == null) {
            activeMode = Mode.NONE
            showBubbleAgain()
            return
        }
        try {
            activeMode = Mode.BROWSER
            bubble?.visibility = View.GONE
            window.show()
        } catch (error: RuntimeException) {
            Log.e(TAG, "Browser window gagal ditampilkan", error)
            activeMode = Mode.NONE
            showBubbleAgain()
            Toast.makeText(this, R.string.toast_webview_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Dibuat sekali; dipakai ulang sampai ditutup. Mengembalikan null jika gagal. */
    private fun createBrowser(): BrowserWindow? {
        // Context bertema agar EditText/WebView punya tema yang benar di luar Activity.
        val themed: Context = ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar)

        val web = try {
            WebView(themed)
        } catch (e: RuntimeException) {
            // Mis. Android System WebView sedang diperbarui/dinonaktifkan.
            Log.w(TAG, "WebView tidak tersedia", e)
            Toast.makeText(this, R.string.toast_webview_unavailable, Toast.LENGTH_LONG).show()
            return null
        }

        val params = BrowserWindow.createParams(windowManager, resources)
        val window = BrowserWindow(
            themed, windowManager, params, web,
            onMinimize = { minimizeBrowser() },
            onClose = { mainHandler.post { closeBrowser() } },
            onUrlChanged = { url -> session.saveUrl(url) },
            onRendererGone = { recoverBrowser() },
            onFileChooser = { callback, params -> handleFileChooser(callback, params) }
        )

        try {
            windowManager.addView(window, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gagal menampilkan jendela browser", e)
            window.prepareForRemoval()
            web.destroy()
            return null
        }

        webView = web
        browserWindow = window
        // Stage 12: galat halaman utama diteruskan ke pemantau respons AI (hook yang sudah disediakan BrowserWindow).
        window.onMainFrameError = { message -> aiProvider.onNavigationError(message) }
        // Restore memakai WebView yang sama (tidak lewat sini). Jalur ini hanya untuk WebView baru:
        // URL tersimpan (mis. setelah process death) atau halaman awal.
        window.loadStartPage(session.lastUrl())
        return window
    }

    /**
     * Website meminta file. FileManagerWindow dibuka sebagai jendela kedua di atas browser;
     * BrowserWindow dan WebView tidak disentuh. Callback diselesaikan oleh UploadBridge
     * (file dipilih, dibatalkan, atau gagal) dan tidak boleh menggantung.
     */
    private fun handleFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ) {
        val window = browserWindow
        // Hanya dari jendela yang sedang dilihat pengguna; halaman tersembunyi tidak boleh membuka picker.
        if (window == null || window.visibility != View.VISIBLE) {
            callback.onReceiveValue(null)
            return
        }

        val request = UploadBridge.Request(
            mimeTypes = UploadBridge.normalizeMimeTypes(params.acceptTypes),
            allowMultiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        )
        // Callback lama (bila ada) otomatis diselesaikan dengan null.
        UploadBridge.begin(callback, request)

        if (!openFileManager(request)) {
            UploadBridge.cancel()
        }
    }

    // ---------------------------------------------------------------- File Manager

    /** Buka File Manager, atau pakai ulang yang sudah terbuka (tidak pernah ada dua). */
    private fun openFileManager(request: UploadBridge.Request): Boolean {
        fileManager?.let { existing ->
            existing.setRequest(request)
            existing.show()
            return true
        }

        val themed: Context = ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar)
        val params = FileManagerWindow.createParams(windowManager, resources, lastFileManagerBounds)

        val window = try {
            FileManagerWindow(
                themed, windowManager, params, request,
                onPick = { file -> mainHandler.post { finishPick(file) } },
                onCancel = { mainHandler.post { cancelPick() } },
                onOpenSettings = { mainHandler.post { openStorageSettings() } }
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gagal membuat File Manager", e)
            Toast.makeText(this, R.string.toast_fm_unavailable, Toast.LENGTH_LONG).show()
            return false
        }

        try {
            // Ditambahkan setelah BrowserWindow, sehingga tampil di atasnya.
            windowManager.addView(window, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gagal menampilkan File Manager", e)
            window.dispose()
            Toast.makeText(this, R.string.toast_fm_unavailable, Toast.LENGTH_LONG).show()
            return false
        }

        fileManager = window
        return true
    }

    /** Tutup File Manager. Idempotent; tidak menyentuh callback upload. */
    private fun closeFileManager() {
        val window = fileManager ?: return
        fileManager = null
        lastFileManagerBounds = window.geometry()
        window.dispose()
        try {
            windowManager.removeViewImmediate(window)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "File Manager sudah tidak terpasang", e)
        }
    }

    /**
     * File dipilih: tutup File Manager lebih dulu, lalu selesaikan callback WebView dengan URI
     * content:// (UploadFileProvider) yang dibaca WebView lewat ContentResolver.
     */
    private fun finishPick(file: File) {
        if (fileManager == null) return // sudah ditutup/dibatalkan
        closeFileManager()
        UploadBridge.deliver(arrayOf(UploadFileProvider.uriFor(this, file)))
    }

    /** Tombol Close pada File Manager = batal. */
    private fun cancelPick() {
        if (fileManager == null) return
        closeFileManager()
        UploadBridge.cancel()
    }

    // ---------------------------------------------------------------- Izin penyimpanan

    /**
     * Pengguna menekan "Buka pengaturan" di File Manager (izin belum ada / dicabut).
     * Halaman pengaturan menutupi layar, jadi upload dibatalkan dan browser di-minimize;
     * pengguna menekan bubble dan mengulang upload setelah memberi izin.
     */
    private fun openStorageSettings() {
        if (fileManager == null) return
        // Diluncurkan SELAGI jendela masih terlihat (izin SYSTEM_ALERT_WINDOW mengizinkan
        // service memulai activity), baru kemudian jendela disembunyikan.
        if (!StorageAccess.openSettings(this)) {
            Toast.makeText(this, R.string.toast_settings_failed, Toast.LENGTH_LONG).show()
            return
        }
        cancelPick()
        minimizeBrowser()
    }

    /** Minimize: hanya menyembunyikan window. WebView, riwayat, dan scroll tidak disentuh. */
    private fun minimizeBrowser() {
        activeMode = Mode.NONE
        webView?.url?.let { session.saveUrl(it) }
        browserWindow?.hide()
        revealBubble()
    }

    /** Close: WebView dihancurkan dan sesi tersimpan dihapus. Bubble tetap ada. */
    private fun closeBrowser() {
        activeMode = Mode.NONE
        destroyBrowser()
        session.clear()
        revealBubble()
    }

    /**
     * WebView rusak (proses renderer mati). Bangun ulang dari URL terakhir; scroll dan form hilang.
     * Bila terjadi berulang dalam waktu singkat, URL dibuang agar tidak terjebak loop crash.
     */
    private fun recoverBrowser() {
        val window = browserWindow ?: return
        val wasVisible = window.visibility == View.VISIBLE
        val now = SystemClock.elapsedRealtime()
        val repeated = now - lastRecoveryAt < RECOVERY_WINDOW_MS
        lastRecoveryAt = now

        destroyBrowser()
        if (repeated) session.clear()
        Toast.makeText(this, R.string.toast_recovered, Toast.LENGTH_SHORT).show()

        if (wasVisible) {
            openBrowser()
        } else {
            revealBubble()
        }
    }

    /**
     * Urutan penting: simpan URL, lepas WebView dari hierarki, lepas window, baru destroy().
     * URL tetap tersimpan di sini; closeBrowser() yang menghapusnya.
     */
    private fun destroyBrowser() {
        val window = browserWindow ?: return
        val web = webView
        browserWindow = null
        webView = null

        // Upload yang menggantung: File Manager ditutup dan callback diselesaikan dengan null
        // SEBELUM WebView dihancurkan. Izin folder tidak dilepas (dipakai upload berikutnya).
        closeFileManager()
        UploadBridge.cancel()

        web?.url?.let { session.saveUrl(it) }
        window.releaseFocus()
        window.prepareForRemoval()
        try {
            windowManager.removeViewImmediate(window)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Jendela browser sudah tidak terpasang", e)
        }
        web?.destroy()
    }

    // ---------------------------------------------------------------- Pointer / screen capture

    private fun showPointerOverlay(initial: RectF?) {
        closePointerOverlay()
        val overlay = PointerOverlay(this,
            onCancel = { cancelPointerMode() },
            onConfirm = { screenRect -> confirmSelection(screenRect) },
            initialSelection = initial)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            windowManager.addView(overlay, params)
            pointerOverlay = overlay
            bubble?.visibility = View.GONE // selection menutupi layar; bubble tidak diperlukan
        } catch (e: RuntimeException) {
            Log.e(TAG, "Pointer overlay gagal ditampilkan", e)
            activeMode = Mode.NONE; showBubbleAgain()
            Toast.makeText(this, R.string.pointer_overlay_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Tombol X: batalkan selection. Tidak ada capture, tidak ada izin yang diminta. */
    private fun cancelPointerMode() {
        invalidateOcr()
        pendingCaptureRect = null
        savedSelection = null
        closePointerOverlay()
        activeMode = Mode.NONE
        showBubbleAgain()
    }

    // ---------------------------------------------------------------- MediaProjection (satu sesi)

    private fun startProjection(code: Int, data: Intent) {
        val grabber = screenGrabber ?: ScreenGrabber(this, windowManager, mainHandler) { onProjectionEnded() }
            .also { screenGrabber = it }
        if (!grabber.start(code, data)) {
            pendingCaptureRect = null
            Toast.makeText(this, "Sesi Screen Capture gagal dimulai. Tekan ✓ untuk meminta izin ulang.", Toast.LENGTH_LONG).show()
            if (activeMode == Mode.POINTER && pointerOverlay == null) showPointerOverlay(savedSelection)
            return
        }
        val rect = pendingCaptureRect
        pendingCaptureRect = null
        if (rect != null && activeMode == Mode.POINTER) startExtraction(rect, usePrimary = true)
    }

    /** Sistem menghentikan proyeksi (mis. dari status bar). Token lama tidak dipakai lagi. */
    private fun onProjectionEnded() {
        Toast.makeText(this,
            "Sesi Screen Capture dihentikan sistem. Tekan ✓ lagi untuk meminta izin ulang.",
            Toast.LENGTH_LONG).show()
    }

    private fun onProjectionDenied() {
        pendingCaptureRect = null
        Toast.makeText(this,
            "Izin Screen Capture ditolak. Tekan ✓ untuk mencoba lagi atau ✕ untuk membatalkan.",
            Toast.LENGTH_LONG).show()
        if (activeMode == Mode.POINTER && pointerOverlay == null) showPointerOverlay(savedSelection)
    }

    // ---------------------------------------------------------------- Centang -> capture -> OCR -> AI Mode

    /**
     * Tombol centang -> satu proses ekstraksi terpadu (Stage 11).
     *  - Sesi MediaProjection aktif: OCR primer, lalu Aksesibilitas otomatis bila OCR tidak cukup.
     *  - Sesi mati tetapi Layanan Aksesibilitas siap: langsung Aksesibilitas (tanpa dialog izin).
     *  - Keduanya tidak tersedia: izin Screen Capture diminta lewat dialog resmi Android (perilaku Stage 9.2);
     *    sesi lama yang tidak valid tidak pernah dipakai ulang diam-diam.
     */
    private fun confirmSelection(screenRect: RectF) {
        if (extraction.isBusy) return // satu permintaan aktif; ✓ ganda tidak membuat pengiriman kedua
        lastPointerRegion = RectF(screenRect) // Stage 17: area baca yang dipakai Automatic Answer (hanya salinan)
        savedSelection = pointerOverlay?.selectionSnapshot()
        val grabber = screenGrabber
        if (grabber != null && grabber.isActive) {
            startExtraction(screenRect, usePrimary = true)
            return
        }
        if (AccessibilityReaderService.isReady(this)) {
            startExtraction(screenRect, usePrimary = false)
            return
        }
        pendingCaptureRect = screenRect
        try {
            startActivity(Intent(this, CapturePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closePointerOverlay()
            bubble?.visibility = View.GONE
        } catch (e: RuntimeException) {
            Log.e(TAG, "Dialog izin capture gagal dibuka", e)
            pendingCaptureRect = null
            Toast.makeText(this, R.string.pointer_permission_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Satu keadaan "memuat" untuk seluruh proses (OCR dan fallback): satu toast, overlay disembunyikan. */
    private fun startExtraction(screenRect: RectF, usePrimary: Boolean) {
        if (extraction.isBusy) return // jangan pernah ada dua permintaan sekaligus
        // Overlay dilepas dulu agar tidak ikut tertangkap atau terbaca.
        closePointerOverlay()
        bubble?.visibility = View.GONE
        mainHandler.removeCallbacks(aiCheckRunnable)
        Toast.makeText(this, "Membaca teks…", Toast.LENGTH_SHORT).show()
        extraction.start(screenRect, usePrimary)
    }

    /**
     * Mesin primer (implementasi Stage 9.2 dipakai ulang): satu frame -> crop -> cek frame seragam ->
     * ML Kit OCR. Capture berhasil secara teknis tetapi seragam (hitam/kosong, mis. konten terlindungi)
     * TIDAK dianggap hasil. Kerja berat di luar main thread; bitmap selalu dilepas. Memanggil [done]
     * tepat satu kali, kecuali bila [session] dibatalkan.
     */
    private fun runPrimaryEngine(
        rect: RectF,
        session: HybridExtractionController.Session,
        done: (HybridExtractionController.PrimaryOutcome) -> Unit
    ) {
        val grabber = screenGrabber
        if (grabber == null || !grabber.isActive || !grabber.prepareForCapture()) {
            done(HybridExtractionController.PrimaryOutcome.Unusable("capture_unavailable"))
            return
        }
        // Beri waktu frame baru dirender setelah overlay dilepas.
        mainHandler.postDelayed({
            if (session.cancelled) return@postDelayed
            if (!isRunning || (activeMode != Mode.POINTER && !autoActive)) { extraction.cancel(); return@postDelayed }
            ocrExecutor.execute {
                var bitmap: Bitmap? = null
                try {
                    val cropped = grabber.grabCrop(rect)
                    bitmap = cropped
                    if (session.cancelled) { cropped.recycle(); return@execute }
                    if (FrameQuality.isUniform(cropped)) {
                        cropped.recycle()
                        done(HybridExtractionController.PrimaryOutcome.Unusable("uniform_frame"))
                        return@execute
                    }
                    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    recognizer.process(InputImage.fromBitmap(cropped, 0))
                        .addOnSuccessListener { result ->
                            val text = result.textBlocks.joinToString("\n\n") { block ->
                                block.lines.joinToString("\n") { line -> line.text }
                            }.trim()
                            done(HybridExtractionController.PrimaryOutcome.Text(text))
                        }
                        .addOnFailureListener { error ->
                            Log.e(TAG, "ML Kit OCR gagal", error)
                            done(HybridExtractionController.PrimaryOutcome.Unusable("ocr_error"))
                        }
                        .addOnCompleteListener {
                            bitmap?.recycle(); bitmap = null
                            recognizer.close()
                        }
                } catch (error: Exception) {
                    bitmap?.recycle()
                    Log.e(TAG, "Capture/crop gagal", error)
                    done(HybridExtractionController.PrimaryOutcome.Unusable("capture_error"))
                }
            }
        }, OVERLAY_SETTLE_MS)
    }

    /** Kegagalan: beri tahu lewat toast dan kembalikan Pointer dengan area yang sama (retry). Tidak ke MainActivity. */
    /** Stage 13: pesan kegagalan parsing (INVALID / NEEDS_REVIEW) — tidak ada yang dikirim ke AI. */
    private fun parseFailureMessage(p: ParsedQuestion): String {
        val reasons = p.issues.joinToString(", ") { issue ->
            getString(when (issue) {
                ParseIssue.EMPTY_INPUT -> R.string.s13_i_empty_input
                ParseIssue.EMPTY_QUESTION -> R.string.s13_i_empty_question
                ParseIssue.NO_OPTIONS -> R.string.s13_i_no_options
                ParseIssue.SINGLE_OPTION -> R.string.s13_i_single_option
                ParseIssue.EMPTY_OPTION -> R.string.s13_i_empty_option
                ParseIssue.DUPLICATE_LABELS -> R.string.s13_i_dup_labels
                ParseIssue.DUPLICATE_OPTION_TEXT -> R.string.s13_i_dup_text
                ParseIssue.INCOMPLETE_OPTIONS -> R.string.s13_i_incomplete
                ParseIssue.MISSING_FIRST_OPTION -> R.string.s13_i_missing_first
                ParseIssue.MIXED_FORMAT -> R.string.s13_i_mixed
                ParseIssue.AMBIGUOUS_STRUCTURE -> R.string.s13_i_ambiguous
                ParseIssue.SUSPICIOUS_TRAILING_TEXT -> R.string.s13_i_trailing
                ParseIssue.TOO_LONG -> R.string.s13_i_too_long
            })
        }
        return getString(
            if (p.parsingStatus == ParsingStatus.INVALID) R.string.s13_err_invalid else R.string.s13_err_review,
            reasons
        )
    }

    private fun failAndRetry(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        activeMode = Mode.POINTER
        showPointerOverlay(savedSelection)
    }

    /** Batalkan ekstraksi yang berjalan (pindah mode, batal, service berhenti) dan pemeriksaan AI Mode tertunda. */
    private fun invalidateOcr() {
        if (::extraction.isInitialized) extraction.cancel()
        mainHandler.removeCallbacks(aiCheckRunnable)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hasInternet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Teks OCR -> Google AI Mode lewat URL pencarian AI Mode (udm=50&q=...). Parameter ini dipakai
     * Chrome pada omnibox AI Mode, tetapi TIDAK didokumentasikan resmi oleh Google. Tidak ada
     * selector DOM dan tidak ada clipboard: pertanyaan ikut di URL sehingga langsung diproses.
     */
    private fun sendToAiMode(parsedIn: ParsedQuestion) {
        when (dispatchToAiMode(parsedIn)) {
            AiDispatch.SENT -> Unit
            AiDispatch.NO_INTERNET -> failAndRetry("Tidak ada koneksi internet. Sambungkan lalu tekan ✓ lagi.")
            AiDispatch.BROWSER_UNAVAILABLE -> failAndRetry("Browser tidak dapat dibuka. Coba lagi.")
            AiDispatch.FAILED -> failAndRetry("Google AI Mode gagal dibuka. Coba lagi.")
        }
    }

    private enum class AiDispatch { SENT, NO_INTERNET, BROWSER_UNAVAILABLE, FAILED }

    /**
     * Pengiriman ke AI Mode (isi lama sendToAiMode, Stage 9.2/12, tidak diubah). Dipisah agar Pointer ([sendToAiMode], yang
     * menangani kegagalan dengan failAndRetry) dan Automatic Answer (Stage 17, lewat autoPorts) memakai SATU jalur pengiriman.
     */
    private fun dispatchToAiMode(parsedIn: ParsedQuestion): AiDispatch {
        if (!hasInternet()) return AiDispatch.NO_INTERNET
        var parsed = parsedIn
        var question = parsed.rawText
        if (question.length > MAX_QUESTION_CHARS) {
            // Hanya tercapai bila REQUIRE_VALID_PARSE=false (jalur lama); ID pertanyaan tetap dipertahankan.
            question = question.take(MAX_QUESTION_CHARS)
            parsed = QuestionParser.parse(question, parsed.sourceTimestamp, parsed.questionId, parserConfig)
            Toast.makeText(this,
                "Teks terlalu panjang; hanya $MAX_QUESTION_CHARS karakter pertama yang dikirim.",
                Toast.LENGTH_LONG).show()
        }
        val prompt = "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\n$question"
        val url = GOOGLE_AI_MODE_URL + Uri.encode(prompt)

        closePointerOverlay()
        val window = browserWindow ?: createBrowser() ?: return AiDispatch.BROWSER_UNAVAILABLE
        try {
            activeMode = Mode.BROWSER
            bubble?.visibility = View.GONE
            // Stage 12: catat dokumen yang tampil SEBELUM navigasi (pembeda respons lama), lalu kirim seperti biasa.
            pendingParsed = parsed // Stage 15
            aiProvider.begin(QuestionPayload.fromParsed(parsed), prompt)
            window.navigate(url)
            window.show()
            savedSelection = null
            mainHandler.removeCallbacks(aiCheckRunnable)
            mainHandler.postDelayed(aiCheckRunnable, AI_CHECK_DELAY_MS)
            aiProvider.onSent()
            return AiDispatch.SENT
        } catch (error: RuntimeException) {
            aiProvider.cancel()
            Log.e(TAG, "Google AI Mode gagal dibuka", error)
            window.hide()
            return AiDispatch.FAILED
        }
    }

    // ---------------------------------------------------------------- Stage 17: Automatic Answer (jendela + lifecycle)

    /** Buka jendela Automatic Answer. Tidak membuka Pointer Overlay dan tidak menyentuh mode aktif atau konfigurasi Pointer. */
    private fun openAutoAnswer() {
        val existing = autoWindow
        if (existing != null) { raiseAutoWindow(); return }
        val view = AutomaticAnswerWindow(
            this,
            AutomaticAnswerWindow.createParams(windowManager, resources, autoWindowX, autoWindowY),
            windowManager,
            AutoAnswerConfig().batchOptions,
            usableArea = { usableBounds(windowManager, resources) },
            onStart = { autoController.start() },
            onStop = { autoController.stop() },
            onLimit = { n -> autoController.setLimit(n) },
            onClose = { closeAutoAnswer() }
        )
        try {
            windowManager.addView(view, view.params)
            autoWindow = view
            view.render(autoController.snapshot()) // selalu mencerminkan keadaan controller yang sebenarnya
        } catch (e: RuntimeException) {
            Log.w(TAG, "Jendela Automatic Answer gagal dibuka", e)
        }
    }

    /** Tutup jendela. Batch yang sedang berjalan dihentikan dulu secara aman; controller tetap hidup bersama service. */
    private fun closeAutoAnswer() {
        if (::autoController.isInitialized) autoController.stop()
        removeAutoWindow()
    }

    private fun removeAutoWindow() {
        val view = autoWindow ?: return
        autoWindow = null
        autoWindowX = view.params.x
        autoWindowY = view.params.y
        try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { }
    }

    /** Pasang ulang di atas jendela lain (mis. browser yang baru ditampilkan). */
    private fun raiseAutoWindow() {
        val view = autoWindow ?: return
        try {
            windowManager.removeViewImmediate(view)
            windowManager.addView(view, view.params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Jendela Automatic Answer gagal dinaikkan", e)
            autoWindow = null
        }
    }

    private fun releaseAutoAnswer() {
        if (::autoController.isInitialized) autoController.release()
        removeAutoWindow()
    }

    // ---------------------------------------------------------------- Stage 16: UI Interaction

    /**
     * Mulai SATU siklus: jawaban tervalidasi (Stage 15) -> pilih opsi -> verifikasi -> (opsional) Next (Stage 14) -> verifikasi.
     * Hanya untuk aplikasi/halaman yang diizinkan pengguna lewat izin Accessibility. Tidak pernah dipanggil otomatis.
     */
    private fun startUiCycle(navigate: Boolean) {
        if (!::uiController.isInitialized) return
        if (uiController.isBusy) {
            Toast.makeText(this, getString(R.string.s16_busy), Toast.LENGTH_SHORT).show()
            return
        }
        val pq = pendingParsed
        val am = pq?.let { answerStore.forQuestion(it.questionId) }
        if (pq == null || am == null) {
            Toast.makeText(this, getString(R.string.s16_no_answer), Toast.LENGTH_LONG).show()
            return
        }
        val size = realScreenSize(windowManager)
        navScreenW = size.x
        navScreenH = size.y
        uiController.run(pq, am, { pendingParsed?.questionId }, navigate)
    }

    // ---------------------------------------------------------------- Stage 14: deteksi navigasi

    /**
     * Stage 15 -> Stage 16: keputusan pencocokan terakhir + navigasi Stage 14 yang masih segar (bila ada).
     * Hanya data; tidak ada aksi. Null bila belum ada hasil pencocokan.
     */
    fun latestAnswerDecision(): AnswerDecision? = answerStore.decision(navigationStore, System.currentTimeMillis())

    /** Hasil deteksi terakhir untuk tahap UI Interaction berikutnya (null bila belum ada). */
    fun latestNavigation(): NavigationDetectionResult? = navigationStore.latest()

    /**
     * Mulai satu deteksi elemen navigasi. HANYA MEMBACA: tidak ada klik, gestur, atau perpindahan halaman.
     * Pemicu otomatis (setelah respons AI) dilewati bila tidak ada sumber data, agar hasil yang baik
     * tidak tertimpa status UNAVAILABLE.
     */
    private fun requestNavigationDetection(manual: Boolean) {
        if (!::navigationController.isInitialized || navigationController.isBusy) return
        if (!manual && !AccessibilityReaderService.isReady(this) && screenGrabber?.isActive != true) return
        val size = realScreenSize(windowManager)
        navScreenW = size.x
        navScreenH = size.y
        if (manual) navManual = true
        navigationController.detect()
    }

    /**
     * Sumber OCR untuk deteksi navigasi (mekanisme Stage 11 dipakai ulang: ScreenGrabber + ML Kit, tanpa
     * capture baru). Hanya bila sesi capture aktif dan jendela browser tidak tampil (agar teks AI Mode tidak
     * terbaca sebagai layar target). Garis teks yang dikenali dikirim lengkap dengan bounds-nya.
     */
    private fun runNavigationOcr(session: NavigationDetectionController.Session, done: (NavigationRead) -> Unit) {
        val grabber = screenGrabber
        val w = navScreenW
        val h = navScreenH
        if (grabber == null || !grabber.isActive || activeMode == Mode.BROWSER || w < 1 || h < 1 || !grabber.prepareForCapture()) {
            done(NavigationRead.Unavailable)
            return
        }
        ocrExecutor.execute {
            if (session.cancelled) return@execute
            var bitmap: Bitmap? = null
            try {
                val full = grabber.grabCrop(RectF(0f, 0f, w.toFloat(), h.toFloat()))
                bitmap = full
                if (session.cancelled) { full.recycle(); return@execute }
                if (FrameQuality.isUniform(full)) {
                    full.recycle()
                    done(NavigationRead.Unavailable)
                    return@execute
                }
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                recognizer.process(InputImage.fromBitmap(full, 0))
                    .addOnSuccessListener { result ->
                        val candidates = ArrayList<NavCandidate>()
                        val texts = ArrayList<String>()
                        for (block in result.textBlocks) for (line in block.lines) {
                            val t = line.text
                            if (t.length <= 80) texts.add(t)
                            if (NavigationLabels.classify(t) == null) continue
                            val b = line.boundingBox
                            candidates.add(NavCandidate(
                                label = t,
                                bounds = b?.let { NavBounds(it.left, it.top, it.right, it.bottom) },
                                source = NavigationSource.OCR,
                                isEnabled = true,
                                enabledKnown = false // status enabled tidak terlihat dari piksel
                            ))
                        }
                        done(NavigationRead.Snapshot(NavScreenSnapshot(candidates, texts, w, h)))
                    }
                    .addOnFailureListener { error ->
                        Log.e(TAG, "OCR navigasi gagal", error)
                        done(NavigationRead.Unavailable)
                    }
                    .addOnCompleteListener {
                        bitmap?.recycle(); bitmap = null
                        recognizer.close()
                    }
            } catch (error: Exception) {
                bitmap?.recycle()
                Log.e(TAG, "Capture navigasi gagal", error)
                done(NavigationRead.Unavailable)
            }
        }
    }

    /** Bukan bukti AI selesai menjawab; hanya memberi tahu bila halaman AI Mode jelas tidak terbuka. */
    private val aiCheckRunnable = Runnable {
        if (!isRunning || activeMode != Mode.BROWSER) return@Runnable
        val current = webView?.url.orEmpty()
        if (!current.contains("udm=50")) {
            Toast.makeText(this,
                "Halaman AI Mode belum terbuka (mungkin diarahkan ke halaman lain atau jaringan lambat). Periksa jendela browser.",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun closePointerOverlay() {
        val overlay = pointerOverlay ?: return
        pointerOverlay = null
        try { windowManager.removeViewImmediate(overlay) } catch (_: RuntimeException) { }
    }

    private fun showBubbleAgain() {
        revealBubble()
    }

    // ---------------------------------------------------------------- Izin & notifikasi

    private fun watchOverlayPermission() {
        val manager = getSystemService(AppOpsManager::class.java) ?: return
        manager.startWatchingMode(
            AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
            packageName,
            overlayOpListener
        )
        appOps = manager
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, FloatingService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_globe),
            getString(R.string.action_stop),
            stopPending
        ).build()

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_globe)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .addAction(stopAction)

        // Hide Bubble aktif: sediakan cara memunculkannya lagi langsung dari notifikasi.
        if (bubbleHidden) {
            val showPending = PendingIntent.getService(
                this,
                1,
                Intent(this, FloatingService::class.java).setAction(ACTION_SHOW_BUBBLE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_globe),
                    getString(R.string.s104_action_show_bubble),
                    showPending
                ).build()
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    /** Perbarui notifikasi foreground (tombol "Tampilkan bubble" hanya ada saat bubble disembunyikan). */
    private fun refreshNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (e: RuntimeException) {
            Log.w(TAG, "Notifikasi gagal diperbarui", e)
        }
    }

    companion object {
        private const val GOOGLE_AI_MODE_URL = "https://www.google.com/search?udm=50&q="
        private const val MAX_QUESTION_CHARS = 1500
        /** Stage 13: hanya hasil parsing VALID yang diteruskan ke AI. false = perilaku lama (kirim semua). */
        private const val REQUIRE_VALID_PARSE = true
        private const val OVERLAY_SETTLE_MS = 300L
        private const val AI_CHECK_DELAY_MS = 25000L
        const val ACTION_STOP = "com.ilham.floatingbrowser.action.STOP"
        const val ACTION_OPEN_BROWSER = "com.ilham.floatingbrowser.action.OPEN_BROWSER"
        const val ACTION_OPEN_POINTER = "com.ilham.floatingbrowser.action.OPEN_POINTER"
        const val ACTION_SHOW_BUBBLE = "com.ilham.floatingbrowser.action.SHOW_BUBBLE"
        const val ACTION_DETECT_NAVIGATION = "com.ilham.floatingbrowser.action.DETECT_NAVIGATION"
        const val ACTION_RUN_UI_CYCLE = "com.ilham.floatingbrowser.action.RUN_UI_CYCLE"
        const val ACTION_STOP_UI_CYCLE = "com.ilham.floatingbrowser.action.STOP_UI_CYCLE"
        const val EXTRA_UI_NAVIGATE = "com.ilham.floatingbrowser.extra.UI_NAVIGATE"
        const val ACTION_STOP_AUTO_ANSWER = "com.ilham.floatingbrowser.action.STOP_AUTO_ANSWER"
        private const val OUTSIDE_TAP_GUARD_MS = 600L
        const val ACTION_PROJECTION_DENIED = "com.ilham.floatingbrowser.action.PROJECTION_DENIED"
        const val EXTRA_PROJECTION_CODE = "projection_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private const val TAG = "FloatingService"
        private const val CHANNEL_ID = "floating_service"
        private const val NOTIFICATION_ID = 1
        private const val BUBBLE_APPLY_DELAY_MS = 40L
        private const val REFIT_DELAY_MS = 300L
        private const val RECOVERY_WINDOW_MS = 5000L

        /** True selama service hidup. Hanya dibaca/ditulis dari main thread. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** True saat bubble disembunyikan lewat menu (service tetap berjalan). Hanya main thread. */
        @Volatile
        var bubbleHidden: Boolean = false
            private set

        /** Diisi MainActivity saat terlihat (onStart) dan dikosongkan di onStop agar tidak bocor. */
        var stateListener: (() -> Unit)? = null
    }
}
