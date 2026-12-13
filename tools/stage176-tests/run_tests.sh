#!/usr/bin/env bash
# Stage 17.6: tes JVM terfokus (tanpa Android/Gradle) untuk parser (rail tombol), asosiasi opsi->kontrol, dan siklus UI.
# Pemakaian: KOTLINC=/path/ke/kotlinc tools/stage176-tests/run_tests.sh   (KOTLIN_STDLIB=... bila stdlib tidak di ../lib/kotlin-stdlib.jar)
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../app/src/main/java/com/ilham/floatingbrowser"
KOTLINC="${KOTLINC:-kotlinc}"
KBIN="$(command -v "$KOTLINC" || echo "$KOTLINC")"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$(dirname "$KBIN")/../lib/kotlin-stdlib.jar}"
OUT="$(mktemp -d)"
"$KOTLINC" -nowarn -d "$OUT" $SRC/NavigationModels.kt $SRC/NavigationDetector.kt $SRC/NavigationStore.kt $SRC/NavigationDetectionController.kt \
  $SRC/QuestionParser.kt $SRC/AiModels.kt $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt \
  $SRC/OptionControlAssociation.kt $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt "$HERE/Tests176.kt" 2>&1 | grep -v '^warning\|Picked up'
java -cp "$OUT:$KOTLIN_STDLIB" com.ilham.floatingbrowser.Tests176Kt 2>&1 | grep -v "Picked up"
