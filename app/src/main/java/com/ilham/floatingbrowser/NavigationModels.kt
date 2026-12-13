package com.ilham.floatingbrowser

/**
 * Stage 14: model data Navigation Element Detection. Kotlin murni (tanpa android.*) agar inti deteksi
 * dapat diuji di JVM. Stage 14 HANYA mendeteksi; tidak ada model/aksi klik di sini.
 */

/** Jenis navigasi. Label "Lanjut"/"Continue" -> CONTINUE; "Berikutnya"/"Next" -> NEXT. */
enum class NavigationType {
    NEXT, CONTINUE, SUBMIT, FINISH, PREVIOUS;

    /** Arah maju (menuju soal/halaman berikutnya atau akhir); PREVIOUS bukan navigasi utama. */
    val isForward: Boolean get() = this != PREVIOUS

    /** Maju ke soal/halaman berikutnya (Next/Continue). Berbeda dari [isTerminal]. */
    val isAdvance: Boolean get() = this == NEXT || this == CONTINUE

    /** Mengirim / mengakhiri ujian (Submit/Finish): tidak pernah dianggap "soal berikutnya". */
    val isTerminal: Boolean get() = this == SUBMIT || this == FINISH
}

/** Asal kandidat/elemen. BOTH = Accessibility dan OCR sama-sama menemukan elemen yang sama. */
enum class NavigationSource { ACCESSIBILITY, OCR, BOTH }

enum class NavigationDetectionStatus {
    /** Satu elemen utama yang jelas dan aktif. */
    FOUND,
    /** Tidak ada elemen navigasi yang meyakinkan (atau hanya tombol mundur). */
    NOT_FOUND,
    /** Beberapa kandidat utama yang bersaing; needsReview = true. Tidak ada yang dipilih. */
    AMBIGUOUS,
    /** Elemen navigasi maju ditemukan tetapi semuanya nonaktif. */
    DISABLED,
    /** Kandidat ada tetapi bukti kurang (mis. tanpa bounds / hanya OCR); needsReview = true. */
    NEEDS_REVIEW,
    /** Sumber data tidak tersedia (Accessibility mati/tidak terhubung, tanpa OCR). */
    UNAVAILABLE,
    /** Proses gagal (galat, timeout, atau tampilan terus berubah). */
    FAILED
}

/** Persegi sederhana (px layar fisik). */
data class NavBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isValid: Boolean get() = width > 0 && height > 0
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() = if (isValid) width.toLong() * height.toLong() else 0L

    fun intersectionArea(o: NavBounds): Long {
        val w = minOf(right, o.right) - maxOf(left, o.left)
        val h = minOf(bottom, o.bottom) - maxOf(top, o.top)
        return if (w > 0 && h > 0) w.toLong() * h.toLong() else 0L
    }

    /** Intersection-over-union, 0..1. */
    fun iou(o: NavBounds): Double {
        val inter = intersectionArea(o)
        if (inter == 0L) return 0.0
        val union = area + o.area - inter
        return if (union <= 0L) 0.0 else inter.toDouble() / union.toDouble()
    }
}

/** Satu elemen navigasi yang terdeteksi. */
data class NavigationElement(
    /** Stabil selama jenis, label, dan posisi (dibulatkan) sama, sehingga hasil refresh dapat dibandingkan. */
    val elementId: String,
    val label: String,
    val navigationType: NavigationType,
    /** Null bila sumber tidak menyediakan bounds; elemen tanpa bounds tidak pernah menjadi primer. */
    val bounds: NavBounds?,
    val source: NavigationSource,
    val isVisible: Boolean,
    val isEnabled: Boolean,
    /** 0..1. Bukan probabilitas terkalibrasi; hanya untuk membandingkan kandidat. */
    val confidence: Double,
    /** False bila status enabled tidak diketahui sumber (mis. OCR); isEnabled lalu tidak boleh dipercaya. */
    val enabledKnown: Boolean = true,
    /** Ditandai bila bukti kurang atau bersaing dengan kandidat lain. */
    val needsReview: Boolean = false
)

data class NavigationDetectionResult(
    /** Semua elemen yang lolos (termasuk yang nonaktif / mundur), terurut dari yang paling meyakinkan. */
    val detectedElements: List<NavigationElement>,
    /** Hanya terisi bila status FOUND: satu elemen maju, aktif, tanpa pesaing. */
    val primaryNavigation: NavigationElement?,
    val detectionStatus: NavigationDetectionStatus,
    val timestamp: Long,
    val needsReview: Boolean = false,
    /** Sidik jari tampilan (label+posisi elemen navigasi dan indikator halaman) untuk mendeteksi perubahan. */
    val screenFingerprint: String = "",
    /** True bila berbeda dari hasil sebelumnya pada [NavigationStore]. */
    val changedFromPrevious: Boolean = false,
    /** Kode alasan singkat untuk log/diagnosis, mis. only_backward, no_bounds, screen_changed. */
    val notes: List<String> = emptyList()
) {
    val hasPrimary: Boolean get() = primaryNavigation != null

    companion object {
        fun empty(status: NavigationDetectionStatus, timestamp: Long, vararg notes: String) =
            NavigationDetectionResult(emptyList(), null, status, timestamp, notes = notes.toList())
    }
}

/** Kandidat mentah dari satu sumber (Accessibility atau OCR) sebelum diklasifikasi. */
data class NavCandidate(
    val label: String?,
    val bounds: NavBounds?,
    val source: NavigationSource,
    /** Nama kelas UI (mis. android.widget.Button). Null untuk OCR. */
    val className: String? = null,
    val isClickable: Boolean = false,
    val isEnabled: Boolean = true,
    /** False untuk OCR (status enabled tidak terlihat dari piksel). */
    val enabledKnown: Boolean = true,
    val isVisible: Boolean = true,
    /** Keyakinan pengenal teks (OCR) 0..1; null untuk Accessibility. */
    val ocrConfidence: Double? = null
)

/** Seluruh masukan satu kali deteksi. */
data class NavScreenSnapshot(
    val candidates: List<NavCandidate>,
    /** Teks lain di layar (untuk konteks, mis. "Soal 3 dari 10"). */
    val screenTexts: List<String> = emptyList(),
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    /**
     * Stage 17.5B: area isi soal aktif (gabungan bounds opsi/pertanyaan yang terbaca), bila diketahui. Dipakai untuk
     * menilai hubungan tombol dengan halaman aktif: tombol maju berada di bawah/sejajar isi soal, bukan di header.
     */
    val contentBounds: NavBounds? = null
)
