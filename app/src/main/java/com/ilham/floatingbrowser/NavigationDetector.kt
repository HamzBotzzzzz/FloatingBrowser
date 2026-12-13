package com.ilham.floatingbrowser

import java.util.Locale

/**
 * Stage 14: pengenalan label navigasi (Indonesia + Inggris). Kotlin murni.
 *
 * Label tidak dicocokkan secara longgar: setelah normalisasi, label harus pendek (maks. 4 kata) dan
 * terdiri dari satu kata kunci navigasi ditambah kata pengisi yang dikenal ("next question",
 * "soal berikutnya"). Kalimat biasa seperti "Click next to continue the lesson" tidak lolos.
 */
object NavigationLabels {

    class Match(val type: NavigationType, val normalized: String, val strong: Boolean)

    private val KEYWORDS: Map<String, NavigationType> = mapOf(
        "next" to NavigationType.NEXT, "berikutnya" to NavigationType.NEXT, "selanjutnya" to NavigationType.NEXT,
        "continue" to NavigationType.CONTINUE, "lanjut" to NavigationType.CONTINUE, "lanjutkan" to NavigationType.CONTINUE,
        "submit" to NavigationType.SUBMIT, "kirim" to NavigationType.SUBMIT,
        "serahkan" to NavigationType.SUBMIT, "kumpulkan" to NavigationType.SUBMIT,
        "finish" to NavigationType.FINISH, "selesai" to NavigationType.FINISH,
        "selesaikan" to NavigationType.FINISH, "akhiri" to NavigationType.FINISH,
        "previous" to NavigationType.PREVIOUS, "prev" to NavigationType.PREVIOUS, "back" to NavigationType.PREVIOUS,
        "sebelumnya" to NavigationType.PREVIOUS, "kembali" to NavigationType.PREVIOUS
    )

    /** Pengisi yang tidak mengubah arti tombol ("Next question"). */
    private val STRONG_FILLER = setOf("question", "soal", "pertanyaan", "page", "halaman", "step", "langkah", "answer", "jawaban")
    private val WEAK_FILLER = setOf("to", "ke", "the", "quiz", "kuis", "ujian", "test", "tes", "exam", "section", "bagian",
        "answers", "attempt", "percobaan", "save", "simpan", "and", "dan", "all", "semua", "turn", "in")

    private const val MAX_TOKENS = 4
    private const val MAX_RAW_CHARS = 40

    /** Huruf kecil, simbol/panah/emoji/tanda baca diganti spasi, spasi ganda diringkas. */
    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.lowercase(Locale.ROOT)) sb.append(if (ch.isLetterOrDigit()) ch else ' ')
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    /** Null bila label bukan label navigasi yang dikenal. */
    fun classify(raw: String?): Match? {
        if (raw == null || raw.length > MAX_RAW_CHARS) return null
        val norm = normalize(raw)
        if (norm.isEmpty()) return null
        val tokens = norm.split(' ')
        if (tokens.size > MAX_TOKENS) return null

        var type: NavigationType? = null
        var strong = true
        for (t in tokens) {
            val kw = KEYWORDS[t]
            when {
                kw != null -> {
                    // "back next": campuran, bukan satu tombol. Submit+Finish ("Submit and finish") satu tombol terminal.
                    if (type != null && type != kw) {
                        val bothTerminal = type.isTerminal && kw.isTerminal
                        if (!bothTerminal) return null
                        type = NavigationType.SUBMIT
                    } else type = kw
                }
                t in STRONG_FILLER -> Unit
                t in WEAK_FILLER -> strong = false
                else -> return null // kata lain: kemungkinan teks biasa
            }
        }
        return type?.let { Match(it, norm, strong) }
    }
}

/**
 * Stage 14: mesin deteksi. Menerima [NavScreenSnapshot] (kandidat dari Accessibility/OCR Stage 11) dan
 * menghasilkan [NavigationDetectionResult]. Tidak mengklik, tidak mengubah apa pun, tidak menyimpan state.
 *
 * Bukan hanya teks: teks adalah satu sinyal di antara jenis elemen (Button/clickable), ukuran dan
 * posisi bounds, status enabled, visibilitas, dan konteks layar (indikator "Soal 3 dari 10").
 * Teks yang bukan elemen interaktif tidak pernah menjadi tombol navigasi.
 */
object NavigationDetector {

