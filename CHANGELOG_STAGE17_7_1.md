# CHANGELOG — Stage 17.7.1 (Strict AI Response & Matching Stabilization)

Floating Browser — Made by Ilham. Dasar: source Stage 17.7. Hanya Automatic Answer yang berubah; Pointer tidak disentuh.

## Perubahan

### Prompt (`AutoAnswerPrompt.kt`)
- `INSTRUCTION` diganti dengan instruksi STRICT dari spesifikasi: satu jawaban akhir, format satu baris `[Kunci]. [Isi jawaban]`, contoh `B. 2`,
  daftar ATURAN KETAT (tanpa pembuka/penjelasan/langkah/referensi/link/tawaran lanjutan/penutup/pengulangan soal/alternatif/Markdown),
  `CANNOT_DETERMINE`, `AMBIGUOUS`, dan "Jangan menebak...". Instruksi tetap menjadi bagian pertama; soal dan SELURUH opsi tetap satu payload (`Soal:` / `Opsi:`).
- `RESPONSE_CONFIG`: `dropPromptEchoLines = false` (lihat akar masalah kasus A).

### Ekstraksi respons (Stage 12, perubahan minimal & berdefault lama)
- `AiModels.kt`: `AiResponseConfig.dropPromptEchoLines: Boolean = true` (default = perilaku lama, dipakai Pointer).
- `AiResponseExtractor.kt`: jalur cadangan (ekor prompt tak ditemukan) hanya membuang baris yang termuat dalam prompt bila `dropPromptEchoLines` true.

### Response Parser (`AutoAnswerResponseParser.kt`)
- `stripPromptEcho`: membuang gema prompt per BLOK (>= 2 baris prompt berurutan yang memuat minimal satu baris non-opsi; tiap baris prompt dikonsumsi
  sebanyak kemunculannya) dan baris terpotong berelipsis. Satu baris tunggal yang sama dengan baris opsi (jawaban sebenarnya) dipertahankan.
- Kalimat lanjutan ("Apakah Anda ingin ...?", "Silakan kirim soal selanjutnya", "Mau saya bahas lebih lanjut?", dst.) dibuang sebelum penguraian dan tidak pernah menjadi kandidat.
  Baris berkunci valid ("C. Apa itu?") tidak pernah dianggap lanjutan.
- Respons yang hanya berisi gema/lanjutan -> `EMPTY` (`only_prompt_echo` / `only_followup_text`).
- Blok `KEYLINE` ditulis sebagai `if` biasa (bukan `?.let` bersarang): memperbaiki galat build Kotlin 1.9
  `AutoAnswerResponseParser.kt:222:17 'if' must have both main and 'else' branches if used as an expression`.
- Standar validasi TIDAK diturunkan: label harus ada, isi harus cocok dengan opsi, dua jawaban bertentangan / daftar beberapa opsi tetap `AMBIGUOUS`.

### Perbaikan struktur opsi (`AutoAnswerOptionRepair.kt`, baru; dipanggil hanya dari engine Automatic Answer)
- Label tombol tidak berurutan (A, B, C, E) tidak lagi menjadi opsi. Pola: berselang-seling `[label, isi, ...]`, rel lalu isi `[label.., isi..]`,
  dan opsi terakhir yang menelan label melompat (`"... E. crowded"`). Label harus menaik ketat, jumlah label = jumlah isi, isi tidak diubah.
  Soal yang tidak rusak dikembalikan sebagai objek yang sama. `QuestionParser` tidak diubah.

### Diagnosis (`AutoAnswerDiagnostics.kt`, baru)
- Kode: `EXTRACTION_FAILED`, `PARSE_FAILED`, `NO_MATCH`, `AMBIGUOUS`, `INVALID_LABEL`, `CANNOT_DETERMINE`.
- UI: kolom detail kini menampilkan kode itu (mis. `NO_MATCH:INVALID_LABEL`, bukan lagi `NO_MATCH:NO_MATCH`).
- Log (hanya saat pencocokan gagal, lewat `host.log` yang sudah ada): satu baris `Auto diag: ...` berisi kode, status, kandidat parser, catatan, soal (<=100 karakter),
  opsi (tiap <=40), respons mentah (<=240). Tidak ada penyimpanan tambahan dan tidak tampil di UI utama.

### Engine (`AutomaticAnswerEngine.kt`)
- Port `parse` memanggil `AutoAnswerOptionRepair.repair(...)`; port `match` mencatat diagnosis saat gagal.

## Tidak berubah
Pointer (prompt, unified text, sendToAiMode), QuestionParser, AnswerMatcher, OptionControlAssociation, controller Stage 17, FloatingService, semua UI.
Dibuktikan `tools/stage1771-tests/static_checks.sh` (hash byte-per-byte terhadap Stage 17.7).

## Tes
`tools/stage1771-tests/run_tests.sh` (butuh kotlinc): static checks, `Tests1771.kt` (64 cek), Tests177 (138), Stage 15 (90), Stage 17 (78).
Catatan: `tools/stage177-tests/spec_instruction.txt` kini berisi instruksi strict 17.7.1; `static_checks.sh` Stage 17.7 yang lama
(manifest 17.6) sudah digantikan oleh static checks 17.7.1.
