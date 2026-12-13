package com.ilham.floatingbrowser

/**
 * Stage 17.6: Answer Control Detection + Option-to-Control Association. Kotlin murni (tanpa android.*), tanpa state.
 *
 * Tiga hal yang TIDAK boleh tercampur:
 *  1. Question Option  : isi pilihan jawaban yang dibaca [QuestionParser] (mis. "A. Daerah pertahanan ...").
 *  2. Answer Control   : elemen UI untuk memilih jawaban (tombol "A", "B", radio, baris yang dapat diklik).
 *  3. Navigation Control: Next / Submit / Finish (milik Stage 14, tidak pernah menjadi opsi maupun kontrol jawaban).
 *
 * Jumlah kontrol TIDAK menentukan jumlah opsi: soal 4 opsi dengan tombol A-E tetap 4 opsi; tombol E menjadi
 * "kontrol tak terpetakan" ([OptionAssociation.unmapped]) dan tidak pernah diklik.
 *
 * Urutan penentuan kontrol untuk satu opsi (berhenti pada yang pertama berhasil):
 *  a. DIRECT_NODE : node interaktif yang teksnya sama dengan isi opsi ("Jakarta" / "A. Jakarta") -> node itu sendiri.
 *  b. ROW_ALIGNED : teks opsi terpisah dari kontrol; kontrol berlabel yang SEBARIS dengan teks opsi (bounds),
 *                   label kontrol harus sama dengan label opsi (bila opsi berlabel). Bentrok label -> ambigu.
 *  c. LABEL_RAIL  : deretan tombol berlabel (A B C D E) yang terpisah dari teks. Hanya sah bila deretan itu
 *                   berurutan dari label pertama, tanpa label ganda, urutan baca sama dengan urutan label, tidak jauh
 *                   lebih besar dari jumlah opsi (mencegah navigator nomor soal dianggap kontrol), dan isi opsi memang
 *                   tampil di layar yang sama.
 * Bila tidak dapat dipastikan hasilnya Ambiguous / NotFound, dan pemanggil TIDAK boleh mengklik.
 */

/** Peran sebuah elemen UI pada layar soal. */
enum class ControlRole { ANSWER_CONTROL, NAVIGATION_CONTROL, OTHER }

enum class AssociationMethod { DIRECT_NODE, ROW_ALIGNED, LABEL_RAIL }

enum class AssociationStatus {
    /** Semua opsi soal terhubung ke satu kontrol yang pasti. */
    ASSOCIATED,
    /** Sebagian opsi terhubung. */
    PARTIAL,
    /** Ada opsi yang hubungannya meragukan dan tidak ada yang bisa dipastikan penuh. */
    AMBIGUOUS,
    /** Tidak ada opsi yang terhubung. */
    NONE
}

/** Satu kontrol jawaban berlabel polos ("A", "B", "1", "iv", "Opsi C"). [token] = bentuk kanonik label. */
class AnswerControl(val token: String, val node: UiNode)

/** Hasil asosiasi satu opsi. [method] null bila tidak terhubung. */
class OptionBinding(
    val optionId: String,
    val location: OptionLocation,
    val method: AssociationMethod?,
    val controlLabel: String?,
    val note: String? = null
)

/** Seluruh elemen interaktif layar menurut perannya. */
class ControlInventory(
    val answerControls: List<AnswerControl>,
    val navigationControls: List<UiNode>,
    val otherControls: List<UiNode>
)

/**
 * Hasil asosiasi untuk SATU soal pada SATU pembacaan layar. Terikat pada [questionId] + [fingerprint]: tidak sah
 * untuk soal lain (lihat [isValidFor]) dan tidak pernah disimpan lintas soal; pembacaan layar berikutnya selalu dihitung ulang.
 */
class OptionAssociation(
    val questionId: String,
    val fingerprint: String,
    val bindings: Map<String, OptionBinding>,
    val unmapped: List<AnswerControl>,
    val status: AssociationStatus,
    val notes: List<String>,
    /** Ringkasan hubungan (tanpa bounds) untuk membandingkan dua pembacaan berturut-turut. */
    val signature: String
) {
    fun locationOf(optionId: String): OptionLocation = bindings[optionId]?.location ?: OptionLocation.NotFound
    fun bindingOf(optionId: String): OptionBinding? = bindings[optionId]
    fun isValidFor(q: ParsedQuestion): Boolean = q.questionId == questionId && q.fingerprint == fingerprint

    /** Kontrol jawaban yang tidak dipetakan ke opsi mana pun (mis. tombol E pada soal 4 opsi) sudah terpilih. */
    val unmappedSelected: Boolean get() = unmapped.any { it.node.isSelected }

    /** Semua node yang berperan sebagai opsi / kontrol jawaban (terpetakan maupun tidak). */
    fun allControlNodes(): List<UiNode> {
        val out = ArrayList<UiNode>()
        for (b in bindings.values) (b.location as? OptionLocation.Found)?.let { out.add(it.node) }
        for (u in unmapped) out.add(u.node)
        return out
    }
}

