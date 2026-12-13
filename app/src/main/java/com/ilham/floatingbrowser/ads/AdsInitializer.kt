package com.ilham.floatingbrowser.ads

import android.content.Context
import com.google.android.gms.ads.MobileAds
import java.util.concurrent.atomic.AtomicBoolean

/** Stage 11C: inisialisasi Google Mobile Ads SDK sekali, di thread latar (disarankan Google agar tidak ANR). */
internal object AdsInitializer {

    private val started = AtomicBoolean(false)

    @Volatile
    var isReady: Boolean = false
        private set

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread {
            try {
                MobileAds.initialize(app) { isReady = true }
            } catch (e: Throwable) {
                started.set(false) // boleh dicoba lagi pada pemanggilan berikutnya
            }
        }.start()
    }
}
