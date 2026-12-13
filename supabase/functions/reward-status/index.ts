// reward-status — APK memantau hasil verifikasi SSV untuk attempt MILIKNYA (Stage 11C).
// Attempt milik Guest lain diperlakukan sebagai not_found (tidak membocorkan keberadaannya).
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { rateHit, requireUser, serviceClient } from "../_shared/auth.ts";
import { isUuid } from "../_shared/license.ts";

const WINDOW_SEC = 300;
const USER_LIMIT = 200; // polling ~2-3 dtk selama <= 2 menit per attempt

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();

    const userId = await requireUser(req, client);
    if (!userId) return fail(401, "unauthorized", "Sesi tidak valid.");

    const usr = await rateHit(client, `rs_user:${userId}`, WINDOW_SEC, USER_LIMIT);
    if (!usr.allowed) return fail(429, "rate_limited", "Terlalu banyak permintaan.", { retry_after: usr.retry_after });

    const body = await readJsonObject(req);
    if (!body || !isUuid(body.attempt_id)) return fail(400, "invalid_request", "attempt_id tidak valid.");

    const { data, error } = await client.rpc("reward_attempt_status", {
      p_user_id: userId,
      p_attempt_id: body.attempt_id,
    });
    if (error || !data || typeof data.found !== "boolean") {
      console.error("reward-status: rpc failed", error?.code ?? "unknown");
      return fail(500, "server_error", "Terjadi kesalahan server.");
    }
    if (!data.found) return fail(404, "not_found", "Attempt tidak ditemukan.");

    return json({
      ok: true,
      status: data.status, // pending | verified | failed | expired
      ssv_received: data.ssv_received,
      session_created: data.session_created,
      session_started_at: data.session_started_at ?? null,
      session_expires_at: data.session_expires_at ?? null,
      server_time: data.server_time,
    });
  } catch (e) {
    const msg = e instanceof Error ? e.message : "unknown";
    console.error("reward-status: error", msg);
    if (msg === "rate_limit_unavailable") return fail(503, "service_unavailable", "Layanan sementara tidak tersedia.");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