/** Label kontrol polos: huruf tunggal, angka 1-2 digit, atau angka romawi, dengan/ tanpa tanda baca dan kata "Opsi". */
internal object ControlLabel {
    private val PREFIX = Regex("(?i)^(?:opsi|option|pilihan|choice|jawaban|answer)\\s+")
    private val VALID = Regex("^(?:[A-Za-z]|[0-9]{1,2}|[ivxIVX]{2,4})$")
    private val ROMAN = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")

    /** Token kanonik (huruf besar / angka tanpa nol di depan), atau null bila teks bukan label kontrol polos. */
    fun token(text: String?): String? {
        if (text == null) return null
        var t = text.trim()
        if (t.isEmpty() || t.length > 14) return null
        t = PREFIX.replace(t, "").trim().trim('(', ')', '[', ']', '.', ':', '-', '\u2013', ' ')
        if (!VALID.matches(t)) return null
        return if (t[0].isDigit()) t.toInt().toString() else t.uppercase()
    }

    /** Nomor urut token pada skema label soal ("A"/"a", "1", "I"/"i"); null bila token bukan bagian skema itu. */
    fun ordinal(token: String, scheme: String): Int? = when (scheme) {
        "A", "a" -> if (token.length == 1 && token[0] in 'A'..'Z') token[0] - 'A' + 1 else null
        "1" -> if (token.all { it.isDigit() }) token.toIntOrNull()?.takeIf { it in 1..20 } else null
        "I", "i" -> ROMAN.indexOf(token).let { if (it >= 0) it + 1 else null }
        else -> null
    }
}

/** Memilah node interaktif layar menjadi kontrol jawaban / kontrol navigasi / lainnya. */
object AnswerControlDetector {

    /**
     * @param scheme skema label soal ([ParsedQuestion.labelScheme]); null = terima semua label polos (opsi tanpa label).
     * Kontrol jawaban = node berlabel polos yang terlihat dengan bounds valid. Label navigasi (Next, Submit, ...) tidak
     * pernah menjadi kontrol jawaban. Node ganda pada elemen yang sama (induk + anak) digabung.
     */
    fun inventory(snap: UiScreenSnapshot, scheme: String?): ControlInventory {
        val answers = ArrayList<AnswerControl>()
        val navs = ArrayList<UiNode>()
        val others = ArrayList<UiNode>()
        for (n in snap.nodes) {
            if (NavigationLabels.classify(n.text) != null) { navs.add(n); continue }
            val tok = ControlLabel.token(n.text)
            val b = n.bounds
            val usable = tok != null && b != null && b.isValid && n.isVisible &&
                (scheme == null || ControlLabel.ordinal(tok, scheme) != null)
            if (!usable) { others.add(n); continue }
            val dup = answers.any { a -> a.token == tok && a.node.bounds!!.iou(b!!) >= 0.5 }
            if (!dup) answers.add(AnswerControl(tok!!, n))
        }
        return ControlInventory(answers, navs, others)
    }
}

object OptionControlAssociator {

    /** Jumlah kontrol rail yang boleh melebihi jumlah opsi (mis. tombol E pada soal 4 opsi). Lebih besar -> dicurigai navigator. */
    private const val MAX_EXTRA_CONTROLS = 2
    private const val ROW_OVERLAP = 0.5

    private sealed class Geo {
        class Found(val control: AnswerControl) : Geo()
        class Ambiguous(val note: String) : Geo()
        object None : Geo()
    }

