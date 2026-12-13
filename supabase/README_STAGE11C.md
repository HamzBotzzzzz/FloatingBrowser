# Stage 11C — Rewarded Ads (AdMob SSV) + Free Access Session 30 menit

Semua keputusan akses dibuat **di server**. APK hanya menampilkan iklan dan menunggu server; callback
reward di perangkat **bukan** bukti akses. Identitas selalu dari JWT Guest terverifikasi; waktu selalu jam database.

## 1. Alur

```
START -> access-status
  ├─ Premium aktif / sesi gratis aktif -> lanjut START (tanpa iklan)
  └─ tidak ada akses -> reward-create-attempt (server buat custom_data)
        -> Rewarded Ad (ServerSideVerificationOptions: customData + userId)
        -> "VERIFYING REWARD…" -> poll reward-status (2 dtk, maks 90 dtk)
        -> AdMob memanggil admob-ssv (signature diverifikasi) -> reward_grant() atomik -> access_sessions (30 menit)
        -> access-status (access_granted=true) -> START dilanjutkan
```

## 2. Isi perubahan

| Path | Fungsi |
| --- | --- |
| `migrations/20261213100000_stage11c_rewarded_ads.sql` | Idempotent. Tabel `reward_attempts`, `reward_transactions`, `access_sessions` (create-if-not-exists + `add column if not exists`), index unik, RLS tanpa policy, 4 fungsi SQL (hanya `service_role`) |
| `functions/admob-ssv` | Callback GET AdMob (tanpa JWT). Verifikasi ECDSA signature atas query mentah, allowlist `ad_unit`, cek `reward_item/amount`, lalu `reward_grant` |
| `functions/reward-create-attempt` | JWT Guest → tolak bila Premium / sesi aktif → buat atau pakai ulang attempt; rate limit 12/15 mnt per Guest, 60/15 mnt per IP |
| `functions/reward-status` | Status attempt milik pemanggil: `pending / verified / failed / expired`; attempt Guest lain = `not_found` |
| `functions/access-status` | Ditambah blok sesi gratis (`access_session_check`); tetap kompatibel (field lama tidak berubah, ditambah `remaining_seconds`, `session_started_at`) |
| `functions/_shared/ssv.ts` | Parsing + verifikasi signature, cache kunci publik AdMob |
| `config.toml` | `verify_jwt=false` untuk 3 fungsi baru (JWT diverifikasi di dalam fungsi; `admob-ssv` memang tanpa JWT) |
| `dev/simulate-ssv-callback.mjs` | Membuat callback SSV bertanda tangan kunci uji untuk development |
| `tests/` | Tes Node (SSV + handler) dan `stage11c_sql_checks.sql` |

Android: `ads/RewardFlow.kt` (state machine START), `ads/FreeSessionGuard.kt`, `ads/AdsInitializer.kt`, `ads/PendingRewardStore.kt`,
`supabase/RewardRepository.kt`; perubahan kecil di `MainActivity`, `GuestAccess`, `AccessModels`, `AccessStatusRepository`,
`SupabaseConfig`, `AndroidManifest.xml`, `app/build.gradle.kts`, `activity_main.xml` (satu TextView status), `s11c_strings.xml`.
FloatingService, Accessibility, OCR/MediaProjection, Premium License **tidak diubah**.

## 3. Secrets & konfigurasi

Tidak ada secret AdMob: SSV memakai **kunci publik** Google (`https://www.gstatic.com/admob/reward/verifier-keys.json`).
`SUPABASE_URL` dan `SUPABASE_SERVICE_ROLE_KEY` otomatis ada di runtime Edge Function (jangan masuk APK). `ADMIN_API_SECRET` dari Stage 11B tidak berubah.

| Secret (`supabase secrets set …`) | Wajib | Nilai |
| --- | --- | --- |
| `ADMOB_ALLOWED_AD_UNITS` | **Ya** (kosong ⇒ `admob-ssv` menjawab 503, tidak memberi akses) | Ad unit ID rewarded Anda, pisahkan koma. Format `ca-app-pub-XXXX/YYYY` atau `YYYY` saja |
| `REWARD_EXPECTED_ITEM` | Tidak | Default `free_access_30m` — harus sama dengan *Reward item* di AdMob |
| `REWARD_EXPECTED_AMOUNT` | Tidak | Default `1` — harus sama dengan *Reward amount* di AdMob |
| `SSV_TEST_KEY_ID`, `SSV_TEST_PUBLIC_KEY_PEM` | **Hanya project DEV** | Dari `node dev/simulate-ssv-callback.mjs keygen`. **Jangan di-set di produksi** |

Mengapa `ADMOB_ALLOWED_AD_UNITS` wajib: signature membuktikan callback ditandatangani Google, bukan bahwa iklannya milik aplikasi Anda.
Tanpa allowlist, penyerang yang punya akun AdMob sendiri dapat memakai ulang callback sahnya terhadap endpoint ini.

