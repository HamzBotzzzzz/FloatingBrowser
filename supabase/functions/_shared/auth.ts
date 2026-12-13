import { createClient, SupabaseClient } from "npm:@supabase/supabase-js@2";
import { sha256Bytes, sha256Hex, timingSafeEqual } from "./license.ts";
import { clientIp } from "./http.ts";

let cached: SupabaseClient | null = null;

/** Klien service_role. Hanya hidup di dalam Edge Function; tidak pernah dikirim ke klien. */
export function serviceClient(): SupabaseClient {
  if (cached) return cached;
  const url = Deno.env.get("SUPABASE_URL");
  const key = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if (!url || !key) throw new Error("supabase_env_missing");
  cached = createClient(url, key, { auth: { persistSession: false, autoRefreshToken: false } });
  return cached;
}

/** Verifikasi JWT pengguna (Guest) lewat Supabase Auth. Mengembalikan user_id terverifikasi atau null. */
export async function requireUser(req: Request, client: SupabaseClient): Promise<string | null> {
  const header = req.headers.get("authorization") ?? "";
  const m = /^Bearer\s+([A-Za-z0-9\-_.]{20,4096})$/.exec(header);
  if (!m) return null;
  try {
    const { data, error } = await client.auth.getUser(m[1]);
    if (error || !data?.user?.id) return null;
    return data.user.id;
  } catch {
    return null;
  }
}

export type RateResult = { allowed: boolean; hits: number; retry_after: number };

export async function rateHit(client: SupabaseClient, bucket: string, windowSec: number, limit: number): Promise<RateResult> {
  const { data, error } = await client.rpc("rate_limit_hit", {
    p_bucket: bucket, p_window_seconds: windowSec, p_limit: limit,
  });
  if (error || !data) throw new Error("rate_limit_unavailable");
  return data as RateResult;
}

export async function ratePeek(client: SupabaseClient, bucket: string, windowSec: number, limit: number): Promise<RateResult> {
  const { data, error } = await client.rpc("rate_limit_peek", {
    p_bucket: bucket, p_window_seconds: windowSec, p_limit: limit,
  });
  if (error || !data) throw new Error("rate_limit_unavailable");
  return data as RateResult;
}

export async function ipBucketId(req: Request): Promise<string> {
  return (await sha256Hex(`fb-ip:v1:${clientIp(req)}`)).slice(0, 32);
}

export type AdminCheck =
  | { ok: true }
  | { ok: false; status: 401 | 429 | 503; code: string; message: string; retry_after?: number };

const ADMIN_FAIL_WINDOW_SEC = 900;
const ADMIN_FAIL_LIMIT = 10;

/**
 * Autentikasi admin: header `x-admin-secret` dibandingkan (waktu-konstan) dengan secret
 * ADMIN_API_SECRET di Supabase Edge Function Secrets. Percobaan GAGAL dibatasi per IP.
 * Secret tidak pernah dicatat atau dikembalikan.
 */
export async function checkAdmin(req: Request, client: SupabaseClient): Promise<AdminCheck> {
  const secret = Deno.env.get("ADMIN_API_SECRET");
  if (!secret || secret.length < 32) {
    return { ok: false, status: 503, code: "admin_not_configured", message: "Admin API belum dikonfigurasi." };
  }
  const bucket = `admin_fail:${await ipBucketId(req)}`;
  const peek = await ratePeek(client, bucket, ADMIN_FAIL_WINDOW_SEC, ADMIN_FAIL_LIMIT);
  if (!peek.allowed) {
    return { ok: false, status: 429, code: "rate_limited", message: "Terlalu banyak percobaan. Coba lagi nanti.", retry_after: peek.retry_after };
  }
  const provided = req.headers.get("x-admin-secret") ?? "";
  const [a, b] = await Promise.all([sha256Bytes(provided.slice(0, 256)), sha256Bytes(secret)]);
  if (timingSafeEqual(a, b)) return { ok: true };
  await rateHit(client, bucket, ADMIN_FAIL_WINDOW_SEC, ADMIN_FAIL_LIMIT);
  return { ok: false, status: 401, code: "unauthorized", message: "Tidak diizinkan." };
}
