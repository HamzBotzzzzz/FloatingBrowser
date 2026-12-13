package com.ilham.floatingbrowser.ads

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.ilham.floatingbrowser.FloatingService
import com.ilham.floatingbrowser.R
import com.ilham.floatingbrowser.supabase.AccessStatus
import com.ilham.floatingbrowser.supabase.GuestAccess

/**
 * Stage 11C: menegakkan batas 30 menit sesi gratis di perangkat TANPA mengandalkan jam Android.
 *
 *  - Server mengirim sisa detik (waktu server). Tenggat lokal = SystemClock.elapsedRealtime() + sisa:
 *    jam monotonik yang tidak terpengaruh pengguna mengubah tanggal/jam perangkat.
 *  - Saat tenggat tiba, FloatingService dihentikan (sama seperti tombol STOP). Sesi di server tetap
 *    menjadi sumber kebenaran: START berikutnya selalu memeriksa access-status lagi.
 *  - Premium: tidak ada tenggat, tidak pernah dihentikan.
 *  - Hanya berjalan selama proses hidup; bila proses mati, FloatingService ikut mati (START_NOT_STICKY).
 */
object FreeSessionGuard {

    private val handler = Handler(Looper.getMainLooper())

    /** Tenggat (elapsedRealtime, ms). 0 = tidak ada sesi gratis yang dipantau. */
    @Volatile
    private var deadline = 0L

    /** True bila sesi gratis yang dipantau sudah lewat (atau server melaporkan tidak ada akses). */
    fun hasExpired(): Boolean {
        val d = deadline
        return d != 0L && SystemClock.elapsedRealtime() >= d
    }

    fun onAccessStatus(context: Context, status: AccessStatus) {
        val app = context.applicationContext
        when {
            status.tier == "premium" && status.accessGranted -> disarm()
            status.accessGranted && status.remainingSeconds != null -> arm(app, status.remainingSeconds)
            status.accessGranted -> Unit // server lama tanpa remaining_seconds: tidak ada tenggat lokal
            else -> {
                // Server: tidak ada akses. Tandai kedaluwarsa dan hentikan service bila masih jalan.
                deadline = SystemClock.elapsedRealtime().coerceAtLeast(1L)
                handler.removeCallbacksAndMessages(null)
                handler.post { enforce(app, notify = false) }
            }
        }
    }

    private fun arm(app: Context, remainingSeconds: Long) {
        val d = SystemClock.elapsedRealtime() + remainingSeconds * 1000L
        deadline = d.coerceAtLeast(1L)
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ enforce(app, notify = true) }, (remainingSeconds * 1000L).coerceAtLeast(0L))
    }

    private fun disarm() {
        deadline = 0L
        handler.removeCallbacksAndMessages(null)
    }

    private fun enforce(app: Context, notify: Boolean) {
        if (!hasExpired()) return
        if (FloatingService.isRunning) {
            try {
                app.stopService(android.content.Intent(app, FloatingService::class.java))
            } catch (e: RuntimeException) { /* abaikan */ }
            if (notify) Toast.makeText(app, R.string.s11c_toast_session_ended, Toast.LENGTH_LONG).show()
        }
        if (notify) GuestAccess.refresh(app, force = true)
    }
}
