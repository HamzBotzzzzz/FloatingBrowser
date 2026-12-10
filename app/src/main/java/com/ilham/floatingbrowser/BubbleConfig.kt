package com.ilham.floatingbrowser

import android.content.Context
import java.io.File

enum class BubbleShape { CIRCLE, SQUARE, ROUNDED_SQUARE, TRIANGLE, DIAMOND, PILL }
enum class BubbleIcon { DEFAULT, LOGO, GLOBE, SCAN, GALLERY }
enum class SnapSide { LEFT, RIGHT }

enum class BubbleColor(val argb: Int, val darkIcon: Boolean) {
    WHITE(0xFFF5F5F5.toInt(), true),
    LIGHT_GRAY(0xFFBDBDC2.toInt(), true),
    GRAY(0xFF7C7C82.toInt(), false),
    DARK_GRAY(0xFF2C2C30.toInt(), false)
}

enum class BubbleBorder(val dp: Float) { OFF(0f), THIN(1.5f), BOLD(3f) }

enum class BubbleShadow(val radiusDp: Float, val dyDp: Float, val alpha: Int) {
    OFF(0f, 0f, 0),
    SUBTLE(6f, 2f, 90),
    STRONG(14f, 6f, 170)
}

/**
 * Konfigurasi tampilan bubble. Disimpan lokal oleh [BubbleConfigStore] dan dibaca oleh
 * Bubble Studio (Stage 10.1). Renderer bubble aktif (Stage 10.2) akan memakai struktur yang sama.
 */
data class BubbleConfig(
    val shape: BubbleShape = BubbleShape.CIRCLE,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val opacityPct: Int = 100,
    val icon: BubbleIcon = BubbleIcon.DEFAULT,
    /** Berubah setiap gambar galeri diganti; dipakai untuk memuat ulang bitmap. */
    val iconImageStamp: Long = 0L,
    val color: BubbleColor = BubbleColor.WHITE,
    val border: BubbleBorder = BubbleBorder.THIN,
    val shadow: BubbleShadow = BubbleShadow.SUBTLE,
    val snapSide: SnapSide = SnapSide.RIGHT,
    val rememberPosition: Boolean = true,
    /** 0 = paling atas, 100 = paling bawah dari area layar yang tersedia. */
    val verticalPercent: Int = DEFAULT_VERTICAL
) {
    fun widthDp(): Float = sizeDp.toFloat()
    fun heightDp(): Float = if (shape == BubbleShape.PILL) sizeDp * PILL_RATIO else sizeDp.toFloat()

    companion object {
        const val LAST_POSITION_KEY_PREFIX = "last_"
        const val MIN_SIZE_DP = 36
        const val MAX_SIZE_DP = 90
        const val DEFAULT_SIZE_DP = 52
        const val MIN_OPACITY = 10
        const val MAX_OPACITY = 100
        const val DEFAULT_VERTICAL = 30
        const val PILL_RATIO = 0.62f
    }
}

