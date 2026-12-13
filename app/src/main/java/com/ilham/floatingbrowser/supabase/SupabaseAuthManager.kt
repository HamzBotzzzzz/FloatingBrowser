package com.ilham.floatingbrowser.supabase

import android.content.Context
import org.json.JSONException
import org.json.JSONObject

/**
 * Supabase Anonymous Authentication.
 *
 * - Tidak ada sesi tersimpan  -> Anonymous Sign-In (POST /auth/v1/signup tanpa email/password).
 * - Ada sesi tersimpan        -> dipakai ulang; tidak membuat akun Guest baru.
 * - Access token hampir/sudah kedaluwarsa -> refresh dengan refresh token.
 *
 * Semua fungsi memblokir: panggil HANYA dari thread latar. Akses diserialisasi (synchronized)
 * agar dua pemanggil tidak membuat dua akun Guest. Token tidak pernah dicatat ke Logcat.
 */
internal class SupabaseAuthManager(context: Context) {

    private val storage = SecureSessionStorage(context)

    /** Mengembalikan sesi valid (membuat Guest baru hanya bila belum ada sesi sama sekali). */
    @Synchronized
    fun ensureSession(): StoredSession {
        val stored = storage.load() ?: return signInAnonymously()
        if (!stored.isExpiringSoon(nowSec())) return stored
        return refresh(stored)
    }

    /** Dipakai saat server menolak token (401): paksa refresh sekali. */
    @Synchronized
    fun forceRefresh(rejected: StoredSession): StoredSession {
        // Pemanggil lain mungkin sudah memperbarui sesi; pakai yang baru itu.
        val current = storage.load()
        if (current != null && current.accessToken != rejected.accessToken) return current
        return refresh(current ?: rejected)
    }

    private fun refresh(old: StoredSession): StoredSession {
        val body = JSONObject().put("refresh_token", old.refreshToken)
        val reply = SupabaseHttp.postJson(SupabaseConfig.AUTH_REFRESH_URL, null, body)
        when {
            reply.code in 200..299 -> {
                val fresh = parseSession(reply.body, FailureKind.INVALID_TOKEN)
                storage.save(fresh)
                return fresh
            }
            reply.code == 400 || reply.code == 401 || reply.code == 403 -> {
                // Refresh token ditolak secara pasti (dicabut/kedaluwarsa/user dihapus):
                // sesi lama tak bisa dipulihkan, satu-satunya jalan adalah identitas Guest baru.
                storage.clear()
                return signInAnonymously()
            }
            else -> throw SupabaseException(FailureKind.SERVER_ERROR, reply.code)
        }
    }

    private fun signInAnonymously(): StoredSession {
        // Body kosong pada /signup = anonymous sign-in (tanpa email/phone/password).
        val reply = SupabaseHttp.postJson(SupabaseConfig.AUTH_SIGNUP_URL, null, JSONObject())
        if (reply.code !in 200..299) {
            throw SupabaseException(FailureKind.SIGN_IN_FAILED, reply.code)
        }
        val session = parseSession(reply.body, FailureKind.SIGN_IN_FAILED)
        storage.save(session)
        return session
    }

    private fun parseSession(body: String, onInvalid: FailureKind): StoredSession {
        try {
            val json = JSONObject(body)
            val access = json.getString("access_token")
            val refreshToken = json.getString("refresh_token")
            val userId = json.getJSONObject("user").getString("id")
            val expiresIn = json.optLong("expires_in", 3600L)
            if (access.isBlank() || refreshToken.isBlank() || userId.isBlank()) {
                throw SupabaseException(onInvalid)
            }
            return StoredSession(access, refreshToken, nowSec() + expiresIn, userId)
        } catch (e: JSONException) {
            throw SupabaseException(onInvalid)
        }
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L
}
