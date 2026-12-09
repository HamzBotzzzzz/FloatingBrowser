package com.ilham.floatingbrowser

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView

/**
 * Splash animasi, hanya bagian dari alur setelah password benar:
 * logo fade-in + scale -> "FLOATING BROWSER" -> "MADE BY ILHAM" -> MainActivity.
 * Total sekitar 1,8 detik. Tidak ditampilkan lagi ketika pengguna kembali dari aplikasi lain.
 */
class SplashActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var logo: ImageView
    private lateinit var title: View
    private lateinit var subtitle: View

    private var destroyed = false
    private var resumed = false
    private var animationDone = false
    private var navigated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!AuthSession.isValid) {
            startActivity(Intent(this, PasswordActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_splash)
        logo = findViewById(R.id.splash_logo)
        title = findViewById(R.id.splash_title)
        subtitle = findViewById(R.id.splash_subtitle)

        val logoRes = Branding.logoRes(this)
        if (logoRes != 0) {
            logo.setImageResource(logoRes)
        } else {
            logo.visibility = View.GONE // tanpa logo pengganti
        }

        val shift = 10 * resources.displayMetrics.density
        title.alpha = 0f
        title.translationY = shift
        subtitle.alpha = 0f
        subtitle.translationY = shift

        if (logoRes != 0) {
            logo.alpha = 0f
            logo.scaleX = 0.85f
            logo.scaleY = 0.85f
            logo.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(550).setInterpolator(DecelerateInterpolator())
                .withEndAction { if (!destroyed) showTitle() }
                .start()
        } else {
            showTitle()
        }
    }

    private fun showTitle() {
        title.animate().alpha(1f).translationY(0f).setDuration(380)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { if (!destroyed) showSubtitle() }
            .start()
    }

    private fun showSubtitle() {
        subtitle.animate().alpha(1f).translationY(0f).setDuration(380)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (destroyed) return@withEndAction
                handler.postDelayed({
                    animationDone = true
                    goNext()
                }, 420)
            }
            .start()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // Bila animasi selesai saat aplikasi di background, lanjutkan setelah kembali tampil.
        if (animationDone) goNext()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    private fun goNext() {
        if (navigated || destroyed || !resumed) return
        navigated = true
        startActivity(Intent(this, MainActivity::class.java))
        finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Splash singkat: tombol kembali diabaikan agar alur tidak terputus.
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        if (::logo.isInitialized) {
            logo.animate().cancel()
            title.animate().cancel()
            subtitle.animate().cancel()
        }
        super.onDestroy()
    }
}
