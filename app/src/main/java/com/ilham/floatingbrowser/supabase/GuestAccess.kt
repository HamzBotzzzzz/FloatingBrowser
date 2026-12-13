package com.ilham.floatingbrowser.supabase

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.ilham.floatingbrowser.ads.FreeSessionGuard
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pintu tunggal Stage 11A untuk UI: memulai Guest auth + access-status di thread latar dan
 * memberi tahu listener di main thread. State awal/gagal = TIDAK ada akses.
 */
object GuestAccess {

    sealed class State {
        object Idle : State()
        object Loading : State()
        data class Ready(val status: AccessStatus) : State()
        data class Failed(val kind: FailureKind) : State()
    }

    @Volatile
    var state: State = State.Idle
        private set

    /** Dipanggil di main thread. */
    @Volatile
    var listener: ((State) -> Unit)? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val inFlight = AtomicBoolean(false)
    private val refreshAgain = AtomicBoolean(false)

    /** Mulai hanya bila belum berhasil dan tidak sedang berjalan. */
    fun ensureLoaded(context: Context) {
        if (state is State.Ready) return
        refresh(context)
    }

    /**
     * [force] (Stage 11B): bila permintaan lain sedang berjalan, jadwalkan satu refresh lagi setelah
     * selesai, supaya hasil aktivasi Premium tidak terlewat oleh respons lama.
     */
    fun refresh(context: Context, force: Boolean = false) {
        if (!inFlight.compareAndSet(false, true)) {
            if (force) refreshAgain.set(true)
            return
        }
        val appContext = context.applicationContext
        publish(State.Loading)
        executor.execute {
            val result = try {
                AccessStatusRepository(appContext).fetch()
            } catch (e: Throwable) {
                AccessResult.Failure(FailureKind.INVALID_RESPONSE)
            }
            val next = applyResult(appContext, result)
            inFlight.set(false)
            if (refreshAgain.compareAndSet(true, false)) refresh(appContext)
        }
    }

    /**
     * Stage 11C: satu pintu untuk menerapkan hasil access-status dari server (dipakai refresh() dan alur START).
     * Menyimpan salinan tampilan, menyelaraskan FreeSessionGuard, lalu mem-publish state ke UI.
     * Boleh dipanggil dari thread latar.
     */
    internal fun applyResult(appContext: Context, result: AccessResult): State {
        val next = when (result) {
            is AccessResult.Success -> State.Ready(result.status)
            is AccessResult.Failure -> State.Failed(result.kind)
        }
        // Stage 11B: simpan salinan terenkripsi status terverifikasi (hanya untuk tampilan).
        if (next is State.Ready) {
            try { LicenseCache(appContext).record(next.status) } catch (e: Exception) { /* abaikan */ }
            // Stage 11C: batas sesi gratis di perangkat dihitung dari sisa waktu SERVER (jam monotonik).
            try { FreeSessionGuard.onAccessStatus(appContext, next.status) } catch (e: Exception) { /* abaikan */ }
        }
        publish(next)
        return next
    }

    private fun publish(next: State) {
        state = next
        main.post { listener?.invoke(next) }
    }
}
