// access-status — Stage 11A + 11B.
//
// CATATAN: ZIP Stage 11A tidak memuat source fungsi ini, jadi file ini ditulis ulang mengikuti
// kontrak yang di-parse APK (AccessStatusRepository.kt). Bila versi yang sudah ter-deploy punya
// logika tambahan, gabungkan HANYA blok "STAGE 11B PREMIUM" di bawah.
//
// Kontrak respons (field wajib dibaca APK): authenticated, user_id, tier, access_granted,
// session_active, expires_at, can_watch_ad. Field tambahan (premium, plan, license_status,
// server_time) diabaikan oleh APK lama.
import { fail, json, methodNotAllowed, readJsonObject } from "../_shared/http.ts";
import { requireUser, serviceClient } from "../_shared/auth.ts";
import { hashInstallationId, validInstallationId } from "../_shared/license.ts";
import { getPremiumState } from "../_shared/premium.ts";

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "POST") return methodNotAllowed();
  try {
    const client = serviceClient();
    const userId = await requireUser(req, client);
    if (!userId) {
      return json({ authenticated: false, ok: false, code: "unauthorized", message: "Sesi tidak valid." }, 401);
    }

    // installation_id opsional (APK lama mengirim body kosong).
    const body = await readJsonObject(req);
    const instHash = body && validInstallationId(body.installation_id)
      ? await hashInstallationId(body.installation_id)
      : null;

    // ==== STAGE 11B PREMIUM ====
    const state = await getPremiumState(client, userId, instHash);
    if (state.premium && state.license) {
      return json({
        authenticated: true,
        user_id: userId,
        tier: "premium",
        access_granted: true,
        session_active: true,
        expires_at: state.license.expires_at, // null = lifetime
        can_watch_ad: false,
        premium: true,
        plan: state.license.plan,
        license_status: state.license.status,
        server_time: state.server_time,
      });
    }
    // ==== END STAGE 11B PREMIUM ====

    // Bukan Premium: tetap Guest tanpa akses (sesi gratis/iklan = Stage 11C).
    return json({
      authenticated: true,
      user_id: userId,
      tier: "guest",
      access_granted: false,
      session_active: false,
      expires_at: null,
      can_watch_ad: false,
      premium: false,
      plan: null,
      license_status: state.reason, // no_license | revoked | expired | device_mismatch
      server_time: state.server_time,
    });
  } catch (e) {
    console.error("access-status: error", e instanceof Error ? e.message : "unknown");
    return fail(500, "server_error", "Terjadi kesalahan server.");
  }
});
