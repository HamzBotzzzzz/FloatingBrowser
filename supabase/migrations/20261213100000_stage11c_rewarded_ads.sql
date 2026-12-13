-- =====================================================================
-- Floating Browser — Stage 11C: Rewarded Ads (AdMob SSV) + Free Access Session
-- Migration aman & idempotent: boleh dijalankan berulang kali.
-- TIDAK menghapus tabel/data. Tabel yang sudah ada hanya ditambah kolom/index.
-- Bergantung pada migration Stage 11B (fungsi rate_limit_hit dipakai Edge Function).
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. reward_attempts
--    custom_data = pengenal unik yang dikirim ke AdMob (ServerSideVerificationOptions.customData)
--    dan kembali di callback SSV. Dibuat server; tidak bisa ditebak (64 hex, 2 uuid acak).
-- ---------------------------------------------------------------------
create table if not exists public.reward_attempts (
  id           uuid primary key default gen_random_uuid(),
  guest_id     uuid not null,
  status       text not null default 'pending',
  custom_data  text not null,
  created_at   timestamptz not null default now(),
  expires_at   timestamptz not null
);

alter table public.reward_attempts add column if not exists id                    uuid default gen_random_uuid();
alter table public.reward_attempts add column if not exists guest_id              uuid;
alter table public.reward_attempts add column if not exists status                text default 'pending';
alter table public.reward_attempts add column if not exists custom_data           text;
alter table public.reward_attempts add column if not exists created_at            timestamptz default now();
alter table public.reward_attempts add column if not exists expires_at            timestamptz;
-- Tambahan Stage 11C (nullable):
alter table public.reward_attempts add column if not exists verified_at           timestamptz;
alter table public.reward_attempts add column if not exists reward_transaction_id uuid;

alter table public.reward_attempts alter column status     set default 'pending';
alter table public.reward_attempts alter column created_at set default now();

-- ---------------------------------------------------------------------
-- 2. reward_transactions  (transaction_id UNIQUE = kunci idempotensi SSV)
-- ---------------------------------------------------------------------
create table if not exists public.reward_transactions (
  id             uuid primary key default gen_random_uuid(),
  guest_id       uuid not null,
  transaction_id text not null,
  attempt_id     uuid,
  reward_amount  integer,
  reward_item    text,
  verified_at    timestamptz not null default now()
);

alter table public.reward_transactions add column if not exists id             uuid default gen_random_uuid();
alter table public.reward_transactions add column if not exists guest_id       uuid;
alter table public.reward_transactions add column if not exists transaction_id text;
alter table public.reward_transactions add column if not exists attempt_id     uuid;
alter table public.reward_transactions add column if not exists reward_amount  integer;
alter table public.reward_transactions add column if not exists reward_item    text;
alter table public.reward_transactions add column if not exists verified_at    timestamptz default now();
-- Tambahan Stage 11C (nullable, hanya informasi audit):
alter table public.reward_transactions add column if not exists ad_unit        text;
alter table public.reward_transactions add column if not exists ssv_timestamp  timestamptz;

alter table public.reward_transactions alter column verified_at set default now();

-- ---------------------------------------------------------------------
-- 3. access_sessions  (sesi akses gratis 30 menit)
-- ---------------------------------------------------------------------
create table if not exists public.access_sessions (
  id                    uuid primary key default gen_random_uuid(),
  guest_id              uuid not null,
  status                text not null default 'active',
  started_at            timestamptz not null default now(),
  expires_at            timestamptz not null,
  reward_transaction_id uuid
);

alter table public.access_sessions add column if not exists id                    uuid default gen_random_uuid();
alter table public.access_sessions add column if not exists guest_id              uuid;
alter table public.access_sessions add column if not exists status                text default 'active';
alter table public.access_sessions add column if not exists started_at            timestamptz default now();
alter table public.access_sessions add column if not exists expires_at            timestamptz;
alter table public.access_sessions add column if not exists reward_transaction_id uuid;

alter table public.access_sessions alter column status     set default 'active';
alter table public.access_sessions alter column started_at set default now();

