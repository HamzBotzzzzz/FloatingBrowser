package com.ilham.floatingbrowser

/**
 * Stage 12: pengambilan teks respons dari WebView.
 *
 * Pembagian tugas: JavaScript hanya "pengumpul bodoh" (teks container, docId, URL, q, readyState,
 * indikator loading) agar skrip tetap kecil dan mudah diganti. Pemisahan jawaban dari gema pertanyaan,
 * dedup, dan keputusan selesai/basi dilakukan di Kotlin (bisa diuji tanpa perangkat).
 *
 * BATASAN: tidak ada selector khusus Google AI Mode yang dijamin. Skrip memilih container pertama
 * ([AiResponseConfig.rootSelectors]) yang memuat ekor pertanyaan, atau body bila tidak ada. Bila Google
 * mengubah DOM, perilaku ini perlu disetel ulang melalui [AiResponseConfig]; kestabilannya BELUM
 * dibuktikan terhadap halaman AI Mode yang sebenarnya.
 */
object AiResponseExtractor {
    /** Pemisah field pada string hasil skrip (karakter kontrol, tidak muncul pada teks halaman). */
    private const val US = '\u001f'

    sealed class Parsed {
        class Ok(val snapshot: AiSnapshot) : Parsed()
        class Error(val message: String) : Parsed()
        /** evaluateJavascript mengembalikan null (WebView tidak merespons / skrip tidak menghasilkan nilai). */
        object Empty : Parsed()
    }

    /** Spasi apa pun (termasuk nbsp/Unicode separator/zero-width) dipadatkan menjadi satu spasi. */
    private val WS = Regex("[\\s\\p{Z}\\u200B]+")

    fun normalize(s: String): String = s.replace(WS, " ").trim()

    private fun isWs(c: Char): Boolean = c.isWhitespace() || Character.isSpaceChar(c) || c == '​'

    // ------------------------------------------------------------------ Skrip JavaScript

    /**
     * Skrip satu kali baca. Mengembalikan string: "S<US>docId<US>url<US>q<US>ready<US>busy<US>teks"
     * atau "E<US>pesan" bila terjadi exception. Hanya membaca DOM; tidak mengubah halaman apa pun
     * selain menaruh satu penanda docId pada window.
     */
    fun buildSnapshotScript(prompt: String, cfg: AiResponseConfig): String {
        val anchor = normalize(prompt).takeLast(cfg.anchorChars)
        return """
(function(){
  var US='\u001f';
  try {
    var d=document;
    var id=window.__fbAiDocId||(window.__fbAiDocId=Math.random().toString(36).slice(2)+Date.now().toString(36));
    var q='';
    try { var p=new URL(location.href).searchParams.get('q'); q=(p==null)?'':p; } catch(e) {}
    var anchor=${jsLiteral(anchor)};
    var roots=${jsArray(cfg.rootSelectors)};
    var busySels=${jsArray(cfg.busySelectors)};
    var norm=function(s){ return (s||'').replace(/[\s ​]+/g,' ').trim(); };
    var root=null;
    for (var i=0;i<roots.length;i++) {
      var el=null;
      try { el=d.querySelector(roots[i]); } catch(e) {}
      if (el && anchor && norm(el.innerText).indexOf(anchor)>=0) { root=el; break; }
    }
    if (!root) root=d.body||d.documentElement;
    var text=(root&&root.innerText)||'';
    if (text.length>${cfg.maxTextChars}) text=text.slice(text.length-${cfg.maxTextChars});
    var busy=0;
    for (var j=0;j<busySels.length&&!busy;j++) {
      var nodes=[];
      try { nodes=d.querySelectorAll(busySels[j]); } catch(e) {}
      for (var k=0;k<nodes.length;k++) {
        if (nodes[k].getClientRects && nodes[k].getClientRects().length>0) { busy=1; break; }
      }
    }
    return 'S'+US+id+US+location.href+US+q.split(US).join(' ')+US+(d.readyState==='complete'?1:0)+US+busy+US+text.split(US).join(' ');
  } catch(e) { return 'E'+US+String((e&&e.message)||e); }
})()
""".trimIndent()
    }

