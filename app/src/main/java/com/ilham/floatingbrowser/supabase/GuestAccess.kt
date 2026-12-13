package com.ilham.floatingbrowser.supabase

import android.content.Context
import android.os.Handler
import android.os.Looper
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
            val next = when (result) {
                is AccessResult.Success -> State.Ready(result.status)
                is AccessResult.Failure -> State.Failed(result.kind)
            }
            // Stage 11B: simpan salinan terenkripsi status terverifikasi (hanya untuk tampilan).
            if (next is State.Ready) {
                try { LicenseCache(appContext).record(next.status) } catch (e: Exception) { /* abaikan */ }
            }
            inFlight.set(false)
            publish(next)
            if (refreshAgain.compareAndSet(true, false)) refresh(appContext)
        }
    }

    private fun publish(next: State) {
        state = next
        main.post { listener?.invoke(next) }
    }
}
