// reward-create-attempt — APK meminta attempt sebelum menampilkan Rewarded Ad (Stage 11C).
// Identitas HANYA dari JWT terverifikasi. Premium aktif / sesi aktif => tidak ada attempt baru.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { ipBucketId, rateHit, requireUser, serviceClient } from "../_shared/auth.ts";
import { hashInstallationId, validInstallationId } from "../_shared/license.ts";
import { getPremiumState } from "../_shared/premium.ts";

const WINDOW_SEC = 900;  // 15 menit
const USER_LIMIT = 12;   // permintaan attempt per Guest / jendela
const IP_LIMIT = 60;     // per IP / jendela

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();

    const ip = await rateHit(client, `rca_ip:${await ipBucketId(req)}`, WINDOW_SEC, IP_LIMIT);
    if (!ip.allowed) return fail(429, "rate_limited", "Terlalu banyak permintaan. Coba lagi nanti.", { retry_after: ip.retry_after });

    const userId = await requireUser(req, client);
    if (!userId) return fail(401, "unauthorized", "Sesi tidak valid.");

    const usr = await rateHit(client, `rca_user:${userId}`, WINDOW_SEC, USER_LIMIT);
    if (!usr.allowed) return fail(429, "rate_limited", "Terlalu banyak permintaan. Coba lagi nanti.", { retry_after: usr.retry_after });

    // Body hanya membawa installation_id (opsional) untuk pemeriksaan Premium; user_id apa pun diabaikan.
    const body = await readJsonObject(req);
    if (!body) return fail(400, "invalid_request", "Body JSON tidak valid.");
    const instHash = validInstallationId(body.installation_id) ? await hashInstallationId(body.installation_id) : null;

    // Premium aktif: tidak butuh iklan.
    const premium = await getPremiumState(client, userId, instHash);
    if (premium.premium) {
      return fail(409, "premium_active", "Premium aktif; iklan tidak diperlukan.");
    }

    const { data, error } = await client.rpc("reward_create_attempt", { p_user_id: userId });
    if (error || !data || typeof data.code !== "string") {
      console.error("reward-create-attempt: rpc failed", error?.code ?? "unknown");
      return fail(500, "server_error", "Terjadi kesalahan server.");
    }
    if (data.code === "session_active") {
      return fail(409, "session_active", "Sesi akses masih aktif.", {
        expires_at: data.session?.expires_at ?? null,
        remaining_seconds: data.session?.remaining_seconds ?? null,
        server_time: data.server_time,
      });
    }
    if (!data.ok || !data.attempt_id || !data.custom_data) {
      return fail(500, "server_error", "Terjadi kesalahan server.");
    }
    return json({
      ok: true,
      code: data.code, // created | reused
      attempt_id: data.attempt_id,
      custom_data: data.custom_data, // dipasang ke ServerSideVerificationOptions.customData
      expires_at: data.expires_at,
      server_time: data.server_time,
    });
  } catch (e) {
    const msg = e instanceof Error ? e.message : "unknown";
    console.error("reward-create-attempt: error", msg);
    if (msg === "rate_limit_unavailable") return fail(503, "service_unavailable", "Layanan sementara tidak tersedia.");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
