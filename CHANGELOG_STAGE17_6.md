# CHANGELOG — Stage 17.6 (Question Structure & Option Association)

Sumber: Stage 17.5C. Hanya Automatic Answer yang berubah. Pointer tidak disentuh.

## Question Structure Detection (QuestionParser)
- Baris yang hanya berisi label tombol jawaban polos berurutan ("A" "B" "C" "D" "E", "A B C D E", "1 2 3 4") sekarang dikenali sebagai
  kontrol UI dan dibuang sebelum parsing (dicatat di `removedNoise`). Sebelumnya teks tombol ikut menempel pada isi opsi terakhir
  atau pada teks soal.
- Pengaman: satu huruf yang berdiri sendiri tidak dibuang; deretan harus berurutan dari label pertama (A,B,C.. / a,b,c.. / 1,2,3..),
  minimal 2. Bila pembuangan membuat soal tidak valid, parsing diulang tanpa pembuangan (opsi sah berupa huruf polos tidak hilang).
- `ParserConfig.stripControlRails` (default true) untuk mematikan perilaku ini.

## Dynamic Option Extraction
- Jumlah opsi tetap ditentukan oleh struktur teks yang benar-benar ditemukan; deretan tombol A-E tidak pernah menambah opsi.
  (Dukungan opsi dinamis, multiline, label angka/romawi/"Opsi A:", dan tanpa label berasal dari 17.5B dan tidak diubah.)

## Answer Control Detection (baru: OptionControlAssociation.kt)
- `AnswerControlDetector.inventory()` memilah node interaktif menjadi kontrol jawaban (label polos: A, 2, iv, "Opsi C"),
  kontrol navigasi (Next/Submit/Finish lewat `NavigationLabels` Stage 14), dan lainnya. Ketiganya tidak tercampur.
- `UiScreenSnapshot.textNodes` (baru, opsional): teks non-interaktif + bounds. Diisi oleh `AccessibilityUiWalker`.

## Option-to-Control Association (baru)
`OptionControlAssociator.associate(question, snapshot)` -> `OptionAssociation`, urutan: DIRECT_NODE -> ROW_ALIGNED -> LABEL_RAIL.
- ROW_ALIGNED: kontrol sebaris (bounds) dengan teks opsi; label kontrol harus sama dengan label opsi, bentrok -> ambigu;
  satu kontrol tidak boleh dipakai dua opsi.
- LABEL_RAIL: deretan tombol terpisah. Sah hanya bila berurutan dari label pertama, tanpa label ganda, urutan baca = urutan
  label, jumlah <= jumlah opsi + 2 (mencegah navigator nomor soal), dan isi opsi tampil di layar yang sama.
- Kontrol berlebih (mis. E pada soal 4 opsi) menjadi `unmapped`; tidak pernah diklik, dan bila sudah terpilih opsi lain tidak ditimpa.
- Asosiasi terikat pada questionId + fingerprint (`isValidFor`), dihitung ulang pada setiap pembacaan layar, tidak disimpan lintas soal.
- Tidak pasti -> `Ambiguous`/`NotFound` -> tidak ada klik.

## Integrasi Automatic Answer
- `OptionLocator.locateAll/enoughPresent/locate(question, option, snap)` memakai asosiasi; pencarian lama tetap sebagai `locateDirect`.
- `AnswerSelectionHandler.locate` mengklik kontrol hasil asosiasi (bukan mencari tombol dari huruf jawaban). Alasan baru:
  `ASSOCIATION_UNCERTAIN`, `ASSOCIATION_CHANGED`.
- `UiActionController`: tanda tangan asosiasi dibandingkan antara dua pembacaan sebelum klik; beda -> NEEDS_REVIEW tanpa klik.
  Catatan hasil memuat `control=<label> via <metode>`.
- `SelectionVerifier`: kontrol tak terpetakan yang terpilih dihitung sebagai pilihan lain.
- `NavigationActionHandler.toNavSnapshot`: semua kontrol jawaban (termasuk E) dikeluarkan dari kandidat navigasi.

## File berubah / baru
Baru: `OptionControlAssociation.kt`, `tools/stage176-tests/` (Tests176.kt, run_tests.sh, static_checks.sh, logic_simulation.py),
`CHANGELOG_STAGE17_6.md`, `STAGE17_6_REPORT.md`.
Diubah: `QuestionParser.kt`, `UiInteractionModels.kt`, `UiInteractionHandlers.kt`, `UiActionController.kt`,
`AccessibilityUiWalker.kt`, `AccessibilityReaderService.kt` (1 baris: meneruskan `textNodes`).
Tidak diubah (diverifikasi byte-per-byte terhadap 17.5C): seluruh file Pointer, ekstraksi, AI, matcher, navigasi, engine, controller, window, FloatingService.
