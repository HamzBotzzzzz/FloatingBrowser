# Stage 17.7 — Laporan: AI Prompt Contract & Response Parsing

## Ringkasan
Automatic Answer kini mengirim soal + seluruh opsi dalam SATU prompt berformat tetap dan hanya meminta jawaban akhir `[Kunci]. [Isi jawaban]`.
Respons dibersihkan dan divalidasi oleh parser baru sebelum Answer Matching; respons yang kosong, ambigu, berlabel tidak tersedia, atau tidak
dapat ditentukan TIDAK diteruskan dan tidak pernah memicu klik.

Alur: Question Structure Detection -> Dynamic Option Extraction (17.6) -> `AutoAnswerPrompt.build` -> AI Provider (Stage 12, konfigurasi singkat)
-> `AutoAnswerResponseParser` -> `AnswerMatcher` (validasi ulang) -> Option-to-Control Association -> UI Interaction -> Verification.

## Prompt default Automatic Answer
Instruksi (persis spesifikasi; diuji terhadap teks spesifikasi, bukan salinan manual):

    Jawab soal berikut. Langsung berikan jawaban akhirnya saja tanpa penjelasan, tanpa langkah-langkah, tanpa basa-basi. Format jawaban: "[Kunci]. [Isi jawaban]" — contoh: "B. 2"

Payload: instruksi, baris kosong, `Soal:` + teks soal, baris kosong, `Opsi:` + satu baris per opsi (`A. ...`). Urutan opsi dipertahankan, jumlah opsi dinamis
(diuji 2–12; tidak dibatasi A–E), teks opsi tidak dipotong (spasi/baris baru di dalam satu opsi dipadatkan jadi satu baris). Data berasal dari
`ParsedQuestion` (parser + asosiasi 17.6), sehingga tombol UI/navigasi tidak masuk. Soal tanpa label: kunci huruf dibuat dari posisi hanya di prompt.
Contoh volley pada spesifikasi dihasilkan identik karakter-per-karakter (diuji).

## Pemisahan Pointer vs Automatic Answer
Pointer tetap memakai `AiModePrompt` (Stage 9.2/11) lewat `FloatingService.sendToAiMode`; file itu dan seluruh jalur Pointer identik hash dengan 17.6.
Automatic Answer memakai `AutoAnswerPrompt` dan tidak memanggil `AiModePrompt.build`. Tidak ada prompt global. Stage 12 (sinkronisasi respons) hanya dipakai engine,
jadi konfigurasi singkat tidak menyentuh Pointer. Dibuktikan oleh `static_checks.sh` dan tes (prompt Pointer tidak memuat instruksi AA dan sebaliknya).

## Perubahan Response Parser
Parser baru (`AutoAnswerResponseParser`), urutan prioritas:
1. Pembersihan: markdown link -> teks, URL, sitasi `[1]`, `**`, bagian "Sumber/Referensi/Learn more" dan sisanya dibuang.
2. Baris pertama berformat `[Kunci]. [Isi]` (toleran whitespace, kapitalisasi, `B.`/`B)`/`(B)`/`B:`): kunci divalidasi terhadap opsi yang ADA, isi dicocokkan dengan teks opsi itu.
3. Kunci polos (`B`). 4. Penanda `Jawaban: ...` / `Jawaban yang benar adalah ...` / `Final answer: ...` di baris mana pun (termasuk "B atau C" -> ambigu).
5. Baris berkunci lain yang isinya cocok opsinya dan tidak ditandai salah (baris verdict "A. ... salah" diabaikan). 6. Hanya isi opsi tanpa label (kecocokan penuh baris / hampir penuh).
Ditolak (status internal, bukan pilihan jawaban): `EMPTY`, `CANNOT_DETERMINE`, `AMBIGUOUS` (lebih dari satu opsi, kunci vs isi bertentangan, "X atau Y", ragu-ragu "mungkin", jawaban + pernyataan tidak dapat menentukan),
`UNKNOWN_LABEL` (mis. `E.` pada soal A–D, tetap ditolak walau isinya cocok), `NO_MATCH`. Huruf di dalam penjelasan tidak dianggap kunci; kalimat pertama tidak diambil membabi buta.

## Integrasi Answer Matching
`resolve()`: hanya `ANSWER` yang diteruskan, dalam bentuk baku `Jawaban: B. <teks opsi>` ke `AnswerMatcher` yang memvalidasi ulang (label + teks, sidik jari soal). Bila matcher memilih opsi berbeda dari parser -> AMBIGUOUS.
Respons asli dipertahankan di `AnswerMatchResult.originalAiResponse`. `questionId`/`optionId` existing dipakai. Engine menolak respons bila soal/sidik jari saat match berbeda dari yang di-prompt (`stale`);
controller tetap membuang respons dengan questionId lain atau di luar fase menunggu (respons lama/ganda, soal berganti, stop).

