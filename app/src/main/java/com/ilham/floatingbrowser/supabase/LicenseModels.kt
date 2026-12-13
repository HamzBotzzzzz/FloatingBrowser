package com.ilham.floatingbrowser.supabase

/** Alasan aktivasi gagal. Pada SEMUA kegagalan, Premium TIDAK diberikan. */
enum class LicenseFailure {
    EMPTY_KEY,
    INVALID_FORMAT,
    INVALID_KEY,
    KEY_REVOKED,
    KEY_EXPIRED,
    DEVICE_LIMIT,
    ALREADY_PREMIUM,
    RATE_LIMITED,
    UNAUTHORIZED,
    NO_INTERNET,
    TIMEOUT,
    SERVER_ERROR,
    INVALID_RESPONSE
}

sealed class ActivationResult {
    /** [plan] dan [expiresAt] berasal dari server (expiresAt null = lifetime). */
    data class Success(val plan: String, val expiresAt: String?) : ActivationResult()
    data class Failure(val reason: LicenseFailure) : ActivationResult()
}
