package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/** Full-screen selection surface. Coordinates are physical screen pixels. */
class PointerOverlay(
    context: Context,
    private val onCancel: () -> Unit,
    /** Dipanggil dengan selection dalam koordinat LAYAR fisik (sudah memperhitungkan offset window). */
    private val onConfirm: (RectF) -> Unit,
    /** Selection awal dalam koordinat view (mis. saat dipulihkan setelah izin ditolak). */
    initialSelection: RectF? = null
) : FrameLayout(context) {
    private val selection = RectF()
    private val shade = ShadeView(context)
    private val density = resources.displayMetrics.density
    private var activeHandle = -1
    private var moving = false
    private var downX = 0f
    private var downY = 0f
    private var start = RectF()
    private val hit = 34f * density
    private var userAdjusted = false

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        if (initialSelection != null) { selection.set(initialSelection); userAdjusted = true }
        else selection.set(w * .18f, h * .28f, w * .82f, h * .68f)
        val controls = FrameLayout(context)
        val bar = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            bottomMargin = (38 * density).toInt()
        }
        val cancel = TextView(context).apply {
            text = "✕"; textSize = 19f; setTextColor(-1); gravity = 17
            setBackgroundColor(0xEE252A33.toInt()); setPadding((18*density).toInt(), (10*density).toInt(), (18*density).toInt(), (10*density).toInt())
            setOnClickListener { onCancel() }
        }
        val confirm = TextView(context).apply {
            text = "✓"; textSize = 21f; setTextColor(-1); gravity = 17
            setBackgroundColor(0xFF00AFC6.toInt()); setPadding((19*density).toInt(), (8*density).toInt(), (19*density).toInt(), (8*density).toInt())
            setOnClickListener { onConfirm(selectionOnScreen()) }
        }
        controls.addView(cancel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (12*density).toInt() })
        controls.addView(confirm, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = (74*density).toInt() })
        addView(controls, bar)
        isClickable = true
    }

    /** Selection dalam koordinat view (untuk dipulihkan nanti). */
    fun selectionSnapshot(): RectF = RectF(selection)

    /** Selection dalam koordinat layar fisik: koordinat view + posisi window di layar. */
    private fun selectionOnScreen(): RectF {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return RectF(selection).apply { offset(loc[0].toFloat(), loc[1].toFloat()) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (!userAdjusted) selection.set(w * .18f, h * .28f, w * .82f, h * .68f)
        else { // pertahankan di dalam batas setelah rotasi / perubahan ukuran
            selection.left = selection.left.coerceIn(0f, w - 1f); selection.right = selection.right.coerceIn(selection.left + 1f, w.toFloat())
            selection.top = selection.top.coerceIn(0f, h - 1f); selection.bottom = selection.bottom.coerceIn(selection.top + 1f, h.toFloat())
        }
        shade.invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; start.set(selection); userAdjusted = true
                activeHandle = nearestHandle(event.x, event.y)
                moving = activeHandle == -1 && selection.contains(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX; val dy = event.y - downY
                if (moving) {
                    val width = start.width(); val height = start.height()
                    val left = (start.left + dx).coerceIn(0f, this.width - width)
                    val top = (start.top + dy).coerceIn(0f, this.height - height)
                    selection.set(left, top, left + width, top + height)
                } else if (activeHandle >= 0) {
                    val min = 72f * density
                    when (activeHandle) {
                        0 -> { selection.left = (start.left + dx).coerceIn(0f, start.right-min); selection.top = (start.top + dy).coerceIn(0f, start.bottom-min) }
                        1 -> { selection.right = (start.right + dx).coerceIn(start.left+min, width.toFloat()); selection.top = (start.top + dy).coerceIn(0f, start.bottom-min) }
                        2 -> { selection.left = (start.left + dx).coerceIn(0f, start.right-min); selection.bottom = (start.bottom + dy).coerceIn(start.top+min, height.toFloat()) }
                        3 -> { selection.right = (start.right + dx).coerceIn(start.left+min, width.toFloat()); selection.bottom = (start.bottom + dy).coerceIn(start.top+min, height.toFloat()) }
                    }
                }
                shade.invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { activeHandle = -1; moving = false; return true }
        }
        return true
    }

    private fun nearestHandle(x: Float, y: Float): Int {
        val pts = arrayOf(floatArrayOf(selection.left, selection.top), floatArrayOf(selection.right, selection.top), floatArrayOf(selection.left, selection.bottom), floatArrayOf(selection.right, selection.bottom))
        return pts.indices.firstOrNull { abs(pts[it][0]-x) <= hit && abs(pts[it][1]-y) <= hit } ?: -1
    }

    private inner class ShadeView(ctx: Context) : View(ctx) {
        private val dim = Paint( Paint.ANTI_ALIAS_FLAG).apply { color = 0x77000000 }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF35D9F2.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f*density }
        private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF35D9F2.toInt(); style = Paint.Style.FILL }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Redupkan di sekeliling selection dengan 4 persegi; tidak bergantung pada PorterDuff.CLEAR.
            val w = width.toFloat(); val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, selection.top, dim)
            canvas.drawRect(0f, selection.bottom, w, h, dim)
            canvas.drawRect(0f, selection.top, selection.left, selection.bottom, dim)
            canvas.drawRect(selection.right, selection.top, w, selection.bottom, dim)
            canvas.drawRect(selection,border)
            val r=7f*density
            canvas.drawCircle(selection.left,selection.top,r,handle); canvas.drawCircle(selection.right,selection.top,r,handle)
            canvas.drawCircle(selection.left,selection.bottom,r,handle); canvas.drawCircle(selection.right,selection.bottom,r,handle)
        }
    }
}