-- ---------------------------------------------------------------------
-- 4. Constraint (NOT VALID: hanya baris baru/diubah; data lama tidak ditolak/diubah)
-- ---------------------------------------------------------------------
do $$
begin
  if not exists (select 1 from pg_constraint where conname = 'reward_attempts_status_chk'
                 and conrelid = 'public.reward_attempts'::regclass) then
    alter table public.reward_attempts
      add constraint reward_attempts_status_chk
      check (status in ('pending','verified','failed','expired')) not valid;
  end if;
  if not exists (select 1 from pg_constraint where conname = 'access_sessions_status_chk'
                 and conrelid = 'public.access_sessions'::regclass) then
    alter table public.access_sessions
      add constraint access_sessions_status_chk
      check (status in ('active','expired')) not valid;
  end if;
  if not exists (select 1 from pg_constraint where conname = 'access_sessions_window_chk'
                 and conrelid = 'public.access_sessions'::regclass) then
    alter table public.access_sessions
      add constraint access_sessions_window_chk
      check (expires_at > started_at) not valid;
  end if;
end $$;

-- ---------------------------------------------------------------------
-- 5. Index unik & pendukung. Bila data lama melanggar, index dilewati dengan WARNING
--    (tidak ada data yang dihapus) dan fungsi di bawah tetap menjaga aturan yang sama.
-- ---------------------------------------------------------------------
do $$
declare
  spec record;
begin
  for spec in
    select * from (values
      ('reward_attempts_custom_data_uidx',   'create unique index reward_attempts_custom_data_uidx on public.reward_attempts (custom_data)'),
      ('reward_transactions_txid_uidx',      'create unique index reward_transactions_txid_uidx on public.reward_transactions (transaction_id)'),
      ('reward_transactions_attempt_uidx',   'create unique index reward_transactions_attempt_uidx on public.reward_transactions (attempt_id) where attempt_id is not null'),
      ('access_sessions_reward_tx_uidx',     'create unique index access_sessions_reward_tx_uidx on public.access_sessions (reward_transaction_id) where reward_transaction_id is not null'),
      -- Tidak ada stacking: paling banyak SATU sesi berstatus active per Guest.
      ('access_sessions_one_active_uidx',    'create unique index access_sessions_one_active_uidx on public.access_sessions (guest_id) where status = ''active''')
    ) as t(name, ddl)
  loop
    if not exists (select 1 from pg_indexes where schemaname = 'public' and indexname = spec.name) then
      begin
        execute spec.ddl;
      exception when others then
        raise warning 'Stage 11C: index % dilewati (%). Periksa data lama yang duplikat.', spec.name, sqlerrm;
      end;
    end if;
  end loop;
end $$;

create index if not exists reward_attempts_guest_idx      on public.reward_attempts (guest_id, status, expires_at);
create index if not exists reward_transactions_guest_idx  on public.reward_transactions (guest_id);
create index if not exists access_sessions_guest_idx      on public.access_sessions (guest_id, status, expires_at);

-- Diagnostik: kolom NOT NULL tanpa default di tabel lama yang tidak dikenal Stage 11C
-- akan membuat INSERT dari fungsi di bawah gagal. Hanya peringatan; skema tidak diubah.
do $$
declare r record;
begin
  for r in
    select c.table_name, c.column_name
    from information_schema.columns c
    where c.table_schema = 'public'
      and c.table_name in ('reward_attempts','reward_transactions','access_sessions')
      and c.is_nullable = 'NO' and c.column_default is null
      and c.column_name not in (
        'guest_id','custom_data','expires_at',          -- reward_attempts / access_sessions
        'transaction_id'                                -- reward_transactions
      )
  loop
    raise warning 'Stage 11C: kolom NOT NULL tanpa default % . % (tidak dikenal). Beri default atau hapus NOT NULL bila INSERT gagal.',
      r.table_name, r.column_name;
  end loop;
end $$;

