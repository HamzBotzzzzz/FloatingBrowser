# Stage 16 — UI Interaction & Verification

Prinsip: EXTEND, DON'T REPLACE. Stage 16 menambah satu siklus interaksi tervalidasi di atas Stage 14 (navigasi) dan Stage 15 (pencocokan). Tidak ada loop, batch, atau progress (Stage 17).

## Perbaikan dari Stage 15 (build CI #42)
`AnswerMatcher.kt` baris 159: `BARE.find(...)?.let { m -> ... if ... else if ... }` memakai `if` tanpa `else` sebagai expression (nilai kembalian `let`). Diganti `?.also { m -> ... }`. Logika tidak berubah.

## Alur
`AnswerMatchResult (MATCHED)` -> prasyarat -> baca layar -> cari opsi -> validasi target -> **baca ulang** -> pastikan tidak bergeser -> **1 klik** -> tunggu -> baca layar terbaru -> verifikasi pilihan -> `SELECTED`
-> baca layar -> deteksi navigasi (mesin Stage 14 pada tampilan terbaru, dicocokkan dengan hasil `NavigationStore` bila segar) -> validasi -> **baca ulang** -> **1 klik** -> verifikasi halaman/pertanyaan baru -> `COMPLETED`.
Status: READY, SELECTING, VERIFYING_SELECTION, SELECTED, NAVIGATING, VERIFYING_NAVIGATION, COMPLETED, FAILED, NEEDS_REVIEW. Setiap berhenti membawa `UiReason` (kode alasan).

## Prasyarat sebelum menyentuh UI (AnswerSelectionHandler.prepare / locate)
Ada keputusan; `questionId` match = pertanyaan = pertanyaan aktif; status MATCHED (AMBIGUOUS/NEEDS_REVIEW -> NEEDS_REVIEW, lainnya FAILED); umur jawaban <= 120 s; `matchedOptionId` ada di opsi pertanyaan dan labelnya konsisten; snapshot <= 1,5 s; teks pertanyaan tampak di layar; opsi ditemukan tepat satu (teks persis atau "label teks"); terlihat, aktif, bounds valid dan di dalam layar. Dua pembacaan berurutan harus menunjuk elemen sama (IoU >= 0,9) sebelum klik.

## Verifikasi pilihan (SelectionVerifier)
Snapshot harus lebih baru dari klik. Pertanyaan masih tampil. Target `selected`, tidak ada opsi lain `selected`. Opsi lain terpilih -> FAILED (WRONG_OPTION_SELECTED / MULTIPLE_SELECTED). Tidak berubah -> FAILED (SELECTION_NOT_CONFIRMED). Aplikasi tidak mengekspos status checked -> NEEDS_REVIEW (SELECTION_STATE_UNKNOWN), tidak pernah dianggap sukses. Halaman berpindah sendiri -> NEEDS_REVIEW. Dicoba berulang sampai 3 s (hanya MEMBACA, bukan klik ulang).

## Navigasi
Hanya NEXT / CONTINUE yang diklik. SUBMIT / FINISH -> NEEDS_REVIEW (`UiInteractionConfig.allowSubmitFinish` default false). PREVIOUS tidak pernah. Nonaktif -> FAILED; ambigu / bukti kurang -> NEEDS_REVIEW; hasil Stage 14 segar yang berbeda jenis/posisi -> NEEDS_REVIEW (NAV_CHANGED). Sebelum maju, pilihan harus masih terkonfirmasi di layar yang sama.
Verifikasi: snapshot lebih baru dari klik, pertanyaan lama hilang, dan `QuestionParser` membaca pertanyaan BARU yang valid -> COMPLETED. Halaman berubah tanpa soal baru (mis. halaman hasil) -> NEEDS_REVIEW (navigationConfirmed = true). Pertanyaan lama masih tampil -> FAILED (NAV_NOT_CONFIRMED). Hasil sukses API klik tidak dipakai sebagai bukti.

## Keamanan
Satu siklus aktif; satu klik per langkah dan per `questionId` (dicatat sebelum klik; percobaan ulang -> DUPLICATE_ACTION); selang minimum antar klik 400 ms; pembatalan (`ACTION_STOP_UI_CYCLE` / `cancel()`) dihormati di tiap titik pemeriksaan (klik yang sudah terkirim tidak bisa ditarik, hasil melaporkan jumlah klik); batas waktu siklus 30 s; pertanyaan aktif berganti -> berhenti. Klik memakai `ACTION_CLICK` pada node yang ditemukan ULANG (label + bounds) pada pohon terbaru; tidak ada gestur koordinat. Tidak ada API screenshot Accessibility, FLAG_SECURE tidak ditembus, field password dan jendela Floating Browser dilewati. Izin dicabut -> FAILED / NEEDS_REVIEW. Tidak ada pause (hanya stop), karena siklus ini tunggal.

