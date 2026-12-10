package com.ilham.floatingbrowser

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Stage 10.1 — Bubble Studio. Semua kontrol mengubah [BubbleConfig], menyimpannya lokal lewat
 * [BubbleConfigStore], dan langsung tampil di Live Preview. Renderer bubble aktif ada di Stage 10.2.
 */
class BubbleStudioActivity : Activity(), BubblePreviewView.Listener {

    private lateinit var store: BubbleConfigStore
    private var cfg = BubbleConfig()
    private lateinit var preview: BubblePreviewView
    private lateinit var controls: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var blocked = false
    private var iconBitmap: Bitmap? = null

    private lateinit var iconOptions: List<BubbleIcon>
    private lateinit var iconChips: Chips
    private lateinit var sideChips: Chips
    private lateinit var changeImage: TextView
    private lateinit var verticalBar: SeekBar
    private lateinit var verticalValue: TextView

    private lateinit var stealthSwitch: Switch
    private var syncingStealth = false

    private val saveRunnable = Runnable { store.save(cfg) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AuthSession.isValid) {
            blocked = true
            startActivity(Intent(this, PasswordActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_bubble_studio)
        store = BubbleConfigStore(this)
        cfg = sanitize(store.load())

        preview = BubblePreviewView(this).also { it.listener = this }
        findViewById<FrameLayout>(R.id.preview_holder).addView(
            preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        controls = findViewById(R.id.controls)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_reset).setOnClickListener { resetToDefault() }

        applyOrientationLayout()
        loadIconBitmap()
        buildControls()
        preview.setConfig(cfg)
    }

    override fun onResume() {
        super.onResume()
        // Sesi hangus selagi di background (mis. STOP dari notifikasi): kembali ke MainActivity yang meminta password.
        if (!blocked && !AuthSession.isValid) { finish(); return }
        if (!blocked) syncStealthFromStore()
    }

    override fun onPause() {
        if (!blocked) flushSave()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(saveRunnable)
        worker.shutdown()
        super.onDestroy()
    }

    /** Pilihan yang tidak tersedia (logo hilang, gambar galeri terhapus) dikembalikan ke default. */
    private fun sanitize(c: BubbleConfig): BubbleConfig {
        var out = c
        if (out.icon == BubbleIcon.GALLERY && !store.hasIconImage()) out = out.copy(icon = BubbleIcon.DEFAULT)
        if (out.icon == BubbleIcon.LOGO && Branding.logoRes(this) == 0) out = out.copy(icon = BubbleIcon.DEFAULT)
        return out
    }

    // ---------------------------------------------------------------- Layout

    private fun applyOrientationLayout() {
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return
        val body = findViewById<LinearLayout>(R.id.studio_body)
        body.orientation = LinearLayout.HORIZONTAL
        findViewById<View>(R.id.preview_col).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(paddingLeft, 0, paddingRight, dp(12))
        }
        findViewById<View>(R.id.preview_holder).layoutParams =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        findViewById<ScrollView>(R.id.controls_scroll).layoutParams =
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
    }

    // ---------------------------------------------------------------- Kontrol