-- ---------------------------------------------------------------------
-- 6. RLS: aktif, TANPA policy. Klien (anon/authenticated) tidak bisa membaca/menulis apa pun.
--    Hanya service_role (Edge Function) yang mengakses. Guest tidak bisa memalsukan reward
--    atau membuat sesi sendiri.
-- ---------------------------------------------------------------------
alter table public.reward_attempts     enable row level security;
alter table public.reward_transactions enable row level security;
alter table public.access_sessions     enable row level security;

revoke all on table public.reward_attempts     from anon, authenticated;
revoke all on table public.reward_transactions from anon, authenticated;
revoke all on table public.access_sessions     from anon, authenticated;

grant select, insert, update, delete on table public.reward_attempts     to service_role;
grant select, insert, update, delete on table public.reward_transactions to service_role;
grant select, insert, update, delete on table public.access_sessions     to service_role;

do $$
declare r record;
begin
  for r in
    select tablename, policyname, roles from pg_policies
    where schemaname = 'public'
      and tablename in ('reward_attempts','reward_transactions','access_sessions')
  loop
    raise warning 'Stage 11C: policy "%" ada pada % (roles=%). Pastikan TIDAK membuka akses ke anon/authenticated.',
      r.policyname, r.tablename, r.roles;
  end loop;
end $$;

