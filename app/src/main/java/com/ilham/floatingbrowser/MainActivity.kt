package com.ilham.floatingbrowser

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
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
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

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

    private val handler = Handler(Looper.getMainLooper())

    /** True bila MainActivity ditutup sebelum tampil karena belum ada sesi password. */
    private var blocked = false
    private var awaitingGate = false
    private var a11yDialog: AlertDialog? = null
    private var awaitingA11ySettings = false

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
    }

    override fun onResume() {
        super.onResume()
        if (blocked) return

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

        // Stage 11.1: kembali dari pengaturan Accessibility -> status diperiksa ulang.
        if (awaitingA11ySettings) {
            awaitingA11ySettings = false
            if (!isA11yServiceEnabled()) {
                Toast.makeText(this, R.string.s11_a11y_required, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStop() {
        if (!blocked) FloatingService.stateListener = null
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        a11yDialog?.dismiss()
        a11yDialog = null
        // Aplikasi benar-benar ditutup tanpa service aktif: sesi berakhir, buka berikutnya minta password.
        // Bila service masih aktif (hanya bubble), sesi tetap berlaku.
        if (isFinishing && !FloatingService.isRunning) AuthSession.reset()
        super.onDestroy()
    }

    private fun onActivateClicked() {
        if (FloatingService.isRunning) return

        // Setelah STOP/OFF sesi sudah di-reset: aktivasi berikutnya wajib lewat password.
        if (!AuthSession.isValid) {
            awaitingGate = true
            startActivity(
                Intent(this, PasswordActivity::class.java)
                    .putExtra(PasswordActivity.EXTRA_RETURN, true)
            )
            return
        }

        // Stage 11.1: dialog Accessibility sekali (kecuali sudah aktif atau pernah memilih NANTI).
        if (!isA11yServiceEnabled() && !getSharedPreferences(A11Y_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_A11Y_PROMPT_DISMISSED, false)
        ) {
            showAccessibilityDialog()
            return
        }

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

    /** Status nyata dari pengaturan sistem, tidak bergantung pada kelas service. */
    private fun isA11yServiceEnabled(): Boolean {
        if (Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) != 1
        ) return false

        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val me = ComponentName(this, AccessibilityReaderService::class.java)
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == me
        }
    }

    private fun showAccessibilityDialog() {
        if (a11yDialog?.isShowing == true) return
        a11yDialog = AlertDialog.Builder(this)
            .setTitle(R.string.s11_a11y_dialog_title)
            .setMessage(R.string.s11_a11y_open_settings)
            .setPositiveButton(R.string.s11_a11y_btn_open) { _, _ ->
                try {
                    awaitingA11ySettings = true
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: RuntimeException) {
                    awaitingA11ySettings = false
                    Toast.makeText(this, R.string.s11_a11y_settings_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.s11_a11y_btn_later) { _, _ ->
                getSharedPreferences(A11Y_PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_A11Y_PROMPT_DISMISSED, true).apply()
                onActivateClicked()
            }
            .create()
        a11yDialog?.show()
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

    private fun updateStorageUi() {
        val granted = StorageAccess.hasAccess(this)
        storageText.setText(if (granted) R.string.storage_granted else R.string.storage_needed)
        storageButton.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun startFloatingService(resultCode: Int, data: Intent) {
        if (FloatingService.isRunning) return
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
        activateButton.isEnabled = !running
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
        const val A11Y_PREFS = "floating_browser_prefs"
        const val KEY_A11Y_PROMPT_DISMISSED = "a11y_prompt_dismissed"
    }
}
