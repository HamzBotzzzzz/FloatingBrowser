-- =====================================================================
-- Stage 11C — uji logika SQL (jalankan di Dashboard > SQL Editor project DEV, setelah migration).
-- Seluruhnya dalam SATU transaksi yang di-ROLLBACK: tidak meninggalkan data.
-- Setiap pemeriksaan gagal => EXCEPTION 'GAGAL: ...'. Sukses => NOTICE 'LULUS: ...' di tab Messages.
-- STATUS: ditulis tetapi BELUM dijalankan (tidak ada PostgreSQL di lingkungan penulis). Jalankan sebelum deploy.
-- =====================================================================
begin;

do $$
declare
  u1 uuid := gen_random_uuid();
  u2 uuid := gen_random_uuid();
  r  jsonb;
  a1 jsonb; a2 jsonb;
  cd1 text; cd2 text; id1 uuid;
  n  integer;
  s  record;
  tx text;
begin
  -- [1] Guest tanpa sesi
  r := public.access_session_check(u1);
  if (r->>'active')::boolean then raise exception 'GAGAL: [1] sesi aktif tanpa reward'; end if;
  raise notice 'LULUS: [1] guest tanpa sesi';

  -- [2] attempt dibuat; permintaan kedua memakai ulang (tidak menumpuk)
  a1 := public.reward_create_attempt(u1);
  if a1->>'code' <> 'created' then raise exception 'GAGAL: [2] code=%', a1->>'code'; end if;
  cd1 := a1->>'custom_data'; id1 := (a1->>'attempt_id')::uuid;
  if length(cd1) <> 64 then raise exception 'GAGAL: [2] custom_data bukan 64 hex'; end if;
  a2 := public.reward_create_attempt(u1);
  if a2->>'code' <> 'reused' or a2->>'attempt_id' <> a1->>'attempt_id' then
    raise exception 'GAGAL: [2] attempt tidak dipakai ulang (%)', a2->>'code'; end if;
  raise notice 'LULUS: [2] create + reuse attempt';

  -- [3] status pending sebelum SSV; milik Guest lain = not found
  r := public.reward_attempt_status(u1, id1);
  if r->>'status' <> 'pending' or (r->>'session_created')::boolean then raise exception 'GAGAL: [3] status awal'; end if;
  r := public.reward_attempt_status(u2, id1);
  if (r->>'found')::boolean then raise exception 'GAGAL: [3] Guest lain bisa membaca attempt'; end if;
  raise notice 'LULUS: [3] pending + isolasi antar Guest';

  -- [4] SSV valid -> tepat satu sesi 30 menit (waktu server)
  r := public.reward_grant('tx-1', cd1, u1::text, 1, 'free_access_30m', '1234567890', now());
  if r->>'code' <> 'granted' then raise exception 'GAGAL: [4] code=%', r->>'code'; end if;
  select * into s from public.access_sessions where guest_id = u1 and status = 'active';
  if s.expires_at - s.started_at <> interval '30 minutes' then raise exception 'GAGAL: [4] durasi bukan 30 menit'; end if;
  r := public.reward_attempt_status(u1, id1);
  if r->>'status' <> 'verified' or not (r->>'session_created')::boolean then raise exception 'GAGAL: [4] status verified'; end if;
  raise notice 'LULUS: [4] SSV valid -> sesi 30 menit';

  -- [5] callback duplikat (transaction_id sama) -> tidak ada sesi tambahan
  r := public.reward_grant('tx-1', cd1, u1::text, 1, 'free_access_30m', '1234567890', now());
  if r->>'code' <> 'duplicate' then raise exception 'GAGAL: [5] code=%', r->>'code'; end if;
  select count(*) into n from public.access_sessions where guest_id = u1;
  if n <> 1 then raise exception 'GAGAL: [5] sesi ganda (%)', n; end if;
  -- attempt sama, transaction_id lain -> ditolak
  r := public.reward_grant('tx-2', cd1, u1::text, 1, 'free_access_30m', '1234567890', now());
  if r->>'code' <> 'attempt_used' then raise exception 'GAGAL: [5] attempt dipakai ulang (%)', r->>'code'; end if;
  raise notice 'LULUS: [5] duplikat & attempt terpakai';

  -- [6] custom_data tidak dikenal
  r := public.reward_grant('tx-x', repeat('f', 64), null, 1, 'free_access_30m', '1', now());
  if r->>'code' <> 'attempt_not_found' then raise exception 'GAGAL: [6] code=%', r->>'code'; end if;
  raise notice 'LULUS: [6] custom_data tidak dikenal ditolak';

  -- [7] sudah punya sesi aktif -> tidak ada attempt baru
  r := public.reward_create_attempt(u1);
  if r->>'code' <> 'session_active' then raise exception 'GAGAL: [7] code=%', r->>'code'; end if;
  raise notice 'LULUS: [7] sesi aktif -> tanpa attempt baru';

  -- [8] sesi kedaluwarsa -> sesi dianggap tidak aktif; attempt baru boleh dibuat
  update public.access_sessions set started_at = now() - interval '31 minutes', expires_at = now() - interval '1 minute'
   where guest_id = u1;
  r := public.access_session_check(u1);
  if (r->>'active')::boolean then raise exception 'GAGAL: [8] sesi kedaluwarsa masih aktif'; end if;
  a1 := public.reward_create_attempt(u1);
  if a1->>'code' not in ('created','reused') then raise exception 'GAGAL: [8] code=%', a1->>'code'; end if;
  raise notice 'LULUS: [8] kedaluwarsa -> perlu iklan lagi';

  -- [9] SSV terlambat (attempt berumur 15 mnt, masih dalam TTL) tetap diterima
  update public.reward_attempts set created_at = now() - interval '15 minutes', expires_at = now() + interval '5 minutes'
   where custom_data = a1->>'custom_data';
  r := public.reward_grant('tx-late', a1->>'custom_data', u1::text, 1, 'free_access_30m', '1234567890', now() - interval '1 minute');
  if r->>'code' <> 'granted' then raise exception 'GAGAL: [9] SSV terlambat ditolak (%)', r->>'code'; end if;
  raise notice 'LULUS: [9] SSV terlambat dalam TTL diterima';

  -- [10] attempt kedaluwarsa ditolak
  a2 := public.reward_create_attempt(u2);
  cd2 := a2->>'custom_data';
  update public.reward_attempts set expires_at = now() - interval '1 second' where custom_data = cd2;
  r := public.reward_grant('tx-exp', cd2, null, 1, 'free_access_30m', '1', now());
  if r->>'code' <> 'attempt_expired' then raise exception 'GAGAL: [10] code=%', r->>'code'; end if;
  raise notice 'LULUS: [10] attempt kedaluwarsa ditolak';

  -- [11] user_id SSV tidak cocok dengan pemilik attempt
  update public.reward_attempts set status = 'pending', expires_at = now() + interval '20 minutes' where custom_data = cd2;
  r := public.reward_grant('tx-um', cd2, u1::text, 1, 'free_access_30m', '1', now());
  if r->>'code' <> 'user_mismatch' then raise exception 'GAGAL: [11] code=%', r->>'code'; end if;
  raise notice 'LULUS: [11] user_mismatch ditolak';

  -- [12] timestamp sebelum attempt dibuat / masa depan ditolak
  a2 := public.reward_create_attempt(gen_random_uuid());
  r := public.reward_grant('tx-ts', a2->>'custom_data', null, 1, 'free_access_30m', '1', now() - interval '1 hour');
  if r->>'code' <> 'timestamp_invalid' then raise exception 'GAGAL: [12] code=%', r->>'code'; end if;
  raise notice 'LULUS: [12] timestamp tidak valid ditolak';

  -- [13] tanpa stacking: dua attempt pending, reward kedua tidak menambah sesi
  declare u3 uuid := gen_random_uuid(); b1 jsonb; b2 jsonb; begin
    b1 := public.reward_create_attempt(u3);
    -- paksa attempt ke-2 (simulasi balapan) dengan menyisipkan langsung
    insert into public.reward_attempts (guest_id, status, custom_data, created_at, expires_at)
    values (u3, 'pending', repeat('e', 64), now(), now() + interval '20 minutes');
    r := public.reward_grant('tx-s1', b1->>'custom_data', null, 1, 'free_access_30m', '1', now());
    if r->>'code' <> 'granted' then raise exception 'GAGAL: [13] code=%', r->>'code'; end if;
    r := public.reward_grant('tx-s2', repeat('e', 64), null, 1, 'free_access_30m', '1', now());
    if r->>'code' <> 'verified_no_new_session' then raise exception 'GAGAL: [13] code=%', r->>'code'; end if;
    select count(*) into n from public.access_sessions where guest_id = u3 and status = 'active';
    if n <> 1 then raise exception 'GAGAL: [13] stacking (%)', n; end if;
    raise notice 'LULUS: [13] tanpa stacking';
  end;

  -- [14] RLS aktif & klien tidak punya akses tabel/fungsi
  if exists (select 1 from pg_class c join pg_namespace n on n.oid = c.relnamespace
              where n.nspname = 'public' and c.relname in ('reward_attempts','reward_transactions','access_sessions')
                and not c.relrowsecurity) then
    raise exception 'GAGAL: [14] RLS tidak aktif'; end if;
  if has_table_privilege('anon', 'public.access_sessions', 'insert')
     or has_table_privilege('authenticated', 'public.access_sessions', 'insert')
     or has_table_privilege('authenticated', 'public.reward_transactions', 'insert')
     or has_function_privilege('authenticated', 'public.reward_grant(text,text,text,integer,text,text,timestamptz)', 'execute') then
    raise exception 'GAGAL: [14] klien dapat menulis/memanggil'; end if;
  raise notice 'LULUS: [14] RLS aktif, klien tanpa akses';
end $$;

rollback;
