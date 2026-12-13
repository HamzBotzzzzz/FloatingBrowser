-- =====================================================================
-- Floating Browser — Stage 11B: Premium License System
-- Migration aman & idempotent: boleh dijalankan berulang kali.
-- TIDAK menghapus data, TIDAK membuat tabel premium_licenses duplikat.
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. premium_licenses: pastikan tabel + semua kolom ada
-- ---------------------------------------------------------------------
create table if not exists public.premium_licenses (
  id            uuid primary key default gen_random_uuid(),
  key_hash      text not null,
  plan          text not null,
  status        text not null default 'unused',
  activated_by  uuid,
  activated_at  timestamptz,
  expires_at    timestamptz,
  device_limit  integer not null default 1,
  created_at    timestamptz not null default now()
);

-- Bila tabel sudah ada dengan kolom kurang, tambahkan (tidak mengubah data lama).
alter table public.premium_licenses add column if not exists id           uuid default gen_random_uuid();
alter table public.premium_licenses add column if not exists key_hash     text;
alter table public.premium_licenses add column if not exists plan         text;
alter table public.premium_licenses add column if not exists status       text default 'unused';
alter table public.premium_licenses add column if not exists activated_by uuid;
alter table public.premium_licenses add column if not exists activated_at timestamptz;
alter table public.premium_licenses add column if not exists expires_at   timestamptz;
alter table public.premium_licenses add column if not exists device_limit integer default 1;
alter table public.premium_licenses add column if not exists created_at   timestamptz default now();
-- Tambahan Stage 11B (opsional, nullable):
alter table public.premium_licenses add column if not exists revoked_at   timestamptz;
alter table public.premium_licenses add column if not exists note         text;

-- Default aman untuk baris baru (tidak menyentuh baris lama).
alter table public.premium_licenses alter column status       set default 'unused';
alter table public.premium_licenses alter column device_limit set default 1;
alter table public.premium_licenses alter column created_at   set default now();

-- Constraint dibuat NOT VALID: hanya berlaku untuk baris baru/diubah, data lama tidak ditolak
-- dan tidak dimodifikasi. Nama constraint dicek dulu supaya idempotent.
do $$
begin
  if not exists (select 1 from pg_constraint where conname = 'premium_licenses_status_chk'
                 and conrelid = 'public.premium_licenses'::regclass) then
    alter table public.premium_licenses
      add constraint premium_licenses_status_chk
      check (status in ('unused','active','expired','revoked')) not valid;
  end if;
  if not exists (select 1 from pg_constraint where conname = 'premium_licenses_plan_chk'
                 and conrelid = 'public.premium_licenses'::regclass) then
    alter table public.premium_licenses
      add constraint premium_licenses_plan_chk
      check (plan in ('30_days','90_days','365_days','lifetime')) not valid;
  end if;
  if not exists (select 1 from pg_constraint where conname = 'premium_licenses_lifetime_chk'
                 and conrelid = 'public.premium_licenses'::regclass) then
    alter table public.premium_licenses
      add constraint premium_licenses_lifetime_chk
      check (plan <> 'lifetime' or expires_at is null) not valid;
  end if;
  if not exists (select 1 from pg_constraint where conname = 'premium_licenses_device_limit_chk'
                 and conrelid = 'public.premium_licenses'::regclass) then
    alter table public.premium_licenses
      add constraint premium_licenses_device_limit_chk
      check (device_limit between 1 and 100) not valid;
  end if;
end $$;

-- key_hash harus unik (dasar pencarian + pencegah duplikat). Bila data lama sudah
-- berisi duplikat, index dilewati dengan peringatan (tidak ada data yang dihapus).
do $$
begin
  if not exists (select 1 from pg_indexes where schemaname = 'public'
                 and tablename = 'premium_licenses' and indexname = 'premium_licenses_key_hash_uidx') then
    begin
      create unique index premium_licenses_key_hash_uidx on public.premium_licenses (key_hash);
    exception when others then
      raise warning 'Stage 11B: unique index key_hash dilewati (%). Periksa duplikat key_hash.', sqlerrm;
    end;
  end if;
