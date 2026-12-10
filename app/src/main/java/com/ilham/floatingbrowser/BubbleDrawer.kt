package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Menggambar satu bubble sesuai [BubbleConfig] ke Canvas. Dipakai Live Preview (Stage 10.1);
 * renderer bubble aktif Stage 10.2 dapat memakai kelas ini apa adanya.
 *
 * Bayangan memakai Paint.setShadowLayer, sehingga View pemakainya harus ber-layer SOFTWARE.
 */
class BubbleDrawer(private val context: Context) {

    private val density = context.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val raw = Path()
    private val path = Path()
    private val rect = RectF()
    private val drawables = HashMap<BubbleIcon, Drawable>()

    /** Gambar galeri yang sudah di-decode; null bila belum ada. */
    var iconBitmap: Bitmap? = null

    /** Ruang transparan di sekeliling bubble agar bayangan tidak terpotong window (0 bila tanpa bayangan). */
    fun windowPadPx(c: BubbleConfig): Int =
        if (c.shadow.alpha == 0) 0 else Math.ceil(((c.shadow.radiusDp + c.shadow.dyDp) * density).toDouble()).toInt()

    fun widthPx(c: BubbleConfig): Float = c.widthDp() * density
    fun heightPx(c: BubbleConfig): Float = c.heightDp() * density

    /** Menggambar bubble dengan sudut kiri-atas ([left], [top]). [scale] untuk efek tekan. */
    fun draw(canvas: Canvas, left: Float, top: Float, c: BubbleConfig, scale: Float = 1f) {
        val w = widthPx(c)
        val h = heightPx(c)
        val bw = c.border.dp * density
        val sh = c.shadow
        val pad = (sh.radiusDp + sh.dyDp) * density + 3f * density

        val checkpoint = canvas.save()
        if (scale != 1f) canvas.scale(scale, scale, left + w / 2f, top + h / 2f)
        canvas.saveLayerAlpha(left - pad, top - pad, left + w + pad, top + h + pad, c.opacityPct * 255 / 100)

        rect.set(left + bw / 2f, top + bw / 2f, left + w - bw / 2f, top + h - bw / 2f)
        buildPath(c.shape, rect, minOf(w, h))

        fill.color = c.color.argb
        if (sh.alpha > 0) {
            fill.setShadowLayer(sh.radiusDp * density, 0f, sh.dyDp * density, Color.argb(sh.alpha, 0, 0, 0))
        } else {
            fill.clearShadowLayer()
        }
        canvas.drawPath(path, fill)
        fill.clearShadowLayer()

        val image = iconBitmap
        val useGallery = c.icon == BubbleIcon.GALLERY && image != null && !image.isRecycled
        if (useGallery) drawGallery(canvas, image!!)

        if (bw > 0f) {
            stroke.color = if (c.color.darkIcon) 0xFF0E0E0F.toInt() else 0xFFF5F5F5.toInt()
            stroke.strokeWidth = bw
            canvas.drawPath(path, stroke)
        }
        if (!useGallery) drawIcon(canvas, c, w, h)

        canvas.restoreToCount(checkpoint)
    }

    private fun buildPath(shape: BubbleShape, r: RectF, minSide: Float) {
        raw.reset()
        var soften = 0f
        when (shape) {
            BubbleShape.CIRCLE -> raw.addOval(r, Path.Direction.CW)
            BubbleShape.SQUARE -> raw.addRect(r, Path.Direction.CW)
            BubbleShape.ROUNDED_SQUARE -> raw.addRoundRect(r, minSide * 0.28f, minSide * 0.28f, Path.Direction.CW)
            BubbleShape.PILL -> raw.addRoundRect(r, r.height() / 2f, r.height() / 2f, Path.Direction.CW)
            BubbleShape.TRIANGLE -> {
                raw.moveTo(r.centerX(), r.top)
                raw.lineTo(r.right, r.bottom)
                raw.lineTo(r.left, r.bottom)
                raw.close()
                soften = minSide * 0.1f
            }
            BubbleShape.DIAMOND -> {
                raw.moveTo(r.centerX(), r.top)
                raw.lineTo(r.right, r.centerY())
                raw.lineTo(r.centerX(), r.bottom)
                raw.lineTo(r.left, r.centerY())
                raw.close()
                soften = minSide * 0.08f
            }
        }
        path.reset()
        if (soften > 0f) {
            // Sudut dibulatkan agar sesuai karakter Rounded UI.
            cornerPaint.pathEffect = CornerPathEffect(soften)
            cornerPaint.getFillPath(raw, path)
        } else {
            path.addPath(raw)
        }
    }

    private fun drawGallery(canvas: Canvas, bmp: Bitmap) {
        val save = canvas.save()
        canvas.clipPath(path)
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val s = maxOf(rect.width() / bw, rect.height() / bh)
        val dw = bw * s
        val dh = bh * s
        val dl = rect.centerX() - dw / 2f
        val dt = rect.centerY() - dh / 2f
        canvas.drawBitmap(bmp, null, RectF(dl, dt, dl + dw, dt + dh), bitmapPaint)
        canvas.restoreToCount(save)
    }

    private fun drawIcon(canvas: Canvas, c: BubbleConfig, w: Float, h: Float) {
        var type = c.icon
        if (type == BubbleIcon.GALLERY) type = BubbleIcon.DEFAULT // gambar belum tersedia
        var drawable = drawableFor(type)
        if (drawable == null) {
            type = BubbleIcon.DEFAULT
            drawable = drawableFor(type) ?: return
        }
        val minSide = minOf(w, h)
        var factor = if (type == BubbleIcon.LOGO) 0.68f else 0.5f
        if (c.shape == BubbleShape.TRIANGLE || c.shape == BubbleShape.DIAMOND) factor *= 0.74f
        val box = minSide * factor
        var iw = box
        var ih = box
        if (type == BubbleIcon.LOGO && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
            val ratio = drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight
            if (ratio >= 1f) ih = box / ratio else iw = box * ratio
        }
        val cx = rect.centerX()
        val cy = rect.centerY() + if (c.shape == BubbleShape.TRIANGLE) h * 0.1f else 0f
        drawable.setBounds((cx - iw / 2f).toInt(), (cy - ih / 2f).toInt(), (cx + iw / 2f).toInt(), (cy + ih / 2f).toInt())
        if (type != BubbleIcon.LOGO) {
            drawable.setTint(if (c.color.darkIcon) 0xFF0E0E0F.toInt() else 0xFFF5F5F5.toInt())
        }
        drawable.draw(canvas)
    }

    private fun drawableFor(type: BubbleIcon): Drawable? {
        drawables[type]?.let { return it }
        val res = when (type) {
            BubbleIcon.DEFAULT -> R.drawable.ic_s10_bubble
            BubbleIcon.GLOBE -> R.drawable.ic_globe
            BubbleIcon.SCAN -> R.drawable.ic_s10_scan
            BubbleIcon.LOGO -> Branding.logoRes(context)
            BubbleIcon.GALLERY -> 0
        }
        if (res == 0) return null
        val d = try {
            context.resources.getDrawable(res, context.theme)?.mutate()
        } catch (_: RuntimeException) { null } ?: return null
        drawables[type] = d
        return d
    }
}
