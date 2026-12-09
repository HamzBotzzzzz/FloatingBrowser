package com.ilham.floatingbrowser

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.content.res.Resources
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/**
 * Jendela File Manager melayang (jendela kedua, terpisah dari BrowserWindow).
 * Seperti BrowserWindow, view ini tidak menambah/menghapus dirinya dari WindowManager;
 * itu tugas FloatingService.
 *
 * Akses file memakai Storage Access Framework: hanya folder yang sudah diizinkan pengguna
 * (lihat [FolderAccess]) yang bisa ditelusuri, semuanya lewat ContentResolver.
 * Memuat isi folder dilakukan di thread latar agar tidak membekukan UI.
 *
 * Memilih satu file memanggil [onPick] dengan URI dokumen yang sudah diperiksa bisa dibaca.
 * Tombol Close memanggil [onCancel]. Window ini tidak pernah menyelesaikan callback upload sendiri.
 */
@SuppressLint("ClickableViewAccessibility")
class FileManagerWindow(
    context: Context,
    private val windowManager: WindowManager,
    val params: WindowManager.LayoutParams,
    private var request: UploadBridge.Request,
    restoreStack: List<FileManagerWindow.Location>,
    private val onPick: (Uri) -> Unit,
    private val onCancel: () -> Unit,
    private val onAddFolder: () -> Unit
) : FrameLayout(context) {

    /** Satu tingkat navigasi: folder di dalam pohon [treeUri]. */
    class Location(val treeUri: Uri, val docId: String, val title: String)

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val adapter = FileManagerAdapter(context)

    private val header: View
    private val upButton: ImageButton
    private val pathText: TextView
    private val list: ListView
    private val messageBox: View
    private val messageText: TextView
    private val messageAddButton: Button
    private val resizeHandle: View

    // Navigasi. Stack kosong = daftar folder yang diizinkan.
    private val stack = ArrayList<Location>(restoreStack)
    private var rawEntries: List<FileEntry> = emptyList()
    private var showingRoots = true
    private var loadError = false
    private var autoOpenPending = restoreStack.isEmpty()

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
        messageAddButton = findViewById(R.id.fm_message_add)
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
        findViewById<View>(R.id.fm_btn_add_folder).setOnClickListener { onAddFolder() }
        messageAddButton.setOnClickListener { onAddFolder() }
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

    /** Dipanggil setelah pengguna menambah folder. Daftar dimuat ulang. */
    fun onFolderGranted() {
        autoOpenPending = stack.isEmpty()
        refresh()
    }

    fun show() {
        fitToScreen()
        visibility = VISIBLE
    }

    /** Sembunyikan sementara (mis. saat pemilih folder sistem terbuka). */
    fun hide() {
        visibility = GONE
    }

    fun currentStack(): List<Location> = ArrayList(stack)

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

    private fun goUp() {
        if (stack.isEmpty()) return
        stack.removeAt(stack.lastIndex)
        refresh()
    }

    private fun onEntryClicked(entry: FileEntry) {
        if (entry.isDir) {
            stack.add(Location(entry.treeUri, entry.docId, entry.name))
            refresh()
        } else {
            pick(entry)
        }
    }

    private fun updatePathBar() {
        pathText.text = if (stack.isEmpty()) {
            context.getString(R.string.fm_path_roots)
        } else {
            stack.joinToString(PATH_SEPARATOR) { it.title }
        }
        val canGoUp = stack.isNotEmpty()
        upButton.isEnabled = canGoUp
        upButton.alpha = if (canGoUp) 1f else 0.35f
    }

    /** Muat ulang isi lokasi saat ini di thread latar. */
    private fun refresh() {
        if (disposed) return
        val gen = ++generation
        val top = stack.lastOrNull()
        val resolver = context.contentResolver

        updatePathBar()
        adapter.submit(emptyList())
        showMessage(context.getString(R.string.fm_loading), false)

        try {
            executor.execute {
                val result: List<FileEntry>? = try {
                    if (top == null) loadRoots(resolver) else loadChildren(resolver, top)
                } catch (e: Exception) {
                    null
                }
                handler.post {
                    if (!disposed && gen == generation) onLoaded(top == null, result)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Window sedang ditutup.
        }
    }

    private fun onLoaded(isRoots: Boolean, result: List<FileEntry>?) {
        showingRoots = isRoots
        loadError = result == null
        rawEntries = result ?: emptyList()

        // Hanya satu folder diizinkan: langsung dibuka, seperti membuka "/sdcard/" langsung.
        if (isRoots && autoOpenPending) {
            autoOpenPending = false
            if (rawEntries.size == 1) {
                val only = rawEntries[0]
                stack.add(Location(only.treeUri, only.docId, only.name))
                refresh()
                return
            }
        }

        applyFilter()
        list.setSelection(0)
    }

    /** Terapkan filter acceptTypes pada hasil yang sudah dimuat (tidak membaca ulang folder). */
    private fun applyFilter() {
        val visible: List<FileEntry> = when {
            loadError -> emptyList()
            showingRoots -> rawEntries
            else -> rawEntries.filter { it.isDir || matchesRequest(it) }
        }
        adapter.submit(visible)

        when {
            loadError -> showMessage(context.getString(R.string.fm_error_open), showingRoots)
            visible.isNotEmpty() -> messageBox.visibility = GONE
            showingRoots -> showMessage(context.getString(R.string.fm_no_folders), true)
            rawEntries.isEmpty() -> showMessage(context.getString(R.string.fm_empty_folder), false)
            else -> showMessage(context.getString(R.string.fm_no_match), false)
        }
    }

    private fun showMessage(text: String, showAddButton: Boolean) {
        messageText.text = text
        messageAddButton.visibility = if (showAddButton) VISIBLE else GONE
        messageBox.visibility = VISIBLE
    }

    // ---------------------------------------------------------------- Filter & pemilihan

    private fun matchesRequest(entry: FileEntry): Boolean {
        val types = request.mimeTypes
        if (types.isEmpty() || types.contains("*/*")) return true
        val mime = effectiveMime(entry)
        return types.any { type ->
            if (type.endsWith("/*")) mime.startsWith(type.dropLast(1)) else type == mime
        }
    }

    /** Sebagian provider melaporkan application/octet-stream; tipe ditebak dari ekstensi. */
    private fun effectiveMime(entry: FileEntry): String {
        val mime = entry.mime.lowercase()
        if (mime.isNotBlank() && mime != "application/octet-stream") return mime
        val ext = entry.name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: mime
    }

    /**
     * Periksa dulu bahwa file benar-benar bisa dibaca (bisa saja sudah dihapus atau dipindah),
     * baru lapor ke service. Pemeriksaan di thread latar.
     */
    private fun pick(entry: FileEntry) {
        if (picking || disposed) return
        picking = true
        val resolver = context.contentResolver
        try {
            executor.execute {
                val readable = canRead(resolver, entry.uri)
                handler.post {
                    if (disposed) return@post
                    picking = false
                    if (readable) {
                        onPick(entry.uri)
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

    private fun canRead(resolver: ContentResolver, uri: Uri): Boolean {
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- Membaca folder (thread latar)

    private fun loadRoots(resolver: ContentResolver): List<FileEntry> {
        return FolderAccess.roots(resolver)
            .map { root ->
                val docUri = DocumentsContract.buildDocumentUriUsingTree(root.treeUri, root.docId)
                val name = queryDisplayName(resolver, docUri)
                    ?: root.docId.substringAfterLast(':').substringAfterLast('/').ifBlank { root.docId }
                FileEntry(
                    root.treeUri, root.docId, docUri, name,
                    DocumentsContract.Document.MIME_TYPE_DIR, -1L, 0L, true
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    private fun queryDisplayName(resolver: ContentResolver, docUri: Uri): String? {
        return try {
            resolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }
    }

    /** Mengembalikan null bila folder tidak bisa dibuka (izin dicabut, folder dihapus, dll). */
    private fun loadChildren(resolver: ContentResolver, location: Location): List<FileEntry>? {
        val childrenUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(location.treeUri, location.docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val entries = ArrayList<FileEntry>()
        val cursor = resolver.query(childrenUri, projection, null, null, null) ?: return null
        cursor.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val size = if (c.isNull(3)) -1L else c.getLong(3)
                val modified = if (c.isNull(4)) 0L else c.getLong(4)
                entries.add(
                    FileEntry(
                        location.treeUri,
                        docId,
                        DocumentsContract.buildDocumentUriUsingTree(location.treeUri, docId),
                        name,
                        mime,
                        size,
                        modified,
                        mime == DocumentsContract.Document.MIME_TYPE_DIR
                    )
                )
            }
        }
        return entries.sortedWith(compareBy<FileEntry>({ !it.isDir }, { it.name.lowercase() }))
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
        private const val PATH_SEPARATOR = " › "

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