end $$;

create index if not exists premium_licenses_status_idx     on public.premium_licenses (status);
create index if not exists premium_licenses_activated_by_idx on public.premium_licenses (activated_by);

-- Diagnostik (hanya NOTICE): baris lama yang tidak sesuai vocabulary Stage 11B.
do $$
declare n_status bigint; n_plan bigint;
begin
  select count(*) into n_status from public.premium_licenses
    where status is null or status not in ('unused','active','expired','revoked');
  select count(*) into n_plan from public.premium_licenses
    where plan is null or plan not in ('30_days','90_days','365_days','lifetime');
  if n_status > 0 or n_plan > 0 then
    raise notice 'Stage 11B: % baris status & % baris plan di luar vocabulary baru. Data TIDAK diubah; rapikan manual bila perlu.', n_status, n_plan;
  end if;
end $$;

-- ---------------------------------------------------------------------
-- 2. license_devices: pengikatan user (Guest) + installation ID ke lisensi
--    Hanya HASH installation ID yang disimpan.
-- ---------------------------------------------------------------------
do $$
declare id_type text;
begin
  select format_type(a.atttypid, a.atttypmod) into id_type
  from pg_attribute a
  where a.attrelid = 'public.premium_licenses'::regclass and a.attname = 'id' and not a.attisdropped;

  if to_regclass('public.license_devices') is null then
    execute format($f$
      create table public.license_devices (
        id                 uuid primary key default gen_random_uuid(),
        license_id         %s not null,
        user_id            uuid not null,
        installation_hash  text not null,
        created_at         timestamptz not null default now(),
        last_seen_at       timestamptz not null default now()
      )$f$, id_type);
  end if;
end $$;

create unique index if not exists license_devices_license_user_uidx on public.license_devices (license_id, user_id);
create unique index if not exists license_devices_license_inst_uidx on public.license_devices (license_id, installation_hash);
create index if not exists license_devices_user_idx on public.license_devices (user_id);

-- FK ke premium_licenses (dilewati dengan peringatan bila id bukan PK/unique).
do $$
begin
  if not exists (select 1 from pg_constraint where conname = 'license_devices_license_fk'
                 and conrelid = 'public.license_devices'::regclass) then
    begin
      alter table public.license_devices
        add constraint license_devices_license_fk
        foreign key (license_id) references public.premium_licenses (id) on delete cascade;
    exception when others then
      raise warning 'Stage 11B: FK license_devices -> premium_licenses dilewati (%).', sqlerrm;
    end;
  end if;
end $$;

-- ---------------------------------------------------------------------
-- 3. license_rate_limits: pembatas laju berbasis jendela tetap
-- ---------------------------------------------------------------------
create table if not exists public.license_rate_limits (
  bucket       text        not null,
  window_start timestamptz not null,
  hits         integer     not null default 0,
  primary key (bucket, window_start)
);
create index if not exists license_rate_limits_window_idx on public.license_rate_limits (window_start);

-- ---------------------------------------------------------------------
-- 4. RLS: aktif, TANPA policy publik. Hanya service_role (Edge Function) yang mengakses.
-- ---------------------------------------------------------------------
alter table public.premium_licenses   enable row level security;
alter table public.license_devices    enable row level security;
alter table public.license_rate_limits enable row level security;

revoke all on table public.premium_licenses    from anon, authenticated;
revoke all on table public.license_devices     from anon, authenticated;
revoke all on table public.license_rate_limits from anon, authenticated;

-- Peringatan bila ada policy lama yang membuka tabel ke klien (tidak dihapus otomatis).
do $$
declare r record;
begin
  for r in
    select tablename, policyname, roles from pg_policies
    where schemaname = 'public'
      and tablename in ('premium_licenses','license_devices','license_rate_limits')
  loop
    raise warning 'Stage 11B: policy "%" ada pada % (roles=%). Pastikan TIDAK membuka akses ke anon/authenticated.',
      r.policyname, r.tablename, r.roles;
  end loop;