## File baru
`UiInteractionModels.kt`, `UiInteractionHandlers.kt` (OptionLocator, AnswerSelectionHandler, SelectionVerifier, NavigationActionHandler, NavigationVerifier), `UiActionController.kt`, `AccessibilityUiWalker.kt` (membaca layar + klik node), `res/values/s16_strings.xml`, `tools/stage16-tests/{UiInteractionTests.kt,run_tests.sh}`, `STAGE16_REPORT.md`.
`UiInteractionResult` ada di `UiInteractionModels.kt`.

## File diubah (hanya penambahan)
- `AccessibilityReaderService.kt`: `forEachAppRoot`, `readUiScreen`, `clickUiTarget` (tidak mengubah `readRegion` / `readNavigation`).
- `FloatingService.kt`: `uiController` + listener, `startUiCycle`, intent `ACTION_RUN_UI_CYCLE` (extra boolean `EXTRA_UI_NAVIGATE`, default true) dan `ACTION_STOP_UI_CYCLE`, `release` di `onDestroy`.
- `AnswerMatcher.kt`: perbaikan kompilasi Stage 15 di atas.
Tidak diubah: Pointer Hybrid, OCR, Accessibility Stage 11, filter, Stage 12, Stage 13, logika Stage 14 dan 15.

## Cara memicu (manual, seperti Stage 14)
Setelah respons AI sukses dan Toast "cocok dengan opsi X": buka aplikasi target, lalu
`adb shell am startservice -n com.ilham.floatingbrowser/.FloatingService -a com.ilham.floatingbrowser.action.RUN_UI_CYCLE --ez com.ilham.floatingbrowser.extra.UI_NAVIGATE false`
(`false` = hanya pilih opsi, `true`/tanpa extra = pilih lalu Next). Hentikan: `-a ...action.STOP_UI_CYCLE`. Tidak ada pemicu otomatis.

## Pengujian
- `tools/stage16-tests/run_tests.sh`: 164 cek lulus, 0 gagal (JVM murni, aplikasi kuis palsu + pembaca/pengklik palsu menggerakkan controller sungguhan). Mencakup: siklus penuh dan hanya-pilih; MATCHED vs AMBIGUOUS / NO_MATCH / tanpa keputusan; id tidak sama, pertanyaan tidak aktif, jawaban basi; opsi berubah / hilang / layar pertanyaan lain / halaman hasil; opsi ganda; nonaktif, tak terlihat, bounds invalid / di luar layar / null; layout bergeser dan halaman berubah sebelum klik; snapshot basi; node hilang saat klik; klik ditolak; izin dicabut sebelum dan sesudah klik; Accessibility tidak ada; klik tak berefek; opsi lain terpilih; status tidak diekspos; soal berganti setelah klik; sudah terpilih; Next nonaktif / tidak ada / Submit / Lanjut / dua Next; hasil Stage 14 segar sejalan dan tidak sejalan; Next tak berefek; halaman hasil; duplikat aksi; satu siklus aktif; batal; timeout.
- Regresi: Stage 14 = 101 lulus, Stage 15 = 90 lulus.

## BELUM dilakukan (jujur)
- **Build Gradle/APK tidak dijalankan**: lingkungan ini tidak punya Android SDK dan tidak dapat mengunduh Android Gradle Plugin (dl.google.com diblokir). `AccessibilityUiWalker.kt`, perubahan `AccessibilityReaderService.kt`, `FloatingService.kt`, dan `s16_strings.xml` belum dikompilasi terhadap Android SDK. Inti Kotlin murni dikompilasi dengan Kotlin 2.0.21, sedangkan CI memakai Kotlin 1.9.24, jadi mungkin masih ada galat kompilasi kecil; jalankan CI dan kirim lognya bila ada.
- **Tidak diuji di perangkat Android** maupun pada aplikasi kuis nyata. Hanya aplikasi palsu di JVM. Klaim runtime belum terbukti.
- Batasan yang diketahui: opsi hanya dikenali bila berupa node interaktif (clickable / checkable / Button) berlabel, dengan teks persis sama dengan opsi hasil parsing; baris yang label dan kontrolnya terpisah (radio tanpa teks + TextView lepas), konten WebView yang tidak mengekspos status checked, dan layar yang tidak mengekspos node (hanya OCR) menghasilkan FAILED / NEEDS_REVIEW, bukan klik tebakan. Klik koordinat/OCR sengaja tidak dipakai.