    // ------------------------------------------------------------ Parameter (diuji, bukan angka sakti)
    private const val MIN_ACCEPT = 0.45
    /** Minimal keyakinan elemen primer agar status FOUND (di bawahnya NEEDS_REVIEW). */
    const val FOUND_THRESHOLD = 0.60
    /** Kandidat dalam selisih ini dari yang teratas dianggap bersaing -> AMBIGUOUS. */
    const val AMBIGUITY_MARGIN = 0.15
    private const val OCR_ONLY_CAP = 0.55
    private const val NO_BOUNDS_CAP = 0.50
    private const val MIN_OCR_CONFIDENCE = 0.60
    private const val MAX_AREA_FRACTION = 0.40
    private const val MAX_HEIGHT_FRACTION = 0.25

    private enum class Kind { BUTTON, CLICKABLE, OCR_LINE, REJECT_TEXT, REJECT_WIDGET }

    private val NON_NAV_WIDGETS = listOf("edittext", "checkbox", "radiobutton", "switch", "checkedtextview",
        "togglebutton", "seekbar", "spinner", "progressbar")

    private class Scored(
        val type: NavigationType,
        val norm: String,
        val label: String,
        val bounds: NavBounds?,
        val source: NavigationSource,
        val visible: Boolean,
        val enabled: Boolean,
        val enabledKnown: Boolean,
        val confidence: Double,
        val kind: Kind
    )

    internal class Progress(val current: Int, val total: Int) {
        val isLast: Boolean get() = current == total
    }

    fun detect(
        snapshot: NavScreenSnapshot,
        nowMs: Long,
        previous: NavigationDetectionResult? = null
    ): NavigationDetectionResult {
        val notes = ArrayList<String>()
        var plainText = 0
        var unknownLabel = 0
        var invisible = 0
        var noBounds = 0

        val scored = ArrayList<Scored>()
        for (c in snapshot.candidates) {
            val match = NavigationLabels.classify(c.label)
            if (match == null) { if (!c.label.isNullOrBlank()) unknownLabel++; continue }
            if (!c.isVisible) { invisible++; continue }
            val kind = kindOf(c)
            if (kind == Kind.REJECT_TEXT) { plainText++; continue }
            if (kind == Kind.REJECT_WIDGET) continue
            val s = score(c, match, kind, snapshot)
            if (s == null) continue
            if (s.bounds == null) noBounds++
            scored.add(s)
        }
        if (plainText > 0) notes.add("plain_text_ignored:$plainText")
        if (invisible > 0) notes.add("invisible_ignored:$invisible")
        if (noBounds > 0) notes.add("no_bounds:$noBounds")

        val elements = mergeSources(dedupe(scored))
            .sortedByDescending { it.confidence }
            .map { toElement(it) }

        val progress = findProgress(snapshot.screenTexts)
        val fingerprint = fingerprint(elements, progress)
        val changed = previous != null && previous.screenFingerprint.isNotEmpty() && previous.screenFingerprint != fingerprint

        fun result(
            status: NavigationDetectionStatus, primary: NavigationElement?, review: Boolean,
            list: List<NavigationElement> = elements, vararg extra: String
        ) = NavigationDetectionResult(list, primary, status, nowMs, review, fingerprint, changed, notes + extra)

        val forward = elements.filter { it.navigationType.isForward }
        if (forward.isEmpty()) {
            val only = if (elements.isNotEmpty()) "only_backward" else if (unknownLabel > 0) "unrecognized_labels" else "no_candidates"
            return result(NavigationDetectionStatus.NOT_FOUND, null, false, elements, only)
        }

        val usable = forward.filter { !it.enabledKnown || it.isEnabled }
        if (usable.isEmpty()) {
            return result(NavigationDetectionStatus.DISABLED, null, false, elements, "all_forward_disabled")
        }

        // Tanpa indikator halaman, tombol "soal berikutnya" dan tombol kirim/selesai bisa hadir bersamaan: yang
        // memajukan soal diutamakan; kirim/selesai tidak boleh menang hanya karena skornya sedikit lebih tinggi.
        val mixedGroups = progress == null && usable.any { it.navigationType.isAdvance } && usable.any { it.navigationType.isTerminal }
        fun bias(e: NavigationElement): Double {
            var b = contextBias(e.navigationType, progress)
            if (mixedGroups) b += if (e.navigationType.isAdvance) 0.10 else -0.20
            return b
        }
        val ranked = usable.sortedByDescending { it.confidence + bias(it) }
        val top = ranked[0]
        val topScore = top.confidence + bias(top)
        val rivals = ranked.drop(1).filter { it.confidence + bias(it) >= topScore - AMBIGUITY_MARGIN }
        if (rivals.isNotEmpty()) {
            val flagged = (listOf(top) + rivals).toSet()
            val marked = elements.map { if (it in flagged) it.copy(needsReview = true) else it }
            return result(NavigationDetectionStatus.AMBIGUOUS, null, true, marked, "ambiguous:${flagged.size}")
        }

        if (top.bounds == null) {
            val marked = elements.map { if (it == top) it.copy(needsReview = true) else it }
            return result(NavigationDetectionStatus.NEEDS_REVIEW, null, true, marked, "primary_without_bounds")
        }
        if (top.confidence < FOUND_THRESHOLD) {
            val marked = elements.map { if (it == top) it.copy(needsReview = true) else it }
            val why = if (top.source == NavigationSource.OCR) "ocr_only_unverified" else "low_confidence"
            return result(NavigationDetectionStatus.NEEDS_REVIEW, null, true, marked, why)
        }
        return result(NavigationDetectionStatus.FOUND, top, false)
    }

