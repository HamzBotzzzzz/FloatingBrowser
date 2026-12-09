package com.ilham.floatingbrowser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Hanya dibuka ketika pengguna menekan tombol centang di Pointer Overlay.
 * Menampilkan dialog izin MediaProjection, lalu menyerahkan hasilnya ke ScreenCaptureService.
 * Tidak pernah dibuka saat Pointer Mode baru dimulai.
 */
class CapturePermissionActivity : Activity() {

    private var launched = false
    private var resultHandled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean(KEY_LAUNCHED, false) ?: false
        if (launched) return // recreate (mis. rotasi): tunggu onActivityResult, jangan minta dua kali

        if (CaptureBridge.pendingRect == null) { // tidak ada permintaan aktif
            finish(); return
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            launched = true
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Dialog izin screen capture tidak bisa dibuka", e)
            CaptureBridge.deliver(CaptureBridge.Result.Failed("permission_dialog:" + e.javaClass.simpleName))
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED, launched)
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE) {
            resultHandled = true
            val rect = CaptureBridge.pendingRect
            if (resultCode == RESULT_OK && data != null && rect != null) {
                val intent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_CAPTURE
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                    putExtra(ScreenCaptureService.EXTRA_RECT, rect)
                }
                try {
                    // Activity sedang di foreground, jadi boleh memulai foreground service.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
                    else startService(intent)
                } catch (e: RuntimeException) {
                    Log.e(TAG, "ScreenCaptureService gagal dimulai", e)
                    CaptureBridge.deliver(CaptureBridge.Result.Failed("start_service:" + e.javaClass.simpleName))
                }
            } else {
                CaptureBridge.deliver(CaptureBridge.Result.PermissionDenied)
            }
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Ditutup tanpa hasil (mis. dialog disingkirkan sistem): jangan biarkan Pointer Mode menggantung.
        if (isFinishing && !resultHandled && CaptureBridge.pendingRect != null) {
            CaptureBridge.deliver(CaptureBridge.Result.PermissionDenied)
        }
    }

    companion object {
        const val REQUEST_CAPTURE = 8401
        private const val KEY_LAUNCHED = "launched"
        private const val TAG = "CapturePermission"
    }
}
