package com.ilham.floatingbrowser

/**
 * Stage 16: logika validasi & verifikasi UI Interaction. Kotlin murni (tanpa android.*), tanpa state, tanpa aksi:
 * semua fungsi hanya memutuskan berdasarkan [UiScreenSnapshot] yang diberikan. Pengiriman klik dan pembacaan
 * layar dilakukan oleh [UiActionController] lewat [UiClicker] / [UiScreenReader].
 *
 * Prinsip: tidak pernah menebak. Setiap keraguan menjadi gagal atau NEEDS_REVIEW, bukan klik.
 */

/** Alat teks bersama. Memakai normalisasi Stage 15 ([AnswerText]) agar konsisten dengan pencocokan jawaban. */
internal object UiText {
    fun norm(s: String?): String = AnswerText.normalize(s)

    /** Sidik jari isi layar: teks ternormalisasi digabung. Dipakai untuk mendeteksi perubahan halaman. */
    fun screenKey(snap: UiScreenSnapshot): String = norm(snap.texts.joinToString(" "))

    /**
     * Apakah teks pertanyaan tampak di layar. null = tidak dapat ditentukan (teks pertanyaan kosong).
     * Hanya awal pertanyaan (<= 80 karakter ternormalisasi) yang dibandingkan agar tahan terhadap pemotongan baris.
     */
    fun questionPresent(snap: UiScreenSnapshot, questionText: String): Boolean? {
        val q = norm(questionText)
        if (q.isEmpty()) return null
        val prefix = if (q.length > 80) q.substring(0, 80).trim() else q
        return screenKey(snap).contains(prefix)
    }
}

/** Hasil mencari satu opsi pada layar. */
sealed class OptionLocation {
    class Found(val node: UiNode) : OptionLocation()
    object NotFound : OptionLocation()
    object Ambiguous : OptionLocation()
}

object OptionLocator {

    /**
     * Stage 17.6: kontrol (node yang diklik) tiap opsi pada layar, hasil [OptionControlAssociator] (node opsi langsung,
     * kontrol sebaris, atau rail tombol berlabel). Opsi yang tidak ditemukan / ambigu tidak ikut.
     */
    fun locateAll(question: ParsedQuestion, snap: UiScreenSnapshot): Map<String, UiNode> =
        locateAll(question, OptionControlAssociator.associate(question, snap))

    fun locateAll(question: ParsedQuestion, assoc: OptionAssociation): Map<String, UiNode> {
        val out = LinkedHashMap<String, UiNode>()
        for (o in question.options) (assoc.locationOf(o.optionId) as? OptionLocation.Found)?.let { out[o.optionId] = it.node }
        return out
    }

    /** True bila setidaknya [fraction] dari opsi soal masih ditemukan di [snap]. */
    fun enoughPresent(question: ParsedQuestion, snap: UiScreenSnapshot, fraction: Double): Boolean =
        enoughPresent(question, OptionControlAssociator.associate(question, snap), fraction)

    fun enoughPresent(question: ParsedQuestion, assoc: OptionAssociation, fraction: Double): Boolean {
        val n = question.options.size
        if (n == 0) return false
        val found = question.options.count { assoc.locationOf(it.optionId) !is OptionLocation.NotFound }
        return found >= Math.ceil(n * fraction).toInt()
    }

    /** Stage 17.6: lokasi kontrol satu opsi menurut asosiasi soal aktif. Pengganti pencarian berdasarkan huruf saja. */
    fun locate(question: ParsedQuestion, option: AnswerOption, snap: UiScreenSnapshot): OptionLocation =
        OptionControlAssociator.associate(question, snap).locationOf(option.optionId)

    /** Teks node cocok dengan opsi: sama persis (ternormalisasi) dengan teks opsi, atau "label teks". Tidak longgar. */
    private fun matches(nodeNorm: String, optNorm: String, labelNorm: String): Boolean {
        if (nodeNorm.isEmpty() || optNorm.isEmpty()) return false
        if (nodeNorm == optNorm) return true
        return labelNorm.isNotEmpty() && nodeNorm == "$labelNorm $optNorm"
    }

