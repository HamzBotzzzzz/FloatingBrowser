package com.ilham.floatingbrowser

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Stage 11 (fallback engine): membaca teks dari pohon AccessibilityNodeInfo yang berada di dalam
 * [region] (koordinat layar fisik).
 *
 * Aturan:
 *  - Hanya node yang terlihat ([AccessibilityNodeInfo.isVisibleToUser]); subtree node tak terlihat dilewati.
 *  - Seluruh subtree milik paket Floating Browser sendiri dilewati (overlay, kontrol selection).
 *  - Field password tidak dibaca. Teks petunjuk (hint) tidak dibaca.
 *  - Teks = text; bila kosong, contentDescription.
 *  - Duplikat induk/anak dibuang: induk yang hanya mengulang teks anak-anaknya (atau sebaliknya) tidak ikut.
 *  - Urutan baca: atas ke bawah, lalu kiri ke kanan; item yang segaris digabung dalam satu baris.
 *
 * Batas keamanan traversal: kedalaman, jumlah node, dan waktu. Tidak ada node yang disimpan setelah
 * pemanggilan selesai (hanya String dan Rect). Pemanggil tetap bertanggung jawab me-recycle root.
 * Satu instance dipakai untuk satu pembacaan, dari satu thread.
 */
class AccessibilityTextExtractor(
    private val ownPackage: String,
    private val region: Rect,
    /** Task 2: bila non-null, hanya node milik paket ini yang dibaca (node paket lain dilewati). Default null = perilaku lama. */
    private val requiredPackage: String? = null
) {
    private class Item(val text: String, val norm: String, val bounds: Rect, val inRegion: Boolean)

    private val collected = ArrayList<Item>()
    private var visited = 0
    private val deadline = SystemClock.uptimeMillis() + TIME_BUDGET_MS

    /** Task 1 (validasi): jumlah node yang dikunjungi dan jumlah node bertext di dalam region. Hanya angka. */
    val visitedNodeCount: Int get() = visited
    val textNodeCountInRegion: Int get() = collected.count { it.inRegion }

    /** Telusuri satu root window dan kumpulkan teks yang terlihat. */
    fun addRoot(root: AccessibilityNodeInfo) {
        collected.addAll(walk(root, 0))
    }

    /** Teks akhir yang berada di dalam region, atau string kosong bila tidak ada. */
    fun result(): String {
        val inside = collected.filter { it.inRegion }

        // Duplikat persis (teks dan posisi sama), mis. node ganda pada WebView.
        val seen = HashSet<String>()
        val unique = inside.filter { seen.add(it.norm + "|" + it.bounds.flattenToString()) }

        // Urutan baca. sortedWith stabil, jadi urutan pohon dipertahankan untuk posisi yang sama.
        val sorted = unique.sortedWith(compareBy<Item>({ it.bounds.top }, { it.bounds.left }))
        val rows = ArrayList<ArrayList<Item>>()
        for (item in sorted) {
            val row = rows.lastOrNull()
            if (row != null && sameRow(row[0].bounds, item.bounds)) row.add(item) else rows.add(arrayListOf(item))
        }

        val out = StringBuilder()
        for (row in rows) {
            row.sortBy { it.bounds.left }
            if (out.isNotEmpty()) out.append('\n')
            out.append(row.joinToString(" ") { it.text })
            if (out.length >= MAX_CHARS) break
        }
        return if (out.length > MAX_CHARS) out.substring(0, MAX_CHARS).trim() else out.toString().trim()
    }

    private fun walk(node: AccessibilityNodeInfo, depth: Int): List<Item> {
        if (depth > MAX_DEPTH || visited >= MAX_NODES || SystemClock.uptimeMillis() > deadline) return emptyList()
        visited++
        if (node.packageName?.toString() == ownPackage) return emptyList()
        if (requiredPackage != null && node.packageName?.toString() != requiredPackage) return emptyList()
        if (!node.isVisibleToUser) return emptyList()

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        val childItems = ArrayList<Item>()
        val count = node.childCount
        for (i in 0 until count) {
            val child: AccessibilityNodeInfo? = try { node.getChild(i) } catch (e: RuntimeException) { null }
            if (child == null) continue
            try {
                childItems.addAll(walk(child, depth + 1))
            } finally {
                recycleNode(child)
            }
        }

        val own = ownText(node) ?: return childItems
        val norm = TextQuality.normalize(own)
        if (norm.isEmpty()) return childItems

        // Induk yang hanya merangkum teks anak (atau anak yang memuat teks induk): simpan yang lebih rinci.
        if (childItems.isNotEmpty()) {
            val parentSummarizesChildren = childItems.all { norm.contains(it.norm) }
            val childContainsParent = childItems.any { it.norm.contains(norm) }
            if (parentSummarizesChildren || childContainsParent) return childItems
        }

        val result = ArrayList<Item>(childItems.size + 1)
        result.add(Item(own.trim(), norm, bounds, matchesRegion(bounds)))
        result.addAll(childItems)
        return result
    }

    private fun ownText(node: AccessibilityNodeInfo): String? {
        if (node.isPassword) return null
        val text = if (node.isShowingHintText) null else node.text?.toString()
        val chosen = if (!text.isNullOrBlank()) text else node.contentDescription?.toString()
        return if (chosen.isNullOrBlank()) null else chosen
    }

    /** Pusat node di dalam region, atau minimal [MIN_OVERLAP_PERCENT]% luas node beririsan dengan region. */
    private fun matchesRegion(b: Rect): Boolean {
        if (b.isEmpty) return false
        if (region.contains(b.centerX(), b.centerY())) return true
        val inter = Rect()
        if (!inter.setIntersect(b, region)) return false
        val area = b.width().toLong() * b.height().toLong()
        val overlap = inter.width().toLong() * inter.height().toLong()
        return area > 0 && overlap * 100 >= area * MIN_OVERLAP_PERCENT
    }

    private fun sameRow(a: Rect, b: Rect): Boolean {
        val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        return overlap > 0 && overlap * 2 >= minOf(a.height(), b.height())
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        try { node.recycle() } catch (_: RuntimeException) { }
    }

    private companion object {
        const val MAX_DEPTH = 80
        const val MAX_NODES = 6000
        const val TIME_BUDGET_MS = 2500L
        const val MAX_CHARS = 8000
        const val MIN_OVERLAP_PERCENT = 30
    }
}
