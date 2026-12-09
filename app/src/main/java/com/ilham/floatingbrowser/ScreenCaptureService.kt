package com.ilham.floatingbrowser

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import java.io.File

/**
 * Service satu-kali untuk MediaProjection. Dimulai hanya setelah pengguna menekan centang DAN
 * menyetujui dialog izin. Android 10+ mewajibkan foreground service bertipe mediaProjection
 * SEBELUM MediaProjectionManager.getMediaProjection() dipanggil; itu sebabnya capture
 * tidak dilakukan di FloatingService (foreground tanpa tipe tersebut).
 *
 * Alur: startForeground(type) -> getMediaProjection -> registerCallback -> VirtualDisplay ->
 * satu frame -> crop -> simpan PNG -> lepas semua -> stopSelf.
 */
class ScreenCaptureService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var working = false
    private var finished = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_CAPTURE || working) {
            if (!working) stopSelf()
            return START_NOT_STICKY
        }
        working = true

        // 1) Foreground bertipe mediaProjection lebih dulu, apa pun yang terjadi berikutnya.
        try {
            startAsMediaProjectionForeground()
        } catch (e: RuntimeException) {
            Log.e(TAG, "startForeground(mediaProjection) ditolak", e)
            finish(CaptureBridge.Result.Failed("fgs:" + e.javaClass.simpleName))
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        @Suppress("DEPRECATION")
        val rect = intent.getParcelableExtra<RectF>(EXTRA_RECT)
        if (resultCode != Activity.RESULT_OK || data == null || rect == null) {
            finish(CaptureBridge.Result.PermissionDenied)
            return START_NOT_STICKY
        }

        // 2) Proyeksi -> 3) callback -> 4) virtual display.
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = manager.getMediaProjection(resultCode, data)
            projection = p
            callback = object : MediaProjection.Callback() {
                override fun onStop() { main.post { finish(CaptureBridge.Result.Failed("projection_stopped")) } }
            }.also { p.registerCallback(it, main) } // wajib sebelum createVirtualDisplay (Android 14+)
            startCapture(p, rect)
        } catch (e: RuntimeException) {
            Log.e(TAG, "MediaProjection gagal dimulai", e)
            finish(CaptureBridge.Result.Failed("projection:" + e.javaClass.simpleName))
        }
        return START_NOT_STICKY
    }

    private fun startAsMediaProjectionForeground() {
        val channelId = "capture_service"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, getString(R.string.capture_channel_name), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        val notification = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_globe)
            .setContentTitle(getString(R.string.capture_notif_title))
            .setContentText(getString(R.string.capture_notif_text))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCapture(p: MediaProjection, rect: RectF) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = realScreenSize(wm)
        val width = size.x.coerceAtLeast(1)
        val height = size.y.coerceAtLeast(1)
        val dpi = resources.displayMetrics.densityDpi

        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = r
        display = p.createVirtualDisplay(
            "FloatingBrowserPointerCapture", width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, main
        )
        // Beri waktu dialog izin menutup dan frame pertama tiba; ulangi singkat bila belum ada frame.
        main.postDelayed({ grabFrame(r, rect, width, height, attempt = 0) }, FIRST_FRAME_DELAY_MS)
    }

    private fun grabFrame(r: ImageReader, rect: RectF, width: Int, height: Int, attempt: Int) {
        if (finished) return
        try {
            val image = r.acquireLatestImage()
            if (image == null) {
                if (attempt < MAX_FRAME_ATTEMPTS) {
                    main.postDelayed({ grabFrame(r, rect, width, height, attempt + 1) }, FRAME_RETRY_MS)
                } else {
                    finish(CaptureBridge.Result.Failed("no_frame"))
                }
                return
            }
            val name = image.use {
                if (!rect.left.isFinite() || !rect.top.isFinite() ||
                    !rect.right.isFinite() || !rect.bottom.isFinite() ||
                    rect.width() < 1f || rect.height() < 1f) {
                    throw IllegalArgumentException("invalid_selection_rect")
                }
                val plane = it.planes[0]
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * width
                val full = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                var crop: Bitmap? = null
                try {
                    full.copyPixelsFromBuffer(plane.buffer)
                    val left = rect.left.toInt().coerceIn(0, width - 1)
                    val top = rect.top.toInt().coerceIn(0, height - 1)
                    val right = rect.right.toInt().coerceIn(left + 1, width)
                    val bottom = rect.bottom.toInt().coerceIn(top + 1, height)
                    val cropBitmap = Bitmap.createBitmap(full, left, top, right - left, bottom - top)
                    crop = cropBitmap
                    val out = File(cacheDir, "stage8-crop-${System.currentTimeMillis()}.png")
                    val compressed = out.outputStream().use { stream -> cropBitmap.compress(Bitmap.CompressFormat.PNG, 100, stream) }
                    if (!compressed) { out.delete(); throw IllegalStateException("crop_compress_failed") }
                    out.name
                } finally {
                    crop?.recycle()
                    full.recycle()
                }
            }
            finish(CaptureBridge.Result.Saved(name))
        } catch (e: Exception) {
            Log.e(TAG, "Crop gagal", e)
            finish(CaptureBridge.Result.Failed("crop:" + e.javaClass.simpleName))
        }
    }

    /** Idempotent: lepas semua sumber daya, laporkan hasil, hentikan service. */
    private fun finish(result: CaptureBridge.Result) {
        if (finished) return
        finished = true
        main.removeCallbacksAndMessages(null)
        display?.release(); display = null
        reader?.close(); reader = null
        val p = projection; projection = null
        callback?.let { cb -> try { p?.unregisterCallback(cb) } catch (_: RuntimeException) { } }
        callback = null
        try { p?.stop() } catch (_: RuntimeException) { }
        CaptureBridge.deliver(result)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!finished) finish(CaptureBridge.Result.Failed("service_destroyed"))
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_CAPTURE = "com.ilham.floatingbrowser.action.SCREEN_CAPTURE"
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
        const val EXTRA_RECT = "capture_rect"
        private const val TAG = "ScreenCaptureService"
        private const val NOTIFICATION_ID = 2
        private const val FIRST_FRAME_DELAY_MS = 450L
        private const val FRAME_RETRY_MS = 150L
        private const val MAX_FRAME_ATTEMPTS = 8

        @Volatile var isRunning = false
            private set
    }
}