end $$;

-- ---------------------------------------------------------------------
-- 5. Fungsi rate limit
-- ---------------------------------------------------------------------
create or replace function public.rate_limit_hit(p_bucket text, p_window_seconds integer, p_limit integer)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_ws   timestamptz;
  v_hits integer;
begin
  if p_window_seconds is null or p_window_seconds < 1 or p_limit is null or p_limit < 1 then
    raise exception 'invalid rate limit arguments';
  end if;
  v_ws := to_timestamp(floor(extract(epoch from now()) / p_window_seconds) * p_window_seconds);

  insert into public.license_rate_limits (bucket, window_start, hits)
  values (left(p_bucket, 200), v_ws, 1)
  on conflict (bucket, window_start)
  do update set hits = public.license_rate_limits.hits + 1
  returning hits into v_hits;

  -- Pembersihan oportunistik jendela lama.
  if random() < 0.02 then
    delete from public.license_rate_limits where window_start < now() - interval '2 days';
  end if;

  return jsonb_build_object(
    'allowed', v_hits <= p_limit,
    'hits', v_hits,
    'retry_after', greatest(1, ceil(extract(epoch from (v_ws + make_interval(secs => p_window_seconds) - now())))::integer)
  );
end $$;

-- Cek tanpa menambah hitungan (dipakai untuk pembatas percobaan gagal admin).
create or replace function public.rate_limit_peek(p_bucket text, p_window_seconds integer, p_limit integer)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_ws   timestamptz;
  v_hits integer;
begin
  if p_window_seconds is null or p_window_seconds < 1 or p_limit is null or p_limit < 1 then
    raise exception 'invalid rate limit arguments';
  end if;
  v_ws := to_timestamp(floor(extract(epoch from now()) / p_window_seconds) * p_window_seconds);
  select hits into v_hits from public.license_rate_limits
    where bucket = left(p_bucket, 200) and window_start = v_ws;
  v_hits := coalesce(v_hits, 0);
  return jsonb_build_object(
    'allowed', v_hits < p_limit,
    'hits', v_hits,
    'retry_after', greatest(1, ceil(extract(epoch from (v_ws + make_interval(secs => p_window_seconds) - now())))::integer)
  );
end $$;

-- ---------------------------------------------------------------------
-- 6. Kedaluwarsa massal (opsional via pg_cron; lazy-expiry sudah ada di fungsi lain)
-- ---------------------------------------------------------------------
create or replace function public.license_expire_due()
returns integer
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare n integer;
begin
  update public.premium_licenses
     set status = 'expired'
   where status = 'active' and expires_at is not null and expires_at <= now();
  get diagnostics n = row_count;
  return n;
end $$;

