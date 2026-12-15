# Task 2 — Auto Node Read & Toast pada Package Allow-List

Status: kode ditulis, BELUM dikompilasi dan BELUM diuji. Tidak ada Gradle, build APK, atau kotlinc yang dijalankan.

## File
- BARU `A11yAutoReader.kt`: debounce, pembacaan background, pemrosesan, Toast, penanganan basi/timeout/shutdown.
- UBAH `A11yFoundation.kt`: `A11yAllowList`; gerbang allow-list di `A11yEventFilter.decide` dan `A11yCoordinator.onEvent` (kini mengembalikan `A11yEventKind?`);
  `markProcessing/markResultReady/markResultSeen` mengembalikan Boolean (true = transisi diterima). Tidak ada state machine baru.
- UBAH `AccessibilityReaderService.kt`: gerbang allow-list paling awal di `onAccessibilityEvent`; `readAllowedPackage()`; siklus hidup `A11yAutoReader`.
- UBAH `AccessibilityTextExtractor.kt`: parameter opsional `requiredPackage` (default null = perilaku lama).
- Tidak diubah: OCR primer, ScreenGrabber, BubbleView, BrowserWindow, FloatingService, manifest, config XML (event type sudah cukup), permission.

## Allow-list
`A11yAllowList.allowed` (set string eksplisit, tanpa wildcard). Default: `com.ilham.floatingbrowser`. Dicek di 4 lapis:
service.onAccessibilityEvent -> A11yCoordinator.onEvent -> A11yEventFilter.decide -> A11yAutoReader.onTrigger/onFire,
dan sekali lagi di `readAllowedPackage` (ditolak "package_not_allowed" + hanya root ber-packageName sama; node paket lain dilewati ekstraktor).

## Alur
event allow-list -> filter/throttle (750ms content, 300ms window) -> debounce 800ms (maks tunggu 3s, jarak antar baca >= 2.5s, satu baca aktif)
-> onReadStarted (DETECTING) -> readAllowedPackage (bg) -> TextQuality.isSufficient -> onReadFinished (validasi + fingerprint)
-> UNCHANGED/MINOR_CHANGE/gagal: berhenti tanpa Toast; FIRST/MAJOR_CHANGE: PROCESSING -> ringkasan (QuestionParser, murni)
-> main thread: RESULT_READY -> Toast (maks 1 per 4s) -> RESULT_SEEN.

## Dedup / pembatalan / callback terlambat
- Dedup: fingerprint SHA-256 per scope `auto:<paket>` di koordinator; konten sama = CONTENT_UNCHANGED = tidak diproses.
- Trigger baru membuat trigger lama basi; `onReadFinished` dan semua `mark*` menolak triggerId basi. Toast hanya bila `markResultReady` diterima.
- Timeout baca 4s; `shutdown()` (unbind/destroy) membatalkan jadwal, menghentikan executor, `onReadCancelled`.
- Pembacaan Pointer Mode yang sedang DETECTING tidak ditimpa (auto-read menunda).

## Batasan
- "Pipeline yang ada" = TextQuality + QuestionParser. Tidak membuka AI Mode (itu membuka BrowserWindow = di luar scope).
- Toast hanya jumlah baris/karakter + jenis parsing, bukan isi teks (privasi).
- Perilaku Task 1 berubah: event paket non-allow-list kini tidak lagi dicatat (EVENT_RECEIVED) sama sekali.
- Baseline fingerprint koordinator tunggal: baca Pointer Mode (scope region) bergantian dengan auto-read dapat menimpa baseline satu sama lain.
- Hasil yang jatuh di masa cooldown Toast berstatus RESULT_READY (bukan SEEN) dan tidak ditampilkan.
- Belum diverifikasi di perangkat: apakah overlay paket sendiri muncul sebagai TYPE_APPLICATION di `windows`; `windows` kosong tanpa
  flagRetrieveInteractiveWindows (fallback rootInActiveWindow dipakai); tidak ada unit test.
