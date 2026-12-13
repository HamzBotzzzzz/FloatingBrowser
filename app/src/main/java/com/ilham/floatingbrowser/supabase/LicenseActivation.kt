package com.ilham.floatingbrowser.supabase

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pintu tunggal Stage 11B untuk UI: aktivasi Premium Key di thread latar, hasil dikirim ke
 * listener di main thread. Setelah sukses, access-status di-refresh dari server (sumber kebenaran).
 */
object LicenseActivation {

    sealed class State {
        object Idle : State()
        object Loading : State()
        data class Success(val plan: String, val expiresAt: String?) : State()
        data class Failed(val reason: LicenseFailure) : State()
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

    /** Panggil di main thread. Mengabaikan klik ganda selama permintaan berjalan. */
    fun activate(context: Context, rawKey: String) {
        val key = rawKey.trim()
        if (key.isEmpty()) {
            publish(State.Failed(LicenseFailure.EMPTY_KEY))
            return
        }
        if (!inFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        publish(State.Loading)
        executor.execute {
            val result = try {
                LicenseRepository(appContext).activate(key)
            } catch (e: Throwable) {
                ActivationResult.Failure(LicenseFailure.INVALID_RESPONSE)
            }
            val next = when (result) {
                is ActivationResult.Success -> {
                    // Sinkronkan dengan server: access-status menentukan status akses sebenarnya.
                    GuestAccess.refresh(appContext, force = true)
                    State.Success(result.plan, result.expiresAt)
                }
                is ActivationResult.Failure -> State.Failed(result.reason)
            }
            inFlight.set(false)
            publish(next)
        }
    }

    fun clearMessage() {
        if (state !is State.Loading) state = State.Idle
    }

    private fun publish(next: State) {
        state = next
        main.post { listener?.invoke(next) }
    }
}
