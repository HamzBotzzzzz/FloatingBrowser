# Stage 11 — Hybrid Smart Extraction Engine

Alur (satu proses terpadu setelah ✓ di Pointer Mode):

    ✓ -> MediaProjection + ML Kit OCR (primer)
           |-- teks cukup -> Google AI Mode
           '-- frame seragam/kosong, capture gagal, OCR kosong/pendek, timeout 12 dtk
                 -> Accessibility UI Reader (fallback, timeout 4 dtk)
                      |-- teks cukup -> Google AI Mode
                      '-- tidak -> satu pesan galat

## File baru
- HybridExtractionController.kt  — orkestrator + TextQuality + FrameQuality
- AccessibilityReaderService.kt  — AccessibilityService, membaca HANYA saat diminta
- AccessibilityTextExtractor.kt  — traversal aman, filter region, dedup induk/anak, urutan baca
- res/xml/s11_accessibility_config.xml, res/values/s11_strings.xml

## File diubah
- FloatingService.kt — OCR Stage 9.2 dipindah menjadi `runPrimaryEngine` (dipanggil controller); jalur kirim ke AI Mode tetap `sendToAiMode`
- MainActivity.kt — penjelasan + tombol ke Pengaturan Aksesibilitas, status di Permissions, start tanpa MediaProjection bila ditolak tetapi Aksesibilitas aktif
- AndroidManifest.xml — service aksesibilitas
- res/values/strings.xml — `s10_perm_summary` kini 3 argumen

## Batasan
- Aksesibilitas hanya membaca apa yang diekspos aplikasi target; tidak memakai API screenshot dan tidak menembus FLAG_SECURE.
- Teks satu node diambil utuh (tidak dipotong per kata di dalam satu node).
- Urutan baca geometris kiri-ke-kanan (belum memperhitungkan RTL).
- Bila sesi MediaProjection mati dan Aksesibilitas siap, ✓ langsung memakai Aksesibilitas (tanpa dialog izin ulang).
