package com.ilham.floatingbrowser

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Task 1: fondasi koordinasi Accessibility Event, validasi node tree, deduplikasi konten, dan processing state.
 *
 * Prinsip:
 *  - Event HANYA dicatat sebagai metadata (jenis, paket, waktu). Event tidak pernah membaca node atau teks.
 *    Pembacaan node tree terjadi lewat jalur Stage 11 yang dipicu pengguna (✓ di Pointer Mode) ATAU (Task 2) lewat
 *    [A11yAutoReader] khusus paket di [A11yAllowList]. Event dari paket di luar allow-list dibuang sejak awal.
 *  - Tidak ada polling: kerja terjadi sebagai reaksi atas event/hasil baca. Satu-satunya timer = debounce/timeout [A11yAutoReader].
 *  - Isi teks tidak pernah disimpan atau dicatat di sini; hanya fingerprint, jumlah, dan durasi.
 *  - Tidak bergantung pada BubbleView atau visibilitas overlay. Konsumen (FloatingService) mendaftar sebagai listener.
 */

/**
 * Task 2: allow-list paket eksplisit untuk auto-read. Satu-satunya sumber kebenaran; tanpa wildcard/prefix/regex.
 * Event dan pembacaan node untuk paket yang TIDAK ada di sini diabaikan sepenuhnya (tidak masuk filter, ekstraksi,
 * maupun Toast). Untuk menambah paket uji coba milik sendiri, tambahkan string paketnya di [allowed] secara eksplisit.
 */
object A11yAllowList {
    private val allowed: Set<String> = setOf(
        "com.ilham.floatingbrowser"
        // , "com.contoh.paketujicoba"   // paket uji coba milik sendiri: tambahkan di sini bila perlu
    )

    fun isAllowed(packageName: CharSequence?): Boolean = packageName != null && allowed.contains(packageName.toString())
}

/** Jenis event Accessibility yang dibedakan fondasi ini. */
enum class A11yEventKind {
    WINDOW_STATE_CHANGED, WINDOW_CONTENT_CHANGED, VIEW_CLICKED, WINDOWS_CHANGED, OTHER;

    companion object {
        fun fromEventType(type: Int): A11yEventKind = when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> WINDOW_STATE_CHANGED
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> WINDOW_CONTENT_CHANGED
            AccessibilityEvent.TYPE_VIEW_CLICKED -> VIEW_CLICKED
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> WINDOWS_CHANGED
            else -> OTHER
        }
    }
}

/** Status proses internal. Transisi yang sah ada di [A11yStateMachine]. */
enum class A11yProcessState {
    IDLE, DETECTING, CONTENT_AVAILABLE, CONTENT_UNCHANGED, READ_FAILED, PROCESSING, RESULT_READY, RESULT_SEEN
}

/** Asal perubahan state: event, permintaan baca, hasil baca, pipeline pemrosesan, lifecycle, atau reset. */
enum class A11ySource {
    EVENT_WINDOW_STATE, EVENT_WINDOW_CONTENT, EVENT_VIEW_CLICKED, EVENT_WINDOWS,
    READ_REQUEST, READ_RESULT, PIPELINE, SERVICE_LIFECYCLE, RESET
}

/** Satu perubahan state. [triggerId] 0 berarti tidak terkait permintaan baca tertentu. */
data class A11yTransition(
    val timestampMs: Long,
    val source: A11ySource,
    val from: A11yProcessState,
    val to: A11yProcessState,
    val triggerId: Long,
    val reason: String
)

/** Hasil validasi satu pembacaan node tree. Tidak membawa teks. */
data class NodeTreeValidation(
    val status: Status,
    val rootAvailable: Boolean,
    val accessibleNodeCount: Int,
    val textNodeCount: Int,
    val textLength: Int,
    val durationMs: Long,
    val error: String? = null
) {
    enum class Status { AVAILABLE, EMPTY, FAILED }

    companion object {
        fun failed(durationMs: Long, rootAvailable: Boolean, error: String) =
            NodeTreeValidation(Status.FAILED, rootAvailable, 0, 0, 0, durationMs, error)
    }
}