## Bug integrasi nyata yang ditemukan dan diperbaiki (Stage 12)
Dengan konfigurasi Stage 12 default, jawaban kontrak akan ditolak sebelum sampai ke parser: (a) `minResponseChars = 12` menolak `B. 2` sebagai respons kosong; (b) pemeriksaan "gema pertanyaan" menolak jawaban yang
merupakan salinan teks opsi (selalu ada di prompt) sebagai INVALID_RESPONSE; (c) pemeriksaan "identik dengan soal sebelumnya" menandai dua jawaban pendek yang sama sebagai basi. Perbaikan: tiga ambang konfigurabel
(default = perilaku lama), nilai khusus Automatic Answer di `AutoAnswerPrompt.RESPONSE_CONFIG` (`minResponseChars=1`, `echoMinChars=120`, `staleDuplicateMinChars=60`). Tes membuktikan konfigurasi lama menolak `B. 2` dan yang baru menerimanya.

## Error handling
Prompt gagal dibentuk (soal kosong / opsi < 2) -> `PROMPT_FAILED` (berhenti, tidak ada yang dikirim). Soal/opsi tidak tersedia ditangani parser 13/17.6 seperti sebelumnya. AI gagal/timeout, respons kosong, tidak sesuai format, label tidak tersedia,
ambigu, respons soal lama, lebih dari satu jawaban -> berhenti NEEDS_REVIEW/FAILED lewat status UI Automatic Answer yang ada (`MATCH_AMBIGUOUS`, `MATCH_NONE`, `AI_FAILED`, ...), tanpa klik. Satu teks error baru (`s17_err_prompt`), tanpa UI baru.

## Tes yang benar-benar dijalankan (Kotlin dikompilasi dengan kotlin-compiler-embeddable 2.0.21 dari folder lib Gradle; Gradle TIDAK dijalankan)
- `tools/stage177-tests/Tests177.kt`: **138 lulus, 0 gagal** — prompt persis spesifikasi dan contoh volley; satu payload; jumlah opsi dinamis; Pointer independen; `B. Goldfish`, `B. 2`, whitespace/kapitalisasi/markdown;
  respons panjang berpenjelasan; link/sumber/sitasi; kosong; label tidak tersedia; ambigu (B atau C, dua jawaban, daftar semua opsi, isi vs kunci bertentangan, ragu-ragu); tidak dapat ditentukan; soal tanpa label; label huruf kecil/angka; 12 opsi;
  monitor Stage 12 dengan konfigurasi baru vs lama; integrasi engine (modul 12–16 nyata + host/AI palsu): prompt yang dibuka, MATCHED -> interaksi, 6 jenis respons buruk -> berhenti tanpa klik, respons soal lama diabaikan, respons setelah stop diabaikan.
- `static_checks.sh`: **26 lulus** (file lain identik hash dengan 17.6; Pointer tidak merujuk simbol 17.7; INSTRUCTION di source == spesifikasi; tanpa APK/build).
- Regresi yang terkait file yang diubah: engine 17.5A **55/0** (satu asersi diperbarui, lihat changelog), Stage 15 matcher **90/0**, Stage 17 controller **78/0**, Tests176 **54/0**.
- Tidak dijalankan ulang: regresi Stage 14, 16, 17.5B, 17.5C (file yang diuji identik hash dengan 17.6).

## Batasan yang tersisa
1. File yang bergantung Android tidak dapat dikompilasi di sini: `AutomaticAnswerBindings.kt`, `AutomaticAnswerWindow.kt`, `FloatingService.kt`. Perubahannya kecil (parameter konstruktor, satu cabang `when`, satu string) dan diperiksa manual, tetapi build Anda tetap pemeriksaan pertama.
2. Belum diuji di Google AI Mode / aplikasi ujian nyata. Teks halaman AI Mode setelah jawaban dapat memuat teks UI lain; parser mengabaikannya, tetapi perilaku DOM nyata belum dibuktikan.
3. Dengan `minResponseChars=1`, teks status singkat yang stabil selama beberapa polling bisa dianggap respons; parser akan menolaknya (NO_MATCH, berhenti) — gagal aman, bukan klik salah.
4. Jalur cadangan `answerFrom` (bila ekor prompt tidak ditemukan di halaman) membuang baris yang termuat di prompt (>= 8 karakter), sehingga jawaban pendek yang salinan opsi bisa terbuang -> berhenti karena respons kosong/timeout (aman).
5. Parser sengaja konservatif: "Jawaban bukan B, melainkan C", kalimat ragu-ragu, dan jawaban tanpa kunci di dalam kalimat panjang ditolak, bukan ditebak. Respons berformat bebas yang valid tetapi tidak dikenali berhenti di NEEDS_REVIEW.
6. Prompt dikirim lewat parameter `q` URL AI Mode; batas panjang URL untuk soal sangat panjang dengan banyak opsi belum diuji. Teks soal masih dibatasi 1500 karakter oleh konfigurasi parser yang ada (tidak diubah).
7. Tidak ada payload gambar/multimodal pada kode 17.6 (tidak ada sumbernya di ekstraksi); tidak ada yang dihapus dan tidak ada yang ditambahkan. `AiModePrompt.kt` masih memuat komentar lama bahwa AA memakai formatnya; tidak diubah agar file Pointer tetap identik byte-per-byte.
8. Dua soal berurutan yang identik (sidik jari sama) tetap ditahan oleh duplicate guard controller (perilaku 17.5C), bukan oleh parser.

## Build
Tidak ada Gradle/assembleDebug/assembleRelease/APK yang dijalankan atau dibuat.
