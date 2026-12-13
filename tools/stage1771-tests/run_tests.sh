#!/usr/bin/env bash
# Stage 17.7.1: tes JVM terfokus (tanpa Android/Gradle). Pemakaian: KOTLINC=/path/kotlinc tools/stage1771-tests/run_tests.sh
# Hanya membuktikan perubahan utama 17.7.1 + regresi singkat engine/matcher/controller yang sudah ada.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$HERE/../.."
SRC="$ROOT/app/src/main/java/com/ilham/floatingbrowser"
KOTLINC="${KOTLINC:-kotlinc}"
KBIN="$(command -v "$KOTLINC" || echo "$KOTLINC")"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$(dirname "$KBIN")/../lib/kotlin-stdlib.jar}"
rc=0
run() { # nama kelas-utama argumen-program -- file...
  local name="$1" main="$2" pargs="$3"; shift 3
  local out; out="$(mktemp -d)"
  echo "=== $name"
  "$KOTLINC" -nowarn -d "$out" "$@" 2>&1 | grep -v '^warning\|Picked up'
  java -cp "$out:$KOTLIN_STDLIB" "$main" $pargs 2>&1 | grep -v "Picked up" ; [ "${PIPESTATUS[0]}" -eq 0 ] || rc=1
}
NAV="$SRC/NavigationModels.kt $SRC/NavigationDetector.kt $SRC/NavigationStore.kt $SRC/NavigationDetectionController.kt"
CORE="$NAV $SRC/QuestionParser.kt $SRC/AiModels.kt $SRC/AiResponseValidator.kt $SRC/AiResponseExtractor.kt $SRC/AiResponseMonitor.kt \
  $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt $SRC/OptionControlAssociation.kt $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt \
  $SRC/AutoAnswerModels.kt $SRC/AutomaticAnswerController.kt $SRC/AiModePrompt.kt $SRC/AutoAnswerPrompt.kt $SRC/AutoAnswerResponseParser.kt \
  $SRC/AutoAnswerDiagnostics.kt $SRC/AutoAnswerOptionRepair.kt $SRC/AutomaticAnswerEngine.kt"
echo "=== static_checks"; bash "$HERE/static_checks.sh" || rc=1
run "tes 17.7.1" com.ilham.floatingbrowser.Tests1771Kt "$HERE/spec_instruction.txt" $CORE "$HERE/Tests1771.kt"
run "tes 17.7 (prompt/parser/integrasi)" com.ilham.floatingbrowser.Tests177Kt "$HERE/spec_instruction.txt" $CORE "$ROOT/tools/stage177-tests/Tests177.kt"
run "regresi stage15 (matcher)" com.ilham.floatingbrowser.AnswerMatchTestsKt "" $CORE "$ROOT/tools/stage15-tests/AnswerMatchTests.kt"
run "regresi stage17 (controller)" com.ilham.floatingbrowser.AutoAnswerTestsKt "" $CORE "$ROOT/tools/stage17-tests/AutoAnswerTests.kt"
echo; [ $rc -eq 0 ] && echo "SEMUA TES LULUS" || echo "ADA TES GAGAL"
exit $rc
