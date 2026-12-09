package com.ilham.floatingbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/**
 * Jendela File Manager melayang (jendela kedua, terpisah dari BrowserWindow).
 * Seperti BrowserWindow, view ini tidak menambah/menghapus dirinya dari WindowManager;
 * itu tugas FloatingService.
 *
 * Selalu dibuka di root shared storage (/storage/emulated/0) dan menelusuri folder lewat File API
 * (butuh izin "Akses semua file", lihat [StorageAccess]). Pembacaan folder dilakukan di thread latar.
 *
 * Memilih satu file memanggil [onPick] dengan File yang sudah diperiksa bisa dibaca.
 * Tombol Close memanggil [onCancel]. Window ini tidak pernah menyelesaikan callback upload sendiri.
 */
@SuppressLint("ClickableViewAccessibility")
class FileManagerWindow(
    context: Context,
    private val windowManager: WindowManager,
    val params: WindowManager.LayoutParams,
    private var request: UploadBridge.Request,
    private val onPick: (File) -> Unit,
    private val onCancel: () -> Unit,
    private val onOpenSettings: () -> Unit
) : FrameLayout(context) {

    private enum class Status { OK, NO_PERMISSION, RESTRICTED, UNREADABLE }

    private class Listing(val status: Status, val entries: List<FileEntry>)

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val adapter = FileManagerAdapter(context)
    private val appContext: Context = context.applicationContext ?: context

    private val header: View
    private val upButton: ImageButton
    private val pathText: TextView
    private val list: ListView
    private val messageBox: View
    private val messageText: TextView
    private val messageAction: Button
    private val resizeHandle: View

    private val root: File = StorageAccess.root()
    private var currentDir: File = root
    private var rawEntries: List<FileEntry> = emptyList()
    private var status = Status.OK

    // Pemuatan latar belakang: hasil basi (generation lama) dibuang.
    private var generation = 0
    private var picking = false
    private var disposed = false

    // Gesture drag/resize.
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var downW = 0
    private var downH = 0
    private var gestureBounds = Rect()

    // Ukuran & posisi pilihan pengguna, dipakai ulang setelah rotasi.
    private var prefX = params.x
    private var prefY = params.y
    private var prefW = params.width
    private var prefH = params.height

    private var layoutScheduled = false
    private val layoutRunnable = Runnable {
        layoutScheduled = false
        applyLayout()
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.window_file_manager, this, true)
        setBackgroundResource(R.drawable.bg_window)

        header = findViewById(R.id.fm_header)
        upButton = findViewById(R.id.fm_btn_up)
        pathText = findViewById(R.id.fm_path)
        list = findViewById(R.id.fm_list)
        messageBox = findViewById(R.id.fm_message_box)
        messageText = findViewById(R.id.fm_message_text)
        messageAction = findViewById(R.id.fm_message_action)
        resizeHandle = findViewById(R.id.fm_resize_handle)

        val radius = CORNER_RADIUS_DP * density
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            if (position in 0 until adapter.count) onEntryClicked(adapter.getItem(position))
        }

        findViewById<View>(R.id.fm_btn_close).setOnClickListener { onCancel() }
        findViewById<View>(R.id.fm_btn_refresh).setOnClickListener { refresh() }
        messageAction.setOnClickListener { onOpenSettings() }
        upButton.setOnClickListener { goUp() }

        setupHeaderDrag()
        setupResizeHandle()
        refresh()
    }

    // ---------------------------------------------------------------- API untuk service

    /** Permintaan upload baru saat window sudah terbuka: filter diganti, lokasi tetap. */
    fun setRequest(newRequest: UploadBridge.Request) {
        request = newRequest
        picking = false
        applyFilter()
    }

    fun show() {
        fitToScreen()
        visibility = VISIBLE
    }

    /** Posisi dan ukuran terakhir pilihan pengguna, untuk dipakai saat dibuka lagi. */
    fun geometry(): Rect = Rect(prefX, prefY, prefX + prefW, prefY + prefH)

    /** Pasang ukuran/posisi pilihan pengguna ke batas layar saat ini (rotasi, dll). */
    fun fitToScreen() {
        val b = usableBounds(windowManager, resources)
        val maxW = b.width()
        val maxH = b.height()
        params.width = prefW.coerceIn(minOf(dp(MIN_WIDTH_DP), maxW), maxW)
        params.height = prefH.coerceIn(minOf(dp(MIN_HEIGHT_DP), maxH), maxH)
        params.x = clamp(prefX, b.left, b.right - params.width)
        params.y = clamp(prefY, b.top, b.bottom - params.height)
        applyLayout()
    }

    /**
     * Hentikan semua pekerjaan latar belakang dan lepas referensi. Panggil sebelum window
     * dilepas dari WindowManager. Aman dipanggil berulang.
     */
    fun dispose() {
        if (disposed) return
        disposed = true
        generation++
        handler.removeCallbacksAndMessages(null)
        removeCallbacks(layoutRunnable)
        executor.shutdownNow()
        list.setOnItemClickListener(null)
        list.adapter = null
    }

    // ---------------------------------------------------------------- Navigasi

    private fun atRoot(): Boolean = currentDir.path == root.path

    private fun goUp() {
        if (atRoot()) return
        val parent = currentDir.parentFile
        currentDir = if (parent == null || parent.path.length < root.path.length) root else parent
        refresh()
    }

    private fun onEntryClicked(entry: FileEntry) {
        if (entry.isDir) {
            currentDir = entry.file
            refresh()
        } else {
            pick(entry)
        }
    }

    private fun updatePathBar() {
        pathText.text = if (atRoot()) {
            context.getString(R.string.fm_root_label, currentDir.path)
        } else {
            currentDir.path
        }
        val canGoUp = !atRoot()
        upButton.isEnabled = canGoUp
        upButton.alpha = if (canGoUp) 1f else 0.35f
    }

    /** Muat ulang isi folder saat ini di thread latar. Juga memeriksa ulang status izin. */
    private fun refresh() {
        if (disposed) return
        val gen = ++generation
        val dir = currentDir

        updatePathBar()
        adapter.submit(emptyList())
        showMessage(context.getString(R.string.fm_loading), false)

        try {
            executor.execute {
                val result = try {
                    load(dir)
                } catch (e: Exception) {
                    Listing(Status.UNREADABLE, emptyList())
                }
                handler.post {
                    if (!disposed && gen == generation) onLoaded(result)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Window sedang ditutup.
        }
    }

    private fun onLoaded(result: Listing) {
        status = result.status
        rawEntries = result.entries
        applyFilter()
        list.setSelection(0)
    }

    /** Terapkan filter acceptTypes pada hasil yang sudah dimuat (tidak membaca ulang folder). */
    private fun applyFilter() {
        val visible = if (status == Status.OK) {
            rawEntries.filter { it.isDir || matchesRequest(it) }
        } else {
            emptyList()
        }
        adapter.submit(visible)

        when {
            status == Status.NO_PERMISSION ->
                showMessage(context.getString(R.string.fm_error_permission), true)
            status == Status.RESTRICTED ->
                showMessage(context.getString(R.string.fm_error_restricted), false)
            status == Status.UNREADABLE ->
                showMessage(context.getString(R.string.fm_error_open), false)
            visible.isNotEmpty() -> messageBox.visibility = GONE
            rawEntries.isEmpty() -> showMessage(context.getString(R.string.fm_empty_folder), false)
            else -> showMessage(context.getString(R.string.fm_no_match), false)
        }
    }

    private fun showMessage(text: String, showAction: Boolean) {
        messageText.text = text
        messageAction.visibility = if (showAction) VISIBLE else GONE
        messageBox.visibility = VISIBLE
    }

    // ---------------------------------------------------------------- Filter & pemilihan

    private fun matchesRequest(entry: FileEntry): Boolean {
        val types = request.mimeTypes
        if (types.isEmpty() || types.contains("*/*")) return true
        val mime = entry.mime.lowercase()
        return types.any { type ->
            if (type.endsWith("/*")) mime.startsWith(type.dropLast(1)) else type == mime
        }
    }

    /**
     * Periksa dulu bahwa file benar-benar bisa dibaca (bisa saja sudah dihapus atau dipindah),
     * baru lapor ke service. Pemeriksaan di thread latar.
     */
    private fun pick(entry: FileEntry) {
        if (picking || disposed) return
        picking = true
        try {
            executor.execute {
                val readable = canRead(entry.file)
                handler.post {
                    if (disposed) return@post
                    picking = false
                    if (readable) {
                        onPick(entry.file)
                    } else {
                        Toast.makeText(context, R.string.fm_error_file, Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            picking = false
        }
    }

    private fun canRead(file: File): Boolean {
        return try {
            file.isFile && FileInputStream(file).use { true }
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- Membaca folder (thread latar)

    private fun load(dir: File): Listing {
        if (!StorageAccess.hasAccess(appContext)) return Listing(Status.NO_PERMISSION, emptyList())
        if (isRestricted(dir)) return Listing(Status.RESTRICTED, emptyList())

        val children: Array<File>? = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            null
        }
        if (children == null) return Listing(Status.UNREADABLE, emptyList())

        val entries = ArrayList<FileEntry>(children.size)
        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue // file/folder tersembunyi
            val isDir = child.isDirectory
            if (!isDir && !child.isFile) continue
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = if (isDir) "" else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).orEmpty()
            entries.add(
                FileEntry(
                    file = child,
                    name = name,
                    mime = mime,
                    size = if (isDir) -1L else child.length(),
                    modified = child.lastModified(),
                    isDir = isDir
                )
            )
        }
        entries.sortWith(compareBy<FileEntry>({ !it.isDir }, { it.name.lowercase() }))
        return Listing(Status.OK, entries)
    }

    /**
     * Android 11+ memblokir Android/data dan Android/obb dari File API, termasuk untuk aplikasi
     * dengan "Akses semua file". Tanpa pengecekan ini, folder tersebut tampak seperti kosong.
     */
    private fun isRestricted(dir: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val path = dir.path
        val androidDir = File(root, "Android").path
        return RESTRICTED_SUBDIRS.any { sub ->
            val blocked = "$androidDir/$sub"
            path == blocked || path.startsWith("$blocked/")
        }
    }

    // ---------------------------------------------------------------- Drag header & resize

    private fun setupHeaderDrag() {
        header.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginGesture(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = clamp(
                        (downX + (event.rawX - downRawX)).roundToInt(),
                        gestureBounds.left, gestureBounds.right - params.width
                    )
                    params.y = clamp(
                        (downY + (event.rawY - downRawY)).roundToInt(),
                        gestureBounds.top, gestureBounds.bottom - params.height
                    )
                    prefX = params.x
                    prefY = params.y
                    scheduleLayout()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishGesture()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupResizeHandle() {
        resizeHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginGesture(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = gestureBounds.right - params.x
                    val maxH = gestureBounds.bottom - params.y
                    val minW = minOf(dp(MIN_WIDTH_DP), maxW)
                    val minH = minOf(dp(MIN_HEIGHT_DP), maxH)
                    params.width = (downW + (event.rawX - downRawX)).roundToInt().coerceIn(minW, maxW)
                    params.height = (downH + (event.rawY - downRawY)).roundToInt().coerceIn(minH, maxH)
                    prefW = params.width
                    prefH = params.height
                    scheduleLayout()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishGesture()
                    true
                }
                else -> false
            }
        }
    }

    /** Gabungkan perubahan layout ke satu update per frame agar drag/resize halus. */
    private fun scheduleLayout() {
        if (layoutScheduled) return
        layoutScheduled = true
        postOnAnimation(layoutRunnable)
    }

    private fun finishGesture() {
        removeCallbacks(layoutRunnable)
        layoutScheduled = false
        applyLayout()
    }

    private fun beginGesture(event: MotionEvent) {
        gestureBounds = usableBounds(windowManager, resources)
        downRawX = event.rawX
        downRawY = event.rawY
        downX = params.x
        downY = params.y
        downW = params.width
        downH = params.height
    }

    // ---------------------------------------------------------------- Util

    private fun applyLayout() {
        if (!isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(this, params)
        } catch (_: IllegalArgumentException) {
            // View sudah dilepas dari WindowManager; abaikan.
        }
    }

    private fun dp(value: Int) = (value * density).roundToInt()

    override fun onDetachedFromWindow() {
        removeCallbacks(layoutRunnable)
        super.onDetachedFromWindow()
    }

    companion object {
        private const val WIDTH_DP = 280
        private const val HEIGHT_DP = 380
        private const val MIN_WIDTH_DP = 220
        private const val MIN_HEIGHT_DP = 240
        private const val MARGIN_DP = 8
        private const val OFFSET_DP = 32
        private const val CORNER_RADIUS_DP = 14
        private val RESTRICTED_SUBDIRS = listOf("data", "obb")

        /**
         * Parameter awal: 280x380dp (diperkecil bila layar kecil), sedikit bergeser dari tengah
         * supaya BrowserWindow di belakangnya tetap terlihat. [saved] = posisi/ukuran terakhir.
         * Tidak fokusable: File Manager tidak butuh keyboard, jadi aplikasi di belakang
         * tetap menerima fokus.
         */
        fun createParams(
            windowManager: WindowManager,
            resources: Resources,
            saved: Rect?
        ): WindowManager.LayoutParams {
            val d = resources.displayMetrics.density
            val b = usableBounds(windowManager, resources)
            val margin = (MARGIN_DP * d).roundToInt()
            val minW = minOf((MIN_WIDTH_DP * d).roundToInt(), b.width())
            val minH = minOf((MIN_HEIGHT_DP * d).roundToInt(), b.height())

            val w: Int
            val h: Int
            val posX: Int
            val posY: Int
            if (saved != null) {
                w = saved.width().coerceIn(minW, b.width())
                h = saved.height().coerceIn(minH, b.height())
                posX = clamp(saved.left, b.left, b.right - w)
                posY = clamp(saved.top, b.top, b.bottom - h)
            } else {
                w = minOf((WIDTH_DP * d).roundToInt(), b.width() - 2 * margin).coerceAtLeast(1)
                h = minOf((HEIGHT_DP * d).roundToInt(), b.height() - 2 * margin).coerceAtLeast(1)
                val offset = (OFFSET_DP * d).roundToInt()
                posX = clamp(b.left + (b.width() - w) / 2 + offset, b.left, b.right - w)
                posY = clamp(b.top + (b.height() - h) / 2 + offset, b.top, b.bottom - h)
            }

            return WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = posX
                y = posY
            }
        }

        private fun clamp(value: Int, low: Int, high: Int): Int =
            value.coerceIn(low, maxOf(low, high))
    }
}
