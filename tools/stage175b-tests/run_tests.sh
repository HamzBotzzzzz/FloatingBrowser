#!/usr/bin/env bash
# Stage 17.5B: tes JVM terfokus (tanpa Android/Gradle) untuk parser, matcher, navigasi, dan verifikasi UI.
# Pemakaian: KOTLINC=/path/ke/kotlinc/bin/kotlinc tools/stage175b-tests/run_tests.sh
# Untuk regresi lengkap gunakan tools/stage175a-tests/run_tests.sh (tes lama, tidak diubah selain 1 ekspektasi Stage 14).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../app/src/main/java/com/ilham/floatingbrowser"
KOTLINC="${KOTLINC:-kotlinc}"
KBIN="$(command -v "$KOTLINC" || echo "$KOTLINC")"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$(dirname "$KBIN")/../lib/kotlin-stdlib.jar}"
OUT="$(mktemp -d)"
"$KOTLINC" -nowarn -d "$OUT" $SRC/NavigationModels.kt $SRC/NavigationDetector.kt $SRC/NavigationStore.kt $SRC/NavigationDetectionController.kt \
  $SRC/QuestionParser.kt $SRC/AiModels.kt $SRC/AnswerMatchModels.kt $SRC/AnswerMatcher.kt $SRC/UiInteractionModels.kt \
  $SRC/UiInteractionHandlers.kt $SRC/UiActionController.kt "$HERE/Tests175B.kt" 2>&1 | grep -v '^warning\|Picked up'
java -cp "$OUT:$KOTLIN_STDLIB" com.ilham.floatingbrowser.Tests175BKt 2>&1 | grep -v "Picked up"
