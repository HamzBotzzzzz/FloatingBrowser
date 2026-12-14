package com.ilham.floatingbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.content.res.Resources
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.JsPromptResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Jendela browser melayang. Tidak membuat WebView sendiri: WebView dimiliki dan dibuat oleh
 * FloatingService, lalu diberikan ke sini hanya untuk ditampilkan dan dikonfigurasi.
 * View ini tidak menambah/menghapus dirinya dari WindowManager; itu tugas FloatingService.
 */
@SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
class BrowserWindow(
    context: Context,
    private val windowManager: WindowManager,
    val params: WindowManager.LayoutParams,
    private val webView: WebView,
    private val onMinimize: () -> Unit,
    private val onClose: () -> Unit,
    private val onUrlChanged: (String) -> Unit,
    private val onRendererGone: () -> Unit,
    private val onFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val imm = context.getSystemService(InputMethodManager::class.java)

    private val header: View
    private val titleText: TextView
    private val backButton: ImageButton
    private val forwardButton: ImageButton
    private val refreshButton: ImageButton
    private val addressBar: EditText
    private val progressBar: ProgressBar
    private val webContainer: FrameLayout
    private val errorText: TextView
    private val resizeHandle: View

    // Gesture drag/resize.
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var downW = 0
    private var downH = 0
    private var gestureBounds = Rect()

    // Ukuran & posisi pilihan pengguna. Dipakai ulang setelah rotasi/minimize supaya window
    // kembali ke tempat semula bila layar memungkinkan.
    private var prefX = params.x
    private var prefY = params.y
    private var prefW = params.width
    private var prefH = params.height

    // Satu updateViewLayout per frame saat drag/resize.
    private var layoutScheduled = false
    private val layoutRunnable = Runnable {
        layoutScheduled = false
        applyLayout()
    }

    // Fokus dinamis.
    private var windowFocusable = false
    private var pendingKeyboardView: View? = null

    /**
     * Stage 11.1: AI View Mode (hasil Pointer -> sendToAiMode). Hanya baca: window TIDAK PERNAH
     * fokusable, address bar tidak masuk mode mengetik, keyboard tidak muncul. Scroll, zoom, dan
     * membuka link tetap normal. False = Normal Browser Mode (dibuka manual dari menu Bubble).
     * Diubah hanya lewat [setAiReadOnlyMode].
     */
    var aiReadOnlyMode = false
        private set

    // Membedakan tap (boleh memicu keyboard) dari scroll/pinch (tidak boleh) di Normal Browser Mode.
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var webDownX = 0f
    private var webDownY = 0f
    private var webGestureMoved = false

    // Pergeseran sementara saat keyboard menutupi window (Android 11+).
    private var imeShifted = false
    private var imeRestoreY = 0

    private val focusReleaseRunnable = object : Runnable {
        override fun run() {
            if (!windowFocusable) return
            if (isKeyboardShowing()) {
                postDelayed(this, FOCUS_POLL_MS)
            } else {
                releaseFocus()
            }
        }
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.window_browser, this, true)
        setBackgroundResource(R.drawable.bg_window)

        header = findViewById(R.id.header)
        titleText = findViewById(R.id.title_text)
        backButton = findViewById(R.id.btn_back)
        forwardButton = findViewById(R.id.btn_forward)
        refreshButton = findViewById(R.id.btn_refresh)
        addressBar = findViewById(R.id.address_bar)
        progressBar = findViewById(R.id.progress)
        webContainer = findViewById(R.id.web_container)
        errorText = findViewById(R.id.error_text)
        resizeHandle = findViewById(R.id.resize_handle)

        val radius = CORNER_RADIUS_DP * density
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        setupWebView()
        setupButtons()
        setupAddressBar()
        setupHeaderDrag()
        setupResizeHandle()
        setupImeInsets()
        updateNavButtons()
    }

    // ---------------------------------------------------------------- API untuk service

    /** Dipanggil sekali saat WebView baru dibuat: URL tersimpan, atau halaman awal. */
    fun loadStartPage(url: String?) {
        webView.loadUrl(url ?: UrlResolver.DEFAULT_URL)
    }

    /** Navigate the existing WebView without replacing its instance or browser session. */
    fun navigate(url: String) {
        webView.loadUrl(url)
    }

    /**
     * Stage 11.1: pindah antara AI View Mode (true) dan Normal Browser Mode (false).
     * Aman dipanggil berulang. Tidak menyentuh WebView, halaman, riwayat, atau scroll.
     * Saat masuk AI View Mode semua sisa state mengetik dibersihkan dan window dipaksa NOT_FOCUSABLE.
     */
    fun setAiReadOnlyMode(enabled: Boolean) {
        if (aiReadOnlyMode == enabled) return
        aiReadOnlyMode = enabled
        if (enabled) {
            // Bersihkan sisa sesi mengetik: timer, permintaan keyboard tertunda, fokus address bar.
            removeCallbacks(focusReleaseRunnable)
            pendingKeyboardView = null
            releaseFocus()
            addressBar.clearFocus()
        }
        applyAddressBarMode()
    }

    /** Address bar hanya bisa dipakai mengetik di Normal Browser Mode; di AI View Mode hanya menampilkan URL. */
    private fun applyAddressBarMode() {
        val editable = !aiReadOnlyMode
        addressBar.isFocusable = editable
        addressBar.isFocusableInTouchMode = editable
        addressBar.isCursorVisible = editable
        addressBar.isLongClickable = editable
        if (!editable) {
            // Tampilkan URL halaman saat ini (teks yang setengah diketik tidak boleh tertinggal).
            webView.url?.let { updateAddress(it) }
        }
    }

    /**
     * Tampilkan kembali window dengan WebView yang sama. Tidak ada loadUrl/reload di sini:
     * halaman, scroll, form, dan riwayat Back/Forward tetap seperti saat di-minimize.
     */
    fun show() {
        fitToScreen()
        visibility = VISIBLE
        webView.onResume()
        // Gambar ulang saja (bukan reload) agar tidak ada area kosong setelah window GONE.
        webView.postInvalidate()
    }

    /** Sembunyikan window tanpa menyentuh WebView (halaman tetap utuh). */
    fun hide() {
        releaseFocus()
        visibility = GONE
        // onPause() hanya untuk WebView ini; pauseTimers() sengaja tidak dipakai (bersifat global).
        webView.onPause()
        // Tulis cookie ke disk agar sesi login tahan terhadap process death.
        CookieManager.getInstance().flush()
    }

    /**
     * Pasang ukuran/posisi pilihan pengguna ke batas layar saat ini (rotasi, minimize, dll).
     * Idempotent: aman dipanggil berulang. WebView tidak disentuh, hanya di-layout ulang.
     */
    fun fitToScreen() {
        imeShifted = false
        val b = usableBounds(windowManager, resources)
        val maxW = b.width()
        val maxH = b.height()
        params.width = prefW.coerceIn(minOf(dp(MIN_WIDTH_DP), maxW), maxW)
        params.height = prefH.coerceIn(minOf(dp(MIN_HEIGHT_DP), maxH), maxH)
        params.x = clamp(prefX, b.left, b.right - params.width)
        params.y = clamp(prefY, b.top, b.bottom - params.height)
        applyLayout()
    }

    /**
     * Lepas WebView dari hierarki dan bersihkan semua callback.
     * Setelah ini service harus melepas window dari WindowManager, lalu memanggil webView.destroy().
     */
    fun prepareForRemoval() {
        removeCallbacks(layoutRunnable)
        removeCallbacks(focusReleaseRunnable)
        pendingKeyboardView = null
        webView.stopLoading()
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()
        webView.setOnTouchListener(null)
        webContainer.removeView(webView)
        CookieManager.getInstance().flush()
    }

    // ---------------------------------------------------------------- WebView

    @Suppress("DEPRECATION")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true

            // Akses lokal tidak dibutuhkan.
            allowFileAccess = false
            allowContentAccess = false
            setAllowFileAccessFromFileURLs(false)
            setAllowUniversalAccessFromFileURLs(false)

            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true

            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true

            // Tanpa tab: window.open / target=_blank dimuat di WebView yang sama.
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false

            // Penanda "; wv" membuat beberapa situs (mis. login Google) menolak WebView.
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase()
                // true = diblokir. Hanya http/https yang boleh; intent:, market:, dll tidak.
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                errorText.visibility = GONE
                updateAddress(url)
                updateNavButtons()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                updateAddress(url)
                updateNavButtons()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                updateAddress(url)
                updateNavButtons()
                if (url != null) onUrlChanged(url)
            }

            // Tanpa ini, matinya proses renderer WebView ikut mematikan seluruh aplikasi.
            // WebView yang rusak tidak bisa dipakai lagi; service membangunnya ulang dari URL terakhir.
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                post { onRendererGone() }
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showError(error?.description?.toString().orEmpty())
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                // Sertifikat bermasalah selalu ditolak. Tidak ada bypass.
                handler?.cancel()
                showError(context.getString(R.string.error_ssl))
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 0..99) VISIBLE else GONE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                titleText.text = title?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.app_name)
            }

            // Upload file: diteruskan ke service -> UploadBridge -> FilePickerActivity.
            // Mengembalikan true berarti callback WAJIB diselesaikan (hasil atau null) oleh pihak lain.
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                if (fileChooserParams == null) {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
                onFileChooser(filePathCallback, fileChooserParams)
                return true
            }

            // Dialog JS bawaan butuh Activity; di overlay itu bisa crash. Tangani manual.
            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                if (!message.isNullOrBlank()) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                result?.confirm()
                return true
            }

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?, url: String?, message: String?,
                defaultValue: String?, result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsBeforeUnload(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }
        }

        // Normal Browser Mode: window dibuat fokusable saat disentuh agar input di halaman web bisa
        // mengetik. Keyboard hanya dipicu ulang untuk TAP; scroll/pinch tidak memicunya dan fokus
        // dilepas lebih cepat. AI View Mode: tidak ada perubahan fokus sama sekali (return false =
        // sentuhan tetap sampai ke WebView untuk scroll, zoom, dan klik link).
        webView.setOnTouchListener { _, event ->
            if (aiReadOnlyMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    webDownX = event.x
                    webDownY = event.y
                    webGestureMoved = false
                    setWindowFocusable(true)
                }
                MotionEvent.ACTION_POINTER_DOWN -> webGestureMoved = true // pinch bukan tap
                MotionEvent.ACTION_MOVE -> {
                    if (!webGestureMoved &&
                        (abs(event.x - webDownX) > touchSlop || abs(event.y - webDownY) > touchSlop)
                    ) webGestureMoved = true
                }
                MotionEvent.ACTION_UP -> {
                    if (webGestureMoved) {
                        scheduleFocusRelease(SCROLL_RELEASE_DELAY_MS)
                    } else {
                        scheduleWebInputCheck()
                        scheduleFocusRelease(FOCUS_RELEASE_DELAY_MS)
                    }
                }
                MotionEvent.ACTION_CANCEL -> scheduleFocusRelease(SCROLL_RELEASE_DELAY_MS)
            }
            false
        }

        // Pengaman: WebView tidak boleh punya parent lama saat dipasang (IllegalStateException).
        (webView.parent as? ViewGroup)?.removeView(webView)
        webContainer.addView(
            webView, 0,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    /** Dipanggil saat halaman utama gagal dimuat (jaringan/SSL). Dipakai verifikasi AI Mode. */
    var onMainFrameError: ((String) -> Unit)? = null

    private fun showError(description: String) {
        onMainFrameError?.invoke(description)
        progressBar.visibility = GONE
        errorText.text = context.getString(R.string.error_load, description)
        errorText.visibility = VISIBLE
    }

    private fun updateAddress(url: String?) {
        if (url.isNullOrEmpty() || url == "about:blank") return
        if (!addressBar.hasFocus()) addressBar.setText(url)
    }

    private fun updateNavButtons() {
        setButtonEnabled(backButton, webView.canGoBack())
        setButtonEnabled(forwardButton, webView.canGoForward())
    }

    private fun setButtonEnabled(button: ImageButton, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.35f
    }

    // ---------------------------------------------------------------- Tombol & address bar

    private fun setupButtons() {
        backButton.setOnClickListener { if (webView.canGoBack()) webView.goBack() }
        forwardButton.setOnClickListener { if (webView.canGoForward()) webView.goForward() }
        refreshButton.setOnClickListener { webView.reload() }
        findViewById<View>(R.id.btn_minimize).setOnClickListener { onMinimize() }
        findViewById<View>(R.id.btn_close).setOnClickListener { onClose() }
    }

    private fun setupAddressBar() {
        addressBar.setOnTouchListener { _, event ->
            // AI View Mode: sentuhan dikonsumsi; tidak ada fokus, keyboard, atau seleksi teks.
            if (aiReadOnlyMode) return@setOnTouchListener true
            if (event.actionMasked == MotionEvent.ACTION_DOWN) beginTyping(addressBar)
            false
        }
        addressBar.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                submitAddress()
                true
            } else {
                false
            }
        }
        addressBar.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) webView.url?.let { updateAddress(it) }
        }
    }

    private fun submitAddress() {
        if (aiReadOnlyMode) return
        val url = UrlResolver.resolve(addressBar.text.toString()) ?: return
        releaseFocus()
        webView.loadUrl(url)
    }

    // ---------------------------------------------------------------- Drag header & resize

    private fun setupHeaderDrag() {
        header.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginGesture(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = clamp(
                        (downX + (event.rawX - downRawX)).roundToInt(),
                        gestureBounds.left, gestureBounds.right - params.width
                    )
                    params.y = clamp(
                        (downY + (event.rawY - downRawY)).roundToInt(),
                        gestureBounds.top, gestureBounds.bottom - params.height
                    )
                    prefX = params.x
                    prefY = params.y
                    scheduleLayout()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishGesture()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupResizeHandle() {
        resizeHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginGesture(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = gestureBounds.right - params.x
                    val maxH = gestureBounds.bottom - params.y
                    val minW = minOf(dp(MIN_WIDTH_DP), maxW)
                    val minH = minOf(dp(MIN_HEIGHT_DP), maxH)
                    params.width = (downW + (event.rawX - downRawX)).roundToInt().coerceIn(minW, maxW)
                    params.height = (downH + (event.rawY - downRawY)).roundToInt().coerceIn(minH, maxH)
                    prefW = params.width
                    prefH = params.height
                    scheduleLayout()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishGesture()
                    true
                }
                else -> false
            }
        }
    }

    /** Gabungkan perubahan layout ke satu update per frame agar drag/resize halus. */
    private fun scheduleLayout() {
        if (layoutScheduled) return
        layoutScheduled = true
        postOnAnimation(layoutRunnable)
    }

    /** Jatuhkan update yang tertunda dan terapkan posisi/ukuran akhir sekarang juga. */
    private fun finishGesture() {
        removeCallbacks(layoutRunnable)
        layoutScheduled = false
        applyLayout()
    }

    private fun beginGesture(event: MotionEvent) {
        imeShifted = false // posisi baru dari pengguna menang atas pergeseran otomatis
        gestureBounds = usableBounds(windowManager, resources)
        downRawX = event.rawX
        downRawY = event.rawY
        downX = params.x
        downY = params.y
        downW = params.width
        downH = params.height
    }

    // ---------------------------------------------------------------- Fokus & keyboard

    /** Mulai mengetik di [view]: window dibuat fokusable, lalu keyboard ditampilkan. */
    private fun beginTyping(view: View) {
        if (aiReadOnlyMode) return // AI View Mode: tidak pernah mengetik
        setWindowFocusable(true)
        if (hasWindowFocus()) {
            showKeyboardFor(view)
        } else {
            pendingKeyboardView = view // ditampilkan di onWindowFocusChanged
        }
        scheduleFocusRelease(FOCUS_RELEASE_DELAY_MS)
    }

    private fun showKeyboardFor(view: View) {
        view.requestFocus()
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            pendingKeyboardView?.let { view ->
                pendingKeyboardView = null
                post { showKeyboardFor(view) }
            }
        }
    }

    /** Hidupkan/matikan FLAG_NOT_FOCUSABLE. Saat tidak mengetik, aplikasi di belakang tetap fokus. */
    private fun setWindowFocusable(focusable: Boolean) {
        // Pengaman terpusat: apa pun jalurnya, AI View Mode tidak boleh membuat window fokusable.
        if (focusable && aiReadOnlyMode) return
        if (windowFocusable == focusable) return
        windowFocusable = focusable
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        applyLayout()
    }

    /** Sembunyikan keyboard dan kembalikan window ke mode tidak fokus. */
    fun releaseFocus() {
        removeCallbacks(focusReleaseRunnable)
        pendingKeyboardView = null
        if (!windowFocusable) return
        imm.hideSoftInputFromWindow(windowToken, 0)
        addressBar.clearFocus()
        setWindowFocusable(false)
    }

    private fun scheduleFocusRelease(delayMs: Long) {
        removeCallbacks(focusReleaseRunnable)
        postDelayed(focusReleaseRunnable, delayMs)
    }

    /**
     * Setelah tap di halaman, window baru saja jadi fokusable sehingga permintaan keyboard dari
     * WebView bisa terlewat. Jika ada editor aktif di halaman, tampilkan keyboard sekali lagi.
     */
    private fun scheduleWebInputCheck() {
        postDelayed({
            if (aiReadOnlyMode || !windowFocusable || !hasWindowFocus() || isKeyboardShowing()) return@postDelayed
            imm.restartInput(webView)
            postDelayed({
                if (!aiReadOnlyMode && windowFocusable && imm.isAcceptingText) {
                    imm.showSoftInput(webView, 0)
                }
            }, 120)
        }, 250)
    }

    private fun isKeyboardShowing(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val visible = rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
            if (visible) return true
        }
        return imm.isAcceptingText
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Sentuhan di luar window: lepas fokus agar aplikasi di belakang bisa dipakai normal.
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) releaseFocus()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                // Keyboard yang terbuka sudah menangani Back lebih dulu; ini hanya sampai jika tidak.
                if (webView.canGoBack()) webView.goBack() else releaseFocus()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Android 11+: bila keyboard menutupi bagian bawah window, geser window ke atas sementara,
     * lalu kembalikan ke posisi semula saat keyboard hilang. Ukuran tidak berubah.
     */
    private fun setupImeInsets() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        setOnApplyWindowInsetsListener { _, insets ->
            val visible = insets.isVisible(WindowInsets.Type.ime())
            val overlap = insets.getInsets(WindowInsets.Type.ime()).bottom
            post { handleIme(visible, overlap) }
            insets
        }
    }

    private fun handleIme(visible: Boolean, overlapBottom: Int) {
        if (visible && !imeShifted && overlapBottom > 0) {
            val top = usableBounds(windowManager, resources).top
            val shift = minOf(overlapBottom, params.y - top)
            if (shift > 0) {
                imeRestoreY = params.y
                params.y -= shift
                imeShifted = true
                applyLayout()
            }
        } else if (!visible && imeShifted) {
            imeShifted = false
            val b = usableBounds(windowManager, resources)
            params.y = clamp(imeRestoreY, b.top, b.bottom - params.height)
            applyLayout()
        }
    }

    // ---------------------------------------------------------------- Util

    private fun applyLayout() {
        if (!isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(this, params)
        } catch (_: IllegalArgumentException) {
            // View sudah dilepas dari WindowManager; abaikan.
        }
    }

    private fun dp(value: Int) = (value * density).roundToInt()

    override fun onDetachedFromWindow() {
        removeCallbacks(layoutRunnable)
        removeCallbacks(focusReleaseRunnable)
        super.onDetachedFromWindow()
    }

    companion object {
        private const val WIDTH_DP = 300
        private const val HEIGHT_DP = 380
        // Header 36 + toolbar 42 + progress 3 = 81dp; sisanya untuk WebView.
        private const val MIN_WIDTH_DP = 240
        private const val MIN_HEIGHT_DP = 220
        private const val MARGIN_DP = 8
        private const val CORNER_RADIUS_DP = 14
        private const val FOCUS_RELEASE_DELAY_MS = 1500L
        private const val SCROLL_RELEASE_DELAY_MS = 250L
        private const val FOCUS_POLL_MS = 1000L

        /** Parameter awal: 300x380dp (diperkecil bila layar kecil), di tengah area aman. */
        fun createParams(windowManager: WindowManager, resources: Resources): WindowManager.LayoutParams {
            val d = resources.displayMetrics.density
            val b = usableBounds(windowManager, resources)
            val margin = (MARGIN_DP * d).roundToInt()
            val w = minOf((WIDTH_DP * d).roundToInt(), b.width() - 2 * margin).coerceAtLeast(1)
            val h = minOf((HEIGHT_DP * d).roundToInt(), b.height() - 2 * margin).coerceAtLeast(1)

            return WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = b.left + (b.width() - w) / 2
                y = b.top + (b.height() - h) / 2
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            }
        }

        private fun clamp(value: Int, low: Int, high: Int): Int =
            value.coerceIn(low, maxOf(low, high))
    }
}
