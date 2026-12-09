package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class ModeMenuWindow(context: Context, onBrowser: () -> Unit, onPointer: () -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        setPadding(18, 14, 18, 14)
        setBackgroundColor(0xF2222730.toInt())
        elevation = 18f
        fun option(icon: String, title: String, desc: String, action: () -> Unit) {
            val item = LinearLayout(context).apply { orientation = VERTICAL; setPadding(16, 12, 16, 12); isClickable = true; setBackgroundColor(0xFF303743.toInt()); setOnClickListener { action() } }
            item.addView(TextView(context).apply { text = "$icon   $title"; textSize = 16f; setTextColor(Color.WHITE); setTypeface(null, 1) })
            item.addView(TextView(context).apply { text = desc; textSize = 12f; setTextColor(0xFFB9C2CE.toInt()); setPadding(31, 4, 0, 0) })
            addView(item, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = 8 })
        }
        option("🌐", "Browser Mode", "Open Google.com in floating browser", onBrowser)
        option("⌖", "Pointer Mode", "Select an area on your screen", onPointer)
    }
    companion object {
        fun params(): WindowManager.LayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 110 }
    }
}
