package com.ilham.floatingbrowser

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.ilham.floatingbrowser.ads.AdsInitializer
import com.ilham.floatingbrowser.ads.FreeSessionGuard
import com.ilham.floatingbrowser.ads.RewardFlow
import com.ilham.floatingbrowser.supabase.FailureKind
import com.ilham.floatingbrowser.supabase.GuestAccess
import com.ilham.floatingbrowser.supabase.LicenseActivation
import com.ilham.floatingbrowser.supabase.LicenseCache
import com.ilham.floatingbrowser.supabase.LicenseFailure

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var activateButton: Button
    private lateinit var stopButton: Button
    private lateinit var showBubbleButton: Button
    private lateinit var storageText: TextView
    private lateinit var storageButton: Button
    private lateinit var statusPill: View
    private lateinit var statusDot: View
    private lateinit var statusBadge: TextView
    private lateinit var tileBrowser: View
    private lateinit var tilePointer: View
    private lateinit var permSummary: TextView
    private lateinit var guestStatusText: TextView
    private lateinit var premiumInput: EditText
    private lateinit var premiumButton: Button
    private lateinit var premiumMessage: TextView
    private lateinit var rewardStatusText: TextView

    private val handler = Handler(Looper.getMainLooper())

    /** True bila MainActivity ditutup sebelum tampil karena belum ada sesi password. */
    private var blocked = false
    private var awaitingGate = false
    /** START ditahan sampai pengguna mengaktifkan Accessibility Service lalu kembali. */
    private var awaitingAccessibility = false
    /** Stage 11C: hanya melanjutkan START (membuka izin/pengaturan) saat Activity benar-benar tampil. */
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Tanpa sesi valid (proses dimulai ulang Android, atau dibuka langsung): lewat gerbang dulu.
        if (!AuthSession.isValid) {
            blocked = true
            startActivity(Intent(this, PasswordActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.status_text)
        activateButton = findViewById(R.id.btn_activate)
        stopButton = findViewById(R.id.btn_stop)
        showBubbleButton = findViewById(R.id.btn_show_bubble)
        storageText = findViewById(R.id.storage_text)
        storageButton = findViewById(R.id.btn_storage)

        statusPill = findViewById(R.id.status_pill)
        statusDot = findViewById(R.id.status_dot)
        statusBadge = findViewById(R.id.status_badge)
        tileBrowser = findViewById(R.id.tile_browser)
        tilePointer = findViewById(R.id.tile_pointer)
        permSummary = findViewById(R.id.perm_summary)
        guestStatusText = findViewById(R.id.guest_status_text)
        premiumInput = findViewById(R.id.premium_key_input)
        premiumButton = findViewById(R.id.btn_premium_activate)
        premiumMessage = findViewById(R.id.premium_message_text)
        rewardStatusText = findViewById(R.id.reward_status_text)

        // Stage 11C: inisialisasi Google Mobile Ads SDK (thread latar).
        AdsInitializer.init(this)

        showLogoIfAvailable()
        constrainContentWidth()
        showVersion()

        activateButton.setOnClickListener { onActivateClicked() }
        stopButton.setOnClickListener { stopFloatingService() }
        // Stage 10.4: memulihkan bubble yang disembunyikan lewat menu (fungsi sama dengan tombol notifikasi).
        showBubbleButton.setOnClickListener {
            try {
                startService(Intent(this, FloatingService::class.java).setAction(FloatingService.ACTION_SHOW_BUBBLE))
            } catch (e: RuntimeException) {
                Toast.makeText(this, R.string.s7_toast_start_failed, Toast.LENGTH_LONG).show()
            }
        }
        storageButton.setOnClickListener { onStorageClicked() }

        // Stage 11B: aktivasi Premium Key (validasi sepenuhnya di server).
        premiumButton.setOnClickListener { onPremiumActivateClicked() }
        premiumInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onPremiumActivateClicked()
                true
            } else {
                false
            }
        }

        // Quick Access memakai fungsi mode yang sudah ada di FloatingService.
        tileBrowser.setOnClickListener { sendModeAction(FloatingService.ACTION_OPEN_BROWSER) }
        tilePointer.setOnClickListener { sendModeAction(FloatingService.ACTION_OPEN_POINTER) }

        // Appearance dikerjakan di tahap berikutnya; Bubble Studio = Stage 10.1.
        findViewById<View>(R.id.row_bubble_studio).setOnClickListener {
            startActivity(Intent(this, BubbleStudioActivity::class.java))
        }
        findViewById<View>(R.id.row_appearance).setOnClickListener { showSoon() }
        findViewById<View>(R.id.row_permissions).setOnClickListener { onPermissionsClicked() }
    }

    /** Di layar lebar/landscape konten dibatasi ~560dp dan di tengah agar tetap nyaman dibaca. */
    private fun constrainContentWidth() {
        val root = findViewById<LinearLayout>(R.id.content_root)
        val density = resources.displayMetrics.density
        val widthDp = resources.displayMetrics.widthPixels / density
        val minPad = (20 * density).toInt()
        val extra = ((widthDp - 560f) / 2f * density).toInt()
        val side = if (extra > minPad) extra else minPad
        root.setPadding(side, root.paddingTop, side, root.paddingBottom)
    }

    @Suppress("DEPRECATION")
    private fun showVersion() {
        val name = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        findViewById<TextView>(R.id.version_text).text =
            if (name.isNullOrBlank()) "" else getString(R.string.s10_version, name)
    }

    private fun showSoon() {
        Toast.makeText(this, R.string.s10_toast_soon, Toast.LENGTH_SHORT).show()
    }

    /** Hanya bisa bila service berjalan; Activity ditaruh di belakang agar overlay terlihat di atas aplikasi lain. */
    private fun sendModeAction(action: String) {
        if (!FloatingService.isRunning) {
            Toast.makeText(this, R.string.s10_quick_need_service, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startService(Intent(this, FloatingService::class.java).setAction(action))
            moveTaskToBack(true)
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.s7_toast_start_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Izin yang masih kurang ditangani dulu; bila semua lengkap, buka halaman izin aplikasi. */
    private fun onPermissionsClicked() {
        when {
            !Settings.canDrawOverlays(this) -> startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            !StorageAccess.hasAccess(this) -> onStorageClicked()
            else -> try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            } catch (e: RuntimeException) {
                Toast.makeText(this, R.string.toast_settings_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updatePermissionSummary() {
        val overlay = getString(if (Settings.canDrawOverlays(this)) R.string.s10_perm_ok else R.string.s10_perm_no)
        val storage = getString(if (StorageAccess.hasAccess(this)) R.string.s10_perm_ok else R.string.s10_perm_no)
        permSummary.text = getString(R.string.s10_perm_summary, overlay, storage)
    }

    /**
     * Logo asli Ilham dari res/drawable-nodpi (logo.png/jpg atau ilham_logo.png/jpg).
     * Jika tidak ada, ImageView tetap tersembunyi: tidak ada ikon pengganti.
     */
    private fun showLogoIfAvailable() {
        val logoRes = Branding.logoRes(this)
        if (logoRes == 0) return
        val logo = findViewById<ImageView>(R.id.logo_image)
        logo.setImageResource(logoRes)
        logo.visibility = View.VISIBLE
    }

    override fun onStart() {
        super.onStart()
        if (blocked) return
        FloatingService.stateListener = ::updateUi
        // Stage 11A: status Guest.
        GuestAccess.listener = ::renderGuestStatus
        renderGuestStatus(GuestAccess.state)
        // Stage 11B: status aktivasi Premium.
        LicenseActivation.listener = ::renderLicenseState
        renderLicenseState(LicenseActivation.state)
        // Stage 11C: status alur Rewarded Ad.
        RewardFlow.listener = ::renderReward
        renderReward(RewardFlow.state)
    }

    override fun onResume() {
        super.onResume()
        if (blocked) return
        resumed = true
        RewardFlow.attach(this)

        // Sesi hangus selagi aplikasi di background (mis. STOP dari notifikasi): minta password lagi.
        // Pindah aplikasi biasa atau kembali ke sini TIDAK mengubah sesi, jadi tidak meminta apa pun.
        if (!AuthSession.isValid) {
            if (!awaitingGate) {
                awaitingGate = true
                startActivity(
                    Intent(this, PasswordActivity::class.java)
                        .putExtra(PasswordActivity.EXTRA_RETURN, true)
                )
            }
            return
        }
        awaitingGate = false

        // Izin overlay bisa dicabut saat aplikasi di background.
        if (FloatingService.isRunning && !Settings.canDrawOverlays(this)) {
            stopFloatingService()
        }
        updateUi()
        // Status izin diperiksa ulang setiap kembali dari pengaturan.
        updateStorageUi()
        // Stage 11A: Guest sign-in + access-status. Stage 11C: diperiksa ulang SETIAP aplikasi dibuka kembali
        // (sesi gratis bisa sudah berakhir saat aplikasi ditutup; waktu ditentukan server).
        GuestAccess.refresh(this)

        // Kembali dari pengaturan Accessibility: lanjutkan START bila sudah diaktifkan.
        if (awaitingAccessibility) {
            awaitingAccessibility = false
            if (AccessibilityReaderService.isEnabled(this)) {
                continueActivationAfterAccessibility()
            } else {
                Toast.makeText(this, R.string.s11_a11y_required, Toast.LENGTH_LONG).show()
            }
        }

        // Stage 11C: START yang menunggu verifikasi (mis. aplikasi ditinggal saat iklan) dilanjutkan di sini.
        consumeGrantIfReady()
    }

    override fun onPause() {
        if (!blocked) {
            resumed = false
            RewardFlow.detach(this)
        }
        super.onPause()
    }

    override fun onStop() {
        if (!blocked) {
            RewardFlow.listener = null
            RewardFlow.clearError()
            FloatingService.stateListener = null
            GuestAccess.listener = null
            LicenseActivation.listener = null
            LicenseActivation.clearMessage()
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Aplikasi benar-benar ditutup tanpa service aktif: sesi berakhir, buka berikutnya minta password.
        // Bila service masih aktif (hanya bubble), sesi tetap berlaku.
        if (isFinishing && !FloatingService.isRunning) AuthSession.reset()
        super.onDestroy()
    }

    private fun onActivateClicked() {
        if (FloatingService.isRunning) return
        if (!ensurePasswordSession()) return

        // Stage 11C: AKSES DIVALIDASI SERVER DULU (Premium / sesi gratis aktif / Rewarded Ad + SSV).
        // Service tidak dijalankan sebelum RewardFlow melaporkan Granted (lihat consumeGrantIfReady()).
        if (RewardFlow.isBusy) return
        RewardFlow.begin(this)
    }

    /** Setelah STOP/OFF sesi sudah di-reset: aktivasi berikutnya wajib lewat password. */
    private fun ensurePasswordSession(): Boolean {
        if (AuthSession.isValid) return true
        awaitingGate = true
        startActivity(
            Intent(this, PasswordActivity::class.java)
                .putExtra(PasswordActivity.EXTRA_RETURN, true)
        )
        return false
    }

    /** Stage 11C: dipanggil tepat sekali setelah server mengonfirmasi akses (hasil Granted). */
    private fun consumeGrantIfReady() {
        if (blocked || !resumed) return
        if (RewardFlow.state is RewardFlow.State.Granted && RewardFlow.takeGranted()) {
            continueActivation()
        }
    }

    /** Urutan START yang sudah ada sejak Stage 11B (izin overlay -> Accessibility -> notifikasi -> capture). */
    private fun continueActivation() {
        if (FloatingService.isRunning) return
        if (!ensurePasswordSession()) return

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_need_overlay, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        // Hybrid Extraction membutuhkan Accessibility Node sebagai fallback ketika OCR tidak cukup.
        // Pengguna tetap mengaktifkannya sendiri melalui halaman Settings Android.
        if (!AccessibilityReaderService.isEnabled(this)) {
            awaitingAccessibility = true
            Toast.makeText(this, R.string.s11_a11y_open_settings, Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: RuntimeException) {
                awaitingAccessibility = false
                Toast.makeText(this, R.string.s11_a11y_settings_failed, Toast.LENGTH_LONG).show()
            }
            return
        }

        continueActivationAfterAccessibility()
    }

    /** Lanjutkan urutan permission setelah Accessibility sudah aktif. */
    private fun continueActivationAfterAccessibility() {
        if (!AccessibilityReaderService.isEnabled(this)) {
            Toast.makeText(this, R.string.s11_a11y_required, Toast.LENGTH_LONG).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
            return
        }

        requestScreenCapture()
    }

    /** Izin Screen Capture diminta SEKALI di awal aktivasi lewat dialog resmi Android. */
    private fun requestScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.s92_toast_capture_dialog_failed, Toast.LENGTH_LONG).show()
            updateUi()
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) return
        if (resultCode == RESULT_OK && data != null && AuthSession.isValid) {
            startFloatingService(resultCode, data)
        } else {
            // Izin ditolak: Pointer Mode tidak boleh berjalan. Tombol Aktifkan tetap tersedia untuk mencoba lagi.
            Toast.makeText(this, R.string.s92_toast_capture_denied, Toast.LENGTH_LONG).show()
            updateUi()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_STORAGE) {
            updateStorageUi()
            return
        }
        if (requestCode != REQUEST_NOTIFICATIONS) return

        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            // Bubble tetap bisa jalan tanpa notifikasi; hanya aksi "Matikan" di notifikasi yang tidak terlihat.
            Toast.makeText(this, R.string.toast_no_notification, Toast.LENGTH_LONG).show()
        }
        if (AuthSession.isValid) requestScreenCapture()
    }

    /** Hanya dipanggil dari tombol: halaman pengaturan tidak pernah dibuka otomatis. */
    private fun onStorageClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!StorageAccess.openSettings(this)) {
                Toast.makeText(this, R.string.toast_settings_failed, Toast.LENGTH_LONG).show()
            }
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                REQUEST_STORAGE
            )
        }
    }

    /** Stage 11A: hanya menampilkan hasil verifikasi server; gagal = tidak ada akses. */
    private fun renderGuestStatus(state: GuestAccess.State) {
        if (blocked) return
        val base = when (state) {
            is GuestAccess.State.Idle -> ""
            is GuestAccess.State.Loading -> getString(R.string.s11_guest_loading)
            is GuestAccess.State.Ready -> getString(
                R.string.s11_guest_ready,
                state.status.tier,
                getString(if (state.status.accessGranted) R.string.s11_access_on else R.string.s11_access_off),
                getString(if (state.status.sessionActive) R.string.s11_access_on else R.string.s11_access_off)
            )
            is GuestAccess.State.Failed -> getString(
                when (state.kind) {
                    FailureKind.NO_INTERNET -> R.string.s11_guest_err_no_internet
                    FailureKind.TIMEOUT -> R.string.s11_guest_err_timeout
                    FailureKind.SIGN_IN_FAILED -> R.string.s11_guest_err_signin
                    FailureKind.INVALID_TOKEN -> R.string.s11_guest_err_token
                    FailureKind.SERVER_ERROR -> R.string.s11_guest_err_server
                    FailureKind.INVALID_RESPONSE -> R.string.s11_guest_err_response
                }
            )
        }
        guestStatusText.text = base + premiumExtraLine(state)
    }

    /** Stage 11B: baris tambahan dari data server; salinan lokal hanya informasi, bukan izin akses. */
    private fun premiumExtraLine(state: GuestAccess.State): String {
        return when (state) {
            is GuestAccess.State.Ready ->
                if (state.status.tier == "premium" && state.status.accessGranted) {
                    "\n" + getString(
                        R.string.s11b_status_premium,
                        planLabel(state.status.plan),
                        expiryLabel(state.status.expiresAt)
                    )
                } else ""
            is GuestAccess.State.Failed -> {
                val cached = try { LicenseCache(this).load() } catch (e: Exception) { null }
                if (cached != null) "\n" + getString(R.string.s11b_cached_premium, planLabel(cached.plan)) else ""
            }
            else -> ""
        }
    }

    private fun planLabel(plan: String?): String = when (plan) {
        "30_days" -> getString(R.string.s11b_plan_30_days)
        "90_days" -> getString(R.string.s11b_plan_90_days)
        "365_days" -> getString(R.string.s11b_plan_365_days)
        "lifetime" -> getString(R.string.s11b_plan_lifetime)
        null, "" -> "-"
        else -> plan.orEmpty()
    }

    private fun expiryLabel(expiresAt: String?): String =
        if (expiresAt.isNullOrBlank()) getString(R.string.s11b_no_expiry)
        else getString(R.string.s11b_until, expiresAt.take(10))

    private fun onPremiumActivateClicked() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(premiumInput.windowToken, 0)
        LicenseActivation.activate(this, premiumInput.text.toString())
    }

    private fun renderLicenseState(state: LicenseActivation.State) {
        if (blocked) return
        val loading = state is LicenseActivation.State.Loading
        premiumButton.isEnabled = !loading
        premiumInput.isEnabled = !loading
        premiumButton.setText(if (loading) R.string.s11b_activating else R.string.s11b_activate)

        val muted = getColor(R.color.s10_muted)
        val normal = getColor(R.color.s10_text)
        val error = getColor(R.color.s7_error)
        when (state) {
            is LicenseActivation.State.Idle -> premiumMessage.visibility = View.GONE
            is LicenseActivation.State.Loading -> showPremiumMessage(getString(R.string.s11b_activating), muted)
            is LicenseActivation.State.Success -> {
                premiumInput.setText("")
                showPremiumMessage(
                    getString(R.string.s11b_ok, planLabel(state.plan), expiryLabel(state.expiresAt)),
                    normal
                )
            }
            is LicenseActivation.State.Failed -> showPremiumMessage(getString(failureText(state.reason)), error)
        }
    }

    private fun showPremiumMessage(text: String, color: Int) {
        premiumMessage.text = text
        premiumMessage.setTextColor(color)
        premiumMessage.visibility = View.VISIBLE
    }

    private fun failureText(reason: LicenseFailure): Int = when (reason) {
        LicenseFailure.EMPTY_KEY -> R.string.s11b_err_empty
        LicenseFailure.INVALID_FORMAT -> R.string.s11b_err_format
        LicenseFailure.INVALID_KEY -> R.string.s11b_err_invalid
        LicenseFailure.KEY_REVOKED -> R.string.s11b_err_revoked
        LicenseFailure.KEY_EXPIRED -> R.string.s11b_err_expired
        LicenseFailure.DEVICE_LIMIT -> R.string.s11b_err_device_limit
        LicenseFailure.ALREADY_PREMIUM -> R.string.s11b_err_already_premium
        LicenseFailure.RATE_LIMITED -> R.string.s11b_err_rate_limited
        LicenseFailure.UNAUTHORIZED -> R.string.s11b_err_unauthorized
        LicenseFailure.NO_INTERNET -> R.string.s11b_err_no_internet
        LicenseFailure.TIMEOUT -> R.string.s11b_err_timeout
        LicenseFailure.SERVER_ERROR -> R.string.s11b_err_server
        LicenseFailure.INVALID_RESPONSE -> R.string.s11b_err_response
    }

    /** Stage 11C: menampilkan status alur Rewarded Ad (UI final = Stage 11D). */
    private fun renderReward(state: RewardFlow.State) {
        if (blocked) return
        val muted = getColor(R.color.s10_muted)
        val error = getColor(R.color.s7_error)
        val (text, color) = when (state) {
            is RewardFlow.State.Idle -> null to muted
            is RewardFlow.State.CheckingAccess -> getString(R.string.s11c_checking_access) to muted
            is RewardFlow.State.CreatingAttempt -> getString(R.string.s11c_creating_attempt) to muted
            is RewardFlow.State.LoadingAd -> getString(R.string.s11c_loading_ad) to muted
            is RewardFlow.State.ShowingAd -> getString(R.string.s11c_showing_ad) to muted
            is RewardFlow.State.Verifying ->
                getString(if (state.offline) R.string.s11c_verifying_offline else R.string.s11c_verifying) to muted
            is RewardFlow.State.Granted -> getString(R.string.s11c_granted) to muted
            is RewardFlow.State.Error -> getString(rewardErrorText(state.kind)) to error
        }
        if (text == null) {
            rewardStatusText.visibility = View.GONE
        } else {
            rewardStatusText.text = text
            rewardStatusText.setTextColor(color)
            rewardStatusText.visibility = View.VISIBLE
        }
        updateUi()
        consumeGrantIfReady()
    }

    private fun rewardErrorText(kind: RewardFlow.ErrorKind): Int = when (kind) {
        RewardFlow.ErrorKind.NO_INTERNET -> R.string.s11c_err_no_internet
        RewardFlow.ErrorKind.TIMEOUT -> R.string.s11c_err_timeout
        RewardFlow.ErrorKind.SERVER -> R.string.s11c_err_server
        RewardFlow.ErrorKind.RATE_LIMITED -> R.string.s11c_err_rate_limited
        RewardFlow.ErrorKind.UNAUTHORIZED -> R.string.s11c_err_unauthorized
        RewardFlow.ErrorKind.AD_NO_FILL -> R.string.s11c_err_ad_no_fill
        RewardFlow.ErrorKind.AD_NETWORK -> R.string.s11c_err_ad_network
        RewardFlow.ErrorKind.AD_LOAD_FAILED -> R.string.s11c_err_ad_load_failed
        RewardFlow.ErrorKind.AD_SHOW_FAILED -> R.string.s11c_err_ad_show_failed
        RewardFlow.ErrorKind.AD_CLOSED_EARLY -> R.string.s11c_err_ad_closed_early
        RewardFlow.ErrorKind.NOT_FOREGROUND -> R.string.s11c_err_not_foreground
        RewardFlow.ErrorKind.VERIFY_PENDING -> R.string.s11c_err_verify_pending
        RewardFlow.ErrorKind.VERIFY_EXPIRED -> R.string.s11c_err_verify_expired
        RewardFlow.ErrorKind.VERIFY_FAILED -> R.string.s11c_err_verify_failed
        RewardFlow.ErrorKind.NOT_GRANTED -> R.string.s11c_err_not_granted
    }

    private fun updateStorageUi() {
        val granted = StorageAccess.hasAccess(this)
        storageText.setText(if (granted) R.string.storage_granted else R.string.storage_needed)
        storageButton.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun startFloatingService(resultCode: Int, data: Intent) {
        if (FloatingService.isRunning) return
        // Stage 11C: jangan menjalankan service tanpa konfirmasi akses server yang masih segar,
        // dan tidak bila sesi gratis sudah habis selama rantai izin berlangsung (jam monotonik).
        if (!RewardFlow.hasFreshGrant() || FreeSessionGuard.hasExpired()) {
            Toast.makeText(this, R.string.s11c_toast_not_verified, Toast.LENGTH_LONG).show()
            updateUi()
            return
        }
        // Cegah tekan berulang selama service sedang dimulai; updateUi() mengaktifkan kembali.
        activateButton.isEnabled = false
        try {
            startForegroundService(
                Intent(this, FloatingService::class.java)
                    .putExtra(FloatingService.EXTRA_PROJECTION_CODE, resultCode)
                    .putExtra(FloatingService.EXTRA_PROJECTION_DATA, data)
            )
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.s7_toast_start_failed, Toast.LENGTH_LONG).show()
            updateUi()
            return
        }
        // Service yang tidak sempat berjalan (mis. izin hilang) diberi umpan balik, bukan diam saja.
        handler.postDelayed({
            if (!FloatingService.isRunning) {
                Toast.makeText(this, R.string.s7_toast_start_failed, Toast.LENGTH_LONG).show()
            }
            updateUi()
        }, START_CHECK_MS)
    }

    private fun stopFloatingService() {
        stopService(Intent(this, FloatingService::class.java))
        // FloatingService.onDestroy() juga mereset; dilakukan di sini agar tidak ada celah waktu.
        AuthSession.reset()
        Toast.makeText(this, R.string.s7_toast_stopped, Toast.LENGTH_SHORT).show()
        updateUi()
    }

    private fun updateUi() {
        if (blocked) return
        val running = FloatingService.isRunning
        statusText.setText(if (running) R.string.status_active else R.string.status_inactive)
        statusBadge.setText(if (running) R.string.s10_on else R.string.s10_off)
        statusBadge.setTextColor(getColor(if (running) R.color.s10_on_light else R.color.s10_muted))
        statusPill.setBackgroundResource(if (running) R.drawable.bg_s10_pill_on else R.drawable.bg_s10_pill_off)
        statusDot.setBackgroundResource(if (running) R.drawable.bg_s10_dot_on else R.drawable.bg_s10_dot_off)
        // Stage 11C: START dikunci selama alur iklan/verifikasi berjalan (mencegah klik ganda).
        activateButton.isEnabled = !running && !RewardFlow.isBusy
        activateButton.visibility = if (running) View.GONE else View.VISIBLE
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        showBubbleButton.visibility = if (running && FloatingService.bubbleHidden) View.VISIBLE else View.GONE
        tileBrowser.isEnabled = running
        tilePointer.isEnabled = running
        tileBrowser.alpha = if (running) 1f else 0.5f
        tilePointer.alpha = if (running) 1f else 0.5f
        updatePermissionSummary()
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1001
        const val REQUEST_STORAGE = 1002
        const val REQUEST_PROJECTION = 1003
        const val START_CHECK_MS = 1500L
    }
}
