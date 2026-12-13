#!/usr/bin/env bash
# Stage 17.5A: jalankan SEMUA tes JVM yang tidak butuh Android/Gradle:
#   1. pemeriksaan statis independensi Pointer / kepemilikan engine (python3)
#   2. tes engine Stage 17.5A (modul Stage 12-16 sungguhan + host/AI sync palsu)
#   3. regresi Stage 14, 15, 16, 17 (tes lama, kode tidak diubah)
# Pemakaian: KOTLINC=/path/ke/kotlinc/bin/kotlinc tools/stage175a-tests/run_tests.sh
#   (kotlin-stdlib.jar dicari di ../lib dari kotlinc; ubah KOTLIN_STDLIB bila perlu). Tidak memanggil Gradle.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$HERE/../.."
SRC="$ROOT/app/src/main/java/com/ilham/floatingbrowser"
KOTLINC="${KOTLINC:-kotlinc}"
if [ -z "${KOTLIN_STDLIB:-}" ]; then
  KBIN="$(command -v "$KOTLINC" || echo "$KOTLINC")"
  KOTLIN_STDLIB="$(dirname "$KBIN")/../lib/kotlin-stdlib.jar"
fi
rc=0
run() { # nama kelas-utama file...
  local name="$1" main="$2"; shift 2
  local out; out="$(mktemp -d)"
  echo "=== $name"
  if ! "$KOTLINC" -nowarn -d "$out" "$@" 2>&1 | grep -v '^warning'; then :; fi
  java -cp "$out:$KOTLIN_STDLIB" "$main" || rc=1
}
echo "=== static_checks"; python3 "$HERE/static_checks.py" || rc=1
NAV="$SRC/NavigationModels.kt $SRC/NavigationDetector.kt $SRC/NavigationStore.kt"
run "engine 17.5A" com.ilham.floatingbrowser.EngineTestsKt $NAV $SRC/NavigationDetectionController.kt $SRC/QuestionParser.kt $SRC/AiModels.kt \
  $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt \
  $SRC/AutoAnswerModels.kt $SRC/AutomaticAnswerController.kt $SRC/AiModePrompt.kt $SRC/AutomaticAnswerEngine.kt "$HERE/EngineTests.kt"
run "regresi stage14" com.ilham.floatingbrowser.NavigationTestsKt $NAV $SRC/NavigationDetectionController.kt "$ROOT/tools/stage14-tests/NavigationTests.kt"
run "regresi stage15" com.ilham.floatingbrowser.AnswerMatchTestsKt $NAV $SRC/QuestionParser.kt $SRC/AiModels.kt $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt "$ROOT/tools/stage15-tests/AnswerMatchTests.kt"
run "regresi stage16" com.ilham.floatingbrowser.UiInteractionTestsKt $NAV $SRC/NavigationDetectionController.kt $SRC/QuestionParser.kt $SRC/AiModels.kt \
  $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt "$ROOT/tools/stage16-tests/UiInteractionTests.kt"
run "regresi stage17" com.ilham.floatingbrowser.AutoAnswerTestsKt $NAV $SRC/NavigationDetectionController.kt $SRC/QuestionParser.kt $SRC/AiModels.kt \
  $SRC/AnswerMatchModels.kt $SRC/UiInteractionModels.kt $SRC/AutoAnswerModels.kt $SRC/AutomaticAnswerController.kt "$ROOT/tools/stage17-tests/AutoAnswerTests.kt"
echo; [ $rc -eq 0 ] && echo "SEMUA TES LULUS" || echo "ADA TES GAGAL"
exit $rc
