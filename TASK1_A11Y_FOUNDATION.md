# Task 1 — Accessibility Event & State Foundation

Status: kode ditulis, BELUM dikompilasi dan BELUM diuji (tidak ada Gradle/kotlinc di lingkungan ini; sesuai instruksi tidak menjalankan build).

## Changelog
- Baru: `A11yFoundation.kt` — klasifikasi event, filter/throttle event, `NodeTreeValidation`, `ContentFingerprint`,
  `A11yStateMachine` (8 state, transisi bertimestamp, anti-race lewat trigger ID), `A11yCoordinator` (singleton + listener main-thread).
- `AccessibilityReaderService`: `onServiceConnected/onUnbind/onDestroy` memberi tahu koordinator; `onAccessibilityEvent` hanya meneruskan
  metadata (tipe, paket, kelas). `readRegion()` kini mendelegasikan ke `readRegionValidated()` (logika baca identik, plus metadata validasi).
- `AccessibilityTextExtractor`: dua getter read-only (jumlah node dikunjungi, jumlah node bertext di region).
- `HybridExtractionController`: jalur fallback Accessibility melapor mulai/selesai/batal/timeout ke koordinator. OCR primer tidak disentuh.
- `FloatingService`: mendaftar sebagai listener koordinator (onCreate/onDestroy), menyimpan `a11ySnapshot`; menandai PROCESSING saat teks
  hasil Accessibility dikirim ke AI Mode.
- `s11_accessibility_config.xml`: ditambah `typeViewClicked` (satu-satunya perubahan konfigurasi).

## Arsitektur
Event -> `AccessibilityReaderService.onAccessibilityEvent` -> `A11yCoordinator.onEvent` -> `A11yEventFilter` (cooldown, abaikan paket sendiri)
-> log + notifikasi `EVENT_RECEIVED`. Event TIDAK membaca node/teks dan TIDAK mengubah state.
Baca (user-initiated, ✓ di Pointer Mode): Hybrid fallback -> `onReadStarted` (IDLE->DETECTING, trigger baru) -> `readRegionValidated`
-> `onReadFinished` (validasi + fingerprint) -> CONTENT_AVAILABLE | CONTENT_UNCHANGED | READ_FAILED -> listener (FloatingService).
Tidak ada dependensi ke BubbleView; tidak ada addView/setVisibility baru.

Transisi sah: IDLE->DETECTING; DETECTING->{CONTENT_AVAILABLE, CONTENT_UNCHANGED, READ_FAILED}; CONTENT_AVAILABLE|CONTENT_UNCHANGED->{PROCESSING, DETECTING};
READ_FAILED->DETECTING; PROCESSING->{RESULT_READY, READ_FAILED}; RESULT_READY->{RESULT_SEEN, DETECTING}; RESULT_SEEN->DETECTING; apa pun->IDLE.
Anti-race: `beginTrigger` membuat trigger lama basi; transisi/hasil dengan triggerId basi ditolak; hasil hanya diterima saat state DETECTING;
baseline fingerprint hanya ditulis bila transisi diterima.

## Contoh urutan log (tag `A11yFoundation`)
```
ACCESSIBILITY_CONNECTED
ACCESSIBILITY_EVENT_RECEIVED kind=WINDOW_STATE_CHANGED pkg=<paket> suppressedBefore=0
ACCESSIBILITY_EVENT_RECEIVED kind=WINDOW_CONTENT_CHANGED pkg=<paket> suppressedBefore=7
NODE_TREE_READ_STARTED trigger=1
PROCESS_STATE_CHANGED IDLE->DETECTING src=READ_REQUEST trigger=1 reason=node_tree_read_requested
NODE_TREE_READ_SUCCESS trigger=1 nodes=212 textNodes=9 chars=340 ms=38
CONTENT_HASH_CREATED trigger=1 hash=3f9a1c07b2d4e855 lines=9
CONTENT_CHANGED trigger=1 kind=FIRST prev=- sim=0.00
PROCESS_STATE_CHANGED DETECTING->CONTENT_AVAILABLE src=READ_RESULT trigger=1 reason=content_first
PROCESS_STATE_CHANGED CONTENT_AVAILABLE->PROCESSING src=PIPELINE trigger=1 reason=sent_to_ai_mode
-- baca ulang, konten sama --
NODE_TREE_READ_STARTED trigger=2
PROCESS_STATE_CHANGED CONTENT_AVAILABLE->DETECTING src=READ_REQUEST trigger=2 reason=node_tree_read_requested
NODE_TREE_READ_SUCCESS trigger=2 nodes=210 textNodes=9 chars=340 ms=31
CONTENT_HASH_CREATED trigger=2 hash=3f9a1c07b2d4e855 lines=9
CONTENT_UNCHANGED trigger=2 hash=3f9a1c07b2d4e855
PROCESS_STATE_CHANGED DETECTING->CONTENT_UNCHANGED src=READ_RESULT trigger=2 reason=same_fingerprint
```
(Contoh ilustratif dari desain log, bukan hasil run.)

## Konflik / catatan
1. Baseline: ZIP bernama Stage 11 HybridFix2, tetapi isinya sudah memuat kode Stage 14–17 (Navigation, UiActionController, AutomaticAnswer*).
   Tidak ada folder .git, jadi commit 05c762e tidak bisa diverifikasi. Semua fitur yang ada dibiarkan; tidak ada yang dihapus.
2. `TYPE_WINDOWS_CHANGED` diklasifikasikan di kode, tetapi TIDAK dikirim sistem karena `flagRetrieveInteractiveWindows` tidak diaktifkan.
   Mengaktifkannya mengubah hasil `AccessibilityService.windows` yang dipakai readRegion/readNavigation/readUiScreen (berisiko regresi).
3. Dedup "payload" diterapkan pada notifikasi status ke FloatingService. Pengiriman ke AI Mode TIDAK diblokir saat konten sama, agar
   pengguna tetap bisa menekan ✓ ulang (jika diblokir = regresi). Sinyal CONTENT_UNCHANGED tersedia untuk tahap berikutnya.

## Belum dikerjakan
- Kompilasi & uji di Realme C31 (log nyata, `typeViewClicked` pada perangkat).
- Unit test (`A11yStateMachine`, `ContentFingerprint`, `A11yEventFilter` murni Kotlin & mudah diuji).
- Wiring RESULT_READY / RESULT_SEEN (hook `markResultReady/Seen` sudah ada, belum dipanggil dari jalur respons AI).
- Keputusan kebijakan memakai CONTENT_UNCHANGED untuk menahan pengiriman; opsi `flagRetrieveInteractiveWindows`.
- Pembatasan eksplisit paket yang diizinkan (allow-list) bila diperlukan.
