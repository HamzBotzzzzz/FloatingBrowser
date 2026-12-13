package com.ilham.floatingbrowser.supabase

import android.content.Context
import org.json.JSONObject

/**
 * Memanggil Edge Function license-activate dengan sesi Guest.
 * Hanya server yang memutuskan: user_id dari JWT terverifikasi, waktu dari jam server.
 * Panggil dari thread latar. Key tidak pernah dicatat ke Logcat.
 */
internal class LicenseRepository(context: Context) {

    private val appContext = context.applicationContext
    private val auth = SupabaseAuthManager(appContext)

    fun activate(rawKey: String): ActivationResult {
        return try {
            val payload = JSONObject()
                .put("key", rawKey)
                .put("installation_id", InstallationId.get(appContext))
            var session = auth.ensureSession()
            var reply = SupabaseHttp.postJson(SupabaseConfig.LICENSE_ACTIVATE_URL, session.accessToken, payload)
            if (reply.code == 401) {
                session = auth.forceRefresh(session)
                reply = SupabaseHttp.postJson(SupabaseConfig.LICENSE_ACTIVATE_URL, session.accessToken, payload)
            }
            parse(reply)
        } catch (e: SupabaseException) {
            ActivationResult.Failure(
                when (e.kind) {
                    FailureKind.NO_INTERNET -> LicenseFailure.NO_INTERNET
                    FailureKind.TIMEOUT -> LicenseFailure.TIMEOUT
                    FailureKind.SIGN_IN_FAILED, FailureKind.INVALID_TOKEN -> LicenseFailure.UNAUTHORIZED
                    FailureKind.SERVER_ERROR -> LicenseFailure.SERVER_ERROR
                    FailureKind.INVALID_RESPONSE -> LicenseFailure.INVALID_RESPONSE
                }
            )
        } catch (e: Exception) {
            ActivationResult.Failure(LicenseFailure.INVALID_RESPONSE)
        }
    }

    private fun parse(reply: HttpReply): ActivationResult {
        val json = try {
            JSONObject(reply.body)
        } catch (e: Exception) {
            null
        }

        if (reply.code in 200..299) {
            return try {
                if (json == null || !json.getBoolean("ok") || !json.getBoolean("premium")) {
                    ActivationResult.Failure(LicenseFailure.INVALID_RESPONSE)
                } else {
                    val license = json.getJSONObject("license")
                    val plan = license.getString("plan")
                    val expiresAt = if (license.isNull("expires_at")) null else license.getString("expires_at")
                    if (plan.isBlank()) ActivationResult.Failure(LicenseFailure.INVALID_RESPONSE)
                    else ActivationResult.Success(plan, expiresAt)
                }
            } catch (e: Exception) {
                ActivationResult.Failure(LicenseFailure.INVALID_RESPONSE)
            }
        }

        val code = json?.optString("code", "") ?: ""
        val reason = when (code) {
            "invalid_key_format" -> LicenseFailure.INVALID_FORMAT
            "invalid_key" -> LicenseFailure.INVALID_KEY
            "key_revoked" -> LicenseFailure.KEY_REVOKED
            "key_expired" -> LicenseFailure.KEY_EXPIRED
            "device_limit_reached" -> LicenseFailure.DEVICE_LIMIT
            "already_premium" -> LicenseFailure.ALREADY_PREMIUM
            "rate_limited" -> LicenseFailure.RATE_LIMITED
            "unauthorized" -> LicenseFailure.UNAUTHORIZED
            else -> when (reply.code) {
                429 -> LicenseFailure.RATE_LIMITED
                401, 403 -> LicenseFailure.UNAUTHORIZED
                else -> LicenseFailure.SERVER_ERROR
            }
        }
        return ActivationResult.Failure(reason)
    }
}