    private fun sameElement(a: NavBounds?, b: NavBounds?): Boolean {
        if (a == null || b == null || !a.isValid || !b.isValid) return false
        if (a.iou(b) >= 0.5) return true
        val inter = a.intersectionArea(b)
        val smaller = minOf(a.area, b.area)
        return smaller > 0 && inter.toDouble() >= 0.9 * smaller.toDouble()
    }

    /** Pencarian lama (Stage 16/17.5B): node interaktif yang teksnya sama dengan opsi. Tetap ada sebagai tahap pertama asosiasi. */
    fun locate(option: AnswerOption, snap: UiScreenSnapshot): OptionLocation = locateDirect(option, snap)

    fun locateDirect(option: AnswerOption, snap: UiScreenSnapshot): OptionLocation {
        val optNorm = UiText.norm(option.optionText)
        val labelNorm = UiText.norm(option.optionLabel)
        val hits = snap.nodes.filter { matches(UiText.norm(it.text), optNorm, labelNorm) }
        if (hits.isEmpty()) return OptionLocation.NotFound

        // Kelompokkan node yang menunjuk elemen yang sama (induk clickable + anak berteks): bukan ambigu.
        val groups = ArrayList<MutableList<UiNode>>()
        for (n in hits) {
            val g = groups.firstOrNull { grp -> grp.any { sameElement(it.bounds, n.bounds) } }
            if (g != null) g.add(n) else groups.add(mutableListOf(n))
        }
        if (groups.size > 1) return OptionLocation.Ambiguous
        val g = groups[0]
        val rep = g.filter { it.isClickable }.maxByOrNull { it.bounds?.area ?: 0L }
            ?: g.maxByOrNull { it.bounds?.area ?: 0L }!!
        return OptionLocation.Found(rep.copy(
            isSelected = g.any { it.isSelected },
            isCheckable = g.any { it.isCheckable },
            isEnabled = g.all { it.isEnabled },
            isVisible = g.any { it.isVisible }
        ))
    }
}

// ------------------------------------------------------------------------------------------------ Answer selection

sealed class Gate {
    class Ok(val option: AnswerOption) : Gate()
    class Stop(val status: UiInteractionStatus, val reason: UiReason) : Gate()
}

sealed class Located {
    class Ok(val node: UiNode, val signature: String = "", val method: AssociationMethod? = null) : Located()
    class Stop(val status: UiInteractionStatus, val reason: UiReason) : Located()
}

/** Prasyarat dan validasi target sebelum satu opsi boleh diklik. */
class AnswerSelectionHandler(private val cfg: UiInteractionConfig) {

