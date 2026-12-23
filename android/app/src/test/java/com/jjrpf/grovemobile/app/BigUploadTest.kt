package com.jjrpf.grovemobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.EmptyCoroutineContext

// Big uploads (docs/bridge-protocol.md, "Big uploads") against a fake bridge that keeps the protocol's rules:
// a chunk is written only at the bridge's own offset, `finish` checks the size and the SHA-256. No sockets, no real files; made-up values.

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
private fun bytes(n: Int, salt: Int = 0) = ByteArray(n) { (it * 31 + 7 + salt).toByte() }

private class BytesSource(val data: ByteArray) : UploadSource {
    override val size: Long get() = data.size.toLong()
    override fun open(offset: Long): InputStream = ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
}

/** The bridge, in memory. [hook] may answer a call itself (or throw an IOException, a dropped connection) before the bridge does. */
private class FakeBridge(val chunk: Int = 64 * 1024, val max: Long = 1L shl 30) : Interceptor {
    class Up(val id: String, val name: String, val size: Long, val sha: String) {
        val data = ByteArrayOutputStream()
        var path = ""
    }
    val ups = LinkedHashMap<String, Up>()
    val calls = ArrayList<String>()
    val deleted = ArrayList<String>()
    var puts = 0
    var hook: ((String, Request) -> Pair<Int, String>?)? = null
    /** For the nth chunk: how many of its bytes get through before the connection drops (null: all of them, no drop). */
    var drop: (Int) -> Int? = { null }
    /** For the nth chunk: answer 200 with a wrong offset. */
    var lie: (Int) -> Boolean = { false }
    private var next = 1

    private fun reply(req: Request, code: Int, body: String) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fake")
        .body(body.toResponseBody("application/json".toMediaTypeOrNull())).build()

    private fun err(code: Int, text: String, extra: String = "") = code to JSONObject().put("error", text).toString().let { if (extra.isEmpty()) it else it.dropLast(1) + "," + extra + "}" }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val id = req.url.queryParameter("id").orEmpty()
        val label = when {
            req.url.encodedPath.endsWith("/finish") -> "finish"
            req.method == "POST" -> "start"
            req.method == "GET" -> "status"
            req.method == "PUT" -> "put"
            else -> "delete"
        }
        calls.add(label)
        hook?.invoke(label, req)?.let { return reply(req, it.first, it.second) }
        val (code, body) = when (label) {
            "start" -> {
                val j = JSONObject(okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                if (j.getLong("size") > max) err(413, "That file is over 1 GiB.")
                else {
                    val up = Up("%032x".format(next++), j.getString("name"), j.getLong("size"), j.optString("sha256"))
                    ups[up.id] = up
                    200 to JSONObject().put("id", up.id).put("name", up.name).put("size", up.size).put("offset", 0).put("chunk", chunk).put("done", false).toString()
                }
            }
            "status" -> ups[id]?.let { 200 to JSONObject().put("id", id).put("offset", it.data.size()).put("chunk", chunk).put("size", it.size).put("done", false).toString() }
                ?: err(404, "No such upload (it may have expired).")
            "put" -> {
                val up = ups[id]
                if (up == null) err(404, "No such upload (it may have expired).")
                else {
                    val off = req.header("Upload-Offset")!!.toLong()
                    val data = okio.Buffer().also { req.body!!.writeTo(it) }.readByteArray()
                    puts++
                    val keep = drop(puts)
                    if (keep != null) {
                        if (off == up.data.size().toLong()) up.data.write(data, 0, minOf(keep, data.size))
                        throw IOException("connection reset")
                    }
                    if (off != up.data.size().toLong()) err(409, "That chunk doesn't start where the upload is.", "\"offset\":" + up.data.size())
                    else {
                        up.data.write(data)
                        200 to JSONObject().put("offset", if (lie(puts)) 0 else up.data.size()).toString()
                    }
                }
            }
            "finish" -> {
                val up = ups[id]
                if (up == null) err(404, "No such upload (it may have expired).")
                else if (up.data.size().toLong() != up.size) err(409, "That upload isn't all there yet.", "\"offset\":" + up.data.size())
                else if (up.sha.isNotEmpty() && up.sha != sha(up.data.toByteArray())) { ups.remove(id); err(422, "That file's SHA-256 isn't the one it was started with.") }
                else {
                    up.path = "/uploads/20261201-ab12-" + up.name
                    200 to JSONObject().put("path", up.path).put("name", up.name).put("bytes", up.size).put("image", false).toString()
                }
            }
            // A file already placed is kept: a cancel that came too late doesn't take it back.
            else -> { if (ups[id]?.path.isNullOrEmpty()) ups.remove(id); deleted.add(id); 200 to """{"ok":true}""" }
        }
        return reply(req, code, body)
    }