    fun associate(q: ParsedQuestion, snap: UiScreenSnapshot): OptionAssociation {
        val notes = ArrayList<String>()
        val bindings = LinkedHashMap<String, OptionBinding>()

        // a) DIRECT_NODE
        for (o in q.options) {
            when (val loc = OptionLocator.locateDirect(o, snap)) {
                is OptionLocation.Found -> bindings[o.optionId] = OptionBinding(o.optionId, loc, AssociationMethod.DIRECT_NODE, loc.node.text)
                is OptionLocation.Ambiguous -> bindings[o.optionId] = OptionBinding(o.optionId, loc, null, null, "direct_ambiguous")
                is OptionLocation.NotFound -> Unit
            }
        }

        val scheme = q.labelScheme
        val labelUsable = scheme.isNotEmpty() && scheme != "NONE"
        val pending = q.options.filter { it.optionId !in bindings }
        val controls = if (pending.isEmpty()) emptyList()
        else AnswerControlDetector.inventory(snap, if (labelUsable) scheme else null).answerControls

        val bound = ArrayList<AnswerControl>()
        if (pending.isNotEmpty() && controls.isNotEmpty()) {
            // b) ROW_ALIGNED
            val geo = LinkedHashMap<String, Geo>()
            for (o in pending) geo[o.optionId] = geometryFor(o, snap, controls, if (labelUsable) ControlLabel.token(o.optionLabel) else null)
            // Satu kontrol tidak boleh dipakai dua opsi.
            val claims = HashMap<AnswerControl, MutableList<String>>()
            for ((id, g) in geo) if (g is Geo.Found) claims.getOrPut(g.control) { ArrayList() }.add(id)
            val railPending = ArrayList<AnswerOption>()
            for (o in pending) {
                when (val g = geo.getValue(o.optionId)) {
                    is Geo.Found -> {
                        if (claims.getValue(g.control).size > 1) {
                            bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Ambiguous, null, null, "control_shared")
                            notes.add("control_shared:${g.control.token}")
                        } else {
                            bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Found(g.control.node), AssociationMethod.ROW_ALIGNED, g.control.node.text)
                            bound.add(g.control)
                        }
                    }
                    is Geo.Ambiguous -> {
                        bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Ambiguous, null, null, g.note)
                        notes.add("${g.note}:${o.optionLabel}")
                    }
                    is Geo.None -> railPending.add(o)
                }
            }
            // c) LABEL_RAIL (hanya untuk opsi berlabel)
            if (railPending.isNotEmpty() && labelUsable) {
                val issue = railIssue(controls, scheme, q.options.size)
                val byToken = controls.groupBy { it.token }
                for (o in railPending) {
                    val tok = ControlLabel.token(o.optionLabel)
                    val cands = if (tok != null) byToken[tok].orEmpty() else emptyList()
                    if (cands.isEmpty()) { notes.add("no_control_for_label:${o.optionLabel}"); continue }
                    if (!optionTextVisible(o, snap)) { notes.add("option_text_not_on_screen:${o.optionLabel}"); continue }
                    if (issue != null) {
                        bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Ambiguous, null, null, issue)
                        if (!notes.contains(issue)) notes.add(issue)
                        continue
                    }
                    if (cands.size != 1) {
                        bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Ambiguous, null, null, "duplicate_control_labels")
                        continue
                    }
                    val c = cands[0]
                    bindings[o.optionId] = OptionBinding(o.optionId, OptionLocation.Found(c.node), AssociationMethod.LABEL_RAIL, c.node.text)
                    bound.add(c)
                }
            }
        }

        val unmapped = controls.filter { c -> bound.none { it === c } }
        val found = bindings.values.count { it.location is OptionLocation.Found }
        val ambiguous = bindings.values.any { it.location is OptionLocation.Ambiguous }
        val status = when {
            q.options.isNotEmpty() && found == q.options.size -> AssociationStatus.ASSOCIATED
            found > 0 -> AssociationStatus.PARTIAL
            ambiguous -> AssociationStatus.AMBIGUOUS
            else -> AssociationStatus.NONE
        }
        if (unmapped.isNotEmpty() && bound.isNotEmpty()) notes.add("unmapped_controls:" + unmapped.joinToString(",") { it.token })
        val sig = q.options.joinToString(";") { o ->
            val b = bindings[o.optionId]
            "${o.optionId}=${b?.method ?: "-"}:${b?.controlLabel ?: "-"}"
        } + "#" + unmapped.map { it.token }.sorted().joinToString(",")
        return OptionAssociation(q.questionId, q.fingerprint, bindings, unmapped, status, notes, sig)
    }

    // ------------------------------------------------------------------------------------------ geometri

    private fun rowAligned(text: NavBounds, control: NavBounds): Boolean {
        if (!text.isValid || !control.isValid) return false
        val overlap = minOf(text.bottom, control.bottom) - maxOf(text.top, control.top)
        if (overlap <= 0) return false
        if (overlap < ROW_OVERLAP * minOf(text.height, control.height)) return false
        // Kontrol di samping teks, bukan menimpanya.
        return text.intersectionArea(control) < 0.5 * minOf(text.area, control.area).toDouble()
    }

    private fun textBoundsOf(o: AnswerOption, snap: UiScreenSnapshot): List<NavBounds> {
        val optNorm = UiText.norm(o.optionText)
        val labelNorm = UiText.norm(o.optionLabel)
        if (optNorm.isEmpty()) return emptyList()
        val exact = snap.textNodes.filter {
            val n = UiText.norm(it.text)
            n == optNorm || (labelNorm.isNotEmpty() && n == "$labelNorm $optNorm")
        }.mapNotNull { it.bounds?.takeIf { b -> b.isValid } }
        if (exact.isNotEmpty()) return exact
        // Opsi multi-baris yang tergambar sebagai beberapa teks: potongan panjang yang utuh berada di dalam isi opsi.
        return snap.textNodes.filter {
            val n = UiText.norm(it.text)
            n.length >= 5 && n.length * 5 >= optNorm.length && AnswerText.containsWords(optNorm, n)
        }.mapNotNull { it.bounds?.takeIf { b -> b.isValid } }
    }

    private fun geometryFor(o: AnswerOption, snap: UiScreenSnapshot, controls: List<AnswerControl>, labelTok: String?): Geo {
        val tb = textBoundsOf(o, snap)
        if (tb.isEmpty()) return Geo.None
        val aligned = controls.filter { c -> tb.any { rowAligned(it, c.node.bounds!!) } }
        if (aligned.isEmpty()) return Geo.None
        if (labelTok != null) {
            val same = aligned.filter { it.token == labelTok }
            return when {
                same.size == 1 -> Geo.Found(same[0])
                same.isEmpty() -> Geo.Ambiguous("label_conflict")
                else -> Geo.Ambiguous("duplicate_control_labels")
            }
        }
        return if (aligned.size == 1) Geo.Found(aligned[0]) else Geo.Ambiguous("several_controls_in_row")
    }

    // ------------------------------------------------------------------------------------------ rail

    /** Null bila deretan kontrol layak dipakai sebagai rail jawaban; selain itu kode alasan. */
    private fun railIssue(controls: List<AnswerControl>, scheme: String, optionCount: Int): String? {
        val ords = ArrayList<Int>(controls.size)
        for (c in controls) ords.add(ControlLabel.ordinal(c.token, scheme) ?: return "rail_unordered")
        if (ords.toSet().size != ords.size) return "duplicate_control_labels"
        val sorted = ords.sorted()
        if (sorted.first() != 1 || sorted.zipWithNext().any { (a, b) -> b != a + 1 }) return "rail_not_consecutive"
        if (controls.size > optionCount + MAX_EXTRA_CONTROLS) return "rail_larger_than_options"
        val inReadingOrder = readingOrder(controls).map { ControlLabel.ordinal(it.token, scheme)!! }
        if (inReadingOrder != inReadingOrder.sorted()) return "rail_order_mismatch"
        return null
    }

    /** Urutan baca: baris dari atas ke bawah, dalam baris dari kiri ke kanan. */
    private fun readingOrder(cs: List<AnswerControl>): List<AnswerControl> {
        val minH = maxOf(1, cs.minOf { it.node.bounds!!.height })
        val rows = ArrayList<MutableList<AnswerControl>>()
        for (c in cs.sortedBy { it.node.bounds!!.centerY }) {
            val row = rows.lastOrNull()
            if (row != null && Math.abs(c.node.bounds!!.centerY - row[0].node.bounds!!.centerY) <= minH / 2) row.add(c)
            else rows.add(mutableListOf(c))
        }
        return rows.flatMap { r -> r.sortedBy { it.node.bounds!!.centerX } }
    }

    /** Isi opsi (utuh, boleh terbagi beberapa teks) tampil di layar ini: mencegah rail dipakai untuk soal yang sudah berganti. */
    private fun optionTextVisible(o: AnswerOption, snap: UiScreenSnapshot): Boolean {
        val optNorm = UiText.norm(o.optionText)
        if (optNorm.isEmpty()) return false
        return AnswerText.containsWords(UiText.screenKey(snap), optNorm)
    }
}