    // ------------------------------------------------------------ Klasifikasi & skor

    private fun kindOf(c: NavCandidate): Kind {
        if (c.source == NavigationSource.OCR) return Kind.OCR_LINE
        val cls = c.className?.lowercase(Locale.ROOT).orEmpty()
        if (NON_NAV_WIDGETS.any { cls.contains(it) }) return Kind.REJECT_WIDGET
        if (cls.contains("button")) return Kind.BUTTON
        if (c.isClickable) return Kind.CLICKABLE
        return Kind.REJECT_TEXT // teks biasa yang kebetulan berbunyi "Next"
    }

    private fun score(c: NavCandidate, m: NavigationLabels.Match, kind: Kind, snap: NavScreenSnapshot): Scored? {
        var s = if (m.strong) 0.40 else 0.25
        s += when (kind) { Kind.BUTTON -> 0.35; Kind.CLICKABLE -> 0.25; else -> 0.05 }

        val b = c.bounds?.takeIf { it.isValid }
        val sw = snap.screenWidth
        val sh = snap.screenHeight
        if (kind == Kind.OCR_LINE) {
            val conf = c.ocrConfidence
            if (conf != null && conf < MIN_OCR_CONFIDENCE) return null
            if (!m.strong) return null // OCR hanya diterima untuk label yang kuat
            if (conf != null) s += if (conf >= 0.9) 0.10 else if (conf >= 0.75) 0.05 else 0.0
        }
        if (b != null && sw > 0 && sh > 0) {
            val areaFrac = b.area.toDouble() / (sw.toDouble() * sh.toDouble())
            val heightFrac = b.height.toDouble() / sh.toDouble()
            if (areaFrac > MAX_AREA_FRACTION || heightFrac > MAX_HEIGHT_FRACTION) {
                s -= 0.30 // terlalu besar untuk tombol: kemungkinan kontainer
            } else {
                s += 0.10
                val lower = b.centerY >= sh / 2
                val topLeft = b.centerY <= sh * 0.15 && b.centerX <= sw * 0.35
                if (m.type.isForward && lower) s += 0.10
                if (m.type == NavigationType.PREVIOUS && (lower || topLeft)) s += 0.10
            }
        }
        // Hubungan dengan halaman aktif: tombol maju yang berada DI ATAS isi soal (header/toolbar) kemungkinan
        // bukan tombol soal berikutnya; yang berada di bawah/sejajar isi soal sedikit diutamakan.
        val content = snap.contentBounds?.takeIf { it.isValid }
        if (b != null && content != null && m.type.isForward) {
            if (b.centerY < content.top) s -= 0.20 else if (b.centerY >= content.bottom - content.height / 4) s += 0.05
        }
        if (b == null) s = minOf(s, NO_BOUNDS_CAP)
        if (kind == Kind.OCR_LINE) s = minOf(s, OCR_ONLY_CAP)
        s = s.coerceIn(0.0, 1.0)
        if (s < MIN_ACCEPT) return null
        return Scored(m.type, m.normalized, c.label.orEmpty().trim(), b, c.source, c.isVisible, c.isEnabled, c.enabledKnown, s, kind)
    }

    /** Konteks halaman: soal terakhir -> Submit/Finish diutamakan; soal biasa -> Next/Continue. */
    private fun contextBias(type: NavigationType, p: Progress?): Double {
        if (p == null) return 0.0
        return if (p.isLast) when (type) {
            NavigationType.SUBMIT, NavigationType.FINISH -> 0.15
            NavigationType.NEXT -> -0.25
            NavigationType.CONTINUE -> -0.10
            else -> 0.0
        } else when (type) {
            NavigationType.NEXT, NavigationType.CONTINUE -> 0.10
            NavigationType.SUBMIT, NavigationType.FINISH -> -0.25
            else -> 0.0
        }
    }

