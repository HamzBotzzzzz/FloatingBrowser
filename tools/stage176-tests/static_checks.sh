#!/usr/bin/env bash
# Stage 17.6: pemeriksaan statis (tanpa Kotlin/Gradle). Membuktikan: (1) Pointer tidak disentuh, (2) kode Stage 17.6 tidak
# dirujuk dari jalur Pointer, (3) Pointer tetap tidak memakai parser/matcher/navigasi/engine, (4) tidak ada build/APK.
# Pemakaian: tools/stage176-tests/static_checks.sh /path/FloatingBrowser-Stage17_5C.zip
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$HERE/../.."
ORIG_ZIP="${1:-}"
SRC="$ROOT/app/src/main/java/com/ilham/floatingbrowser"
pass=0; fail=0
ok()  { pass=$((pass+1)); }
bad() { fail=$((fail+1)); echo "GAGAL: $1"; }
chk() { if eval "$2"; then ok; else bad "$1"; fi; }

# (1) file Pointer/ekstraksi identik dengan Stage 17.5C
if [ -n "$ORIG_ZIP" ] && [ -f "$ORIG_ZIP" ]; then
  TMP="$(mktemp -d)"; unzip -q "$ORIG_ZIP" -d "$TMP"
  OSRC="$(find "$TMP" -type d -path '*app/src/main/java/com/ilham/floatingbrowser' | head -1)"
  for f in PointerOverlay.kt HybridExtractionController.kt AccessibilityTextExtractor.kt ScreenGrabber.kt ScreenCaptureService.kt \
           AiModePrompt.kt AiResponseProvider.kt AiResponseMonitor.kt AiResponseExtractor.kt AiResponseValidator.kt FloatingService.kt \
           AutomaticAnswerController.kt AutomaticAnswerEngine.kt AutomaticAnswerWindow.kt AutomaticAnswerBindings.kt \
           AnswerMatcher.kt AnswerMatchModels.kt NavigationDetector.kt NavigationModels.kt NavigationStore.kt BrowserWindow.kt; do
    chk "tidak berubah: $f" "cmp -s '$OSRC/$f' '$SRC/$f'"
  done
  echo "File yang BERBEDA dari Stage 17.5C (kode aplikasi):"
  diff -rq "$OSRC" "$SRC" | sed 's/^/  /'
fi

# (2) kode Stage 17.6 tidak dirujuk dari file Pointer / ekstraksi
for sym in OptionControlAssociator AnswerControlDetector OptionAssociation ControlLabel controlRailIndices stripControlRails UiTextNode; do
  for f in PointerOverlay.kt HybridExtractionController.kt AccessibilityTextExtractor.kt AiModePrompt.kt; do
    chk "$f tidak merujuk $sym" "! grep -q '$sym' '$SRC/$f'"
  done
done
# (3) jalur Pointer di FloatingService tidak memakai komponen Automatic Answer / parser / matcher / navigasi
PTR_FUNCS="$(grep -n 'sendToAiMode' "$SRC/FloatingService.kt" | head -3)"
chk "sendToAiMode masih ada (jalur Pointer)" "[ -n \"\$PTR_FUNCS\" ]"
for sym in QuestionParser AnswerMatcher OptionControlAssociator NavigationDetector UiActionController; do
  chk "PointerOverlay tidak memakai $sym" "! grep -q '$sym' '$SRC/PointerOverlay.kt'"
  chk "HybridExtractionController tidak memakai $sym" "! grep -q '$sym' '$SRC/HybridExtractionController.kt'"
done
# (4) tidak ada artefak build / APK
chk "tidak ada APK" "[ -z \"\$(find '$ROOT' -name '*.apk' | head -1)\" ]"
chk "tidak ada folder build" "[ -z \"\$(find '$ROOT' -type d -name build -not -path '*/node_modules/*' | head -1)\" ]"
echo "Pemeriksaan statis Stage 17.6: lulus=$pass gagal=$fail"
[ "$fail" -eq 0 ]
