package com.ilham.floatingbrowser.supabase

import android.content.Context
import org.json.JSONException
import org.json.JSONObject

/**
 * Memanggil Edge Function access-status memakai sesi Guest.
 * Hanya hasil server yang valid yang dianggap sukses; kegagalan APA PUN = tidak ada akses.
 * Panggil dari thread latar.
 */
internal class AccessStatusRepository(context: Context) {

    private val appContext = context.applicationContext
    private val auth = SupabaseAuthManager(appContext)

    fun fetch(): AccessResult {
        return try {
            // Stage 11B: installation ID acak (bukan identifier hardware) untuk pemeriksaan perangkat di server.
            val payload = JSONObject().put("installation_id", InstallationId.get(appContext))
            var session = auth.ensureSession()
            var reply = SupabaseHttp.postJson(SupabaseConfig.ACCESS_STATUS_URL, session.accessToken, payload)
            if (reply.code == 401) {
                // Token ditolak: refresh sekali lalu coba lagi.
                session = auth.forceRefresh(session)
                reply = SupabaseHttp.postJson(SupabaseConfig.ACCESS_STATUS_URL, session.accessToken, payload)
            }
            when {
                reply.code in 200..299 -> parse(reply.body)
                reply.code == 401 || reply.code == 403 -> AccessResult.Failure(FailureKind.INVALID_TOKEN)
                else -> AccessResult.Failure(FailureKind.SERVER_ERROR)
            }
        } catch (e: SupabaseException) {
            AccessResult.Failure(e.kind)
        } catch (e: RuntimeException) {
            AccessResult.Failure(FailureKind.INVALID_RESPONSE)
        }
    }

    private fun parse(body: String): AccessResult {
        return try {
            val json = JSONObject(body)
            val authenticated = json.getBoolean("authenticated")
            val userId = json.getString("user_id")
            val tier = json.getString("tier")
            val accessGranted = json.getBoolean("access_granted")
            val sessionActive = json.getBoolean("session_active")
            val canWatchAd = json.getBoolean("can_watch_ad")
            val expiresAt = if (json.isNull("expires_at")) null else json.opt("expires_at")?.toString()
            val plan = if (json.isNull("plan")) null else json.optString("plan", "").ifBlank { null }
            // Stage 11C: sisa waktu sesi gratis dari server (opsional; server lama tidak mengirim).
            val remaining = if (!json.has("remaining_seconds") || json.isNull("remaining_seconds")) null
                else json.optLong("remaining_seconds", -1L).takeIf { it >= 0L }

            if (!authenticated || userId.isBlank() || tier.isBlank()) {
                AccessResult.Failure(FailureKind.INVALID_TOKEN)
            } else {
                AccessResult.Success(
                    AccessStatus(authenticated, userId, tier, accessGranted, sessionActive, expiresAt, canWatchAd, plan, remaining)
                )
            }
        } catch (e: JSONException) {
            AccessResult.Failure(FailureKind.INVALID_RESPONSE)
        }
    }
}
