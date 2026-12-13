#!/usr/bin/env bash
# Stage 17.7.1: pemeriksaan statis (shell). Membuktikan Pointer/ekstraksi/matcher/asosiasi tidak berubah, perubahan bersifat terbatas,
# dan instruksi default persis spesifikasi.
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$HERE/../.."; SRC="$ROOT/app/src/main/java/com/ilham/floatingbrowser"
pass=0; fail=0
ok() { if eval "$2"; then pass=$((pass+1)); else fail=$((fail+1)); echo "GAGAL: $1"; fi; }
code() { sed -e 's://.*$::' -e '/^\s*\*/d' -e '/^\s*\/\*/d' "$1"; }

# 1. Semua berkas app/ selain 5 berkas Automatic Answer/Stage 12 yang diubah identik byte-per-byte dengan Stage 17.7
( cd "$ROOT" && sha256sum --quiet -c "$HERE/unchanged_since_177.sha256" ) 2>/dev/null
ok "semua berkas app/ selain AiModels/AiResponseExtractor/AutoAnswerPrompt/AutoAnswerResponseParser/AutomaticAnswerEngine identik dengan 17.7" "[ \$? -eq 0 ]"
for f in FloatingService.kt AiModePrompt.kt QuestionParser.kt AnswerMatcher.kt OptionControlAssociation.kt HybridExtractionController.kt PointerOverlay.kt AiResponseProvider.kt AiResponseMonitor.kt AutomaticAnswerController.kt; do
  ok "$f tidak diubah (ada di manifest 17.7)" "grep -q \"/$f\$\" '$HERE/unchanged_since_177.sha256'"
done

# 2. Pointer tidak memakai simbol Automatic Answer
for f in FloatingService.kt AiModePrompt.kt HybridExtractionController.kt PointerOverlay.kt BrowserWindow.kt AccessibilityTextExtractor.kt; do
  ok "$f tidak merujuk AutoAnswer*" "! grep -q 'AutoAnswerPrompt\|AutoAnswerResponseParser\|AutoAnswerOptionRepair\|AutoAnswerDiagnostics\|dropPromptEchoLines' '$SRC/$f'"
done
ok "FloatingService (jalur Pointer sendToAiMode) tetap memakai AiModePrompt" "grep -q 'AiModePrompt.build(ocrText)' '$SRC/FloatingService.kt'"
ok "default AiResponseConfig.dropPromptEchoLines = true (perilaku Stage 12 untuk Pointer)" "grep -q 'val dropPromptEchoLines: Boolean = true' '$SRC/AiModels.kt'"
ok "hanya AutoAnswerPrompt menyetel dropPromptEchoLines = false" "[ \"\$(grep -l 'dropPromptEchoLines = false' '$SRC'/*.kt | xargs -n1 basename)\" = 'AutoAnswerPrompt.kt' ]"
ok "QuestionParser tidak dirujuk berubah: perbaikan opsi hanya dipanggil dari engine Automatic Answer" "[ \"\$(grep -l 'AutoAnswerOptionRepair.repair' '$SRC'/*.kt | xargs -n1 basename)\" = 'AutomaticAnswerEngine.kt' ]"

# 3. Pemisahan prompt
ok "AutoAnswerPrompt tidak memakai AiModePrompt (kode)" "! code '$SRC/AutoAnswerPrompt.kt' | grep -q 'AiModePrompt'"
ok "engine memakai AutoAnswerPrompt.build dan AutoAnswerResponseParser.resolve (bukan AnswerMatcher langsung)" "code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AutoAnswerPrompt.build(parsed)' && code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AutoAnswerResponseParser.resolve' && ! code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AnswerMatcher.match'"

# 4. Instruksi default persis spesifikasi (dibaca dari source, termasuk \n)
python3 - "$HERE" "$SRC" <<'PY'
import sys,re
here,src=sys.argv[1:3]
spec=open(here+'/spec_instruction.txt',encoding='utf-8').read().strip()
k=open(src+'/AutoAnswerPrompt.kt',encoding='utf-8').read()
m=re.search(r'const val INSTRUCTION: String =\s*(.*?)\n\n',k,re.S)
parts=re.findall(r'"((?:[^"\\]|\\.)*)"',m.group(1))
def un(s): return s.replace('\\n','\n').replace('\\"','"').replace('\\\\','\\')
val=''.join(un(p) for p in parts)
sys.exit(0 if val==spec else 1)
PY
ok "INSTRUCTION di source == teks spesifikasi 17.7.1 (dibandingkan dari teks source)" "[ \$? -eq 0 ]"

# 5. Tanpa build/APK
ok "tidak ada APK/AAB" "[ -z \"\$(find '$ROOT' -name '*.apk' -o -name '*.aab' | head -1)\" ]"
ok "tidak ada folder build/.gradle" "[ -z \"\$(find '$ROOT' -type d \\( -name build -o -name .gradle \\) | head -1)\" ]"
echo "static_checks 17.7.1: lulus=$pass gagal=$fail"; [ $fail -eq 0 ]
