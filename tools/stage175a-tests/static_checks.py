#!/usr/bin/env python3
"""
Stage 17.5A: pemeriksaan statis kepemilikan & independensi (tanpa Android/Gradle).
Membaca source apa adanya dan memeriksa aturan arsitektur. Ini BUKAN pengganti uji runtime di perangkat.
Pemakaian: static_checks.py [direktori-source]
"""
import os, re, sys

SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "..", "app", "src", "main", "java", "com", "ilham", "floatingbrowser")
passed = failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
    else:
        failed += 1
        print(f"GAGAL: {name} {detail}")


def read(n):
    with open(os.path.join(SRC, n), encoding="utf-8") as f:
        return f.read()


def strip_comments(s):
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    return re.sub(r"//[^\n]*", "", s)


def block(src, start_pat, open_ch="{"):
    """Isi blok (kurung kurawal seimbang) mulai dari pola awal. Mengabaikan kurung di dalam string sederhana."""
    m = re.search(start_pat, src)
    if not m:
        return None
    i = src.index(open_ch, m.end() - 1 if src[m.end() - 1] == open_ch else m.end())
    depth = 0
    j = i
    in_str = False
    while j < len(src):
        c = src[j]
        if c == '"' and src[j - 1] != "\\":
            in_str = not in_str
        elif not in_str:
            if c == "{": depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    return src[i:j + 1]
        j += 1
    return None


fs_raw = read("FloatingService.kt")
fs = strip_comments(fs_raw)
engine = strip_comments(read("AutomaticAnswerEngine.kt"))
bindings = strip_comments(read("AutomaticAnswerBindings.kt"))
prompt = strip_comments(read("AiModePrompt.kt"))

# ---------------------------------------------------------------- A. Pointer Hybrid independen dari Automatic Answer
pointer_send = block(fs, r"private fun sendToAiMode\(ocrText: String\)\s*\{")
check("sendToAiMode(ocrText: String) ada (bentuk Stage 9.2: teks terpadu)", pointer_send is not None)
FORBIDDEN_IN_POINTER = [
    "QuestionParser", "ParsedQuestion", "AnswerMatcher", "AnswerMatch", "autoEngine", "autoHost", "autoActive",
    "AiResponse", "aiProvider", "QuestionPayload", "pendingParsed", "Navigation", "UiAction", "answerStore",
    "REQUIRE_VALID_PARSE", "autoWindow",
]
for tok in FORBIDDEN_IN_POINTER:
    check(f"jalur kirim Pointer tidak memuat '{tok}'", pointer_send is not None and tok not in pointer_send)
check("Pointer memakai prompt format Stage 9.2 (AiModePrompt.build pada teks mentah)",
      pointer_send is not None and "AiModePrompt.build(ocrText)" in pointer_send)

listener = block(fs, r"private val extractionListener = object : HybridExtractionController\.Listener\s*\{")
check("extractionListener ada", listener is not None)
if listener:
    on_success = block(listener, r"override fun onSuccess\(text: String, source: HybridExtractionController\.Source\)\s*\{")
    check("onSuccess ada", on_success is not None)
    if on_success:
        # cabang Pointer = bagian setelah 'if (activeMode != Mode.POINTER) return'
        idx = on_success.index("if (activeMode != Mode.POINTER) return")
        pointer_branch = on_success[idx:]
        check("cabang Pointer onSuccess: kirim teks mentah lewat sendToAiMode(text)", "sendToAiMode(text)" in pointer_branch)
        for tok in ["QuestionParser", "parse(", "AnswerMatcher", "autoEngine", "Navigation", "isValid", "ParsedQuestion"]:
            check(f"cabang Pointer onSuccess tidak memuat '{tok}'", tok not in pointer_branch)
        auto_branch = on_success[:idx]
        check("cabang Automatic Answer memakai adapter HybridExtractionAdapter", "HybridExtractionAdapter.success(text)" in auto_branch)
    on_failure = block(listener, r"override fun onFailure\(reason: HybridExtractionController\.Failure\)\s*\{")
    if on_failure:
        idx = on_failure.index("if (activeMode != Mode.POINTER) return")
        check("cabang Pointer onFailure tetap failAndRetry (perilaku Stage 11)", "failAndRetry(getString(message))" in on_failure[idx:])
        check("cabang Pointer onFailure tanpa engine", "autoEngine" not in on_failure[idx:])