    private val PROGRESS_WORD = Regex("(?i)\\b(?:soal|question|pertanyaan|no|nomor|halaman|page|slide|step|langkah|q)\\.?\\s*(\\d{1,3})\\s*(?:dari|of|/)\\s*(\\d{1,3})\\b")
    private val PROGRESS_BARE = Regex("(?i)^\\s*(\\d{1,3})\\s*(?:dari|of)\\s*(\\d{1,3})\\s*$")

    internal fun findProgress(texts: List<String>): Progress? {
        for (t in texts) {
            val m = PROGRESS_WORD.find(t) ?: PROGRESS_BARE.find(t) ?: continue
            val cur = m.groupValues[1].toIntOrNull() ?: continue
            val tot = m.groupValues[2].toIntOrNull() ?: continue
            if (cur in 1..tot && tot <= 500) return Progress(cur, tot)
        }
        return null
    }

    // ------------------------------------------------------------ Dedup & merge

    private fun sameElement(a: Scored, b: Scored): Boolean {
        if (a.type != b.type) return false
        val ab = a.bounds
        val bb = b.bounds
        if (ab == null || bb == null) return ab == null && bb == null && a.source == b.source
        if (ab.iou(bb) >= 0.5) return true
        val aInB = bb.left <= ab.centerX && ab.centerX <= bb.right && bb.top <= ab.centerY && ab.centerY <= bb.bottom
        val bInA = ab.left <= bb.centerX && bb.centerX <= ab.right && ab.top <= bb.centerY && bb.centerY <= ab.bottom
        return aInB || bInA
    }

    /** Hapus duplikat dalam satu sumber (induk/anak, node ganda WebView). Yang skornya tertinggi dipertahankan. */
    private fun dedupe(list: List<Scored>): List<Scored> {
        val kept = ArrayList<Scored>()
        for (s in list.sortedByDescending { it.confidence }) {
            if (kept.none { it.source == s.source && sameElement(it, s) }) kept.add(s)
        }
        return kept
    }

    /** Elemen Accessibility dan OCR yang sama digabung (source BOTH, keyakinan naik); data Accessibility dipakai. */
    private fun mergeSources(list: List<Scored>): List<Scored> {
        val a11y = list.filter { it.source == NavigationSource.ACCESSIBILITY }
        val ocr = list.filter { it.source == NavigationSource.OCR }.toMutableList()
        val out = ArrayList<Scored>()
        for (a in a11y) {
            val twin = ocr.firstOrNull { sameElement(a, it) }
            if (twin != null) {
                ocr.remove(twin)
                out.add(Scored(a.type, a.norm, a.label, a.bounds, NavigationSource.BOTH, a.visible, a.enabled, a.enabledKnown,
                    minOf(0.98, a.confidence + 0.05), a.kind))
            } else out.add(a)
        }
        out.addAll(ocr)
        return out
    }

    private fun toElement(s: Scored): NavigationElement = NavigationElement(
        elementId = elementId(s),
        label = s.label,
        navigationType = s.type,
        bounds = s.bounds,
        source = s.source,
        isVisible = s.visible,
        isEnabled = s.enabled,
        confidence = Math.round(s.confidence * 100.0) / 100.0,
        enabledKnown = s.enabledKnown
    )

    // ------------------------------------------------------------ ID & fingerprint

    private fun q(v: Int) = Math.floorDiv(v, 16)

    private fun elementId(s: Scored): String {
        val b = s.bounds
        val key = "${s.type}|${s.norm}|" + (if (b == null) "nb" else "${q(b.left)},${q(b.top)},${q(b.right)},${q(b.bottom)}")
        return "nav_${s.type.name.lowercase(Locale.ROOT)}_${fnv(key)}"
    }

    private fun fingerprint(elements: List<NavigationElement>, p: Progress?): String {
        val parts = elements.map { e ->
            val b = e.bounds
            "${e.navigationType}:${NavigationLabels.normalize(e.label)}:" + (if (b == null) "nb" else "${q(b.left)},${q(b.top)},${q(b.right)},${q(b.bottom)}") +
                ":${e.isEnabled}"
        }.sorted().toMutableList()
        if (p != null) parts.add("p${p.current}/${p.total}")
        return fnv(parts.joinToString("|"))
    }

    /** FNV-1a 64-bit, heks. Stabil antar proses (tidak memakai hashCode yang bisa berubah). */
    private fun fnv(s: String): String {
        var h = -0x340d631b7bdddcdbL
        for (ch in s) { h = h xor ch.code.toLong(); h *= 0x100000001b3L }
        return java.lang.Long.toHexString(h)
    }
}
