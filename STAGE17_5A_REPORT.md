# Stage 17.5A — Laporan

## Audit (source ZIP Stage 17, bukan laporan lama)
Jalur Pointer di Stage 17 MASIH terikat Stage 12-15: `extractionListener` mem-parse teks (Stage 13) dan menolak yang tidak VALID (`REQUIRE_VALID_PARSE`), `dispatchToAiMode` memakai `aiProvider` (12) dan `pendingParsed`, `aiListener` menjalankan `AnswerMatcher` (15) dan deteksi navigasi (14) setelah respons AI Pointer. Semua dipisahkan di tahap ini. Stage 16 tidak terikat ke Pointer.

## Tes yang dijalankan (compiler Kotlin 1.9.24 yang diunduh dari GitHub releases; TANPA Gradle/APK)
`KOTLINC=<kotlinc> tools/stage175a-tests/run_tests.sh`
| Suite | Hasil |
|---|---|
| Pemeriksaan statis independensi/kepemilikan | 131 lulus, 0 gagal |
| Engine 17.5A (modul 12-16 sungguhan + host palsu) | 55 lulus, 0 gagal |
| Regresi Stage 14 / 15 / 16 | 101 / 90 / 164 lulus, 0 gagal |
| Regresi Stage 17 (pertama kali benar-benar dijalankan) | 78 lulus, 0 gagal |
Mutasi sengaja (urutan Stage 12, release AI sync, parser di jalur Pointer) membuat tes terkait GAGAL, jadi tesnya sensitif.
Galat kompilasi saat pengembangan: rekursi tipe di engine — sudah diperbaiki (tipe eksplisit).

## Yang berhasil dipisahkan
Engine memiliki orkestrasi Stage 12-16; Pointer kembali ke alur Stage 9.2/11 (teks terpadu); UI Start/Stop/limit/snapshot terhubung ke engine; satu controller dan satu extraction controller.

## BELUM dapat diverifikasi
- `FloatingService.kt`, `AutomaticAnswerBindings.kt`, `AutomaticAnswerWindow.kt` BELUM dikompilasi (butuh Android SDK; tidak tersedia). Kompilasi tanpa SDK hanya menghasilkan galat tipe Android yang sama seperti Stage 17 (tidak ada galat baru pada simbol proyek) — itu BUKAN bukti berhasil build.
- Tidak ada uji di perangkat: lifecycle jendela, z-order, OCR, Accessibility, WebView, Pointer di perangkat nyata.
- Siklus Stage 16 sukses penuh (klik + verifikasi + Next) tidak disimulasikan di tes engine; hanya jalur hasil gagal/tak tersedia lewat modul nyata.
- Status AI sync per-detik tidak ditampilkan terpisah di UI (UI tetap mengikuti fase/step controller).
Jalankan build Gradle Anda sendiri dan kirim lognya bila ada galat.
