package com.ilham.floatingbrowser

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.BitmapFactory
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

    private enum class Mode { NONE, BROWSER, POINTER }
    private var activeMode = Mode.NONE
    private var modeMenu: ModeMenuWindow? = null
    private var modeMenuParams: WindowManager.LayoutParams? = null
    private var pointerOverlay: PointerOverlay? = null
    // Selection (koordinat view) yang diingat selama menunggu izin capture; dipulihkan bila izin ditolak.
    private var savedSelection: RectF? = null
    private var ocrPreview: OcrPreviewWindow? = null
    private var ocrLoadingView: View? = null
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var ocrGeneration = 0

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
        createNotificationChannel()
        // Izin URI sisa Tahap 6/6.5 (pemilih sistem dan pemilih folder) tidak dipakai lagi.
        StorageAccess.releaseLegacyUriPermissions(contentResolver)
        isRunning = true
        stateListener?.invoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Wajib dipanggil cepat setelah startForegroundService(); aman dipanggil berulang.
        startForeground(NOTIFICATION_ID, buildNotification())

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
        bubble?.restorePosition()
        browserWindow?.fitToScreen()
        fileManager?.fitToScreen()
    }

    override fun onDestroy() {
        appOps?.stopWatchingMode(overlayOpListener)
        appOps = null
        mainHandler.removeCallbacksAndMessages(null)
        removeModeMenu()
        CaptureBridge.clear()
        cancelPendingCapture()
        invalidateOcr()
        closeOcrPreview()
        ocrExecutor.shutdownNow()
        closePointerOverlay()
        destroyBrowser()
        closeFileManager()
        removeBubble()
        isRunning = false
        // STOP/OFF yang sebenarnya (tombol, notifikasi, izin overlay dicabut): sesi password hangus.
        // Minimize/close browser tidak melewati sini.
        AuthSession.reset()
        stateListener?.invoke()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- Bubble

    private fun showBubble(): Boolean {
        val size = (BUBBLE_SIZE_DP * resources.displayMetrics.density).roundToInt()
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val area = usableBounds(windowManager, resources)
        params.x = area.right - size
        params.y = area.top + (area.height() * 0.3f).roundToInt()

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

    private fun onBubbleTap() {
        showModeMenu()
    }

    private fun showModeMenu() {
        removeModeMenu()
        val menu = ModeMenuWindow(this,
            onBrowser = { removeModeMenu(); switchToBrowser() },
            onPointer = { removeModeMenu(); openPointerMode() })
        val params = ModeMenuWindow.params()
        try { windowManager.addView(menu, params); modeMenu = menu; modeMenuParams = params }
        catch (e: RuntimeException) { Log.w(TAG, "Mode menu gagal dibuka", e) }
    }

    private fun removeModeMenu() {
        val view = modeMenu ?: return
        modeMenu = null; modeMenuParams = null
        try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { }
    }

    private fun switchToBrowser() {
        cancelPendingCapture()
        invalidateOcr(); closeOcrPreview()
        // Pointer overlay dilepas sebelum browser ditampilkan.
        CaptureBridge.clear(); savedSelection = null
        closePointerOverlay()
        activeMode = Mode.BROWSER
        openBrowser()
    }

    /** Pointer Mode: overlay langsung tampil. Tidak ada MediaProjection / dialog izin di sini. */
    private fun openPointerMode() {
        cancelPendingCapture()
        invalidateOcr(); closeOcrPreview()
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
        bubble?.visibility = View.VISIBLE
        bubble?.restorePosition()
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
        bubble?.let { view ->
            view.visibility = View.VISIBLE
            view.restorePosition()
        }
    }

    /** Close: WebView dihancurkan dan sesi tersimpan dihapus. Bubble tetap ada. */
    private fun closeBrowser() {
        activeMode = Mode.NONE
        destroyBrowser()
        session.clear()
        bubble?.let { view ->
            view.visibility = View.VISIBLE
            view.restorePosition()
        }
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
            bubble?.let { view ->
                view.visibility = View.VISIBLE
                view.restorePosition()
            }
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
        cancelPendingCapture()
        invalidateOcr(); closeOcrPreview()
        CaptureBridge.clear()
        savedSelection = null
        closePointerOverlay()
        activeMode = Mode.NONE
        showBubbleAgain()
    }

    /**
     * Tombol centang: baru di sini izin capture diminta. Overlay (dan bubble) dilepas dulu agar
     * (a) tidak menghalangi tombol dialog izin (proteksi untrusted-touch Android 12+) dan
     * (b) tidak ikut tertangkap pada hasil crop.
     */
    private fun confirmSelection(screenRect: RectF) {
        savedSelection = pointerOverlay?.selectionSnapshot()
        CaptureBridge.begin(screenRect) { result -> onCaptureResult(result) }
        val intent = Intent(this, CapturePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            // Diluncurkan selagi overlay masih terpasang (izin SYSTEM_ALERT_WINDOW mengizinkan start activity).
            startActivity(intent)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Dialog izin capture gagal dibuka", e)
            CaptureBridge.clear()
            Toast.makeText(this, R.string.pointer_permission_failed, Toast.LENGTH_LONG).show()
            return // overlay tetap tampil; pengguna bisa mencoba lagi atau membatalkan
        }
        closePointerOverlay()
        bubble?.visibility = View.GONE
    }

    private fun onCaptureResult(result: CaptureBridge.Result) {
        if (activeMode != Mode.POINTER) {
            // Callback mungkin sudah terjadwal tepat sebelum mode berpindah; jangan sisakan PNG.
            if (result is CaptureBridge.Result.Saved) File(cacheDir, result.fileName).delete()
            return
        }
        when (result) {
            is CaptureBridge.Result.Saved -> {
                startOcr(File(cacheDir, result.fileName))
            }
            is CaptureBridge.Result.PermissionDenied -> {
                // Pengguna menolak: kembali ke overlay dengan selection yang sama.
                Toast.makeText(this, R.string.pointer_permission_denied, Toast.LENGTH_LONG).show()
                showPointerOverlay(savedSelection)
            }
            is CaptureBridge.Result.Failed -> {
                Log.w(TAG, "Capture gagal: ${result.reason}")
                Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show()
                showPointerOverlay(savedSelection)
            }
        }
    }

    /** Hentikan capture satu-kali bila mode/service ditutup sebelum hasil diterima. */
    private fun cancelPendingCapture() {
        try { stopService(Intent(this, ScreenCaptureService::class.java)) }
        catch (error: RuntimeException) { Log.w(TAG, "Gagal menghentikan capture tertunda", error) }
    }

    // ---------------------------------------------------------------- OCR / review / Google AI Mode

    /** Decode + ML Kit work runs off the UI thread. Generation tokens discard stale results. */
    private fun startOcr(cropFile: File) {
        invalidateOcr()
        val generation = ocrGeneration
        showOcrLoading()
        ocrExecutor.execute {
            var bitmap: android.graphics.Bitmap? = null
            try {
                if (!cropFile.isFile || cropFile.length() <= 0L) throw IllegalStateException("crop_invalid")
                val decodedBitmap = BitmapFactory.decodeFile(cropFile.absolutePath)
                    ?: throw IllegalStateException("bitmap_decode_failed")
                bitmap = decodedBitmap
                val image = InputImage.fromBitmap(decodedBitmap, 0)
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                recognizer.process(image)
                    .addOnSuccessListener { result ->
                        val orderedText = result.textBlocks.joinToString("\n\n") { block ->
                            block.lines.joinToString("\n") { line -> line.text }
                        }.trim()
                        bitmap?.recycle(); bitmap = null
                        recognizer.close()
                        cropFile.delete()
                        if (generation != ocrGeneration || !isRunning) return@addOnSuccessListener
                        closeOcrLoading()
                        if (orderedText.isBlank()) {
                            Toast.makeText(this, "Tidak ada teks terbaca. Silakan scan ulang.", Toast.LENGTH_LONG).show()
                            showPointerOverlay(savedSelection)
                        } else if (orderedText.length > MAX_OCR_CHARS) {
                            Toast.makeText(this, "Teks terlalu panjang. Pilih area yang lebih kecil lalu scan ulang.", Toast.LENGTH_LONG).show()
                            showPointerOverlay(savedSelection)
                        } else {
                            savedSelection = pointerOverlay?.selectionSnapshot() ?: savedSelection
                            showOcrPreview(orderedText)
                        }
                    }
                    .addOnFailureListener { error ->
                        bitmap?.recycle(); bitmap = null
                        recognizer.close()
                        cropFile.delete()
                        if (generation != ocrGeneration || !isRunning) return@addOnFailureListener
                        closeOcrLoading()
                        Log.e(TAG, "ML Kit OCR gagal", error)
                        Toast.makeText(this, "OCR gagal membaca gambar. Coba scan ulang.", Toast.LENGTH_LONG).show()
                        showPointerOverlay(savedSelection)
                    }
            } catch (error: Exception) {
                bitmap?.recycle()
                cropFile.delete()
                mainHandler.post {
                    if (generation != ocrGeneration || !isRunning) return@post
                    closeOcrLoading()
                    Log.e(TAG, "Gagal menyiapkan gambar OCR", error)
                    Toast.makeText(this, "Gambar crop tidak valid atau gagal diproses.", Toast.LENGTH_LONG).show()
                    showPointerOverlay(savedSelection)
                }
            }
        }
    }

    private fun invalidateOcr() {
        ocrGeneration++
        closeOcrLoading()
    }

    private fun showOcrLoading() {
        closeOcrLoading()
        val root = FrameLayout(this).apply { setBackgroundColor(0x99000000.toInt()) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF171B22.toInt()); cornerRadius = 24f
            }
        }
        panel.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(42), dp(42)))
        panel.addView(TextView(this).apply {
            text = "MEMBACA TEKS…"; textSize = 13f; setTextColor(-1)
            gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0)
        })
        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        try { windowManager.addView(root, params); ocrLoadingView = root }
        catch (error: RuntimeException) { Log.w(TAG, "OCR loading overlay gagal", error) }
    }

    private fun closeOcrLoading() {
        val view = ocrLoadingView ?: return
        ocrLoadingView = null
        try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showOcrPreview(text: String) {
        closeOcrPreview()
        closePointerOverlay()
        val preview = OcrPreviewWindow(this, text,
            onCancel = {
                closeOcrPreview(); savedSelection = null; activeMode = Mode.NONE; showBubbleAgain()
            },
            onScanAgain = {
                closeOcrPreview(); activeMode = Mode.POINTER; showPointerOverlay(savedSelection)
            },
            onContinue = { correctedText -> continueToGoogleAi(correctedText) }
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.55f
            softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }
        try {
            windowManager.addView(preview, params)
            ocrPreview = preview
            bubble?.visibility = View.GONE
        } catch (error: RuntimeException) {
            Log.e(TAG, "Preview OCR gagal ditampilkan", error)
            Toast.makeText(this, "Preview OCR tidak dapat dibuka.", Toast.LENGTH_LONG).show()
            activeMode = Mode.NONE
            showBubbleAgain()
        }
    }

    private fun closeOcrPreview() {
        val view = ocrPreview ?: return
        ocrPreview = null
        try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { }
    }

    /** Confirmed text only: clipboard fallback + official AI Mode entry URL. */
    private fun continueToGoogleAi(confirmedText: String) {
        if (confirmedText.isBlank()) {
            Toast.makeText(this, "Teks pertanyaan masih kosong.", Toast.LENGTH_SHORT).show()
            return
        }
        val prompt = "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\n$confirmedText"
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Floating Browser OCR question", prompt))
        } catch (error: RuntimeException) {
            Log.e(TAG, "Clipboard gagal", error)
            Toast.makeText(this, "Clipboard gagal digunakan. Teks belum diteruskan.", Toast.LENGTH_LONG).show()
            return
        }

        closeOcrPreview()
        closePointerOverlay()
        savedSelection = null
        val window = browserWindow ?: createBrowser()
        if (window == null) {
            activeMode = Mode.NONE
            showBubbleAgain()
            Toast.makeText(this, "Browser tidak dapat dibuka. Pertanyaan sudah disalin ke clipboard.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            // AI Mode has a documented entry URL; Google does not document a URL query-prefill API.
            window.navigate(GOOGLE_AI_MODE_URL)
            activeMode = Mode.BROWSER
            bubble?.visibility = View.GONE
            window.show()
            Toast.makeText(this, "Pertanyaan disalin. Di AI Mode, tempel pada kolom Ask anything.", Toast.LENGTH_LONG).show()
        } catch (error: RuntimeException) {
            Log.e(TAG, "Google AI Mode gagal dibuka", error)
            activeMode = Mode.NONE
            window.hide()
            showBubbleAgain()
            Toast.makeText(this, "AI Mode gagal dibuka. Pertanyaan tetap tersedia di clipboard.", Toast.LENGTH_LONG).show()
        }
    }

    private fun closePointerOverlay() {
        val overlay = pointerOverlay ?: return
        pointerOverlay = null
        try { windowManager.removeViewImmediate(overlay) } catch (_: RuntimeException) { }
    }

    private fun showBubbleAgain() {
        bubble?.visibility = View.VISIBLE
        bubble?.restorePosition()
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    companion object {
        private const val GOOGLE_AI_MODE_URL = "https://www.google.com/ai"
        private const val MAX_OCR_CHARS = 20000
        const val ACTION_STOP = "com.ilham.floatingbrowser.action.STOP"

        private const val TAG = "FloatingService"
        private const val CHANNEL_ID = "floating_service"
        private const val NOTIFICATION_ID = 1
        private const val BUBBLE_SIZE_DP = 52
        private const val REFIT_DELAY_MS = 300L
        private const val RECOVERY_WINDOW_MS = 5000L

        /** True selama service hidup. Hanya dibaca/ditulis dari main thread. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Diisi MainActivity saat terlihat (onStart) dan dikosongkan di onStop agar tidak bocor. */
        var stateListener: (() -> Unit)? = null
    }
}