### Konfigurasi AdMob (Android)
- `app/build.gradle.kts`: **debug selalu** memakai ID uji Google (`ca-app-pub-3940256099942544~3347511713` / `…/5224354917`).
  **release** memakai ID live hanya bila `-PADMOB_APP_ID=… -PADMOB_REWARDED_UNIT_ID=…` diberikan (atau di `~/.gradle/gradle.properties`); jika tidak, jatuh ke ID uji. ID live tidak ada di source.
- App ID masuk lewat `<meta-data com.google.android.gms.ads.APPLICATION_ID>` (manifestPlaceholders); izin `AD_ID` digabung otomatis oleh SDK.
- SDK dipin `com.google.android.gms:play-services-ads:23.6.0` (kompatibel compileSdk 34 + Kotlin 1.9.24; 24.1+ mewajibkan Kotlin 2.1).
- Di AdMob Console, pada ad unit rewarded: *Reward* = item `free_access_30m`, amount `1`; aktifkan **Server-side verification** dengan
  callback URL `https://tzioeqohkiifmjfenyws.supabase.co/functions/v1/admob-ssv`.
  (Tombol "Verify URL" AdMob mengirim callback uji; endpoint menjawab 200 dengan `ok:false` karena `custom_data`-nya bukan attempt kita — itu normal.)

## 4. Deploy

```bash
cd FloatingBrowser
supabase link --project-ref tzioeqohkiifmjfenyws

# 1) Migration (aman diulang; cadangkan dulu bila ada data penting). Perhatikan WARNING/NOTICE di output.
supabase db push
# 2) Jalankan tests/stage11c_sql_checks.sql di SQL Editor project DEV (di-rollback otomatis)

# 3) Secrets
supabase secrets set ADMOB_ALLOWED_AD_UNITS="ca-app-pub-XXXXXXXXXXXXXXXX/YYYYYYYYYY"
#   (opsional) supabase secrets set REWARD_EXPECTED_ITEM=free_access_30m REWARD_EXPECTED_AMOUNT=1

# 4) Fungsi
supabase functions deploy admob-ssv --no-verify-jwt
supabase functions deploy reward-create-attempt
supabase functions deploy reward-status
supabase functions deploy access-status
```

**Catatan skema lama:** tabel `reward_attempts / reward_transactions / access_sessions` mungkin sudah ada dari Stage 11A dengan skema yang tidak terlihat di ZIP.
Migration hanya menambah kolom/index dan melapor lewat `WARNING` bila: ada index unik yang gagal dibuat (data duplikat), ada policy lama, atau ada kolom `NOT NULL`
tanpa default yang tidak dikenal (akan membuat INSERT di fungsi gagal). Periksa output `db push`.

## 5. Pengujian

### Yang SUDAH dijalankan (di lingkungan pengembangan tanpa Deno/PostgreSQL/Android SDK)
| Tes | Hasil |
| --- | --- |
| `node --experimental-strip-types --test supabase/tests/ssv.test.mjs` — verifikasi signature ECDSA (DER→P1363), parameter diubah, kunci salah, ekor query salah, cache kunci | 10/10 lulus |
| `bash supabase/tests/handler/run.sh` — handler `admob-ssv` dengan Deno/Supabase palsu: valid, signature salah, parameter diubah, ad_unit publisher lain, reward salah, format salah, duplikat, penolakan SQL, metode salah, konfigurasi kosong | 10/10 lulus |
| Simulator → verifier (`dev/simulate-ssv-callback.mjs` menandatangani, `ssv.ts` memverifikasi; varian `--tamper` ditolak) | lulus |
| `tsc --strict` untuk `_shared/ssv.ts` dan 4 Edge Function (dengan stub Deno) | tanpa error |
| XML (resource + manifest) well-formed; kurung/brace file Kotlin baru seimbang | lulus |

### Yang BELUM dijalankan — jangan dianggap terbukti
- **SSV asli dari AdMob belum pernah diuji.** Tes di atas memakai kunci ECDSA lokal berformat sama; belum ada callback/kunci Google sungguhan.
  Test ad unit Google (`…/5224354917`) tidak diketahui mengirim callback ke server Anda; jangan mengandalkannya — gunakan simulator.
- Fungsi SQL (`reward_grant`, dst.) ditulis dan skrip uji tersedia, tetapi **belum dijalankan di PostgreSQL**.
- Kotlin **belum dikompilasi** (tidak ada Gradle/Android SDK; build memang dilarang). Kemungkinan ada error kompilasi kecil — jalankan CI.
- Edge Function belum dijalankan di runtime Deno/Supabase sungguhan.

### Matriks uji (K) — cara menjalankan
Persiapan DEV: set `SSV_TEST_*` + `ADMOB_ALLOWED_AD_UNITS=1234567890`; `node dev/simulate-ssv-callback.mjs keygen`.
Untuk mengambil `custom_data` & guest id attempt terbaru: `select guest_id, custom_data, id from reward_attempts order by created_at desc limit 1;` (SQL Editor).
Kirim callback: `node dev/simulate-ssv-callback.mjs send --base-url https://<ref>.supabase.co/functions/v1/admob-ssv --custom-data <64hex> --user-id <guest_id>`.

