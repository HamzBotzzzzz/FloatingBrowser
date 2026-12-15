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
import java.util.concurrent.RejectedExecutionException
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
    @Volatile private var ocrGeneration = 0
    // Stage 11: orkestrator OCR (primer) -> Accessibility (fallback). Dimiliki service ini; dibatalkan lewat invalidateOcr().
    private var hybrid: HybridExtractionController? = null
    // Task 3: dedicated AI Mode WebView; never shares BrowserWindow or its WebView instance.
    private var backgroundAi: BackgroundAiProcessor? = null
    // Generation permintaan hybrid yang sedang berjalan; hasil dari generation lain dibuang.
    private var hybridGeneration = -1

    // Task 1: cuplikan status Accessibility terbaru (event, node tree, fingerprint, state). Murni data; tidak menyentuh
    // UI/BubbleView dan tidak mengubah visibilitas apa pun. Dipakai tahap berikutnya.
    @Volatile var a11ySnapshot: A11ySnapshot? = null
        private set
    private val a11yListener = A11yCoordinator.Listener { update ->
        a11ySnapshot = update.snapshot
        // Log ringkas hanya untuk tipe bermakna (EVENT_RECEIVED sudah dibatasi filter; tidak ada log per frame).
        if (update.type != A11yUpdateType.EVENT_RECEIVED) {
            Log.d(TAG, "a11y update=${update.type} state=${update.snapshot.state} trigger=${update.snapshot.triggerId}")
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
        createNotificationChannel()
        // Izin URI sisa Tahap 6/6.5 (pemilih sistem dan pemilih folder) tidak dipakai lagi.
        StorageAccess.releaseLegacyUriPermissions(contentResolver)
        bubbleStore.registerChangeListener(bubbleConfigListener)
        hybrid = HybridExtractionController(this, mainHandler, ::runPrimaryOcr, hybridListener)
        // Task 1: status Accessibility diterima langsung dari koordinator (tidak lewat BubbleView/overlay).
        A11yCoordinator.addListener(a11yListener)
        a11ySnapshot = A11yCoordinator.snapshot()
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
    }

    override fun onDestroy() {
        bubbleStore.unregisterChangeListener(bubbleConfigListener)
        appOps?.stopWatchingMode(overlayOpListener)
        appOps = null
        mainHandler.removeCallbacksAndMessages(null)
        removeModeMenu()
        invalidateOcr()
        hybrid?.release(); hybrid = null
        backgroundAi?.release(); backgroundAi = null
        A11yCoordinator.removeListener(a11yListener)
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
        // Stage 11.1: dibuka manual dari menu = Normal Browser Mode (address bar & form aktif).
        openBrowser(aiReadOnly = false)
    }

    /** Pointer Mode: overlay langsung tampil. Sesi MediaProjection sudah disiapkan saat aktivasi. */
    private fun openPointerMode() {
        invalidateOcr()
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

    /**
     * [aiReadOnly] ditetapkan EKSPLISIT oleh setiap pemanggil (Stage 11.1) supaya mode lama tidak
     * terbawa: false = Normal Browser Mode, true = AI View Mode (hanya baca, window tak pernah fokus).
     */
    private fun openBrowser(aiReadOnly: Boolean) {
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
            window.setAiReadOnlyMode(aiReadOnly)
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
        val wasAiReadOnly = window.aiReadOnlyMode // Stage 11.1: mode tidak boleh berubah karena renderer crash
        val now = SystemClock.elapsedRealtime()
        val repeated = now - lastRecoveryAt < RECOVERY_WINDOW_MS
        lastRecoveryAt = now

        destroyBrowser()
        if (repeated) session.clear()
        Toast.makeText(this, R.string.toast_recovered, Toast.LENGTH_SHORT).show()

        if (wasVisible) {
            openBrowser(aiReadOnly = wasAiReadOnly)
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
            // Stage 11.1: overlay seleksi tidak pernah mengambil window focus (muncul, drag, confirm).
            // Sentuhan tetap diterima penuh (drag, handle, ✕/✓); hanya fokus/keyboard yang tidak dicuri.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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
            val failedRect = pendingCaptureRect
            pendingCaptureRect = null
            // Stage 11: inisialisasi MediaProjection gagal -> pakai Accessibility untuk area yang sama,
            // tanpa meminta izin Screen Capture lagi (selama Accessibility Service diaktifkan).
            if (failedRect != null && activeMode == Mode.POINTER && AccessibilityReaderService.isEnabled(this)) {
                Log.w(TAG, "MediaProjection gagal dimulai; memakai fallback Accessibility")
                beginCapture(failedRect)
                return
            }
            Toast.makeText(this, "Sesi Screen Capture gagal dimulai. Tekan ✓ untuk meminta izin ulang.", Toast.LENGTH_LONG).show()
            if (activeMode == Mode.POINTER && pointerOverlay == null) showPointerOverlay(savedSelection)
            return
        }
        val rect = pendingCaptureRect
        pendingCaptureRect = null
        if (rect != null && activeMode == Mode.POINTER) beginCapture(rect)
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

    /** Tombol centang. Memakai sesi MediaProjection yang sudah ada; izin hanya diminta ulang bila sesi mati. */
    private fun confirmSelection(screenRect: RectF) {
        savedSelection = pointerOverlay?.selectionSnapshot()
        val grabber = screenGrabber
        if (grabber != null && grabber.isActive) {
            beginCapture(screenRect)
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

    private fun beginCapture(screenRect: RectF) {
        val grabber = screenGrabber
        // Overlay dilepas dulu agar tidak ikut tertangkap, lalu beri waktu frame baru dirender.
        closePointerOverlay()
        bubble?.visibility = View.GONE
        // Tanpa grabber aktif, atau capture tidak bisa disiapkan: primer dilewati, langsung ke Accessibility.
        // Controller yang menangani kasus Accessibility mati/tidak terhubung (pesan gagal + Pointer kembali).
        val usePrimary = grabber != null && grabber.isActive && grabber.prepareForCapture()
        if (!usePrimary) Log.w(TAG, "Primer capture tidak tersedia; langsung ke Accessibility")
        invalidateOcr() // juga membatalkan sesi hybrid sebelumnya
        val generation = ocrGeneration
        Toast.makeText(this, "Membaca teks…", Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({
            if (generation != ocrGeneration || !isRunning || activeMode != Mode.POINTER) return@postDelayed
            val controller = hybrid
            if (controller == null) { failAndRetry("Pembaca teks tidak siap. Coba lagi."); return@postDelayed }
            hybridGeneration = generation
            if (!controller.start(screenRect, usePrimary)) {
                failAndRetry("Pembacaan sebelumnya masih berjalan. Coba lagi sebentar lagi.")
            }
        }, OVERLAY_SETTLE_MS)
    }

    /**
     * Mesin primer untuk HybridExtractionController: capture + crop + ML Kit OCR. Kerja berat di ocrExecutor;
     * bitmap selalu dilepas. Melapor tepat satu kali lewat [done] (controller yang menangani hasil basi/timeout).
     * Teks kosong dilaporkan sebagai Text("") sehingga controller menilainya tidak memadai dan menjalankan fallback.
     */
    private fun runPrimaryOcr(
        rect: RectF,
        hybridSession: HybridExtractionController.Session,
        done: (HybridExtractionController.PrimaryOutcome) -> Unit
    ) {
        val grabber = screenGrabber
        if (grabber == null || !grabber.isActive) {
            done(HybridExtractionController.PrimaryOutcome.Unusable("no_projection"))
            return
        }
        try {
            ocrExecutor.execute {
                if (hybridSession.cancelled) return@execute
                var bitmap: Bitmap? = null
                try {
                    val cropped = grabber.grabCrop(rect)
                    bitmap = cropped
                    if (FrameQuality.isUniform(cropped)) {
                        // Frame hitam/seragam (mis. konten FLAG_SECURE atau area kosong): OCR tidak ada gunanya.
                        cropped.recycle(); bitmap = null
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
        } catch (e: RejectedExecutionException) {
            done(HybridExtractionController.PrimaryOutcome.Unusable("executor_rejected"))
        }
    }

    /** Hasil akhir hybrid (main thread, tepat satu kali per permintaan). Dijaga generation agar hasil basi tidak terkirim. */
    private val hybridListener = object : HybridExtractionController.Listener {
        private fun stale() = hybridGeneration != ocrGeneration || !isRunning || activeMode != Mode.POINTER

        override fun onSuccess(text: String, source: HybridExtractionController.Source) {
            if (stale()) return
            Log.i(TAG, "Hybrid berhasil via $source (${text.length} karakter)")
            if (source == HybridExtractionController.Source.ACCESSIBILITY) A11yCoordinator.markProcessingActive("sent_to_ai_mode")
            sendToBackgroundAi(text)
        }

        override fun onFailure(reason: HybridExtractionController.Failure) {
            if (stale()) return
            failAndRetry(when (reason) {
                HybridExtractionController.Failure.NOTHING_READABLE ->
                    "Tidak ada teks terbaca di area itu (OCR dan Accessibility). Atur ulang area lalu tekan ✓."
                HybridExtractionController.Failure.NOTHING_READABLE_A11Y_OFF ->
                    "OCR tidak menemukan teks. Aktifkan Accessibility Service Floating Browser di Pengaturan Aksesibilitas sebagai cadangan, atau atur ulang area lalu tekan ✓."
                HybridExtractionController.Failure.A11Y_NOT_CONNECTED ->
                    "Accessibility Service belum terhubung. Nonaktifkan lalu aktifkan lagi di Pengaturan Aksesibilitas, atau atur ulang area lalu tekan ✓."
                HybridExtractionController.Failure.A11Y_TIMEOUT ->
                    "Pembacaan Accessibility terlalu lama. Atur ulang area lalu tekan ✓."
            })
        }
    }

    /** Kegagalan: beri tahu lewat toast dan kembalikan Pointer dengan area yang sama (retry). Tidak ke MainActivity. */
    private fun failAndRetry(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        activeMode = Mode.POINTER
        showPointerOverlay(savedSelection)
    }

    private fun invalidateOcr() {
        ocrGeneration++
        hybrid?.cancel()
        mainHandler.removeCallbacks(aiCheckRunnable)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hasInternet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }


    /**
     * Task 3: hasil Screen Pinning + Hybrid Extraction dikirim ke dedicated background AI.
     * Jalur ini sengaja tidak memanggil createBrowser(), BrowserWindow, atau webView milik browser.
     */
    private fun sendToBackgroundAi(extractedText: String) {
        if (!isRunning || activeMode != Mode.POINTER) return
        if (extractedText.isBlank()) {
            failAndRetry("Tidak ada teks soal untuk dikirim.")
            return
        }

        closePointerOverlay()
        bubble?.visibility = View.GONE
        Toast.makeText(this, "Memproses jawaban…", Toast.LENGTH_SHORT).show()

        val processor = backgroundAi ?: BackgroundAiProcessor(
            this,
            mainHandler,
            object : BackgroundAiProcessor.Listener {
                override fun onAnswer(key: String) {
                    if (!isRunning) return
                    savedSelection = null
                    Toast.makeText(this@FloatingService, "✓ $key.", Toast.LENGTH_LONG).show()
                    // Tetap di jalur Pointer; BrowserWindow tidak dibuka atau diubah.
                    activeMode = Mode.POINTER
                }

                override fun onFailure(reason: String) {
                    if (!isRunning) return
                    Log.w(TAG, "Background AI failed: $reason")
                    Toast.makeText(this@FloatingService, reason, Toast.LENGTH_LONG).show()
                    activeMode = Mode.POINTER
                    showPointerOverlay(savedSelection)
                }
            }
        ).also { backgroundAi = it }

        if (!processor.start(extractedText)) {
            // start() memberi callback failure untuk kegagalan validasi/koneksi.
            // Jangan membuka BrowserWindow sebagai fallback.
        }
    }

    /**
     * Teks OCR -> Google AI Mode lewat URL pencarian AI Mode (udm=50&q=...). Parameter ini dipakai
     * Chrome pada omnibox AI Mode, tetapi TIDAK didokumentasikan resmi oleh Google. Tidak ada
     * selector DOM dan tidak ada clipboard: pertanyaan ikut di URL sehingga langsung diproses.
     */
    private fun sendToAiMode(ocrText: String) {
        if (!hasInternet()) {
            failAndRetry("Tidak ada koneksi internet. Sambungkan lalu tekan ✓ lagi.")
            return
        }
        var question = ocrText
        if (question.length > MAX_QUESTION_CHARS) {
            question = question.take(MAX_QUESTION_CHARS)
            Toast.makeText(this,
                "Teks terlalu panjang; hanya $MAX_QUESTION_CHARS karakter pertama yang dikirim.",
                Toast.LENGTH_LONG).show()
        }
        val prompt = "Tolong bantu jawab dan jelaskan soal berikut dengan langkah yang mudah dipahami:\n\n$question"
        val url = GOOGLE_AI_MODE_URL + Uri.encode(prompt)

        closePointerOverlay()
        val window = browserWindow ?: createBrowser()
        if (window == null) {
            failAndRetry("Browser tidak dapat dibuka. Coba lagi.")
            return
        }
        try {
            activeMode = Mode.BROWSER
            bubble?.visibility = View.GONE
            // Stage 11.1: hasil Pointer = AI View Mode. Diset SEBELUM navigate/show agar tidak ada
            // celah sentuhan yang sempat membuat window fokusable.
            window.setAiReadOnlyMode(true)
            window.navigate(url)
            window.show()
            savedSelection = null
            mainHandler.removeCallbacks(aiCheckRunnable)
            mainHandler.postDelayed(aiCheckRunnable, AI_CHECK_DELAY_MS)
        } catch (error: RuntimeException) {
            Log.e(TAG, "Google AI Mode gagal dibuka", error)
            window.setAiReadOnlyMode(false)
            window.hide()
            failAndRetry("Google AI Mode gagal dibuka. Coba lagi.")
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
        private const val OVERLAY_SETTLE_MS = 300L
        private const val AI_CHECK_DELAY_MS = 25000L
        const val ACTION_STOP = "com.ilham.floatingbrowser.action.STOP"
        const val ACTION_OPEN_BROWSER = "com.ilham.floatingbrowser.action.OPEN_BROWSER"
        const val ACTION_OPEN_POINTER = "com.ilham.floatingbrowser.action.OPEN_POINTER"
        const val ACTION_SHOW_BUBBLE = "com.ilham.floatingbrowser.action.SHOW_BUBBLE"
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
