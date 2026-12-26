package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

// Big uploads (docs/bridge-protocol.md, "Big uploads"): a file sent to the bridge in chunks that can stop and
// continue. Everything here is plain Kotlin over OkHttp, so a fake bridge can drive it in a JVM test; the
// foreground service and the file picker are the thin Android shell around it (UploadService.kt).

/** `bridge.bigUploads`: the largest file in bytes and the most bytes one chunk may carry. */
data class BigLimits(val max: Long, val chunk: Long)

/** What a `bridge` message says about big uploads: [limits] is null when the bridge doesn't take them. */
data class BridgeUploads(val limits: BigLimits?)

object BigUploads {
    /** Files above this go through `POST /upload/big` (when the bridge takes it); the rest keep `POST /upload`. */
    const val SMALL_MAX = MAX_UPLOAD

    /** The `bridge` message's `bigUploads`, or null when [text] isn't a `bridge` message. A bridge without the feature gives [BridgeUploads] with no limits. */
    fun limitsOf(text: String): BridgeUploads? {
        if (!text.contains("\"bridge\"")) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.optString("t") != "bridge") return null
        val o = m.optJSONObject("bridge")?.optJSONObject("bigUploads") ?: return BridgeUploads(null)
        val max = o.optLong("max", 0)
        val chunk = o.optLong("chunk", 0)
        return BridgeUploads(if (max > 0 && chunk > 0) BigLimits(max, chunk) else null)
    }
}

/** A file to send, readable from any offset, never held whole in memory. */
interface UploadSource {
    /** The size in bytes, or -1 when the provider doesn't say. */
    val size: Long
    /** A stream positioned at [offset]; the caller closes it. */
    fun open(offset: Long): InputStream
}

/** What a big upload needs to carry on after the app was killed. Holds no file content. */
data class UploadJob(
    val key: String,
    val bridge: String,
    val pane: String,
    val uri: String,
    val name: String,
    val preview: String,
    val size: Long,
    val sha256: String = "",
    /** The bridge's upload id once it started one. */
    val id: String = "",
    /** The person cancelled; the bridge hasn't confirmed it yet. */
    val cancelRequested: Boolean = false,
    /** Where the bridge put the file, once it is done; kept until the message that uses it is sent. */
    val path: String = "",
    /** The bytes the bridge last said it has: what is left can be said after a kill, before it is asked again. */
    val acked: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("key", key).put("bridge", bridge).put("pane", pane).put("uri", uri).put("name", name)
        .put("preview", preview).put("size", size).put("sha256", sha256).put("id", id).put("cancel", cancelRequested).put("path", path).put("acked", acked)

    companion object {
        fun fromJson(o: JSONObject): UploadJob? {
            val key = o.optString("key")
            val bridge = o.optString("bridge")
            if (key.isEmpty() || bridge.isEmpty()) return null
            return UploadJob(key, bridge, o.optString("pane"), o.optString("uri"), o.optString("name"), o.optString("preview"), o.optLong("size"),
                o.optString("sha256"), o.optString("id"), o.optBoolean("cancel", false), o.optString("path"), o.optLong("acked"))
        }
    }
}

/** Where unfinished uploads are remembered, so an app that was killed can offer to carry on. */
interface UploadStore {
    fun all(): List<UploadJob>
    fun save(job: UploadJob)
    fun remove(key: String)
}

class MemoryUploadStore : UploadStore {
    private val jobs = LinkedHashMap<String, UploadJob>()
    @Synchronized override fun all(): List<UploadJob> = jobs.values.toList()
    @Synchronized override fun save(job: UploadJob) { jobs[job.key] = job }
    @Synchronized override fun remove(key: String) { jobs.remove(key) }
}

/** The store in one small JSON file; written whole through a temporary file so a kill in the middle never leaves half of it. */
class FileUploadStore(private val file: java.io.File) : UploadStore {
    private val jobs = LinkedHashMap<String, UploadJob>()
    private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val a = JSONArray(file.readText())
            for (i in 0 until a.length()) a.optJSONObject(i)?.let(UploadJob::fromJson)?.let { jobs[it.key] = it }
        } catch (e: Exception) { /* none yet, or unreadable: start empty */ }
    }

    private fun write() {
        try {
            val a = JSONArray()
            jobs.values.forEach { a.put(it.toJson()) }
            val tmp = java.io.File(file.path + ".tmp")
            tmp.writeText(a.toString())
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        } catch (e: Exception) { /* the upload still runs; only the offer to resume after a kill is lost */ }
    }

    @Synchronized override fun all(): List<UploadJob> { load(); return jobs.values.toList() }
    @Synchronized override fun save(job: UploadJob) { load(); jobs[job.key] = job; write() }
    @Synchronized override fun remove(key: String) { load(); if (jobs.remove(key) != null) write() }
}

