package com.ilham.floatingbrowser.supabase

import android.content.Context
import org.json.JSONObject

internal enum class RewardFailure { NO_INTERNET, TIMEOUT, RATE_LIMITED, UNAUTHORIZED, SERVER_ERROR, INVALID_RESPONSE }

internal sealed class AttemptResult {
    /** customData = pengenal attempt untuk AdMob (bukan rahasia kriptografis, tetapi tidak dicatat ke log). */
    class Created(val attemptId: String, val customData: String, val guestId: String) : AttemptResult() {
        override fun toString(): String = "Created(attemptId=$attemptId)"
    }
    object SessionActive : AttemptResult()
    object PremiumActive : AttemptResult()
    class Failure(val reason: RewardFailure) : AttemptResult()
}

internal enum class RewardStatus { PENDING, VERIFIED, FAILED, EXPIRED }

internal sealed class RewardStatusResult {
    class Ok(val status: RewardStatus, val sessionCreated: Boolean) : RewardStatusResult()
    object NotFound : RewardStatusResult()
    class Failure(val reason: RewardFailure) : RewardStatusResult()
}

/**
 * Stage 11C: memanggil reward-create-attempt dan reward-status memakai JWT Guest.
 * Server yang memutuskan segalanya (identitas dari JWT, waktu dari database). Panggil dari thread latar.
 */
internal class RewardRepository(context: Context) {

    private val appContext = context.applicationContext
    private val auth = SupabaseAuthManager(appContext)

    fun createAttempt(): AttemptResult {
        return try {
            val payload = JSONObject().put("installation_id", InstallationId.get(appContext))
            val (reply, session) = authed(SupabaseConfig.REWARD_CREATE_ATTEMPT_URL, payload)
            parseAttempt(reply, session.userId)
        } catch (e: SupabaseException) {
            AttemptResult.Failure(map(e.kind))
        } catch (e: Exception) {
            AttemptResult.Failure(RewardFailure.INVALID_RESPONSE)
        }
    }

    fun status(attemptId: String): RewardStatusResult {
        return try {
            val payload = JSONObject().put("attempt_id", attemptId)
            val (reply, _) = authed(SupabaseConfig.REWARD_STATUS_URL, payload)
            parseStatus(reply)
        } catch (e: SupabaseException) {
            RewardStatusResult.Failure(map(e.kind))
        } catch (e: Exception) {
            RewardStatusResult.Failure(RewardFailure.INVALID_RESPONSE)
        }
    }

    private fun authed(url: String, payload: JSONObject): Pair<HttpReply, StoredSession> {
        var session = auth.ensureSession()
        var reply = SupabaseHttp.postJson(url, session.accessToken, payload)
        if (reply.code == 401) {
            session = auth.forceRefresh(session)
            reply = SupabaseHttp.postJson(url, session.accessToken, payload)
        }
        return reply to session
    }

    private fun parseAttempt(reply: HttpReply, guestId: String): AttemptResult {
        val json = try { JSONObject(reply.body) } catch (e: Exception) { null }
        if (reply.code in 200..299) {
            return try {
                if (json == null || !json.getBoolean("ok")) return AttemptResult.Failure(RewardFailure.INVALID_RESPONSE)
                val attemptId = json.getString("attempt_id")
                val customData = json.getString("custom_data")
                if (!UUID_RE.matches(attemptId) || customData.isBlank() || customData.length > 200) {
                    AttemptResult.Failure(RewardFailure.INVALID_RESPONSE)
                } else {
                    AttemptResult.Created(attemptId, customData, guestId)
                }
            } catch (e: Exception) {
                AttemptResult.Failure(RewardFailure.INVALID_RESPONSE)
            }
        }
        return when (json?.optString("code", "") ?: "") {
            "session_active" -> AttemptResult.SessionActive
            "premium_active" -> AttemptResult.PremiumActive
            "rate_limited" -> AttemptResult.Failure(RewardFailure.RATE_LIMITED)
            "unauthorized" -> AttemptResult.Failure(RewardFailure.UNAUTHORIZED)
            else -> AttemptResult.Failure(
                when (reply.code) {
                    429 -> RewardFailure.RATE_LIMITED
                    401, 403 -> RewardFailure.UNAUTHORIZED
                    else -> RewardFailure.SERVER_ERROR
                }
            )
        }
    }

    private fun parseStatus(reply: HttpReply): RewardStatusResult {
        if (reply.code == 404) return RewardStatusResult.NotFound
        if (reply.code !in 200..299) {
            return RewardStatusResult.Failure(
                when (reply.code) {
                    429 -> RewardFailure.RATE_LIMITED
                    401, 403 -> RewardFailure.UNAUTHORIZED
                    else -> RewardFailure.SERVER_ERROR
                }
            )
        }
        return try {
            val json = JSONObject(reply.body)
            if (!json.getBoolean("ok")) return RewardStatusResult.Failure(RewardFailure.INVALID_RESPONSE)
            val status = when (json.getString("status")) {
                "pending" -> RewardStatus.PENDING
                "verified" -> RewardStatus.VERIFIED
                "failed" -> RewardStatus.FAILED
                "expired" -> RewardStatus.EXPIRED
                else -> return RewardStatusResult.Failure(RewardFailure.INVALID_RESPONSE)
            }
            RewardStatusResult.Ok(status, json.optBoolean("session_created", false))
        } catch (e: Exception) {
            RewardStatusResult.Failure(RewardFailure.INVALID_RESPONSE)
        }
    }

    private fun map(kind: FailureKind): RewardFailure = when (kind) {
        FailureKind.NO_INTERNET -> RewardFailure.NO_INTERNET
        FailureKind.TIMEOUT -> RewardFailure.TIMEOUT
        FailureKind.SIGN_IN_FAILED, FailureKind.INVALID_TOKEN -> RewardFailure.UNAUTHORIZED
        FailureKind.SERVER_ERROR -> RewardFailure.SERVER_ERROR
        FailureKind.INVALID_RESPONSE -> RewardFailure.INVALID_RESPONSE
    }

    private companion object {
        val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
