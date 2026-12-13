package com.ilham.floatingbrowser.ads

import android.content.Context

/**
 * Stage 11C: mengingat attempt yang iklannya SUDAH selesai tetapi SSV belum terkonfirmasi, supaya START
 * berikutnya memeriksa reward-status dulu (bukan menampilkan iklan lagi). Hanya berisi id attempt
 * (UUID milik Guest ini); BUKAN bukti akses. Akses selalu dari access-status server.
 */
internal object PendingRewardStore {

    private const val PREFS = "floating_browser_reward"
    private const val KEY_ATTEMPT = "attempt_id"
    private const val KEY_WATCHED = "ad_watched"

    class Pending(val attemptId: String, val adWatched: Boolean)

    @Synchronized
    fun save(context: Context, attemptId: String, adWatched: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ATTEMPT, attemptId).putBoolean(KEY_WATCHED, adWatched).apply()
    }

    @Synchronized
    fun markWatched(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(KEY_ATTEMPT, null) != null) p.edit().putBoolean(KEY_WATCHED, true).apply()
    }

    @Synchronized
    fun load(context: Context): Pending? {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = p.getString(KEY_ATTEMPT, null) ?: return null
        return Pending(id, p.getBoolean(KEY_WATCHED, false))
    }

    @Synchronized
    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
