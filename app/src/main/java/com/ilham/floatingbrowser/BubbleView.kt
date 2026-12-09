package com.ilham.floatingbrowser

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bubble melayang: bisa di-drag ke seluruh layar, snap ke tepi kiri/kanan saat dilepas,
 * dan memanggil [onTap] ketika ditekan tanpa digeser.
 * View ini tidak menambah atau menghapus dirinya sendiri dari WindowManager;
 * itu tanggung jawab FloatingService.
 */
class BubbleView(
    context: Context,
    private val windowManager: WindowManager,
    private val params: WindowManager.LayoutParams,
    onTap: () -> Unit
) : FrameLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var snapAnimator: ValueAnimator? = null

    private var bounds = Rect()
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var dragging = false

    // Sisi dan posisi vertikal (0..1) terakhir yang dipilih pengguna; dipakai setelah rotasi.
    private var dockRight = true
    private var yRatio = DEFAULT_Y_RATIO

    init {
        setBackgroundResource(R.drawable.bg_bubble)
        LayoutInflater.from(context).inflate(R.layout.view_bubble, this, true)
        setOnClickListener { onTap() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnimator?.cancel()
                bounds = usableBounds(windowManager, resources)
                downRawX = event.rawX
                downRawY = event.rawY
                downX = params.x
                downY = params.y
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                }
                if (dragging) {
                    params.x = (downX + dx).roundToInt()
                        .coerceIn(bounds.left, maxOf(bounds.left, bounds.right - params.width))
                    params.y = (downY + dy).roundToInt()
                        .coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - params.height))
                    applyLayout()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragging) performClick()
                dragging = false
                snapToEdge()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                snapToEdge()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Tempelkan bubble ke tepi kiri/kanan terdekat dan pastikan posisinya di dalam layar. */
    fun snapToEdge(animate: Boolean = true) {
        val area = usableBounds(windowManager, resources)
        val maxX = maxOf(area.left, area.right - params.width)
        val maxY = maxOf(area.top, area.bottom - params.height)

        params.y = params.y.coerceIn(area.top, maxY)
        val centerX = params.x + params.width / 2
        val targetX = if (centerX < (area.left + area.right) / 2) area.left else maxX

        // Ingat pilihan pengguna untuk dipulihkan setelah perubahan orientasi.
        dockRight = targetX != area.left
        val span = maxY - area.top
        yRatio = if (span > 0) (params.y - area.top) / span.toFloat() else 0f

        snapAnimator?.cancel()
        if (!animate || params.x == targetX) {
            params.x = targetX
            applyLayout()
            return
        }

        snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                params.x = it.animatedValue as Int
                applyLayout()
            }
            start()
        }
    }

    /**
     * Pasang ulang bubble ke tepi (kiri/kanan) dan posisi vertikal proporsional yang terakhir
     * dipilih, memakai batas layar saat ini. Dipakai setelah rotasi atau window ditutup.
     */
    fun restorePosition() {
        snapAnimator?.cancel()
        val area = usableBounds(windowManager, resources)
        val maxX = maxOf(area.left, area.right - params.width)
        val maxY = maxOf(area.top, area.bottom - params.height)
        params.x = if (dockRight) maxX else area.left
        params.y = (area.top + yRatio * (maxY - area.top)).roundToInt().coerceIn(area.top, maxY)
        applyLayout()
    }

    private fun applyLayout() {
        if (!isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(this, params)
        } catch (_: IllegalArgumentException) {
            // View sudah dilepas dari WindowManager; abaikan.
        }
    }

    override fun onDetachedFromWindow() {
        snapAnimator?.cancel()
        snapAnimator = null
        super.onDetachedFromWindow()
    }

    private companion object {
        const val SNAP_DURATION_MS = 200L
        const val DEFAULT_Y_RATIO = 0.3f
    }
}
