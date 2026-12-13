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

    /** Mulai hanya bila belum berhasil dan tidak sedang berjalan. */
    fun ensureLoaded(context: Context) {
        if (state is State.Ready) return
        refresh(context)
    }

    fun refresh(context: Context) {
        if (!inFlight.compareAndSet(false, true)) return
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
            inFlight.set(false)
            publish(next)
        }
    }

    private fun publish(next: State) {
        state = next
        main.post { listener?.invoke(next) }
    }
}
