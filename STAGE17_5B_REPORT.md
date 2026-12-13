# Stage 17.5B — Laporan

Dasar: Stage 17.5A (arsitektur engine tidak diubah; AutomaticAnswerEngine tidak dibuat ulang; UI Stage 17 tidak diubah). Tidak ada Gradle/APK/ZIP final.

## Pointer
Tidak diubah. File Pointer (FloatingService, HybridExtractionController, AiModePrompt, PointerOverlay) identik dengan 17.5A (dibandingkan dengan `diff -rq` terhadap ZIP asli); pemeriksaan statis independensi 131 lulus.

## Perilaku parser, sebelum → sesudah
Parser 17.5A dan 17.5B dijalankan pada masukan yang sama:
| Kasus | 17.5A | 17.5B |
|---|---|---|
| Soal + instruksi, timer, progres, tombol Next/Simpan & Lanjut, skor | NEEDS_REVIEW (SUSPICIOUS_TRAILING_TEXT) | VALID, 4 opsi |
| Footer "© … / URL" setelah baris kosong | NEEDS_REVIEW (SUSPICIOUS_TRAILING_TEXT) | VALID |
| Semua opsi 4 baris (terakhir 5) | NEEDS_REVIEW (SUSPICIOUS_TRAILING_TEXT) | VALID |
| "… Vitamin C." di akhir opsi | NEEDS_REVIEW (INCOMPLETE_OPTIONS, EMPTY_OPTION; 2 opsi) | VALID, 4 opsi |
| Opsi tanpa label | INVALID (NO_OPTIONS) | VALID, 4 opsi (labelScheme NONE) |
| 9 opsi A–I | VALID tetapi hanya 8 opsi (I terlewat) | VALID, 9 opsi |
| 11 opsi bernomor | VALID tetapi hanya 10 opsi | VALID, 11 opsi |
Penyebab SUSPICIOUS_TRAILING_TEXT: (1) teks UI di bawah opsi terakhir tidak dikenali sebagai noise; (2) batas tetap 3 baris untuk opsi terakhir menolak opsi multi-baris yang sah. Keduanya diperbaiki di sumbernya. Paragraf tambahan yang tidak dikenal setelah baris kosong tetap ditolak (diuji).

## Answer Matching
optionId/questionId dipakai; sidik jari soal mencegah pemakaian hasil lama; jumlah opsi tidak diasumsikan; huruf kecil, awalan "Opsi X", normalisasi spasi/kapital; opsi tanpa label hanya cocok lewat teks; jawaban ganda tetap AMBIGUOUS; label di luar opsi NO_MATCH.

## Navigation Detection
Next/Continue dibedakan dari Submit/Finish (ujian tidak dikirim lewat jalur "soal berikutnya"); Submit/Finish tetap tidak diklik otomatis (NAV_UNSAFE_TYPE). Konteks halaman: tombol header di atas soal dikurangi skornya; opsi bertuliskan "Selesai" tidak pernah jadi tombol.

## UI Interaction & Verification
Klik hanya bila: soal aktif = questionId, sidik jari cocok, parse VALID, opsi target ada & terlihat & aktif, mayoritas opsi masih tampil, opsi lain belum terpilih, target belum terpilih. Setelah klik: verifikasi pilihan pada layar terbaru dan verifikasi pindah halaman (sudah ada sejak Stage 16; tes 17.5B menegaskan klik Next tanpa perpindahan halaman TIDAK dianggap berhasil, dan 1 klik per langkah).

## Tes yang benar-benar dijalankan (kompiler Kotlin 1.9.24, JVM; tanpa Gradle)
- `tools/stage175b-tests/run_tests.sh` (baru): 88 lulus, 0 gagal — parser, matcher, navigasi, siklus UI dengan aplikasi palsu (6 opsi, tanpa label, opsi berubah, sidik jari berbeda, parse tidak valid, opsi lain terpilih, sudah terpilih, soal berganti, klik Next tanpa efek).
- Regresi lama via `tools/stage175a-tests/run_tests.sh` setelah semua perubahan: statis 131, engine 55, Stage 14 101, Stage 15 90, Stage 16 164, Stage 17 78 — semua lulus. Satu ekspektasi Stage 14 diubah sengaja (lihat changelog); sebelum diubah, tes itu gagal tepat karena perubahan perilaku ini.
- Run pertama tes 17.5B menemukan 5 bug (penanda "Opsi A:" ganda, daftar berawal di tengah kalimat terpilih, verdict "Opsi B salah" tak terbaca, batas baris terlalu ketat pada tes saya, skenario tes terlalu lemah); semuanya diperbaiki dan dijalankan ulang.

## Belum dapat dilakukan
- Kompilasi Android (FloatingService, Bindings, Window, Accessibility walker) dan semua uji di perangkat: tidak ada Android SDK. Perubahan 17.5B tidak menyentuh file-file itu, tetapi build Gradle Anda tetap yang menentukan.
- Tidak diuji dengan teks ekstraksi OCR/Accessibility nyata dari aplikasi ujian sungguhan; pola noise/footer dibuat dari contoh umum, bukan dari aplikasi Anda.

## Masalah tersisa / keputusan yang perlu Anda ketahui
1. Opsi tanpa label bersifat heuristik (butuh baris tanya berakhiran ?/: dan 2–10 baris pendek). Opsi tak berlabel yang multi-baris tidak dapat dipisahkan dan ditolak.
2. `NavigationVerifier` memakai parser yang sama; halaman pasca-navigasi yang berisi "pertanyaan?" + 2 baris pendek bisa terbaca sebagai soal baru.
3. `contentBounds` hanya tersedia pada jalur siklus UI (Stage 16). Deteksi navigasi manual/Stage 14 dari Accessibility walker belum memasoknya, jadi di sana perilaku header-vs-tombol belum aktif.
4. Kebijakan baru: jawaban lain yang sudah terpilih tidak ditimpa (NEEDS_REVIEW). Bila aplikasi ujian Anda sering menampilkan jawaban lama terpilih, set `UiInteractionConfig(overridePreselected = true)` di AutomaticAnswerEngine.
5. Label huruf kecil polos ("jawaban: c") dan awalan "Opsi/Option X" diterima oleh matcher; pola ini diuji pada contoh, bukan pada keluaran Google AI Mode nyata.
6. Tidak ada ZIP final (dijadwalkan Stage 17.5C).

## File yang diubah
app/src/main/java/com/ilham/floatingbrowser/: QuestionParser.kt, AnswerMatcher.kt, AnswerMatchModels.kt, NavigationModels.kt, NavigationDetector.kt, UiInteractionModels.kt, UiInteractionHandlers.kt, UiActionController.kt, AutomaticAnswerEngine.kt (1 baris).
tools/: stage14-tests/NavigationTests.kt (1 ekspektasi), stage175b-tests/ (baru: Tests175B.kt, run_tests.sh).
Dokumen: CHANGELOG_STAGE17_5B.md, STAGE17_5B_REPORT.md.
