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

    private val auth = SupabaseAuthManager(context)

    fun fetch(): AccessResult {
        return try {
            var session = auth.ensureSession()
            var reply = SupabaseHttp.postJson(SupabaseConfig.ACCESS_STATUS_URL, session.accessToken, JSONObject())
            if (reply.code == 401) {
                // Token ditolak: refresh sekali lalu coba lagi.
                session = auth.forceRefresh(session)
                reply = SupabaseHttp.postJson(SupabaseConfig.ACCESS_STATUS_URL, session.accessToken, JSONObject())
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

            if (!authenticated || userId.isBlank() || tier.isBlank()) {
                AccessResult.Failure(FailureKind.INVALID_TOKEN)
            } else {
                AccessResult.Success(
                    AccessStatus(authenticated, userId, tier, accessGranted, sessionActive, expiresAt, canWatchAd)
                )
            }
        } catch (e: JSONException) {
            AccessResult.Failure(FailureKind.INVALID_RESPONSE)
        }
    }
}
