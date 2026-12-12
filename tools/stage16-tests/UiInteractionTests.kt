package com.ilham.floatingbrowser

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Tes JVM Stage 16 (tanpa Android): aplikasi kuis palsu + pembaca/pengklik palsu menggerakkan UiActionController. */
private var passed = 0
private var failed = 0
private fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) passed++ else { failed++; println("GAGAL: $name ${detail()}") }
}

private val T = AtomicLong(1_000_000L)
private fun now() = T.get()

/** Aplikasi kuis palsu. Semua perilaku dapat diatur per tes. */
private class Sim {
    var qText = "Apa ibu kota Indonesia?"
    var options = mutableListOf("Jakarta", "Bandung", "Surabaya", "Medan")
    var selected = -1
    var navLabel: String? = "Next"
    var navEnabled = true
    var backLabel: String? = "Back"
    var exposeState = true
    var radio = true
    var page = 1
    var lastPage = 3
    var clickRejects = false          // sistem menolak klik opsi
    var optionClickIgnored = false    // klik "berhasil" tetapi UI tidak berubah
    var navClickIgnored = false       // klik "berhasil" tetapi halaman tidak berpindah
    var wrongOptionOnClick = -1       // UI memilih opsi lain
    var accessibilityGone = false
    var revoked = false
    var shiftYAfterRead = 0           // menggeser tata letak setelah pembacaan berikutnya
    var onRead: (() -> Unit)? = null
    var reads = 0
    var optionClicks = 0
    var navClicks = 0
    var backClicks = 0
    var resultsPage = false

    fun optY(i: Int) = 400 + i * 150 + yShift
    var yShift = 0

    fun nodes(): List<UiNode> {
        val out = ArrayList<UiNode>()
        if (resultsPage) return out
        options.forEachIndexed { i, t ->
            out.add(UiNode("${'A' + i}. $t", NavBounds(50, optY(i), 1000, optY(i) + 120), true, true, true,
                exposeState, exposeState && selected == i, "android.widget.RadioButton"))
        }
        val navY = 1700 + yShift
        if (backLabel != null) out.add(UiNode(backLabel!!, NavBounds(50, navY, 400, navY + 120), true, true, true, false, false, "android.widget.Button"))
        if (navLabel != null) out.add(UiNode(navLabel!!, NavBounds(650, navY, 1000, navY + 120), true, navEnabled, true, false, false, "android.widget.Button"))
        return out
    }

    fun texts(): List<String> {
        if (resultsPage) return listOf("Hasil kuis", "Skor kamu 80")
        val l = ArrayList<String>()
        l.add("Soal $page dari 10"); l.add(qText)
        options.forEachIndexed { i, t -> l.add("${'A' + i}. $t") }
        backLabel?.let { l.add(it) }
        navLabel?.let { l.add(it) }
        return l
    }

    fun snapshot(): UiScreenSnapshot = UiScreenSnapshot(nodes(), texts(), 1080, 2200, now())

    fun reader() = UiScreenReader {
        T.addAndGet(5)
        reads++
        onRead?.invoke()
        if (revoked) UiScreenRead.Unavailable(true)
        else if (accessibilityGone) UiScreenRead.Unavailable(false)
        else UiScreenRead.Snapshot(snapshot())
    }

    fun clicker() = UiClicker { t ->
        if (revoked) return@UiClicker ClickOutcome.SERVICE_UNAVAILABLE
        val hit = nodes().firstOrNull { it.text == t.text && it.bounds != null && it.bounds.iou(t.bounds) >= 0.9 }
            ?: return@UiClicker ClickOutcome.NODE_NOT_FOUND
        if (!hit.isEnabled) return@UiClicker ClickOutcome.DISABLED
        val idx = options.indexOfFirst { "${'A' + options.indexOf(it)}. $it" == hit.text }
        if (idx >= 0) {
            if (clickRejects) return@UiClicker ClickOutcome.ACTION_REJECTED
            optionClicks++
            if (!optionClickIgnored) selected = if (wrongOptionOnClick >= 0) wrongOptionOnClick else idx
            return@UiClicker ClickOutcome.CLICKED
        }
        if (hit.text == navLabel) {
            navClicks++
            if (!navClickIgnored) {
                if (page >= lastPage) resultsPage = true
                else {
                    page++
                    qText = "Apa ibu kota Provinsi nomor $page?"
                    options = mutableListOf("Kota Satu $page", "Kota Dua $page", "Kota Tiga $page", "Kota Empat $page")
                    selected = -1
                }
            }
            return@UiClicker ClickOutcome.CLICKED
        }
        if (hit.text == backLabel) { backClicks++; return@UiClicker ClickOutcome.CLICKED }
        ClickOutcome.NODE_NOT_FOUND
    }
}