/** Perbandingan konten terhadap pembacaan sebelumnya (dengan scope yang sama). */
data class ContentChange(
    val kind: Kind,
    val fingerprint: String,
    val previousFingerprint: String?,
    /** 1.0 = baris-baris identik; 0.0 = tidak ada baris yang sama. */
    val similarity: Double
) {
    enum class Kind { FIRST, UNCHANGED, MINOR_CHANGE, MAJOR_CHANGE }

    val changed: Boolean get() = kind != Kind.UNCHANGED
}

/** Fingerprint konten: hash SHA-256 teks ternormalisasi + hash per baris untuk menilai besar perubahan. */
class ContentFingerprint(val hash: String, val lineHashes: Set<Int>) {
    companion object {
        fun of(text: String): ContentFingerprint {
            val normalized = TextQuality.normalize(text)
            val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            val hex = digest.take(8).joinToString("") { "%02x".format(it) }
            val lines = text.lineSequence().map { TextQuality.normalize(it) }.filter { it.isNotEmpty() }
                .map { it.hashCode() }.toHashSet()
            return ContentFingerprint(hex, lines)
        }

        /** Di atas ambang ini perubahan dianggap kecil (sebagian besar baris sama). */
        const val MINOR_SIMILARITY = 0.8

        fun compare(previous: ContentFingerprint?, current: ContentFingerprint): ContentChange {
            if (previous == null) return ContentChange(ContentChange.Kind.FIRST, current.hash, null, 0.0)
            if (previous.hash == current.hash) {
                return ContentChange(ContentChange.Kind.UNCHANGED, current.hash, previous.hash, 1.0)
            }
            val union = previous.lineHashes.union(current.lineHashes).size
            val inter = previous.lineHashes.intersect(current.lineHashes).size
            val sim = if (union == 0) 0.0 else inter.toDouble() / union
            val kind = if (sim >= MINOR_SIMILARITY) ContentChange.Kind.MINOR_CHANGE else ContentChange.Kind.MAJOR_CHANGE
            return ContentChange(kind, current.hash, previous.hash, sim)
        }
    }
}

/**
 * State machine thread-safe. Transisi hanya lewat [transition]; yang tidak sah atau berasal dari trigger basi ditolak
 * (state terbaru tidak pernah ditimpa callback terlambat). Trigger baru ([beginTrigger]) membuat trigger lama basi.
 */
class A11yStateMachine(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val lock = Any()
    private var state = A11yProcessState.IDLE
    private var activeTrigger = 0L
    private val triggerSeq = AtomicLong(0)
    private val history = ArrayDeque<A11yTransition>()

    val current: A11yProcessState get() = synchronized(lock) { state }
    val currentTrigger: Long get() = synchronized(lock) { activeTrigger }
    fun recentHistory(): List<A11yTransition> = synchronized(lock) { history.toList() }

    /** Buat trigger baru dan pindah ke DETECTING. Trigger sebelumnya otomatis basi. Mengembalikan triggerId. */
    fun beginTrigger(source: A11ySource, reason: String): Pair<Long, A11yTransition?> = synchronized(lock) {
        val id = triggerSeq.incrementAndGet()
        activeTrigger = id
        id to applyLocked(A11yProcessState.DETECTING, source, id, reason, force = true)
    }

    /**
     * Coba pindah ke [next]. Mengembalikan transisi bila diterapkan, null bila ditolak (trigger basi atau transisi tidak sah).
     * [triggerId] 0 = tidak terkait trigger (hanya dipakai untuk reset/lifecycle).
     */
    fun transition(next: A11yProcessState, source: A11ySource, triggerId: Long, reason: String): A11yTransition? =
        synchronized(lock) {
            if (triggerId != 0L && triggerId != activeTrigger) return null // callback terlambat
            applyLocked(next, source, triggerId, reason, force = false)
        }

    private fun applyLocked(next: A11yProcessState, source: A11ySource, triggerId: Long, reason: String, force: Boolean): A11yTransition? {
        val from = state
        if (!force && from == next) return null
        if (!force && !isAllowed(from, next)) return null
        state = next
        if (next == A11yProcessState.IDLE) activeTrigger = 0L
        val t = A11yTransition(clock(), source, from, next, triggerId, reason)
        history.addLast(t)
        while (history.size > HISTORY_SIZE) history.removeFirst()
        return t
    }

    private companion object {
        const val HISTORY_SIZE = 32

        fun isAllowed(from: A11yProcessState, to: A11yProcessState): Boolean {
            if (to == A11yProcessState.IDLE) return true // reset/cancel selalu sah
            return when (from) {
                A11yProcessState.IDLE -> to == A11yProcessState.DETECTING
                A11yProcessState.DETECTING -> to == A11yProcessState.CONTENT_AVAILABLE ||
                    to == A11yProcessState.CONTENT_UNCHANGED || to == A11yProcessState.READ_FAILED
                A11yProcessState.CONTENT_AVAILABLE -> to == A11yProcessState.PROCESSING || to == A11yProcessState.DETECTING
                A11yProcessState.CONTENT_UNCHANGED -> to == A11yProcessState.PROCESSING || to == A11yProcessState.DETECTING
                A11yProcessState.READ_FAILED -> to == A11yProcessState.DETECTING
                A11yProcessState.PROCESSING -> to == A11yProcessState.RESULT_READY || to == A11yProcessState.READ_FAILED
                A11yProcessState.RESULT_READY -> to == A11yProcessState.RESULT_SEEN || to == A11yProcessState.DETECTING
                A11yProcessState.RESULT_SEEN -> to == A11yProcessState.DETECTING
            }
        }
    }
}