-- ---------------------------------------------------------------------
-- 7. access_session_check: sesi aktif milik satu Guest (waktu = jam database).
--    Lazy-expiry: sesi yang lewat ditandai 'expired'.
-- ---------------------------------------------------------------------
create or replace function public.access_session_check(p_user_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_now timestamptz := now();
  s     public.access_sessions%rowtype;
begin
  if p_user_id is null then
    return jsonb_build_object('active', false, 'server_time', v_now);
  end if;

  update public.access_sessions
     set status = 'expired'
   where guest_id = p_user_id and status = 'active' and expires_at <= v_now;

  select * into s from public.access_sessions
   where guest_id = p_user_id and status = 'active' and expires_at > v_now
   order by expires_at desc limit 1;

  if not found then
    return jsonb_build_object('active', false, 'server_time', v_now);
  end if;

  return jsonb_build_object(
    'active', true,
    'started_at', s.started_at,
    'expires_at', s.expires_at,
    'remaining_seconds', greatest(0, floor(extract(epoch from (s.expires_at - v_now)))::integer),
    'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 8. reward_create_attempt: dipanggil Edge Function SETELAH JWT & Premium diperiksa.
--    - sesi aktif                      -> code 'session_active' (tidak membuat attempt)
--    - attempt pending masih lama      -> code 'reused'  (tidak menumpuk attempt)
--    - selain itu                      -> code 'created'
--    Serial per Guest lewat advisory lock.
-- ---------------------------------------------------------------------
create or replace function public.reward_create_attempt(p_user_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  c_ttl_minutes   constant integer := 20;   -- masa berlaku attempt (iklan + SSV terlambat)
  c_reuse_minutes constant integer := 10;   -- attempt dipakai ulang bila sisa umur > ini
  v_now     timestamptz := now();
  v_sess    jsonb;
  a         public.reward_attempts%rowtype;
begin
  if p_user_id is null then
    return jsonb_build_object('ok', false, 'code', 'invalid_request');
  end if;

  perform pg_advisory_xact_lock(hashtextextended('reward_create:' || p_user_id::text, 0));

  v_sess := public.access_session_check(p_user_id);
  if (v_sess ->> 'active')::boolean then
    return jsonb_build_object(
      'ok', false, 'code', 'session_active',
      'session', v_sess, 'server_time', v_now
    );
  end if;

  -- Tandai attempt pending yang sudah lewat.
  update public.reward_attempts
     set status = 'expired'
   where guest_id = p_user_id and status = 'pending' and expires_at <= v_now;

  select * into a from public.reward_attempts
   where guest_id = p_user_id and status = 'pending'
     and expires_at > v_now + make_interval(mins => c_reuse_minutes)
   order by created_at desc limit 1;

  if found then
    return jsonb_build_object(
      'ok', true, 'code', 'reused',
      'attempt_id', a.id, 'custom_data', a.custom_data,
      'expires_at', a.expires_at, 'server_time', v_now
    );
  end if;

  -- Attempt pending yang tersisa (umur pendek) dibiarkan hingga kedaluwarsa sendiri;
  -- SSV terlambat untuk attempt itu tetap bisa diterima selama belum lewat expires_at.
  insert into public.reward_attempts (guest_id, status, custom_data, created_at, expires_at)
  values (
    p_user_id, 'pending',
    replace(gen_random_uuid()::text || gen_random_uuid()::text, '-', ''),
    v_now, v_now + make_interval(mins => c_ttl_minutes)
  )
  returning * into a;

  return jsonb_build_object(
    'ok', true, 'code', 'created',
    'attempt_id', a.id, 'custom_data', a.custom_data,
    'expires_at', a.expires_at, 'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 9. reward_attempt_status: hanya attempt MILIK pemanggil. Attempt orang lain = not_found.
--    status: pending | verified | failed | expired
-- ---------------------------------------------------------------------
create or replace function public.reward_attempt_status(p_user_id uuid, p_attempt_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_now  timestamptz := now();
  a      public.reward_attempts%rowtype;
  s      public.access_sessions%rowtype;
  v_status text;
begin
  if p_user_id is null or p_attempt_id is null then
    return jsonb_build_object('found', false);
  end if;

  select * into a from public.reward_attempts where id = p_attempt_id and guest_id = p_user_id;
  if not found then
    return jsonb_build_object('found', false);
  end if;

  v_status := a.status;
  if v_status = 'pending' and a.expires_at <= v_now then
    update public.reward_attempts set status = 'expired' where id = a.id and status = 'pending';
    v_status := 'expired';
  end if;

  if v_status = 'verified' then
    select s2.* into s
    from public.reward_transactions t
    join public.access_sessions s2 on s2.reward_transaction_id = t.id
    where t.attempt_id = a.id and t.guest_id = p_user_id
    limit 1;
  end if;

  return jsonb_build_object(
    'found', true,
    'status', v_status,
    'ssv_received', v_status = 'verified',
    'session_created', s.id is not null,
    'session_started_at', s.started_at,
    'session_expires_at', s.expires_at,
    'attempt_expires_at', a.expires_at,
    'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 10. reward_grant: pemberian sesi ATOMIK dari SSV yang SUDAH lolos verifikasi tanda tangan
--     di Edge Function. Seluruh isi fungsi = satu transaksi.
--     Kode hasil (ok = true): granted | duplicate | verified_no_new_session
--     Kode gagal (ok = false): invalid_request | attempt_not_found | user_mismatch |
--       transaction_conflict | attempt_used | attempt_expired | attempt_invalid | timestamp_invalid
-- ---------------------------------------------------------------------
create or replace function public.reward_grant(
  p_transaction_id text,
  p_custom_data    text,
  p_ssv_user_id    text,
  p_reward_amount  integer,
  p_reward_item    text,
  p_ad_unit        text,
  p_ssv_timestamp  timestamptz
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  c_session_minutes constant integer := 30;
  v_now   timestamptz := now();
  a       public.reward_attempts%rowtype;
  tx      public.reward_transactions%rowtype;
  s       public.access_sessions%rowtype;
  v_tx_id uuid;
begin
  if p_transaction_id is null or length(p_transaction_id) = 0 or length(p_transaction_id) > 200
     or p_custom_data is null or length(p_custom_data) = 0 then
    return jsonb_build_object('ok', false, 'code', 'invalid_request');
  end if;

  -- Kunci attempt: callback bersamaan untuk attempt yang sama diserialkan.
  select * into a from public.reward_attempts where custom_data = p_custom_data for update;
  if not found then
    return jsonb_build_object('ok', false, 'code', 'attempt_not_found');
  end if;

  -- user_id dari SSV (diisi APK via ServerSideVerificationOptions) hanya pemeriksaan silang.
  if p_ssv_user_id is not null and p_ssv_user_id <> '' and p_ssv_user_id <> a.guest_id::text then
    update public.reward_attempts set status = 'failed'
     where id = a.id and status = 'pending';
    return jsonb_build_object('ok', false, 'code', 'user_mismatch');
  end if;

  -- Idempotensi: transaction_id yang sudah diproses tidak menghasilkan sesi tambahan.
  select * into tx from public.reward_transactions where transaction_id = p_transaction_id;
  if found then
    if tx.attempt_id is distinct from a.id then
      return jsonb_build_object('ok', false, 'code', 'transaction_conflict');
    end if;
    return jsonb_build_object('ok', true, 'code', 'duplicate', 'server_time', v_now);
  end if;

  if a.status = 'verified' then
    return jsonb_build_object('ok', false, 'code', 'attempt_used');
  end if;
  if a.status <> 'pending' then
    return jsonb_build_object('ok', false, 'code', 'attempt_invalid');
  end if;
  if a.expires_at <= v_now then
    update public.reward_attempts set status = 'expired' where id = a.id;
    return jsonb_build_object('ok', false, 'code', 'attempt_expired');
  end if;

  -- Iklan hanya bisa selesai SETELAH attempt dibuat (toleransi 2 menit) dan tidak di masa depan.
  if p_ssv_timestamp is null
     or p_ssv_timestamp < a.created_at - interval '2 minutes'
     or p_ssv_timestamp > v_now + interval '5 minutes' then
    return jsonb_build_object('ok', false, 'code', 'timestamp_invalid');
  end if;

  -- Satu Guest diproses satu per satu (menjaga tanpa-stacking).
  perform pg_advisory_xact_lock(hashtextextended('reward_grant:' || a.guest_id::text, 0));

  begin
    insert into public.reward_transactions
      (guest_id, transaction_id, attempt_id, reward_amount, reward_item, verified_at, ad_unit, ssv_timestamp)
    values
      (a.guest_id, p_transaction_id, a.id, p_reward_amount, p_reward_item, v_now, left(p_ad_unit, 100), p_ssv_timestamp)
    returning id into v_tx_id;
  exception when unique_violation then
    -- Balapan pada transaction_id / attempt_id: anggap duplikat, tanpa sesi tambahan.
    return jsonb_build_object('ok', true, 'code', 'duplicate', 'server_time', v_now);
  end;

  update public.reward_attempts
     set status = 'verified', verified_at = v_now, reward_transaction_id = v_tx_id
   where id = a.id;

  update public.access_sessions
     set status = 'expired'
   where guest_id = a.guest_id and status = 'active' and expires_at <= v_now;

  select * into s from public.access_sessions
   where guest_id = a.guest_id and status = 'active' and expires_at > v_now
   limit 1;

  if found then
    -- Sudah ada sesi aktif (balapan langka): transaksi dicatat, TIDAK ada sesi baru (tanpa stacking).
    return jsonb_build_object(
      'ok', true, 'code', 'verified_no_new_session',
      'session_expires_at', s.expires_at, 'server_time', v_now
    );
  end if;

  insert into public.access_sessions (guest_id, status, started_at, expires_at, reward_transaction_id)
  values (a.guest_id, 'active', v_now, v_now + make_interval(mins => c_session_minutes), v_tx_id)
  returning * into s;

  return jsonb_build_object(
    'ok', true, 'code', 'granted',
    'session_started_at', s.started_at, 'session_expires_at', s.expires_at, 'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 11. Hak eksekusi: HANYA service_role.
-- ---------------------------------------------------------------------
revoke all on function public.access_session_check(uuid)                                                   from public, anon, authenticated;
revoke all on function public.reward_create_attempt(uuid)                                                  from public, anon, authenticated;
revoke all on function public.reward_attempt_status(uuid, uuid)                                            from public, anon, authenticated;
revoke all on function public.reward_grant(text, text, text, integer, text, text, timestamptz)             from public, anon, authenticated;

grant execute on function public.access_session_check(uuid)                                                to service_role;
grant execute on function public.reward_create_attempt(uuid)                                               to service_role;
grant execute on function public.reward_attempt_status(uuid, uuid)                                         to service_role;
grant execute on function public.reward_grant(text, text, text, integer, text, text, timestamptz)          to service_role;