| # | Skenario | Cara | Hasil yang benar |
| --- | --- | --- | --- |
| 1 | Guest tanpa sesi | Instal bersih → START | Teks "Memeriksa akses…" → iklan; service belum jalan sebelum verifikasi. (SQL [1]) |
| 2 | Menonton sampai selesai | Tonton test ad | Status berubah **VERIFYING REWARD…**; belum ada sesi sebelum server konfirmasi |
| 3 | SSV valid | Kirim callback simulator | Poll → `verified` → access-status `access_granted` → START lanjut. `access_sessions`: 1 baris, `expires_at = started_at + 30 mnt` (SQL [4]) |
| 4 | SSV terlambat | Tunda callback 1–2 mnt | Tetap "VERIFYING" hingga 90 dtk. Bila lewat: pesan "tekan START lagi — tidak perlu menonton ulang"; START berikutnya hanya memeriksa status. Callback masih diterima selama attempt (20 mnt) belum kedaluwarsa (SQL [9]) |
| 5 | SSV tidak valid | `--tamper`, key_id/ signature salah, `--ad-unit 999`, `--item coins` | 403 / 200 `ok:false`; tidak ada sesi (Node tes #2–#6) |
| 6 | Callback duplikat | Kirim URL yang sama 2× (`--transaction-id X`) | Kedua kali 200; tetap 1 sesi (SQL [5]) |
| 7 | Iklan gagal dimuat | Mode pesawat setelah create-attempt / ad unit salah | Pesan jelas, tanpa akses, tanpa crash; START lagi memakai ulang attempt |
| 8 | Iklan gagal ditampilkan | Sulit dipicu manual; jalur `onAdFailedToShowFullScreenContent` → pesan + `Error` | Tanpa akses |
| 9 | Sudah punya sesi aktif | START saat sesi berjalan | Langsung lanjut tanpa iklan; `reward-create-attempt` → 409 `session_active` (SQL [7]) |
| 10 | Tutup aplikasi saat sesi | Swipe aplikasi, buka lagi < 30 mnt | access-status masih aktif (waktu server); tanpa iklan |
| 11 | Buka setelah kedaluwarsa | `update access_sessions set expires_at = now() - interval '1 minute' where guest_id = '<id>'` lalu buka | access-status `access_granted=false` → START meminta iklan (SQL [8]) |
| 12 | Premium | Aktifkan Premium Key → START | Tanpa iklan; `reward-create-attempt` → 409 `premium_active` |
| 13 | Internet terputus saat verifikasi | Mode pesawat saat VERIFYING | Teks "koneksi terputus, mencoba lagi…"; pulih → lanjut tanpa iklan baru; habis 90 dtk → pesan "tekan START lagi" |

## 6. Keputusan desain yang perlu Anda ketahui

- **Batas 30 menit ditegakkan di perangkat** oleh `FreeSessionGuard`: tenggat = `elapsedRealtime() + remaining_seconds` (dari server; jam monotonik, tidak terpengaruh mengubah jam Android).
  Saat habis, `FloatingService` dihentikan (setara STOP) dan toast ditampilkan. Premium tidak pernah dihentikan. Ini penegakan minimal tanpa menyentuh `FloatingService`; spesifikasi tidak merinci perilaku ini secara eksplisit, jadi mudah dicabut bila tidak diinginkan (hapus pemanggilan di `GuestAccess.applyResult`).
- Gerbang akses ada di **awal** START (sebelum rantai izin overlay/Accessibility/capture), dan `startFloatingService` punya penjagaan akhir (konfirmasi server ≤ 10 menit, sesi belum lewat).
- `access-status` kini dipanggil **setiap MainActivity dilanjutkan** (sebelumnya hanya bila belum berhasil).
- Callback SSV yang sah tetapi ditolak aturan bisnis dijawab **HTTP 200 `{ok:false, code}`**; signature tidak valid **403**; kesalahan sementara **5xx**. Saya tidak memverifikasi kebijakan retry AdMob, jadi jangan bergantung pada asumsi itu.
- Attempt berlaku 20 menit; permintaan baru memakai ulang attempt `pending` yang sisa umurnya > 10 menit. Reward yang SSV-nya baru tiba setelah attempt kedaluwarsa tidak diberi akses (pengguna menonton ulang).
- `custom_data` = 64 hex acak (dua UUID v4). `user_id` di callback hanya pemeriksaan silang (nilainya diisi APK, jadi bukan bukti).
- **Belum ada** dialog persetujuan UMP/GDPR (tidak diminta). Pertimbangkan sebelum rilis di wilayah yang mewajibkan.
- Di luar lingkup (sesuai instruksi): UI Access Gate final, redesign Control Center, pembayaran, dashboard admin, AI Gateway.
