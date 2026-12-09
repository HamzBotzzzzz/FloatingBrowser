package com.ilham.floatingbrowser

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.util.Log
import android.view.WindowManager

/**
 * Memegang SATU sesi MediaProjection selama Floating Browser aktif (dimiliki FloatingService,
 * yang sudah foreground bertipe mediaProjection sebelum [start] dipanggil).
 *
 * Tidak ada perekaman yang diproses terus-menerus: VirtualDisplay hanya menulis ke ImageReader
 * (maks. 2 buffer, frame lama dibuang), dan satu frame baru HANYA dibaca saat [grabCrop]
 * dipanggil setelah tombol centang. Token izin tidak pernah disimpan; bila sistem menghentikan
 * proyeksi, [onEnded] dipanggil dan izin baru harus diminta lewat dialog resmi.
 */
class ScreenGrabber(
    private val context: Context,
    private val windowManager: WindowManager,
    private val handler: Handler,
    private val onEnded: () -> Unit
) {
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var width = 0
    private var height = 0

    val isActive: Boolean get() = projection != null

    /** Panggil di main thread, SETELAH startForeground(type mediaProjection). */
    fun start(resultCode: Int, data: Intent): Boolean {
        release()
        return try {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = manager.getMediaProjection(resultCode, data)
            projection = p
            // Wajib didaftarkan sebelum createVirtualDisplay (Android 14+).
            callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    handler.post { if (projection === p) { release(); onEnded() } }
                }
            }.also { p.registerCallback(it, handler) }
            val size = realScreenSize(windowManager)
            width = size.x.coerceAtLeast(1)
            height = size.y.coerceAtLeast(1)
            val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = r
            display = p.createVirtualDisplay(
                "FloatingBrowserPointerCapture", width, height,
                context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
            )
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "MediaProjection gagal dimulai", e)
            release()
            false
        }
    }

    /** Main thread. Sesuaikan ukuran bila layar berotasi sejak sesi dimulai. */
    fun prepareForCapture(): Boolean {
        val d = display ?: return false
        val size = realScreenSize(windowManager)
        val w = size.x.coerceAtLeast(1)
        val h = size.y.coerceAtLeast(1)
        if (w == width && h == height) return true
        return try {
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            d.resize(w, h, context.resources.displayMetrics.densityDpi)
            d.surface = newReader.surface
            reader?.close()
            reader = newReader
            width = w; height = h
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Resize virtual display gagal", e)
            false
        }
    }

    /**
     * Background thread. Mengambil frame terbaru, memotongnya sesuai [rect] (koordinat layar
     * fisik) dan mengembalikan Bitmap baru; pemanggil wajib me-recycle-nya.
     */
    fun grabCrop(rect: RectF): Bitmap {
        val r = reader ?: throw IllegalStateException("no_reader")
        val w = width
        val h = height
        if (!rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() ||
            !rect.bottom.isFinite() || rect.width() < 1f || rect.height() < 1f) {
            throw IllegalArgumentException("invalid_selection_rect")
        }
        var attempt = 0
        while (true) {
            val image = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null }
            if (image != null) {
                image.use {
                    val plane = it.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * w
                    val full = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                    try {
                        full.copyPixelsFromBuffer(plane.buffer)
                        val left = rect.left.toInt().coerceIn(0, w - 1)
                        val top = rect.top.toInt().coerceIn(0, h - 1)
                        val right = rect.right.toInt().coerceIn(left + 1, w)
                        val bottom = rect.bottom.toInt().coerceIn(top + 1, h)
                        return Bitmap.createBitmap(full, left, top, right - left, bottom - top)
                    } finally {
                        full.recycle()
                    }
                }
            }
            if (++attempt > MAX_FRAME_ATTEMPTS) throw IllegalStateException("no_frame")
            Thread.sleep(FRAME_RETRY_MS)
        }
    }

    /** Idempotent. Melepas VirtualDisplay, ImageReader, callback, dan menghentikan proyeksi. */
    fun release() {
        display?.release(); display = null
        reader?.close(); reader = null
        val p = projection; projection = null
        callback?.let { cb -> try { p?.unregisterCallback(cb) } catch (_: RuntimeException) { } }
        callback = null
        try { p?.stop() } catch (_: RuntimeException) { }
    }

    private companion object {
        const val TAG = "ScreenGrabber"
        const val FRAME_RETRY_MS = 120L
        const val MAX_FRAME_ATTEMPTS = 15
    }
}
