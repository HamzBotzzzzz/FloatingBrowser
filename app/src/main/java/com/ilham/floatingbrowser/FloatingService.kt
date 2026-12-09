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
import kotlin.math.roundToInt

/**
 * Foreground service yang memiliki floating bubble, jendela browser, dan satu-satunya WebView.
 * Hanya ada satu instance service; memanggil start berulang kali tidak membuat bubble ganda.
 *
 * Siklus browser:
 *  - Tap bubble pertama kali -> WebView + BrowserWindow dibuat (sekali).
 *  - Minimize                -> window disembunyikan, WebView tetap hidup, bubble kembali.
 *  - Tap bubble lagi         -> window yang sama ditampilkan, halaman tidak berubah.
 *  - Close / service berhenti -> WebView dihancurkan. Tap bubble berikutnya membuat yang baru.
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
        // Sisa izin URI dari proses sebelumnya (bila ada) dibersihkan.
        UploadBridge.releasePermissions(contentResolver)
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
    }

    override fun onDestroy() {
        appOps?.stopWatchingMode(overlayOpListener)
        appOps = null
        mainHandler.removeCallbacksAndMessages(null)
        destroyBrowser()
        removeBubble()
        isRunning = false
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
        openBrowser()
    }

    // ---------------------------------------------------------------- Browser

    private fun openBrowser() {
        // Bubble ditekan saat pemilih file terbuka: batalkan upload dan kembali ke browser.
        if (UploadBridge.hasPending()) UploadBridge.cancel(notify = false)
        val window = browserWindow ?: createBrowser() ?: return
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
     * Website meminta file. Jendela disembunyikan sementara (overlay akan menutupi pemilih file),
     * WebView tetap hidup. Callback diselesaikan oleh UploadBridge, dan jendela dimunculkan lagi
     * oleh [restoreAfterPicker] begitu file dipilih, dibatalkan, atau gagal.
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
        UploadBridge.begin(callback, request) { restoreAfterPicker() }

        // Diluncurkan SELAGI jendela/bubble masih terlihat (izin SYSTEM_ALERT_WINDOW mengizinkan
        // service memulai activity), baru kemudian jendela disembunyikan.
        try {
            startActivity(
                Intent(this, FilePickerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gagal membuka pemilih file", e)
            UploadBridge.cancel(notify = false)
            return
        }

        window.hide()
        bubble?.let { view ->
            view.visibility = View.VISIBLE
            view.restorePosition()
        }
    }

    private fun restoreAfterPicker() {
        val window = browserWindow ?: return
        bubble?.visibility = View.GONE
        window.show()
    }

    /** Minimize: hanya menyembunyikan window. WebView, riwayat, dan scroll tidak disentuh. */
    private fun minimizeBrowser() {
        webView?.url?.let { session.saveUrl(it) }
        browserWindow?.hide()
        bubble?.let { view ->
            view.visibility = View.VISIBLE
            view.restorePosition()
        }
    }

    /** Close: WebView dihancurkan dan sesi tersimpan dihapus. Bubble tetap ada. */
    private fun closeBrowser() {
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

        // Selesaikan callback upload yang menggantung dan lepas izin URI.
        UploadBridge.cancel(notify = false)
        UploadBridge.releasePermissions(contentResolver)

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
