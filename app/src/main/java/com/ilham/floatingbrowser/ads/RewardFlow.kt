package com.ilham.floatingbrowser.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.OnUserEarnedRewardListener
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.gms.ads.rewarded.ServerSideVerificationOptions
import com.ilham.floatingbrowser.BuildConfig
import com.ilham.floatingbrowser.supabase.AccessResult
import com.ilham.floatingbrowser.supabase.AccessStatusRepository
import com.ilham.floatingbrowser.supabase.AttemptResult
import com.ilham.floatingbrowser.supabase.FailureKind
import com.ilham.floatingbrowser.supabase.GuestAccess
import com.ilham.floatingbrowser.supabase.RewardFailure
import com.ilham.floatingbrowser.supabase.RewardRepository
import com.ilham.floatingbrowser.supabase.RewardStatus
import com.ilham.floatingbrowser.supabase.RewardStatusResult
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Stage 11C: orkestrasi tombol START.
 *
 *   access-status -> (Premium/sesi aktif? lanjut) -> reward-create-attempt -> load + show Rewarded Ad
 *   -> VERIFYING REWARD (poll reward-status) -> access-status -> Granted -> START dilanjutkan.
 *
 * Prinsip: callback reward di perangkat BUKAN bukti akses. State Granted hanya dihasilkan setelah
 * access-status dari SERVER melaporkan access_granted = true. Semua kegagalan = tidak ada akses.
 * API publik dipanggil dari main thread; langkah jaringan berjalan di executor latar.
 */
object RewardFlow {

    sealed class State {
        object Idle : State()
        object CheckingAccess : State()
        object CreatingAttempt : State()
        object LoadingAd : State()
        object ShowingAd : State()
        data class Verifying(val offline: Boolean = false) : State()
        object Granted : State()
        data class Error(val kind: ErrorKind) : State()
    }

    enum class ErrorKind {
        NO_INTERNET, TIMEOUT, SERVER, RATE_LIMITED, UNAUTHORIZED,
        AD_NO_FILL, AD_NETWORK, AD_LOAD_FAILED, AD_SHOW_FAILED, AD_CLOSED_EARLY, NOT_FOREGROUND,
        VERIFY_PENDING, VERIFY_EXPIRED, VERIFY_FAILED, NOT_GRANTED
    }

    @Volatile
    var state: State = State.Idle
        private set

    /** Dipanggil di main thread. */
    @Volatile
    var listener: ((State) -> Unit)? = null

    val isBusy: Boolean
        get() = when (state) {
            is State.CheckingAccess, is State.CreatingAttempt, is State.LoadingAd,
            is State.ShowingAd, is State.Verifying -> true
            else -> false
        }

    private const val AD_LOAD_TIMEOUT_MS = 30_000L
    private const val VERIFY_TIMEOUT_MS = 90_000L
    private const val POLL_FAST_MS = 2_000L
    private const val POLL_SLOW_MS = 4_000L
    private const val POLL_SLOW_AFTER_MS = 30_000L
    /** Batas umur konfirmasi akses untuk rantai izin START (jam monotonik). */
    private const val GRANT_FRESH_MS = 10 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var runId = 0
    @Volatile private var foreground: WeakReference<Activity>? = null
    @Volatile private var grantedAt = 0L
    private var loadedAd: RewardedAd? = null

    // ---- Dipasang MainActivity (onResume/onPause) agar iklan hanya ditampilkan di Activity yang sedang tampil. ----
    fun attach(activity: Activity) { foreground = WeakReference(activity) }
    fun detach(activity: Activity) { if (foreground?.get() === activity) foreground = null }

    /** True bila server baru saja mengonfirmasi akses (Premium atau sesi gratis) dalam rantai START ini. */
    fun hasFreshGrant(): Boolean {
        val t = grantedAt
        return t != 0L && SystemClock.elapsedRealtime() - t <= GRANT_FRESH_MS
    }