/** Penyimpanan lokal (SharedPreferences privat). Nilai tidak valid dikembalikan ke default. */
class BubbleConfigStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): BubbleConfig {
        val d = BubbleConfig()
        return BubbleConfig(
            shape = enumOf(KEY_SHAPE, d.shape),
            sizeDp = prefs.getInt(KEY_SIZE, d.sizeDp).coerceIn(BubbleConfig.MIN_SIZE_DP, BubbleConfig.MAX_SIZE_DP),
            opacityPct = prefs.getInt(KEY_OPACITY, d.opacityPct).coerceIn(BubbleConfig.MIN_OPACITY, BubbleConfig.MAX_OPACITY),
            icon = enumOf(KEY_ICON, d.icon),
            iconImageStamp = prefs.getLong(KEY_STAMP, 0L),
            color = enumOf(KEY_COLOR, d.color),
            border = enumOf(KEY_BORDER, d.border),
            shadow = enumOf(KEY_SHADOW, d.shadow),
            snapSide = enumOf(KEY_SIDE, d.snapSide),
            rememberPosition = prefs.getBoolean(KEY_REMEMBER, d.rememberPosition),
            verticalPercent = prefs.getInt(KEY_VERTICAL, d.verticalPercent).coerceIn(0, 100)
        )
    }

    fun save(c: BubbleConfig) {
        prefs.edit()
            .putString(KEY_SHAPE, c.shape.name)
            .putInt(KEY_SIZE, c.sizeDp)
            .putInt(KEY_OPACITY, c.opacityPct)
            .putString(KEY_ICON, c.icon.name)
            .putLong(KEY_STAMP, c.iconImageStamp)
            .putString(KEY_COLOR, c.color.name)
            .putString(KEY_BORDER, c.border.name)
            .putString(KEY_SHADOW, c.shadow.name)
            .putString(KEY_SIDE, c.snapSide.name)
            .putBoolean(KEY_REMEMBER, c.rememberPosition)
            .putInt(KEY_VERTICAL, c.verticalPercent)
            .apply()
    }

    /** Posisi terakhir yang dipilih pengguna dengan drag (dipakai bila "Ingat posisi terakhir" aktif). */
    fun saveLastPosition(dockRight: Boolean, yRatio: Float) {
        prefs.edit().putBoolean(KEY_LAST_RIGHT, dockRight).putFloat(KEY_LAST_Y, yRatio).apply()
    }

    /** Pair(dockRight, yRatio 0..1) atau null bila belum pernah disimpan. */
    fun loadLastPosition(): Pair<Boolean, Float>? {
        if (!prefs.contains(KEY_LAST_Y)) return null
        return Pair(prefs.getBoolean(KEY_LAST_RIGHT, true), prefs.getFloat(KEY_LAST_Y, 0.3f).coerceIn(0f, 1f))
    }

    fun clearLastPosition() {
        prefs.edit().remove(KEY_LAST_RIGHT).remove(KEY_LAST_Y).apply()
    }

    /** Listener dipanggil di main thread. Perubahan kunci "last_*" (posisi) tidak perlu dirender ulang. */
    fun registerChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unregisterChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    /**
     * Stealth Mode disimpan terpisah dari [BubbleConfig] agar tidak tertimpa simpanan Bubble Studio
     * (bubble bisa keluar dari stealth lewat tap saat Studio masih terbuka dengan data lama).
     */
    fun isStealth(): Boolean = prefs.getBoolean(KEY_STEALTH, false)

    fun setStealth(on: Boolean) {
        prefs.edit().putBoolean(KEY_STEALTH, on).apply()
    }

    fun iconImageFile(): File = File(appContext.filesDir, ICON_FILE)

    fun hasIconImage(): Boolean = iconImageFile().let { it.isFile && it.length() > 0L }

    private inline fun <reified E : Enum<E>> enumOf(key: String, fallback: E): E {
        val name = prefs.getString(key, null) ?: return fallback
        return try { enumValueOf<E>(name) } catch (_: IllegalArgumentException) { fallback }
    }

    private companion object {
        const val PREFS_NAME = "bubble_config"
        const val ICON_FILE = "bubble_icon.png"
        const val KEY_SHAPE = "shape"
        const val KEY_SIZE = "size_dp"
        const val KEY_OPACITY = "opacity_pct"
        const val KEY_ICON = "icon"
        const val KEY_STAMP = "icon_stamp"
        const val KEY_COLOR = "color"
        const val KEY_BORDER = "border"
        const val KEY_SHADOW = "shadow"
        const val KEY_SIDE = "snap_side"
        const val KEY_REMEMBER = "remember_position"
        const val KEY_VERTICAL = "vertical_percent"
        const val KEY_STEALTH = "stealth_mode"
        const val KEY_LAST_RIGHT = "last_dock_right"
        const val KEY_LAST_Y = "last_y_ratio"
    }
}