/** Whether the phone's connection is one that costs money (mobile data, a metered hotspot). */
fun interface NetworkGate { fun metered(): Boolean }

/**
 * What the default network's reports mean for uploads. Metered is passed on at once; unmetered only once it has held
 * for [settle] ms, so a Wi-Fi that flickers doesn't start anything. [NetworkGate] still has the last word.
 */
class NetworkWatch(
    private val scope: CoroutineScope,
    private val onMetered: () -> Unit,
    private val onUnmetered: () -> Unit,
    private val settle: Long = 2_000,
) {
    private var pending: kotlinx.coroutines.Job? = null

    /** The default network's capabilities as they are now. */
    @Synchronized fun changed(metered: Boolean) {
        if (metered) {
            lost()
            onMetered()
        } else if (pending?.isActive != true) pending = scope.launch { delay(settle); onUnmetered() }
    }

    /** There is no default network. */
    @Synchronized fun lost() {
        pending?.cancel()
        pending = null
    }
}

/** An answer from `/upload/big`: the HTTP status and the JSON the bridge sent. */
class Reply(val status: Int, val json: JSONObject) {
    val ok: Boolean get() = status in 200..299
    /** The bridge's own words, as it printed them. */
    val error: String get() = json.optString("error").ifEmpty { "The bridge answered $status." }
    fun long(k: String, missing: Long = -1): Long = if (json.has(k)) json.optLong(k, missing) else missing
}

/** The file couldn't be read (the provider went away, the permission was lost): not a connection problem. */
class SourceUnreadable(why: String?) : RuntimeException(why ?: "Couldn't read that file.")

/** One chunk's body, streamed from the file straight into the socket. */
private class ChunkBody(private val input: InputStream, private val len: Long, private val onBytes: (Int) -> Unit) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
    override fun contentLength() = len
    // The stream is consumed as it goes: OkHttp must never replay it by itself; the runner asks the bridge where it got to instead.
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
        val buf = ByteArray(32 * 1024)
        var left = len
        while (left > 0) {
            val n = try { input.read(buf, 0, minOf(buf.size.toLong(), left).toInt()) } catch (e: IOException) { throw SourceUnreadable(null) }
            if (n < 0) throw SourceUnreadable("The file ended early.")
            sink.write(buf, 0, n)
            left -= n
            onBytes(n)
        }
    }
}

/** The four calls of the protocol, blocking, for one bridge. */
class BigUploadApi(private val base: String, private val http: OkHttpClient) {
    @Volatile private var current: Call? = null

    /** Stops the call in flight (a chunk, even while it waits for bytes); it fails with an IOException. */
    fun abort() { current?.cancel() }

    private fun run(req: Request, track: Boolean = true): Reply {
        val call = http.newCall(req)
        if (track) current = call
        try {
            call.execute().use { r ->
                val body = r.body?.string().orEmpty()
                val json = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
                return Reply(r.code, json)
            }
        } finally {
            if (track && current === call) current = null
        }
    }

    private fun url(id: String? = null, tail: String = "") = base + "/upload/big" + tail + (if (id != null) "?id=$id" else "")

    fun start(name: String, size: Long, sha256: String, pane: String): Reply {
        val body = JSONObject().put("name", name).put("size", size)
        if (sha256.isNotEmpty()) body.put("sha256", sha256)
        if (pane.isNotEmpty()) body.put("pane", pane)
        return run(Request.Builder().url(url()).post(body.toString().toRequestBody("application/json".toMediaTypeOrNull())).build())
    }

    fun status(id: String): Reply = run(Request.Builder().url(url(id)).get().build())

    fun put(id: String, offset: Long, len: Long, data: InputStream, onBytes: (Int) -> Unit): Reply =
        run(Request.Builder().url(url(id)).header("Upload-Offset", offset.toString()).put(ChunkBody(data, len, onBytes)).build())

    fun finish(id: String): Reply = run(Request.Builder().url(url(id, "/finish")).post(ByteArray(0).toRequestBody(null)).build())

    /** Not tracked: it goes out while a chunk or the finish is still running. */
    fun delete(id: String): Reply = run(Request.Builder().url(url(id)).delete().build(), track = false)
}

enum class UploadPhase {
    Hashing, Starting, Sending, Finishing, Waiting, Paused, AskMobile, Cancelling, CancelPending, Interrupted, Unreadable, Done, Failed, Cancelled;

