# TASK 2 — Accessibility Result Status Integration

Baseline: `FloatingBrowser_Task1_A11yFoundation.zip` (diekstrak terpisah, dibandingkan dengan `diff -r`).
Workspace: `/sdcard` tidak tersedia di lingkungan ini; dikerjakan di `/home/claude/t2`.
Status verifikasi: kode BELUM dikompilasi dan BELUM diuji.

## Temuan audit penting
`PointerOverlay` tidak punya area teks status (hanya tombol ✕ dan ✓) dan overlay SENGAJA ditutup selama pembacaan agar tidak
tertangkap OCR. Satu-satunya mekanisme status Pointer yang sudah ada adalah pesan singkat (Toast) di `FloatingService`
(`"Membaca teks…"` di `beginCapture`, pesan kegagalan di `failAndRetry`). Maka status Task 2 diteruskan lewat mekanisme itu.
Menambah TextView ke PointerOverlay akan mengubah desain/WindowManager, yang dilarang, jadi tidak dilakukan.

## File yang berubah
| File | Perubahan | Alasan |
|---|---|---|
| `A11yStatusPresenter.kt` (BARU) | Pemetaan state -> label, filter callback basi, dedup, status tertunda | Logika status terpisah dari service; mudah diuji |
| `A11yFoundation.kt` | + `resetActive()`; `onReadCancelled` kini juga mengosongkan validasi/perubahan terakhir (via `toIdle`) | Pembatalan sesi harus membersihkan state proses |
| `FloatingService.kt` | Membuat presenter, meneruskan update koordinator, memanggil reset di titik akhir sesi, dedup toast awal | Satu-satunya pemilik mekanisme status Pointer |
| `TASK2_REPORT.md` (BARU) | Laporan | Deliverable |

Tidak diubah: `HybridExtractionController`, `AccessibilityReaderService`, OCR primer, `PointerOverlay`, `BubbleView`, `BrowserWindow`,
`ScreenGrabber`, manifest/permission, konfigurasi Accessibility. Tidak ada state baru; semua memakai `A11yProcessState` Task 1.

## Pemetaan state -> tampilan
| State | Tampilan |
|---|---|
| IDLE | tidak ada; membersihkan tampilan dan status tertunda |
| DETECTING | `Membaca teks…` |
| CONTENT_AVAILABLE | tidak ditampilkan (transisi singkat, langsung disusul PROCESSING/READ_FAILED) |
| CONTENT_UNCHANGED | `Konten tidak berubah` |
| READ_FAILED | hanya dicatat; pesan rinci sudah ditampilkan `failAndRetry` (dua pesan gagal berurutan dihindari) |
| PROCESSING | `Memproses…` |
| RESULT_READY | `✓ Selesai` (pemetaan ada, belum ada yang memicunya; lihat batasan) |
| RESULT_SEEN | tidak ada; membersihkan tampilan |

## Alur sebelum dan sesudah
Sebelum (Task 1): koordinator -> listener `FloatingService` -> hanya menyimpan `a11ySnapshot` + log. Tidak ada tampilan; state
PROCESSING/CONTENT_* bisa tertinggal sampai pembacaan berikutnya.
Sesudah: koordinator -> listener -> `A11yStatusPresenter.onUpdate` -> (bila alur Pointer aktif) Toast pengganti (toast status
sebelumnya dibatalkan, tidak menumpuk). Titik akhir sesi (`invalidateOcr`, minimize/close browser, serah-terima gagal, service
berhenti) memanggil `A11yCoordinator.resetActive` -> IDLE -> tampilan dibersihkan.

## Callback terlambat dan pembatalan
- Koordinator (Task 1): trigger ID + hanya terima hasil saat DETECTING.
- Presenter: update dibuang bila `state`/`triggerId` di dalamnya berbeda dari state koordinator SAAT tiba (listener dipanggil
  lewat main handler, jadi bisa tertinggal); trigger lebih lama dari yang pernah terlihat dibuang; (state, trigger) yang sama tidak
  ditampilkan dua kali; label teks sama dalam 4 detik tidak diulang (termasuk toast awal `beginCapture`).
- `failAndRetry` mereset PROCESSING yang basi bila serah-terima ke AI Mode gagal (mis. tidak ada internet).
- `READ_FAILED` sengaja tidak direset di sana agar tetap terbaca di `a11ySnapshot`.

## Pointer tidak tersedia / disembunyikan
Presenter menyimpan hanya label tertunda terakhir bila alur Pointer tidak aktif (`isRunning && (mode==POINTER || serah-terima
berlangsung)`). `onPointerShown()` (dipanggil setelah `addView` overlay berhasil) menampilkannya hanya bila umurnya <= 10 detik dan
state koordinator masih sama. "Aktif" adalah status internal; tidak dianggap bukti overlay terlihat (overlay memang tertutup saat membaca,
dan Toast tampil terlepas dari overlay).

## Batasan yang belum terselesaikan
1. Tidak ada area status di PointerOverlay; memakai Toast. Area status permanen butuh perubahan visual (tahap tersendiri bila diinginkan).
2. `✓ Selesai` (RESULT_READY) belum pernah tampil: tidak ada deteksi hasil AI yang sah (`aiCheckRunnable` sendiri menyatakan bukan bukti
   AI selesai), dan Task 2 melarang menyentuh pengiriman/jawaban AI. `markResultReady/Seen` masih belum dipanggil.
3. `Konten tidak berubah` hanya informasi: pengiriman ke AI Mode tetap berjalan seperti sebelumnya (tidak diblokir).
4. Pesan gagal tampil sebagai pesan rinci lama, bukan teks `Gagal membaca` persis.
5. `onPointerShown()` dipanggil di dalam blok try `showPointerOverlay` (setelah `addView` berhasil); aman, tetapi bisa dipindah bila ingin dipisah.
6. Belum ada unit test (`A11yStatusPresenter` murni Kotlin dengan lambda injeksi, mudah diuji).
7. Perilaku di perangkat (Realme C31, Android 13) belum diuji; mis. tampilan Toast saat mode browser belum diverifikasi.

## Konfirmasi
Tidak ada Gradle, build APK, kompilasi, atau pengujian build yang dijalankan. Tidak ada scraping otomatis, pengiriman konten, atau
pembuatan jawaban otomatis yang ditambahkan.