/** Filter event murah: tanpa menyentuh node. Menekan event beruntun sejenis agar tidak memicu pemrosesan berulang. */
class A11yEventFilter(private val ownPackage: String, private val uptime: () -> Long = { SystemClock.uptimeMillis() }) {
    enum class Decision { ACCEPTED, THROTTLED, IGNORED_OWN_PACKAGE, IGNORED_UNSUPPORTED, IGNORED_NOT_ALLOWED }

    private val lastAccepted = LongArray(A11yEventKind.values().size) { Long.MIN_VALUE / 2 }
    private val lastSignature = IntArray(A11yEventKind.values().size)
    @Volatile var suppressedSinceLastAccept = 0
        private set

    @Synchronized
    fun decide(kind: A11yEventKind, packageName: String?, className: String?): Decision {
        // Task 2: allow-list diperiksa paling awal. Paket sendiri hanya lolos bila tercantum eksplisit di allow-list
        // (aturan lama "abaikan paket sendiri" digantikan allow-list; [ownPackage] dipertahankan demi kompatibilitas).
        if (!A11yAllowList.isAllowed(packageName)) return Decision.IGNORED_NOT_ALLOWED
        if (kind == A11yEventKind.OTHER) return suppress(Decision.IGNORED_UNSUPPORTED)
        val i = kind.ordinal
        val now = uptime()
        val signature = (packageName.hashCode() * 31) + className.hashCode()
        val window = when (kind) {
            A11yEventKind.WINDOW_CONTENT_CHANGED -> CONTENT_COOLDOWN_MS
            A11yEventKind.VIEW_CLICKED -> CLICK_COOLDOWN_MS
            else -> WINDOW_COOLDOWN_MS
        }
        // Event identik (jenis + paket + kelas) di dalam cooldown dibuang; yang berbeda tetap diterima setelah cooldown pendek.
        val sameAsLast = signature == lastSignature[i]
        val elapsed = now - lastAccepted[i]
        if (elapsed < window || (sameAsLast && elapsed < window * 2)) return suppress(Decision.THROTTLED)
        lastAccepted[i] = now
        lastSignature[i] = signature
        return Decision.ACCEPTED
    }

    @Synchronized
    fun takeSuppressedCount(): Int { val n = suppressedSinceLastAccept; suppressedSinceLastAccept = 0; return n }

    private fun suppress(d: Decision): Decision { suppressedSinceLastAccept++; return d }

    private companion object {
        const val CONTENT_COOLDOWN_MS = 750L
        const val CLICK_COOLDOWN_MS = 150L
        const val WINDOW_COOLDOWN_MS = 300L
    }
}

