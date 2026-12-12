# Stage 13 — Question & Option Parser

## Alur
Stage 11 Extraction -> `QuestionParser.parse` -> `ParsedQuestion` (+`AnswerOption`) -> (hanya VALID) -> `QuestionPayload.fromParsed` -> Stage 12 AI Request.
`questionId` dibuat sekali oleh parser dan dipakai sebagai `QuestionPayload.id` -> `AiResponseResult.questionId`. Parsing dilakukan satu kali per ekstraksi.

## File baru
- `QuestionParser.kt` — ParsedQuestion, AnswerOption, ParsingStatus, ParseIssue, ParserConfig, QuestionParser
- `res/values/s13_strings.xml`, `STAGE13_REPORT.md`

## File diubah
- `AiModels.kt` — AnswerOption lama dihapus (pindah ke QuestionParser.kt, `label`/`text`/`toString()` tetap); `QuestionPayload` + `parsingStatus`, `fromParsed()`; `fromExtractedText()` kini memakai parser.
- `FloatingService.kt` — parse di `extractionListener.onSuccess`; gerbang `REQUIRE_VALID_PARSE`; `sendToAiMode(ParsedQuestion)`; `parseFailureMessage`. Isi prompt ke AI tidak berubah (memakai teks ekstraksi asli).

## Perubahan perilaku (disengaja)
- Teks tanpa opsi (soal uraian), opsi tidak lengkap/ambigu, atau teks > 1500 karakter TIDAK dikirim ke AI (toast alasan, bisa pilih ulang). Untuk perilaku Stage 12 (kirim semua) ubah `REQUIRE_VALID_PARSE` menjadi `false`.
- Baris UI yang dikenali (Next, Submit, "Soal 3 dari 10", timer mm:ss, dll.) dibuang sebelum parsing dan dicatat di `removedNoise`.

## Tidak diubah
Pointer Hybrid, OCR, Accessibility, filtering, WebView, logika Stage 12 (monitor/validator/provider).

## Pengujian (JVM dengan stub Android; BUKAN di perangkat)
Parser 40 cek lulus; regresi Stage 12 51 cek lulus; Stage 11 lulus; tidak ada galat sintaks di seluruh source.
## Belum diuji
Build Gradle/APK, jalan di perangkat, OCR nyata, Google AI Mode nyata, kompilasi penuh FloatingService/MainActivity. Heuristik bisa menandai soal sah sebagai NEEDS_REVIEW; jumlah opsi sebenarnya tidak bisa diverifikasi.
