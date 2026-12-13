#!/usr/bin/env bash
# Stage 17.7: pemeriksaan statis (shell). Membuktikan Pointer/ekstraksi tidak berubah dan prompt Automatic Answer terpisah.
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$HERE/../.."; SRC="$ROOT/app/src/main/java/com/ilham/floatingbrowser"
pass=0; fail=0
ok() { if eval "$2"; then pass=$((pass+1)); else fail=$((fail+1)); echo "GAGAL: $1"; fi; }
code() { sed -e 's://.*$::' -e '/^\s*\*/d' -e '/^\s*\/\*/d' "$1"; }  # buang komentar kasar

# 1. File lain identik byte-per-byte dengan Stage 17.6 (Pointer, ekstraksi, parser, matcher, asosiasi, UI interaksi, FloatingService, dll.)
( cd "$ROOT" && sha256sum --quiet -c "$HERE/unchanged_since_176.sha256" ) 2>/dev/null
ok "semua file app/ selain file Automatic Answer/Stage 12 yang diubah identik dengan 17.6" "[ \$? -eq 0 ]"
for f in AiModePrompt.kt FloatingService.kt QuestionParser.kt AnswerMatcher.kt OptionControlAssociation.kt HybridExtractionController.kt PointerOverlay.kt AiResponseProvider.kt AiResponseMonitor.kt AiResponseExtractor.kt; do
  ok "$f tidak diubah (ada di manifest 17.6)" "grep -q \"/$f\$\" '$HERE/unchanged_since_176.sha256'"
done

# 2. Pointer tidak memakai simbol Stage 17.7
for f in FloatingService.kt AiModePrompt.kt HybridExtractionController.kt PointerOverlay.kt BrowserWindow.kt AccessibilityTextExtractor.kt; do
  ok "$f tidak merujuk AutoAnswerPrompt/AutoAnswerResponseParser" "! grep -q 'AutoAnswerPrompt\|AutoAnswerResponseParser' '$SRC/$f'"
done
ok "FloatingService (jalur Pointer sendToAiMode) tetap memakai AiModePrompt" "grep -q 'AiModePrompt.build(ocrText)' '$SRC/FloatingService.kt'"

# 3. Pemisahan prompt
ok "AutoAnswerPrompt tidak memakai AiModePrompt (kode)" "! code '$SRC/AutoAnswerPrompt.kt' | grep -q 'AiModePrompt'"
ok "engine tidak lagi membangun prompt dengan AiModePrompt.build" "! code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AiModePrompt.build'"
ok "engine memakai AutoAnswerPrompt.build" "code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AutoAnswerPrompt.build(parsed)'"
ok "engine memakai AutoAnswerResponseParser.resolve (bukan AnswerMatcher langsung)" "code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AutoAnswerResponseParser.resolve' && ! code '$SRC/AutomaticAnswerEngine.kt' | grep -q 'AnswerMatcher.match'"
ok "RESPONSE_CONFIG tidak dirujuk dari FloatingService" "! grep -q 'RESPONSE_CONFIG' '$SRC/FloatingService.kt'"

# 4. Instruksi default persis spesifikasi
python3 - "$HERE" "$SRC" <<'PY'
import sys,re
here,src=sys.argv[1:3]
spec=open(here+'/spec_instruction.txt',encoding='utf-8').read().strip()
k=open(src+'/AutoAnswerPrompt.kt',encoding='utf-8').read()
m=re.search(r'const val INSTRUCTION: String =\s*(.*?)\n\n',k,re.S)
parts=re.findall(r'"((?:[^"\\]|\\.)*)"',m.group(1))
val=''.join(parts).replace('\\"','"').replace('\\u2014','\u2014')
sys.exit(0 if val==spec else 1)
PY
ok "INSTRUCTION di source == kalimat spesifikasi (dibandingkan dari teks source)" "[ \$? -eq 0 ]"

# 5. Tanpa build/APK
ok "tidak ada APK/AAB" "[ -z \"\$(find '$ROOT' -name '*.apk' -o -name '*.aab' | head -1)\" ]"
ok "tidak ada folder build/.gradle" "[ -z \"\$(find '$ROOT' -type d \\( -name build -o -name .gradle \\) | head -1)\" ]"
echo "static_checks 17.7: lulus=$pass gagal=$fail"; [ $fail -eq 0 ]
