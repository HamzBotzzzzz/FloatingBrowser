# Stage 17 — Automatic Answer UI & Orchestrator

Prinsip: EXTEND, DON'T REPLACE. Stage 17 menambah jendela floating, controller, dan state Automatic Answer di atas mesin Stage 11-16 yang sudah ada. Tidak ada mekanisme ekstraksi/parsing/sinkronisasi/pencocokan/interaksi baru.

## Ringkasan arsitektur

```
Menu bubble (ModeMenuWindow) -> AUTOMATIC ANSWER -> FloatingService.openAutoAnswer()
                                                      |
AutomaticAnswerWindow  <-- render(snapshot) ---  AutomaticAnswerController  (Kotlin murni, state sendiri)
   Start / Stop / limit  ----- aksi ------------>        | AutoAnswerPorts (disuntikkan FloatingService)
                                                         v
  Extract (S11 HybridExtractionController) -> Parse (S13 QuestionParser) -> Send (S12 dispatchToAiMode + AiResponseProvider)
  -> Match (S15 AnswerMatcher + AnswerMatchStore) -> UiActionController.run (S16: pilih + verifikasi + Next [deteksi S14] + verifikasi)
  -> soal berikutnya ... sampai limit
```
- **Controller** (`AutomaticAnswerController`): state `IDLE/RUNNING/STOPPING/COMPLETED/STOPPED/NEEDS_REVIEW/FAILED`, fase per soal `EXTRACTING -> PARSING -> WAITING_AI -> MATCHING -> INTERACTING -> BETWEEN_QUESTIONS`. Satu tahap aktif; event hanya diterima bila cocok dengan fase + questionId aktif.
- **Counter** hanya naik bila Stage 16 melapor `COMPLETED` dengan pilihan terverifikasi, navigasi terverifikasi, dan soal baru terbaca. Respons AI saja, `SELECTED`, atau halaman hasil tanpa soal baru tidak dihitung.
- **Duplicate prevention**: start ganda ditolak; ekstraksi/respons/hasil UI ganda atau basi diabaikan; sidik jari soal yang sama dengan soal yang baru selesai -> batch berhenti (`DUPLICATE_QUESTION`), tidak dikirim ulang.
- **Error handling**: kegagalan sementara (ekstraksi kosong/timeout, respons AI timeout/kosong/basi/gagal baca) dicoba ulang sekali; jawaban ambigu/tidak cocok, parse meragukan, kegagalan/ketidakpastian UI, tidak ada internet/browser/Accessibility -> berhenti dengan alasan di UI. UI Stage 16 tidak pernah dicoba ulang. Timeout jaring pengaman per tahap (ekstraksi 25 s, AI 110 s, UI 45 s).
- **Stop aman**: fase non-UI dibatalkan seketika; saat Stage 16 berjalan, state `STOPPING` membuat `activeQuestionId` null sehingga Stage 16 berhenti di titik pemeriksaan berikutnya (klik yang sudah terkirim tidak bisa ditarik; jumlahnya tampil di UI). Menutup jendela = Stop dulu.
- **Pemisahan**: membuka jendela tidak membuka Pointer Overlay dan tidak mengubah `activeMode`; controller hidup bersama service, bukan bersama overlay/jendela. Pointer hanya dibaca (salinan area terakhir). Batch menolak start bila Pointer/ekstraksi/AI/UI sedang dipakai, dan Pointer menolak dibuka saat batch aktif.
- **UI**: header (geser + tutup), progres `n/limit`, chip 5/10/15/30 (terkunci saat berjalan), 5 baris status (AI SYNC, DETEKSI SOAL, PENCOCOKAN, PEMILIHAN, NAVIGASI NEXT), kotak error, Start/Stop. Gaya charcoal/monokrom sama dengan menu bubble.

## Keputusan & batasan yang perlu diketahui
- **Area baca**: memakai area Pointer terakhir yang dikonfirmasi (sesi service yang sama); bila belum ada, layar penuh (kemungkinan besar parse INVALID/NEEDS_REVIEW -> batch berhenti dengan pesan jelas). Rekomendasi: tentukan area sekali lewat Pointer ✓ sebelum Start.
- **Accessibility wajib** (klik Stage 16 memakainya). OCR primer dipakai bila sesi capture sudah aktif; jika tidak, ekstraksi lewat Accessibility. Batch tidak memunculkan dialog izin capture.
- Saat OCR primer berjalan, jendela Automatic Answer disembunyikan sementara (agar tidak terbaca OCR); Stop lewat jendela tidak tersedia pada beberapa detik itu (alternatif: intent `ACTION_STOP_AUTO_ANSWER`).
- Setelah soal ke-N selesai, Stage 16 sudah menekan Next (syarat counter), jadi layar berada di soal N+1 yang tidak dijawab.
- Soal terakhir kuis (Next -> halaman hasil) = `NEEDS_REVIEW` dari Stage 16, tidak dihitung (sengaja konservatif).
- Tidak ada Pause/Resume (siklus Stage 16 tunggal dan tidak bisa dijeda di tengah klik).
- Retry AI mengirim ulang prompt yang sama satu kali setelah kegagalan sementara (bukan karena event ganda).
- Lebar ModeMenuWindow 216 -> 252 dp agar "AUTOMATIC ANSWER" muat; belum dilihat di layar.
- **Belum mandiri penuh**: masih berbagi `FloatingService`, `HybridExtractionController`, `ScreenGrabber`, dan WebView dengan Pointer. Pemisahan arsitektur menyeluruh = Stage 17.5.

## Pemeriksaan dan hasil (jujur)
**Yang benar-benar dilakukan (pemeriksaan source, bukan runtime):**
- Membaca kode Stage 11-16 yang relevan dan memetakan titik integrasi.
- `diff` terhadap Stage 16: baris Stage 16 yang berubah di `FloatingService.kt` hanyalah guard `activeMode != POINTER` (tetap sama untuk jalur Pointer) dan isi `sendToAiMode` yang dipindah ke `dispatchToAiMode` (urutan langkah dan pesan galat dipertahankan).
- Cek statis otomatis: semua `R.string/R.color/R.drawable` yang dipakai ada; kurung `{}`/`()` seimbang di 5 file Kotlin; XML resource valid (`xmllint`).
- Menulis `tools/stage17-tests/AutoAnswerTests.kt` (±70 cek: batch limit, start ganda, counter, batas batch, retry/timeout AI dan ekstraksi, event duplikat/basi, match non-MATCHED, hasil UI non-sukses, soal duplikat, Stop di tiap fase, blocker di tengah batch).

**Tidak dilakukan / tidak terbukti:**
- **Tes JVM Stage 17 BELUM dijalankan dan kode Kotlin BELUM dikompilasi**: lingkungan ini tidak punya compiler Kotlin/Gradle dan tidak ada jaringan. Mungkin masih ada galat kompilasi kecil (CI memakai Kotlin 1.9.24). Jalankan `tools/stage17-tests/run_tests.sh` dan build Anda sendiri; kirim lognya bila ada galat.
- Tes regresi Stage 14/15/16 tidak dijalankan ulang (tidak ada compiler); file Stage 14-16 tidak diubah.
- Build Gradle/APK tidak dijalankan sesuai instruksi. Tidak ada runtime test di perangkat (jendela, z-order, geser, OCR, Accessibility, WebView belum teruji).
