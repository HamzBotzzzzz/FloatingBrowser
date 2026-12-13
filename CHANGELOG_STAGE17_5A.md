# Changelog Stage 17.5A (dari Stage 17) — Automatic Answer Architecture Migration

Fokus: pemisahan arsitektur + integrasi controller. Refinement parser/matching/navigation/verification = Stage 17.5B.

## File baru
- `AutomaticAnswerEngine.kt` — pemilik orkestrasi Stage 12-16 (Kotlin murni). Memiliki `AutomaticAnswerController` (state machine Stage 17, dipakai ulang), parser (13), `AnswerMatchStore`+`AnswerMatcher` (15), `NavigationStore`+`NavigationDetectionController` (14), `UiActionController` (16), dan sinkronisasi AI (12) lewat `AiSyncPort`. Antarmuka ke Android: `AutomaticAnswerHost`. Antarmuka ekstraksi: `AutoExtractionResult`.
- `AutomaticAnswerBindings.kt` — adapter Android: `AiResponseSyncAdapter` (membungkus `AiResponseProvider` yang tidak diubah) dan `HybridExtractionAdapter` (hasil Stage 11 -> `AutoExtractionResult`, teks tidak diubah).
- `AiModePrompt.kt` — format prompt AI Mode Stage 9.2 (kalimat pembuka + teks apa adanya, potong 1500).
- `tools/stage175a-tests/`: `EngineTests.kt` (55 cek), `static_checks.py` (131 cek), `run_tests.sh`.

## File diubah
- `FloatingService.kt` (hanya ini):
  - Dihapus dari service: `aiProvider`, `answerStore`, `pendingParsed`, `parserConfig`, `uiController`, `navigationController`, `navigationStore`, `autoController`, `autoPorts`, `aiListener`, `navigationListener`, `uiListener`, `dispatchToAiMode`, `AiDispatch`, `parseFailureMessage`, `requestNavigationDetection`, `REQUIRE_VALID_PARSE`.
  - Ditambah: `autoEngine`, `autoHost` (hanya fakta/aksi Android: jendela, WebView, Accessibility, OCR navigasi, internet), `autoWindow` tetap.
  - Jalur Pointer dikembalikan ke Stage 9.2/11: `extractionListener.onSuccess` -> `sendToAiMode(text)` dengan teks terpadu; tanpa parser, gerbang `REQUIRE_VALID_PARSE`, sinkronisasi AI, pencocokan, atau deteksi navigasi.
  - Routing hasil ekstraksi ke batch lewat `autoEngine.onExtraction(HybridExtractionAdapter...)` hanya saat batch aktif.
  - Aksi manual adb (`ACTION_DETECT_NAVIGATION`, `ACTION_RUN_UI_CYCLE`, `ACTION_STOP_UI_CYCLE`, `ACTION_STOP_AUTO_ANSWER`), `latestAnswerDecision()`, `latestNavigation()` dipertahankan, kini lewat engine.

## Tidak diubah
`HybridExtractionController`, `PointerOverlay`, `AccessibilityReaderService`, `AiResponse*`, `QuestionParser`, `Navigation*`, `AnswerMatcher`, `UiAction*`, `AutomaticAnswerController`, `AutoAnswerModels`, `AutomaticAnswerWindow`, `ModeMenuWindow`, `MainActivity`, manifest, resource, `build.gradle.kts`.

## Perubahan perilaku yang disengaja
1. **Pointer**: soal esai / teks tanpa opsi / opsi tidak lengkap kini kembali terkirim ke AI Mode (tidak lagi diblokir parser Stage 13). Pointer tidak lagi memantau/memvalidasi respons AI (Stage 12) dan tidak lagi menampilkan toast pencocokan/deteksi navigasi.
2. **Automatic Answer** tidak lagi memanggil `closePointerOverlay()` / `savedSelection = null` saat membuka AI Mode.
3. **Jalur manual adb Stage 16** (`RUN_UI_CYCLE`) hanya bekerja untuk soal terakhir yang diproses Automatic Answer (Pointer tidak lagi menghasilkan data parse/match).