    /** Mengonsumsi hasil Granted tepat satu kali (mencegah START ganda). */
    fun takeGranted(): Boolean {
        return synchronized(this) {
            if (state !is State.Granted) {
                false
            } else {
                setState(State.Idle)
                true
            }
        }
    }

    /** Menghapus pesan kegagalan lama (state Error saja; alur yang berjalan tidak disentuh). */
    fun clearError() {
        synchronized(this) { if (state is State.Error) setState(State.Idle) }
    }

    /** Memulai alur dari tombol START. Diabaikan bila alur sedang berjalan. */
    fun begin(activity: Activity) {
        synchronized(this) {
            if (isBusy) return
            attach(activity)
            grantedAt = 0L
            runId += 1
            setState(State.CheckingAccess)
        }
        val id = runId
        val app = activity.applicationContext
        executor.execute { runChecks(id, app) }
    }

    // -----------------------------------------------------------------------------------------
    // Langkah 1-2: access-status, lalu (bila perlu) lanjutkan reward yang tertunda / buat attempt baru.
    // -----------------------------------------------------------------------------------------
    private fun runChecks(id: Int, app: Context) {
        val access = fetchAccess(app)
        if (stale(id)) return
        when (access) {
            is AccessResult.Failure -> return fail(id, errorFor(access.kind))
            is AccessResult.Success -> {
                if (access.status.accessGranted) {
                    PendingRewardStore.clear(app)
                    return grant(id)
                }
            }
        }

        // Iklan sudah ditonton tetapi SSV belum terkonfirmasi: periksa reward-status, JANGAN tampilkan iklan lagi.
        val pending = PendingRewardStore.load(app)
        if (pending != null && pending.adWatched) {
            when (val r = RewardRepository(app).status(pending.attemptId)) {
                is RewardStatusResult.Failure -> return fail(id, errorFor(r.reason))
                is RewardStatusResult.NotFound -> PendingRewardStore.clear(app)
                is RewardStatusResult.Ok -> when (r.status) {
                    RewardStatus.VERIFIED -> return afterVerified(id, app)
                    RewardStatus.PENDING -> {
                        setStateIf(id, State.Verifying())
                        return pollVerification(id, app, pending.attemptId)
                    }
                    RewardStatus.EXPIRED, RewardStatus.FAILED -> PendingRewardStore.clear(app)
                }
            }
            if (stale(id)) return
        }

        createAttemptAndShow(id, app)
    }

    private fun createAttemptAndShow(id: Int, app: Context) {
        setStateIf(id, State.CreatingAttempt)
        when (val a = RewardRepository(app).createAttempt()) {
            is AttemptResult.Failure -> fail(id, errorFor(a.reason))
            // Server: sudah Premium/punya sesi (mis. berubah sejak pemeriksaan tadi). Konfirmasi ulang ke server.
            is AttemptResult.SessionActive, is AttemptResult.PremiumActive -> confirmAccess(id, app)
            is AttemptResult.Created -> {
                PendingRewardStore.save(app, a.attemptId, adWatched = false)
                main.post { loadAd(id, app, a) }
            }
        }
    }

