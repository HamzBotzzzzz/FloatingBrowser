# STAGE 17.7.1 — Laporan

## 1. Ringkasan
Perbaikan kepatuhan format respons AI, Response Parser, dan penyusunan opsi untuk Automatic Answer, berdasarkan dua kegagalan nyata Stage 17.7
(soal nomor 5 = NO_MATCH, soal nomor 3 = AMBIGUOUS). Pointer tidak diubah. Tidak ada Gradle build / APK.

## 2. Strict prompt
Instruksi default sama persis dengan spesifikasi (dites: `INSTRUCTION == spec`, dan static check membandingkan teks source). Instruksi pertama, lalu `Soal:` dan `Opsi:` dengan
seluruh opsi hasil ekstraksi dalam satu payload; jumlah opsi dinamis; tombol UI tidak masuk; opsi tidak diubah isinya.

## 3. Penyebab kasus A (soal nomor 5, NO_MATCH)
- AI menjawab `D. crowded`. Prompt 17.7 memuat baris yang persis sama (`D. crowded`, opsi D).
- Halaman AI Mode menampilkan prompt dalam bubble yang diciutkan/terpotong, sehingga ekor prompt tidak ditemukan dan `AiResponseExtractor.answerFrom` memakai jalur cadangan
  yang membuang SETIAP baris >= 8 karakter yang termuat dalam prompt. Baris jawaban ikut terbuang; tersisa kalimat lanjutan
  ("Apakah Anda ingin melanjutkan ke soal nomor 6 ...?").
- Parser menerima teks tanpa jawaban -> `NO_MATCH` (`no_answer_found`), cocok dengan layar `NO_MATCH:NO_MATCH`.
- Jadi bukan AI yang salah, bukan parser, dan bukan Answer Matching: jawabannya hilang sebelum parser. Terbukti di tes A.2-A.3 (konfigurasi 17.7 menghilangkan baris dan mereproduksi hasil yang sama),
  dan A.4-A.6 (konfigurasi 17.7.1 -> ANSWER D -> MATCHED opsi "crowded").
- Perbaikan: filter per baris dimatikan untuk Automatic Answer; gema prompt dibuang per blok oleh parser (jawaban tunggal dipertahankan).

## 4. Penyebab kasus B (soal nomor 3, AMBIGUOUS)
- Label di layar A, B, C, E (D tidak ada). Penanganan "rel label" Stage 17.6 hanya membuang label yang berurutan penuh (A B C D), jadi huruf label A, B, C, E tidak dibuang dan ikut menjadi
  OPSI. Daftar opsi: `A | Goldfish and crab | B | Goldfish and cuttlefish | ...` dengan kunci posisional A..H. Pada prompt, "B" menjadi opsi kedua = "Goldfish and crab".
- AI menjawab `B. Goldfish and cuttlefish` (benar secara makna). Parser mendapati kunci B menunjuk "Goldfish and crab" sedangkan isinya sama persis dengan opsi lain ->
  `label_text_conflict` -> `AMBIGUOUS` (cocok dengan layar `AMBIGUOUS:AMBIGUOUS`). Penolakan itu benar untuk data rusak itu; standar validasi tidak diturunkan.
- Terbukti di tes B.0 (struktur 17.7 -> AMBIGUOUS label_text_conflict). Perbaikan: `AutoAnswerOptionRepair` memulihkan 4 opsi berkunci A,B,C,E; B.1-B.5 lulus untuk empat varian teks (rel, berselang-seling, + judul "Jawaban", inline "E." menempel).
- B.6: label yang tidak sesuai isi (`A. Goldfish and cuttlefish`) tetap AMBIGUOUS.

## 5. Hasil tes yang benar-benar dijalankan (kotlinc 2.0.21 di JVM; tanpa Gradle)
`tools/stage1771-tests/run_tests.sh`:
- static checks 17.7.1: 26 lulus, 0 gagal
- Tests1771: 64 lulus, 0 gagal (prompt strict; jawaban murni; jawaban + lanjutan/link/penjelasan; dua jawaban bertentangan; kosong; CANNOT_DETERMINE; AMBIGUOUS;
  label tidak tersedia; kasus A dan B; diagnosis; Pointer default)
- Tests177 (regresi prompt/parser/integrasi engine): 138 lulus, 0 gagal
- Stage 15 (matcher): 90 lulus; Stage 17 (controller): 78 lulus
- Kompilasi inti dengan `-language-version 1.9` (front-end K1 seperti Kotlin 1.9.24): source lama mereproduksi galat CI `AutoAnswerResponseParser.kt:222:17`; source baru bersih.
Satu tes sempat menunjukkan bug saya sendiri (aturan "abaikan daftar opsi" memilih A saat AI mencantumkan semua opsi); aturan itu dihapus dan kini AMBIGUOUS.

## 6. Batasan yang tersisa
- Log mentah dari perangkat tidak ada. Teks halaman pada tes kasus A dan B DIREKONSTRUKSI dari screenshot dan dari perilaku kode; itu menjelaskan kedua gejala secara tepat, tetapi bukan bukti dari log asli.
  Pada uji berikutnya, baris log `Auto diag:` akan menunjukkan opsi, respons mentah, dan kandidat sebenarnya untuk memastikan.
- Tidak diuji di perangkat/APK dan tidak ada Gradle build; file Android (FloatingService, UI) tidak berubah dan tidak dikompilasi di sini.
- Perbaikan opsi hanya untuk pola yang jelas (label menaik, jumlah label = jumlah isi, paling banyak satu sisa baris di ujung). Pola lain tetap dikembalikan apa adanya.
  Pada soal yang pulih lewat pola "label melompat" inline, status `INCOMPLETE_OPTIONS` dipulihkan menjadi VALID hanya bila itu satu-satunya catatan.
- Interaksi klik (Stage 16) memakai opsi hasil perbaikan; belum divalidasi di layar nyata untuk label E.
- Bila bubble prompt hanya menampilkan sebagian baris opsi (tanpa "Opsi:"/"Soal:"), baris itu tidak dikenali sebagai gema dan berujung AMBIGUOUS (gagal aman, bukan klik salah).
- AI yang mengabaikan prompt tetap ditangani parser, tetapi kepatuhan prompt strict belum diukur pada Google AI Mode sebenarnya.

## 7. Pointer
Tidak berubah: `FloatingService`, `AiModePrompt`, `HybridExtractionController`, `PointerOverlay`, `QuestionParser`, `AnswerMatcher`, `OptionControlAssociation`, controller Stage 17 identik byte-per-byte dengan 17.7
(hash terverifikasi). Satu-satunya titik bersama, `AiResponseConfig`/`AiResponseExtractor`, memakai default lama (`dropPromptEchoLines = true`) sehingga perilaku Pointer sama.
