# Changelog Stage 17 (dari Stage 16)

## File baru
- `app/src/main/java/com/ilham/floatingbrowser/AutoAnswerModels.kt` — model/enum/config/snapshot + antarmuka `AutoAnswerPorts` (Kotlin murni).
- `app/src/main/java/com/ilham/floatingbrowser/AutomaticAnswerController.kt` — orkestrator batch + state machine (Kotlin murni).
- `app/src/main/java/com/ilham/floatingbrowser/AutomaticAnswerWindow.kt` — jendela floating Automatic Answer (hanya tampilan).
- `app/src/main/res/values/s17_strings.xml`, `res/color/s17_btn_primary_text.xml`, `res/color/s17_btn_outline_text.xml`, `res/drawable/ic_s17_auto.xml`.
- `tools/stage17-tests/AutoAnswerTests.kt`, `tools/stage17-tests/run_tests.sh` (BELUM dijalankan; lihat laporan).
- `STAGE17_REPORT.md`, `CHANGELOG_STAGE17.md`.

## File diubah
- `ModeMenuWindow.kt`: parameter baru `onAutomatic`, item menu "AUTOMATIC ANSWER" (setelah Pointer Mode), lebar menu 216 -> 252 dp agar label muat.
- `FloatingService.kt` (hanya penambahan + satu refactor mekanis, lihat di bawah):
  - Penambahan: `autoController`, `autoWindow`, `autoPorts` (penyambung ke mesin Stage 11-16), `lastPointerRegion` (salinan area Pointer terakhir; hanya dibaca), `openAutoAnswer/closeAutoAnswer/raiseAutoWindow/releaseAutoAnswer`, aksi `ACTION_STOP_AUTO_ANSWER`.
  - Routing: `extractionListener`, `aiListener`, `uiListener` meneruskan event ke controller HANYA saat batch aktif (`autoActive`); bila tidak aktif jalurnya identik dengan Stage 16.
  - Guard: `runPrimaryEngine` juga mengizinkan batch aktif; `openPointerMode()` menolak (toast) saat batch aktif; `refitToScreen`/`onDestroy` ikut mengurus jendela dan controller baru.
  - Refactor mekanis: isi `sendToAiMode` dipindah ke `dispatchToAiMode()` yang mengembalikan hasil (`AiDispatch`), supaya Pointer dan Automatic Answer memakai SATU jalur pengiriman. `sendToAiMode` memetakan hasil ke `failAndRetry` dengan pesan yang sama seperti sebelumnya.

## Tidak diubah
Hybrid Detector / Pointer Hybrid / `PointerOverlay`, `HybridExtractionController`, Accessibility (Stage 11), `AiResponse*` (Stage 12), `QuestionParser` (13), `Navigation*` (14), `AnswerMatcher` (15), `UiAction*`/`UiInteraction*` (16), `MainActivity`, manifest, `build.gradle.kts` (tanpa dependency baru).
