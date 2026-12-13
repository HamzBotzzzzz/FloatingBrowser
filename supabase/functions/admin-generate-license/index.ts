// admin-generate-license — hanya untuk admin (header x-admin-secret = ADMIN_API_SECRET).
// Membuat Premium Key acak. Plaintext key HANYA ada di respons ini; database hanya menyimpan SHA-256.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { checkAdmin, serviceClient } from "../_shared/auth.ts";
import { generateKey, isPlan, normalizeKey, sha256Hex } from "../_shared/license.ts";

const MAX_COUNT = 20;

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

    const plan = body.plan;
    if (!isPlan(plan)) {
      return fail(400, "invalid_plan", "plan harus salah satu: 30_days, 90_days, 365_days, lifetime.");
    }
    const deviceLimit = body.device_limit === undefined ? 1 : body.device_limit;
    if (typeof deviceLimit !== "number" || !Number.isInteger(deviceLimit) || deviceLimit < 1 || deviceLimit > 100) {
      return fail(400, "invalid_device_limit", "device_limit harus bilangan bulat 1-100.");
    }
    const count = body.count === undefined ? 1 : body.count;
    if (typeof count !== "number" || !Number.isInteger(count) || count < 1 || count > MAX_COUNT) {
      return fail(400, "invalid_count", `count harus bilangan bulat 1-${MAX_COUNT}.`);
    }
    let note: string | null = null;
    if (body.note !== undefined && body.note !== null) {
      if (typeof body.note !== "string" || body.note.length > 200) {
        return fail(400, "invalid_note", "note maksimal 200 karakter.");
      }
      note = body.note.trim() || null;
    }

    // Buat key + hash. Plaintext hanya disimpan di memori fungsi ini.
    const generated: { key: string; hash: string }[] = [];
    for (let i = 0; i < count; i++) {
      const key = generateKey();
      const norm = normalizeKey(key)!;
      generated.push({ key, hash: await sha256Hex(norm) });
    }

    const rows = generated.map((g) => ({
      key_hash: g.hash,
      plan,
      status: "unused",
      device_limit: deviceLimit,
      expires_at: null, // dihitung saat aktivasi (waktu server); lifetime tetap NULL
      note,
    }));
    const { data, error } = await client.from("premium_licenses").insert(rows).select("id, key_hash, created_at");
    if (error || !data || data.length !== rows.length) {
      console.error("admin-generate-license: insert failed", error?.code ?? "unknown");
      return fail(500, "server_error", "Gagal menyimpan lisensi.");
    }

    type Saved = { id: string; key_hash: string; created_at: string };
    const byHash = new Map<string, Saved>((data as Saved[]).map((r) => [r.key_hash, r]));
    const keys = generated.map((g) => {
      const row = byHash.get(g.hash);
      return { id: row?.id ?? null, key: g.key, plan, device_limit: deviceLimit, created_at: row?.created_at ?? null };
    });

    return json({
      ok: true,
      code: "generated",
      message: "Simpan key sekarang. Key TIDAK dapat ditampilkan lagi (database hanya menyimpan hash).",
      keys,
    }, 201);
  } catch (e) {
    console.error("admin-generate-license: error", e instanceof Error ? e.message : "unknown");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
