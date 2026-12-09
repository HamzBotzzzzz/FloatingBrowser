package com.ilham.floatingbrowser

import android.app.Activity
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
import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.PixelFormat as AndroidPixelFormat
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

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
        if (intent?.action == ACTION_CAPTURE_PERMISSION) {
            startForeground(NOTIFICATION_ID, buildNotification())
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (resultCode == Activity.RESULT_OK && data != null) beginPointerCapture(resultCode, data)
            else { activeMode = Mode.NONE; Toast.makeText(this, R.string.pointer_permission_denied, Toast.LENGTH_LONG).show(); showBubbleAgain() }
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
            onPointer = { removeModeMenu(); requestPointerMode() })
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
        // Pointer is fully detached and capture resources released before browser is made visible.
        closePointerOverlay()
        activeMode = Mode.BROWSER
        openBrowser()
    }

    private fun requestPointerMode() {
        closePointerOverlay()
        closeBrowserForModeSwitch()
        activeMode = Mode.POINTER
        val intent = Intent(this, CapturePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startActivity(intent) }
        catch (e: RuntimeException) { activeMode = Mode.NONE; showBubbleAgain(); Toast.makeText(this, R.string.pointer_permission_failed, Toast.LENGTH_LONG).show() }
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
        val window = browserWindow ?: createBrowser() ?: return
        activeMode = Mode.BROWSER
        bubble?.visibility = View.GONE
        window.show()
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

    private fun beginPointerCapture(resultCode: Int, data: Intent) {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = manager.getMediaProjection(resultCode, data)
            projection = p
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        closePointerOverlay(stopProjection = false)
                        projection = null
                        projectionCallback = null
                        activeMode = Mode.NONE
                        showBubbleAgain()
                    }
                }
            }.also { p.registerCallback(it, mainHandler) }
            showPointerOverlay()
        } catch (e: RuntimeException) {
            Log.e(TAG, "MediaProjection gagal dimulai", e)
            closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
            Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun showPointerOverlay() {
        // Clear any previous selection surface but keep the freshly granted projection alive.
        closePointerOverlay(stopProjection = false)
        val overlay = PointerOverlay(this,
            onCancel = { closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain() },
            onConfirm = { rect -> captureSelectedArea(rect) })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            windowManager.addView(overlay, params)
            pointerOverlay = overlay
            // Re-add the same bubble view last so it stays above the full-screen touch surface.
            bringBubbleAbovePointer()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Pointer overlay gagal ditampilkan", e)
            closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
            Toast.makeText(this, R.string.pointer_overlay_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun captureSelectedArea(rect: RectF) {
        // Hide selection chrome and bubble before projection so the saved crop contains the
        // underlying app, not the overlay controls. The selection coordinates are retained.
        pointerOverlay?.let { view -> try { windowManager.removeViewImmediate(view) } catch (_: RuntimeException) { } }
        pointerOverlay = null
        bubble?.visibility = View.GONE
        val p = projection ?: run {
            closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
            Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show(); return
        }
        val dm = resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(1)
        val height = dm.heightPixels.coerceAtLeast(1)
        val reader = try { ImageReader.newInstance(width, height, AndroidPixelFormat.RGBA_8888, 2) }
            catch (e: RuntimeException) {
                closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
                Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show(); return
            }
        imageReader = reader
        try {
            virtualDisplay = p.createVirtualDisplay("FloatingBrowserStage8", width, height, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, mainHandler)
            mainHandler.postDelayed({
                try {
                    val image = reader.acquireLatestImage() ?: throw IllegalStateException("No frame available")
                    image.use {
                        val plane = it.planes[0]
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val full = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                        full.copyPixelsFromBuffer(plane.buffer)
                        val scaleX = full.width.toFloat() / width
                        val scaleY = full.height.toFloat() / height
                        val left = (rect.left * scaleX).toInt().coerceIn(0, full.width - 1)
                        val top = (rect.top * scaleY).toInt().coerceIn(0, full.height - 1)
                        val right = (rect.right * scaleX).toInt().coerceIn(left + 1, full.width)
                        val bottom = (rect.bottom * scaleY).toInt().coerceIn(top + 1, full.height)
                        val crop = Bitmap.createBitmap(full, left, top, right-left, bottom-top)
                        val out = File(cacheDir, "stage8-crop-${System.currentTimeMillis()}.png")
                        out.outputStream().use { stream -> crop.compress(Bitmap.CompressFormat.PNG, 100, stream) }
                        crop.recycle(); full.recycle()
                        Toast.makeText(this, getString(R.string.pointer_crop_saved, out.name), Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Crop area gagal", e)
                    Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show()
                } finally {
                    closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
                }
            }, 450L)
        } catch (e: RuntimeException) {
            Log.e(TAG, "VirtualDisplay gagal", e)
            closePointerOverlay(); activeMode = Mode.NONE; showBubbleAgain()
            Toast.makeText(this, R.string.pointer_capture_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun closePointerOverlay(stopProjection: Boolean = true) {
        val overlay = pointerOverlay
        pointerOverlay = null
        if (overlay != null) try { windowManager.removeViewImmediate(overlay) } catch (_: RuntimeException) { }
        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.close(); imageReader = null
        if (stopProjection) {
            val p = projection; projection = null
            projectionCallback?.let { cb -> try { p?.unregisterCallback(cb) } catch (_: RuntimeException) { } }
            projectionCallback = null
            try { p?.stop() } catch (_: RuntimeException) { }
        }
    }

    private fun bringBubbleAbovePointer() {
        val view = bubble ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        try {
            windowManager.removeViewImmediate(view)
            windowManager.addView(view, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Bubble tidak dapat diposisikan di atas pointer", e)
        }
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
        const val ACTION_STOP = "com.ilham.floatingbrowser.action.STOP"
        const val ACTION_CAPTURE_PERMISSION = "com.ilham.floatingbrowser.action.CAPTURE_PERMISSION"
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"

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
