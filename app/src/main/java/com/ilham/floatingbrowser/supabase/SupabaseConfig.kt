package com.ilham.floatingbrowser.supabase

/**
 * Konfigurasi Supabase (Stage 11A).
 *
 * Publishable key memang boleh berada di aplikasi (hak aksesnya dibatasi RLS/Edge Function).
 * JANGAN PERNAH menaruh service_role key atau secret key di sini atau di mana pun di APK.
 */
internal object SupabaseConfig {
    const val PROJECT_URL = "https://tzioeqohkiifmjfenyws.supabase.co"
    const val PUBLISHABLE_KEY = "sb_publishable_af-tZwJ6OJY8Q-oTYH7Z1w_JYG7LADL"
    const val EDGE_FUNCTION_NAME = "access-status"

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 15_000

    /** Token diperbarui bila sisa umurnya kurang dari ini. */
    const val REFRESH_MARGIN_SEC = 60L

    val AUTH_SIGNUP_URL get() = "$PROJECT_URL/auth/v1/signup"
    val AUTH_REFRESH_URL get() = "$PROJECT_URL/auth/v1/token?grant_type=refresh_token"
    val ACCESS_STATUS_URL get() = "$PROJECT_URL/functions/v1/$EDGE_FUNCTION_NAME"

    // Stage 11B: Premium License
    val LICENSE_ACTIVATE_URL get() = "$PROJECT_URL/functions/v1/license-activate"
    val LICENSE_VALIDATE_URL get() = "$PROJECT_URL/functions/v1/license-validate"

    // Stage 11C: Rewarded Ads
    val REWARD_CREATE_ATTEMPT_URL get() = "$PROJECT_URL/functions/v1/reward-create-attempt"
    val REWARD_STATUS_URL get() = "$PROJECT_URL/functions/v1/reward-status"
}