private class Harness(val sim: Sim, val cfg: UiInteractionConfig = UiInteractionConfig(), val navStore: NavigationStore? = null) {
    val statuses = ArrayList<UiInteractionStatus>()
    var latch = CountDownLatch(1)
    @Volatile var result: UiInteractionResult? = null
    var results = 0
    val poster = object : NavigationMainPoster {
        override fun post(r: Runnable) { r.run() }
        override fun postDelayed(r: Runnable, delayMs: Long) { r.run() }
        override fun remove(r: Runnable) {}
    }
    val controller = UiActionController(poster, { now() }, sim.reader(), sim.clicker(), { ms -> T.addAndGet(ms) }, navStore, cfg,
        object : UiActionController.Listener {
            @Synchronized override fun onStatus(questionId: String, status: UiInteractionStatus) { statuses.add(status) }
            override fun onResult(result: UiInteractionResult) { this@Harness.result = result; results++; latch.countDown() }
        })

    fun parsedNow(): ParsedQuestion {
        val p = QuestionParser.parse(sim.texts().joinToString("\n"), now(), "q-${sim.page}")
        return p
    }

    fun matchOf(p: ParsedQuestion, text: String, qid: String = p.questionId): AnswerMatchResult =
        AnswerMatcher.match(p, AiResponseResult(qid, text, AiProcessStatus.SUCCESS, null, now()), AnswerMatchConfig(), now())

    fun go(p: ParsedQuestion, m: AnswerMatchResult?, navigate: Boolean = true, active: () -> String? = { p.questionId }): UiInteractionResult {
        latch = CountDownLatch(1); result = null; statuses.clear()
        val started = controller.run(p, m, active, navigate)
        check("run diterima", started)
        check("siklus selesai", latch.await(10, TimeUnit.SECONDS))
        return result!!
    }
}

private fun fresh(sim: Sim = Sim(), cfg: UiInteractionConfig = UiInteractionConfig(), store: NavigationStore? = null) = Harness(sim, cfg, store)

