package com.ilham.floatingbrowser

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent

/**
 * Stage 11.1: service Accessibility untuk fallback pembacaan teks layar.
 * Hanya kerangka terdaftar: belum memproses event apa pun.
 */
class AccessibilityReaderService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var connected = false
            private set

        /** Status sebenarnya dari pengaturan sistem (berlaku walau proses baru dimulai). */
        fun isEnabled(context: Context): Boolean {
            if (connected) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            if (Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                return false
            }
            val me = ComponentName(context, AccessibilityReaderService::class.java)
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val c = ComponentName.unflattenFromString(splitter.next())
                if (c == me) return true
            }
            return false
        }
    }
}
