-- Query admin untuk Supabase Dashboard > SQL Editor (berjalan sebagai role postgres; aman, tidak publik).
-- Plaintext key TIDAK ada di database; hanya hash.

-- 1) Lihat semua lisensi + jumlah perangkat terikat
select l.id, l.plan, l.status, l.device_limit, l.activated_at, l.expires_at, l.created_at,
       (select count(*) from public.license_devices d where d.license_id = l.id) as devices_bound
from public.premium_licenses l
order by l.created_at desc
limit 100;

-- 2) Ringkasan per status
select status, count(*) from public.premium_licenses group by status order by status;

-- 3) Revoke satu lisensi (ganti UUID)
update public.premium_licenses
   set status = 'revoked', revoked_at = now()
 where id = '00000000-0000-0000-0000-000000000000' and status <> 'revoked';

-- 4) Reset aktivasi perangkat satu lisensi (ganti UUID). Lisensi tetap 'active';
--    pengguna cukup memasukkan key yang sama lagi di perangkat barunya.
delete from public.license_devices where license_id = '00000000-0000-0000-0000-000000000000';

-- 5) Tandai lisensi kedaluwarsa secara massal (opsional; sudah otomatis lazy saat dipakai)
select public.license_expire_due();

-- 6) Insert key MANUAL untuk uji (tanpa Edge Function). Ganti FBP... dengan key uji Anda
--    (format: FBP + 20 karakter Crockford base32, TANPA tanda hubung, huruf besar).
--    Hash dihitung dari bentuk ternormalisasi tersebut.
-- insert into public.premium_licenses (key_hash, plan, status, device_limit)
-- values (encode(sha256(convert_to('FBP0123456789ABCDEFGHJK', 'utf8')), 'hex'), '30_days', 'unused', 1);

-- 7) Audit keamanan: tabel TIDAK boleh terbaca anon/authenticated; policy harus kosong
select tablename, policyname, roles from pg_policies
 where schemaname = 'public' and tablename in ('premium_licenses','license_devices','license_rate_limits');
select grantee, table_name, privilege_type from information_schema.role_table_grants
 where table_schema = 'public' and table_name in ('premium_licenses','license_devices','license_rate_limits')
   and grantee in ('anon','authenticated');