    /** Validasi hasil Answer Matching terhadap pertanyaan aktif. Tidak membaca layar. */
    fun prepare(question: ParsedQuestion, match: AnswerMatchResult?, activeQuestionId: String?, nowMs: Long): Gate {
        if (match == null) return Gate.Stop(UiInteractionStatus.FAILED, UiReason.NO_DECISION)
        if (match.questionId != question.questionId) return Gate.Stop(UiInteractionStatus.FAILED, UiReason.QUESTION_MISMATCH)
        if (activeQuestionId != question.questionId) return Gate.Stop(UiInteractionStatus.FAILED, UiReason.QUESTION_NOT_ACTIVE)
        // Stage 17.5B: hasil pencocokan hanya sah untuk isi soal yang sama (teks soal + opsi).
        if (match.questionFingerprint.isNotEmpty() && match.questionFingerprint != question.fingerprint) {
            return Gate.Stop(UiInteractionStatus.FAILED, UiReason.OPTIONS_CHANGED)
        }
        if (match.matchStatus != AnswerMatchStatus.MATCHED) {
            // AMBIGUOUS / NEEDS_REVIEW: butuh manusia. Lainnya: tidak ada jawaban yang dapat dipakai.
            val review = match.matchStatus == AnswerMatchStatus.AMBIGUOUS || match.matchStatus == AnswerMatchStatus.NEEDS_REVIEW
            return Gate.Stop(if (review) UiInteractionStatus.NEEDS_REVIEW else UiInteractionStatus.FAILED, UiReason.NOT_MATCHED)
        }
        if (question.parsingStatus != ParsingStatus.VALID) return Gate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.PARSE_NOT_VALID)
        val age = nowMs - match.timestamp
        if (age < 0 || age > cfg.maxAnswerAgeMs) return Gate.Stop(UiInteractionStatus.FAILED, UiReason.ANSWER_STALE)
        val id = match.matchedOptionId ?: return Gate.Stop(UiInteractionStatus.FAILED, UiReason.OPTION_NOT_IN_QUESTION)
        val option = question.options.firstOrNull { it.optionId == id }
            ?: return Gate.Stop(UiInteractionStatus.FAILED, UiReason.OPTION_NOT_IN_QUESTION)
        if (match.matchedOptionLabel != null && match.matchedOptionLabel != option.optionLabel) {
            return Gate.Stop(UiInteractionStatus.FAILED, UiReason.OPTION_NOT_IN_QUESTION)
        }
        return Gate.Ok(option)
    }

    /** Cari opsi pada tampilan [snap] dan pastikan layak diklik (terlihat, aktif, bounds valid, tidak ambigu). */
    fun locate(question: ParsedQuestion, option: AnswerOption, snap: UiScreenSnapshot, nowMs: Long): Located {
        val age = nowMs - snap.timestamp
        if (age < 0 || age > cfg.maxSnapshotAgeMs) return Located.Stop(UiInteractionStatus.FAILED, UiReason.SNAPSHOT_STALE)
        when (UiText.questionPresent(snap, question.questionText)) {
            false -> return Located.Stop(UiInteractionStatus.FAILED, UiReason.QUESTION_NOT_ON_SCREEN)
            null -> return Located.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.QUESTION_NOT_ON_SCREEN)
            true -> Unit
        }
        // Stage 17.6: kontrol yang diklik berasal dari ASOSIASI opsi -> kontrol (bukan pencarian huruf jawaban semata).
        val assoc = OptionControlAssociator.associate(question, snap)
        if (!assoc.isValidFor(question)) return Located.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.ASSOCIATION_CHANGED)
        // Stage 17.5B: sebagian besar opsi soal harus masih ada di layar; bila tidak, opsi sudah berganti.
        if (!OptionLocator.enoughPresent(question, assoc, cfg.minOptionsPresentFraction)) {
            return Located.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.OPTIONS_CHANGED)
        }
        val node = when (val loc = assoc.locationOf(option.optionId)) {
            is OptionLocation.NotFound -> return Located.Stop(UiInteractionStatus.FAILED, UiReason.OPTION_NOT_FOUND)
            is OptionLocation.Ambiguous -> {
                val b = assoc.bindingOf(option.optionId)
                val direct = b == null || b.note == "direct_ambiguous"
                return Located.Stop(UiInteractionStatus.NEEDS_REVIEW, if (direct) UiReason.OPTION_AMBIGUOUS else UiReason.ASSOCIATION_UNCERTAIN)
            }
            is OptionLocation.Found -> loc.node
        }
        if (!node.isVisible) return Located.Stop(UiInteractionStatus.FAILED, UiReason.TARGET_INVISIBLE)
        if (!node.isEnabled) return Located.Stop(UiInteractionStatus.FAILED, UiReason.TARGET_DISABLED)
        if (!boundsOk(node.bounds, snap)) return Located.Stop(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)
        return Located.Ok(node, assoc.signature, assoc.bindingOf(option.optionId)?.method)
    }

    /** True bila [b] valid dan pusatnya berada di dalam layar. Layar 0x0 (tak diketahui) hanya memeriksa validitas. */
    internal fun boundsOk(b: NavBounds?, snap: UiScreenSnapshot): Boolean {
        if (b == null || !b.isValid) return false
        if (snap.screenWidth > 0 && (b.centerX < 0 || b.centerX >= snap.screenWidth)) return false
        if (snap.screenHeight > 0 && (b.centerY < 0 || b.centerY >= snap.screenHeight)) return false
        return true
    }

    /** Pembacaan kedua tepat sebelum klik: target harus sama dan tidak bergeser. Null bila stabil, atau alasan. */
    fun stable(first: UiNode, second: UiNode): UiReason? {
        if (UiText.norm(first.text) != UiText.norm(second.text)) return UiReason.SCREEN_CHANGED
        val a = first.bounds
        val b = second.bounds
        if (a == null || b == null || a.iou(b) < cfg.boundsStableIou) return UiReason.SCREEN_CHANGED
        return null
    }
}

