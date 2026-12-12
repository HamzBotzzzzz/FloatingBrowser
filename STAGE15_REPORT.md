# Stage 15 — Answer Matching

Prinsip: EXTEND, DON'T REPLACE. Stage 15 hanya menghasilkan keputusan pencocokan terstruktur. Tidak ada klik, tidak ada pemilihan opsi di aplikasi target, tidak ada Next, tidak ada navigasi/batch/loop otomatis.

Catatan: ZIP Stage 14 tidak diunggah ulang; pekerjaan dilanjutkan dari hasil Stage 14 buatan sesi ini (STAGE14 sudah termasuk di sini).

## Alur
Stage 11 Extraction -> Stage 13 `ParsedQuestion` -> Stage 12 `AiResponseResult` -> **Stage 15 `AnswerMatcher.match(parsed, aiResult)`** -> `AnswerMatchStore`.
`questionId` dipakai sebagai penghubung: id respons AI harus sama dengan id pertanyaan, jika tidak -> `QUESTION_ID_MISMATCH`.
Stage 14 tetap independen (`NavigationStore`). Untuk Stage 16: `FloatingService.latestAnswerDecision()` / `AnswerMatchStore.decision(navigationStore, now)` -> `AnswerDecision(match, navigation)`; `readyForInteraction` hanya petunjuk (MATCHED + navigasi utama jelas), bukan izin klik.

## Logika (`AnswerMatcher`)
Prioritas bukti: label eksplisit ("Jawaban: B", "Answer is (C)", "B. Bandung" yang teksnya sejalan) > label polos ("B", "(c)") > baris verdict per opsi (benar/salah, ✅/❌) > teks opsi (frasa jawaban persis/termuat, segmen tebal, seluruh respons persis) > penyebutan dalam penjelasan > kemiripan.
- Normalisasi: kapitalisasi, spasi, tanda baca, diakritik, markdown, desimal ("3,14" = "3.14").
- Angka: label vs posisi vs nilai teks opsi diperiksa bersama; bila bisa ditafsirkan dua cara ("Jawaban: 4" dengan opsi 4/9/16/25 berlabel 1–4) -> AMBIGUOUS.
- Penjelasan panjang: hanya penanda jawaban yang dihitung; opsi lain yang disebut dalam penjelasan, label bernegasi ("A salah"), dan gema daftar opsi tidak dihitung sebagai jawaban.
- Beberapa jawaban ("A atau B", dua cue berbeda), label vs teks bertentangan, opsi bermirip (jawaban non-persis) -> AMBIGUOUS, tanpa memilih.
- Kemiripan teks tidak pernah MATCHED secara default (selalu NEEDS_REVIEW); angka yang berbeda -> kemiripan 0. Dapat diubah lewat `AnswerMatchConfig.allowSimilarityMatched`.
- Ragu-ragu ("mungkin", "probably"), hanya penyebutan tanpa cue, parse Stage 13 NEEDS_REVIEW, opsi < 2 -> NEEDS_REVIEW. AI menolak menjawab, label tak dikenal, jawaban di luar opsi -> NO_MATCH. Respons kosong / AI gagal -> INVALID_RESPONSE.
- `matchedOption*` hanya terisi bila MATCHED; kandidat (urutan opsi asli) tersedia untuk tinjauan. Respons asli AI dan timestamp selalu disimpan. `confidence` adalah skor heuristik, BUKAN probabilitas terkalibrasi. Semua ambang ada di `AnswerMatchConfig`.

## File baru
`AnswerMatchModels.kt` (status, metode, hasil, config, `AnswerDecision`, `AnswerMatchStore`), `AnswerMatcher.kt`, `res/values/s15_strings.xml`, `tools/stage15-tests/{AnswerMatchTests.kt,run_tests.sh}`, `STAGE15_REPORT.md`

## File diubah (hanya penambahan; 0 baris lama dihapus)
`FloatingService.kt` — `answerStore`, `pendingParsed` (diisi di `sendToAiMode` sebelum `aiProvider.begin`), pencocokan di `aiListener.onResult` + toast status, `latestAnswerDecision()`.
Tidak diubah: Pointer/OCR/Accessibility, filter, Stage 12 (provider/monitor/validator), Stage 13 (parser), Stage 14 (deteksi navigasi).

## Pengujian
- `tools/stage15-tests/run_tests.sh`: 90 cek lulus, 0 gagal (JVM murni): label A–D, angka, teks opsi, penjelasan panjang, kapitalisasi/tanda baca, ambigu, di luar opsi, id mismatch, opsi nyaris sama, hedge, kemiripan, store/decision, multi-thread.
- Regresi: `tools/stage14-tests/run_tests.sh` tetap 101 lulus.

## BELUM dilakukan
- **Build Gradle/APK**: tidak dapat dijalankan di lingkungan ini (Android Gradle Plugin tidak dapat diunduh, tidak ada Android SDK). Perubahan di `FloatingService.kt` belum dikompilasi; jalankan `assembleDebug` di mesin dengan SDK.
- Tidak diuji di perangkat Android atau dengan respons Google AI Mode nyata. Pola kalimat jawaban ("Jawaban:", "Answer is") adalah heuristik; format respons nyata bisa berbeda dan hasilnya akan turun ke NEEDS_REVIEW/NO_MATCH, bukan menebak. Label romawi (i, ii) belum dikenali sebagai jawaban label.