    /** The file the bridge placed, if it did. */
    fun placed(): ByteArray? = ups.values.firstOrNull { it.path.isNotEmpty() }?.data?.toByteArray()
}

private class Rig(scope: TestScope, val data: ByteArray = bytes(300_000), val bridge: FakeBridge = FakeBridge(), val store: MemoryUploadStore = MemoryUploadStore(), var metered: Boolean = false) {
    val api = BigUploadApi("https://bridge.example", OkHttpClient.Builder().addInterceptor(bridge).build())
    val views = ArrayList<UploadView>()
    val napped = ArrayList<Long>()
    private val scope = scope
    fun job(key: String = "k1") = UploadJob(key, "b1", "w1:p1", "content://picked/1", "big.bin", "", data.size.toLong())
    fun upload(job: UploadJob = job(), source: UploadSource? = BytesSource(data)) =
        BigUpload(job, source, api, store, { metered }, scope, EmptyCoroutineContext, nap = { napped.add(it) }, onChange = { views.add(it) })
    val last get() = views.last()
}

@OptIn(ExperimentalCoroutinesApi::class)
class BigUploadTest {
    @Test fun `a file goes up in chunks, is checked, and is forgotten once placed`() = runTest {
        val r = Rig(this)
        val u = r.upload()
        r.store.save(r.job())
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals("/uploads/20261201-ab12-big.bin", r.last.path)
        assertArrayEquals(r.data, r.bridge.placed())
        assertEquals(5, r.bridge.puts) // 300,000 bytes in chunks of 65,536
        assertTrue(r.store.all().isEmpty())
        // How far it got is shown on the way, never past the whole.
        val sent = r.views.filter { it.phase == UploadPhase.Sending }.map { it.sent }
        assertTrue(sent.isNotEmpty() && sent == sent.sorted() && sent.all { it <= 300_000 })
        assertTrue(r.views.any { it.phase == UploadPhase.Hashing })
    }

    @Test fun `a connection that drops in the middle of a chunk goes on from what the bridge kept`() = runTest {
        val r = Rig(this)
        r.bridge.drop = { n -> if (n == 2) 10_000 else null }
        val u = r.upload()
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
        assertTrue(r.views.any { it.phase == UploadPhase.Waiting }) // it said so while the link was down
        assertTrue(r.napped.isNotEmpty())
    }

