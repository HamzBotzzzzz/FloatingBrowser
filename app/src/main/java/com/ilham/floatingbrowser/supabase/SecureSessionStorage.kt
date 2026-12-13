package com.ilham.floatingbrowser.supabase

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Menyimpan sesi Guest agar bertahan setelah aplikasi ditutup.
 * Isi sesi dienkripsi AES-GCM dengan kunci di Android Keystore (kunci tidak bisa diekspor),
 * lalu disimpan di SharedPreferences privat. Bila Keystore gagal, sesi TIDAK ditulis ke disk
 * (hanya hidup di memori proses) dan token tidak pernah disimpan sebagai teks biasa.
 */
internal class SecureSessionStorage(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var memoryCopy: StoredSession? = null

    @Synchronized
    fun load(): StoredSession? {
        memoryCopy?.let { return it }
        val blob = prefs.getString(KEY_BLOB, null) ?: return null
        return try {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) throw IllegalStateException()
            val iv = raw.copyOfRange(0, IV_BYTES)
            val cipherText = raw.copyOfRange(IV_BYTES, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            val json = JSONObject(String(cipher.doFinal(cipherText), Charsets.UTF_8))
            StoredSession(
                accessToken = json.getString("a"),
                refreshToken = json.getString("r"),
                expiresAtSec = json.getLong("e"),
                userId = json.getString("u")
            ).also { memoryCopy = it }
        } catch (e: Exception) {
            // Data rusak / kunci Keystore hilang: anggap tidak ada sesi tersimpan.
            prefs.edit().remove(KEY_BLOB).apply()
            null
        }
    }

    @Synchronized
    fun save(session: StoredSession) {
        memoryCopy = session
        try {
            val json = JSONObject()
                .put("a", session.accessToken)
                .put("r", session.refreshToken)
                .put("e", session.expiresAtSec)
                .put("u", session.userId)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val enc = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(iv + enc, Base64.NO_WRAP)
            prefs.edit().putString(KEY_BLOB, blob).apply()
        } catch (e: Exception) {
            // Keystore tidak tersedia: jangan jatuh ke penyimpanan teks biasa.
            prefs.edit().remove(KEY_BLOB).apply()
        }
    }

    @Synchronized
    fun clear() {
        memoryCopy = null
        prefs.edit().remove(KEY_BLOB).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "floating_browser_supabase_session"
        const val KEY_BLOB = "session_blob"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "floating_browser_supabase_session_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
