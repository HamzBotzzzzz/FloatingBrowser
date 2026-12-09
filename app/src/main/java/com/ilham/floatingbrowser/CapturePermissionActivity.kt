package com.ilham.floatingbrowser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log

/**
 * Hanya untuk MEMINTA ULANG izin screen capture ketika sesi MediaProjection sudah dihentikan
 * sistem (izin awal diminta MainActivity saat aktivasi). Dibuka oleh FloatingService, bukan
 * oleh pengguna dari menu awal. Hasilnya dikirim kembali ke FloatingService.
 */
class CapturePermissionActivity : Activity() {

    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean(KEY_LAUNCHED, false) ?: false
        if (launched) return
        if (!FloatingService.isRunning) { finish(); return }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            launched = true
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Dialog izin screen capture tidak bisa dibuka", e)
            sendToService(Intent(FloatingService.ACTION_PROJECTION_DENIED))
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
            if (resultCode == RESULT_OK && data != null) {
                sendToService(Intent().putExtra(FloatingService.EXTRA_PROJECTION_CODE, resultCode)
                    .putExtra(FloatingService.EXTRA_PROJECTION_DATA, data))
            } else {
                sendToService(Intent(FloatingService.ACTION_PROJECTION_DENIED))
            }
        }
        finish()
    }

    private fun sendToService(extra: Intent) {
        if (!FloatingService.isRunning) return
        val intent = Intent(this, FloatingService::class.java).apply {
            extra.action?.let { action = it }
            extra.extras?.let { putExtras(it) }
        }
        try {
            if (intent.action == FloatingService.ACTION_PROJECTION_DENIED) startService(intent)
            else startForegroundService(intent)
        }
        catch (e: RuntimeException) { Log.e(TAG, "FloatingService tidak dapat dihubungi", e) }
    }

    private companion object {
        const val REQUEST_CAPTURE = 8401
        const val KEY_LAUNCHED = "launched"
        const val TAG = "CapturePermission"
    }
}
