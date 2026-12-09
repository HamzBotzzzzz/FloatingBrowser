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
    private val onConfirm: (RectF) -> Unit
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

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        selection.set(w * .18f, h * .28f, w * .82f, h * .68f)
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
            setOnClickListener { onConfirm(RectF(selection)) }
        }
        controls.addView(cancel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (12*density).toInt() })
        controls.addView(confirm, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = (74*density).toInt() })
        addView(controls, bar)
        isClickable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; start.set(selection)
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
            canvas.drawRect(0f,0f,width.toFloat(),height.toFloat(),dim)
            // Clear the selected region so underlying content remains visible.
            val save = canvas.save(); canvas.clipRect(selection); canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR); canvas.restoreToCount(save)
            canvas.drawRect(selection,border)
            val r=7f*density
            canvas.drawCircle(selection.left,selection.top,r,handle); canvas.drawCircle(selection.right,selection.top,r,handle)
            canvas.drawCircle(selection.left,selection.bottom,r,handle); canvas.drawCircle(selection.right,selection.bottom,r,handle)
        }
    }
}