    /** Work is going on, so the foreground service has to run. */
    val active: Boolean get() = when (this) { Hashing, Starting, Sending, Finishing, Waiting, Cancelling -> true; else -> false }
    /** The person has to wait for it before sending the message that uses it; the other phases are held up, and don't stop a message. */
    val blocksSend: Boolean get() = when (this) { Hashing, Starting, Sending, Finishing -> true; else -> false }
    /** Nothing more will happen to it. */
    val ended: Boolean get() = this == Done || this == Failed || this == Cancelled
}

/** What one upload looks like from outside: for the chip in the chat and the notification. */
data class UploadView(
    val key: String,
    val bridge: String,
    val pane: String,
    val name: String,
    val preview: String,
    val phase: UploadPhase,
    val sent: Long,
    val total: Long,
    val rate: Long = 0,
    val note: String = "",
    val error: String = "",
    val path: String = "",
    /** The picked file can't be opened now (after a kill): it has to be picked again. */
    val needsFile: Boolean = false,
)

/**
 * One big upload. **Every change to it goes through the commands below**, each taken under one lock (`metered` only raises a flag), and at most one
 * [run] works on it at a time (the way the bridge's own upload has one place for every change): nothing else starts, stops
 * or reads the file's state, so two overlapping taps, a reconnect and a re-picked file can't make two runs share one stream.
 *
 * What each command does, by phase (`-`: nothing, it doesn't apply there):
 *
 * | phase                        | start | resume              | pause    | cancel         | allowMobile | repick        | bridgeBack |
 * |------------------------------|-------|---------------------|----------|----------------|-------------|---------------|------------|
 * | a run is going (not ending)  | -     | after a pause: again | stops it | stops it, then asks the bridge | flag only | - | - |
 * | Paused, Interrupted, Failed  | runs  | runs (if it has the file) | -  | asks the bridge | -          | runs, checked | -          |
 * | AskMobile                    | runs  | -                   | -        | asks the bridge | runs        | runs, checked | -          |
 * | Unreadable                   | runs  | -                   | -        | asks the bridge | -          | runs, checked | -          |
 * | CancelPending                | runs  | runs (asks again)   | -        | asks again     | -           | -             | asks again |
 * | Done, Cancelled              | -     | -                   | -        | -              | -           | -             | -          |
 *
 * The network has two more: `unmetered` starts a run from AskMobile only (never a paused or cancelled upload), and `metered`
 * stops the chunk under way unless mobile data was allowed.
 *
 * "Checked": the file is read again and compared with the hash taken when it was picked; a different file is refused, is
 * never sent, and the upload stays "Unreadable" (pick it again) until the right one comes.
 */