-- ---------------------------------------------------------------------
-- 7. Aktivasi ATOMIK
--    - baris lisensi dikunci (FOR UPDATE): dua aktivasi bersamaan diserialkan.
--    - waktu = now() server database; tidak ada input tanggal dari klien.
--    - unused  -> active (first activation), lalu bind perangkat.
--    - active  -> hanya pemulihan/penambahan perangkat dalam device_limit
--                 (mis. instal ulang). Masa berlaku TIDAK diperpanjang.
-- ---------------------------------------------------------------------
create or replace function public.license_activate(
  p_key_hash          text,
  p_user_id           uuid,
  p_installation_hash text,
  p_stale_days        integer default 14
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  lic        public.premium_licenses%rowtype;
  v_now      timestamptz := now();
  v_limit    integer;
  v_count    integer;
  v_days     integer;
  v_first    boolean := false;
  v_dev_id   uuid;
  v_stale_id uuid;
begin
  if p_key_hash is null or p_user_id is null or p_installation_hash is null then
    return jsonb_build_object('ok', false, 'code', 'invalid_request');
  end if;

  select * into lic from public.premium_licenses where key_hash = p_key_hash for update;
  if not found then
    return jsonb_build_object('ok', false, 'code', 'invalid_key');
  end if;

  if lic.status = 'revoked' then
    return jsonb_build_object('ok', false, 'code', 'key_revoked');
  end if;
  if lic.status = 'expired' then
    return jsonb_build_object('ok', false, 'code', 'key_expired');
  end if;
  if lic.status = 'active' and lic.expires_at is not null and lic.expires_at <= v_now then
    update public.premium_licenses set status = 'expired' where id = lic.id;
    return jsonb_build_object('ok', false, 'code', 'key_expired');
  end if;
  if lic.status not in ('unused', 'active') then
    return jsonb_build_object('ok', false, 'code', 'invalid_state');
  end if;

  v_limit := greatest(1, coalesce(lic.device_limit, 1));

  -- Pengguna ini sudah memegang lisensi aktif LAIN: tolak (tidak menumpuk lisensi).
  if exists (
    select 1
    from public.license_devices d
    join public.premium_licenses l on l.id = d.license_id
    where d.user_id = p_user_id
      and d.license_id <> lic.id
      and l.status = 'active'
      and (l.expires_at is null or l.expires_at > v_now)
  ) then
    return jsonb_build_object('ok', false, 'code', 'already_premium');
  end if;

  -- Aktivasi pertama.
  if lic.status = 'unused' then
    v_days := case lic.plan
      when '30_days'  then 30
      when '90_days'  then 90
      when '365_days' then 365
      else null
    end;
    if v_days is null and lic.plan is distinct from 'lifetime' then
      return jsonb_build_object('ok', false, 'code', 'invalid_plan');
    end if;

    update public.premium_licenses
       set status       = 'active',
           activated_by = p_user_id,
           activated_at = v_now,
           expires_at   = case when v_days is null then null else v_now + make_interval(days => v_days) end
     where id = lic.id
    returning * into lic;
    v_first := true;
  end if;

  -- Pengikatan perangkat.
  select id into v_dev_id from public.license_devices
    where license_id = lic.id and user_id = p_user_id for update;

  if found then
    -- User sama: segarkan installation hash (mis. data lokal dibersihkan).
    -- Bila hash itu dipakai baris lain, lepaskan baris lain tsb dulu.
    delete from public.license_devices
      where license_id = lic.id and installation_hash = p_installation_hash and id <> v_dev_id;
    update public.license_devices
       set installation_hash = p_installation_hash, last_seen_at = v_now
     where id = v_dev_id;
  else
    -- Installation yang sama dengan identitas Guest berbeda: ambil alih slot itu.
    select id into v_dev_id from public.license_devices
      where license_id = lic.id and installation_hash = p_installation_hash for update;
    if found then
      update public.license_devices set user_id = p_user_id, last_seen_at = v_now where id = v_dev_id;
    else
      select count(*) into v_count from public.license_devices where license_id = lic.id;
      if v_count >= v_limit then
        -- Lepas SATU slot basi (tak terlihat >= p_stale_days) agar instal ulang tidak terkunci permanen.
        select id into v_stale_id from public.license_devices
          where license_id = lic.id and last_seen_at < v_now - make_interval(days => greatest(1, p_stale_days))
          order by last_seen_at asc limit 1;
        if found then
          delete from public.license_devices where id = v_stale_id;
          v_count := v_count - 1;
        end if;
      end if;
      if v_count >= v_limit then
        return jsonb_build_object('ok', false, 'code', 'device_limit_reached');
      end if;
      insert into public.license_devices (license_id, user_id, installation_hash, created_at, last_seen_at)
      values (lic.id, p_user_id, p_installation_hash, v_now, v_now);
    end if;
  end if;

  return jsonb_build_object(
    'ok', true,
    'code', case when v_first then 'activated' else 'device_bound' end,
    'license', jsonb_build_object(
      'plan', lic.plan,
      'status', lic.status,
      'activated_at', lic.activated_at,
      'expires_at', lic.expires_at,
      'device_limit', v_limit
    ),
    'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 8. Pemeriksaan lisensi untuk satu user (dipakai license-validate & access-status)
--    reason: ok | no_license | revoked | expired | device_mismatch
-- ---------------------------------------------------------------------
create or replace function public.license_check(
  p_user_id           uuid,
  p_installation_hash text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_now    timestamptz := now();
  lic      public.premium_licenses%rowtype;
  dev      public.license_devices%rowtype;
  v_reason text;
begin
  if p_user_id is null then
    return jsonb_build_object('premium', false, 'reason', 'no_license', 'license', null, 'server_time', v_now);
  end if;

  -- Pilih lisensi terbaik milik user: yang aktif & belum lewat dulu, lalu yang terbaru.
  select l.* into lic
  from public.license_devices d
  join public.premium_licenses l on l.id = d.license_id
  where d.user_id = p_user_id
  order by (l.status = 'active' and (l.expires_at is null or l.expires_at > v_now)) desc,
           l.activated_at desc nulls last
  limit 1;

  if not found then
    return jsonb_build_object('premium', false, 'reason', 'no_license', 'license', null, 'server_time', v_now);
  end if;

  select * into dev from public.license_devices
    where license_id = lic.id and user_id = p_user_id;

  -- Lazy expiry.
  if lic.status = 'active' and lic.expires_at is not null and lic.expires_at <= v_now then
    update public.premium_licenses set status = 'expired' where id = lic.id and status = 'active';
    lic.status := 'expired';
  end if;

  if lic.status = 'revoked' then
    v_reason := 'revoked';
  elsif lic.status = 'expired' then
    v_reason := 'expired';
  elsif lic.status <> 'active' then
    v_reason := 'no_license';
  elsif p_installation_hash is not null and dev.installation_hash <> p_installation_hash then
    v_reason := 'device_mismatch';
  else
    v_reason := 'ok';
  end if;

  -- Catat last_seen (dibatasi: paling sering tiap 5 menit).
  if v_reason = 'ok' and dev.last_seen_at < v_now - interval '5 minutes' then
    update public.license_devices set last_seen_at = v_now where id = dev.id;
  end if;

  return jsonb_build_object(
    'premium', v_reason = 'ok',
    'reason', v_reason,
    'license', jsonb_build_object(
      'plan', lic.plan,
      'status', lic.status,
      'activated_at', lic.activated_at,
      'expires_at', lic.expires_at,
      'device_limit', greatest(1, coalesce(lic.device_limit, 1))
    ),
    'server_time', v_now
  );
end $$;

-- ---------------------------------------------------------------------
-- 9. Hak eksekusi: HANYA service_role. Klien (anon/authenticated) tidak boleh memanggil RPC ini.
-- ---------------------------------------------------------------------
revoke all on function public.rate_limit_hit(text, integer, integer)            from public, anon, authenticated;
revoke all on function public.rate_limit_peek(text, integer, integer)           from public, anon, authenticated;
revoke all on function public.license_expire_due()                              from public, anon, authenticated;
revoke all on function public.license_activate(text, uuid, text, integer)       from public, anon, authenticated;
revoke all on function public.license_check(uuid, text)                         from public, anon, authenticated;

grant execute on function public.rate_limit_hit(text, integer, integer)         to service_role;
grant execute on function public.rate_limit_peek(text, integer, integer)        to service_role;
grant execute on function public.license_expire_due()                           to service_role;
grant execute on function public.license_activate(text, uuid, text, integer)    to service_role;
grant execute on function public.license_check(uuid, text)                      to service_role;

grant select, insert, update, delete on table public.premium_licenses    to service_role;
grant select, insert, update, delete on table public.license_devices     to service_role;
grant select, insert, update, delete on table public.license_rate_limits to service_role;
