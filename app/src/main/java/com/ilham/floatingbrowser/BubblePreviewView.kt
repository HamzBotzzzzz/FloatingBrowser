package com.ilham.floatingbrowser

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator

/**
 * Live Preview: layar mini dengan bubble berukuran asli (skala 1:1 dalam dp).
 * Bubble bisa di-drag; saat dilepas ia snap ke tepi kiri/kanan dan posisi barunya
 * dilaporkan ke [listener]. Perubahan konfigurasi lewat [setConfig] langsung tergambar.
 */
class BubblePreviewView(context: Context) : View(context) {

    interface Listener {
        /** Dipanggil terus selama drag (hanya posisi vertikal, 0..100). */
        fun onDragging(verticalPercent: Int)
        /** Dipanggil saat drag dilepas dan bubble sudah menentukan sisi. */
        fun onPositionChanged(side: SnapSide, verticalPercent: Int)
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val drawer = BubbleDrawer(context)
    private var config = BubbleConfig()
    private var stealth = false
    private val stealthLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.s10_muted)
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        letterSpacing = 0.15f
    }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.s10_surface) }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = context.getColor(R.color.s10_line)
    }
    private val mockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.s10_surface_alt) }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.s10_stroke)
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
    }
    private val panelRect = RectF()
    private val clip = Path()
    private val radius = 20f * density

    // State drag
    private var dragging = false
    private var moved = false
    private var grabDx = 0f
    private var grabDy = 0f
    private var dragLeft = 0f
    private var dragTop = 0f
    private var downX = 0f
    private var downY = 0f
    private var pressScale = 1f
    private var scaleAnim: ValueAnimator? = null
    private var snapAnim: ValueAnimator? = null
    private var snapping = false

    init {
        // Bayangan bubble (setShadowLayer) hanya tergambar benar pada layer software.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    fun setConfig(c: BubbleConfig) {
        config = c
        invalidate()
    }

    /** Stealth ON: bubble di preview digambar samar agar tetap bisa diatur; di layar sebenarnya tidak terlihat. */
    fun setStealth(on: Boolean) {
        if (stealth == on) return
        stealth = on
        invalidate()
    }

    fun setIconBitmap(bitmap: android.graphics.Bitmap?) {
        drawer.iconBitmap = bitmap
        invalidate()
    }

    private fun bubbleW() = drawer.widthPx(config)
    private fun bubbleH() = drawer.heightPx(config)

    private fun restLeft(side: SnapSide): Float =
        if (side == SnapSide.LEFT) 0f else (width - bubbleW()).coerceAtLeast(0f)

    private fun restTop(): Float =
        ((height - bubbleH()).coerceAtLeast(0f)) * config.verticalPercent / 100f

    private fun currentLeft() = if (dragging || snapping) dragLeft else restLeft(config.snapSide)
    private fun currentTop() = if (dragging || snapping) dragTop else restTop()

    override fun onDraw(canvas: Canvas) {
        panelRect.set(0f, 0f, width.toFloat(), height.toFloat())
        val inset = panelStroke.strokeWidth / 2f
        panelRect.inset(inset, inset)
        canvas.drawRoundRect(panelRect, radius, radius, panelPaint)

        val save = canvas.save()
        clip.reset()
        clip.addRoundRect(panelRect, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)

        // Isi tiruan "aplikasi" di belakang bubble agar kontras dan bayangan terlihat realistis.
        val m = 18f * density
        canvas.drawRoundRect(m, m, width * 0.55f, m + 12f * density, 6f * density, 6f * density, mockPaint)
        canvas.drawRoundRect(m, m + 26f * density, width * 0.8f, m + 90f * density, 12f * density, 12f * density, mockPaint)
        canvas.drawRoundRect(m, m + 104f * density, width * 0.65f, m + 116f * density, 6f * density, 6f * density, mockPaint)
        canvas.drawLine(0f, 0f, 0f, height.toFloat(), guidePaint)
        canvas.drawLine(width.toFloat(), 0f, width.toFloat(), height.toFloat(), guidePaint)

        val shown = if (stealth) config.copy(opacityPct = STEALTH_GHOST_OPACITY) else config
        drawer.draw(canvas, currentLeft(), currentTop(), shown, pressScale)
        if (stealth) {
            canvas.drawText(context.getString(R.string.studio_preview_stealth), width / 2f, height - 14f * density, stealthLabel)
        }
        canvas.restoreToCount(save)
        canvas.drawRoundRect(panelRect, radius, radius, panelStroke)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Snap yang masih berjalan diselesaikan (bukan dibatalkan) agar posisinya tetap tersimpan.
                if (snapping) snapAnim?.end()
                val l = currentLeft()
                val t = currentTop()
                val slop = 10f * density
                val hit = event.x >= l - slop && event.x <= l + bubbleW() + slop &&
                    event.y >= t - slop && event.y <= t + bubbleH() + slop
                if (!hit) return false
                dragging = true
                moved = false
                dragLeft = l
                dragTop = t
                grabDx = event.x - l
                grabDy = event.y - t
                downX = event.x
                downY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                animatePress(0.94f)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                if (!moved && (Math.abs(event.x - downX) > touchSlop || Math.abs(event.y - downY) > touchSlop)) moved = true
                if (moved) {
                    dragLeft = (event.x - grabDx).coerceIn(0f, (width - bubbleW()).coerceAtLeast(0f))
                    dragTop = (event.y - grabDy).coerceIn(0f, (height - bubbleH()).coerceAtLeast(0f))
                    listener?.onDragging(verticalFromTop(dragTop))
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                animatePress(1f)
                parent?.requestDisallowInterceptTouchEvent(false)
                if (moved) finishDrag() else invalidate()
                return true
            }
        }
        return false
    }

    private fun verticalFromTop(top: Float): Int {
        val range = (height - bubbleH()).coerceAtLeast(1f)
        return (top / range * 100f).toInt().coerceIn(0, 100)
    }

    private fun finishDrag() {
        val side = if (dragLeft + bubbleW() / 2f < width / 2f) SnapSide.LEFT else SnapSide.RIGHT
        val vertical = verticalFromTop(dragTop)
        val from = dragLeft
        val to = restLeft(side)
        snapping = true
        snapAnim?.cancel()
        snapAnim = ValueAnimator.ofFloat(from, to).apply {
            duration = 160
            interpolator = DecelerateInterpolator()
            addUpdateListener { dragLeft = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    snapping = false
                    listener?.onPositionChanged(side, vertical)
                    invalidate()
                }
            })
            start()
        }
    }

    private fun animatePress(target: Float) {
        scaleAnim?.cancel()
        scaleAnim = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = 90
            addUpdateListener { pressScale = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private companion object {
        const val STEALTH_GHOST_OPACITY = 22
    }

    override fun onDetachedFromWindow() {
        snapAnim?.cancel()
        scaleAnim?.cancel()
        super.onDetachedFromWindow()
    }
}
