# CHANGELOG — Stage 17.5B (Intelligence Refinement)

Hanya berlaku untuk Automatic Answer. Pointer Hybrid TIDAK disentuh (FloatingService, HybridExtractionController, AiModePrompt, PointerOverlay identik dengan 17.5A; pemeriksaan statis independensi tetap 131/131).

## QuestionParser.kt
- Label opsi dinamis: huruf A–Z / a–z, angka 1–20, romawi i–x, kata penanda ("Opsi A:", "Option B", "Pilihan 3"). "I" dapat berarti huruf ke-9 atau romawi 1; urutan run yang menentukan.
- Opsi TANPA label: dikenali hanya bila ada baris pertanyaan (berakhiran `?`, `:`, elipsis) diikuti 2–10 baris pendek; hasilnya VALID dengan `labelScheme = "NONE"`, `optionLabel = ""`. Paragraf biasa / baris panjang tidak ditebak.
- Noise diperluas: tombol navigasi (Next question, Soal berikutnya, Simpan & Lanjut, Submit quiz), kemajuan (Soal 3 dari 10, Halaman 2/5, Soal 3), pewaktu, skor/poin, status jawaban.
- Instruksi UI ("Pilih salah satu jawaban", "Klik Next untuk melanjutkan") dibuang; bila pertanyaan jadi kosong karenanya, baris itu dipulihkan sebagai isi soal.
- Penyebab SUSPICIOUS_TRAILING_TEXT diperbaiki (validasi TIDAK dihapus, ambang tidak diturunkan): footer/info di bawah opsi terakhir (©, URL, "terakhir disimpan", status koneksi) dipangkas; batas baris opsi terakhir mengikuti opsi lain (maks. keras 8); paragraf tak dikenal setelah baris kosong tetap ditolak.
- Penanda di tengah kalimat ("... Vitamin C.") bukan penanda opsi pada tata letak bertumpuk; daftar bertumpuk diutamakan atas daftar yang berawal di tengah kalimat.
- `ParsedQuestion.labelScheme`, `isUnlabeled`, `fingerprint` (FNV-1a atas soal + opsi); `ParserConfig` baru: instructionLinePatterns, trailerLinePatterns, maxOptionLinesHard, maxUnlabeledOptions, maxUnlabeledLineChars.

## AnswerMatcher.kt / AnswerMatchModels.kt
- `optionId` eksplisit dalam respons dipakai sebagai bukti (batas kata: ":1" ≠ ":10").
- Label huruf kecil polos ("jawaban: c"), awalan "Opsi/Option/Pilihan X" (+ verdict: "Opsi B salah ... Opsi C benar" → C).
- Opsi tanpa label: label huruf/angka TIDAK dipaksa menjadi posisi; hanya cocok lewat teks.
- `AnswerMatchResult.questionFingerprint`; `AnswerMatchStore.forQuestion(parsed)` menolak & membuang hasil lama bila soal/opsi berubah; `AnswerMatcher.isStillValid(result, parsed)`.

## NavigationModels.kt / NavigationDetector.kt
- `NavigationType.isAdvance` (Next/Continue) vs `isTerminal` (Submit/Finish).
- Tanpa indikator halaman, Next/Continue diutamakan atas Submit/Finish (sebelumnya AMBIGUOUS). Dengan indikator "n dari n", Submit/Finish diutamakan seperti sebelumnya.
- `NavScreenSnapshot.contentBounds`: tombol maju di atas isi soal (header) dikurangi skornya; di bawah/sejajar sedikit diutamakan.
- Label: "Simpan & Lanjut", "Submit and finish" (terminal); "Skip"/"Lewati"/kalimat biasa tetap bukan navigasi.

## UiInteractionModels.kt / UiInteractionHandlers.kt / UiActionController.kt
- Alasan baru: OPTIONS_CHANGED, PARSE_NOT_VALID, PRESELECTED_OTHER.
- Gerbang sebelum klik: sidik jari hasil match = sidik jari soal; parse harus VALID; ≥ 50% opsi masih ada di layar (juga dicek saat verifikasi pilihan).
- Opsi LAIN yang sudah terpilih tidak ditimpa (NEEDS_REVIEW, 0 klik) kecuali `overridePreselected = true`.
- Deteksi navigasi pada siklus UI menerima soal aktif: node yang sebenarnya OPSI (mis. bertuliskan "Selesai") tidak pernah jadi kandidat navigasi; gabungan bounds opsi menjadi `contentBounds`.

## AutomaticAnswerEngine.kt
- Jalur manual memakai `answerStore.forQuestion(parsed)` (id + sidik jari).

## Tes
- Baru: `tools/stage175b-tests/` (88 pemeriksaan). Diubah: 1 ekspektasi di `tools/stage14-tests/NavigationTests.kt` (Next+Submit tanpa konteks: AMBIGUOUS → Next, perubahan yang disengaja).