// ------------------------------------------------------------------------------------------------ Selection verification

class SelectionVerdict private constructor(
    val kind: Kind,
    val status: UiInteractionStatus,
    val reason: UiReason?,
    val notes: List<String>
) {
    enum class Kind {
        /** Terkonfirmasi pada tampilan terbaru. */
        CONFIRMED,
        /** Belum terkonfirmasi; boleh dicoba lagi. Bila waktu habis, [status]/[reason] berlaku. */
        NOT_YET,
        /** Final: tidak berhasil / tidak dapat dipastikan. */
        FINAL
    }

    companion object {
        fun confirmed(vararg notes: String) = SelectionVerdict(Kind.CONFIRMED, UiInteractionStatus.SELECTED, null, notes.toList())
        fun notYet(ifTimeout: UiInteractionStatus, reason: UiReason, vararg notes: String) =
            SelectionVerdict(Kind.NOT_YET, ifTimeout, reason, notes.toList())
        fun fin(status: UiInteractionStatus, reason: UiReason, vararg notes: String) =
            SelectionVerdict(Kind.FINAL, status, reason, notes.toList())
    }
}

class SelectionVerifier {

    /**
     * Verifikasi pilihan pada [snap]. [minTimestamp] = waktu klik; snapshot yang diambil sebelum klik tidak
     * dianggap bukti (null/0 bila tidak ada klik).
     */
    fun verify(question: ParsedQuestion, target: AnswerOption, snap: UiScreenSnapshot, minTimestamp: Long): SelectionVerdict {
        if (snap.timestamp <= minTimestamp) return SelectionVerdict.notYet(UiInteractionStatus.FAILED, UiReason.SNAPSHOT_STALE)

        when (UiText.questionPresent(snap, question.questionText)) {
            true -> Unit
            // Halaman sudah berpindah atau berubah: pilihan tidak dapat dipastikan pada pertanyaan yang sama.
            false -> return SelectionVerdict.fin(UiInteractionStatus.NEEDS_REVIEW, UiReason.SCREEN_CHANGED, "question_gone")
            null -> return SelectionVerdict.fin(UiInteractionStatus.NEEDS_REVIEW, UiReason.QUESTION_NOT_ON_SCREEN)
        }

        if (!OptionLocator.enoughPresent(question, snap, 0.5)) {
            return SelectionVerdict.fin(UiInteractionStatus.NEEDS_REVIEW, UiReason.OPTIONS_CHANGED)
        }
        val assoc = OptionControlAssociator.associate(question, snap)
        val nodes = LinkedHashMap<String, UiNode?>()
        for (o in question.options) {
            when (val loc = assoc.locationOf(o.optionId)) {
                is OptionLocation.Found -> { nodes[o.optionId] = loc.node }
                is OptionLocation.NotFound -> { nodes[o.optionId] = null }
                is OptionLocation.Ambiguous -> {
                    if (o.optionId == target.optionId) {
                        return SelectionVerdict.fin(UiInteractionStatus.NEEDS_REVIEW, UiReason.OPTION_AMBIGUOUS)
                    }
                    nodes[o.optionId] = null
                }
            }
        }
        val targetNode = nodes[target.optionId]
            ?: return SelectionVerdict.fin(UiInteractionStatus.NEEDS_REVIEW, UiReason.OPTION_NOT_FOUND, "target_gone")

        val othersSelected = nodes.filter { it.key != target.optionId && it.value?.isSelected == true }.keys.toMutableList()
        // Stage 17.6: kontrol jawaban yang tidak terpetakan ke opsi mana pun (mis. tombol E) ikut terpilih -> bukan pilihan bersih.
        if (assoc.unmappedSelected) othersSelected.add("unmapped_control")
        val exposed = nodes.values.any { it != null && (it.isCheckable || it.isSelected) }

        if (targetNode.isSelected) {
            if (othersSelected.isEmpty()) return SelectionVerdict.confirmed()
            // Target terpilih tetapi ada opsi lain ikut terpilih (UI bisa belum memperbarui status radio).
            return SelectionVerdict.notYet(UiInteractionStatus.FAILED, UiReason.MULTIPLE_SELECTED, "also=$othersSelected")
        }
        if (othersSelected.isNotEmpty()) {
            return SelectionVerdict.notYet(UiInteractionStatus.FAILED, UiReason.WRONG_OPTION_SELECTED, "selected=$othersSelected")
        }
        return if (exposed) SelectionVerdict.notYet(UiInteractionStatus.FAILED, UiReason.SELECTION_NOT_CONFIRMED)
        else SelectionVerdict.notYet(UiInteractionStatus.NEEDS_REVIEW, UiReason.SELECTION_STATE_UNKNOWN, "state_not_exposed")
    }