# jalur Pointer lain
for fn_pat, label in [(r"private fun confirmSelection\(screenRect: RectF\)\s*\{", "confirmSelection"),
                      (r"private fun startExtraction\(screenRect: RectF, usePrimary: Boolean\)\s*\{", "startExtraction (Pointer)"),
                      (r"private fun failAndRetry\(message: String\)\s*\{", "failAndRetry")]:
    b = block(fs, fn_pat)
    check(f"{label} ada", b is not None)
    if b:
        for tok in ["autoEngine", "QuestionParser", "AnswerMatcher", "aiProvider", "Navigation"]:
            check(f"{label} tidak memuat '{tok}'", tok not in b)

open_pointer = block(fs, r"private fun openPointerMode\(\)\s*\{")
check("openPointerMode ada", open_pointer is not None)
if open_pointer:
    check("openPointerMode tidak memanggil sinkronisasi AI (aiProvider/aiSync)", "aiProvider" not in open_pointer and "aiSync" not in open_pointer)
    check("openPointerMode hanya MEMBACA status engine (autoActive) untuk menolak, tidak mengendalikannya",
          "autoEngine." not in open_pointer)

# ---------------------------------------------------------------- B. Automatic Answer tidak mengendalikan Pointer Overlay
host = block(fs, r"private val autoHost = object : AutomaticAnswerHost\s*\{")
check("autoHost ada", host is not None)
if host:
    for tok in ["closePointerOverlay", "showPointerOverlay", "pointerOverlay =", "activeMode = Mode.POINTER", "savedSelection =",
                "openPointerMode", "pendingCaptureRect =", "lastPointerRegion ="]:
        check(f"autoHost tidak memuat '{tok}' (tidak mengubah lifecycle/konfigurasi Pointer)", tok not in host)
for tok in ["Pointer", "pointerOverlay", "PointerOverlay"]:
    check(f"AutomaticAnswerEngine.kt tidak memuat '{tok}'", tok not in engine)
check("AutomaticAnswerEngine.kt murni (tanpa android.*)", "android." not in engine and "import android" not in engine)
check("AiModePrompt.kt murni (tanpa android.*)", "android" not in prompt)

# ---------------------------------------------------------------- C. Engine pemilik orkestrasi Stage 12-16
for cls in ["AutomaticAnswerController(", "UiActionController(", "NavigationDetectionController(", "AnswerMatchStore()",
            "NavigationStore()", "QuestionParser.parse(", "AnswerMatcher.match("]:
    check(f"engine memiliki/menjalankan {cls}", cls in engine)
    check(f"FloatingService tidak membuat/menjalankan {cls}", cls not in fs)
check("AiResponseProvider hanya dibuat di adapter (milik engine), bukan di FloatingService",
      "AiResponseProvider(" in bindings and "AiResponseProvider(" not in fs)
check("FloatingService membuat tepat satu AutomaticAnswerEngine", fs.count("AutomaticAnswerEngine(") == 1)
check("tidak ada controller Automatic Answer ganda (hanya di engine)",
      sum(read(n).count("AutomaticAnswerController(") for n in os.listdir(SRC) if n.endswith(".kt") and n not in ("AutomaticAnswerController.kt",)) == 1
      or sum(strip_comments(read(n)).count("AutomaticAnswerController(") for n in os.listdir(SRC) if n.endswith(".kt") and n != "AutomaticAnswerController.kt") == 1)

# ---------------------------------------------------------------- D. Tidak ada ekstraksi/OCR duplikat
check("tepat satu instance HybridExtractionController dibuat (di luar deklarasi kelas)", sum(strip_comments(read(n)).count("HybridExtractionController(") - strip_comments(read(n)).count("class HybridExtractionController(") for n in os.listdir(SRC) if n.endswith(".kt")) == 1)
for n in ["AutomaticAnswerEngine.kt", "AutomaticAnswerBindings.kt", "AiModePrompt.kt", "AutomaticAnswerController.kt", "AutoAnswerModels.kt", "AutomaticAnswerWindow.kt"]:
    s = strip_comments(read(n))
    check(f"{n} tidak membuat OCR/capture sendiri", "TextRecognition" not in s and "MediaProjection" not in s and "ScreenGrabber" not in s and "AccessibilityReaderService" not in s)
