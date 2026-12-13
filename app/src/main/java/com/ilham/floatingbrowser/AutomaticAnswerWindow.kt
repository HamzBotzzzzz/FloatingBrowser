package com.ilham.floatingbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * Stage 17: jendela floating Automatic Answer. Hanya tampilan: tidak memegang logika proses.
 * Semua keadaan berasal dari [AutoAnswerSnapshot] milik [AutomaticAnswerController] lewat [render]; aksi pengguna hanya
 * diteruskan ke callback. Seperti ModeMenuWindow/BrowserWindow, view ini tidak menambah/menghapus dirinya dari
 * WindowManager; itu tugas FloatingService. Gaya mengikuti menu bubble (charcoal, border abu-abu, bayangan keras).
 */
@SuppressLint("ClickableViewAccessibility")
class AutomaticAnswerWindow(
    context: Context,
    val params: WindowManager.LayoutParams,
    private val windowManager: WindowManager,
    private val limits: List<Int>,
    private val usableArea: () -> Rect,
    private val onStart: () -> Unit,
    private val onStop: () -> Unit,
    private val onLimit: (Int) -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val progressText: TextView
    private val headlineText: TextView
    private val errorText: TextView
    private val startButton: TextView
    private val stopButton: TextView
    private val chips = ArrayList<Pair<Int, TextView>>()
    private val stepValues = HashMap<Row, TextView>()

    private enum class Row(val labelRes: Int) {
        AI(R.string.s17_row_ai),
        DETECT(R.string.s17_row_detect),
        MATCH(R.string.s17_row_match),
        SELECT(R.string.s17_row_select),
        NEXT(R.string.s17_row_next)
    }

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.bg_s104_menu)
        val pad = dp(PADDING_DP)
        val shadow = dp(SHADOW_DP)
        setPadding(pad, pad, pad + shadow, pad + shadow)

        // Header: judul (area geser) + tombol tutup.
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(context).apply {
                setText(R.string.s17_title)
                setTextColor(context.getColor(R.color.s10_text))
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.08f
                maxLines = 1
            },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            TextView(context).apply {
                text = "\u2715"
                setTextColor(context.getColor(R.color.s10_text))
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
                isClickable = true
                contentDescription = context.getString(R.string.s17_close)
                setOnClickListener { onClose() }
            },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        attachDrag(header)

        // Progres + status proses saat ini.
        val progressRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressText = TextView(context).apply {
            setTextColor(context.getColor(R.color.s10_text))
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        }
        headlineText = TextView(context).apply {
            setTextColor(context.getColor(R.color.s10_muted))
            textSize = 11f
            gravity = Gravity.END
            maxLines = 2
        }
        progressRow.addView(progressText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        progressRow.addView(
            headlineText,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) }
        )
        addView(progressRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        // Pilihan batch limit.
        val chipRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (n in limits) {
            val chip = TextView(context).apply {
                text = n.toString()
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_s10_chip)
                isClickable = true
                contentDescription = context.getString(R.string.s17_limit_desc, n)
                setOnClickListener { onLimit(n) }
            }
            chips.add(n to chip)
            chipRow.addView(
                chip,
                LayoutParams(0, dp(34), 1f).apply { marginStart = dp(if (chips.size == 1) 0 else 6) }
            )
        }
        addView(chipRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        // Baris status tiap tahap.
        for (row in Row.values()) {
            val line = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            line.addView(
                TextView(context).apply {
                    setText(row.labelRes)
                    setTextColor(context.getColor(R.color.s10_muted))
                    textSize = 11f
                    letterSpacing = 0.04f
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            )
            val value = TextView(context).apply {
                setTextColor(context.getColor(R.color.s10_text))
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.END
            }
            stepValues[row] = value
            line.addView(value, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(
                line,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(if (row == Row.AI) 10 else 3)
                }
            )
        }

        // Informasi error.
        errorText = TextView(context).apply {
            setTextColor(context.getColor(R.color.s10_text))
            textSize = 11f
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundResource(R.drawable.bg_s10_chip)
        }
        addView(errorText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        // Start / Stop.
        val buttons = LinearLayout(context).apply { orientation = HORIZONTAL }
        startButton = TextView(context).apply {
            setText(R.string.s17_start)
            setTextColor(context.getColorStateList(R.color.s17_btn_primary_text))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_s10_btn_primary)
            isClickable = true
            setOnClickListener { if (isEnabled) onStart() }
        }
        stopButton = TextView(context).apply {
            setText(R.string.s17_stop)
            setTextColor(context.getColorStateList(R.color.s17_btn_outline_text))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_s10_btn_outline)
            isClickable = true
            setOnClickListener { if (isEnabled) onStop() }
        }
        buttons.addView(startButton, LayoutParams(0, dp(40), 1f))
        buttons.addView(stopButton, LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) })
        addView(buttons, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    // ---------------------------------------------------------------- Tampilan

    /** Gambar ulang dari keadaan controller yang sebenarnya. */
    fun render(s: AutoAnswerSnapshot) {
        progressText.text = context.getString(R.string.s17_progress, s.completed, s.limit)
        headlineText.setText(headlineRes(s))

        for ((n, chip) in chips) {
            val selected = n == s.limit
            chip.isSelected = selected
            chip.isEnabled = !s.state.isActive
            chip.setTextColor(
                context.getColor(
                    when {
                        !chip.isEnabled && !selected -> R.color.s10_disabled_text
                        selected -> R.color.s10_on_light
                        else -> R.color.s10_text
                    }
                )
            )
        }

        setStep(Row.AI, s.aiSync)
        setStep(Row.DETECT, s.detection)
        setStep(Row.MATCH, s.matching)
        setStep(Row.SELECT, s.selection)
        setStep(Row.NEXT, s.navigation)

        startButton.isEnabled = !s.state.isActive
        stopButton.isEnabled = s.state == AutoRunState.RUNNING

        if (s.stopReason.isProblem) {
            val base = context.getString(reasonRes(s.stopReason))
            errorText.text = if (s.detail.isNullOrEmpty()) base else "$base (${s.detail})"
            errorText.visibility = View.VISIBLE
        } else if (s.stopReason == AutoStopReason.USER_STOP && !s.detail.isNullOrEmpty()) {
            // Stop saat Stage 16 berjalan: tampilkan jumlah klik yang sempat terkirim.
            errorText.text = context.getString(R.string.s17_stop_detail, s.detail)
            errorText.visibility = View.VISIBLE
        } else {
            errorText.visibility = View.GONE
        }
    }

    /** Sembunyikan sementara agar tidak ikut tertangkap OCR (tidak menghapus window). */
    fun setCaptureHidden(hidden: Boolean) {
        visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    private fun setStep(row: Row, step: AutoStep) {
        val tv = stepValues[row] ?: return
        tv.text = when (step) {
            AutoStep.PENDING -> "\u2014"
            AutoStep.ACTIVE -> "\u2026"
            AutoStep.DONE -> "\u2713"
            AutoStep.FAILED -> "\u2715"
        }
        tv.setTextColor(
            context.getColor(if (step == AutoStep.PENDING) R.color.s10_disabled_text else R.color.s10_text)
        )
    }

    private fun headlineRes(s: AutoAnswerSnapshot): Int = when (s.state) {
        AutoRunState.IDLE -> R.string.s17_state_idle
        AutoRunState.STOPPING -> R.string.s17_state_stopping
        AutoRunState.COMPLETED -> R.string.s17_state_completed
        AutoRunState.STOPPED -> R.string.s17_state_stopped
        AutoRunState.NEEDS_REVIEW -> R.string.s17_state_review
        AutoRunState.FAILED -> R.string.s17_state_failed
        AutoRunState.RUNNING -> when (s.phase) {
            AutoPhase.EXTRACTING -> R.string.s17_phase_extract
            AutoPhase.PARSING -> R.string.s17_phase_parse
            AutoPhase.WAITING_AI -> R.string.s17_phase_ai
            AutoPhase.MATCHING -> R.string.s17_phase_match
            AutoPhase.INTERACTING -> R.string.s17_phase_interact
            AutoPhase.BETWEEN_QUESTIONS -> R.string.s17_phase_between
            AutoPhase.IDLE -> R.string.s17_phase_starting
        }
    }

    private fun reasonRes(r: AutoStopReason): Int = when (r) {
        AutoStopReason.NOT_READY_ACCESSIBILITY -> R.string.s17_err_accessibility
        AutoStopReason.BUSY_OTHER_FEATURE -> R.string.s17_err_busy
        AutoStopReason.NO_INTERNET -> R.string.s17_err_no_internet
        AutoStopReason.BROWSER_UNAVAILABLE -> R.string.s17_err_browser
        AutoStopReason.EXTRACTION_FAILED -> R.string.s17_err_extraction
        AutoStopReason.EXTRACTION_TIMEOUT -> R.string.s17_err_extraction_timeout
        AutoStopReason.PARSE_INVALID -> R.string.s17_err_parse_invalid
        AutoStopReason.PARSE_NEEDS_REVIEW -> R.string.s17_err_parse_review
        AutoStopReason.DUPLICATE_QUESTION -> R.string.s17_err_duplicate
        AutoStopReason.AI_FAILED -> R.string.s17_err_ai
        AutoStopReason.AI_TIMEOUT -> R.string.s17_err_ai_timeout
        AutoStopReason.PROMPT_FAILED -> R.string.s17_err_prompt
        AutoStopReason.MATCH_AMBIGUOUS -> R.string.s17_err_match_ambiguous
        AutoStopReason.MATCH_NONE -> R.string.s17_err_match_none
        AutoStopReason.UI_FAILED -> R.string.s17_err_ui
        AutoStopReason.UI_NEEDS_REVIEW -> R.string.s17_err_ui_review
        AutoStopReason.UI_TIMEOUT -> R.string.s17_err_ui_timeout
        AutoStopReason.INTERNAL_ERROR -> R.string.s17_err_internal
        // Bukan masalah; tidak pernah ditampilkan sebagai error.
        AutoStopReason.NONE, AutoStopReason.USER_STOP, AutoStopReason.LIMIT_REACHED -> R.string.s17_err_internal
    }

    // ---------------------------------------------------------------- Geser

    private fun attachDrag(handle: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                }
                MotionEvent.ACTION_MOVE -> moveTo(
                    startX + (ev.rawX - downX).toInt(),
                    startY + (ev.rawY - downY).toInt()
                )
            }
            true
        }
    }

    /** Pindahkan window, dijepit ke area layar yang aman. */
    fun moveTo(x: Int, y: Int) {
        val area = usableArea()
        val w = if (width > 0) width else params.width
        val h = if (height > 0) height else dp(MIN_HEIGHT_DP)
        params.x = x.coerceIn(area.left, max(area.left, area.right - w))
        params.y = y.coerceIn(area.top, max(area.top, area.bottom - h))
        try { windowManager.updateViewLayout(this, params) } catch (_: RuntimeException) { }
    }

    /** Jepit ulang ke layar saat ini (rotasi). Idempotent. */
    fun refit() = moveTo(params.x, params.y)

    private fun dp(value: Int): Int = (value * density).toInt()

    companion object {
        private const val WIDTH_DP = 264
        private const val PADDING_DP = 10
        private const val SHADOW_DP = 4
        private const val EDGE_MARGIN_DP = 8
        private const val TOP_OFFSET_DP = 72
        private const val MIN_HEIGHT_DP = 200

        /** Posisi awal: kanan atas area aman; [savedX]/[savedY] (bila ada) memulihkan posisi terakhir. */
        fun createParams(
            windowManager: WindowManager,
            resources: android.content.res.Resources,
            savedX: Int?,
            savedY: Int?
        ): WindowManager.LayoutParams {
            val d = resources.displayMetrics.density
            val area = usableBounds(windowManager, resources)
            val margin = (EDGE_MARGIN_DP * d).toInt()
            val width = min((WIDTH_DP * d).toInt(), max(1, area.width() - 2 * margin))
            val x = savedX ?: (area.right - width - margin)
            val y = savedY ?: (area.top + (TOP_OFFSET_DP * d).toInt())
            return WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                // Flag yang sama dengan menu/bubble: koordinat x/y berada di ruang yang sama; tidak mengambil fokus dari aplikasi target.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
            }
        }
    }
}
