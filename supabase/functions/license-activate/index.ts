// license-activate — APK mengirim Premium Key + installation_id dengan JWT Guest.
// user_id & waktu SELALU dari server (JWT terverifikasi + jam database); input APK soal itu diabaikan.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { ipBucketId, rateHit, requireUser, serviceClient } from "../_shared/auth.ts";
import { hashInstallationId, normalizeKey, sha256Hex, validInstallationId } from "../_shared/license.ts";

const WINDOW_SEC = 900;      // 15 menit
const USER_LIMIT = 8;        // percobaan aktivasi per user / jendela
const IP_LIMIT = 40;         // percobaan aktivasi per IP / jendela

const FAILURES: Record<string, [number, string]> = {
  invalid_key: [404, "Key tidak ditemukan."],
  key_revoked: [403, "Key ini sudah dicabut."],
  key_expired: [403, "Key ini sudah kedaluwarsa."],
  device_limit_reached: [409, "Batas perangkat untuk key ini sudah tercapai."],
  already_premium: [409, "Akun ini sudah memiliki lisensi Premium aktif."],
  invalid_plan: [500, "Paket lisensi tidak valid. Hubungi admin."],
  invalid_state: [409, "Status key tidak dapat diaktifkan."],
  invalid_request: [400, "Permintaan tidak valid."],
};

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();

    // 1) Batas per IP sebelum pekerjaan mahal.
    const ip = await rateHit(client, `act_ip:${await ipBucketId(req)}`, WINDOW_SEC, IP_LIMIT);
    if (!ip.allowed) return fail(429, "rate_limited", "Terlalu banyak percobaan. Coba lagi nanti.", { retry_after: ip.retry_after });

    // 2) JWT Guest diverifikasi lewat Supabase Auth.
    const userId = await requireUser(req, client);
    if (!userId) return fail(401, "unauthorized", "Sesi tidak valid.");

    // 3) Batas per user.
    const usr = await rateHit(client, `act_user:${userId}`, WINDOW_SEC, USER_LIMIT);
    if (!usr.allowed) return fail(429, "rate_limited", "Terlalu banyak percobaan. Coba lagi nanti.", { retry_after: usr.retry_after });

    // 4) Validasi input.
    const body = await readJsonObject(req);
    if (!body) return fail(400, "invalid_request", "Body JSON tidak valid.");
    const norm = normalizeKey(body.key);
    if (!norm) return fail(400, "invalid_key_format", "Format key tidak valid.");
    if (!validInstallationId(body.installation_id)) return fail(400, "invalid_installation", "Installation ID tidak valid.");

    // 5) Aktivasi atomik di database (baris dikunci FOR UPDATE).
    const { data, error } = await client.rpc("license_activate", {
      p_key_hash: await sha256Hex(norm),
      p_user_id: userId,
      p_installation_hash: await hashInstallationId(body.installation_id),
    });
    if (error || !data || typeof data.ok !== "boolean") {
      console.error("license-activate: rpc failed", error?.code ?? "unknown");
      return fail(500, "server_error", "Terjadi kesalahan server.");
    }
    if (!data.ok) {
      const [status, message] = FAILURES[data.code as string] ?? [400, "Aktivasi gagal."];
      return fail(status, String(data.code ?? "activation_failed"), message);
    }
    return json({
      ok: true,
      code: data.code, // "activated" (pertama) atau "device_bound" (pemulihan / perangkat tambahan)
      premium: true,
      license: data.license,
      server_time: data.server_time,
    });
  } catch (e) {
    const msg = e instanceof Error ? e.message : "unknown";
    console.error("license-activate: error", msg);
    if (msg === "rate_limit_unavailable") return fail(503, "service_unavailable", "Layanan sementara tidak tersedia.");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
