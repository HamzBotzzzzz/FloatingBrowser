// license-validate — memeriksa lisensi milik user (JWT Guest) + installation_id.
// Semua keputusan di server: status, masa berlaku (jam database), revoke, device binding.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { rateHit, requireUser, serviceClient } from "../_shared/auth.ts";
import { hashInstallationId, validInstallationId } from "../_shared/license.ts";
import { getPremiumState } from "../_shared/premium.ts";

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();
    const userId = await requireUser(req, client);
    if (!userId) return fail(401, "unauthorized", "Sesi tidak valid.");

    const rl = await rateHit(client, `val_user:${userId}`, 600, 60);
    if (!rl.allowed) return fail(429, "rate_limited", "Terlalu banyak permintaan.", { retry_after: rl.retry_after });

    const body = await readJsonObject(req);
    if (!body) return fail(400, "invalid_request", "Body JSON tidak valid.");
    if (!validInstallationId(body.installation_id)) return fail(400, "invalid_installation", "Installation ID tidak valid.");

    const state = await getPremiumState(client, userId, await hashInstallationId(body.installation_id));
    return json({
      ok: true,
      code: state.reason, // ok | no_license | revoked | expired | device_mismatch
      premium: state.premium,
      license: state.license,
      server_time: state.server_time,
    });
  } catch (e) {
    const msg = e instanceof Error ? e.message : "unknown";
    console.error("license-validate: error", msg);
    if (msg === "rate_limit_unavailable") return fail(503, "service_unavailable", "Layanan sementara tidak tersedia.");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
