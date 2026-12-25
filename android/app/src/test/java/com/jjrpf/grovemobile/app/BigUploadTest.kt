@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.jjrpf.grovemobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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

private fun bigSha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
private fun bigBytes(n: Int, salt: Int = 0) = ByteArray(n) { (it * 31 + 7 + salt).toByte() }

private class BigBytes(val data: ByteArray) : UploadSource {
    override val size: Long get() = data.size.toLong()
    override fun open(offset: Long): InputStream = ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
}

/** The bridge, in memory. [hook] may answer a call itself (or throw an IOException, a dropped connection) before the bridge does. */
private class BigBridge(val chunk: Int = 64 * 1024, val max: Long = 1L shl 30) : Interceptor {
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
                else if (up.sha.isNotEmpty() && up.sha != bigSha(up.data.toByteArray())) { ups.remove(id); err(422, "That file's SHA-256 isn't the one it was started with.") }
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

private class BigRig(scope: TestScope, val data: ByteArray = bigBytes(300_000), val bridge: BigBridge = BigBridge(), val store: MemoryUploadStore = MemoryUploadStore(), var metered: Boolean = false) {
    val api = BigUploadApi("https://bridge.example", OkHttpClient.Builder().addInterceptor(bridge).build())
    val views = ArrayList<UploadView>()
    val napped = ArrayList<Long>()
    val scope = scope
    var onView: (UploadView) -> Unit = {}
    fun idle() { scope.testScheduler.advanceUntilIdle(); scope.testScheduler.runCurrent(); scope.testScheduler.advanceUntilIdle() }
    fun job(key: String = "k1") = UploadJob(key, "b1", "w1:p1", "content://picked/1", "big.bin", "", data.size.toLong())
    fun upload(job: UploadJob = job(), source: UploadSource? = BigBytes(data)): BigUpload =
        BigUpload(job, source, api, store, { metered }, scope, EmptyCoroutineContext, nap = { napped.add(it) }, onChange = { views.add(it); onView(it) })
    val last get() = views.last()
}


private class FlipSource(val a: ByteArray, val b: ByteArray) : UploadSource {
    var opens = 0
    override val size: Long get() = a.size.toLong()
    // The first read (the hash) sees one file, every later read another: the file changed under the upload.
    override fun open(offset: Long): InputStream { val d = if (opens++ == 0) a else b; return ByteArrayInputStream(d, offset.toInt(), d.size - offset.toInt()) }
}

private class GoneSource(val data: ByteArray) : UploadSource {
    var opens = 0
    override val size: Long get() = data.size.toLong()
    override fun open(offset: Long): InputStream { if (opens++ >= 1) throw IOException("gone"); return ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt()) }
}

/** A file of [size] bytes that never exists in memory. */
private class FillSource(override val size: Long) : UploadSource {
    override fun open(offset: Long): InputStream = object : InputStream() {
        var left = size - offset
        override fun read(): Int = if (left-- > 0) 7 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (left <= 0) return -1; val n = minOf(len.toLong(), left).toInt(); java.util.Arrays.fill(b, off, off + n, 7); left -= n; return n }
    }
}

private const val ID1 = "11111111111111111111111111111111"

class BigUploadTest {
    private fun go(r: BigRig, u: BigUpload) { u.start(); r.idle() }
    private fun mgr(r: BigRig, onActive: (Boolean) -> Unit = {}) = UploadManager(r.store, r.scope, { false }, { null }, EmptyCoroutineContext, nap = {}, onActive = onActive)
    /** An upload an earlier run began (the bridge has it, the store has its job), as after a kill. */
    private fun began(r: BigRig, id: String = ID1): UploadJob {
        r.bridge.ups[id] = BigBridge.Up(id, "big.bin", r.data.size.toLong(), bigSha(r.data))
        val j = r.job().copy(sha256 = bigSha(r.data), id = id)
        r.store.save(j)
        return j
    }

    @Test fun `a file goes up in chunks, is checked, and its path is kept until the message that uses it is sent`() = runTest {
        val r = BigRig(this)
        val u = r.upload()
        r.store.save(r.job())
        go(r, u)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals("/uploads/20261201-ab12-big.bin", r.last.path)
        assertArrayEquals(r.data, r.bridge.placed())
        assertEquals(5, r.bridge.puts) // 300,000 bytes in chunks of 65,536
        assertEquals("/uploads/20261201-ab12-big.bin", r.store.all().single().path) // a kill now doesn't lose it
        val sent = r.views.filter { it.phase == UploadPhase.Sending }.map { it.sent }
        assertTrue(sent.isNotEmpty() && sent == sent.sorted() && sent.all { it <= 300_000 })
        assertTrue(r.views.any { it.phase == UploadPhase.Hashing })
    }

