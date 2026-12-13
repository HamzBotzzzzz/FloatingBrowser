# Arsitektur Stage 17.5A

```
POINTER HYBRID (independen; Stage 9.2 + 11)
  Pointer Overlay -> ✓ -> HybridExtractionController (Stage 11)
     -> extractionListener (FloatingService) -> sendToAiMode(teks terpadu: soal + pertanyaan + semua opsi)
     -> AiModePrompt -> Google AI Mode (WebView)            [berhenti di sini: tanpa parser/match/nav/sinkronisasi]

AUTOMATIC ANSWER (Stage 17 UI -> engine)
  AutomaticAnswerWindow --Start/Stop/limit--> AutomaticAnswerEngine --snapshot--> AutomaticAnswerWindow
  AutomaticAnswerEngine
     |- AutomaticAnswerController  state machine, lifecycle, counter, retry, timeout, duplicate guard
     |- Stage 13  QuestionParser          (dari teks ekstraksi apa adanya)
     |- Stage 12  AiSyncPort -> AiResponseSyncAdapter -> AiResponseProvider
     |- Stage 15  AnswerMatcher + AnswerMatchStore
     |- Stage 14  NavigationDetectionController + NavigationStore
     |- Stage 16  UiActionController
     '- AutomaticAnswerHost (diimplementasikan FloatingService): jendela, WebView, Accessibility, OCR nav, internet
  Input ekstraksi: HybridExtractionController (instance TUNGGAL, sama dengan Pointer)
     -> HybridExtractionAdapter -> AutoExtractionResult -> engine.onExtraction(...)  (hanya saat batch aktif)
```

Aturan kepemilikan:
- Engine memiliki semua modul Stage 12-16; FloatingService tidak membuat/menjalankannya (dijaga `static_checks.py`).
- Satu-satunya titik bersama Pointer dan Automatic Answer: instance `HybridExtractionController`, WebView/BrowserWindow, `ScreenGrabber`, dan `lastPointerRegion` (salinan baca-saja area Pointer terakhir). Tidak ada lifecycle yang saling bergantung: menutup/menjalankan/menghentikan Automatic Answer tidak memanggil fungsi Pointer Overlay; Pointer hanya DIBLOKIR membuka saat batch aktif (baca `autoActive`), dan batch menolak start bila Pointer aktif.
- Satu `AutomaticAnswerController`, satu `HybridExtractionController`; tidak ada OCR/ekstraksi baru.