    private fun confirmAccess(id: Int, app: Context) {
        when (val access = fetchAccess(app)) {
            is AccessResult.Failure -> fail(id, errorFor(access.kind))
            is AccessResult.Success ->
                if (access.status.accessGranted) { PendingRewardStore.clear(app); grant(id) }
                else fail(id, ErrorKind.NOT_GRANTED)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Langkah 3: Rewarded Ad (main thread)
    // -----------------------------------------------------------------------------------------
    private fun loadAd(id: Int, app: Context, attempt: AttemptResult.Created) {
        if (stale(id)) return
        if (currentActivity() == null) return fail(id, ErrorKind.NOT_FOREGROUND)
        AdsInitializer.init(app)
        setStateIf(id, State.LoadingAd)

        val watchdog = Runnable {
            if (!stale(id) && state is State.LoadingAd) fail(id, ErrorKind.AD_LOAD_FAILED)
        }
        main.postDelayed(watchdog, AD_LOAD_TIMEOUT_MS)

        try {
            RewardedAd.load(
                app,
                BuildConfig.ADMOB_REWARDED_UNIT_ID, // debug = ID uji Google
                AdRequest.Builder().build(),
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        main.removeCallbacks(watchdog)
                        // Hasil terlambat (sudah timeout / alur diganti): buang iklan.
                        if (stale(id) || state !is State.LoadingAd) return
                        showAd(id, app, attempt, ad)
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        main.removeCallbacks(watchdog)
                        if (stale(id) || state !is State.LoadingAd) return
                        fail(
                            id,
                            when (error.code) {
                                AdRequest.ERROR_CODE_NETWORK_ERROR -> ErrorKind.AD_NETWORK
                                AdRequest.ERROR_CODE_NO_FILL -> ErrorKind.AD_NO_FILL
                                else -> ErrorKind.AD_LOAD_FAILED
                            }
                        )
                    }
                }
            )
        } catch (e: Throwable) {
            main.removeCallbacks(watchdog)
            fail(id, ErrorKind.AD_LOAD_FAILED)
        }
    }

    private fun showAd(id: Int, app: Context, attempt: AttemptResult.Created, ad: RewardedAd) {
        val activity = currentActivity()
        if (activity == null) return fail(id, ErrorKind.NOT_FOREGROUND)

        loadedAd = ad
        var earned = false
        // custom_data = pengenal attempt buatan server; user_id hanya pemeriksaan silang di server.
        ad.setServerSideVerificationOptions(
            ServerSideVerificationOptions.Builder()
                .setUserId(attempt.guestId)
                .setCustomData(attempt.customData)
                .build()
        )
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() { /* state ShowingAd sudah di-set */ }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                loadedAd = null
                if (!stale(id)) fail(id, ErrorKind.AD_SHOW_FAILED)
            }

