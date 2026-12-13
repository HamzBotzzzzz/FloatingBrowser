package com.ilham.floatingbrowser.supabase

/** Respons Edge Function access-status, sudah divalidasi. */
data class AccessStatus(
    val authenticated: Boolean,
    val userId: String,
    val tier: String,
    val accessGranted: Boolean,
    val sessionActive: Boolean,
    val expiresAt: String?,
    val canWatchAd: Boolean,
    /** Stage 11B: paket Premium dari server (null bila bukan Premium). */
    val plan: String? = null,
    /** Stage 11C: sisa detik sesi gratis menurut SERVER saat respons dibuat (null bila tidak dikirim). */
    val remainingSeconds: Long? = null
)

/** Jenis kegagalan. Pada SEMUA kegagalan, akses TIDAK diberikan. */
enum class FailureKind {
    NO_INTERNET,
    TIMEOUT,
    SIGN_IN_FAILED,
    INVALID_TOKEN,
    SERVER_ERROR,
    INVALID_RESPONSE
}

sealed class AccessResult {
    data class Success(val status: AccessStatus) : AccessResult()
    data class Failure(val kind: FailureKind) : AccessResult()
}

/** Sesi Supabase di perangkat. toString() sengaja tidak memuat token. */
internal class StoredSession(
    val accessToken: String,
    val refreshToken: String,
    /** Waktu kedaluwarsa access token, epoch detik. */
    val expiresAtSec: Long,
    val userId: String
) {
    fun isExpiringSoon(nowSec: Long): Boolean =
        expiresAtSec - nowSec <= SupabaseConfig.REFRESH_MARGIN_SEC

    override fun toString(): String = "StoredSession(userId=$userId)"
}

/** Kegagalan internal berjenis; token tidak pernah masuk pesan. */
internal class SupabaseException(val kind: FailureKind, val httpCode: Int = 0) : Exception(kind.name)
