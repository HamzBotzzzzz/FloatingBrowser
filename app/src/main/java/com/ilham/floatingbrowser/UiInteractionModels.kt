package com.ilham.floatingbrowser

/**
 * Stage 16: model data UI Interaction. Kotlin murni (tanpa android.*) agar inti dapat diuji di JVM.
 *
 * Alur satu siklus tervalidasi:
 *   Validated Answer (Stage 15) -> Locate Option -> Verify Target -> Select Option -> Verify Selection
 *   -> Navigation (Stage 14) -> Verify Navigation Element -> Click -> Verify Navigation
 * Setiap aksi didahului validasi ulang pada tampilan TERBARU dan diikuti verifikasi pada tampilan terbaru.
 */

/** Status proses satu siklus. Hanya COMPLETED / SELECTED (bila navigasi tidak diminta) yang berarti sukses. */
enum class UiInteractionStatus {
    READY, SELECTING, VERIFYING_SELECTION, SELECTED, NAVIGATING, VERIFYING_NAVIGATION, COMPLETED, FAILED, NEEDS_REVIEW;

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == NEEDS_REVIEW || this == SELECTED
}

/** Alasan singkat sebuah siklus berhenti (kode untuk log / diagnosis / pesan ke pengguna). */
enum class UiReason {
    // Prasyarat jawaban
    NO_DECISION, NOT_MATCHED, QUESTION_MISMATCH, QUESTION_NOT_ACTIVE, ANSWER_STALE, OPTION_NOT_IN_QUESTION,
    // Menemukan / memvalidasi target
    SCREEN_UNAVAILABLE, QUESTION_NOT_ON_SCREEN, OPTION_NOT_FOUND, OPTION_AMBIGUOUS, TARGET_INVISIBLE,
    TARGET_DISABLED, BOUNDS_INVALID, SCREEN_CHANGED, SNAPSHOT_STALE,
    // Klik
    NODE_UNAVAILABLE, NOT_CLICKABLE, CLICK_REJECTED, SERVICE_UNAVAILABLE, DUPLICATE_ACTION, CANCELLED, TIMEOUT,
    // Verifikasi pilihan
    SELECTION_NOT_CONFIRMED, SELECTION_STATE_UNKNOWN, WRONG_OPTION_SELECTED, MULTIPLE_SELECTED,
    // Navigasi
    NAV_NOT_FOUND, NAV_AMBIGUOUS, NAV_DISABLED, NAV_UNSAFE_TYPE, NAV_UNKNOWN_ENABLED, NAV_CHANGED, NAV_NOT_CONFIRMED, NAV_NO_NEW_QUESTION,
    NAV_NEEDS_REVIEW,
    // Stage 17.5B
    /** Soal/opsi di layar tidak lagi sama dengan soal yang dicocokkan (opsi hilang/berganti), atau sidik jari berbeda. */
    OPTIONS_CHANGED,
    /** Hasil parsing soal tidak VALID: tidak ada interaksi otomatis. */
    PARSE_NOT_VALID,
    /** Opsi LAIN sudah terpilih sebelum klik; jawaban yang ada tidak ditimpa otomatis. */
    PRESELECTED_OTHER,

    // Stage 17.6
    /** Hubungan opsi -> kontrol jawaban tidak dapat dipastikan (label bentrok, urutan rail tidak konsisten, label ganda). */
    ASSOCIATION_UNCERTAIN,
    /** Hubungan opsi -> kontrol berbeda antara dua pembacaan layar berturut-turut (struktur UI berubah). */
    ASSOCIATION_CHANGED
}

/** Satu node UI yang terbaca. Hanya data (tanpa referensi node Accessibility). */
data class UiNode(
    val text: String,
    val bounds: NavBounds?,
    val isClickable: Boolean,
    val isEnabled: Boolean,
    val isVisible: Boolean,
    /** Radio/checkbox/toggle: node (atau turunannya) dapat memiliki status checked. */
    val isCheckable: Boolean,
    /** Checked/selected pada node atau turunannya. Hanya berarti bila [isCheckable] atau aplikasi mengeksposnya. */
    val isSelected: Boolean,
    val className: String? = null
)

/** Stage 17.6: satu teks terlihat yang bukan node interaktif. Hanya data (tanpa referensi node Accessibility). */
data class UiTextNode(val text: String, val bounds: NavBounds?)

/** Seluruh isi layar pada satu waktu baca. [texts] berurutan sesuai penelusuran pohon UI. */
data class UiScreenSnapshot(
    /** Node interaktif (clickable / checkable / Button) yang berlabel. */
    val nodes: List<UiNode>,
    /** Semua teks terlihat (termasuk label node interaktif), berurutan. */
    val texts: List<String>,
    val screenWidth: Int,
    val screenHeight: Int,
    val timestamp: Long,
    /**
     * Stage 17.6: teks terlihat NON-interaktif beserta bounds-nya (mis. isi pilihan jawaban yang dipisah dari tombol
     * A-E). Kosong bila pembaca tidak menyediakannya (perilaku lama: hanya node interaktif yang punya bounds).
     */
    val textNodes: List<UiTextNode> = emptyList()
)