    private fun buildControls() {
        // SHAPE
        val shapeCard = section(R.string.studio_sec_shape)
        val shapeChips = Chips(
            listOf(R.string.studio_shape_circle, R.string.studio_shape_square, R.string.studio_shape_rounded,
                R.string.studio_shape_triangle, R.string.studio_shape_diamond, R.string.studio_shape_pill)
                .map { getString(it) }, 3
        ) { index -> update { it.copy(shape = BubbleShape.values()[index]) }; true }
        shapeChips.select(cfg.shape.ordinal)
        shapeCard.addView(shapeChips.root)

        // SIZE
        val sizeCard = section(R.string.studio_sec_size)
        addSlider(sizeCard, null, BubbleConfig.MAX_SIZE_DP - BubbleConfig.MIN_SIZE_DP,
            cfg.sizeDp - BubbleConfig.MIN_SIZE_DP,
            { getString(R.string.studio_value_dp, it + BubbleConfig.MIN_SIZE_DP) }
        ) { p -> update { it.copy(sizeDp = p + BubbleConfig.MIN_SIZE_DP) } }

        // OPACITY
        val opacityCard = section(R.string.studio_sec_opacity)
        addSlider(opacityCard, null, BubbleConfig.MAX_OPACITY - BubbleConfig.MIN_OPACITY,
            cfg.opacityPct - BubbleConfig.MIN_OPACITY,
            { getString(R.string.studio_value_pct, it + BubbleConfig.MIN_OPACITY) }
        ) { p -> update { it.copy(opacityPct = p + BubbleConfig.MIN_OPACITY) } }

        // ICON
        val iconCard = section(R.string.studio_sec_icon)
        val options = ArrayList<BubbleIcon>()
        val labels = ArrayList<String>()
        options.add(BubbleIcon.DEFAULT); labels.add(getString(R.string.studio_icon_default))
        if (Branding.logoRes(this) != 0) { options.add(BubbleIcon.LOGO); labels.add(getString(R.string.studio_icon_logo)) }
        options.add(BubbleIcon.GLOBE); labels.add(getString(R.string.studio_icon_globe))
        options.add(BubbleIcon.SCAN); labels.add(getString(R.string.studio_icon_scan))
        options.add(BubbleIcon.GALLERY); labels.add(getString(R.string.studio_icon_gallery))
        iconOptions = options
        iconChips = Chips(labels, 3) { index ->
            val icon = iconOptions[index]
            if (icon == BubbleIcon.GALLERY && !store.hasIconImage()) {
                pickImage()
                false // dipilih setelah gambar berhasil diimpor
            } else {
                update { it.copy(icon = icon) }
                refreshChangeImage()
                true
            }
        }
        iconChips.select(iconOptions.indexOf(cfg.icon).coerceAtLeast(0))
        iconCard.addView(iconChips.root)
        changeImage = chipButton(getString(R.string.studio_icon_change)) { pickImage() }.also {
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
            iconCard.addView(it)
        }
        refreshChangeImage()

        // APPEARANCE
        val appCard = section(R.string.studio_sec_appearance)
        appCard.addView(label(R.string.studio_color))
        val colorChips = Chips(
            listOf(R.string.studio_color_white, R.string.studio_color_light, R.string.studio_color_gray, R.string.studio_color_dark)
                .map { getString(it) }, 2
        ) { index -> update { it.copy(color = BubbleColor.values()[index]) }; true }
        colorChips.select(cfg.color.ordinal)
        appCard.addView(colorChips.root)

        appCard.addView(label(R.string.studio_border))
        val borderChips = Chips(
            listOf(R.string.studio_border_off, R.string.studio_border_thin, R.string.studio_border_bold)
                .map { getString(it) }, 3
        ) { index -> update { it.copy(border = BubbleBorder.values()[index]) }; true }
        borderChips.select(cfg.border.ordinal)
        appCard.addView(borderChips.root)

        appCard.addView(label(R.string.studio_shadow))
        val shadowChips = Chips(
            listOf(R.string.studio_shadow_off, R.string.studio_shadow_subtle, R.string.studio_shadow_strong)
                .map { getString(it) }, 3
        ) { index -> update { it.copy(shadow = BubbleShadow.values()[index]) }; true }
        shadowChips.select(cfg.shadow.ordinal)
        appCard.addView(shadowChips.root)

        // POSITION
        val posCard = section(R.string.studio_sec_position)
        posCard.addView(label(R.string.studio_snap))
        sideChips = Chips(listOf(getString(R.string.studio_side_left), getString(R.string.studio_side_right)), 2) { index ->
            update { it.copy(snapSide = SnapSide.values()[index]) }; true
        }
        sideChips.select(cfg.snapSide.ordinal)
        posCard.addView(sideChips.root)

        posCard.addView(rememberRow())

        posCard.addView(label(R.string.studio_vertical))
        val (bar, value) = addSlider(posCard, null, 100, cfg.verticalPercent,
            { getString(R.string.studio_value_pct, it) }
        ) { p -> update { it.copy(verticalPercent = p) } }
        verticalBar = bar
        verticalValue = value

        // STEALTH
        val stealthCard = section(R.string.studio_sec_stealth)
        val (stealthRow, sw) = switchRow(R.string.studio_stealth, R.string.studio_stealth_sub, store.isStealth(), 0) { now ->
            setStealth(now)
        }
        stealthSwitch = sw
        stealthCard.addView(stealthRow)
        preview.setStealth(store.isStealth())

        controls.addView(TextView(this).apply {
            text = getString(R.string.studio_saved_note)
            setTextColor(getColor(R.color.s10_muted))
            textSize = 11f
            setPadding(0, dp(18), 0, 0)
        })
    }

