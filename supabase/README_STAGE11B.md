# Stage 11B — Premium License System

Semua keputusan lisensi dibuat **di server** (Edge Function + fungsi SQL). APK hanya mengirim
Premium Key, JWT Guest, dan installation ID acak; `user_id` dan waktu **tidak pernah** dipercaya dari APK.

## Isi folder `supabase/`

| Path | Fungsi |
| --- | --- |
| `migrations/20261213000000_stage11b_premium_license.sql` | Migration idempotent: kolom `premium_licenses`, `license_devices`, `license_rate_limits`, RLS, fungsi SQL atomik |
| `functions/admin-generate-license` | Admin: buat key acak (plaintext tampil sekali) |
| `functions/admin-manage-license` | Admin: `list`, `get`, `revoke`, `reset_devices` |
| `functions/license-activate` | APK: aktivasi key (atomik, rate-limited) |
| `functions/license-validate` | APK/server: validasi lisensi (status, masa berlaku, revoke, device binding) |
| `functions/access-status` | Diperbarui: lisensi aktif dikenali sebagai `tier: "premium"` |
| `functions/_shared/` | Helper bersama (auth, hash, rate limit, HTTP) |
| `sql/admin_queries.sql` | Query admin untuk Dashboard > SQL Editor |
| `config.toml` | `verify_jwt = false` per fungsi (JWT/secret diverifikasi di dalam fungsi) |

## 1. Deploy

Prasyarat: Supabase CLI, sudah `supabase login`. Project ref: `tzioeqohkiifmjfenyws`.

```bash
cd FloatingBrowser
supabase link --project-ref tzioeqohkiifmjfenyws

# (a) Migration — AMAN diulang. Cadangkan dulu bila ada data penting.
supabase db push
#   atau tempel isi file migration ke Dashboard > SQL Editor lalu Run.

# (b) Secret admin (min. 32 karakter acak). JANGAN ditaruh di APK / repo.
supabase secrets set ADMIN_API_SECRET="$(openssl rand -hex 32)"
#   Lihat/ambil nilainya SEKALI saat dibuat; simpan di password manager.
#   Untuk melihat nama secret yang ada:  supabase secrets list

# (c) Deploy fungsi
supabase functions deploy admin-generate-license
supabase functions deploy admin-manage-license
supabase functions deploy license-activate
supabase functions deploy license-validate
supabase functions deploy access-status      # lihat catatan di bawah
```

`SUPABASE_URL` dan `SUPABASE_SERVICE_ROLE_KEY` otomatis tersedia di runtime Edge Function;
tidak perlu di-set dan tidak ada di APK.

> **Catatan `access-status`:** ZIP Stage 11A tidak memuat source fungsi ini (hanya ada di server).
> Versi di repo ini ditulis ulang mengikuti kontrak yang dibaca APK. **Sebelum deploy**, ambil versi lama:
> `supabase functions download access-status` dan bandingkan. Bila ada logika tambahan,
> gabungkan hanya blok `STAGE 11B PREMIUM`. Perilaku non-Premium di versi ini: `tier: "guest"`,
> `access_granted: false`, `can_watch_ad: false` (sesi gratis/iklan = Stage 11C).

### Migration: hal yang perlu diketahui
- Tidak membuat tabel duplikat dan tidak menghapus/mengubah data. Kolom yang kurang ditambahkan
  (`add column if not exists`); `revoked_at` dan `note` adalah tambahan opsional.
- Constraint (`status`, `plan`, lifetime, `device_limit`) dibuat `NOT VALID`: hanya berlaku untuk baris
  baru/diubah. Baris lama dengan nilai di luar vocabulary dilaporkan lewat `NOTICE`, tidak diubah.
- Unique index `key_hash` dilewati dengan `WARNING` bila data lama berisi duplikat.
- RLS aktif, **tanpa policy**; akses `anon`/`authenticated` dicabut; fungsi SQL hanya bisa dieksekusi `service_role`.
  Bila migration menampilkan `WARNING ... policy ...`, itu policy lama: periksa dan hapus bila membuka akses ke klien.

## 2. Membuat Premium Key

```bash
export FN="https://tzioeqohkiifmjfenyws.supabase.co/functions/v1"
export ADMIN_API_SECRET="<secret admin>"     # hanya di terminal admin

curl -s -X POST "$FN/admin-generate-license" \
  -H "x-admin-secret: $ADMIN_API_SECRET" -H "Content-Type: application/json" \
  -d '{"plan":"30_days","device_limit":1,"count":1,"note":"tes"}'
```

- `plan`: `30_days` | `90_days` | `365_days` | `lifetime`
- `device_limit`: 1–100 (default 1) · `count`: 1–20 (default 1) · `note`: opsional (≤ 200 karakter)
- Respons berisi `keys[].key` (contoh `FBP-7K2M-9QXD-4TRB-H8WN-C5ZP`) — **hanya tampil sekali**.
  Database hanya menyimpan SHA-256 dari bentuk ternormalisasi (huruf besar, tanpa tanda hubung).
- Key: 100 bit entropi dari CSPRNG, alfabet Crockford (tanpa I/L/O/U; `I`,`L`→`1`, `O`→`0` saat input).

## 3. Mengetes alur

1. Install APK hasil build Stage 11B → buka (password gate) → layar utama menampilkan kartu **Premium Key**.
2. Tempel key → **AKTIFKAN PREMIUM**. Hasil yang diharapkan: pesan “Premium aktif: paket …”, baris status
   berubah menjadi `tier premium · akses aktif · sesi aktif` (dari `access-status`).
