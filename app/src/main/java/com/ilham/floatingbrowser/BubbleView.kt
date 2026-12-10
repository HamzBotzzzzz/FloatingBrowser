package com.ilham.floatingbrowser

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bubble melayang yang dirender sendiri sesuai [BubbleConfig] (Stage 10.2).
 *
 * Perilaku lama dipertahankan: drag ke seluruh layar, snap ke tepi kiri/kanan saat dilepas,
 * dan [onTap] bila ditekan tanpa digeser. View ini tidak menambah/menghapus dirinya dari
 * WindowManager; itu tanggung jawab FloatingService.
 *
 * Window sedikit lebih besar dari bubble hanya bila bayangan aktif ([pad]); area sentuh dibatasi
 * ke kotak visual bubble sehingga mengikuti ukuran yang terlihat, dan opacity tidak memengaruhinya.
 */
class BubbleView(
    context: Context,
    private val windowManager: WindowManager,
    private val params: WindowManager.LayoutParams,
    onTap: () -> Unit
) : View(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var snapAnimator: ValueAnimator? = null

    private val store = BubbleConfigStore(context)
    private val drawer = BubbleDrawer(context)
    private var cfg: BubbleConfig = store.load()
    /** Stealth Mode: bubble tidak digambar, area sentuh tetap aktif; satu tap mengembalikannya. */
    private var stealth = store.isStealth()
    private var stealthTapValid = false
    private var loadedStamp = -1L
    private var iconBitmap: Bitmap? = null
    private var pad = 0
    private var visW = 0
    private var visH = 0
    private var pressScale = 1f

    private var bounds = android.graphics.Rect()
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var dragging = false

    // Sisi dan posisi vertikal (0..1) terakhir yang dipilih pengguna; dipakai setelah rotasi.
    private var dockRight = true
    private var yRatio = DEFAULT_Y_RATIO

    init {
        contentDescription = context.getString(R.string.bubble_description)
        setOnClickListener { onTap() }
        reloadIconIfNeeded()
        computeGeometry()
        // Posisi awal: terakhir (bila "Ingat posisi terakhir" aktif dan ada) atau dari konfigurasi.
        val last = if (cfg.rememberPosition) store.loadLastPosition() else null
        dockRight = last?.first ?: (cfg.snapSide == SnapSide.RIGHT)
        yRatio = last?.second ?: (cfg.verticalPercent / 100f)
        placeAtDock()
    }

    /** Kotak visual bubble dalam koordinat layar (tanpa ruang bayangan). Dipakai untuk menempatkan menu. */
    fun visualBounds(): android.graphics.Rect =
        android.graphics.Rect(params.x + pad, params.y + pad, params.x + pad + visW, params.y + pad + visH)

    /** Terapkan konfigurasi baru ke bubble yang sedang aktif (tanpa restart service). */
    fun applyConfig(newConfig: BubbleConfig) {
        val old = cfg
        cfg = newConfig
        stealth = store.isStealth()
        reloadIconIfNeeded()
        computeGeometry()
        if (old.snapSide != newConfig.snapSide || old.verticalPercent != newConfig.verticalPercent) {
            // Pengguna mengubah posisi dari Bubble Studio: bubble pindah ke posisi tersebut.
            dockRight = newConfig.snapSide == SnapSide.RIGHT
            yRatio = newConfig.verticalPercent / 100f
            store.saveLastPosition(dockRight, yRatio)
        }
        restorePosition()
        invalidate()
    }

    // ---------------------------------------------------------------- Render

    private fun reloadIconIfNeeded() {
        if (cfg.icon != BubbleIcon.GALLERY) return
        if (iconBitmap != null && loadedStamp == cfg.iconImageStamp) return
        val old = iconBitmap
        iconBitmap = try {
            if (store.hasIconImage()) BitmapFactory.decodeFile(store.iconImageFile().absolutePath) else null
        } catch (_: RuntimeException) { null }
        loadedStamp = cfg.iconImageStamp
        drawer.iconBitmap = iconBitmap
        if (old != null && old !== iconBitmap) old.recycle()
    }

    private fun computeGeometry() {
        // Saat stealth, ruang bayangan tidak diperlukan: window sama persis dengan area sentuh bubble.
        pad = if (stealth) 0 else drawer.windowPadPx(cfg)
        visW = drawer.widthPx(cfg).roundToInt().coerceAtLeast(1)
        visH = drawer.heightPx(cfg).roundToInt().coerceAtLeast(1)
        params.width = visW + 2 * pad
        params.height = visH + 2 * pad
        // setShadowLayer hanya tergambar benar di layer software; tanpa bayangan tetap hardware (lebih ringan).
        val wantLayer = if (cfg.shadow.alpha > 0 && !stealth) LAYER_TYPE_SOFTWARE else LAYER_TYPE_NONE
        if (layerType != wantLayer) setLayerType(wantLayer, null)
    }

    override fun onDraw(canvas: Canvas) {
        if (stealth) return // transparan sepenuhnya; window dan area sentuh tetap ada
        drawer.draw(canvas, pad.toFloat(), pad.toFloat(), cfg, pressScale)
    }

    override fun onDetachedFromWindow() {
        snapAnimator?.cancel()
        snapAnimator = null
        super.onDetachedFromWindow()
    }

    // ---------------------------------------------------------------- Sentuhan

    private fun insideVisual(x: Float, y: Float): Boolean =
        x >= pad && x <= pad + visW && y >= pad && y <= pad + visH

    /**
     * Stealth: hanya satu tap (tanpa bergeser) pada kotak bubble yang bereaksi, yaitu keluar dari stealth.
     * Tidak ada drag, sehingga posisi bubble tidak berubah selama stealth.
     */
    private fun handleStealthTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!insideVisual(event.x, event.y)) return false
                stealthTapValid = true
                downRawX = event.rawX
                downRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop) stealthTapValid = false
                return true
            }
            MotionEvent.ACTION_UP -> {
                val valid = stealthTapValid && insideVisual(event.x, event.y)
                stealthTapValid = false
                if (valid) exitStealth()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                stealthTapValid = false
                return true
            }
        }
        return false
    }

    private fun exitStealth() {
        stealth = false
        store.setStealth(false)
        computeGeometry()
        restorePosition() // posisi visual tetap sama; hanya padding bayangan yang kembali
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stealth) return handleStealthTouch(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Hanya kotak visual bubble yang responsif; ruang bayangan transparan diabaikan.
                if (!insideVisual(event.x, event.y)) return false
                snapAnimator?.cancel()
                bounds = usableBounds(windowManager, resources)
                downRawX = event.rawX
                downRawY = event.rawY
                downX = params.x
                downY = params.y
                dragging = false
                setPressed(true)
                pressScale = PRESS_SCALE
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                }
                if (dragging) {
                    params.x = (downX + dx).roundToInt().coerceIn(minX(bounds), maxX(bounds))
                    params.y = (downY + dy).roundToInt().coerceIn(minY(bounds), maxY(bounds))
                    applyLayout()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val moved = dragging
                if (!dragging) performClick()
                dragging = false
                endPress()
                snapToEdge()
                if (moved) store.saveLastPosition(dockRight, yRatio)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val moved = dragging
                dragging = false
                endPress()
                snapToEdge()
                if (moved) store.saveLastPosition(dockRight, yRatio)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun endPress() {
        setPressed(false)
        pressScale = 1f
        invalidate()
    }

    // ---------------------------------------------------------------- Posisi
    // Posisi window = posisi visual - pad. Bubble visual menempel tepat di tepi area layar.

    private fun minX(a: android.graphics.Rect) = a.left - pad
    private fun maxX(a: android.graphics.Rect) = maxOf(minX(a), a.right - visW - pad)
    private fun minY(a: android.graphics.Rect) = a.top - pad
    private fun maxY(a: android.graphics.Rect) = maxOf(minY(a), a.bottom - visH - pad)

    /** Tempelkan bubble ke tepi kiri/kanan terdekat dan pastikan posisinya di dalam layar. */
    fun snapToEdge(animate: Boolean = true) {
        val area = usableBounds(windowManager, resources)
        val loX = minX(area)
        val hiX = maxX(area)
        val loY = minY(area)
        val hiY = maxY(area)

        params.y = params.y.coerceIn(loY, hiY)
        val centerX = params.x + pad + visW / 2
        val targetX = if (centerX < (area.left + area.right) / 2) loX else hiX

        // Ingat pilihan pengguna untuk dipulihkan setelah perubahan orientasi.
        dockRight = targetX != loX
        val span = hiY - loY
        yRatio = if (span > 0) (params.y - loY) / span.toFloat() else 0f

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
     * dipilih, memakai batas layar saat ini. Dipakai setelah rotasi, window ditutup, atau konfigurasi berubah.
     */
    fun restorePosition() {
        snapAnimator?.cancel()
        placeAtDock()
        applyLayout()
    }

    private fun placeAtDock() {
        val area = usableBounds(windowManager, resources)
        params.x = if (dockRight) maxX(area) else minX(area)
        params.y = (minY(area) + yRatio * (maxY(area) - minY(area))).roundToInt()
            .coerceIn(minY(area), maxY(area))
    }

    private fun applyLayout() {
        if (!isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(this, params)
        } catch (_: IllegalArgumentException) {
            // View sudah dilepas dari WindowManager; abaikan.
        }
    }

    private companion object {
        const val SNAP_DURATION_MS = 200L
        const val DEFAULT_Y_RATIO = 0.3f
        const val PRESS_SCALE = 0.94f
    }
}