check("OCR ML Kit hanya di jalur yang sudah ada (runPrimaryEngine + runNavigationOcr)", fs.count("TextRecognition.getClient") == 2)

# ---------------------------------------------------------------- E. UI terhubung ke engine, bukan ke controller langsung
check("UI Start -> autoEngine.start()", "onStart = { autoEngine.start() }" in fs)
check("UI Stop -> autoEngine.stop()", "onStop = { autoEngine.stop() }" in fs)
check("UI limit -> autoEngine.setLimit(n)", "onLimit = { n -> autoEngine.setLimit(n) }" in fs)
check("UI opsi batch dari engine", "autoEngine.batchOptions" in fs)
check("UI dirender dari snapshot engine", "autoEngine.snapshot()" in fs and "autoWindow?.render(snapshot)" in fs)
close_auto = block(fs, r"private fun closeAutoAnswer\(\)\s*\{")
check("closeAutoAnswer menghentikan engine lalu menutup jendela saja (Pointer tidak disentuh)",
      close_auto is not None and "autoEngine.stop()" in close_auto and "removeAutoWindow()" in close_auto
      and "Pointer" not in close_auto and "pointer" not in close_auto)
open_auto = block(fs, r"private fun openAutoAnswer\(\)\s*\{")
check("openAutoAnswer tidak membuka Pointer Overlay", open_auto is not None and "Pointer" not in open_auto and "pointer" not in open_auto)
check("ACTION_STOP_AUTO_ANSWER -> autoEngine.stop()", "ACTION_STOP_AUTO_ANSWER ->" in fs and re.search(r"ACTION_STOP_AUTO_ANSWER ->\s*\{\s*if \(::autoEngine\.isInitialized\) autoEngine\.stop\(\)", fs) is not None)
check("MainActivity tidak diubah untuk Automatic Answer (tidak ada halaman baru)", "AutomaticAnswer" not in read("MainActivity.kt"))
check("onDestroy melepas engine", "autoEngine.release()" in strip_comments(fs))

# ---------------------------------------------------------------- F. Fitur manual Stage 14/16 dipertahankan (lewat engine)
for tok in ["ACTION_DETECT_NAVIGATION", "ACTION_RUN_UI_CYCLE", "ACTION_STOP_UI_CYCLE", "EXTRA_UI_NAVIGATE",
            "autoEngine.detectNavigationManual()", "autoEngine.cancelManualUiCycle()", "autoEngine.runManualUiCycle(navigate)",
            "fun latestAnswerDecision()", "fun latestNavigation()"]:
    check(f"fitur dipertahankan: {tok}", tok in fs)

# ---------------------------------------------------------------- G. Fitur Stage 11-17 lain tidak terhapus
for tok in ["runPrimaryEngine", "runNavigationOcr", "onAutomatic = { openAutoAnswer() }", "onPointer = { openPointerMode() }",
            "fun confirmSelection", "ACTION_OPEN_POINTER", "ACTION_OPEN_BROWSER", "aiCheckRunnable", "lastPointerRegion"]:
    check(f"tidak terhapus: {tok}", tok in fs)
for n in ["HybridExtractionController.kt", "PointerOverlay.kt", "AutomaticAnswerWindow.kt", "AiResponseProvider.kt", "AiResponseMonitor.kt",
          "AiResponseExtractor.kt", "AiResponseValidator.kt", "QuestionParser.kt", "NavigationDetector.kt", "AnswerMatcher.kt",
          "UiActionController.kt", "AccessibilityReaderService.kt"]:
    check(f"file Stage 11-17 masih ada: {n}", os.path.exists(os.path.join(SRC, n)))

print(f"\nStage 17.5A pemeriksaan statis: {passed} lulus, {failed} gagal")
sys.exit(1 if failed else 0)