    /** Stage 17.5B: True bila ada opsi SELAIN [target] yang sudah terpilih pada [snap]. */
    fun otherSelected(question: ParsedQuestion, target: AnswerOption, snap: UiScreenSnapshot): Boolean {
        val assoc = OptionControlAssociator.associate(question, snap)
        return assoc.unmappedSelected || question.options.any { o ->
            o.optionId != target.optionId && (assoc.locationOf(o.optionId) as? OptionLocation.Found)?.node?.isSelected == true
        }
    }

    /** True bila tidak ada opsi lain yang terpilih dan target sudah terpilih (dipakai untuk melewati klik ulang). */
    fun alreadySelected(question: ParsedQuestion, target: AnswerOption, snap: UiScreenSnapshot): Boolean {
        var targetSelected = false
        val assoc = OptionControlAssociator.associate(question, snap)
        if (assoc.unmappedSelected) return false
        for (o in question.options) {
            val loc = assoc.locationOf(o.optionId)
            if (loc !is OptionLocation.Found) continue
            if (o.optionId == target.optionId) targetSelected = loc.node.isSelected
            else if (loc.node.isSelected) return false
        }
        return targetSelected
    }
}

// ------------------------------------------------------------------------------------------------ Navigation

sealed class NavGate {
    class Ok(val element: NavigationElement, val detection: NavigationDetectionResult) : NavGate()
    class Stop(val status: UiInteractionStatus, val reason: UiReason, val notes: List<String> = emptyList()) : NavGate()
}

/** Memilih elemen navigasi yang aman diklik. Memakai mesin Stage 14 ([NavigationDetector]) pada tampilan TERBARU. */
class NavigationActionHandler(private val cfg: UiInteractionConfig) {