fun main() {
    // ---------------------------------------------------------------- Sanity: parser membaca layar palsu
    run {
        val h = fresh()
        val p = h.parsedNow()
        check("parser membaca layar palsu", p.isValid && p.options.size == 4, { "-> ${p.parsingStatus} ${p.issues} ${p.options.size} q='${p.questionText}'" })
        val m = h.matchOf(p, "B")
        check("matcher MATCHED B", m.isMatched && m.matchedOptionLabel == "B", { "-> $m" })
    }

    // ---------------------------------------------------------------- 1. Siklus penuh yang valid
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val r = h.go(p, m)
        check("penuh: COMPLETED", r.status == UiInteractionStatus.COMPLETED, { "-> $r" })
                check("penuh: 2 klik tepat (opsi + Next)", r.clicksDispatched == 2 && h.sim.optionClicks == 1 && h.sim.navClicks == 1, { "-> $r opt=${h.sim.optionClicks} nav=${h.sim.navClicks}" })
        check("penuh: Back tidak diklik", h.sim.backClicks == 0)
        check("penuh: terkonfirmasi & soal baru", r.selectionConfirmed && r.navigationConfirmed && r.newQuestionAvailable && r.selectedOptionLabel == "B")
        check("penuh: nav type NEXT", r.navigationType == NavigationType.NEXT)
        check("penuh: urutan status", h.statuses == listOf(
            UiInteractionStatus.READY, UiInteractionStatus.SELECTING, UiInteractionStatus.VERIFYING_SELECTION, UiInteractionStatus.SELECTED,
            UiInteractionStatus.NAVIGATING, UiInteractionStatus.VERIFYING_NAVIGATION, UiInteractionStatus.COMPLETED), { "-> ${h.statuses}" })
        check("penuh: halaman sim pindah ke 2", h.sim.page == 2)
    }

    // ---------------------------------------------------------------- 2. Hanya pilih (navigate=false)
    run {
        val h = fresh(); val p = h.parsedNow()
        val r = h.go(p, h.matchOf(p, "C"), navigate = false)
        check("pilih saja: SELECTED", r.status == UiInteractionStatus.SELECTED && r.selectionConfirmed && !r.navigationConfirmed, { "-> $r" })
        check("pilih saja: Next tidak diklik", h.sim.navClicks == 0 && r.clicksDispatched == 1 && h.sim.selected == 2)
    }

    // ---------------------------------------------------------------- 3. MATCHED vs ambigu / tidak cocok
    run {
        val h = fresh(); val p = h.parsedNow()
        val amb = h.matchOf(p, "Jawaban: A atau B")
        check("fixture AMBIGUOUS", amb.matchStatus == AnswerMatchStatus.AMBIGUOUS, { "-> $amb" })
        val r = h.go(p, amb)
        check("AMBIGUOUS: NEEDS_REVIEW tanpa klik", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.NOT_MATCHED && h.sim.optionClicks == 0 && r.clicksDispatched == 0, { "-> $r" })
        val nm = h.matchOf(p, "E")
        val r2 = h.go(p, nm)
        check("NO_MATCH: FAILED tanpa klik", r2.status == UiInteractionStatus.FAILED && h.sim.optionClicks == 0, { "-> $nm / $r2" })
        val r3 = h.go(p, null)
        check("tanpa keputusan: FAILED NO_DECISION", r3.status == UiInteractionStatus.FAILED && r3.reason == UiReason.NO_DECISION)
    }

    // ---------------------------------------------------------------- 4. Question ID tidak sesuai / tidak aktif / jawaban basi
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val other = h.matchOf(p, "B", qid = "q-lain")
        val r = h.go(p, other)
        check("id match beda: FAILED", r.status == UiInteractionStatus.FAILED && h.sim.optionClicks == 0, { "-> $other / $r" })
        val r2 = h.go(p, m, active = { "q-lain" })
        check("pertanyaan tidak aktif: tanpa klik", !r2.isSuccess && h.sim.optionClicks == 0 && r2.reason == UiReason.QUESTION_NOT_ACTIVE, { "-> $r2" })
        T.addAndGet(300_000)
        val r3 = h.go(p, m)
        check("jawaban kedaluwarsa: FAILED ANSWER_STALE", r3.status == UiInteractionStatus.FAILED && r3.reason == UiReason.ANSWER_STALE && h.sim.optionClicks == 0, { "-> $r3" })
    }

    // ---------------------------------------------------------------- 5. Opsi berubah / tidak tersedia / layar bukan pertanyaan itu
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.options[1] = "Bekasi"   // teks opsi di layar sudah berubah
        val r = h.go(p, m)
        check("opsi berubah: FAILED OPTION_NOT_FOUND", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.OPTION_NOT_FOUND && h.sim.optionClicks == 0, { "-> $r" })
        val h2 = fresh(); val p2 = h2.parsedNow(); val m2 = h2.matchOf(p2, "B")
        h2.sim.qText = "Pertanyaan lain sama sekali?"
        val r2 = h2.go(p2, m2)
        check("layar pertanyaan lain: tanpa klik", !r2.isSuccess && h2.sim.optionClicks == 0 && r2.reason == UiReason.QUESTION_NOT_ON_SCREEN, { "-> $r2" })
        val h3 = fresh(); val p3 = h3.parsedNow(); val m3 = h3.matchOf(p3, "B")
        h3.sim.resultsPage = true
        val r3 = h3.go(p3, m3)
        check("halaman hasil: tanpa klik", !r3.isSuccess && h3.sim.optionClicks == 0, { "-> $r3" })
    }

    // ---------------------------------------------------------------- 6. Opsi ganda di layar (ambigu) & opsi nonaktif / tak terlihat
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        // dua elemen terpisah dengan teks sama
        val orig = h.sim
        val amb = object {
            fun snap(): UiScreenSnapshot {
                val s = orig.snapshot()
                val dup = s.nodes[1].copy(bounds = NavBounds(50, 1300, 1000, 1420))
                return s.copy(nodes = s.nodes + dup)
            }
        }
        val ctl = UiActionController(h.poster, { now() }, { T.addAndGet(5); UiScreenRead.Snapshot(amb.snap().copy(timestamp = now())) },
            { ClickOutcome.CLICKED }, { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(), object : UiActionController.Listener {
                override fun onStatus(questionId: String, status: UiInteractionStatus) {}
                override fun onResult(result: UiInteractionResult) { h.result = result; h.latch.countDown() }
            })
        h.latch = CountDownLatch(1)
        ctl.run(p, m, { p.questionId }, true)
        check("opsi ganda: selesai", h.latch.await(10, TimeUnit.SECONDS))
        check("opsi ganda: NEEDS_REVIEW OPTION_AMBIGUOUS tanpa klik", h.result!!.status == UiInteractionStatus.NEEDS_REVIEW && h.result!!.reason == UiReason.OPTION_AMBIGUOUS && h.result!!.clicksDispatched == 0, { "-> ${h.result}" })
        ctl.release()
    }
    run {
        // nonaktif / tak terlihat / bounds invalid lewat pembaca khusus
        fun runWith(mod: (UiNode) -> UiNode): UiInteractionResult {
            val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
            var clicks = 0
            val ctl = UiActionController(h.poster, { now() }, { T.addAndGet(5)
                val s = h.sim.snapshot()
                UiScreenRead.Snapshot(s.copy(nodes = s.nodes.map { if (it.text == "B. Bandung") mod(it) else it }, timestamp = now())) },
                { clicks++; ClickOutcome.CLICKED }, { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(), object : UiActionController.Listener {
                    override fun onStatus(questionId: String, status: UiInteractionStatus) {}
                    override fun onResult(result: UiInteractionResult) { h.result = result; h.latch.countDown() }
                })
            h.latch = CountDownLatch(1)
            ctl.run(p, m, { p.questionId }, false)
            h.latch.await(10, TimeUnit.SECONDS)
            ctl.release()
            check("tanpa klik: ${h.result?.reason}", clicks == 0)
            return h.result!!
        }
        check("opsi nonaktif: TARGET_DISABLED", runWith { it.copy(isEnabled = false) }.reason == UiReason.TARGET_DISABLED)
        check("opsi tak terlihat: TARGET_INVISIBLE", runWith { it.copy(isVisible = false) }.reason == UiReason.TARGET_INVISIBLE)
        check("bounds kosong: BOUNDS_INVALID", runWith { it.copy(bounds = NavBounds(10, 10, 10, 10)) }.reason == UiReason.BOUNDS_INVALID)
        check("bounds di luar layar: BOUNDS_INVALID", runWith { it.copy(bounds = NavBounds(2000, 5000, 2100, 5100)) }.reason == UiReason.BOUNDS_INVALID)
        check("bounds null: BOUNDS_INVALID", runWith { it.copy(bounds = null) }.reason == UiReason.BOUNDS_INVALID)
    }

    // ---------------------------------------------------------------- 7. Node / koordinat kedaluwarsa & UI berubah sebelum aksi
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { if (h.sim.reads == 2) h.sim.yShift = 40 } // tata letak bergeser setelah pembacaan pertama
        val r = h.go(p, m)
        check("layout bergeser sebelum klik: batal tanpa klik", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.SCREEN_CHANGED && h.sim.optionClicks == 0 && r.clicksDispatched == 0, { "-> $r" })
    }
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { if (h.sim.reads == 1) h.sim.qText = "Halaman berganti ke soal lain?" }
        val r = h.go(p, m)
        check("halaman berubah sebelum klik: tanpa klik", !r.isSuccess && h.sim.optionClicks == 0, { "-> $r" })
    }
    run {
        // snapshot tua: pembaca mengembalikan snapshot berstempel lama
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val ctl = UiActionController(h.poster, { now() }, { T.addAndGet(5); UiScreenRead.Snapshot(h.sim.snapshot().copy(timestamp = now() - 10_000)) },
            { ClickOutcome.CLICKED }, { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(), object : UiActionController.Listener {
                override fun onStatus(questionId: String, status: UiInteractionStatus) {}
                override fun onResult(result: UiInteractionResult) { h.result = result; h.latch.countDown() }
            })
        h.latch = CountDownLatch(1); ctl.run(p, m, { p.questionId }, true); h.latch.await(10, TimeUnit.SECONDS); ctl.release()
        check("snapshot basi: FAILED SNAPSHOT_STALE tanpa klik", h.result!!.reason == UiReason.SNAPSHOT_STALE && h.result!!.clicksDispatched == 0, { "-> ${h.result}" })
    }
    run {
        // node hilang saat klik (koordinat lama tidak dipercaya): pengklik menolak
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val ctl = UiActionController(h.poster, { now() }, h.sim.reader(), { ClickOutcome.NODE_NOT_FOUND }, { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(),
            object : UiActionController.Listener {
                override fun onStatus(questionId: String, status: UiInteractionStatus) {}
                override fun onResult(result: UiInteractionResult) { h.result = result; h.latch.countDown() }
            })
        h.latch = CountDownLatch(1); ctl.run(p, m, { p.questionId }, true); h.latch.await(10, TimeUnit.SECONDS); ctl.release()
        check("node tak ditemukan saat klik: FAILED NODE_UNAVAILABLE", h.result!!.status == UiInteractionStatus.FAILED && h.result!!.reason == UiReason.NODE_UNAVAILABLE && h.result!!.clicksDispatched == 0, { "-> ${h.result}" })
    }

    // ---------------------------------------------------------------- 8. Kegagalan interaksi
    run {
        val h = fresh(); h.sim.clickRejects = true
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("klik ditolak sistem: FAILED CLICK_REJECTED", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.CLICK_REJECTED && r.clicksDispatched == 0 && h.sim.navClicks == 0, { "-> $r" })
        val r2 = h.go(p, h.matchOf(p, "B"))
        check("tidak mengulang klik membabi buta", r2.reason == UiReason.DUPLICATE_ACTION && h.sim.optionClicks == 0, { "-> $r2" })
    }
    run {
        val h = fresh(); h.sim.revoked = true
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("izin dicabut: FAILED SERVICE_UNAVAILABLE", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.SERVICE_UNAVAILABLE && r.clicksDispatched == 0, { "-> $r" })
    }
    run {
        val h = fresh(); h.sim.accessibilityGone = true
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("Accessibility tidak tersedia: FAILED SCREEN_UNAVAILABLE", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.SCREEN_UNAVAILABLE, { "-> $r" })
    }
    run {
        // izin dicabut SETELAH klik: tidak dapat memverifikasi -> NEEDS_REVIEW (bukan sukses)
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { if (h.sim.optionClicks == 1) h.sim.revoked = true }
        val r = h.go(p, m)
        check("izin dicabut setelah klik: NEEDS_REVIEW", r.status == UiInteractionStatus.NEEDS_REVIEW && !r.selectionConfirmed && h.sim.navClicks == 0, { "-> $r" })
    }

    // ---------------------------------------------------------------- 9. Kegagalan verifikasi pilihan
    run {
        val h = fresh(); h.sim.optionClickIgnored = true
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("klik tak berefek: FAILED SELECTION_NOT_CONFIRMED, tanpa Next", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.SELECTION_NOT_CONFIRMED && !r.selectionConfirmed && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        val h = fresh(); h.sim.wrongOptionOnClick = 2
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("opsi lain terpilih: FAILED WRONG_OPTION_SELECTED, tanpa Next", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.WRONG_OPTION_SELECTED && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        val h = fresh(); h.sim.exposeState = false; h.sim.radio = false
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("status tidak diekspos: NEEDS_REVIEW (tanpa klaim sukses)", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.SELECTION_STATE_UNKNOWN && !r.selectionConfirmed && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        // halaman berpindah sendiri setelah klik opsi
        h.sim.onRead = { if (h.sim.optionClicks == 1) h.sim.qText = "Soal otomatis berganti?" }
        val r = h.go(p, m)
        check("soal berganti setelah klik: NEEDS_REVIEW", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.SCREEN_CHANGED && !r.selectionConfirmed, { "-> $r" })
    }
    run {
        // sudah terpilih: tidak diklik ulang
        val h = fresh(); h.sim.selected = 1
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"), navigate = false)
        check("sudah terpilih: tidak klik, tetap SELECTED", r.status == UiInteractionStatus.SELECTED && h.sim.optionClicks == 0 && r.clicksDispatched == 0 && r.notes.contains("already_selected_no_click"), { "-> $r" })
    }

    // ---------------------------------------------------------------- 10. Navigasi: enabled / disabled / tidak ada / aman
    run {
        val h = fresh(); h.sim.navEnabled = false
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("Next nonaktif: FAILED NAV_DISABLED, opsi sudah terpilih, tanpa klik Next", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.NAV_DISABLED && r.selectionConfirmed && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        val h = fresh(); h.sim.navLabel = null
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("tanpa tombol maju (hanya Back): FAILED, Back tidak diklik", r.status == UiInteractionStatus.FAILED && h.sim.backClicks == 0 && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        val h = fresh(); h.sim.navLabel = "Submit"
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("Submit tidak diklik otomatis: NEEDS_REVIEW", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.NAV_UNSAFE_TYPE && h.sim.navClicks == 0, { "-> $r" })
        val h2 = fresh(UiInteractionConfig(allowSubmitFinish = true).let { Sim().also { s -> s.navLabel = "Submit" } }, UiInteractionConfig(allowSubmitFinish = true))
        val p2 = h2.parsedNow(); val r2 = h2.go(p2, h2.matchOf(p2, "B"))
        check("Submit boleh bila dikonfigurasi eksplisit", h2.sim.navClicks == 1, { "-> $r2" })
    }
    run {
        val h = fresh(); h.sim.navLabel = "Lanjut"
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("label Lanjut -> CONTINUE diklik", r.status == UiInteractionStatus.COMPLETED && r.navigationType == NavigationType.CONTINUE, { "-> $r" })
    }
    run {
        // dua tombol maju bersaing -> ambigu
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val ctl = UiActionController(h.poster, { now() }, { T.addAndGet(5)
            val s = h.sim.snapshot()
            val dup = s.nodes.first { it.text == "Next" }.copy(bounds = NavBounds(650, 1400, 1000, 1520))
            UiScreenRead.Snapshot(s.copy(nodes = s.nodes + dup, timestamp = now())) },
            { c -> ClickOutcome.CLICKED.also { h.sim.clicker().click(c) } }, { ms -> T.addAndGet(ms) }, null, UiInteractionConfig(),
            object : UiActionController.Listener {
                override fun onStatus(questionId: String, status: UiInteractionStatus) {}
                override fun onResult(result: UiInteractionResult) { h.result = result; h.latch.countDown() }
            })
        h.latch = CountDownLatch(1); ctl.run(p, m, { p.questionId }, true); h.latch.await(10, TimeUnit.SECONDS); ctl.release()
        check("dua Next bersaing: tidak diklik", h.sim.navClicks == 0 && h.result!!.status != UiInteractionStatus.COMPLETED, { "-> ${h.result}" })
    }
    run {
        // hasil Stage 14 segar yang berbeda posisi/jenis dari pembacaan terbaru -> halaman berubah
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val store = NavigationStore()
        val el = NavigationElement("x", "Selesai", NavigationType.FINISH, NavBounds(10, 10, 200, 100), NavigationSource.ACCESSIBILITY, true, true, 0.9)
        store.update(NavigationDetectionResult(listOf(el), el, NavigationDetectionStatus.FOUND, now()))
        val h2 = Harness(h.sim, UiInteractionConfig(), store)
        val r = h2.go(p, m)
        check("Stage 14 segar tak sejalan: NEEDS_REVIEW NAV_CHANGED, tanpa klik Next", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.NAV_CHANGED && h.sim.navClicks == 0, { "-> $r" })
    }
    run {
        // hasil Stage 14 segar yang sejalan dipakai & lolos
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val b = h.sim.nodes().first { it.text == "Next" }.bounds!!
        val store = NavigationStore()
        val el = NavigationElement("x", "Next", NavigationType.NEXT, b, NavigationSource.ACCESSIBILITY, true, true, 0.9)
        store.update(NavigationDetectionResult(listOf(el), el, NavigationDetectionStatus.FOUND, now()))
        val r = Harness(h.sim, UiInteractionConfig(), store).go(p, m)
        check("Stage 14 segar sejalan: COMPLETED", r.status == UiInteractionStatus.COMPLETED, { "-> $r" })
    }

    // ---------------------------------------------------------------- 11. Kegagalan navigasi
    run {
        val h = fresh(); h.sim.navClickIgnored = true
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("klik Next tak berefek: FAILED NAV_NOT_CONFIRMED", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.NAV_NOT_CONFIRMED && !r.navigationConfirmed && h.sim.navClicks == 1 && r.clicksDispatched == 2, { "-> $r" })
        val r2 = h.go(p, h.matchOf(p, "B"))
        check("tidak mengulang klik Next / opsi untuk soal sama", r2.reason == UiReason.DUPLICATE_ACTION || h.sim.navClicks == 1, { "-> $r2 nav=${h.sim.navClicks}" })
        check("tidak ada klik tambahan", h.sim.navClicks == 1 && h.sim.optionClicks == 1)
    }
    run {
        // halaman terakhir -> halaman hasil: berubah tetapi tidak ada soal baru -> NEEDS_REVIEW, navigationConfirmed
        val h = fresh(); h.sim.page = 3
        val p = h.parsedNow(); val r = h.go(p, h.matchOf(p, "B"))
        check("halaman hasil: NEEDS_REVIEW NAV_NO_NEW_QUESTION", r.status == UiInteractionStatus.NEEDS_REVIEW && r.reason == UiReason.NAV_NO_NEW_QUESTION && r.navigationConfirmed && !r.newQuestionAvailable, { "-> $r" })
    }
    run {
        // UI berubah antara deteksi Next dan klik
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { if (h.sim.optionClicks == 1 && h.sim.yShift == 0 && h.sim.reads > 4) h.sim.yShift = 30 }
        val r = h.go(p, m)
        check("tampilan bergeser sebelum klik Next: Next tidak diklik", h.sim.navClicks == 0 && !r.isSuccess, { "-> $r" })
    }

    // ---------------------------------------------------------------- 12. Pencegahan aksi duplikat / satu siklus aktif / batal
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val r = h.go(p, m, navigate = false)
        check("siklus 1 SELECTED", r.status == UiInteractionStatus.SELECTED)
        // coba lagi: opsi sudah terpilih -> tidak klik; navigasi dua kali untuk soal yang sama ditolak
        val r2 = h.go(p, m, navigate = true)
        check("siklus 2 COMPLETED (soal sudah terpilih, tanpa klik ulang opsi)", r2.status == UiInteractionStatus.COMPLETED && h.sim.optionClicks == 1, { "-> $r2" })
        val r3 = h.go(p, m, navigate = true)
        check("siklus 3 untuk soal lama: tidak mengklik apa pun lagi", h.sim.optionClicks == 1 && h.sim.navClicks == 1 && !r3.isSuccess, { "-> $r3 nav=${h.sim.navClicks}" })
    }
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val gate = CountDownLatch(1)
        h.sim.onRead = { if (h.sim.reads == 1) gate.await(5, TimeUnit.SECONDS) }
        h.latch = CountDownLatch(1)
        check("run pertama diterima", h.controller.run(p, m, { p.questionId }, true))
        check("run kedua ditolak saat sibuk", !h.controller.run(p, m, { p.questionId }, true) && h.controller.isBusy)
        gate.countDown()
        check("run pertama selesai", h.latch.await(10, TimeUnit.SECONDS))
        check("tepat satu hasil", h.results == 1)
    }
    run {
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { if (h.sim.reads == 2) h.controller.cancel() }
        val r = h.go(p, m)
        check("dibatalkan: FAILED CANCELLED, tidak ada klik", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.CANCELLED && r.clicksDispatched == 0 && h.sim.optionClicks == 0, { "-> $r" })
        val r2 = h.go(p, m)
        check("setelah batal siklus baru berjalan", r2.status == UiInteractionStatus.COMPLETED, { "-> $r2" })
    }
    run {
        // pertanyaan aktif berganti di tengah siklus (setelah klik opsi) -> berhenti sebelum Next
        val h = fresh(); val p = h.parsedNow(); val m = h.matchOf(p, "B")
        val r = h.go(p, m, active = { if (h.sim.optionClicks >= 1) "q-baru" else p.questionId })
        check("pertanyaan aktif berganti: tidak klik Next", h.sim.navClicks == 0 && !r.isSuccess, { "-> $r" })
    }
    run {
        // timeout siklus
        val h = fresh(Sim(), UiInteractionConfig(cycleTimeoutMs = 50L))
        val p = h.parsedNow(); val m = h.matchOf(p, "B")
        h.sim.onRead = { T.addAndGet(100) }
        val r = h.go(p, m)
        check("timeout siklus: FAILED TIMEOUT", r.status == UiInteractionStatus.FAILED && r.reason == UiReason.TIMEOUT, { "-> $r" })
    }

    // ---------------------------------------------------------------- 13. Dua siklus berturut-turut (soal berikutnya tidak diproses ulang otomatis)
    run {
        val h = fresh(); val p1 = h.parsedNow(); val r1 = h.go(p1, h.matchOf(p1, "A"))
        check("soal 1 selesai", r1.status == UiInteractionStatus.COMPLETED)
        val p2 = h.parsedNow()
        check("soal 2 id berbeda", p2.questionId != p1.questionId && p2.isValid, { "-> ${p2.questionId} ${p2.parsingStatus}" })
        // jawaban soal 1 TIDAK boleh dipakai pada soal 2
        val r2 = h.go(p2, h.matchOf(p1, "A"))
        check("jawaban soal lama pada soal baru ditolak", r2.reason == UiReason.QUESTION_MISMATCH && h.sim.optionClicks == 1, { "-> $r2" })
    }

    // ---------------------------------------------------------------- Unit: locator & verifier
    run {
        val p = Harness(Sim()).parsedNow()
        val s = Sim().snapshot()
        check("locator menemukan opsi B", OptionLocator.locate(p.options[1], s) is OptionLocation.Found)
        check("locator: opsi tidak ada", OptionLocator.locate(AnswerOption("x", "Z", "Tidak ada", 9), s) is OptionLocation.NotFound)
        val v = SelectionVerifier().verify(p, p.options[1], s, 0L)
        check("verifier: belum terpilih -> NOT_YET SELECTION_NOT_CONFIRMED", v.kind == SelectionVerdict.Kind.NOT_YET && v.reason == UiReason.SELECTION_NOT_CONFIRMED)
        val v2 = SelectionVerifier().verify(p, p.options[1], s.copy(timestamp = 10L), 20L)
        check("verifier: snapshot sebelum klik tidak dihitung", v2.kind == SelectionVerdict.Kind.NOT_YET && v2.reason == UiReason.SNAPSHOT_STALE)
    }

    println("Stage 16 tes: $passed lulus, $failed gagal")
    if (failed > 0) System.exit(1)
}
