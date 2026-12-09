package com.ilham.floatingbrowser

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.content.Context.INPUT_METHOD_SERVICE
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Editable OCR review surface. It is owned by FloatingService and never creates a WebView. */
class OcrPreviewWindow(
    context: Context,
    initialText: String,
    private val onCancel: () -> Unit,
    private val onScanAgain: () -> Unit,
    private val onContinue: (String) -> Unit
) : LinearLayout(context) {
    private val editor: EditText

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(22), dp(24), dp(22), dp(24))
        setBackgroundColor(0xCC000000.toInt())
        isFocusable = true
        isFocusableInTouchMode = true

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(18))
            background = rounded(0xFF171B22.toInt(), dp(20).toFloat(), 0xFF303945.toInt())
        }
        addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(12); bottomMargin = dp(12)
        })

        val brand = TextView(context).apply {
            text = "FLOATING BROWSER  /  MADE BY ILHAM"
            textSize = 10f; letterSpacing = .12f; setTextColor(0xFF61D9E8.toInt())
        }
        card.addView(brand)
        val title = TextView(context).apply {
            text = "SCAN RESULT"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); setPadding(0, dp(9), 0, dp(5))
        }
        card.addView(title)
        val hint = TextView(context).apply {
            text = "Periksa dan koreksi teks sebelum dikirim ke Google AI Mode."
            textSize = 12f; setTextColor(0xFFADB7C5.toInt())
        }
        card.addView(hint)

        editor = EditText(context).apply {
            setText(initialText)
            setTextColor(0xFFF1F4F8.toInt())
            setHintTextColor(0xFF8793A2.toInt())
            setHint("Teks hasil OCR...")
            textSize = 15f
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(13), dp(13), dp(13), dp(13))
            minLines = 8
            background = rounded(0xFF0F1319.toInt(), dp(12).toFloat(), 0xFF35414F.toInt())
            setSingleLine(false)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(editor, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(16) })

        val cancel = makeButton("CANCEL", false).apply { setOnClickListener { hideKeyboard(); onCancel() } }
        val scan = makeButton("SCAN AGAIN", false).apply { setOnClickListener { hideKeyboard(); onScanAgain() } }
        val next = makeButton("CONTINUE TO AI", true).apply {
            setOnClickListener {
                val text = editor.text?.toString().orEmpty().trim()
                if (text.isNotEmpty()) { hideKeyboard(); onContinue(text) }
                else editor.error = "Teks tidak boleh kosong"
            }
        }
        val actions = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actions.addView(cancel, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
        actions.addView(scan, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
        actions.addView(next, LinearLayout.LayoutParams(0, dp(46), 1.35f).apply { marginStart = dp(6) })
        card.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
    }

    fun text(): String = editor.text?.toString().orEmpty()

    private fun hideKeyboard() {
        (context.getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(editor.windowToken, 0)
        clearFocus()
    }

    private fun makeButton(label: String, primary: Boolean) = Button(context).apply {
        text = label; textSize = 10f; isAllCaps = false; typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = rounded(if (primary) 0xFF087F91.toInt() else 0xFF252D38.toInt(), dp(10).toFloat(),
            if (primary) 0xFF20B8CA.toInt() else 0xFF3B4654.toInt())
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun rounded(color: Int, radius: Float, stroke: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius; setStroke(dp(1), stroke)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