    @Test fun `a bridge that restarted and an app that was killed carry on from the bridge's own count`() = runTest {
        val r = Rig(this)
        lateinit var first: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 2) { first.pause(); null } else null }
        first = r.upload()
        first.run()
        assertEquals(UploadPhase.Paused, r.last.phase)
        val job = r.store.all().single()
        assertTrue(job.id.isNotEmpty())
        assertTrue(r.last.sent in 1 until 300_000)
        // The app starts again: the job is read back, the file checked, and the bridge asked how far it got.
        r.bridge.hook = null
        val again = r.upload(job)
        again.run(verify = true)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
        assertEquals(1, r.bridge.ups.size) // one upload, not two
        assertTrue(r.bridge.calls.count { it == "start" } == 1 && r.bridge.calls.contains("status"))
    }

    @Test fun `an upload the bridge forgot is sent again from the start and says so`() = runTest {
        val r = Rig(this)
        val sum = sha(r.data)
        val u = r.upload(r.job().copy(sha256 = sum, id = "0".repeat(32)))
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("sent again"))
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a wrong offset answer is checked against the bridge, not believed`() = runTest {
        val r = Rig(this)
        r.bridge.lie = { n -> n == 2 }
        r.upload().run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a chunk that arrives out of place is answered with the bridge's offset and resent from there`() = runTest {
        val r = Rig(this)
        // The first chunk got through but its answer was lost: the repeat is refused with the bridge's offset (409), and the upload goes on from it.
        r.bridge.drop = { n -> if (n == 1) Int.MAX_VALUE else null }
        r.upload().run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a file over the bridge's limit is refused with the bridge's words`() = runTest {
        val r = Rig(this, bridge = FakeBridge(max = 1_000))
        r.upload().run()
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertEquals("That file is over 1 GiB.", r.last.error)
        assertTrue(r.store.all().isEmpty()) // nothing on the bridge, nothing to keep
        assertEquals(0, r.bridge.puts)
    }

    @Test fun `a full disk is a refusal shown as it was, and a retry is possible`() = runTest {
        val r = Rig(this)
        var full = true
        r.bridge.hook = { label, _ -> if (label == "start" && full) 507 to """{"error":"Not enough free disk space for that file."}""" else null }
        val u = r.upload()
        u.run()
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertEquals("Not enough free disk space for that file.", r.last.error)
        full = false
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
    }

    @Test fun `cancel during a chunk is confirmed by the bridge before it shows as cancelled`() = runTest {
        val r = Rig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.cancel(); throw IOException("Canceled") } else null }
        u = r.upload()
        r.store.save(r.job())
        u.run()
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertTrue(r.views.any { it.phase == UploadPhase.Cancelling }) // not "cancelled" until the bridge said so
        assertEquals(1, r.bridge.deleted.size)
        assertTrue(r.bridge.ups.isEmpty())
        assertTrue(r.store.all().isEmpty())
        assertNull(r.bridge.placed())
    }

    @Test fun `a cancel the bridge hasn't confirmed stays pending and is asked again later`() = runTest {
        val r = Rig(this)
        lateinit var u: BigUpload
        var reachable = false
        r.bridge.hook = { label, _ ->
            if (label == "put" && r.bridge.puts == 1) { u.cancel(); throw IOException("Canceled") }
            else if (label == "delete" && !reachable) throw IOException("no route")
            else null
        }
        u = r.upload()
        r.store.save(r.job())
        u.run()
        assertEquals(UploadPhase.CancelPending, r.last.phase)
        assertFalse(r.views.any { it.phase == UploadPhase.Cancelled })
        val job = r.store.all().single()
        assertTrue(job.cancelRequested)
        // Later the bridge is back: the saved job goes straight to the cancel.
        reachable = true
        r.upload(job).run()
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertTrue(r.store.all().isEmpty())
        assertEquals(1, r.bridge.deleted.size)
    }

    @Test fun `cancel during the finish asks the bridge to stop it, and a finish that already placed the file keeps it`() = runTest {
        // The bridge stops the finish: it answers 404 to it, and the cancel is confirmed.
        val a = Rig(this)
        lateinit var ua: BigUpload
        a.bridge.hook = { label, _ -> if (label == "finish") { ua.cancel(); 404 to """{"error":"No such upload (it may have expired)."}""" } else null }
        ua = a.upload()
        ua.run()
        assertEquals(UploadPhase.Cancelled, a.last.phase)
        assertNull(a.bridge.placed())

        // The file was already placed when the cancel came: it stays, and the person is told.
        val b = Rig(this)
        lateinit var ub: BigUpload
        b.bridge.hook = { label, _ -> if (label == "finish") { ub.cancel(); null } else null }
        ub = b.upload()
        ub.run()
        assertEquals(UploadPhase.Done, b.last.phase)
        assertTrue(b.last.note.contains("kept"))
        assertArrayEquals(b.data, b.bridge.placed())
    }

    @Test fun `a file that changed since it was picked starts over, and the old upload is removed`() = runTest {
        val r = Rig(this)
        // An earlier run began an upload of the old bytes.
        val old = bytes(300_000, salt = 5)
        val oldRig = Rig(this, old, r.bridge)
        lateinit var first: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { first.pause(); null } else null }
        first = oldRig.upload()
        first.run()
        val job = oldRig.store.all().single()
        r.bridge.hook = null
        // The file on the phone is now different (same size, other bytes).
        val u = r.upload(job)
        u.run(verify = true)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("changed"))
        assertArrayEquals(r.data, r.bridge.placed())
        assertTrue(r.bridge.deleted.contains(job.id))
    }

    @Test fun `a different file picked again after a kill is refused`() = runTest {
        val r = Rig(this)
        val job = r.job().copy(sha256 = sha(bytes(300_000, salt = 9)), id = "1".repeat(32))
        r.upload(job).run(verify = true, same = true)
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertEquals("That isn't the same file.", r.last.error)
        assertEquals(0, r.bridge.puts)
    }

    @Test fun `a file that changed while it was sent is refused by the bridge and sent again`() = runTest {
        val r = Rig(this)
        // The bridge was started with a hash that no longer matches what was sent.
        var starts = 0
        r.bridge.hook = { label, req ->
            if (label == "start" && starts++ == 0) {
                val j = JSONObject(okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8()).put("sha256", "f".repeat(64))
                // Pass the doctored start to the bridge's own logic by answering as it would.
                val up = FakeBridge.Up("%032x".format(99), j.getString("name"), j.getLong("size"), j.getString("sha256"))
                r.bridge.ups[up.id] = up
                200 to JSONObject().put("id", up.id).put("offset", 0).put("chunk", r.bridge.chunk).toString()
            } else null
        }
        r.upload().run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("changed while"))
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a large upload on mobile data asks first, and goes on once it is allowed`() = runTest {
        val r = Rig(this, metered = true)
        val u = r.upload()
        u.run()
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertEquals(0, r.bridge.calls.count { it == "start" })
        u.mobileOk = true
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
    }

    @Test fun `going from Wi-Fi to mobile data in the middle stops at the next chunk and asks`() = runTest {
        val r = Rig(this)
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 2) { r.metered = true; null } else null }
        val u = r.upload()
        u.run()
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertTrue(r.bridge.ups.values.single().data.size() in 1 until 300_000)
        u.mobileOk = true
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `pause keeps what the bridge has and resume carries on`() = runTest {
        val r = Rig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.pause(); null } else null }
        u = r.upload()
        u.run()
        assertEquals(UploadPhase.Paused, r.last.phase)
        val at = r.last.sent
        assertTrue(at > 0)
        r.bridge.hook = null
        u.run()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "start" })
    }

    @Test fun `a file that can't be read any more says so and offers to pick it again`() = runTest {
        val r = Rig(this)
        val u = r.upload(r.job().copy(sha256 = "a".repeat(64), id = "2".repeat(32)), source = null)
        u.interrupted()
        assertTrue(r.last.needsFile)
        u.run()
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertTrue(r.last.error.contains("Pick it again"))
    }

    @Test fun `the manager restores what a kill interrupted, and asks again for a cancel nobody confirmed`() = runTest {
        val r = Rig(this)
        r.store.save(r.job("k1").copy(sha256 = sha(r.data), id = "3".repeat(32)))
        r.store.save(r.job("k2").copy(id = "4".repeat(32), cancelRequested = true))
        r.bridge.ups["4".repeat(32)] = FakeBridge.Up("4".repeat(32), "x", 10, "")
        val m = UploadManager(r.store, this, { false }, { null }, EmptyCoroutineContext, nap = {})
        m.register("b1", r.api)
        testScheduler.advanceUntilIdle()
        assertEquals(UploadPhase.Interrupted, m.get("k1")?.phase)
        assertTrue(m.get("k1")!!.needsFile)
        assertEquals(UploadPhase.Cancelled, m.get("k2")?.phase)
        assertEquals(listOf("4".repeat(32)), r.bridge.deleted)
        assertEquals(listOf("k1"), r.store.all().map { it.key })
        assertEquals(1, m.forPane("b1", "w1:p1").size)
    }

    @Test fun `the manager tells the service when work starts and when it is over`() = runTest {
        val r = Rig(this)
        val on = ArrayList<Boolean>()
        val m = UploadManager(r.store, this, { false }, { null }, EmptyCoroutineContext, nap = {}, onActive = { on.add(it) })
        m.register("b1", r.api)
        m.add(r.job(), BytesSource(r.data))
        testScheduler.advanceUntilIdle()
        assertEquals(UploadPhase.Done, m.get("k1")?.phase)
        assertEquals(listOf(true, false), on)
        m.forget("k1")
        assertNull(m.get("k1"))
    }

    @Test fun `what the bridge says about big uploads is read, and a bridge without them gives none`() {
        val with = BigUploads.limitsOf("""{"t":"bridge","bridge":{"protocol":1,"bigUploads":{"max":1073741824,"chunk":8388608}}}""")
        assertEquals(BigLimits(1073741824L, 8388608L), with?.limits)
        assertNull(BigUploads.limitsOf("""{"t":"bridge","bridge":{"protocol":1}}""")?.limits)
        assertNotNull(BigUploads.limitsOf("""{"t":"bridge","bridge":{"protocol":1}}"""))
        assertNull(BigUploads.limitsOf("""{"t":"session","note":"bridge"}"""))
        assertNull(BigUploads.limitsOf("not json with \"bridge\""))
    }

    @Test fun `the words for an upload`() {
        val v = UploadView("k", "b", "p", "big.bin", "", UploadPhase.Sending, 12L shl 20, 400L shl 20, rate = 4L shl 20)
        assertEquals("12.0 MB of 400.0 MB · 4.0 MB/s", UploadText.line(v))
        assertEquals(3, UploadText.percent(v))
        assertTrue(UploadText.line(v.copy(phase = UploadPhase.Waiting)).startsWith("No connection"))
        assertTrue(UploadText.line(v.copy(phase = UploadPhase.CancelPending)).contains("Not cancelled yet"))
        assertEquals("Sending big.bin", UploadText.notification(listOf(v)).first)
    }

    // The chat: a bridge with the feature takes a big file, one without keeps today's limit and message.

    private fun chat(scope: TestScope, big: BigLimits?, manager: UploadManager?): ChatController {
        val c = ChatController(Bridge("b1", "test", "https://bridge.example"), OkHttpClient(), scope, io = EmptyCoroutineContext, send = { true })
        c.bigLimits = big
        c.uploads = manager
        c.open("w1:p1")
        return c
    }

    private class Huge(override val size: Long) : UploadSource {
        override fun open(offset: Long): InputStream = throw AssertionError("a file this size is never read whole")
    }

    @Test fun `a bridge without big uploads keeps the 25 MB limit and its message, and never reads the file`() = runTest {
        val c = chat(this, null, null)
        c.attachPicked("big.bin", "", "content://picked/1", Huge(30L shl 20))
        val a = c.attachments.value.single()
        assertEquals(Attachment.State.Failed, a.state)
        assertEquals("That file is too large (25 MB max).", a.error)
    }

    @Test fun `a file over the bridge's own limit is refused before anything is sent`() = runTest {
        val r = Rig(this)
        val m = UploadManager(r.store, this, { false }, { null }, EmptyCoroutineContext, nap = {})
        m.register("b1", r.api)
        val c = chat(this, BigLimits(100L shl 20, 8 shl 20), m)
        c.attachPicked("big.bin", "", "content://picked/1", Huge(200L shl 20))
        assertEquals("That file is over 100.0 MB.", c.attachments.value.single().error)
        assertEquals(0, r.bridge.calls.size)
    }

    @Test fun `with the feature a big file becomes an attachment that follows the upload, and can't be sent until it is done`() = runTest {
        val r = Rig(this)
        lateinit var m: UploadManager
        // The first chunk is on its way when the person pauses: it stays an attachment that can't be sent yet.
        r.bridge.hook = { label, _ -> if (label == "put") { m.pause(m.views.value.keys.first()); null } else null }
        m = UploadManager(r.store, this, { false }, { null }, EmptyCoroutineContext, nap = {})
        m.register("b1", r.api)
        val c = chat(this, BigLimits(1L shl 30, 64 * 1024), m)
        // Not really 30 MB: the source says so; the bytes behind it are the test's.
        val src = object : UploadSource {
            override val size = 30L shl 20
            override fun open(offset: Long): InputStream = object : InputStream() {
                var left = size - offset
                override fun read(): Int = if (left-- > 0) 7 else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int { if (left <= 0) return -1; val n = minOf(len.toLong(), left).toInt(); java.util.Arrays.fill(b, off, off + n, 7); left -= n; return n }
            }
        }
        c.attachPicked("big.bin", "", "content://picked/1", src)
        testScheduler.runCurrent()
        val a = c.attachments.value.single()
        assertEquals(Attachment.State.Uploading, a.state)
        assertNotNull(a.upload)
        assertFalse(c.submit("look at this", "claude")) // still uploading: nothing is sent
        c.removeAttachment(a.id) // cancel: it goes from the list once the bridge has confirmed
        testScheduler.advanceUntilIdle()
        assertTrue(c.attachments.value.isEmpty())
        assertEquals(1, r.bridge.deleted.size)
    }

    @Test fun `an upload that went on while the chat was closed is back in the list when it is opened again`() = runTest {
        val r = Rig(this)
        val m = UploadManager(r.store, this, { false }, { null }, EmptyCoroutineContext, nap = {})
        m.register("b1", r.api)
        r.store.save(r.job().copy(sha256 = sha(r.data), id = "5".repeat(32)))
        m.register("b1", r.api) // as after a kill: read back from the store
        val c = chat(this, BigLimits(1L shl 30, 64 * 1024), m)
        testScheduler.runCurrent()
        val a = c.attachments.value.single()
        assertEquals("big.bin", a.name)
        assertTrue(a.upload!!.needsFile)
    }
}
