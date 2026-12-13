# CHANGELOG — Stage 17.7 (AI Prompt Contract & Response Parsing)

Dasar: Stage 17.6. Tidak ada engine/controller baru; `AutomaticAnswerEngine` tetap pemilik orkestrasi.

## Ditambahkan
- `AutoAnswerPrompt.kt` — prompt default Automatic Answer (instruksi persis spesifikasi + `Soal:` + `Opsi:` dengan SELURUH opsi, satu permintaan),
  daftar kunci tampilan per opsi, dan `RESPONSE_CONFIG` (konfigurasi sinkronisasi respons singkat).
- `AutoAnswerResponseParser.kt` — parser respons AI: `parse()` (status ANSWER / EMPTY / CANNOT_DETERMINE / AMBIGUOUS / UNKNOWN_LABEL / NO_MATCH),
  `resolve()` (parse -> validasi ulang lewat `AnswerMatcher` -> `AnswerMatchResult`), `stale()` (respons bukan untuk soal+prompt aktif).
- `AutoSendOutcome.PROMPT_FAILED` + `AutoStopReason.PROMPT_FAILED` + string `s17_err_prompt` (prompt gagal dibentuk).
- `tools/stage177-tests/` — `Tests177.kt` (138 asersi), `static_checks.sh` (26 pemeriksaan), `run_tests.sh`, manifest hash 17.6, `spec_instruction.txt`.

## Diubah
- `AutomaticAnswerEngine.kt`: `sendToAi` memakai `AutoAnswerPrompt.build` (bukan `AiModePrompt.build`); `match` memakai `AutoAnswerResponseParser.resolve`
  dan menolak respons bila soal/sidik jari yang di-prompt berbeda dengan soal aktif (`stale`).
- `AiModels.kt` (`AiResponseConfig`): dua parameter baru dengan default = perilaku lama: `echoMinChars`, `staleDuplicateMinChars`.
- `AiResponseValidator.kt`: pemeriksaan "gema pertanyaan" dan "jawaban identik dengan soal sebelumnya" memakai dua parameter itu.
- `AutomaticAnswerBindings.kt`: `AiResponseSyncAdapter` menerima `config` (default `AutoAnswerPrompt.RESPONSE_CONFIG`).
- `AutomaticAnswerController.kt`: cabang `PROMPT_FAILED`; `detail` kegagalan pencocokan memuat kode parser (mis. `AMBIGUOUS:parser:...`).
- `AutomaticAnswerWindow.kt` + `res/values/s17_strings.xml`: teks error untuk `PROMPT_FAILED` (memakai mekanisme error UI yang ada, tanpa UI baru).
- `tools/stage175a-tests/EngineTests.kt`: satu asersi lama diperbarui (Automatic Answer kini memakai prompt 17.7, bukan prompt Stage 9.2).

## Tidak diubah (dibuktikan hash identik dengan 17.6)
Seluruh file Pointer dan ekstraksi (`FloatingService`, `AiModePrompt`, `HybridExtractionController`, `PointerOverlay`, ...), `QuestionParser`,
`OptionControlAssociation`, `AnswerMatcher`, `AiResponseProvider/Monitor/Extractor`, UI interaksi, navigasi.