    private fun switchRow(titleRes: Int, subRes: Int, checked: Boolean, topMarginDp: Int, onChange: (Boolean) -> Unit): Pair<View, Switch> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(topMarginDp) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = getString(titleRes)
            setTextColor(getColor(R.color.s10_text)); textSize = 14f; setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        texts.addView(TextView(this).apply {
            text = getString(subRes)
            setTextColor(getColor(R.color.s10_muted)); textSize = 12f
        })
        val sw = Switch(this).apply {
            isChecked = checked
            val on = getColor(R.color.s10_line)
            val off = getColor(R.color.s10_muted)
            val checkedState = intArrayOf(android.R.attr.state_checked)
            thumbTintList = ColorStateList(arrayOf(checkedState, intArrayOf()), intArrayOf(on, off))
            trackTintList = ColorStateList(arrayOf(checkedState, intArrayOf()), intArrayOf(0xFF8A8A8E.toInt(), getColor(R.color.s10_stroke)))
            setOnCheckedChangeListener { _, now -> if (!syncingStealth) onChange(now) }
        }
        row.addView(texts)
        row.addView(sw)
        return row to sw
    }

    private fun rememberRow(): View =
        switchRow(R.string.studio_remember, R.string.studio_remember_sub, cfg.rememberPosition, 14) { now ->
            update { it.copy(rememberPosition = now) }
        }.first

    private fun setStealth(on: Boolean) {
        store.setStealth(on)
        preview.setStealth(on)
        if (on) Toast.makeText(this, R.string.studio_stealth_on_toast, Toast.LENGTH_LONG).show()
    }

    /** Stealth bisa diubah dari bubble (tap) selagi Studio di background; samakan tampilan saklar. */
    private fun syncStealthFromStore() {
        if (!::stealthSwitch.isInitialized) return
        val on = store.isStealth()
        syncingStealth = true
        stealthSwitch.isChecked = on
        syncingStealth = false
        preview.setStealth(on)
    }

    // ---------------------------------------------------------------- Helper UI

    private fun section(titleRes: Int): LinearLayout {
        controls.addView(TextView(this, null, 0, R.style.S10Section).apply {
            text = getString(titleRes)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(22); bottomMargin = dp(10) }
        })
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_s10_card)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        controls.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun label(res: Int): TextView = TextView(this).apply {
        text = getString(res)
        setTextColor(getColor(R.color.s10_muted)); textSize = 12f
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(12); bottomMargin = dp(6) }
    }

    private fun chipButton(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.bg_s10_chip)
        setTextColor(resources.getColorStateList(R.color.s10_chip_text, theme))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        setOnClickListener { onClick() }
    }

    private fun addSlider(
        card: LinearLayout, unused: Int?, max: Int, progress: Int,
        format: (Int) -> String, onUserChange: (Int) -> Unit
    ): Pair<SeekBar, TextView> {
        val value = TextView(this).apply {
            text = format(progress)
            setTextColor(getColor(R.color.s10_text)); textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bar = SeekBar(this).apply {
            this.max = max
            this.progress = progress
            val white = ColorStateList.valueOf(getColor(R.color.s10_line))
            progressTintList = white
            thumbTintList = white
            progressBackgroundTintList = ColorStateList.valueOf(getColor(R.color.s10_stroke))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, p: Int, fromUser: Boolean) {
                    value.text = format(p)
                    if (fromUser) onUserChange(p)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) {}
                override fun onStopTrackingTouch(seekBar: SeekBar) {}
            })
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        card.addView(value)
        card.addView(bar)
        return bar to value
    }

    /** Baris chip bergulir rapi (perRow per baris); onSelect mengembalikan true bila pilihan diterima. */
    private inner class Chips(labels: List<String>, perRow: Int, private val onSelect: (Int) -> Boolean) {
        val root = LinearLayout(this@BubbleStudioActivity).apply { orientation = LinearLayout.VERTICAL }
        private val views = ArrayList<TextView>()

        init {
            val textColors = resources.getColorStateList(R.color.s10_chip_text, theme)
            var row: LinearLayout? = null
            labels.forEachIndexed { index, text ->
                if (index % perRow == 0) {
                    row = LinearLayout(this@BubbleStudioActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            .apply { if (index > 0) topMargin = dp(8) }
                    }
                    root.addView(row)
                }
                val chip = TextView(this@BubbleStudioActivity).apply {
                    this.text = text
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_s10_chip)
                    setTextColor(textColors)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                        if (index % perRow != 0) marginStart = dp(8)
                    }
                    setOnClickListener { if (onSelect(index)) select(index) }
                }
                views.add(chip)
                row!!.addView(chip)
            }
            // Lengkapi baris terakhir agar lebar chip sama.
            val remainder = labels.size % perRow
            if (remainder != 0) {
                for (i in 0 until perRow - remainder) {
                    row!!.addView(View(this@BubbleStudioActivity), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) })
                }
            }
        }

        fun select(index: Int) {
            views.forEachIndexed { i, v -> v.isSelected = i == index }
        }
    }

    private fun refreshChangeImage() {
        changeImage.visibility = if (cfg.icon == BubbleIcon.GALLERY) View.VISIBLE else View.GONE
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- Konfigurasi

    private fun update(transform: (BubbleConfig) -> BubbleConfig) {
        cfg = transform(cfg)
        preview.setConfig(cfg)
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, SAVE_DELAY_MS)
    }

    private fun flushSave() {
        handler.removeCallbacks(saveRunnable)
        store.save(cfg)
    }

    private fun resetToDefault() {
        handler.removeCallbacks(saveRunnable)
        cfg = BubbleConfig()
        store.clearLastPosition()
        store.save(cfg)
        recreate()
    }

    // Live Preview -> kontrol
    override fun onDragging(verticalPercent: Int) {
        verticalBar.progress = verticalPercent
        verticalValue.text = getString(R.string.studio_value_pct, verticalPercent)
    }

    override fun onPositionChanged(side: SnapSide, verticalPercent: Int) {
        update { it.copy(snapSide = side, verticalPercent = verticalPercent) }
        sideChips.select(side.ordinal)
        verticalBar.progress = verticalPercent
        verticalValue.text = getString(R.string.studio_value_pct, verticalPercent)
    }

    // ---------------------------------------------------------------- Gambar galeri

    private fun loadIconBitmap() {
        val old = iconBitmap
        iconBitmap = if (store.hasIconImage()) {
            try { BitmapFactory.decodeFile(store.iconImageFile().absolutePath) } catch (_: RuntimeException) { null }
        } else null
        preview.setIconBitmap(iconBitmap)
        if (old != null && old !== iconBitmap) old.recycle()
    }

    private fun pickImage() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),
                REQUEST_PICK
            )
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.studio_pick_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importImage(uri)
    }

    /** Decode kecil (maks. 256px) di thread latar, simpan ke penyimpanan privat aplikasi. */
    private fun importImage(uri: Uri) {
        worker.execute {
            var ok = false
            try {
                val bmp = decodeScaled(uri)
                if (bmp != null) {
                    FileOutputStream(store.iconImageFile()).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bmp.recycle()
                    ok = true
                }
            } catch (e: Exception) {
                ok = false
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (!ok) {
                    Toast.makeText(this, R.string.studio_pick_failed, Toast.LENGTH_LONG).show()
                    return@post
                }
                loadIconBitmap()
                update { it.copy(icon = BubbleIcon.GALLERY, iconImageStamp = System.currentTimeMillis()) }
                iconChips.select(iconOptions.indexOf(BubbleIcon.GALLERY))
                refreshChangeImage()
            }
        }
    }

    private fun decodeScaled(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_ICON_PX * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val longest = maxOf(decoded.width, decoded.height)
        if (longest <= MAX_ICON_PX) return decoded
        val ratio = MAX_ICON_PX.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
            decoded, (decoded.width * ratio).toInt().coerceAtLeast(1), (decoded.height * ratio).toInt().coerceAtLeast(1), true
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private companion object {
        const val REQUEST_PICK = 2101
        const val SAVE_DELAY_MS = 120L
        const val MAX_ICON_PX = 256
    }
}