enum class A11yUpdateType {
    SERVICE_CONNECTED, SERVICE_DISCONNECTED, EVENT_RECEIVED, READ_STARTED,
    NODE_TREE_AVAILABLE, NODE_TREE_EMPTY, NODE_TREE_FAILED, CONTENT_CHANGED, CONTENT_UNCHANGED, STATE_CHANGED
}

/** Cuplikan status untuk FloatingService. Tidak memuat teks. */
data class A11ySnapshot(
    val serviceConnected: Boolean,
    val state: A11yProcessState,
    val triggerId: Long,
    val readInProgress: Boolean,
    val lastEventKind: A11yEventKind?,
    val lastEventAtMs: Long,
    val eventsAccepted: Long,
    val nodeTree: NodeTreeValidation?,
    val contentChange: ContentChange?
)

data class A11yUpdate(val type: A11yUpdateType, val snapshot: A11ySnapshot, val transition: A11yTransition? = null)

/**
 * Titik koordinasi tunggal (singleton proses, seperti [AccessibilityReaderService.instance]). Thread-safe.
 * Listener selalu dipanggil di main thread.
 */
object A11yCoordinator {
    const val TAG = "A11yFoundation"

    fun interface Listener { fun onA11yUpdate(update: A11yUpdate) }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val machine = A11yStateMachine()
    private var filter: A11yEventFilter? = null

    private val lock = Any()
    private var connected = false
    private var lastEventKind: A11yEventKind? = null
    private var lastEventAt = 0L
    private var accepted = 0L
    private var lastValidation: NodeTreeValidation? = null
    private var lastChange: ContentChange? = null
    private var baseline: ContentFingerprint? = null
    private var baselineScope: String? = null
    // Hanya dipakai di dalam onReadFinished -> finishRead (satu thread pembaca per sesi); dikomit bila transisi diterima.
    private var pendingBaseline: ContentFingerprint? = null
    private var pendingScope: String? = null
    // Dedup notifikasi: payload (tipe + fingerprint + state) yang sama dalam cooldown tidak dikirim ulang.
    private var lastNotifyKey: String? = null
    private var lastNotifyAt = 0L

