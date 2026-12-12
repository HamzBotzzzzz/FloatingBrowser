# Stage 14 — Navigation Element Detection

Prinsip: EXTEND, DON'T REPLACE. Stage 14 hanya MENDETEKSI elemen navigasi. Tidak ada klik, gestur, perpindahan halaman, batch, atau loop jawaban otomatis.

## Alur
Stage 11 Extraction -> Stage 13 Parsed Question -> Stage 12 AI Response -> Stage 14 Navigation Detection.
Stage 14 berdiri sendiri: `NavigationDetectionController.detect()` tidak bergantung pada AI/parser. Pemicu:
1. Otomatis setelah respons AI sukses (`aiListener.onResult`, hanya bila Accessibility siap atau capture aktif; hanya log).
2. Manual: intent `com.ilham.floatingbrowser.action.DETECT_NAVIGATION` ke FloatingService (mis. `adb shell am start-foreground-service -n com.ilham.floatingbrowser/.FloatingService -a com.ilham.floatingbrowser.action.DETECT_NAVIGATION`), menampilkan toast status.
Hasil terakhir: `NavigationStore` (memori) / `FloatingService.latestNavigation()` untuk tahap UI Interaction.

## Sumber data (mekanisme Stage 11, tanpa sistem baru)
- Accessibility (utama): `AccessibilityReaderService.readNavigation()` memakai service yang sama; memberi className, clickable, enabled, bounds, visibilitas. Subtree paket sendiri, node tak terlihat, dan field password dilewati; tidak ada `performAction`; FLAG_SECURE tidak ditembus.
- OCR (cadangan): `ScreenGrabber` + ML Kit yang sama; garis teks beserta bounds. Hanya dipakai bila Accessibility tidak tersedia atau tidak menemukan apa pun, sesi capture aktif, dan jendela browser tidak tampil.

## Logika deteksi (`NavigationDetector`)
- Normalisasi teks; label harus pendek (maks. 4 kata): satu kata kunci + kata pengisi. "Next >", "Soal Berikutnya", "Kirim Jawaban" lolos; "Click next to continue the lesson", "Next steps for investors", "Back to home" ditolak.
- Teks bukan sinyal tunggal: jenis elemen (Button / clickable), ukuran & posisi bounds, enabled, visibilitas, konteks ("Soal 3 dari 10" -> Next; "10 dari 10" -> Submit/Finish). Teks non-interaktif, EditText, CheckBox tidak pernah menjadi tombol.
- Tipe: NEXT (next/berikutnya/selanjutnya), CONTINUE (continue/lanjut/lanjutkan), SUBMIT (submit/kirim/serahkan/kumpulkan), FINISH (finish/selesai/selesaikan/akhiri), PREVIOUS (previous/prev/back/sebelumnya/kembali).
- Status: FOUND, NOT_FOUND, AMBIGUOUS (needsReview=true, tidak ada yang dipilih), DISABLED, NEEDS_REVIEW (tanpa bounds / keyakinan rendah / hanya OCR), UNAVAILABLE, FAILED.
- PREVIOUS tidak pernah menjadi `primaryNavigation`; bila hanya ada tombol mundur -> NOT_FOUND (catatan `only_backward`).
- Duplikat (induk/anak, node ganda) digabung; Accessibility+OCR untuk elemen yang sama digabung (source BOTH).
- `elementId` stabil selama tipe/label/posisi sama; `screenFingerprint` + `changedFromPrevious` menandai tampilan berubah. Controller membaca Accessibility dua kali; bila beda, ulangi (maks. 3x) lalu FAILED `screen_changed`.
- OCR saja tidak pernah FOUND (tidak bisa memastikan elemen interaktif/enabled) -> NEEDS_REVIEW.

## File baru
`NavigationModels.kt`, `NavigationDetector.kt`, `NavigationStore.kt`, `NavigationDetectionController.kt`, `AccessibilityNavigationWalker.kt`, `res/values/s14_strings.xml`, `tools/stage14-tests/{NavigationTests.kt,run_tests.sh}`, `STAGE14_REPORT.md`

## File diubah (hanya penambahan; 0 baris Stage 11–13 dihapus/diubah)
- `AccessibilityReaderService.kt` — + `readNavigation()`.
- `FloatingService.kt` — + field/listener/controller Stage 14, `ACTION_DETECT_NAVIGATION`, pemicu setelah respons AI sukses, `requestNavigationDetection`, `runNavigationOcr`, release di `onDestroy`.

## Tidak diubah
Pointer Hybrid, OCR Stage 11, Accessibility Stage 11 (`readRegion`, extractor), filterisasi, AI Synchronization (Stage 12), Question Parser (Stage 13), mode Pointer.

## Hasil pengujian
- `tools/stage14-tests/run_tests.sh`: 101 cek lulus, 0 gagal (JVM murni; detector, store, controller dengan sumber palsu). Mencakup Next/Continue, Indonesia & Inggris, enabled/disabled, banyak tombol, teks menyerupai tombol, OCR, bounds hilang, duplikat, perubahan tampilan, timeout/cancel/exception.
- Pemeriksaan tipe `AccessibilityNavigationWalker.kt` terhadap stub android minimal: kompilasi lolos.
- Diff terhadap ZIP Stage 13: hanya 2 file lama berubah, keduanya murni penambahan.

## BELUM dilakukan
- **Build Gradle/APK**: dicoba di lingkungan ini dan GAGAL karena Android Gradle Plugin 8.5.2 tidak dapat diunduh dan tidak ada Android SDK. Kompilasi penuh `FloatingService.kt` / `AccessibilityReaderService.kt` belum diverifikasi; jalankan `./gradlew assembleDebug` (project ini tidak menyertakan gradlew; pakai Gradle 8.x) di mesin dengan SDK.
- Pengujian di perangkat Android: Accessibility nyata, OCR nyata, perilaku tampilan aplikasi target (mis. WebView) belum diuji. Ambang skor adalah heuristik awal dan perlu dikalibrasi pada aplikasi nyata.
- Regresi Stage 11–13 hanya dijamin lewat diff (tidak ada baris lama diubah); tes lama tidak ada di ZIP sehingga tidak dijalankan ulang.
