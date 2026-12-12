package com.ilham.floatingbrowser

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Stage 14: penelusur pohon AccessibilityNodeInfo untuk kandidat elemen navigasi. Dipakai oleh
 * [AccessibilityReaderService.readNavigation] (service Stage 11 yang sama; tidak ada service baru).
 *
 * Aturan yang sama dengan [AccessibilityTextExtractor]: hanya node terlihat, subtree paket sendiri dan
 * field password dilewati, batas kedalaman/jumlah node/waktu, tidak ada node yang disimpan (hanya String,
 * angka, dan NavBounds). Tidak ada aksi pada node (tidak ada performAction / klik).
 *
 * Label tombol = text, atau contentDescription, atau gabungan teks anak (mis. Button berisi TextView).
 * Node clickable yang labelnya dikenali sebagai navigasi dicatat satu kali dan anak-anaknya tidak dicatat
 * lagi, sehingga induk/anak tidak menghasilkan duplikat.
 */
class AccessibilityNavigationWalker(private val ownPackage: String) {

    val candidates = ArrayList<NavCandidate>()
    val screenTexts = ArrayList<String>()
    private var visited = 0
    private val deadline = SystemClock.uptimeMillis() + TIME_BUDGET_MS

    fun addRoot(root: AccessibilityNodeInfo) { walk(root, 0) }

    private fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > MAX_DEPTH || visited >= MAX_NODES || SystemClock.uptimeMillis() > deadline) return
        visited++
        if (node.packageName?.toString() == ownPackage) return
        if (!node.isVisibleToUser) return
        if (node.isPassword) return

        val className = node.className?.toString()
        val interactive = node.isClickable || (className?.contains("Button", ignoreCase = true) == true)
        val own = ownLabel(node)

        val label = own ?: if (interactive) childLabel(node, 0) else null
        if (label != null && screenTexts.size < MAX_SCREEN_TEXTS && label.length <= MAX_TEXT_CHARS) screenTexts.add(label)

        if (label != null && NavigationLabels.classify(label) != null) {
            val b = Rect()
            node.getBoundsInScreen(b)
            candidates.add(NavCandidate(
                label = label,
                bounds = if (b.isEmpty) null else NavBounds(b.left, b.top, b.right, b.bottom),
                source = NavigationSource.ACCESSIBILITY,
                className = className,
                isClickable = node.isClickable,
                isEnabled = node.isEnabled,
                enabledKnown = true,
                isVisible = true
            ))
            if (interactive) return // anak-anak sudah menjadi bagian label tombol ini
        }

        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try { walk(child, depth + 1) } finally { recycleNode(child) }
        }
    }

    private fun ownLabel(node: AccessibilityNodeInfo): String? {
        val text = if (node.isShowingHintText) null else node.text?.toString()
        val chosen = if (!text.isNullOrBlank()) text else node.contentDescription?.toString()
        return chosen?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Gabungan teks anak yang terlihat (maks. 3 tingkat) untuk tombol yang tidak punya teks sendiri. */
    private fun childLabel(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 3) return null
        val parts = ArrayList<String>()
        for (i in 0 until node.childCount) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try {
                if (!child.isVisibleToUser || child.isPassword) continue
                val t = ownLabel(child) ?: childLabel(child, depth + 1)
                if (t != null) parts.add(t)
            } finally { recycleNode(child) }
        }
        return parts.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        try { node.recycle() } catch (_: RuntimeException) { }
    }

    private companion object {
        const val MAX_DEPTH = 80
        const val MAX_NODES = 6000
        const val TIME_BUDGET_MS = 2500L
        const val MAX_SCREEN_TEXTS = 300
        const val MAX_TEXT_CHARS = 80
    }
}