3. Tes kegagalan:

| Skenario | Hasil |
| --- | --- |
| Key asal-asalan / salah format | `invalid_key_format` / `invalid_key` |
| Key sama di Guest/instalasi lain (limit 1) | `device_limit_reached` |
| Key yang sudah di-revoke | `key_revoked` |
| 9+ percobaan dalam 15 menit | `rate_limited` (HTTP 429) |
| Mode pesawat | pesan tidak ada internet; tidak ada akses |

4. Tes lewat curl (butuh JWT Guest; ambil dengan anonymous sign-in):

```bash
PUB="sb_publishable_..."   # publishable key proyek
S=$(curl -s -X POST "https://tzioeqohkiifmjfenyws.supabase.co/auth/v1/signup" \
      -H "apikey: $PUB" -H "Content-Type: application/json" -d '{}')
JWT=$(echo "$S" | python3 -c 'import sys,json;print(json.load(sys.stdin)["access_token"])')
INST=$(openssl rand -hex 24)

curl -s -X POST "$FN/license-activate" -H "apikey: $PUB" -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" -d "{\"key\":\"FBP-....\",\"installation_id\":\"$INST\"}"
curl -s -X POST "$FN/license-validate" -H "apikey: $PUB" -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" -d "{\"installation_id\":\"$INST\"}"
curl -s -X POST "$FN/access-status"    -H "apikey: $PUB" -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" -d "{\"installation_id\":\"$INST\"}"
```

Respons sukses aktivasi: `{ "ok": true, "code": "activated", "premium": true, "license": {plan, status, activated_at, expires_at, device_limit}, "server_time": ... }`.
Validasi: `{ "ok": true, "code": "ok|no_license|revoked|expired|device_mismatch", "premium": bool, "license": ..., "server_time": ... }`.
Kegagalan selalu `{ "ok": false, "code": "...", "message": "..." }`.

## 4. Administrasi

```bash
H=(-H "x-admin-secret: $ADMIN_API_SECRET" -H "Content-Type: application/json")
curl -s -X POST "$FN/admin-manage-license" "${H[@]}" -d '{"action":"list","status":"active","limit":50}'
curl -s -X POST "$FN/admin-manage-license" "${H[@]}" -d '{"action":"get","id":"<uuid>"}'
curl -s -X POST "$FN/admin-manage-license" "${H[@]}" -d '{"action":"revoke","id":"<uuid>"}'
curl -s -X POST "$FN/admin-manage-license" "${H[@]}" -d '{"action":"reset_devices","id":"<uuid>"}'
```
`id` boleh diganti `key` (plaintext) bila admin masih memegangnya. Alternatif tanpa curl: `sql/admin_queries.sql` di SQL Editor.

## 5. Perilaku penting (keputusan desain)

- **Aktivasi atomik:** `license_activate()` mengunci baris lisensi (`FOR UPDATE`). Diuji dengan 6 aktivasi
  paralel: tepat 1 berhasil, 5 ditolak.
- **Waktu:** `activated_at` / `expires_at` dari `now()` database. `lifetime` → `expires_at = NULL`.
- **Key sudah `active` (instal ulang):** key yang sama dapat mengikat perangkat baru **selama masih dalam
  `device_limit`**; masa berlaku tidak diperpanjang. Ini sengaja menyimpang dari “status harus unused” agar
  instal ulang (identitas Guest baru) tidak mengunci pengguna. Bila limit penuh: slot yang tidak terlihat
  ≥ 14 hari dilepas otomatis (satu slot), atau admin menjalankan `reset_devices`.
- **Device limit bukan keamanan sempurna:** installation ID hanya acak lokal; pengguna yang menghapus data
  mendapat ID baru. Hanya hash ID yang disimpan di server.
- **Satu lisensi aktif per akun Guest:** key kedua ditolak (`already_premium`).
- **Rate limit:** aktivasi 8/15 mnt per user dan 40/15 mnt per IP; admin: 10 percobaan **gagal**/15 mnt per IP.
  Gagal-tutup: bila tabel rate-limit tidak bisa dijangkau, aktivasi ditolak (503).
- **Admin:** header `x-admin-secret` dibandingkan waktu-konstan dengan `ADMIN_API_SECRET`; secret < 32 karakter
  dianggap tidak terkonfigurasi (503). Tidak ada log yang memuat secret, key, atau token.
- **APK:** menyimpan salinan terenkripsi (Keystore) status Premium terakhir **hanya untuk tampilan**; akses
  hanya dari respons server. Gagal/offline = tidak ada akses (sama seperti Stage 11A).

## 6. Belum diuji / batasan

- Edge Functions lolos typecheck TypeScript (dengan stub), dan SQL diuji di PostgreSQL 16 lokal
  (migration 2×, data lama, semua jalur aktivasi/validasi, kondisi balapan, hak akses). **Belum** dijalankan
  di runtime Deno/Supabase sungguhan, dan kode Kotlin/XML belum dikompilasi (build Gradle tidak dijalankan sesuai instruksi).
- Skema `premium_licenses` lama tidak terlihat dari ZIP; bila ada kolom tambahan `NOT NULL` tanpa default,
  `admin-generate-license` akan gagal insert (`server_error`) — beri default pada kolom itu.