    /**
     * @param question soal aktif (Stage 17.5B). Bila ada: node yang sebenarnya adalah OPSI soal (mis. opsi berbunyi
     * "Selesai") tidak pernah menjadi kandidat navigasi, dan gabungan bounds opsi menjadi [NavScreenSnapshot.contentBounds].
     */
    internal fun toNavSnapshot(snap: UiScreenSnapshot, question: ParsedQuestion? = null): NavScreenSnapshot {
        // Stage 17.6: semua kontrol jawaban (terpetakan maupun tidak, mis. tombol E) bukan kandidat navigasi.
        val optionNodes = if (question != null) OptionControlAssociator.associate(question, snap).allControlNodes() else emptyList()
        fun overlapsOption(n: UiNode): Boolean {
            val b = n.bounds?.takeIf { it.isValid } ?: return false
            return optionNodes.any { o ->
                val ob = o.bounds?.takeIf { it.isValid } ?: return@any false
                ob.iou(b) >= 0.5 || ob.intersectionArea(b) >= 0.9 * minOf(ob.area, b.area).toDouble()
            }
        }
        var content: NavBounds? = null
        for (o in optionNodes) {
            val b = o.bounds?.takeIf { it.isValid } ?: continue
            content = content?.let { NavBounds(minOf(it.left, b.left), minOf(it.top, b.top), maxOf(it.right, b.right), maxOf(it.bottom, b.bottom)) } ?: b
        }
        val cands = snap.nodes.filter { NavigationLabels.classify(it.text) != null && !overlapsOption(it) }.map {
            NavCandidate(
                label = it.text, bounds = it.bounds, source = NavigationSource.ACCESSIBILITY, className = it.className,
                isClickable = it.isClickable, isEnabled = it.isEnabled, enabledKnown = true, isVisible = it.isVisible
            )
        }
        return NavScreenSnapshot(cands, snap.texts.filter { it.length <= 80 }, snap.screenWidth, snap.screenHeight, content)
    }

    /**
     * @param stored hasil Stage 14 terakhir dari [NavigationStore] (boleh null / basi). Bila segar dan memiliki elemen
     * utama, jenisnya harus sama dengan hasil deteksi terbaru; selisih berarti halaman berubah -> NEEDS_REVIEW.
     */
    fun locate(snap: UiScreenSnapshot, stored: NavigationDetectionResult?, nowMs: Long, question: ParsedQuestion? = null): NavGate {
        val age = nowMs - snap.timestamp
        if (age < 0 || age > cfg.maxSnapshotAgeMs) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.SNAPSHOT_STALE)
        val det = NavigationDetector.detect(toNavSnapshot(snap, question), nowMs, stored)
        val el = det.primaryNavigation
        when (det.detectionStatus) {
            NavigationDetectionStatus.FOUND -> Unit
            NavigationDetectionStatus.NOT_FOUND -> return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.NAV_NOT_FOUND, det.notes)
            NavigationDetectionStatus.DISABLED -> return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.NAV_DISABLED, det.notes)
            NavigationDetectionStatus.AMBIGUOUS -> return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_AMBIGUOUS, det.notes)
            NavigationDetectionStatus.NEEDS_REVIEW -> return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_NEEDS_REVIEW, det.notes)
            NavigationDetectionStatus.UNAVAILABLE, NavigationDetectionStatus.FAILED ->
                return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.SCREEN_UNAVAILABLE, det.notes)
        }
        if (el == null || det.needsReview || el.needsReview) return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_NEEDS_REVIEW, det.notes)
        if (el.navigationType == NavigationType.PREVIOUS) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.NAV_NOT_FOUND, listOf("backward_only"))
        val safe = el.navigationType == NavigationType.NEXT || el.navigationType == NavigationType.CONTINUE
        if (!safe && !cfg.allowSubmitFinish) return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_UNSAFE_TYPE, listOf(el.navigationType.name))
        if (!el.isVisible || !el.enabledKnown) return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_UNKNOWN_ENABLED)
        if (!el.isEnabled) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.NAV_DISABLED)
        val b = el.bounds
        if (b == null || !b.isValid) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)
        if (snap.screenWidth > 0 && (b.centerX < 0 || b.centerX >= snap.screenWidth)) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)
        if (snap.screenHeight > 0 && (b.centerY < 0 || b.centerY >= snap.screenHeight)) return NavGate.Stop(UiInteractionStatus.FAILED, UiReason.BOUNDS_INVALID)

        // Hasil Stage 14 yang masih segar harus sejalan; bila tidak, halaman berubah sejak deteksi itu.
        val sp = stored?.takeIf { nowMs - it.timestamp in 0..NavigationStore.DEFAULT_MAX_AGE_MS }?.primaryNavigation
        if (sp != null) {
            val sb = sp.bounds
            val sameType = sp.navigationType == el.navigationType
            val sameSpot = sb != null && sb.isValid && sb.iou(b) >= 0.5
            if (!sameType || !sameSpot) return NavGate.Stop(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_CHANGED, listOf("stored=${sp.elementId}", "now=${el.elementId}"))
        }
        return NavGate.Ok(el, det)
    }

    /** Pembacaan kedua tepat sebelum klik: elemen harus sama jenis, label, dan posisinya stabil. */
    fun stable(first: NavigationElement, second: NavigationElement): UiReason? {
        if (first.navigationType != second.navigationType) return UiReason.SCREEN_CHANGED
        if (UiText.norm(first.label) != UiText.norm(second.label)) return UiReason.SCREEN_CHANGED
        val a = first.bounds
        val b = second.bounds
        if (a == null || b == null || a.iou(b) < cfg.boundsStableIou) return UiReason.SCREEN_CHANGED
        return null
    }
}

