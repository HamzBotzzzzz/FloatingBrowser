package com.ilham.floatingbrowser

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Tes JVM Stage 14 (tanpa Android). Dijalankan oleh tools/stage14-tests/run_tests.sh. */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private const val W = 1080
private const val H = 2400
private val BTN_NEXT = NavBounds(640, 2150, 1040, 2290)   // kanan bawah
private val BTN_PREV = NavBounds(40, 2150, 440, 2290)     // kiri bawah
private val BTN_SUBMIT = NavBounds(340, 2000, 740, 2140)

private fun btn(label: String, b: NavBounds? = BTN_NEXT, enabled: Boolean = true, cls: String = "android.widget.Button",
                clickable: Boolean = true, visible: Boolean = true) =
    NavCandidate(label, b, NavigationSource.ACCESSIBILITY, cls, clickable, enabled, true, visible)

private fun snap(vararg c: NavCandidate, texts: List<String> = emptyList()) =
    NavScreenSnapshot(c.toList(), texts, W, H)

private fun det(s: NavScreenSnapshot, prev: NavigationDetectionResult? = null) = NavigationDetector.detect(s, 1000L, prev)

private fun typeOf(r: NavigationDetectionResult) = r.primaryNavigation?.navigationType

fun main() {
    // ---------------------------------------------------------------- Label
    check("normalize simbol", NavigationLabels.normalize("  Next  ›  ") == "next")
    check("normalize huruf besar+panah", NavigationLabels.normalize("LANJUT →") == "lanjut")
    check("normalize null", NavigationLabels.normalize(null) == "")
    for ((label, type) in listOf(
        "Next" to NavigationType.NEXT, "NEXT >" to NavigationType.NEXT, "Next Question" to NavigationType.NEXT,
        "Berikutnya" to NavigationType.NEXT, "Selanjutnya" to NavigationType.NEXT, "Soal Berikutnya" to NavigationType.NEXT,
        "Continue" to NavigationType.CONTINUE, "Lanjut" to NavigationType.CONTINUE, "Lanjutkan" to NavigationType.CONTINUE,
        "Submit" to NavigationType.SUBMIT, "Kirim" to NavigationType.SUBMIT, "Kirim Jawaban" to NavigationType.SUBMIT,
        "Submit answer" to NavigationType.SUBMIT,
        "Finish" to NavigationType.FINISH, "Selesai" to NavigationType.FINISH,
        "Previous" to NavigationType.PREVIOUS, "Back" to NavigationType.PREVIOUS, "Sebelumnya" to NavigationType.PREVIOUS,
        "‹ Kembali" to NavigationType.PREVIOUS, "Prev" to NavigationType.PREVIOUS
    )) check("label '$label' -> $type", NavigationLabels.classify(label)?.type == type)
    for (bad in listOf(
        "Click next to continue the lesson", "Next steps for investors", "Proceed", "Nextgen", "Back to home",
        "Back Next", "Please submit the form before the deadline", "Selesai membaca bab ini dengan baik", "", "   ",
        "Berikutnya adalah pembahasan materi"
    )) check("label ditolak '$bad'", NavigationLabels.classify(bad) == null)

    // ---------------------------------------------------------------- Deteksi dasar
    run {
        val r = det(snap(btn("Next")))
        check("Next FOUND", r.detectionStatus == NavigationDetectionStatus.FOUND && typeOf(r) == NavigationType.NEXT)
        check("Next terstruktur", r.primaryNavigation!!.isEnabled && r.primaryNavigation!!.isVisible &&
            r.primaryNavigation!!.bounds == BTN_NEXT && r.primaryNavigation!!.source == NavigationSource.ACCESSIBILITY &&
            r.primaryNavigation!!.confidence >= NavigationDetector.FOUND_THRESHOLD && r.timestamp == 1000L && !r.needsReview)
    }
    check("Continue FOUND", typeOf(det(snap(btn("Continue")))) == NavigationType.CONTINUE)
    check("Berikutnya FOUND", typeOf(det(snap(btn("Berikutnya")))) == NavigationType.NEXT)
    check("Lanjut FOUND", typeOf(det(snap(btn("Lanjut")))) == NavigationType.CONTINUE)
    check("Kirim FOUND", typeOf(det(snap(btn("Kirim")))) == NavigationType.SUBMIT)
    check("Selesai FOUND", typeOf(det(snap(btn("Selesai")))) == NavigationType.FINISH)
    check("Next dengan panah", typeOf(det(snap(btn("Next →")))) == NavigationType.NEXT)
    check("clickable TextView (bukan Button) FOUND",
        typeOf(det(snap(btn("Next", cls = "android.widget.TextView")))) == NavigationType.NEXT)
    check("label asli dipertahankan", det(snap(btn("Soal Berikutnya >"))).primaryNavigation?.label == "Soal Berikutnya >")

    // ---------------------------------------------------------------- Enabled / disabled / visibilitas
    run {
        val r = det(snap(btn("Next", enabled = false)))
        check("Next disabled -> DISABLED", r.detectionStatus == NavigationDetectionStatus.DISABLED && r.primaryNavigation == null)
        check("elemen disabled tetap tercatat", r.detectedElements.size == 1 && !r.detectedElements[0].isEnabled)
    }
    check("Submit disabled + Next enabled -> Next",
        typeOf(det(snap(btn("Submit", BTN_SUBMIT, enabled = false), btn("Next")))) == NavigationType.NEXT)
    check("tidak terlihat diabaikan", det(snap(btn("Next", visible = false))).detectionStatus == NavigationDetectionStatus.NOT_FOUND)

    // ---------------------------------------------------------------- Beberapa tombol
    run {
        val r = det(snap(btn("Previous", BTN_PREV), btn("Next")))
        check("Previous+Next -> Next primer", r.detectionStatus == NavigationDetectionStatus.FOUND && typeOf(r) == NavigationType.NEXT)
        check("Previous tetap tercatat", r.detectedElements.any { it.navigationType == NavigationType.PREVIOUS })
    }
    run {
        val r = det(snap(btn("Back", BTN_PREV)))
        check("hanya Back -> NOT_FOUND (tidak pernah primer)", r.detectionStatus == NavigationDetectionStatus.NOT_FOUND &&
            r.primaryNavigation == null && "only_backward" in r.notes && r.detectedElements.size == 1)
    }
    run {
        val r = det(snap(btn("Next"), btn("Submit", BTN_SUBMIT)))
        // Stage 17.5B: tanpa indikator halaman, tombol yang memajukan soal diutamakan atas Submit (sebelumnya AMBIGUOUS).
        check("Next+Submit tanpa konteks -> Next (17.5B)", r.detectionStatus == NavigationDetectionStatus.FOUND &&
            r.primaryNavigation?.navigationType == NavigationType.NEXT && !r.needsReview)
    }
    check("Next+Submit, Soal 3 dari 10 -> Next",
        typeOf(det(snap(btn("Next"), btn("Submit", BTN_SUBMIT), texts = listOf("Soal 3 dari 10")))) == NavigationType.NEXT)
    check("Next+Submit, Question 10 of 10 -> Submit",
        typeOf(det(snap(btn("Next"), btn("Submit", BTN_SUBMIT), texts = listOf("Question 10 of 10")))) == NavigationType.SUBMIT)
    check("Next+Finish, Soal 5/5 -> Finish",
        typeOf(det(snap(btn("Next"), btn("Selesai", BTN_SUBMIT), texts = listOf("Soal 5/5")))) == NavigationType.FINISH)
    check("Next+Continue -> AMBIGUOUS",
        det(snap(btn("Next"), btn("Continue", BTN_SUBMIT))).detectionStatus == NavigationDetectionStatus.AMBIGUOUS)
    check("dua Next berjauhan -> AMBIGUOUS",
        det(snap(btn("Next"), btn("Next", NavBounds(40, 1500, 440, 1640)))).detectionStatus == NavigationDetectionStatus.AMBIGUOUS)
    check("tanggal '12/12' bukan indikator halaman", NavigationDetector.findProgress(listOf("12/12")) == null)

    // ---------------------------------------------------------------- Teks biasa / bukan tombol
    run {
        val r = det(snap(btn("Next", cls = "android.widget.TextView", clickable = false)))
        check("teks 'Next' non-interaktif bukan tombol", r.detectionStatus == NavigationDetectionStatus.NOT_FOUND &&
            r.detectedElements.isEmpty() && r.notes.any { it.startsWith("plain_text_ignored") })
    }
    check("kalimat berisi 'next' ditolak",
        det(snap(btn("Click next to continue the lesson", cls = "android.widget.TextView"))).detectionStatus == NavigationDetectionStatus.NOT_FOUND)
    check("'Next steps for investors' ditolak",
        det(snap(btn("Next steps for investors", cls = "android.widget.TextView"))).detectionStatus == NavigationDetectionStatus.NOT_FOUND)
    run {
        val r = det(snap(btn("Proceed")))
        check("label tak dikenal -> NOT_FOUND", r.detectionStatus == NavigationDetectionStatus.NOT_FOUND && "unrecognized_labels" in r.notes)
    }
    check("EditText berlabel Next ditolak",
        det(snap(btn("Next", cls = "android.widget.EditText"))).detectionStatus == NavigationDetectionStatus.NOT_FOUND)
    check("CheckBox berlabel Next ditolak",
        det(snap(btn("Next", cls = "android.widget.CheckBox"))).detectionStatus == NavigationDetectionStatus.NOT_FOUND)
    run {
        val r = det(NavScreenSnapshot(emptyList(), emptyList(), W, H))
        check("layar kosong -> NOT_FOUND", r.detectionStatus == NavigationDetectionStatus.NOT_FOUND && r.detectedElements.isEmpty() && "no_candidates" in r.notes)
    }

    // ---------------------------------------------------------------- Bounds / ukuran / OCR
    run {
        val r = det(snap(btn("Next", b = null)))
        check("tanpa bounds -> NEEDS_REVIEW, tidak primer", r.detectionStatus == NavigationDetectionStatus.NEEDS_REVIEW &&
            r.primaryNavigation == null && r.needsReview && r.detectedElements.size == 1 && r.detectedElements[0].bounds == null)
    }
    check("bounds kosong diperlakukan tanpa bounds",
        det(snap(btn("Next", b = NavBounds(5, 5, 5, 5)))).detectionStatus == NavigationDetectionStatus.NEEDS_REVIEW)
    check("elemen raksasa (kontainer) tidak FOUND",
        det(snap(btn("Next", b = NavBounds(0, 200, 1080, 2200)))).detectionStatus != NavigationDetectionStatus.FOUND)
    run {
        val ocr = NavCandidate("Next", BTN_NEXT, NavigationSource.OCR, enabledKnown = false)
        val r = det(snap(ocr))
        check("OCR saja -> NEEDS_REVIEW", r.detectionStatus == NavigationDetectionStatus.NEEDS_REVIEW && r.primaryNavigation == null &&
            "ocr_only_unverified" in r.notes && r.detectedElements.size == 1 && !r.detectedElements[0].enabledKnown)
        val both = det(snap(btn("Next"), ocr))
        check("Accessibility+OCR digabung", both.detectedElements.size == 1 && both.detectedElements[0].source == NavigationSource.BOTH &&
            both.detectionStatus == NavigationDetectionStatus.FOUND)
    }
    check("OCR label lemah ditolak",
        det(snap(NavCandidate("Continue to the quiz", BTN_NEXT, NavigationSource.OCR, enabledKnown = false))).detectedElements.isEmpty())
    check("OCR kepercayaan rendah ditolak",
        det(snap(NavCandidate("Next", BTN_NEXT, NavigationSource.OCR, enabledKnown = false, ocrConfidence = 0.3))).detectedElements.isEmpty())
    check("OCR 'Nxt' (salah baca) tidak jadi tombol",
        det(snap(NavCandidate("Nxt", BTN_NEXT, NavigationSource.OCR, enabledKnown = false))).detectedElements.isEmpty())

    // ---------------------------------------------------------------- Duplikat
    check("induk/anak duplikat -> satu elemen",
        det(snap(btn("Next"), btn("Next", NavBounds(660, 2170, 1020, 2270), cls = "android.widget.TextView"))).detectedElements.size == 1)
    check("node ganda identik -> satu elemen", det(snap(btn("Next"), btn("Next"))).detectedElements.size == 1 &&
        det(snap(btn("Next"), btn("Next"))).detectionStatus == NavigationDetectionStatus.FOUND)

    // ---------------------------------------------------------------- Perubahan tampilan
    run {
        val r1 = det(snap(btn("Next"), texts = listOf("Soal 1 dari 3")))
        check("hasil pertama: changed=false", !r1.changedFromPrevious && r1.screenFingerprint.isNotEmpty())
        val r2 = det(snap(btn("Next"), texts = listOf("Soal 1 dari 3")), r1)
        check("tampilan sama: changed=false, id sama", !r2.changedFromPrevious &&
            r2.primaryNavigation!!.elementId == r1.primaryNavigation!!.elementId)
        val r3 = det(snap(btn("Next"), texts = listOf("Soal 2 dari 3")), r1)
        check("soal berganti: changed=true", r3.changedFromPrevious)
        val r4 = det(snap(btn("Next", NavBounds(640, 1900, 1040, 2040))), r1)
        check("tombol bergeser: id & changed berubah", r4.changedFromPrevious &&
            r4.primaryNavigation!!.elementId != r1.primaryNavigation!!.elementId)
        val r5 = det(snap(btn("Selesai", BTN_SUBMIT), texts = listOf("Soal 3 dari 3")), r1)
        check("halaman terakhir: Selesai FOUND, changed", typeOf(r5) == NavigationType.FINISH && r5.changedFromPrevious)
        val r6 = det(snap(btn("Next", enabled = false), texts = listOf("Soal 1 dari 3")), r1)
        check("tombol jadi disabled: changed", r6.changedFromPrevious && r6.detectionStatus == NavigationDetectionStatus.DISABLED)
    }

    // ---------------------------------------------------------------- Store
    run {
        val store = NavigationStore()
        val seen = ArrayList<NavigationDetectionResult>()
        store.addListener { seen.add(it) }
        check("store awal kosong", store.latest() == null && store.isStale(0))
        val a = store.update(det(snap(btn("Next"), texts = listOf("Soal 1 dari 3"))))
        check("store simpan", store.latest() === a && !a.changedFromPrevious)
        val b = store.update(det(snap(btn("Next"), texts = listOf("Soal 2 dari 3"))))
        check("store tandai berubah", b.changedFromPrevious && seen.size == 2)
        check("store fresh", store.fresh(1500L) != null && store.isStale(1000L + NavigationStore.DEFAULT_MAX_AGE_MS + 1))
        store.clear()
        check("store clear", store.latest() == null)
    }

    controllerTests()

    println("\nStage 14 tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}

// -------------------------------------------------------------------- Controller
private class FakeMain : NavigationMainPoster {
    val queue = ConcurrentLinkedQueue<Runnable>()
    val delayed = ConcurrentLinkedQueue<Runnable>()
    override fun post(r: Runnable) { queue.add(r) }
    override fun postDelayed(r: Runnable, delayMs: Long) { delayed.add(r) }
    override fun remove(r: Runnable) { delayed.remove(r); queue.remove(r) }
    fun pumpUntil(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            while (true) queue.poll()?.run() ?: break
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }
    fun pumpBriefly() { pumpUntil(400) { false } }
}

private fun controllerTests() {
    fun make(main: FakeMain, store: NavigationStore, results: MutableList<NavigationDetectionResult>,
             a11y: () -> NavigationRead, ocr: ((NavigationDetectionController.Session, (NavigationRead) -> Unit) -> Unit)? = null) =
        NavigationDetectionController(main, { 2000L }, a11y, ocr, store) { results.add(it) }

    val good = NavigationRead.Snapshot(snap(btn("Next")))
    val nothing = NavigationRead.Snapshot(NavScreenSnapshot(emptyList(), emptyList(), W, H))

    run { // a11y sukses
        val m = FakeMain(); val st = NavigationStore(); val res = ArrayList<NavigationDetectionResult>()
        val c = make(m, st, res, { good })
        check("ctrl: detect diterima", c.detect())
        check("ctrl: detect kedua saat sibuk ditolak", !c.detect())
        m.pumpUntil { res.isNotEmpty() }; m.pumpBriefly()
        check("ctrl: tepat satu hasil FOUND", res.size == 1 && res[0].detectionStatus == NavigationDetectionStatus.FOUND)
        check("ctrl: store terisi & tidak sibuk lagi", st.latest() != null && !c.isBusy && m.delayed.isEmpty())
        c.release()
    }
    run { // tidak tersedia, tanpa OCR
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>()
        val c = make(m, NavigationStore(), res, { NavigationRead.Unavailable })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: UNAVAILABLE", res.size == 1 && res[0].detectionStatus == NavigationDetectionStatus.UNAVAILABLE)
        c.release()
    }
    run { // a11y tidak tersedia, OCR menemukan -> NEEDS_REVIEW
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>()
        val ocrRead = NavigationRead.Snapshot(snap(NavCandidate("Next", BTN_NEXT, NavigationSource.OCR, enabledKnown = false)))
        val c = make(m, NavigationStore(), res, { NavigationRead.Unavailable }, { _, done -> done(ocrRead) })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: OCR saja -> NEEDS_REVIEW + ocr_only", res.size == 1 &&
            res[0].detectionStatus == NavigationDetectionStatus.NEEDS_REVIEW && "ocr_only" in res[0].notes && res[0].primaryNavigation == null)
        c.release()
    }
    run { // a11y NOT_FOUND, OCR melengkapi
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>()
        val ocrRead = NavigationRead.Snapshot(snap(NavCandidate("Next", BTN_NEXT, NavigationSource.OCR, enabledKnown = false)))
        val c = make(m, NavigationStore(), res, { nothing }, { _, done -> done(ocrRead) })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: a11y kosong + OCR -> NEEDS_REVIEW", res.size == 1 && res[0].detectionStatus == NavigationDetectionStatus.NEEDS_REVIEW)
        c.release()
    }
    run { // OCR tidak dipanggil bila a11y sudah menemukan
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>(); var ocrCalls = 0
        val c = make(m, NavigationStore(), res, { good }, { _, done -> ocrCalls++; done(NavigationRead.Unavailable) })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: OCR tidak dipakai bila a11y FOUND", ocrCalls == 0 && res[0].detectionStatus == NavigationDetectionStatus.FOUND)
        c.release()
    }
    run { // tampilan terus berubah
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>(); var n = 0
        val c = make(m, NavigationStore(), res, {
            n++; NavigationRead.Snapshot(snap(btn("Next"), texts = listOf("Soal $n dari 99")))
        })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: tampilan berubah terus -> FAILED screen_changed", res.size == 1 &&
            res[0].detectionStatus == NavigationDetectionStatus.FAILED && "screen_changed" in res[0].notes && res[0].primaryNavigation == null)
        c.release()
    }
    run { // tampilan berubah sekali lalu stabil
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>(); var n = 0
        val c = make(m, NavigationStore(), res, {
            n++; NavigationRead.Snapshot(snap(btn("Next"), texts = listOf("Soal ${if (n == 2) 1 else 2} dari 9")))
        })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: berubah sekali lalu stabil -> FOUND", res.size == 1 && res[0].detectionStatus == NavigationDetectionStatus.FOUND)
        c.release()
    }
    run { // exception
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>()
        val c = make(m, NavigationStore(), res, { throw IllegalStateException("boom") })
        c.detect(); m.pumpUntil { res.isNotEmpty() }
        check("ctrl: exception -> FAILED", res.size == 1 && res[0].detectionStatus == NavigationDetectionStatus.FAILED && "exception" in res[0].notes)
        c.release()
    }
    run { // cancel
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>(); val latch = CountDownLatch(1)
        val c = make(m, NavigationStore(), res, { latch.await(2, TimeUnit.SECONDS); good })
        c.detect(); c.cancel(); latch.countDown(); m.pumpBriefly()
        check("ctrl: cancel -> tidak ada hasil", res.isEmpty() && !c.isBusy)
        check("ctrl: bisa deteksi lagi setelah cancel", c.detect())
        c.release()
    }
    run { // timeout, hasil susulan diabaikan
        val m = FakeMain(); val res = ArrayList<NavigationDetectionResult>(); val latch = CountDownLatch(1)
        val c = make(m, NavigationStore(), res, { latch.await(3, TimeUnit.SECONDS); good })
        c.detect()
        m.delayed.poll()?.run()
        latch.countDown(); m.pumpBriefly()
        check("ctrl: timeout -> FAILED satu kali, hasil susulan diabaikan", res.size == 1 &&
            res[0].detectionStatus == NavigationDetectionStatus.FAILED && "timeout" in res[0].notes)
        c.release()
    }
    run { // pembaruan: deteksi kedua menandai perubahan
        val m = FakeMain(); val st = NavigationStore(); val res = ArrayList<NavigationDetectionResult>(); var page = 1
        val c = make(m, st, res, { NavigationRead.Snapshot(snap(btn("Next"), texts = listOf("Soal $page dari 5"))) })
        c.detect(); m.pumpUntil { res.size == 1 }
        page = 2
        c.detect(); m.pumpUntil { res.size == 2 }
        check("ctrl: pembaruan setelah navigasi manual -> changed", res.size == 2 && !res[0].changedFromPrevious && res[1].changedFromPrevious)
        c.release()
    }
}