class BigUpload(
    initial: UploadJob,
    file: UploadSource?,
    private val api: BigUploadApi,
    private val store: UploadStore,
    private val net: NetworkGate,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nap: suspend (Long) -> Unit = { delay(it) },
    private val onChange: (UploadView) -> Unit,
) {
    private enum class Stop { None, Pause, Cancel }
    private enum class Kind { Pause, Cancel, Mobile, Fail, Unreadable, Restart }
    private class Halt(val kind: Kind, val text: String = "", val rehash: Boolean = false) : RuntimeException(text)

    private val lock = Any()
    // Guarded by [lock]: whether a run exists, and a resume that came while a pause was being carried out.
    private var running = false
    private var again = false

    @Volatile var job: UploadJob = initial
        private set
    /** The person allowed this upload on mobile data. */
    @Volatile var mobileOk = false
        private set
    /** The network turned metered: look before sending each further piece of the chunk under way. */
    @Volatile private var lookOut = false
    @Volatile private var stop = Stop.None
    @Volatile var phase = UploadPhase.Interrupted
        private set
    /** The picked file; null when it can't be read now (after a kill, or after the wrong one was refused). */
    @Volatile private var file: UploadSource? = file
    /** The file must be read again and compared with the hash before anything more is sent. Stays set until that has happened. */
    @Volatile private var recheck = false
    /** The comparison must find the same file (a re-picked one): a different file is refused rather than sent from the start. */
    @Volatile private var sameOnly = false
    private var sent = 0L
    private var rate = 0L
    private var note = ""
    private var error = ""
    private var path = ""
    private var offset = 0L
    private var chunk = 1L shl 20
    private var stream: InputStream? = null
    private var streamAt = -1L
    private var lastPush = 0L
    private var sampleAt = 0L
    private var sampleBytes = 0L

    fun view() = UploadView(job.key, job.bridge, job.pane, job.name, job.preview, phase, sent, job.size, rate, note, error, path, file == null)

    /** Shows the upload as just begun, before its first step runs. */
    fun queued() { sent = 0; set(UploadPhase.Hashing) }

    /** Shows an upload read back from the store after a kill: stopped, or done (its path kept until the message is sent). */
    fun restored() {
        synchronized(lock) {
            recheck = true
            offset = job.acked.coerceIn(0, job.size)
            if (job.path.isNotEmpty()) { path = job.path; sent = job.size; set(UploadPhase.Done) } else { sent = 0; set(UploadPhase.Interrupted) }
        }
    }

    // ---- the commands -------------------------------------------------------------------------------------------

    /** Begins a new upload. */
    fun start() { synchronized(lock) { launchLocked() } }

    /** Carries on a paused, interrupted or failed upload, or asks again for a cancel that wasn't confirmed. */
    fun resume() {
        synchronized(lock) {
            if (running) { if (stop == Stop.Pause) again = true; return }
            when (phase) {
                UploadPhase.Paused, UploadPhase.Interrupted, UploadPhase.Failed, UploadPhase.CancelPending -> if (file != null || job.cancelRequested) launchLocked()
                else -> {}
            }
        }
    }

    /** Pause: the bridge keeps what it has. A finish under way, or a cancel, isn't interrupted. */
    fun pause() {
        synchronized(lock) {
            if (!running || stop != Stop.None || phase == UploadPhase.Finishing || phase == UploadPhase.Cancelling) return
            stop = Stop.Pause
            api.abort()
        }
    }

    /** Cancel: stops what is under way and asks the bridge to remove the bytes. It shows as cancelled only when the bridge says so. */
    fun cancel() {
        synchronized(lock) {
            if (phase == UploadPhase.Done || phase == UploadPhase.Cancelled || (running && stop == Stop.Cancel)) return
            job = job.copy(cancelRequested = true)
            save()
            if (running) {
                stop = Stop.Cancel
                again = false
                val id = job.id
                if (phase == UploadPhase.Finishing && id.isNotEmpty()) {
                    // The bridge stops a finish between hashing and placing the file; ask it now, the finish call answers either way.
                    scope.launch(io) { try { api.delete(id) } catch (e: IOException) { /* the cancel flow asks again */ } }
                } else api.abort()
            } else launchLocked()
        }
    }

    /** The person allows this upload on mobile data. */
    fun allowMobile() {
        synchronized(lock) {
            mobileOk = true
            if (!running && phase == UploadPhase.AskMobile) launchLocked()
        }
    }

    /** The connection no longer costs money: a wait for mobile data goes on by itself. Nothing else does. */
    fun unmetered() {
        synchronized(lock) {
            lookOut = false
            if (phase != UploadPhase.AskMobile || job.cancelRequested || net.metered()) return
            if (running) again = true else launchLocked()
        }
    }

    /** The connection costs money now: a chunk already going out must not finish on it (see [bytesIn]). */
    fun metered() { lookOut = true }

    /** The file was picked again (after a kill, or after the wrong one): it will be checked against the hash before a byte goes out. */
    fun repick(src: UploadSource) {
        synchronized(lock) {
            if (running || job.cancelRequested || phase == UploadPhase.Done || phase == UploadPhase.Cancelled) return
            file = src
            recheck = true
            sameOnly = true
            launchLocked()
        }
    }

    /** The bridge is reachable again: a cancel it never confirmed is asked once more. */
    fun bridgeBack() {
        synchronized(lock) { if (!running && phase == UploadPhase.CancelPending) launchLocked() }
    }

    /** Starts the one run. [lock] is held. */
    private fun launchLocked() {
        if (running) return
        running = true
        again = false
        stop = if (job.cancelRequested) Stop.Cancel else Stop.None
        scope.launch { drive() }
    }

    private suspend fun drive() {
        try {
            run()
        } finally {
            synchronized(lock) {
                running = false
                val go = (again && (phase == UploadPhase.Paused || phase == UploadPhase.AskMobile)) || (phase == UploadPhase.AskMobile && mobileOk)
                again = false
                if (go) launchLocked()
            }
        }
    }

    // ---- the run ------------------------------------------------------------------------------------------------

    private fun push(force: Boolean) {
        val now = clock()
        if (!force && now - lastPush < 250) return
        lastPush = now
        onChange(view())
    }

    private fun set(p: UploadPhase) { phase = p; push(true) }
    private fun save() = store.save(job)

    /** The bridge has [at] bytes. Under [lock], so a cancel arriving at the same moment isn't written over. */
    private fun ack(at: Long) {
        offset = at
        sent = at
        synchronized(lock) {
            job = job.copy(acked = at)
            save()
        }
    }

    /** Throws when the run has to stop. [finishing]: the finish call, which carries no file bytes and isn't paused. */
    private fun gate(finishing: Boolean = false, free: Boolean = finishing) {
        when (stop) {
            Stop.Cancel -> throw Halt(Kind.Cancel)
            Stop.Pause -> if (!finishing) throw Halt(Kind.Pause)
            Stop.None -> {}
        }
        if (!free && !mobileOk && net.metered()) throw Halt(Kind.Mobile)
    }

    private suspend fun waitFor(ms: Long, finishing: Boolean = false) {
        var left = ms
        while (left > 0) {
            val s = minOf(250L, left)
            nap(s)
            left -= s
            gate(finishing)
        }
    }

    /** Calls the bridge; a dropped connection is waited out and tried again, for as long as the person lets it. */
    private suspend fun retrying(finishing: Boolean = false, op: () -> Reply): Reply {
        var wait = 1_000L
        var waiting: UploadPhase? = null
        while (true) {
            gate(finishing)
            try {
                val r = withContext(io) { op() }
                waiting?.let { set(it) }
                return r
            } catch (e: IOException) {
                gate(finishing)
                if (waiting == null) waiting = phase
                sent = offset
                rate = 0
                set(UploadPhase.Waiting)
                waitFor(wait, finishing)
                wait = minOf(wait * 2, 30_000L)
            }
        }
    }

    /** Works until the upload is done, paused, refused, cancelled or needs the person. Only [drive] calls it. */
    private suspend fun run() {
        error = ""
        try {
            try {
                if (stop == Stop.Cancel) throw Halt(Kind.Cancel)
                if (file == null) throw Halt(Kind.Unreadable, "That file can't be read any more. Pick it again to carry on.")
                var restarts = 0
                while (true) {
                    try {
                        prepare()
                        begin()
                        var again = 0
                        while (true) {
                            send()
                            if (finish()) return
                            if (++again > 5) throw Halt(Kind.Fail, "The bridge says the upload isn't all there, but it has every byte.")
                        }
                    } catch (h: Halt) {
                        if (h.kind != Kind.Restart || ++restarts > 3) throw h
                        note = h.text
                        dropStream()
                        // A file that changed under the upload has to be read again: the old hash is of bytes that are gone.
                        job = job.copy(id = "", sha256 = if (h.rehash) "" else job.sha256)
                        save()
                    }
                }
            } catch (h: Halt) {
                when (h.kind) {
                    Kind.Pause -> { rate = 0; set(UploadPhase.Paused) }
                    // What the bridge has, not what was in the chunk that was stopped: the question says how much is left.
                    Kind.Mobile -> { rate = 0; sent = if (job.id.isEmpty()) 0 else offset; set(UploadPhase.AskMobile) }
                    Kind.Cancel -> cancelFlow()
                    Kind.Unreadable -> lose(h.text)
                    Kind.Fail, Kind.Restart -> fail(h.text)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceUnreadable) {
            lose("Couldn't read that file. Pick it again to carry on.")
        } catch (e: SecurityException) {
            lose("Couldn't read that file. Pick it again to carry on.")
        } catch (e: IOException) {
            lose("Couldn't read that file. Pick it again to carry on.")
        } catch (e: Exception) {
            fail(e.message ?: "The upload failed.")
        } finally {
            dropStream()
        }
    }

    private fun dropStream() {
        try { stream?.close() } catch (e: IOException) { /* nothing to do */ }
        stream = null
        streamAt = -1
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Reads the whole file once, in pieces, for its SHA-256 (the bridge checks it at `finish`) and its true size. */
    private fun hashOf(src: UploadSource): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var n = 0L
        src.open(0).use { s ->
            while (true) {
                when (stop) { Stop.Cancel -> throw Halt(Kind.Cancel); Stop.Pause -> throw Halt(Kind.Pause); Stop.None -> {} }
                val r = try { s.read(buf) } catch (e: IOException) { throw SourceUnreadable(null) }
                if (r < 0) break
                md.update(buf, 0, r)
                n += r
                sent = n
                push(false)
            }
        }
        return hex(md.digest()) to n
    }

    /** Makes sure the file's hash is known, and (after a kill or a re-pick) that it is still the file that was picked. */
    private suspend fun prepare() {
        if (job.sha256.isNotEmpty() && !recheck) return
        val src = file ?: throw Halt(Kind.Unreadable, "That file can't be read any more. Pick it again to carry on.")
        sent = 0
        set(UploadPhase.Hashing)
        val (sha, bytes) = withContext(io) { hashOf(src) }
        sent = 0
        if (job.sha256.isEmpty()) {
            job = job.copy(sha256 = sha, size = bytes)
            save()
        } else if (sha != job.sha256 || bytes != job.size) {
            if (sameOnly) {
                // The wrong file: forget it, so nothing of it is ever sent, and keep requiring the check.
                synchronized(lock) { file = null; recheck = true }
                throw Halt(Kind.Unreadable, "That isn't the same file.")
            }
            note = "The file changed since it was picked, so it is being sent again from the start."
            val old = job.id
            if (old.isNotEmpty()) withContext(io) { try { api.delete(old) } catch (e: IOException) { /* the bridge removes it in a day */ } }
            job = job.copy(sha256 = sha, size = bytes, id = "")
            save()
        }
        recheck = false
        sameOnly = false
    }

    private fun applyState(r: Reply) {
        r.long("chunk").takeIf { it > 0 }?.let { chunk = it }
        ack(r.long("offset", 0).coerceIn(0, job.size))
    }

    private suspend fun begin() {
        set(UploadPhase.Starting)
        if (job.id.isNotEmpty()) {
            val r = retrying { api.status(job.id) }
            if (r.ok) { applyState(r); return }
            if (r.status != 404) throw Halt(Kind.Fail, r.error)
            note = "The bridge no longer had that upload, so it is being sent again from the start."
            job = job.copy(id = "")
            save()
        }
        val r = retrying { api.start(job.name, job.size, job.sha256, "") }
        if (!r.ok) throw Halt(Kind.Fail, r.error)
        val id = r.json.optString("id")
        if (id.isEmpty()) throw Halt(Kind.Fail, "The bridge didn't give an upload id.")
        job = job.copy(id = id)
        save()
        applyState(r)
    }

    private fun streamFor(at: Long): InputStream {
        val s = stream
        if (s != null && streamAt == at) return s
        dropStream()
        val src = file ?: throw SourceUnreadable("That file can't be read any more.")
        // A file that can't be opened is not a dropped connection: it must not be waited out and retried.
        val n = try { src.open(at) } catch (e: IOException) { throw SourceUnreadable(e.message) }
        stream = n
        streamAt = at
        return n
    }

    private fun bytesIn(at: Long, inChunk: Long, n: Int) {
        streamAt += n
        // An IOException ends the call; [retrying]'s gate then asks about mobile data.
        if (lookOut && !mobileOk && net.metered()) throw IOException("On mobile data.")
        sent = at + inChunk
        val now = clock()
        if (sampleAt == 0L) { sampleAt = now; sampleBytes = sent }
        else if (now - sampleAt >= 500) {
            val inst = (sent - sampleBytes) * 1000 / (now - sampleAt)
            rate = if (rate == 0L) inst else (rate * 7 + inst * 3) / 10
            sampleAt = now
            sampleBytes = sent
        }
        push(false)
    }

    private suspend fun resync() {
        val r = retrying { api.status(job.id) }
        if (!r.ok) throw if (r.status == 404) Halt(Kind.Restart, "The bridge no longer had that upload, so it is being sent again from the start.") else Halt(Kind.Fail, r.error)
        applyState(r)
    }

    private suspend fun send() {
        var odd = 0
        while (offset < job.size) {
            gate()
            set(UploadPhase.Sending)
            val at = offset
            val len = minOf(chunk, job.size - at)
            var inChunk = 0L
            val r = retrying { inChunk = 0; api.put(job.id, at, len, streamFor(at)) { n -> inChunk += n; bytesIn(at, inChunk, n) } }
            when {
                r.status == 200 -> {
                    val o = r.long("offset")
                    if (o <= at || o > job.size) {
                        // An answer that doesn't fit: believe the bridge's own count, not it.
                        if (++odd > 3) throw Halt(Kind.Fail, "The bridge's answers don't add up. Try again.")
                        resync()
                    } else { odd = 0; ack(o) }
                }
                r.status == 409 -> {
                    // Not where the bridge is (a chunk that got through before the link dropped, or another still being written): go on from its offset.
                    val o = r.long("offset")
                    if (o < 0 || o > job.size) throw Halt(Kind.Fail, r.error)
                    if (++odd > 20) throw Halt(Kind.Fail, r.error)
                    if (o == at) waitFor(500)
                    ack(o)
                }
                r.status == 404 -> {
                    gate()
                    throw Halt(Kind.Restart, "The bridge no longer had that upload, so it is being sent again from the start.")
                }
                r.status == 410 -> return
                r.status >= 500 -> {
                    if (++odd > 5) throw Halt(Kind.Fail, r.error)
                    waitFor(2_000)
                }
                else -> throw Halt(Kind.Fail, r.error)
            }
        }
    }

    /** `finish`: true when the file is placed; false when the bridge says bytes are missing (send on from its offset). */
    private suspend fun finish(): Boolean {
        gate(free = true)
        sent = job.size
        rate = 0
        set(UploadPhase.Finishing)
        val r = retrying(finishing = true) { api.finish(job.id) }
        when {
            r.ok -> {
                val p = r.json.optString("path")
                if (p.isEmpty()) throw Halt(Kind.Fail, "The bridge didn't say where it saved the file.")
                if (stop == Stop.Cancel) note = "It was already in place when you cancelled, so the file was kept."
                path = p
                // The path is kept (in the store too) until the message that uses it is sent: a kill in between doesn't lose it.
                job = job.copy(path = p)
                save()
                set(UploadPhase.Done)
                return true
            }
            stop == Stop.Cancel -> throw Halt(Kind.Cancel)
            r.status == 409 -> { applyState(r); return false }
            // The bytes sent are not the bytes that were hashed: the file changed while it was being sent. Read it again.
            r.status == 422 -> throw Halt(Kind.Restart, "The file changed while it was being sent, so it is being sent again from the start.", rehash = true)
            r.status == 404 -> throw Halt(Kind.Restart, "The bridge no longer had that upload, so it is being sent again from the start.")
            else -> throw Halt(Kind.Fail, r.error)
        }
    }

    private fun fail(why: String) {
        error = why
        rate = 0
        // With an upload on the bridge the person can try again or cancel it; without one there is nothing to keep.
        if (job.id.isEmpty()) store.remove(job.key) else save()
        set(UploadPhase.Failed)
    }

    /** The file can't be (or isn't) read: its own state, not a connection problem. Nothing more is sent until it is picked again and checked. */
    private fun lose(why: String) {
        synchronized(lock) { file = null; recheck = true }
        error = why
        rate = 0
        if (job.id.isEmpty()) store.remove(job.key) else save()
        set(UploadPhase.Unreadable)
    }

    /** Asks the bridge to remove the bytes, and says "cancelled" only once it has. */
    private suspend fun cancelFlow() {
        rate = 0
        job = job.copy(cancelRequested = true)
        if (job.id.isEmpty()) { store.remove(job.key); set(UploadPhase.Cancelled); return }
        save()
        set(UploadPhase.Cancelling)
        var tries = 0
        while (true) {
            try {
                val r = withContext(io) { api.delete(job.id) }
                if (r.ok) { store.remove(job.key); set(UploadPhase.Cancelled); return }
                error = r.error
            } catch (e: IOException) {
                error = "The bridge can't be reached."
            }
            if (++tries >= 3) { set(UploadPhase.CancelPending); return }
            nap(2_000)
        }
    }
}

/** The uploads of this app: they outlive the chat that started them, and are what the foreground service keeps alive. Every change to one goes through its [BigUpload] commands. */
class UploadManager(
    private val store: UploadStore,
    private val scope: CoroutineScope,
    private val net: NetworkGate,
    /** Opens a job's file again (null: it can't be read now, as after a kill). */
    private val sources: (UploadJob) -> UploadSource?,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nap: suspend (Long) -> Unit = { delay(it) },
    /** Called when work starts or stops, for the foreground service. */
    private val onActive: (Boolean) -> Unit = {},
) {
    private val apis = HashMap<String, BigUploadApi>()
    private val ups = LinkedHashMap<String, BigUpload>()
    private val flow = kotlinx.coroutines.flow.MutableStateFlow<Map<String, UploadView>>(emptyMap())
    private var active = false

    /** Some upload is at work, so the foreground service should be running. */
    val busy: Boolean get() = flow.value.values.any { it.phase.active }

    /** Every upload the app knows, by key. */
    val views: kotlinx.coroutines.flow.StateFlow<Map<String, UploadView>> = flow

    private fun changed(v: UploadView) {
        flow.update { it + (v.key to v) }
        val now = flow.value.values.any { it.phase.active }
        val was = synchronized(this) { val w = active; active = now; w }
        if (now != was) onActive(now)
    }

    private fun make(job: UploadJob, source: UploadSource?, api: BigUploadApi) = BigUpload(job, source, api, store, net, scope, io, clock, nap, ::changed)

    private fun up(key: String): BigUpload? = synchronized(this) { ups[key] }

    /** A bridge's calls. Uploads of an earlier run of the app that belong to it come back: stopped (with a Resume), or done (with their path). */
    fun register(bridge: String, api: BigUploadApi) {
        val mine = synchronized(this) { apis[bridge] = api; store.all().filter { it.bridge == bridge && !ups.containsKey(it.key) } }
        for (job in mine) {
            val u = make(job, if (job.path.isEmpty()) sources(job) else null, api)
            synchronized(this) { ups[job.key] = u }
            u.restored()
            // A cancel that was never confirmed is asked again now.
            if (job.cancelRequested) u.resume()
        }
    }

    /** Starts sending [job] ([source] is the picked file). */
    fun add(job: UploadJob, source: UploadSource, mobileOk: Boolean = false) {
        val api = synchronized(this) { apis[job.bridge] } ?: return
        val u = make(job, source, api)
        if (mobileOk) u.allowMobile()
        synchronized(this) { ups[job.key] = u }
        store.save(job)
        u.queued()
        u.start()
    }

    fun get(key: String): UploadView? = flow.value[key]

    /** The uploads of one chat that are still of interest (not cancelled). */
    fun forPane(bridge: String, pane: String): List<UploadView> = flow.value.values.filter { it.bridge == bridge && it.pane == pane && it.phase != UploadPhase.Cancelled }

    fun pause(key: String) { up(key)?.pause() }
    fun pauseAll() { synchronized(this) { ups.values.toList() }.forEach { it.pause() } }
    fun resume(key: String) { up(key)?.resume() }
    fun allowMobile(key: String) { up(key)?.allowMobile() }
    fun repick(key: String, source: UploadSource) { up(key)?.repick(source) }
    fun cancel(key: String) { up(key)?.cancel() }

    /** The phone's connection stopped costing money, or started to: every upload hears it ([NetworkWatch]). */
    fun unmetered() { synchronized(this) { ups.values.toList() }.forEach { it.unmetered() } }
    fun metered() { synchronized(this) { ups.values.toList() }.forEach { it.metered() } }

    /** [bridge] is connected again: cancels it never confirmed are asked once more. */
    fun bridgeBack(bridge: String) { synchronized(this) { ups.values.filter { it.job.bridge == bridge } }.forEach { it.bridgeBack() } }

    /** Takes a finished, failed-without-a-trace or cancelled upload off the list (and out of the store). */
    fun forget(key: String) {
        val v = flow.value[key] ?: return
        if (!v.phase.ended) return
        synchronized(this) { ups.remove(key) }
        if (v.phase != UploadPhase.Failed) store.remove(key)
        flow.update { it - key }
    }
}

/** Words for an upload, for the chip in the chat and the notification. */
object UploadText {
    fun size(b: Long): String = when {
        b >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", b / (1024.0 * 1024 * 1024))
        b >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", b / (1024.0 * 1024))
        b >= 1L shl 10 -> String.format(java.util.Locale.US, "%d KB", b shr 10)
        else -> "$b B"
    }

    fun percent(v: UploadView): Int = if (v.total <= 0) 0 else minOf(100L, v.sent * 100 / v.total).toInt()

    fun line(v: UploadView): String = when (v.phase) {
        UploadPhase.Hashing -> "Reading the file… ${percent(v)}%"
        UploadPhase.Starting -> "Starting…"
        UploadPhase.Sending -> "${size(v.sent)} of ${size(v.total)}" + if (v.rate > 0) " · ${size(v.rate)}/s" else ""
        UploadPhase.Finishing -> "The bridge is putting the file together…"
        UploadPhase.Waiting -> "No connection at ${size(v.sent)} of ${size(v.total)}. Waiting to carry on…"
        UploadPhase.Paused -> "Paused at ${size(v.sent)} of ${size(v.total)}"
        UploadPhase.AskMobile -> if (v.total > 0 && v.sent >= v.total) "On mobile data. Every byte is there: finish it anyway?" else "On mobile data. Send ${size(maxOf(0, v.total - v.sent))} anyway?"
        UploadPhase.Cancelling -> "Cancelling… waiting for the bridge to confirm"
        UploadPhase.CancelPending -> "Not cancelled yet: the bridge can't be reached. It asks again when it is back."
        UploadPhase.Interrupted -> "Stopped when the app closed. Resume?"
        UploadPhase.Unreadable -> v.error.ifEmpty { "That file can't be read any more." }
        UploadPhase.Done -> "Sent"
        UploadPhase.Failed -> v.error.ifEmpty { "Failed" }
        UploadPhase.Cancelled -> "Cancelled"
    } + if (v.note.isNotEmpty() && v.phase != UploadPhase.Done) "\n${v.note}" else ""

    /** A line for the one notification of the service: what is going on, summed up. */
    fun notification(views: Collection<UploadView>): Pair<String, String> {
        val active = views.filter { it.phase.active }
        if (active.isEmpty()) return "Uploads" to ""
        if (active.size == 1) {
            val v = active[0]
            return "Sending ${v.name}" to line(v).substringBefore('\n')
        }
        val total = active.sumOf { it.total }
        val sent = active.sumOf { it.sent }
        return "Sending ${active.size} files" to "${size(sent)} of ${size(total)}"
    }
}