    @Test fun `a connection that drops in the middle of a chunk goes on from what the bridge kept`() = runTest {
        val r = BigRig(this)
        r.bridge.drop = { n -> if (n == 2) 10_000 else null }
        go(r, r.upload())
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
        assertTrue(r.views.any { it.phase == UploadPhase.Waiting })
        assertTrue(r.napped.isNotEmpty())
    }

    @Test fun `a paused upload carries on after the app was killed, from the bridge's own count`() = runTest {
        val r = BigRig(this)
        lateinit var first: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 2) { first.pause(); null } else null }
        first = r.upload()
        go(r, first)
        assertEquals(UploadPhase.Paused, r.last.phase)
        val job = r.store.all().single()
        assertTrue(job.id.isNotEmpty())
        r.bridge.hook = null
        val again = r.upload(job)
        again.restored()
        assertEquals(UploadPhase.Interrupted, r.last.phase)
        again.resume()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
        assertEquals(1, r.bridge.ups.size)
        assertTrue(r.bridge.calls.count { it == "start" } == 1 && r.bridge.calls.contains("status"))
    }

    @Test fun `an upload the bridge forgot is sent again from the start and says so`() = runTest {
        val r = BigRig(this)
        val u = r.upload(r.job().copy(sha256 = bigSha(r.data), id = "0".repeat(32)))
        go(r, u)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("sent again"))
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a wrong offset answer is checked against the bridge, not believed`() = runTest {
        val r = BigRig(this)
        r.bridge.lie = { n -> n == 2 }
        go(r, r.upload())
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a chunk that got through before the link dropped is answered with the bridge's offset and not sent twice`() = runTest {
        val r = BigRig(this)
        r.bridge.drop = { n -> if (n == 1) Int.MAX_VALUE else null }
        go(r, r.upload())
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a file over the bridge's limit is refused with the bridge's words`() = runTest {
        val r = BigRig(this, bridge = BigBridge(max = 1_000))
        go(r, r.upload())
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertEquals("That file is over 1 GiB.", r.last.error)
        assertTrue(r.store.all().isEmpty())
        assertEquals(0, r.bridge.puts)
    }

    @Test fun `a full disk is a refusal shown as it was, and a retry is possible`() = runTest {
        val r = BigRig(this)
        var full = true
        r.bridge.hook = { label, _ -> if (label == "start" && full) 507 to """{"error":"Not enough free disk space for that file."}""" else null }
        val u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Failed, r.last.phase)
        assertEquals("Not enough free disk space for that file.", r.last.error)
        full = false
        u.resume()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
    }

    @Test fun `cancel during a chunk is confirmed by the bridge before it shows as cancelled`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.cancel(); throw IOException("Canceled") } else null }
        u = r.upload()
        r.store.save(r.job())
        go(r, u)
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertTrue(r.views.any { it.phase == UploadPhase.Cancelling })
        assertEquals(1, r.bridge.deleted.size)
        assertTrue(r.bridge.ups.isEmpty())
        assertTrue(r.store.all().isEmpty())
        assertNull(r.bridge.placed())
    }

    @Test fun `a cancel the bridge hasn't confirmed stays pending, and is asked again when the bridge is back`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        var reachable = false
        r.bridge.hook = { label, _ ->
            if (label == "put" && r.bridge.puts == 1) { u.cancel(); throw IOException("Canceled") }
            else if (label == "delete" && !reachable) throw IOException("no route")
            else null
        }
        u = r.upload()
        r.store.save(r.job())
        go(r, u)
        assertEquals(UploadPhase.CancelPending, r.last.phase)
        assertFalse(r.views.any { it.phase == UploadPhase.Cancelled })
        assertTrue(r.store.all().single().cancelRequested)
        u.bridgeBack() // the bridge is still away: asked again, still pending
        r.idle()
        assertEquals(UploadPhase.CancelPending, r.last.phase)
        reachable = true
        u.bridgeBack()
        r.idle()
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertTrue(r.store.all().isEmpty())
        assertEquals(1, r.bridge.deleted.size)
    }

    @Test fun `cancel during the finish asks the bridge to stop it, and a finish that already placed the file keeps it`() = runTest {
        val a = BigRig(this)
        lateinit var ua: BigUpload
        a.bridge.hook = { label, _ -> if (label == "finish") { ua.cancel(); 404 to """{"error":"No such upload (it may have expired)."}""" } else null }
        ua = a.upload()
        go(a, ua)
        assertEquals(UploadPhase.Cancelled, a.last.phase)
        assertNull(a.bridge.placed())

        val b = BigRig(this)
        lateinit var ub: BigUpload
        b.bridge.hook = { label, _ -> if (label == "finish") { ub.cancel(); null } else null }
        ub = b.upload()
        go(b, ub)
        assertEquals(UploadPhase.Done, b.last.phase)
        assertTrue(b.last.note.contains("kept"))
        assertArrayEquals(b.data, b.bridge.placed())
    }

    @Test fun `a file that changed since it was picked starts over, and the old upload is removed`() = runTest {
        val r = BigRig(this)
        val old = bigBytes(300_000, salt = 5)
        val oldRig = BigRig(this, old, r.bridge)
        lateinit var first: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { first.pause(); null } else null }
        first = oldRig.upload()
        go(oldRig, first)
        val job = oldRig.store.all().single()
        r.bridge.hook = null
        val u = r.upload(job) // the file on the phone is now different (same size, other bytes)
        u.restored()
        u.resume()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("changed"))
        assertArrayEquals(r.data, r.bridge.placed())
        assertTrue(r.bridge.deleted.contains(job.id))
    }

    @Test fun `a file that changes while it is being sent is read again and sent whole, not retried against the old hash`() = runTest {
        val a = bigBytes(300_000)
        val b = bigBytes(300_000, salt = 3)
        val r = BigRig(this, b)
        val src = FlipSource(a, b)
        go(r, r.upload(source = src))
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.last.note.contains("changed while"))
        assertArrayEquals(b, r.bridge.placed()) // the bytes that are there now, checked against their own hash
        assertEquals(2, r.bridge.calls.count { it == "start" })
        assertEquals(2, r.bridge.calls.count { it == "finish" }) // one refused (422), one accepted: not a loop
    }

    @Test fun `a wrong file picked again is refused and never sent, and a try again doesn't send it either`() = runTest {
        val r = BigRig(this)
        val job = began(r)
        val u = r.upload(job, source = null)
        u.restored()
        u.repick(BigBytes(bigBytes(300_000, salt = 9)))
        r.idle()
        assertEquals(UploadPhase.Unreadable, r.last.phase)
        assertEquals("That isn't the same file.", r.last.error)
        assertTrue(r.last.needsFile) // the card offers "Pick the file again"
        assertTrue(r.bridge.calls.isEmpty())
        u.resume() // nothing to resume with
        r.idle()
        assertEquals(UploadPhase.Unreadable, r.last.phase)
        assertTrue(r.bridge.calls.isEmpty())
        u.repick(BigBytes(r.data))
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `a file that can't be opened in the middle is its own state, not a lost connection`() = runTest {
        val r = BigRig(this)
        go(r, r.upload(source = GoneSource(r.data)))
        assertEquals(UploadPhase.Unreadable, r.last.phase)
        assertFalse(r.views.any { it.phase == UploadPhase.Waiting })
        assertTrue(r.last.error.contains("Pick it again"))
        assertTrue(r.last.needsFile)
        assertTrue(r.napped.isEmpty()) // it didn't wait and retry
    }

    @Test fun `a large upload on mobile data asks first, and goes on once it is allowed`() = runTest {
        val r = BigRig(this, metered = true)
        val u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertEquals(0, r.bridge.calls.count { it == "start" })
        u.allowMobile()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
    }

    @Test fun `a wait for mobile data goes on by itself once the network is unmetered, and says how much is left`() = runTest {
        val r = BigRig(this)
        var gone = false
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 2 && !gone) { gone = true; r.metered = true }; null }
        val u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        val left = r.data.size - r.bridge.ups.values.single().data.size()
        assertEquals("On mobile data. Send ${UploadText.size(left.toLong())} anyway?", UploadText.line(r.last))
        u.unmetered() // the gate still says metered: nothing goes
        r.idle()
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        r.metered = false
        u.unmetered()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertFalse(u.mobileOk) // going on over Wi-Fi is not a yes to mobile data
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `after a kill, the mobile data question still says only what is left`() = runTest {
        val r = BigRig(this, metered = true)
        val job = began(r).copy(acked = 100_000)
        val u = r.upload(job)
        u.restored()
        u.resume()
        r.idle()
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertEquals("On mobile data. Send ${UploadText.size(200_000)} anyway?", UploadText.line(r.last))
        assertTrue(r.bridge.calls.isEmpty())
        assertEquals(100_000L, UploadJob.fromJson(job.toJson())!!.acked)
    }

    @Test fun `a network that turns metered after the last chunk doesn't ask, the finish sends no file bytes`() = runTest {
        val r = BigRig(this)
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 4) r.metered = true; null }
        go(r, r.upload())
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `an unmetered network leaves a paused or cancelled upload as it was`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) u.pause(); null }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Paused, r.last.phase)
        val calls = r.bridge.calls.size
        u.unmetered()
        r.idle()
        assertEquals(UploadPhase.Paused, r.last.phase)
        assertEquals(calls, r.bridge.calls.size)

        val m = BigRig(this, metered = true)
        val c = m.upload()
        go(m, c)
        c.cancel()
        m.idle()
        assertEquals(UploadPhase.Cancelled, m.last.phase)
        m.metered = false
        c.unmetered()
        m.idle()
        assertEquals(UploadPhase.Cancelled, m.last.phase)
        assertEquals(0, m.bridge.calls.count { it == "start" })
    }

    @Test fun `a network that turns metered stops the chunk under way`() = runTest {
        val r = BigRig(this, bridge = BigBridge(chunk = 128 * 1024))
        lateinit var u: BigUpload
        var gone = false
        r.bridge.hook = { label, _ -> if (label == "put" && !gone) { gone = true; r.metered = true; u.metered() }; null }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "put" })
        r.metered = false
        u.unmetered()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `unmetered must hold for a moment, and metered is heard at once`() = runTest {
        var metered = 0
        var unmetered = 0
        val watch = NetworkWatch(this, { metered++ }, { unmetered++ }, settle = 2_000)
        watch.changed(false)
        advanceTimeBy(1_500)
        watch.changed(true) // the Wi-Fi flickered
        advanceUntilIdle()
        assertEquals(1, metered)
        assertEquals(0, unmetered)
        watch.changed(false)
        advanceTimeBy(1_500)
        watch.lost()
        advanceUntilIdle()
        assertEquals(0, unmetered)
        watch.changed(false)
        advanceTimeBy(1_500)
        watch.changed(false) // more news of the same network doesn't start the wait over
        advanceTimeBy(600)
        assertEquals(1, unmetered)
    }

    @Test fun `going from Wi-Fi to mobile data in the middle stops at the next chunk and asks`() = runTest {
        val r = BigRig(this)
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 2) { r.metered = true; null } else null }
        val u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.AskMobile, r.last.phase)
        assertTrue(r.bridge.ups.values.single().data.size() in 1 until 300_000)
        u.allowMobile()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `pause keeps what the bridge has and resume carries on`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.pause(); null } else null }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Paused, r.last.phase)
        assertTrue(r.last.sent > 0)
        r.bridge.hook = null
        u.resume()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "start" })
    }

    @Test fun `with no file to read it says so at once`() = runTest {
        val r = BigRig(this)
        go(r, r.upload(r.job().copy(sha256 = "a".repeat(64), id = "2".repeat(32)), source = null))
        assertEquals(UploadPhase.Unreadable, r.last.phase)
        assertTrue(r.last.error.contains("Pick it again"))
        assertTrue(r.bridge.calls.isEmpty())
    }

    // The overlapping pairs: every way of starting or changing an upload is a command, and at most one run exists.

    @Test fun `starting and resuming again and again is one run`() = runTest {
        val r = BigRig(this)
        val u = r.upload()
        u.start(); u.start(); u.resume(); u.resume()
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "start" })
        assertEquals(5, r.bridge.puts)
    }

    @Test fun `a file picked again while the upload runs is ignored`() = runTest {
        val r = BigRig(this)
        val u = r.upload()
        u.start()
        u.repick(BigBytes(bigBytes(300_000, salt = 9)))
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `cancel right after a file was picked again is one run, which cancels`() = runTest {
        val r = BigRig(this)
        val u = r.upload(began(r), source = null)
        u.restored()
        u.repick(BigBytes(r.data))
        u.cancel()
        r.idle()
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertEquals(listOf(ID1), r.bridge.deleted)
        assertEquals(0, r.bridge.puts)
    }

    @Test fun `cancel while the file has to be picked again asks the bridge once`() = runTest {
        val r = BigRig(this)
        val u = r.upload(began(r), source = null)
        u.restored()
        u.cancel()
        u.cancel()
        r.idle()
        assertEquals(UploadPhase.Cancelled, r.last.phase)
        assertEquals(listOf(ID1), r.bridge.deleted)
        assertTrue(r.store.all().isEmpty())
    }

    @Test fun `resume while a pause is being carried out goes on once the pause is done`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.pause(); u.resume(); null } else null }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertTrue(r.views.any { it.phase == UploadPhase.Paused })
        assertEquals(1, r.bridge.calls.count { it == "start" })
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `cancel twice, and pause with cancel in either order, end cancelled and ask the bridge once`() = runTest {
        for (order in listOf("cancel,cancel", "pause,cancel", "cancel,pause")) {
            val r = BigRig(this)
            lateinit var u: BigUpload
            r.bridge.hook = { label, _ ->
                if (label == "put" && r.bridge.puts == 1) {
                    for (c in order.split(",")) if (c == "cancel") u.cancel() else u.pause()
                    throw IOException("Canceled")
                } else null
            }
            u = r.upload()
            go(r, u)
            assertEquals(order, UploadPhase.Cancelled, r.last.phase)
            assertEquals(order, 1, r.bridge.deleted.size)
        }
    }

    @Test fun `allowing mobile data at the moment it asks is not lost`() = runTest {
        val r = BigRig(this, metered = true)
        lateinit var u: BigUpload
        r.onView = { v -> if (v.phase == UploadPhase.AskMobile) u.allowMobile() }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "start" })
    }

    @Test fun `the bridge coming back while the upload runs changes nothing`() = runTest {
        val r = BigRig(this)
        lateinit var u: BigUpload
        r.bridge.hook = { label, _ -> if (label == "put" && r.bridge.puts == 1) { u.bridgeBack(); null } else null }
        u = r.upload()
        go(r, u)
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(1, r.bridge.calls.count { it == "start" })
    }

    @Test fun `nothing changes a finished upload`() = runTest {
        val r = BigRig(this)
        val u = r.upload()
        go(r, u)
        val calls = r.bridge.calls.size
        u.cancel(); u.pause(); u.resume(); u.allowMobile(); u.bridgeBack(); u.repick(BigBytes(r.data))
        r.idle()
        assertEquals(UploadPhase.Done, r.last.phase)
        assertEquals(calls, r.bridge.calls.size)
        assertTrue(r.bridge.deleted.isEmpty())
    }

    @Test fun `resume has nothing to do with a file that has to be picked again`() = runTest {
        val r = BigRig(this)
        val u = r.upload(began(r), source = null)
        u.restored()
        u.resume()
        r.idle()
        assertEquals(UploadPhase.Interrupted, r.last.phase)
        assertTrue(r.bridge.calls.isEmpty())
    }

    // The manager: what a kill interrupted, what is done, and who is told.

    @Test fun `the manager restores what a kill interrupted, and asks again for a cancel nobody confirmed`() = runTest {
        val r = BigRig(this)
        r.store.save(r.job("k1").copy(sha256 = bigSha(r.data), id = "3".repeat(32)))
        r.store.save(r.job("k2").copy(id = "4".repeat(32), cancelRequested = true))
        r.bridge.ups["4".repeat(32)] = BigBridge.Up("4".repeat(32), "x", 10, "")
        val m = mgr(r)
        m.register("b1", r.api)
        r.idle()
        assertEquals(UploadPhase.Interrupted, m.get("k1")?.phase)
        assertTrue(m.get("k1")!!.needsFile)
        assertEquals(UploadPhase.Cancelled, m.get("k2")?.phase)
        assertEquals(listOf("4".repeat(32)), r.bridge.deleted)
        assertEquals(listOf("k1"), r.store.all().map { it.key })
        assertEquals(1, m.forPane("b1", "w1:p1").size)
    }

    @Test fun `a wrong file is refused through the manager, a try again sends nothing, the right file finishes`() = runTest {
        val r = BigRig(this)
        r.store.save(began(r))
        val m = mgr(r)
        m.register("b1", r.api)
        m.repick("k1", BigBytes(bigBytes(300_000, salt = 9)))
        r.idle()
        assertEquals(UploadPhase.Unreadable, m.get("k1")?.phase)
        m.resume("k1")
        r.idle()
        assertEquals(UploadPhase.Unreadable, m.get("k1")?.phase)
        assertEquals(0, r.bridge.puts)
        m.repick("k1", BigBytes(r.data))
        r.idle()
        assertEquals(UploadPhase.Done, m.get("k1")?.phase)
        assertArrayEquals(r.data, r.bridge.placed())
    }

    @Test fun `the manager tells the service when work starts and when it is over`() = runTest {
        val r = BigRig(this)
        val on = ArrayList<Boolean>()
        val m = mgr(r, onActive = { on.add(it) })
        m.register("b1", r.api)
        m.add(r.job(), BigBytes(r.data))
        r.idle()
        assertEquals(UploadPhase.Done, m.get("k1")?.phase)
        assertEquals(listOf(true, false), on)
        m.forget("k1")
        assertNull(m.get("k1"))
        assertTrue(r.store.all().isEmpty())
    }

    @Test fun `a finished upload is still there, with its path, after the app was killed, until it is forgotten`() = runTest {
        val r = BigRig(this)
        val m1 = mgr(r)
        m1.register("b1", r.api)
        m1.add(r.job(), BigBytes(r.data))
        r.idle()
        val m2 = mgr(r) // a new process, the same store
        m2.register("b1", r.api)
        assertEquals(UploadPhase.Done, m2.get("k1")?.phase)
        assertEquals("/uploads/20261201-ab12-big.bin", m2.get("k1")?.path)
        m2.forget("k1")
        assertTrue(r.store.all().isEmpty())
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
        assertTrue(UploadText.line(v.copy(phase = UploadPhase.Unreadable, error = "That isn't the same file.")).startsWith("That isn't"))
        assertEquals("Sending big.bin", UploadText.notification(listOf(v)).first)
    }

    // The chat: a bridge with the feature takes a big file, one without keeps today's limit and message.

    private fun chat(r: BigRig, big: BigLimits?, manager: UploadManager?, frames: MutableList<String> = ArrayList()): ChatController {
        // The controller's collector never ends, so it lives in the background scope, which the test doesn't wait for.
        val c = ChatController(Bridge("b1", "test", "https://bridge.example"), OkHttpClient(), r.scope.backgroundScope, io = EmptyCoroutineContext, send = { frames.add(it); true })
        c.bigLimits = big
        c.uploads = manager
        c.open("w1:p1")
        return c
    }

    private fun diag(r: BigRig, c: ChatController) = "phases=${r.views.map { it.phase }} attachments=${c.attachments.value.map { it.state }} calls=${r.bridge.calls} deleted=${r.bridge.deleted.size}"

    private class Huge(override val size: Long) : UploadSource {
        override fun open(offset: Long): InputStream = throw AssertionError("a file this size is never read whole")
    }

    @Test fun `a bridge without big uploads keeps the 25 MB limit and its message, and never reads the file`() = runTest {
        val c = chat(BigRig(this), null, null)
        c.attachPicked("big.bin", "", "content://picked/1", Huge(30L shl 20))
        val a = c.attachments.value.single()
        assertEquals(Attachment.State.Failed, a.state)
        assertEquals("That file is too large (25 MB max).", a.error)
    }

    @Test fun `a file over the bridge's own limit is refused before anything is sent`() = runTest {
        val r = BigRig(this)
        val m = mgr(r)
        m.register("b1", r.api)
        val c = chat(r, BigLimits(100L shl 20, 8 shl 20), m)
        c.attachPicked("big.bin", "", "content://picked/1", Huge(200L shl 20))
        assertEquals("That file is over 100.0 MB.", c.attachments.value.single().error)
        assertEquals(0, r.bridge.calls.size)
    }

    @Test fun `a paused big upload doesn't stop a plain message, and stays for the next one`() = runTest {
        val r = BigRig(this)
        lateinit var m: UploadManager
        r.bridge.hook = { label, _ -> if (label == "put") { m.pause(m.views.value.keys.first()); null } else null }
        m = mgr(r)
        m.register("b1", r.api)
        val frames = ArrayList<String>()
        val c = chat(r, BigLimits(1L shl 30, 64 * 1024), m, frames)
        c.attachPicked("big.bin", "", "content://picked/1", FillSource(30L shl 20))
        r.scope.testScheduler.runCurrent()
        r.idle()
        val a = c.attachments.value.single()
        assertEquals(diag(r, c), Attachment.State.Held, a.state)
        assertTrue(diag(r, c), c.submit("a plain message", "claude"))
        assertTrue(diag(r, c) + frames, frames.any { it.contains("a plain message") })
        assertEquals(diag(r, c), 1, c.attachments.value.size) // still there, to be resumed or cancelled
        c.removeAttachment(c.attachments.value.single().id) // cancel: it goes once the bridge has confirmed
        r.idle()
        assertTrue(diag(r, c), c.attachments.value.isEmpty())
        assertEquals(diag(r, c), 1, r.bridge.deleted.size)
    }

    @Test fun `only an upload that is hashing or sending holds a message back, the others wait for the person or the bridge`() {
        val base = Attachment(1, "big.bin", Attachment.State.Uploading)
        fun state(p: UploadPhase) = base.viewed(UploadView("k", "b", "w1:p1", "big.bin", "", p, 0, 10)).state
        for (p in listOf(UploadPhase.Hashing, UploadPhase.Starting, UploadPhase.Sending, UploadPhase.Finishing)) assertEquals(p.name, Attachment.State.Uploading, state(p))
        for (p in listOf(UploadPhase.Waiting, UploadPhase.Paused, UploadPhase.AskMobile, UploadPhase.Cancelling, UploadPhase.CancelPending, UploadPhase.Interrupted, UploadPhase.Unreadable))
            assertEquals(p.name, Attachment.State.Held, state(p))
        assertEquals(Attachment.State.Done, state(UploadPhase.Done))
        assertEquals(Attachment.State.Failed, state(UploadPhase.Failed))
    }

    @Test fun `a cancel the bridge hasn't confirmed doesn't block the chat, and is repeated when the bridge is back`() = runTest {
        val r = BigRig(this)
        lateinit var m: UploadManager
        var reachable = false
        r.bridge.hook = { label, _ ->
            if (label == "put") { m.cancel(m.views.value.keys.first()); throw IOException("Canceled") }
            else if (label == "delete" && !reachable) throw IOException("no route")
            else null
        }
        m = mgr(r)
        m.register("b1", r.api)
        val frames = ArrayList<String>()
        val c = chat(r, BigLimits(1L shl 30, 64 * 1024), m, frames)
        c.attachPicked("big.bin", "", "content://picked/1", FillSource(30L shl 20))
        r.scope.testScheduler.runCurrent()
        r.idle()
        assertEquals(diag(r, c), UploadPhase.CancelPending, c.attachments.value.single().upload?.phase)
        assertTrue(diag(r, c), c.submit("still works", "claude"))
        assertEquals(diag(r, c), 1, c.attachments.value.size)
        reachable = true
        m.bridgeBack("b1") // the connection came back
        r.idle()
        assertTrue(diag(r, c), c.attachments.value.isEmpty())
        assertEquals(diag(r, c), 1, r.bridge.deleted.size)
    }

    @Test fun `an upload that went on while the chat was closed, or was interrupted, is back in the list when it is opened`() = runTest {
        val r = BigRig(this)
        val m = mgr(r)
        m.register("b1", r.api)
        r.store.save(r.job().copy(sha256 = bigSha(r.data), id = "5".repeat(32)))
        m.register("b1", r.api) // as after a kill: read back from the store
        val c = chat(r, BigLimits(1L shl 30, 64 * 1024), m)
        val a = c.attachments.value.single()
        assertEquals("big.bin", a.name)
        assertTrue(a.upload!!.needsFile)
    }

    @Test fun `a finished upload's path survives a kill and goes into the message when it is sent`() = runTest {
        val r = BigRig(this)
        val m1 = mgr(r)
        m1.register("b1", r.api)
        m1.add(r.job(), BigBytes(r.data))
        r.idle()
        val m2 = mgr(r) // the app was killed before the message was sent
        m2.register("b1", r.api)
        val frames = ArrayList<String>()
        val c = chat(r, BigLimits(1L shl 30, 64 * 1024), m2, frames)
        val a = c.attachments.value.single()
        assertEquals(Attachment.State.Done, a.state)
        assertTrue(c.submit("here it is", "claude"))
        assertTrue(frames.any { it.contains("big.bin") })
        r.idle()
        assertTrue(c.attachments.value.isEmpty())
        assertTrue(r.store.all().isEmpty()) // forgotten once sent
    }
}
