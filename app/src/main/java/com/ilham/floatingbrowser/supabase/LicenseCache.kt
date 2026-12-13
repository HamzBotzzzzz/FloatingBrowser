package com.ilham.floatingbrowser.supabase

import android.content.Context
import org.json.JSONObject

/**
 * Salinan terenkripsi dari status Premium terakhir yang DIVERIFIKASI server.
 *
 * HANYA untuk tampilan informasi (mis. saat offline). BUKAN sumber kebenaran:
 * tidak pernah dipakai untuk memberi akses. Akses hanya dari respons server (GuestAccess.State.Ready).
 */
internal class LicenseCache(context: Context) {

    data class Entry(val plan: String, val expiresAt: String?, val verifiedAtMs: Long)

    private val store = SecureBlobStore(context, "floating_browser_license_cache", "floating_browser_license_cache_key")

    fun load(): Entry? {
        val text = store.read() ?: return null
        return try {
            val json = JSONObject(text)
            Entry(
                plan = json.getString("p"),
                expiresAt = if (json.isNull("e")) null else json.getString("e"),
                verifiedAtMs = json.getLong("t")
            )
        } catch (e: Exception) {
            store.clear()
            null
        }
    }

    /** Dipanggil setelah respons server yang valid: Premium disimpan, selain itu dihapus. */
    fun record(status: AccessStatus) {
        if (status.tier == "premium" && status.accessGranted) {
            val json = JSONObject()
                .put("p", status.plan ?: "")
                .put("e", status.expiresAt ?: JSONObject.NULL)
                .put("t", System.currentTimeMillis())
            store.write(json.toString())
        } else {
            store.clear()
        }
    }
}
