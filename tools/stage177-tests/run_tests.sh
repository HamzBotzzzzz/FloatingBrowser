#!/usr/bin/env bash
# Stage 17.7: tes JVM terfokus (tanpa Android/Gradle): prompt default Automatic Answer, response parser, integrasi Answer Matching,
# sinkronisasi respons singkat, + regresi engine 17.5A. Pemakaian: KOTLINC=/path/kotlinc tools/stage177-tests/run_tests.sh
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
  $SRC/AutoAnswerModels.kt $SRC/AutomaticAnswerController.kt $SRC/AiModePrompt.kt $SRC/AutoAnswerPrompt.kt $SRC/AutoAnswerResponseParser.kt $SRC/AutomaticAnswerEngine.kt"
echo "=== static_checks"; bash "$HERE/static_checks.sh" || rc=1
run "tes 17.7" com.ilham.floatingbrowser.Tests177Kt "$HERE/spec_instruction.txt" $CORE "$HERE/Tests177.kt"
run "regresi engine 17.5A" com.ilham.floatingbrowser.EngineTestsKt "" $CORE "$ROOT/tools/stage175a-tests/EngineTests.kt"
run "regresi stage15 (matcher)" com.ilham.floatingbrowser.AnswerMatchTestsKt "" $CORE "$ROOT/tools/stage15-tests/AnswerMatchTests.kt"
run "regresi stage17 (controller)" com.ilham.floatingbrowser.AutoAnswerTestsKt "" $CORE "$ROOT/tools/stage17-tests/AutoAnswerTests.kt"
echo; [ $rc -eq 0 ] && echo "SEMUA TES LULUS" || echo "ADA TES GAGAL"
exit $rc
