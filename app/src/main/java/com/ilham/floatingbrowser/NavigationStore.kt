package com.ilham.floatingbrowser

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stage 14: penyimpanan hasil deteksi navigasi TERAKHIR (hanya di memori) untuk tahap UI Interaction
 * berikutnya. Tidak menyimpan ke disk dan tidak menyimpan node Accessibility, hanya model data.
 *
 * Setiap [update] menggantikan hasil lama dan menandai apakah tampilan berubah dari hasil sebelumnya.
 * Hasil lama TIDAK boleh dipakai bila sudah basi: gunakan [fresh] / [isStale] dan deteksi ulang.
 * Aman dipanggil dari thread mana pun.
 */
class NavigationStore {
    fun interface Listener { fun onNavigationResult(result: NavigationDetectionResult) }

    @Volatile private var latestResult: NavigationDetectionResult? = null
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun latest(): NavigationDetectionResult? = latestResult

    /** Hasil terakhir bila umurnya tidak lebih dari [maxAgeMs]; selain itu null (basi). */
    fun fresh(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): NavigationDetectionResult? =
        latestResult?.takeIf { nowMs - it.timestamp in 0..maxAgeMs }

    fun isStale(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean = fresh(nowMs, maxAgeMs) == null

    @Synchronized
    fun update(result: NavigationDetectionResult): NavigationDetectionResult {
        val prev = latestResult
        val changed = prev != null && prev.screenFingerprint.isNotEmpty() && result.screenFingerprint.isNotEmpty() &&
            prev.screenFingerprint != result.screenFingerprint
        val stored = if (changed == result.changedFromPrevious) result else result.copy(changedFromPrevious = changed)
        latestResult = stored
        for (l in listeners) l.onNavigationResult(stored)
        return stored
    }

    fun clear() { latestResult = null }

    fun addListener(l: Listener) { listeners.addIfAbsent(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 30_000L
    }
}
