package com.ilham.floatingbrowser

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Stage 16: pembantu label/status node untuk pembacaan layar UI Interaction. Aturan sama dengan walker Stage 11/14:
 * hanya node terlihat, subtree paket sendiri dan field password dilewati, batas kedalaman/jumlah node/waktu,
 * tidak ada node yang disimpan di model (hanya String, angka, NavBounds).
 */
internal object UiNodeInfo {
    fun isInteractive(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable || node.isCheckable) return true
        val cn = node.className?.toString() ?: return false
        return cn.contains("Button", ignoreCase = true) || cn.contains("RadioButton", ignoreCase = true) || cn.contains("CheckBox", ignoreCase = true)
    }

    fun ownLabel(node: AccessibilityNodeInfo): String? {
        val text = if (node.isShowingHintText) null else node.text?.toString()
        val chosen = if (!text.isNullOrBlank()) text else node.contentDescription?.toString()
        return chosen?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Gabungan teks anak yang terlihat (maks. 3 tingkat) untuk node interaktif yang tidak punya teks sendiri. */
    fun childLabel(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 3) return null
        val parts = ArrayList<String>()
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try {
                if (!child.isVisibleToUser || child.isPassword) continue
                val t = ownLabel(child) ?: childLabel(child, depth + 1)
                if (t != null) parts.add(t)
            } finally { recycle(child) }
        }
        return parts.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    fun labelOf(node: AccessibilityNodeInfo): String? = ownLabel(node) ?: if (isInteractive(node)) childLabel(node, 0) else null

    /** Status checked/selected pada node atau turunannya (maks. 3 tingkat). */
    fun anySelected(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (node.isChecked || node.isSelected) return true
        if (depth >= 3) return false
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try { if (anySelected(child, depth + 1)) return true } finally { recycle(child) }
        }
        return false
    }

    fun anyCheckable(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (node.isCheckable) return true
        if (depth >= 3) return false
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try { if (anyCheckable(child, depth + 1)) return true } finally { recycle(child) }
        }
        return false
    }

    fun boundsOf(node: AccessibilityNodeInfo): NavBounds? {
        val b = Rect()
        node.getBoundsInScreen(b)
        return if (b.isEmpty) null else NavBounds(b.left, b.top, b.right, b.bottom)
    }

    @Suppress("DEPRECATION")
    fun recycle(node: AccessibilityNodeInfo) {
        try { node.recycle() } catch (_: RuntimeException) { }
    }

    const val MAX_DEPTH = 80
    const val MAX_NODES = 6000
    const val TIME_BUDGET_MS = 2500L
    const val MAX_TEXTS = 400
    const val MAX_TEXT_CHARS = 300
}

/** Membaca node interaktif berlabel + semua teks terlihat. HANYA MEMBACA (tanpa performAction). */
class AccessibilityUiWalker(private val ownPackage: String) {

    val nodes = ArrayList<UiNode>()
    val texts = ArrayList<String>()
    /** Stage 17.6: teks non-interaktif + bounds (untuk menghubungkan isi pilihan dengan kontrol jawaban). */
    val textNodes = ArrayList<UiTextNode>()
    private var visited = 0
    private val deadline = SystemClock.uptimeMillis() + UiNodeInfo.TIME_BUDGET_MS

    fun addRoot(root: AccessibilityNodeInfo) { walk(root, 0) }

    private fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > UiNodeInfo.MAX_DEPTH || visited >= UiNodeInfo.MAX_NODES || SystemClock.uptimeMillis() > deadline) return
        visited++
        if (node.packageName?.toString() == ownPackage) return
        if (!node.isVisibleToUser) return
        if (node.isPassword) return

        val interactive = UiNodeInfo.isInteractive(node)
        val label = UiNodeInfo.labelOf(node)
        if (label != null && label.length <= UiNodeInfo.MAX_TEXT_CHARS) {
            if (texts.size < UiNodeInfo.MAX_TEXTS) texts.add(label)
            if (interactive) {
                nodes.add(UiNode(
                    text = label,
                    bounds = UiNodeInfo.boundsOf(node),
                    isClickable = node.isClickable,
                    isEnabled = node.isEnabled,
                    isVisible = true,
                    isCheckable = UiNodeInfo.anyCheckable(node, 0),
                    isSelected = UiNodeInfo.anySelected(node, 0),
                    className = node.className?.toString()
                ))
                return // anak-anak sudah menjadi bagian label node ini
            }
            if (textNodes.size < UiNodeInfo.MAX_TEXTS) textNodes.add(UiTextNode(label, UiNodeInfo.boundsOf(node)))
        }
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try { walk(child, depth + 1) } finally { UiNodeInfo.recycle(child) }
        }
    }
}

/**
 * Menemukan ULANG satu node pada pohon terbaru berdasarkan label + bounds (koordinat lama tidak dipercaya) lalu
 * mengirim SATU ACTION_CLICK. Tidak ada gestur koordinat. Bila lebih dari satu node cocok: tidak diklik.
 */
@Suppress("DEPRECATION")
class AccessibilityUiClicker(private val ownPackage: String, private val target: ClickTarget, private val iouMin: Double = 0.9) {

    private val matches = ArrayList<AccessibilityNodeInfo>()
    private var visited = 0
    private val deadline = SystemClock.uptimeMillis() + UiNodeInfo.TIME_BUDGET_MS
    private val wanted = UiText.norm(target.text)

    fun addRoot(root: AccessibilityNodeInfo) { walk(root, 0) }

    private fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > UiNodeInfo.MAX_DEPTH || visited >= UiNodeInfo.MAX_NODES || SystemClock.uptimeMillis() > deadline) return
        visited++
        if (node.packageName?.toString() == ownPackage) return
        if (!node.isVisibleToUser) return
        if (node.isPassword) return

        val label = UiNodeInfo.labelOf(node)
        if (label != null && UiNodeInfo.isInteractive(node)) {
            val b = UiNodeInfo.boundsOf(node)
            if (b != null && UiText.norm(label) == wanted && b.iou(target.bounds) >= iouMin) {
                matches.add(AccessibilityNodeInfo.obtain(node)) // salinan; didaur ulang di release()
                return
            }
            if (label.length <= UiNodeInfo.MAX_TEXT_CHARS) return // sama dengan walker baca: tidak turun ke anak
        }
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try { walk(child, depth + 1) } finally { UiNodeInfo.recycle(child) }
        }
    }

    /** Kirim klik ke satu-satunya node yang cocok; node tidak ditemukan / ganda / nonaktif / tak dapat diklik -> tidak klik. */
    fun perform(): ClickOutcome {
        try {
            if (matches.isEmpty()) return ClickOutcome.NODE_NOT_FOUND
            if (matches.size > 1) return ClickOutcome.NODE_AMBIGUOUS
            val node = matches[0]
            if (!node.isEnabled) return ClickOutcome.DISABLED
            if (!node.isClickable) return ClickOutcome.NOT_CLICKABLE
            return if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ClickOutcome.CLICKED else ClickOutcome.ACTION_REJECTED
        } finally {
            for (m in matches) UiNodeInfo.recycle(m)
            matches.clear()
        }
    }
}