            override fun onAdDismissedFullScreenContent() {
                loadedAd = null
                // Ditutup sebelum reward diberikan: attempt dibiarkan (dipakai ulang server), pengguna bisa mencoba lagi.
                if (!earned && !stale(id) && state is State.ShowingAd) fail(id, ErrorKind.AD_CLOSED_EARLY)
            }
        }
        setStateIf(id, State.ShowingAd)
        try {
            ad.show(activity, OnUserEarnedRewardListener {
                // Hanya memulai VERIFIKASI. Callback ini BUKAN bukti akses.
                if (earned || stale(id)) return@OnUserEarnedRewardListener
                earned = true
                PendingRewardStore.markWatched(app)
                setStateIf(id, State.Verifying())
                executor.execute { pollVerification(id, app, attempt.attemptId) }
            })
        } catch (e: Throwable) {
            loadedAd = null
            fail(id, ErrorKind.AD_SHOW_FAILED)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Langkah 4: VERIFYING REWARD — poll reward-status sampai SSV dikonfirmasi server
    // -----------------------------------------------------------------------------------------
    private fun pollVerification(id: Int, app: Context, attemptId: String) {
        val repo = RewardRepository(app)
        val start = SystemClock.elapsedRealtime()
        var offline = false
        while (true) {
            if (stale(id)) return
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= VERIFY_TIMEOUT_MS) break

            var extraWait = 0L
            when (val r = repo.status(attemptId)) {
                is RewardStatusResult.Ok -> {
                    if (offline) { offline = false; setStateIf(id, State.Verifying(false)) }
                    when (r.status) {
                        RewardStatus.VERIFIED -> return afterVerified(id, app)
                        RewardStatus.PENDING -> Unit
                        RewardStatus.EXPIRED -> { PendingRewardStore.clear(app); return fail(id, ErrorKind.VERIFY_EXPIRED) }
                        RewardStatus.FAILED -> { PendingRewardStore.clear(app); return fail(id, ErrorKind.VERIFY_FAILED) }
                    }
                }
                is RewardStatusResult.NotFound -> { PendingRewardStore.clear(app); return fail(id, ErrorKind.VERIFY_FAILED) }
                is RewardStatusResult.Failure -> {
                    // Internet terputus / server sibuk: TETAP mencoba sampai batas waktu; jangan minta iklan ulang.
                    val nowOffline = r.reason == RewardFailure.NO_INTERNET || r.reason == RewardFailure.TIMEOUT
                    if (nowOffline != offline) { offline = nowOffline; setStateIf(id, State.Verifying(offline)) }
                    if (r.reason == RewardFailure.RATE_LIMITED) extraWait = POLL_SLOW_MS
                }
            }
            try {
                Thread.sleep((if (elapsed < POLL_SLOW_AFTER_MS) POLL_FAST_MS else POLL_SLOW_MS) + extraWait)
            } catch (e: InterruptedException) {
                return
            }
        }
        // Waktu habis: reward tetap tersimpan sebagai tertunda; START berikutnya memeriksa lagi tanpa iklan baru.
        fail(id, ErrorKind.VERIFY_PENDING)
    }

    /** SSV terkonfirmasi: akses SESUNGGUHNYA tetap ditentukan access-status server. */
    private fun afterVerified(id: Int, app: Context) {
        when (val access = fetchAccess(app)) {
            is AccessResult.Failure -> fail(id, errorFor(access.kind)) // pending tetap tersimpan
            is AccessResult.Success -> {
                PendingRewardStore.clear(app)
                if (access.status.accessGranted) grant(id) else fail(id, ErrorKind.NOT_GRANTED)
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Util
    // -----------------------------------------------------------------------------------------
    private fun fetchAccess(app: Context): AccessResult {
        val result = try {
            AccessStatusRepository(app).fetch()
        } catch (e: Throwable) {
            AccessResult.Failure(FailureKind.INVALID_RESPONSE)
        }
        GuestAccess.applyResult(app, result) // UI status + FreeSessionGuard + salinan tampilan
        return result
    }

    private fun grant(id: Int) {
        synchronized(this) {
            if (stale(id)) return
            grantedAt = SystemClock.elapsedRealtime()
            setState(State.Granted)
        }
    }

    private fun fail(id: Int, kind: ErrorKind) {
        synchronized(this) {
            if (stale(id)) return
            setState(State.Error(kind))
        }
    }

    private fun stale(id: Int): Boolean = id != runId

    private fun setStateIf(id: Int, next: State) {
        synchronized(this) { if (!stale(id)) setState(next) }
    }

    private fun setState(next: State) {
        state = next
        main.post { listener?.invoke(next) }
    }

    private fun currentActivity(): Activity? {
        val a = foreground?.get() ?: return null
        return if (a.isFinishing || a.isDestroyed) null else a
    }

    private fun errorFor(kind: FailureKind): ErrorKind = when (kind) {
        FailureKind.NO_INTERNET -> ErrorKind.NO_INTERNET
        FailureKind.TIMEOUT -> ErrorKind.TIMEOUT
        FailureKind.SIGN_IN_FAILED, FailureKind.INVALID_TOKEN -> ErrorKind.UNAUTHORIZED
        FailureKind.SERVER_ERROR, FailureKind.INVALID_RESPONSE -> ErrorKind.SERVER
    }

    private fun errorFor(reason: RewardFailure): ErrorKind = when (reason) {
        RewardFailure.NO_INTERNET -> ErrorKind.NO_INTERNET
        RewardFailure.TIMEOUT -> ErrorKind.TIMEOUT
        RewardFailure.RATE_LIMITED -> ErrorKind.RATE_LIMITED
        RewardFailure.UNAUTHORIZED -> ErrorKind.UNAUTHORIZED
        RewardFailure.SERVER_ERROR, RewardFailure.INVALID_RESPONSE -> ErrorKind.SERVER
    }
}
