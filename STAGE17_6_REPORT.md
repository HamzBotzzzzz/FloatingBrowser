# Stage 17.6 — Laporan

## Ringkasan
Automatic Answer kini membedakan isi pilihan (teks), kontrol jawaban (tombol), dan kontrol navigasi, lalu menghubungkan
opsi ke kontrol yang tepat sebelum mengklik. Contoh spesifikasi (4 teks pilihan + tombol A-E) ditangani: 4 opsi, tombol A-D
terhubung ke opsi A-D, tombol E tidak terpetakan dan tidak pernah diklik.

Alur: Hybrid Extraction -> Question Structure Detection -> Dynamic Option Extraction -> AI -> Answer Matching ->
Option-to-Control Association -> UI Interaction -> Verification -> Navigation (komponen existing; tidak ada engine/controller baru).

## STATUS VALIDASI — BACA INI
**Kode Kotlin Stage 17.6 BELUM dikompilasi dan tes Kotlin (`Tests176.kt`) BELUM dijalankan.** Lingkungan kerja tidak memiliki
kompiler Kotlin maupun akses jaringan, dan Gradle dilarang. Kemungkinan ada kesalahan kompilasi yang baru terlihat saat build Anda.

### Yang benar-benar dijalankan
1. `tools/stage176-tests/static_checks.sh` (pemeriksaan statis, shell): **62 lulus, 0 gagal.** Membuktikan 22 file Pointer/ekstraksi/AI/engine/
   navigasi identik byte-per-byte dengan 17.5C; simbol Stage 17.6 tidak dirujuk dari Pointer/ekstraksi; Pointer tidak memakai parser/matcher/
   asosiasi/navigasi/controller; tidak ada APK atau folder build.
2. `tools/stage176-tests/logic_simulation.py`: **14 lulus, 0 gagal.** Ini simulasi LOGIKA dalam Python (bukan Kotlin, bukan kode produksi) atas dua
   algoritma baru pada skenario: 4 teks + 5 tombol, 5 + 5, multiline, instruksi/navigasi/progres, huruf tunggal, tombol sebaris, label bentrok,
   label ganda, urutan salah, rail terlalu besar, tanpa kontrol, soal berubah. Hanya bukti bahwa rancangan konsisten.
3. Pemeriksaan keseimbangan kurung/kurawal pada file yang diubah (kasar; selisih kurung di QuestionParser sudah ada sejak 17.5C).

### Disiapkan tetapi TIDAK dijalankan
- `tools/stage176-tests/Tests176.kt` + `run_tests.sh` (`KOTLINC=/path/kotlinc tools/stage176-tests/run_tests.sh`): 10 kelompok kasus —
  (1) 4 teks + 5 tombol, (2) 5 + 5, (3) multiline, (4) label tidak standar ("Opsi A:", angka), (5) opsi terpisah/sebaris, (6) instruksi UI,
  (7) navigasi, (8) asosiasi ambigu (label ganda, urutan salah, rail besar, tanpa kontrol), (9) soal berubah/struktur berubah antar dua
  pembacaan, plus klik end-to-end lewat `UiActionController`. Poin (10) Pointer independen dicakup `static_checks.sh`.
- Regresi Stage 14-17.5C tidak dijalankan ulang. Perubahan ini menyentuh jalur yang mereka uji (parser, locator, verifier, navigasi),
  jadi jalankan `tools/stage175b-tests` dan `tools/stage175c-tests` (dan lainnya) di mesin Anda.
- Semua uji perangkat nyata (Accessibility, OCR, Google AI Mode, aplikasi ujian).

## Batasan yang tersisa
1. Belum dikompilasi/dites di Kotlin (lihat di atas).
2. Tombol jawaban tanpa teks/label (ikon, radio tanpa deskripsi) tidak terbaca walker (hanya node berlabel), jadi tidak terhubung.
3. Tombol polos biasanya tidak mengekspos status terpilih; setelah satu klik, verifikasi dapat berakhir NEEDS_REVIEW (`SELECTION_STATE_UNKNOWN`) —
   perilaku aman bawaan 16/17.5B, bukan klik ulang.
4. LABEL_RAIL memakai heuristik (<= opsi + 2 kontrol, berurutan, urutan baca). Rail yang sah tetapi jauh lebih besar dari jumlah opsi ditolak.
   Rail nomor/angka yang kebetulan lolos aturan itu tetap harus punya isi opsi yang tampil di layar yang sama.
5. Teks tambahan yang disisipkan di antara pilihan tidak dipisahkan, kecuali cocok pola noise/footer yang sudah ada (tidak ada perubahan di sini).
6. Informasi gambar/WebView-DOM tidak dipakai: tidak ada sumbernya pada implementasi existing.
7. Deretan huruf/angka polos yang merupakan SATU-SATUNYA isi opsi dipertahankan lewat fallback, tetapi pada layar campuran bisa ambigu.
8. Ambang baris-sejajar (50% tumpang tindih vertikal) belum diuji pada layout aplikasi ujian nyata.

## Pointer
Tidak diubah. Alur tetap: Pointer -> Hybrid Extraction -> teks terpadu (soal + pertanyaan + seluruh opsi) -> Google AI Mode.
Bukti: 22 file Pointer/ekstraksi/AI identik dengan 17.5C (static_checks.sh). Satu-satunya perubahan di jalur baca layar adalah
`AccessibilityReaderService.readUiScreen` (hanya dipakai Stage 16 / Automatic Answer): meneruskan `textNodes`.

## Build
Tidak ada Gradle/assembleDebug/assembleRelease/APK yang dijalankan atau dibuat.
