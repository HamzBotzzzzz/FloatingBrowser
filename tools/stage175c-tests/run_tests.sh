#!/usr/bin/env bash
# Stage 17.5C: tes integrasi end-to-end JVM (tanpa Android/Gradle). Engine + parser + matcher + navigasi + UI sungguhan.
# Pemakaian: KOTLINC=/path/ke/kotlinc tools/stage175c-tests/run_tests.sh   (KOTLIN_STDLIB=... bila stdlib tidak di ../lib/kotlin-stdlib.jar)
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../app/src/main/java/com/ilham/floatingbrowser"
KOTLINC="${KOTLINC:-kotlinc}"
KBIN="$(command -v "$KOTLINC" || echo "$KOTLINC")"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$(dirname "$KBIN")/../lib/kotlin-stdlib.jar}"
OUT="$(mktemp -d)"
"$KOTLINC" -nowarn -d "$OUT" $SRC/NavigationModels.kt $SRC/NavigationDetector.kt $SRC/NavigationStore.kt $SRC/NavigationDetectionController.kt \
  $SRC/QuestionParser.kt $SRC/AiModels.kt $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt \
  $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt $SRC/AutoAnswerModels.kt $SRC/AutomaticAnswerController.kt \
  $SRC/AiModePrompt.kt $SRC/AutomaticAnswerEngine.kt "$HERE/Tests175C.kt" 2>&1 | grep -v '^warning\|Picked up'
java -cp "$OUT:$KOTLIN_STDLIB" com.ilham.floatingbrowser.Tests175CKt 2>&1 | grep -v "Picked up"
