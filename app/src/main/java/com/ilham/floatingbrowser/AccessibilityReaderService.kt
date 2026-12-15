package com.ilham.floatingbrowser

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Stage 11 (fallback engine): AccessibilityService yang hanya membaca pohon UI SAAT DIMINTA.
 *
 * Tidak ada pengumpulan terus-menerus: [onAccessibilityEvent] sengaja kosong dan tidak ada data yang
 * disimpan atau dikirim. Pembacaan hanya terjadi lewat [readRegion], yang dipanggil
 * HybridExtractionController setelah pengguna menekan ✓ di Pointer Mode dan mesin utama (OCR) tidak cukup.
 *
 * Service ini TIDAK memakai API screenshot Aksesibilitas (canTakeScreenshot tidak dideklarasikan) dan
 * tidak mencoba menembus FLAG_SECURE; ia hanya membaca apa yang disediakan aplikasi target lewat
 * AccessibilityNodeInfo.
 */
class AccessibilityReaderService : AccessibilityService() {

    // Task 2: pembaca otomatis khusus allow-list; dibuat saat service terhubung, dihentikan saat unbind/destroy.
    private var autoReader: A11yAutoReader? = null

    sealed class ReadResult {
        /** Ada teks di dalam region. */
        class Text(val text: String) : ReadResult()
        /** Jendela terbaca, tetapi tidak ada teks di region (aplikasi tidak mengeksposnya). */
        object Empty : ReadResult()
        /** Tidak ada jendela aplikasi yang dapat dibaca. */
        object Unavailable : ReadResult()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Konfigurasi (termasuk canRetrieveWindowContent) berasal dari res/xml/s11_accessibility_config.xml.
        // canRetrieveWindowContent TIDAK bisa di-set lewat kode (properti read-only), jadi jangan buat
        // AccessibilityServiceInfo baru di sini: itu juga akan menimpa konfigurasi XML.
        instance = this
        A11yCoordinator.onServiceConnected(packageName)
        autoReader?.shutdown()
        autoReader = A11yAutoReader(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Task 2: gerbang allow-list PALING AWAL. Event paket di luar allow-list dibuang di sini: tidak ke koordinator,
        // tidak ke filter, tidak ke auto-read, tidak ada Toast. Event tidak pernah membaca node; ia hanya menjadwalkan
        // (dengan debounce) pembacaan khusus paket allow-list lewat A11yAutoReader.
        if (event == null) return
        if (!A11yAllowList.isAllowed(event.packageName)) return
        val kind = A11yCoordinator.onEvent(event.eventType, event.packageName, event.className) ?: return
        if (kind == A11yEventKind.WINDOW_STATE_CHANGED || kind == A11yEventKind.WINDOW_CONTENT_CHANGED) {
            autoReader?.onTrigger(event.packageName.toString())
        }
    }

    override fun onInterrupt() {
        // Tidak ada umpan balik yang berjalan.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        autoReader?.shutdown(); autoReader = null
        if (instance === this) { instance = null; A11yCoordinator.onServiceDisconnected() }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        autoReader?.shutdown(); autoReader = null
        if (instance === this) { instance = null; A11yCoordinator.onServiceDisconnected() }
        super.onDestroy()
    }

    /**
     * Baca teks di [region] (koordinat layar fisik). Dipanggil dari background thread.
     * Jendela aplikasi (TYPE_APPLICATION) dibaca dari yang paling atas; jendela milik Floating Browser
     * dilewati. Jendela di bawah tidak dibaca bila jendela di atasnya sudah memuat seluruh region
     * (mis. dialog), supaya teks yang tertutup tidak ikut.
     */
    fun readRegion(region: Rect): ReadResult = readRegionValidated(region).first

    /**
     * Task 1: sama dengan [readRegion] (logika pembacaan tidak berubah) ditambah metadata validasi node tree
     * (root tersedia, jumlah node, jumlah node bertext, durasi). Tidak mengarang teks bila node tidak tersedia.
     */
    fun readRegionValidated(region: Rect): Pair<ReadResult, NodeTreeValidation> {
        val startedAt = SystemClock.uptimeMillis()
        val extractor = AccessibilityTextExtractor(packageName, region)
        var rootsRead = 0

        val windowList: List<AccessibilityWindowInfo> = try { windows } catch (e: RuntimeException) { emptyList() }
        try {
            val candidates = windowList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
            var covered = false
            for (window in candidates) {
                if (covered) break
                val windowBounds = Rect()
                window.getBoundsInScreen(windowBounds)
                if (!Rect.intersects(windowBounds, region)) continue
                val root: AccessibilityNodeInfo = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    extractor.addRoot(root)
                    rootsRead++
                    if (windowBounds.contains(region)) covered = true
                } finally {
                    recycleNode(root)
                }
            }
        } finally {
            for (w in windowList) recycleWindow(w)
        }