    fun jsLiteral(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when {
                c == '\\' -> sb.append("\\\\")
                c == '"' -> sb.append("\\\"")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '<' -> sb.append("\\u003c")
                c == ' ' -> sb.append("\\u2028")
                c == ' ' -> sb.append("\\u2029")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun jsArray(items: List<String>): String = items.joinToString(",", "[", "]") { jsLiteral(it) }

    // ------------------------------------------------------------------ Hasil evaluateJavascript

    /** evaluateJavascript mengembalikan literal string JSON; dekode manual (tanpa dependensi). */
    fun decodeJsonString(raw: String): String? {
        val t = raw.trim()
        if (t.length < 2 || t[0] != '"' || t[t.length - 1] != '"') return null
        val end = t.length - 1
        val sb = StringBuilder()
        var i = 1
        while (i < end) {
            val c = t[i]
            if (c != '\\') { sb.append(c); i++; continue }
            if (i + 1 >= end) return null
            when (t[i + 1]) {
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                '/' -> sb.append('/')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000c')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    if (i + 6 > end) return null
                    val code = t.substring(i + 2, i + 6).toIntOrNull(16) ?: return null
                    sb.append(code.toChar())
                    i += 6
                    continue
                }
                else -> return null
            }
            i += 2
        }
        return sb.toString()
    }

    fun parseSnapshot(evalResult: String?): Parsed {
        if (evalResult == null || evalResult == "null") return Parsed.Empty
        val decoded = decodeJsonString(evalResult) ?: return Parsed.Error("format hasil tidak dikenali")
        val parts = decoded.split(US, limit = 7)
        return when {
            parts[0] == "E" -> Parsed.Error(parts.getOrNull(1).orEmpty())
            parts[0] == "S" && parts.size == 7 -> Parsed.Ok(
                AiSnapshot(
                    docId = parts[1],
                    url = parts[2],
                    query = parts[3].ifBlank { null },
                    ready = parts[4] == "1",
                    busy = parts[5] == "1",
                    text = parts[6]
                )
            )
            else -> Parsed.Error("jumlah field tidak sesuai")
        }
    }

    // ------------------------------------------------------------------ Pemisahan jawaban

    /**
     * Ambil bagian jawaban dari [rawText] halaman:
     *  1. Bila ekor pertanyaan ([AiResponseConfig.anchorChars]) ditemukan, jawaban = teks SETELAH
     *     kemunculan pertamanya (semua yang sebelum itu adalah header/gema pertanyaan).
     *  2. Bila tidak ditemukan, baris yang isinya bagian dari pertanyaan dibuang.
     *  Lalu baris yang cocok [AiResponseConfig.ignoreLinePatterns] dibuang dan baris kosong beruntun diringkas.
     */
    fun answerFrom(rawText: String, prompt: String, cfg: AiResponseConfig): String {
        val promptNorm = normalize(prompt)
        val tail = promptNorm.takeLast(cfg.anchorChars)

        var answerRaw: String? = null
        if (tail.isNotEmpty()) {
            val flat = StringBuilder(rawText.length)
            val map = IntArray(rawText.length)
            var lastSpace = true
            for (i in rawText.indices) {
                val c = rawText[i]
                if (isWs(c)) {
                    if (!lastSpace) { map[flat.length] = i; flat.append(' '); lastSpace = true }
                } else {
                    map[flat.length] = i; flat.append(c); lastSpace = false
                }
            }
            val idx = flat.indexOf(tail)
            if (idx >= 0) {
                val endFlat = idx + tail.length
                answerRaw = if (endFlat < flat.length) rawText.substring(map[endFlat]) else ""
            }
        }

        val lines: List<String> = if (answerRaw != null) {
            answerRaw.lines()
        } else {
            rawText.lines().filter { line ->
                val n = normalize(line)
                !(cfg.dropPromptEchoLines && n.length >= 8 && promptNorm.contains(n))
            }
        }

        val out = ArrayList<String>(lines.size)
        var blankRun = 0
        for (line in lines) {
            val trimmed = line.trimEnd()
            if (trimmed.isNotBlank() && cfg.ignoreLinePatterns.any { it.matches(normalize(trimmed)) }) continue
            if (trimmed.isBlank()) {
                blankRun++
                if (blankRun > 1) continue
            } else {
                blankRun = 0
            }
            out.add(trimmed)
        }
        return out.joinToString("\n").trim()
    }
}
