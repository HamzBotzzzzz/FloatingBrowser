#!/usr/bin/env bash
# Kompilasi inti Stage 16 (Kotlin murni) + Stage 12-15 yang dipakai + tes, lalu jalankan di JVM.
# Tanpa Android SDK / jaringan. Pemakaian: tools/stage16-tests/run_tests.sh [direktori-lib-gradle]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../app/src/main/java/com/ilham/floatingbrowser"
LIB="${1:-/opt/gradle-8.14.3/lib}"
OUT="$(mktemp -d)"
CP="$LIB/kotlin-compiler-embeddable-2.0.21.jar:$LIB/kotlin-stdlib-2.0.21.jar:$LIB/kotlin-script-runtime-2.0.21.jar:$LIB/kotlin-reflect-2.0.21.jar:$LIB/kotlin-daemon-embeddable-2.0.21.jar:$LIB/trove4j-1.0.20200330.jar:$LIB/annotations-24.0.1.jar:$LIB/kotlinx-coroutines-core-jvm-1.6.4.jar"
java -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$LIB/kotlin-stdlib-2.0.21.jar" \
  -d "$OUT" "$SRC/NavigationModels.kt" "$SRC/NavigationDetector.kt" "$SRC/NavigationStore.kt" \
  "$SRC/NavigationDetectionController.kt" "$SRC/QuestionParser.kt" "$SRC/AiModels.kt" \
  "$SRC/AnswerMatchModels.kt" "$SRC/AnswerMatcher.kt" \
  "$SRC/UiInteractionModels.kt" "$SRC/UiInteractionHandlers.kt" "$SRC/UiActionController.kt" "$HERE/UiInteractionTests.kt"
java -cp "$OUT:$LIB/kotlin-stdlib-2.0.21.jar" com.ilham.floatingbrowser.UiInteractionTestsKt
