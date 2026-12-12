package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * Floating menu yang muncul di dekat bubble saat bubble diketuk (Stage 10.4).
 *
 * Lima item: Browser Mode, Pointer Mode, Automatic Answer (Stage 17), Hide Bubble, Settings. Gaya: permukaan charcoal, border
 * abu-abu, bayangan keras (neo-brutalist), teks putih. Window hanya seukuran menu (bukan layar penuh);
 * sentuhan di luar menu ditangkap lewat FLAG_WATCH_OUTSIDE_TOUCH dan dilaporkan ke [onOutside].
 *
 * View ini tidak menambah/menghapus dirinya dari WindowManager; itu tugas FloatingService.
 * Setelah animasi tutup selesai, [onClosed] dipanggil tepat sekali (kecuali setelah [release]).
 * Pemilihan item: animasi tekan singkat -> aksi dijalankan -> menu memudar.
 */
class ModeMenuWindow(
    context: Context,
    private val onBrowser: () -> Unit,
    private val onPointer: () -> Unit,
    private val onAutomatic: () -> Unit,
    private val onHide: () -> Unit,
    private val onSettings: () -> Unit,
    private val onOutside: () -> Unit,
    private val onClosed: (ModeMenuWindow) -> Unit
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private var closing = false
    private var released = false

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.bg_s104_menu)
        // Ruang bayangan keras (kanan/bawah) ditambahkan ke padding agar isi tidak tertimpa bayangan.
        val pad = dp(PADDING_DP)
        val shadow = dp(SHADOW_DP)
        setPadding(pad, pad, pad + shadow, pad + shadow)

        addItem(R.drawable.ic_s10_browser, R.string.s104_menu_browser, false) { onBrowser() }
        addItem(R.drawable.ic_s10_pointer, R.string.s104_menu_pointer, true) { onPointer() }
        // Stage 17: Automatic Answer membuka jendela floating sendiri (bukan Pointer Overlay).
        addItem(R.drawable.ic_s17_auto, R.string.s17_menu_auto, true) { onAutomatic() }
        addItem(R.drawable.ic_s104_hide, R.string.s104_menu_hide, true) { onHide() }
        addItem(R.drawable.ic_s104_settings, R.string.s104_menu_settings, true) { onSettings() }
    }

    private fun addItem(iconRes: Int, labelRes: Int, gapAbove: Boolean, action: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ITEM_HEIGHT_DP)
            setPadding(dp(8), dp(6), dp(12), dp(6))
            setBackgroundResource(R.drawable.bg_s104_item)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(labelRes)
        }
        row.addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                setBackgroundResource(R.drawable.bg_s10_icon_box)
                setPadding(dp(7), dp(7), dp(7), dp(7))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(dp(ICON_BOX_DP), dp(ICON_BOX_DP))
        )
        row.addView(
            TextView(context).apply {
                setText(labelRes)
                setTextColor(context.getColor(R.color.s10_text))
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = 0.08f
                maxLines = 1
            },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12)
            }
        )
        row.setOnClickListener { select(row, action) }
        addView(
            row,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (gapAbove) topMargin = dp(GAP_DP)
            }
        )
    }

    // ---------------------------------------------------------------- Posisi

    /**
     * Hitung posisi window dekat bubble ([anchor], koordinat layar) di dalam [area] yang aman.
     * Menu di sisi dalam layar relatif terhadap bubble (bubble di kiri -> menu di kanannya, dan
     * sebaliknya), diratakan secara vertikal dengan bubble, lalu dijepit agar tidak keluar layar.
     * Titik pivot animasi diarahkan ke bubble.
     */
    fun buildParams(anchor: Rect, area: Rect): WindowManager.LayoutParams {
        val gap = dp(ANCHOR_GAP_DP)
        val margin = dp(EDGE_MARGIN_DP)
        val width = min(dp(MENU_WIDTH_DP), max(1, area.width() - 2 * margin))

        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(max(1, area.height()), MeasureSpec.AT_MOST)
        )
        val height = measuredHeight

        val bubbleOnLeft = (anchor.left + anchor.right) / 2 < (area.left + area.right) / 2
        val rawX = if (bubbleOnLeft) anchor.right + gap else anchor.left - gap - width
        val rawY = (anchor.top + anchor.bottom) / 2 - height / 2
        val x = rawX.coerceIn(area.left, max(area.left, area.right - width))
        val y = rawY.coerceIn(area.top, max(area.top, area.bottom - height))

        pivotX = if (bubbleOnLeft) 0f else width.toFloat()
        pivotY = ((anchor.top + anchor.bottom) / 2 - y).coerceIn(0, height).toFloat()

        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Flag yang sama dengan bubble agar koordinat x/y berada di ruang yang sama.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    // ---------------------------------------------------------------- Animasi

    /** Muncul: fade-in + scale ringan dari sisi bubble. Hardware layer hanya selama animasi. */
    fun animateIn() {
        alpha = 0f
        scaleX = SCALE_FROM
        scaleY = SCALE_FROM
        animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(IN_MS)
            .setInterpolator(DecelerateInterpolator())
            .withLayer()
            .start()
    }

    /** Tutup dengan animasi (mis. tap di luar). Aman dipanggil berulang. */
    fun dismiss() {
        if (closing || released) return
        closing = true
        fadeOut()
    }

    /**
     * Lepas segera tanpa animasi dan tanpa memanggil [onClosed]; pemanggil yang melepas window.
     * Dipakai saat service berhenti, rotasi, atau menu diganti.
     */
    fun release() {
        released = true
        closing = true
        animate().cancel()
        for (i in 0 until childCount) getChildAt(i).animate().cancel()
    }

    private fun select(row: View, action: () -> Unit) {
        if (closing || released) return
        closing = true
        row.isSelected = true // gaya "ditekan": border putih tebal, tetap terlihat setelah jari diangkat
        row.animate()
            .scaleX(PRESS_SCALE).scaleY(PRESS_SCALE)
            .setDuration(PRESS_MS)
            .withEndAction {
                if (released) return@withEndAction
                action()
                fadeOut()
            }
            .start()
    }

    private fun fadeOut() {
        animate()
            .alpha(0f).scaleX(SCALE_TO).scaleY(SCALE_TO)
            .setDuration(OUT_MS)
            .setInterpolator(AccelerateInterpolator())
            .withLayer()
            .withEndAction {
                if (released) return@withEndAction
                released = true
                onClosed(this)
            }
            .start()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (!closing && !released) onOutside()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private companion object {
        const val MENU_WIDTH_DP = 252 // Stage 17: label "AUTOMATIC ANSWER" lebih panjang dari label lama
        const val PADDING_DP = 10
        const val SHADOW_DP = 4
        const val ITEM_HEIGHT_DP = 48
        const val ICON_BOX_DP = 36
        const val GAP_DP = 6
        const val ANCHOR_GAP_DP = 8
        const val EDGE_MARGIN_DP = 8

        const val IN_MS = 140L
        const val OUT_MS = 110L
        const val PRESS_MS = 70L
        const val SCALE_FROM = 0.88f
        const val SCALE_TO = 0.94f
        const val PRESS_SCALE = 0.95f
    }
}
