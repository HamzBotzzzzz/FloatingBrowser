package com.ilham.floatingbrowser

import android.content.res.Resources
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager

/**
 * Area layar yang aman untuk menempatkan overlay, dalam koordinat layar:
 * di luar status bar, navigation bar, dan display cutout.
 * Selalu dihitung ulang agar mengikuti rotasi layar.
 */
@Suppress("DEPRECATION")
fun usableBounds(windowManager: WindowManager, resources: Resources): Rect {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val metrics = windowManager.maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        return Rect(
            bounds.left + insets.left,
            bounds.top + insets.top,
            bounds.right - insets.right,
            bounds.bottom - insets.bottom
        )
    }

    val size = Point()
    windowManager.defaultDisplay.getRealSize(size)
    return Rect(
        0,
        systemDimen(resources, "status_bar_height"),
        size.x,
        size.y - systemDimen(resources, "navigation_bar_height")
    )
}

private fun systemDimen(resources: Resources, name: String): Int {
    val id = resources.getIdentifier(name, "dimen", "android")
    return if (id > 0) resources.getDimensionPixelSize(id) else 0
}

/** Ukuran layar fisik penuh (px), termasuk area status/navigation bar. Dipakai untuk capture. */
@Suppress("DEPRECATION")
fun realScreenSize(windowManager: WindowManager): Point {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val b = windowManager.maximumWindowMetrics.bounds
        return Point(b.width(), b.height())
    }
    val size = Point()
    windowManager.defaultDisplay.getRealSize(size)
    return size
}