sealed class UiScreenRead {
    class Snapshot(val snapshot: UiScreenSnapshot) : UiScreenRead()
    /** Accessibility mati / terputus / izin dicabut / tidak ada jendela aplikasi yang boleh dibaca. */
    class Unavailable(val permissionRevoked: Boolean = false) : UiScreenRead()
}

/** Sumber baca tampilan terbaru (dipanggil di thread latar). Tiap panggilan membaca ulang layar. */
fun interface UiScreenReader { fun read(): UiScreenRead }

/** Target klik. Penjalan klik wajib menemukan ulang node pada pohon UI terbaru; koordinat lama tidak dipercaya. */
data class ClickTarget(val text: String, val bounds: NavBounds)

enum class ClickOutcome {
    CLICKED,
    /** Node dengan teks + bounds itu tidak ditemukan lagi pada pohon terbaru. */
    NODE_NOT_FOUND,
    /** Lebih dari satu node cocok; tidak dipilih. */
    NODE_AMBIGUOUS,
    NOT_CLICKABLE,
    DISABLED,
    /** Sistem menolak aksi (performAction mengembalikan false). */
    ACTION_REJECTED,
    /** Accessibility tidak terhubung / dicabut. */
    SERVICE_UNAVAILABLE
}

/** Pelaku klik (Accessibility ACTION_CLICK pada implementasi Android). Dipanggil di thread latar. */
fun interface UiClicker { fun click(target: ClickTarget): ClickOutcome }

fun interface UiSleeper { fun sleep(ms: Long) }

/** Hasil akhir satu siklus. [selectionConfirmed] / [navigationConfirmed] hanya true bila diverifikasi pada tampilan terbaru. */
data class UiInteractionResult(
    val questionId: String,
    val status: UiInteractionStatus,
    val reason: UiReason? = null,
    val selectedOptionId: String? = null,
    val selectedOptionLabel: String? = null,
    val selectionConfirmed: Boolean = false,
    val navigationElementId: String? = null,
    val navigationType: NavigationType? = null,
    val navigationConfirmed: Boolean = false,
    /** True bila setelah navigasi terbaca pertanyaan baru yang valid (siap untuk tahap berikutnya). */
    val newQuestionAvailable: Boolean = false,
    /** Jumlah klik yang benar-benar dikirim pada siklus ini (0, 1 untuk opsi, 2 bila navigasi juga). */
    val clicksDispatched: Int = 0,
    val timestamp: Long = 0L,
    val notes: List<String> = emptyList()
) {
    val isSuccess: Boolean get() = status == UiInteractionStatus.COMPLETED || status == UiInteractionStatus.SELECTED
}

class UiInteractionConfig(
    /** Umur maksimum hasil Answer Matching (ms) agar boleh dipakai. */
    val maxAnswerAgeMs: Long = 120_000L,
    /** Umur maksimum snapshot saat klik dikirim (ms). Snapshot lebih tua dari ini dibaca ulang / ditolak. */
    val maxSnapshotAgeMs: Long = 1_500L,
    /** IoU minimum antara bounds target pada dua pembacaan berurutan agar dianggap tidak bergeser. */
    val boundsStableIou: Double = 0.9,
    /** Jeda setelah klik sebelum membaca ulang untuk verifikasi (ms). */
    val settleMs: Long = 500L,
    /** Verifikasi dicoba berulang selama [verifyTimeoutMs] dengan selang [pollMs]. */
    val verifyTimeoutMs: Long = 3_000L,
    val navVerifyTimeoutMs: Long = 5_000L,
    val pollMs: Long = 400L,
    /** Selang minimum antar dua klik (anti double-click). */
    val minClickGapMs: Long = 400L,
    /** Navigasi jenis SUBMIT / FINISH tidak pernah diklik otomatis kecuali diizinkan eksplisit. */
    val allowSubmitFinish: Boolean = false,
    /** Dapatkan pilihan yang sudah terpilih tanpa klik ulang (mencegah toggle-off pada checkbox). */
    val skipClickIfAlreadySelected: Boolean = true,
    /** Batas waktu seluruh siklus (ms). Terlampaui -> FAILED/TIMEOUT. */
    val cycleTimeoutMs: Long = 30_000L,
    /** Stage 17.5B: bila true, opsi lain yang sudah terpilih boleh ditimpa; default false (berhenti NEEDS_REVIEW). */
    val overridePreselected: Boolean = false,
    /** Stage 17.5B: bagian minimal opsi soal yang harus masih ditemukan di layar (opsi berganti -> OPTIONS_CHANGED). */
    val minOptionsPresentFraction: Double = 0.5
)
