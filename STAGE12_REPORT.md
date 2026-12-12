# Stage 12 — AI Response Synchronization

Siklus: Extract (Stage 11) -> Prepare Payload -> Send (sendToAiMode, tidak diubah) -> Wait -> Receive -> Validate.
Tidak ada: klik opsi, pencocokan jawaban, tombol Next, loop/batch (tahap berikutnya).

## File baru (app/src/main/java/com/ilham/floatingbrowser)
- AiModels.kt — QuestionPayload (id unik, pertanyaan, opsi, rawText, timestamp), AiProcessStatus (9 status),
  AiFailure (7 penyebab), AiResponseResult, AiProcess, AiSnapshot, AiResponseConfig (semua angka/selector yang bisa disetel).
- AiResponseExtractor.kt — skrip JS pengumpul (hanya baca DOM), dekode hasil evaluateJavascript, pemisahan jawaban dari gema pertanyaan.
- AiResponseValidator.kt — kepemilikan (dokumen baru, q cocok, halaman AI Mode) dan kelayakan (tidak kosong, bukan gema, bukan respons soal sebelumnya).
- AiResponseMonitor.kt — mesin status murni: stabil + selesai dimuat, streaming, timeout, halaman berganti.
- AiResponseProvider.kt — penghubung: baseline sebelum kirim, polling evaluateJavascript, satu hasil per proses.
- res/values/s12_strings.xml

## File dimodifikasi
- FloatingService.kt (hanya penambahan): field+listener aiProvider; dibuat di onCreate; release di onDestroy;
  `begin`/`onSent`/`cancel` di sendToAiMode; `cancel` di openPointerMode; hook `BrowserWindow.onMainFrameError`.

## Integrasi Stage 11
Pointer Hybrid, OCR, Accessibility, MediaProjection, filter tidak disentuh. Teks hasil ekstraksi tetap masuk lewat
HybridExtractionController.onSuccess -> sendToAiMode; payload dibuat dari teks yang sama yang dikirim.

## Mekanisme
- Pengiriman: tetap navigasi URL AI Mode pada WebView yang sama (tidak ada WebView baru, tidak ada JS bridge).
- Respons lama dibedakan lewat docId dokumen (dibaca sebelum navigasi) dan parameter q = prompt yang dikirim.
- Selesai = teks jawaban tidak berubah 3 polling berturut-turut (1 dtk/polling) dan readyState=complete (+3 bila indikator loading terlihat).
- Timeout: kirim 10 dtk; respons pertama 30 dtk; total 90 dtk bila sudah mengalir; kosong 10 polling; WebView tak merespons 5 polling.
- Hasil: AiResponseProvider.lastResult (questionId, responseText, status, failure, receivedAtMs) untuk Stage 13; toast ringkas di akhir.

## Batasan yang diketahui
- Struktur DOM Google AI Mode TIDAK dibuktikan; selector ada di AiResponseConfig. Teks UI di bawah jawaban bisa ikut terbaca
  (gunakan ignoreLinePatterns). Kestabilan terhadap perubahan Google tidak diklaim.
- Pemantauan butuh WebView hidup: bila jendela browser disembunyikan (WebView di-pause) pembacaan bisa terhenti -> timeout.
- Parsing opsi bersifat best-effort (A./A)/(A), A-E berurutan); teks yang dikirim ke AI tetap teks asli.
- Konten dengan halaman persetujuan/captcha Google dilaporkan sebagai NAVIGATION_FAILURE, tidak ditembus.
