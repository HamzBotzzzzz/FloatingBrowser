package com.ilham.floatingbrowser

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Gerbang password (launcher). Alur:
 *  - Sesi sudah valid          -> langsung ke MainActivity.
 *  - Password benar (normal)   -> SplashActivity -> MainActivity.
 *  - Mode EXTRA_RETURN         -> dipanggil dari MainActivity yang sudah terbuka (mis. setelah STOP);
 *                                 setelah benar cukup finish() kembali ke MainActivity.
 */
class PasswordActivity : Activity() {

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var fieldBox: View
    private lateinit var field: EditText
    private lateinit var toggle: ImageButton
    private lateinit var enter: Button
    private lateinit var error: TextView

    private var returnMode = false
    private var passwordVisible = false
    private var busy = false
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        returnMode = intent.getBooleanExtra(EXTRA_RETURN, false)

        if (AuthSession.isValid) {
            if (!returnMode) startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_password)
        scroll = findViewById(R.id.gate_scroll)
        content = findViewById(R.id.gate_content)
        fieldBox = findViewById(R.id.gate_field_box)
        field = findViewById(R.id.gate_field)
        toggle = findViewById(R.id.gate_toggle)
        enter = findViewById(R.id.gate_enter)
        error = findViewById(R.id.gate_error)

        applyContentWidth()
        showLogoIfAvailable()

        toggle.setOnClickListener { togglePasswordVisibility() }
        enter.setOnClickListener { submit() }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        field.setOnFocusChangeListener { _, hasFocus ->
            fieldBox.isSelected = hasFocus
            if (hasFocus) scroll.postDelayed({ scrollToEnter() }, 300)
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (error.alpha > 0f) error.animate().alpha(0f).setDuration(150).start()
            }
        })

        if (savedInstanceState == null) playEntrance()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::content.isInitialized) {
            applyContentWidth()
            scroll.postDelayed({ if (field.hasFocus()) scrollToEnter() }, 300)
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Mode kembali: batal berarti keluar dari aplikasi, bukan menampilkan MainActivity tanpa sesi.
        if (returnMode) finishAffinity() else super.onBackPressed()
    }

    // ------------------------------------------------------------ Tampilan

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** Lebar konten dibatasi 380dp agar tetap proporsional di tablet dan landscape. */
    private fun applyContentWidth() {
        val available = resources.displayMetrics.widthPixels - dp(56)
        content.layoutParams = (content.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            width = min(available, dp(380))
        }
        content.requestLayout()
    }

    private fun showLogoIfAvailable() {
        val res = Branding.logoRes(this)
        if (res == 0) return
        findViewById<ImageView>(R.id.gate_logo).apply {
            setImageResource(res)
            visibility = View.VISIBLE
        }
    }

    private fun playEntrance() {
        val ids = intArrayOf(
            R.id.gate_logo, R.id.gate_title, R.id.gate_subtitle,
            R.id.gate_field_box, R.id.gate_enter
        )
        var delay = 0L
        for (id in ids) {
            val view = findViewById<View>(id)
            if (view.visibility != View.VISIBLE) continue
            view.alpha = 0f
            view.translationY = dp(16).toFloat()
            view.animate().alpha(1f).translationY(0f)
                .setStartDelay(delay).setDuration(380)
                .setInterpolator(DecelerateInterpolator()).start()
            delay += 70
        }
    }

    private fun scrollToEnter() {
        scroll.smoothScrollTo(0, enter.bottom)
    }

    private fun togglePasswordVisibility() {
        passwordVisible = !passwordVisible
        val selection = field.selectionEnd
        field.transformationMethod = if (passwordVisible) {
            HideReturnsTransformationMethod.getInstance()
        } else {
            PasswordTransformationMethod.getInstance()
        }
        field.setSelection(selection.coerceIn(0, field.text.length))
        toggle.setImageResource(if (passwordVisible) R.drawable.ic_s7_eye_off else R.drawable.ic_s7_eye)
        toggle.contentDescription = getString(
            if (passwordVisible) R.string.s7_hide_password else R.string.s7_show_password
        )
    }

    private fun showError(message: String, shake: Boolean) {
        error.text = message
        error.animate().cancel()
        error.alpha = 0f
        error.animate().alpha(1f).setDuration(200).start()
        if (shake) shakeField()
    }

    private fun shakeField() {
        val d = dp(8).toFloat()
        fieldBox.animate().cancel()
        fieldBox.translationX = 0f
        fieldBox.animate().translationX(-d).setDuration(60).withEndAction {
            fieldBox.animate().translationX(d).setDuration(90).withEndAction {
                fieldBox.animate().translationX(-d / 2).setDuration(80).withEndAction {
                    fieldBox.animate().translationX(0f).setDuration(60).start()
                }.start()
            }.start()
        }.start()
    }

    // ------------------------------------------------------------ Verifikasi

    private fun submit() {
        if (busy) return

        val lockLeft = lockRemainingSeconds()
        if (lockLeft > 0) {
            showError(getString(R.string.s7_locked, lockLeft), true)
            return
        }

        val input = field.text.toString()
        if (input.isEmpty()) {
            showError(getString(R.string.s7_empty), true)
            return
        }

        busy = true
        enter.isEnabled = false
        executor.execute {
            val ok = PasswordVerifier.verify(input)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                enter.isEnabled = true
                if (ok) onSuccess() else onWrong()
            }
        }
    }

    private fun onSuccess() {
        failedAttempts = 0
        lockUntil = 0L
        AuthSession.grant()
        field.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(field.windowToken, 0)

        if (!returnMode) startActivity(Intent(this, SplashActivity::class.java))
        finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun onWrong() {
        field.setText("")
        failedAttempts++
        if (failedAttempts >= MAX_ATTEMPTS) {
            failedAttempts = 0
            lockUntil = SystemClock.elapsedRealtime() + LOCK_MS
            showError(getString(R.string.s7_locked, lockRemainingSeconds()), true)
        } else {
            showError(getString(R.string.s7_wrong), true)
        }
    }

    private fun lockRemainingSeconds(): Int {
        val left = lockUntil - SystemClock.elapsedRealtime()
        return if (left <= 0) 0 else ((left + 999) / 1000).toInt()
    }

    companion object {
        const val EXTRA_RETURN = "com.ilham.floatingbrowser.extra.RETURN_TO_MAIN"

        private const val MAX_ATTEMPTS = 5
        private const val LOCK_MS = 30_000L

        // Di companion agar tidak hilang saat activity dibuat ulang; hanya di memori.
        private var failedAttempts = 0
        private var lockUntil = 0L
    }
}