class NavigationVerdict private constructor(
    val kind: Kind,
    val status: UiInteractionStatus,
    val reason: UiReason?,
    val pageChanged: Boolean,
    val newQuestion: ParsedQuestion?
) {
    enum class Kind { CONFIRMED, NOT_YET }

    companion object {
        fun confirmed(q: ParsedQuestion) = NavigationVerdict(Kind.CONFIRMED, UiInteractionStatus.COMPLETED, null, true, q)
        fun notYet(ifTimeout: UiInteractionStatus, reason: UiReason, pageChanged: Boolean) =
            NavigationVerdict(Kind.NOT_YET, ifTimeout, reason, pageChanged, null)
    }
}

class NavigationVerifier {

    /**
     * Verifikasi hasil klik navigasi pada [snap]. Sukses hanya bila: snapshot lebih baru dari klik, pertanyaan lama
     * sudah tidak tampil (atau isi layar berubah bila tidak dapat ditentukan), dan sebuah pertanyaan BARU yang valid
     * terbaca. Klik yang "berhasil" menurut API tidak dihitung.
     */
    fun verify(old: ParsedQuestion, preKey: String, snap: UiScreenSnapshot, clickTs: Long, nowMs: Long): NavigationVerdict {
        if (snap.timestamp <= clickTs) return NavigationVerdict.notYet(UiInteractionStatus.FAILED, UiReason.SNAPSHOT_STALE, false)
        val present = UiText.questionPresent(snap, old.questionText)
        if (present == true) return NavigationVerdict.notYet(UiInteractionStatus.FAILED, UiReason.NAV_NOT_CONFIRMED, false)
        if (present == null && UiText.screenKey(snap) == preKey) return NavigationVerdict.notYet(UiInteractionStatus.FAILED, UiReason.NAV_NOT_CONFIRMED, false)

        val parsed = QuestionParser.parse(snap.texts.joinToString("\n"), nowMs, "ui-nav-$nowMs")
        if (parsed.isValid && UiText.norm(parsed.questionText) != UiText.norm(old.questionText)) return NavigationVerdict.confirmed(parsed)
        // Halaman berubah tetapi belum ada pertanyaan baru yang valid (masih memuat, atau halaman hasil/akhir).
        return NavigationVerdict.notYet(UiInteractionStatus.NEEDS_REVIEW, UiReason.NAV_NO_NEW_QUESTION, true)
    }
}