        // Cadangan bila daftar jendela tidak tersedia pada perangkat ini.
        if (rootsRead == 0) {
            val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: RuntimeException) { null }
            if (root != null) {
                try {
                    if (root.packageName?.toString() != packageName) {
                        extractor.addRoot(root)
                        rootsRead++
                    }
                } finally {
                    recycleNode(root)
                }
            }
        }

        val elapsed = SystemClock.uptimeMillis() - startedAt
        if (rootsRead == 0) {
            return ReadResult.Unavailable to NodeTreeValidation.failed(elapsed, false, "no_root")
        }
        val text = extractor.result()
        val nodes = extractor.visitedNodeCount
        val textNodes = extractor.textNodeCountInRegion
        return if (text.isBlank()) {
            ReadResult.Empty to NodeTreeValidation(NodeTreeValidation.Status.EMPTY, true, nodes, textNodes, 0, elapsed)
        } else {
            ReadResult.Text(text) to NodeTreeValidation(NodeTreeValidation.Status.AVAILABLE, true, nodes, textNodes, text.length, elapsed)
        }
    }

    /**
     * Task 2: baca node tree layar penuh KHUSUS milik [targetPackage] (wajib ada di [A11yAllowList]; bila tidak, ditolak
     * tanpa menyentuh node). Hanya membaca, tanpa klik. Dipanggil dari background thread oleh A11yAutoReader.
     * Hanya root yang packageName-nya sama dengan [targetPackage] dibaca; node paket lain dilewati di ekstraktor.
     * Berbeda dari [readRegionValidated], paket sendiri TIDAK dibuang di sini karena allow-list-lah yang menentukan.
     */
    fun readAllowedPackage(targetPackage: String): Pair<ReadResult, NodeTreeValidation> {
        val startedAt = SystemClock.uptimeMillis()
        if (!A11yAllowList.isAllowed(targetPackage)) {
            return ReadResult.Unavailable to NodeTreeValidation.failed(0L, false, "package_not_allowed")
        }
        val dm = resources.displayMetrics
        val screen = Rect(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
        val extractor = AccessibilityTextExtractor("", screen, targetPackage)
        var rootsRead = 0

        val windowList: List<AccessibilityWindowInfo> = try { windows } catch (e: RuntimeException) { emptyList() }
        try {
            val candidates = windowList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
            for (window in candidates) {
                val windowBounds = Rect()
                window.getBoundsInScreen(windowBounds)
                if (!Rect.intersects(windowBounds, screen)) continue
                val root: AccessibilityNodeInfo = window.root ?: continue
                var coversScreen = false
                try {
                    if (root.packageName?.toString() != targetPackage) continue
                    extractor.addRoot(root)
                    rootsRead++
                    coversScreen = windowBounds.contains(screen)
                } finally {
                    recycleNode(root)
                }
                if (coversScreen) break
            }
        } finally {
            for (w in windowList) recycleWindow(w)
        }

        if (rootsRead == 0) {
            val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: RuntimeException) { null }
            if (root != null) {
                try {
                    if (root.packageName?.toString() == targetPackage) {
                        extractor.addRoot(root)
                        rootsRead++
                    }
                } finally {
                    recycleNode(root)
                }
            }
        }

        val elapsed = SystemClock.uptimeMillis() - startedAt
        if (rootsRead == 0) return ReadResult.Unavailable to NodeTreeValidation.failed(elapsed, false, "no_root")
        val text = extractor.result()
        val nodes = extractor.visitedNodeCount
        val textNodes = extractor.textNodeCountInRegion
        return if (text.isBlank()) {
            ReadResult.Empty to NodeTreeValidation(NodeTreeValidation.Status.EMPTY, true, nodes, textNodes, 0, elapsed)
        } else {
            ReadResult.Text(text) to NodeTreeValidation(NodeTreeValidation.Status.AVAILABLE, true, nodes, textNodes, text.length, elapsed)
        }
    }

    /**
     * Stage 14: baca kandidat elemen navigasi dari seluruh layar. Dipanggil dari background thread oleh
     * NavigationDetectionController. HANYA MEMBACA (tanpa klik). Aturan jendela sama seperti [readRegion]:
     * jendela aplikasi dari yang paling atas, jendela Floating Browser dilewati, jendela di bawah tidak dibaca
     * bila jendela di atasnya menutupi seluruh layar (mis. dialog layar penuh).
     */
    fun readNavigation(screenWidth: Int, screenHeight: Int): NavigationRead {
        val walker = AccessibilityNavigationWalker(packageName)
        val screen = Rect(0, 0, screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1))
        var rootsRead = 0

        val windowList: List<AccessibilityWindowInfo> = try { windows } catch (e: RuntimeException) { emptyList() }
        try {
            val candidates = windowList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
            for (window in candidates) {
                val windowBounds = Rect()
                window.getBoundsInScreen(windowBounds)
                if (!Rect.intersects(windowBounds, screen)) continue
                val root: AccessibilityNodeInfo = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    walker.addRoot(root)
                    rootsRead++
                } finally {
                    recycleNode(root)
                }
                if (windowBounds.contains(screen)) break
            }
        } finally {
            for (w in windowList) recycleWindow(w)
        }

        if (rootsRead == 0) {
            val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: RuntimeException) { null }
            if (root != null) {
                try {
                    if (root.packageName?.toString() != packageName) {
                        walker.addRoot(root)
                        rootsRead++
                    }
                } finally {
                    recycleNode(root)
                }
            }
        }

        if (rootsRead == 0) return NavigationRead.Unavailable
        return NavigationRead.Snapshot(NavScreenSnapshot(walker.candidates, walker.screenTexts, screenWidth, screenHeight))
    }

    /**
     * Stage 16: telusuri jendela aplikasi (aturan sama seperti [readNavigation]) dan panggil [action] untuk tiap root.
     * Jendela milik Floating Browser dilewati. Mengembalikan jumlah root yang dibaca.
     */
    private fun forEachAppRoot(screen: Rect, action: (AccessibilityNodeInfo) -> Unit): Int {
        var rootsRead = 0
        val windowList: List<AccessibilityWindowInfo> = try { windows } catch (e: RuntimeException) { emptyList() }
        try {
            val candidates = windowList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
            for (window in candidates) {
                val windowBounds = Rect()
                window.getBoundsInScreen(windowBounds)
                if (!Rect.intersects(windowBounds, screen)) continue
                val root: AccessibilityNodeInfo = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    action(root)
                    rootsRead++
                } finally {
                    recycleNode(root)
                }
                if (windowBounds.contains(screen)) break
            }
        } finally {
            for (w in windowList) recycleWindow(w)
        }
        if (rootsRead == 0) {
            val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: RuntimeException) { null }
            if (root != null) {
                try {
                    if (root.packageName?.toString() != packageName) {
                        action(root)
                        rootsRead++
                    }
                } finally {
                    recycleNode(root)
                }
            }
        }
        return rootsRead
    }

    /**
     * Stage 16: baca ulang layar (node interaktif berlabel + teks). HANYA MEMBACA. Dipanggil dari background thread
     * oleh UiActionController tepat sebelum dan sesudah setiap aksi.
     */
    fun readUiScreen(screenWidth: Int, screenHeight: Int): UiScreenRead {
        val walker = AccessibilityUiWalker(packageName)
        val screen = Rect(0, 0, screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1))
        val roots = forEachAppRoot(screen) { walker.addRoot(it) }
        if (roots == 0) return UiScreenRead.Unavailable(false)
        return UiScreenRead.Snapshot(UiScreenSnapshot(walker.nodes, walker.texts, screenWidth, screenHeight, System.currentTimeMillis(), walker.textNodes))
    }

    /**
     * Stage 16: kirim SATU ACTION_CLICK ke node yang ditemukan ULANG (label + bounds) pada pohon terbaru.
     * Tidak memakai gestur koordinat. Dipanggil dari background thread.
     */
    fun clickUiTarget(target: ClickTarget, screenWidth: Int, screenHeight: Int): ClickOutcome {
        val clicker = AccessibilityUiClicker(packageName, target)
        val screen = Rect(0, 0, screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1))
        val roots = forEachAppRoot(screen) { clicker.addRoot(it) }
        if (roots == 0) return ClickOutcome.SERVICE_UNAVAILABLE
        return clicker.perform()
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        try { node.recycle() } catch (_: RuntimeException) { }
    }

    @Suppress("DEPRECATION")
    private fun recycleWindow(window: AccessibilityWindowInfo) {
        try { window.recycle() } catch (_: RuntimeException) { }
    }

    companion object {
        /** Terisi selama service terhubung ke sistem; dikosongkan saat unbind/destroy. */
        @Volatile
        var instance: AccessibilityReaderService? = null
            private set

        /** True bila pengguna sudah mengaktifkan service ini di Pengaturan Aksesibilitas. */
        fun isEnabled(context: Context): Boolean {
            val resolver = context.contentResolver
            if (Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false
            val list = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val expected = ComponentName(context, AccessibilityReaderService::class.java)
            return list.split(':').any { ComponentName.unflattenFromString(it) == expected }
        }

        /** Aktif di pengaturan DAN sudah terhubung, sehingga siap dipakai sekarang. */
        fun isReady(context: Context): Boolean = isEnabled(context) && instance != null
    }
}
