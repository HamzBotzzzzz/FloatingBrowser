// admin-manage-license — admin: list / get / revoke / reset_devices.
// Autentikasi: header x-admin-secret = ADMIN_API_SECRET. Tidak pernah mengembalikan key_hash penuh.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { checkAdmin, serviceClient } from "../_shared/auth.ts";
import { isUuid, normalizeKey, sha256Hex } from "../_shared/license.ts";
import type { SupabaseClient } from "npm:@supabase/supabase-js@2";

const STATUSES = ["unused", "active", "expired", "revoked"];

type Row = {
  id: string; key_hash: string; plan: string; status: string; activated_by: string | null;
  activated_at: string | null; expires_at: string | null; device_limit: number; created_at: string;
  revoked_at?: string | null; note?: string | null;
};

const COLUMNS = "id, key_hash, plan, status, activated_by, activated_at, expires_at, device_limit, created_at, revoked_at, note";

function publicView(r: Row, devices?: number) {
  const expired = r.status === "active" && r.expires_at !== null && Date.parse(r.expires_at) <= Date.now();
  return {
    id: r.id,
    key_hash_prefix: r.key_hash.slice(0, 8),
    plan: r.plan,
    status: expired ? "expired" : r.status,
    activated_by: r.activated_by,
    activated_at: r.activated_at,
    expires_at: r.expires_at,
    device_limit: r.device_limit,
    devices_bound: devices,
    created_at: r.created_at,
    revoked_at: r.revoked_at ?? null,
    note: r.note ?? null,
  };
}

/** Resolve target dari `id` (uuid) atau `key` (plaintext; di-hash, tidak dicatat). */
async function resolveTarget(client: SupabaseClient, body: Record<string, unknown>): Promise<Row | null | "bad"> {
  if (body.id !== undefined) {
    if (!isUuid(body.id)) return "bad";
    const { data, error } = await client.from("premium_licenses").select(COLUMNS).eq("id", body.id).maybeSingle();
    if (error) throw new Error("db_error");
    return (data as Row | null) ?? null;
  }
  if (body.key !== undefined) {
    const norm = normalizeKey(body.key);
    if (!norm) return "bad";
    const { data, error } = await client.from("premium_licenses").select(COLUMNS).eq("key_hash", await sha256Hex(norm)).maybeSingle();
    if (error) throw new Error("db_error");
    return (data as Row | null) ?? null;
  }
  return "bad";
}

async function deviceCount(client: SupabaseClient, licenseId: string): Promise<number> {
  const { count, error } = await client.from("license_devices").select("id", { count: "exact", head: true }).eq("license_id", licenseId);
  if (error) throw new Error("db_error");
  return count ?? 0;
}

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();
    const admin = await checkAdmin(req, client);
    if (!admin.ok) {
      return fail(admin.status, admin.code, admin.message, admin.retry_after ? { retry_after: admin.retry_after } : {});
    }
    const body = await readJsonObject(req);
    if (!body) return fail(400, "invalid_request", "Body JSON tidak valid.");

    switch (body.action) {
      case "list": {
        await client.rpc("license_expire_due"); // sinkronkan status kedaluwarsa sebelum menampilkan
        let limit = body.limit === undefined ? 50 : body.limit;
        let offset = body.offset === undefined ? 0 : body.offset;
        if (typeof limit !== "number" || !Number.isInteger(limit) || limit < 1 || limit > 100) return fail(400, "invalid_request", "limit 1-100.");
        if (typeof offset !== "number" || !Number.isInteger(offset) || offset < 0 || offset > 100000) return fail(400, "invalid_request", "offset tidak valid.");
        let q = client.from("premium_licenses").select(COLUMNS, { count: "exact" });
        if (body.status !== undefined) {
          if (typeof body.status !== "string" || !STATUSES.includes(body.status)) return fail(400, "invalid_request", "status tidak valid.");
          q = q.eq("status", body.status);
        }
        const { data, error, count } = await q.order("created_at", { ascending: false }).range(offset, offset + limit - 1);
        if (error) throw new Error("db_error");
        const rows = (data ?? []) as Row[];
        // Jumlah perangkat per lisensi (satu query).
        const counts = new Map<string, number>();
        if (rows.length > 0) {
          const { data: devs, error: de } = await client.from("license_devices").select("license_id").in("license_id", rows.map((r) => r.id));
          if (de) throw new Error("db_error");
          for (const d of devs ?? []) counts.set(d.license_id, (counts.get(d.license_id) ?? 0) + 1);
        }
        return json({ ok: true, code: "listed", total: count ?? rows.length, licenses: rows.map((r) => publicView(r, counts.get(r.id) ?? 0)) });
      }

      case "get": {
        const target = await resolveTarget(client, body);
        if (target === "bad") return fail(400, "invalid_request", "Sertakan id (uuid) atau key.");
        if (!target) return fail(404, "not_found", "Lisensi tidak ditemukan.");
        const { data: devs, error } = await client.from("license_devices")
          .select("id, user_id, created_at, last_seen_at").eq("license_id", target.id).order("created_at");
        if (error) throw new Error("db_error");
        return json({ ok: true, code: "found", license: publicView(target, devs?.length ?? 0), devices: devs ?? [] });
      }

      case "revoke": {
        const target = await resolveTarget(client, body);
        if (target === "bad") return fail(400, "invalid_request", "Sertakan id (uuid) atau key.");
        if (!target) return fail(404, "not_found", "Lisensi tidak ditemukan.");
        if (target.status === "revoked") return json({ ok: true, code: "already_revoked", license: publicView(target, await deviceCount(client, target.id)) });
        const { data, error } = await client.from("premium_licenses")
          .update({ status: "revoked", revoked_at: new Date().toISOString() })
          .eq("id", target.id).select(COLUMNS).single();
        if (error || !data) throw new Error("db_error");
        return json({ ok: true, code: "revoked", license: publicView(data as Row, await deviceCount(client, target.id)) });
      }

      case "reset_devices": {
        const target = await resolveTarget(client, body);
        if (target === "bad") return fail(400, "invalid_request", "Sertakan id (uuid) atau key.");
        if (!target) return fail(404, "not_found", "Lisensi tidak ditemukan.");
        const { data, error } = await client.from("license_devices").delete().eq("license_id", target.id).select("id");
        if (error) throw new Error("db_error");
        return json({ ok: true, code: "devices_reset", removed: data?.length ?? 0, license: publicView(target, 0) });
      }

      default:
        return fail(400, "invalid_action", "action harus: list, get, revoke, atau reset_devices.");
    }
  } catch (e) {
    console.error("admin-manage-license: error", e instanceof Error ? e.message : "unknown");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