    fun addListener(l: Listener) { if (!listeners.contains(l)) listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    fun snapshot(): A11ySnapshot = synchronized(lock) { snapshotLocked() }

    private fun snapshotLocked() = A11ySnapshot(
        connected, machine.current, machine.currentTrigger, machine.current == A11yProcessState.DETECTING,
        lastEventKind, lastEventAt, accepted, lastValidation, lastChange
    )

    // ------------------------------------------------------------ Lifecycle (dipanggil AccessibilityReaderService)

    fun onServiceConnected(ownPackage: String) {
        synchronized(lock) {
            connected = true
            filter = A11yEventFilter(ownPackage)
        }
        Log.i(TAG, "ACCESSIBILITY_CONNECTED")
        notify(A11yUpdateType.SERVICE_CONNECTED, null)
    }

    fun onServiceDisconnected() {
        val t = synchronized(lock) {
            connected = false
            filter = null
            machine.transition(A11yProcessState.IDLE, A11ySource.SERVICE_LIFECYCLE, 0L, "service_disconnected")
        }
        t?.let { logTransition(it) }
        notify(A11yUpdateType.SERVICE_DISCONNECTED, t)
    }

    /**
     * Dipanggil dari onAccessibilityEvent. Hanya metadata; tidak menyentuh node.
     * Mengembalikan jenis event bila DITERIMA (allow-list + filter/throttle lolos), null bila diabaikan.
     */
    fun onEvent(eventType: Int, packageName: CharSequence?, className: CharSequence?): A11yEventKind? {
        if (!A11yAllowList.isAllowed(packageName)) return null // Task 2: paket di luar allow-list diabaikan sepenuhnya
        val f = synchronized(lock) { filter } ?: return null
        val kind = A11yEventKind.fromEventType(eventType)
        val decision = f.decide(kind, packageName?.toString(), className?.toString())
        if (decision != A11yEventFilter.Decision.ACCEPTED) return null
        val suppressed = f.takeSuppressedCount()
        synchronized(lock) {
            lastEventKind = kind
            lastEventAt = System.currentTimeMillis()
            accepted++
        }
        Log.i(TAG, "ACCESSIBILITY_EVENT_RECEIVED kind=$kind pkg=${packageName ?: "?"} suppressedBefore=$suppressed")
        notify(A11yUpdateType.EVENT_RECEIVED, null)
        return kind
    }

    // ------------------------------------------------------------ Alur baca (dipanggil HybridExtractionController)

    /** Mulai satu pembacaan node tree. Mengembalikan triggerId yang harus dibawa ke [onReadFinished]. */
    fun onReadStarted(): Long {
        val (id, t) = machine.beginTrigger(A11ySource.READ_REQUEST, "node_tree_read_requested")
        Log.i(TAG, "NODE_TREE_READ_STARTED trigger=$id")
        t?.let { logTransition(it) }
        notify(A11yUpdateType.READ_STARTED, t)
        return id
    }

    /**
     * Hasil baca. [text] dipakai sementara untuk fingerprint lalu dibuang; tidak disimpan/dicatat.
     * [scopeKey] membedakan region baca; ganti scope = baseline dimulai ulang. Hasil dari trigger basi diabaikan.
     */
    @Synchronized
    fun onReadFinished(triggerId: Long, validation: NodeTreeValidation, text: String?, scopeKey: String) {
        // Hanya hasil dari trigger aktif yang masih DETECTING yang diterima; callback terlambat (setelah timeout/cancel/
        // trigger baru) dibuang tanpa menyentuh state, validasi, atau baseline fingerprint.
        if (machine.currentTrigger != triggerId || machine.current != A11yProcessState.DETECTING) {
            Log.i(TAG, "PROCESS_STATE_CHANGED ignored_stale_result trigger=$triggerId")
            return
        }
        val meta = "nodes=${validation.accessibleNodeCount} textNodes=${validation.textNodeCount} " +
            "chars=${validation.textLength} ms=${validation.durationMs}"
        when (validation.status) {
            NodeTreeValidation.Status.FAILED -> {
                Log.w(TAG, "NODE_TREE_READ_FAILED trigger=$triggerId root=${validation.rootAvailable} err=${validation.error} ms=${validation.durationMs}")
                finishRead(triggerId, validation, null, A11yProcessState.READ_FAILED, "read_failed:${validation.error}", A11yUpdateType.NODE_TREE_FAILED)
            }
            NodeTreeValidation.Status.EMPTY -> {
                Log.i(TAG, "NODE_TREE_EMPTY trigger=$triggerId root=${validation.rootAvailable} $meta")
                finishRead(triggerId, validation, null, A11yProcessState.READ_FAILED, "node_tree_empty", A11yUpdateType.NODE_TREE_EMPTY)
            }
            NodeTreeValidation.Status.AVAILABLE -> {
                Log.i(TAG, "NODE_TREE_READ_SUCCESS trigger=$triggerId $meta")
                if (text.isNullOrBlank()) {
                    finishRead(triggerId, validation, null, A11yProcessState.READ_FAILED, "no_text", A11yUpdateType.NODE_TREE_EMPTY)
                    return
                }
                val fp = ContentFingerprint.of(text)
                val change = synchronized(lock) {
                    val prev = if (baselineScope == scopeKey) baseline else null
                    ContentFingerprint.compare(prev, fp)
                }
                pendingBaseline = fp
                pendingScope = scopeKey
                Log.i(TAG, "CONTENT_HASH_CREATED trigger=$triggerId hash=${change.fingerprint} lines=${fp.lineHashes.size}")
                if (change.changed) {
                    Log.i(TAG, "CONTENT_CHANGED trigger=$triggerId kind=${change.kind} prev=${change.previousFingerprint ?: "-"} sim=${"%.2f".format(change.similarity)}")
                    finishRead(triggerId, validation, change, A11yProcessState.CONTENT_AVAILABLE, "content_${change.kind.name.lowercase()}", A11yUpdateType.CONTENT_CHANGED)
                } else {
                    Log.i(TAG, "CONTENT_UNCHANGED trigger=$triggerId hash=${change.fingerprint}")
                    finishRead(triggerId, validation, change, A11yProcessState.CONTENT_UNCHANGED, "same_fingerprint", A11yUpdateType.CONTENT_UNCHANGED)
                }
            }
        }
    }

    private fun finishRead(
        triggerId: Long, validation: NodeTreeValidation, change: ContentChange?,
        next: A11yProcessState, reason: String, type: A11yUpdateType
    ) {
        // Transisi dulu: bila ditolak (basi), tidak ada data yang ditulis.
        val t = machine.transition(next, A11ySource.READ_RESULT, triggerId, reason)
        if (t == null) {
            pendingBaseline = null
            return
        }
        synchronized(lock) {
            lastValidation = validation
            lastChange = change
            pendingBaseline?.let { baseline = it; baselineScope = pendingScope }
        }
        pendingBaseline = null
        logTransition(t)
        val nodeType = when (validation.status) {
            NodeTreeValidation.Status.AVAILABLE -> A11yUpdateType.NODE_TREE_AVAILABLE
            NodeTreeValidation.Status.EMPTY -> A11yUpdateType.NODE_TREE_EMPTY
            NodeTreeValidation.Status.FAILED -> A11yUpdateType.NODE_TREE_FAILED
        }
        notify(nodeType, null)
        if (type != nodeType) notify(type, t) else if (t != null) notify(A11yUpdateType.STATE_CHANGED, t)
    }

    /** Batalkan pembacaan aktif (pindah mode / service berhenti). Hasil susulan akan diabaikan sebagai basi. */
    fun onReadCancelled(triggerId: Long, reason: String) {
        val t = machine.transition(A11yProcessState.IDLE, A11ySource.RESET, triggerId, reason)
        t?.let { logTransition(it); notify(A11yUpdateType.STATE_CHANGED, it) }
    }

    // ------------------------------------------------------------ Hook pipeline lanjutan (Task 2: dipakai A11yAutoReader)

    /** Task 2: ketiga hook mengembalikan true hanya bila transisi DITERIMA (trigger masih terkini); false = basi/ditolak. */
    fun markProcessing(triggerId: Long, reason: String): Boolean = pipeline(A11yProcessState.PROCESSING, triggerId, reason)

    /** Untuk pemanggil yang tidak memegang triggerId (FloatingService): memakai trigger aktif saat ini. */
    fun markProcessingActive(reason: String) {
        val id = machine.currentTrigger
        if (id != 0L) pipeline(A11yProcessState.PROCESSING, id, reason)
    }
    fun markResultReady(triggerId: Long, reason: String): Boolean = pipeline(A11yProcessState.RESULT_READY, triggerId, reason)
    fun markResultSeen(triggerId: Long, reason: String): Boolean = pipeline(A11yProcessState.RESULT_SEEN, triggerId, reason)

    private fun pipeline(next: A11yProcessState, triggerId: Long, reason: String): Boolean {
        val t = machine.transition(next, A11ySource.PIPELINE, triggerId, reason) ?: return false
        logTransition(t)
        notify(A11yUpdateType.STATE_CHANGED, t)
        return true
    }

    // ------------------------------------------------------------ Internal

    private fun logTransition(t: A11yTransition) {
        Log.i(TAG, "PROCESS_STATE_CHANGED ${t.from}->${t.to} src=${t.source} trigger=${t.triggerId} reason=${t.reason}")
    }

    private fun notify(type: A11yUpdateType, t: A11yTransition?) {
        if (listeners.isEmpty()) return
        val snap: A11ySnapshot
        synchronized(lock) {
            // Dedup payload identik berturut-turut (kecuali event/lifecycle yang memang berbeda tiap kali).
            val key = "$type|${lastChange?.fingerprint}|${machine.current}|${machine.currentTrigger}|$accepted"
            val now = SystemClock.uptimeMillis()
            if (key == lastNotifyKey && now - lastNotifyAt < NOTIFY_COOLDOWN_MS) return
            lastNotifyKey = key
            lastNotifyAt = now
            snap = snapshotLocked()
        }
        val update = A11yUpdate(type, snap, t)
        main.post { for (l in listeners) l.onA11yUpdate(update) }
    }

    private const val NOTIFY_COOLDOWN_MS = 500L
}
