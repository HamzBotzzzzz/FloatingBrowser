# CHANGELOG — Stage 17.5C (Final Integration & Delivery)

Dasar: Stage 17.5B. Tidak ada Gradle/assemble/APK yang dijalankan.

## Kode aplikasi
- Tidak ada perubahan pada source `app/` (Kotlin, resource, manifest, Gradle). Hasil pemeriksaan integrasi tidak menemukan bug dalam cakupan 17.5C, sehingga tidak ada perbaikan yang perlu dibuat. Pointer, Floating Browser lama, package name, ikon, permission, dan dependency tidak disentuh.

## Tes / tooling (baru)
- `tools/stage175c-tests/Tests175C.kt` + `run_tests.sh`: tes integrasi end-to-end JVM. AutomaticAnswerEngine, QuestionParser (17.5B), AnswerMatcher, NavigationDetector, UiActionController dan controller Stage 17 yang SUNGGUHAN dijalankan; yang palsu hanya aplikasi ujian simulasi (noise timer/progres, 4 opsi berlabel, Next/Finish), teks ekstraksi (diambil dari layar simulasi) dan sinkronisasi AI.
- 35 asersi: batch penuh limit 5, jawaban basi, Stop di tiap fase, error AI, klik Next tanpa efek, jawaban lama terpilih, soal terakhir (Finish), release.

## Dokumen
- CHANGELOG_STAGE17_5C.md, STAGE17_5C_FINAL_REPORT.md (baru). Dokumen 17.5A/17.5B disertakan tanpa perubahan.
