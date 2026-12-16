package com.jjrpf.grovemobile.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Inline visuals (GH-74): what counts as one, the GET /file shape agreed in bareridge/grove#6, and the page HTML is shown in. Made-up values.
class VisualsTest {
    private fun assistant(text: String) = ChatItem("a1", "assistant", text = text)
    private val png = "data:image/png;base64,iVBORw0KGgo="

    @Test fun `a fenced html page is a visual with no bridge needed`() {
        val r = Visuals.refs(assistant("Here it is:\n\n```html\n<!doctype html><html><body><canvas id=c></canvas></body></html>\n```"), canFetch = false)
        assertEquals(1, r.size)
        assertEquals(VisualKind.Html, r[0].kind)
        assertTrue(r[0].inline.contains("<canvas"))
    }

    @Test fun `a few tags in a code block are not a page`() {
        assertTrue(Visuals.refs(assistant("```html\n<b>bold</b>\n```"), false).isEmpty())
        assertTrue(Visuals.refs(assistant("```js\n<div>x</div>\n```"), false).isEmpty())
    }

    @Test fun `a data picture shows inline and a web address never does`() {
        val r = Visuals.refs(assistant("![plot]($png)\n\n![x](https://example.com/a.png)"), canFetch = true)
        assertEquals(listOf(VisualKind.Image), r.map { it.kind })
        assertEquals(png, r[0].inline)
    }

    @Test fun `a data picture written as plain text shows inline too`() {
        val r = Visuals.refs(assistant("Here is the picture:\n\n$png\n\nand again inline $png."), canFetch = false)
        assertEquals(listOf(VisualKind.Image), r.map { it.kind })
        assertEquals(png, r[0].inline)
        assertNotNull(Visuals.decodeDataImage(r[0].inline))
        // A web address with data: in it is not a picture.
        assertTrue(Visuals.refs(assistant("see https://example.com/?u=data:image/png;base64,AAAA"), canFetch = false).isEmpty())
    }

    @Test fun `the mobile extension serves files, and a bridge that hasn't said doesn't`() {
        assertTrue(Visuals.servesFiles(setOf("mobile", "diff")))
        assertFalse(Visuals.servesFiles(null))
        assertTrue(Visuals.servesFiles(listOf("files")))
        assertFalse(Visuals.servesFiles(emptyList()))
        assertFalse(Visuals.servesFiles(listOf("diff", "share")))
    }

    @Test fun `a file path is a visual only when the bridge serves files`() {
        val text = "Saved the chart to /work/out/chart.png and the page to ./out/report.html."
        assertTrue(Visuals.refs(assistant(text), canFetch = false).isEmpty())
        val r = Visuals.refs(assistant(text), canFetch = true)
        assertEquals(listOf("/work/out/chart.png", "./out/report.html"), r.map { it.path })
        assertEquals(listOf(VisualKind.Image, VisualKind.Html), r.map { it.kind })
    }

    @Test fun `a markdown image path and Windows paths work, a bare file name does not`() {
        val r = Visuals.refs(assistant("![shot](out/shot.png)\n\nAlso C:\\work\\out\\plot.png, and README.md, and shot.png."), canFetch = true)
        assertEquals(listOf("out/shot.png", "C:\\work\\out\\plot.png"), r.map { it.path })
    }

    @Test fun `a tool that wrote a picture shows it, one that only read does not`() {
        val write = ChatItem("t1", "tool", tool = "Write", summary = "Write /work/out/plot.png", resultOk = true, resultText = "File created successfully at: /work/out/plot.png")
        assertEquals(listOf("/work/out/plot.png"), Visuals.refs(write, true).map { it.path })
        assertTrue(Visuals.refs(write.copy(tool = "Read"), true).isEmpty())
        assertTrue(Visuals.refs(write, false).isEmpty())
    }

    @Test fun `at most four per item, each once`() {
        val text = (1..9).joinToString(" ") { "/o/p$it.png" } + " /o/p1.png"
        assertEquals(4, Visuals.refs(assistant(text), true).size)
        assertEquals(1, Visuals.refs(assistant("/o/a.png /o/a.png"), true).size)
    }

    @Test fun `user messages and thinking are never drawn`() {
        assertTrue(Visuals.refs(ChatItem("u", "user", text = "look at /o/a.png"), true).isEmpty())
        assertTrue(Visuals.refs(ChatItem("t", "thinking", text = "/o/a.png"), true).isEmpty())
    }

    @Test fun `a data picture decodes, anything else does not`() {
        val (bytes, mime) = Visuals.decodeDataImage(png)!!
        assertEquals("image/png", mime)
        assertEquals(8, bytes.size)
        assertNull(Visuals.decodeDataImage("data:image/svg+xml;base64,PHN2Zz4="))
        assertNull(Visuals.decodeDataImage("data:image/png;base64,!!!"))
        assertNull(Visuals.decodeDataImage("https://example.com/a.png"))
    }

    @Test fun `the page allows no network and the policy comes before the page`() {
        val page = Visuals.sandboxHtml("<script>fetch('https://evil.example')</script><h1>Hi</h1>", dark = true)
        assertTrue(page.indexOf("Content-Security-Policy") < page.indexOf("<script>"))
        assertTrue(page.contains("default-src 'none'"))
        assertFalse(page.contains("connect-src"))
        assertTrue(page.contains("color-scheme:dark"))
        assertTrue(Visuals.sandboxHtml("x", dark = false).contains("color-scheme:light"))
        // The page's own colors win over the defaults.
        assertTrue(page.contains(":where(body)"))
    }

    @Test fun `the file request carries pane and path encoded, Windows paths too`() {
        assertEquals("http://box:7341/file?pane=w1%3Ap1&path=%2Fwork%2Fmy%20out%2Fa.png", Visuals.fileUrl("http://box:7341/", "w1:p1", "/work/my out/a.png"))
        assertEquals("http://box/file?pane=wsl%2Fw8%3Ap1&path=C%3A%5Cwork%5Ca.png", Visuals.fileUrl("http://box", "wsl/w8:p1", "C:\\work\\a.png"))
    }

    @Test fun `a 200 is a picture or a page, nothing else`() {
        val ok = Visuals.readFileAnswer(200, "image/png", ByteArray(3)) as FileAnswer.Ok
        assertEquals("image/png", ok.mime)
        assertTrue(Visuals.readFileAnswer(200, "text/html; charset=utf-8", ByteArray(3)) is FileAnswer.Ok)
        assertEquals("wrong_type", (Visuals.readFileAnswer(200, "image/svg+xml", ByteArray(3)) as FileAnswer.Refused).code)
        assertEquals("wrong_type", (Visuals.readFileAnswer(200, "application/octet-stream", ByteArray(3)) as FileAnswer.Refused).code)
        assertEquals("too_large", (Visuals.readFileAnswer(200, "image/png", ByteArray((Visuals.MAX_FILE + 1).toInt())) as FileAnswer.Refused).code)
    }

    @Test fun `every refusal shows the bridge's own words`() {
        for ((status, code) in listOf(400 to "bad_request", 403 to "outside_roots", 403 to "forbidden_file", 404 to "not_found", 413 to "too_large", 415 to "wrong_type")) {
            val r = Visuals.readFileAnswer(status, "application/json", """{"error":"Nope: $code","code":"$code"}""".toByteArray()) as FileAnswer.Refused
            assertEquals(code, r.code)
            assertEquals("Nope: $code", r.message)
        }
    }

    @Test fun `a bridge without the endpoint is unsupported, not broken`() {
        val r = Visuals.readFileAnswer(404, "text/plain", "Not found".toByteArray()) as FileAnswer.Refused
        assertEquals("unsupported", r.code)
        assertEquals("failed", (Visuals.readFileAnswer(500, "text/plain", ByteArray(0)) as FileAnswer.Refused).code)
    }

    @Test fun `shared files keep a safe name and the right extension`() {
        assertEquals("chart.png", Visuals.shareName(VisualRef(VisualKind.Image, path = "/w/out/chart.png"), "image/png"))
        assertEquals("a_b.html", Visuals.shareName(VisualRef(VisualKind.Html, path = "C:\\w\\a b.html"), "text/html"))
        assertEquals("HTML.html", Visuals.shareName(VisualRef(VisualKind.Html, inline = "<div/>"), "text/html"))
        assertEquals("Image.jpg", Visuals.shareName(VisualRef(VisualKind.Image, inline = png), "image/jpeg"))
    }

    // ---- the loader, against a fake bridge ----

    private class Fake(val answers: MutableList<FileAnswer>) : FileSource {
        val asked = mutableListOf<Pair<String, String>>()
        override suspend fun fetch(pane: String, path: String): FileAnswer { asked += pane to path; return answers.removeAt(0) }
    }

    @Test fun `a file is fetched once and then kept`() = runTest {
        val f = Fake(mutableListOf(FileAnswer.Ok("<h1>x</h1>".toByteArray(), "text/html")))
        val l = VisualLoader(f)
        val ref = VisualRef(VisualKind.Html, path = "/w/a.html")
        assertEquals(Visual.Html("<h1>x</h1>"), l.load("w1:p1", ref))
        assertEquals(Visual.Html("<h1>x</h1>"), l.load("w1:p1", ref))
        assertEquals(listOf("w1:p1" to "/w/a.html"), f.asked)
    }

    @Test fun `a refusal is shown, not kept, and asking again asks the bridge again`() = runTest {
        val f = Fake(mutableListOf(FileAnswer.Refused("not_found", "No such file."), FileAnswer.Ok(ByteArray(2), "image/png")))
        val l = VisualLoader(f)
        val ref = VisualRef(VisualKind.Image, path = "/w/a.png")
        assertEquals(Visual.Failed("No such file."), l.load("p", ref))
        assertTrue(l.load("p", ref) is Visual.Image)
        assertEquals(2, f.asked.size)
    }

    @Test fun `inline visuals never ask the bridge`() = runTest {
        val f = Fake(mutableListOf())
        val l = VisualLoader(f)
        assertTrue(l.load("p", VisualRef(VisualKind.Image, inline = png)) is Visual.Image)
        assertEquals(Visual.Html("<div>x</div>"), l.load("p", VisualRef(VisualKind.Html, inline = "<div>x</div>")))
        assertTrue(l.load("p", VisualRef(VisualKind.Image, inline = "data:image/png;base64,!!")) is Visual.Failed)
        assertTrue(f.asked.isEmpty())
    }

    @Test fun `the same path in two panes is two files, and the oldest is dropped past the limit`() = runTest {
        val f = Fake(MutableList(5) { FileAnswer.Ok(ByteArray(1), "image/png") })
        val l = VisualLoader(f, keep = 2)
        val ref = VisualRef(VisualKind.Image, path = "/w/a.png")
        l.load("p1", ref); l.load("p2", ref)
        assertEquals(2, f.asked.size)
        l.load("p3", ref)           // drops p1's
        l.load("p1", ref)           // asked again
        assertEquals(4, f.asked.size)
    }

    @Test fun `an html answer too large for a page is refused in words`() = runTest {
        val f = Fake(mutableListOf(FileAnswer.Ok(ByteArray(Visuals.MAX_INLINE_HTML + 1), "text/html")))
        assertTrue(VisualLoader(f).load("p", VisualRef(VisualKind.Html, path = "/w/big.html")) is Visual.Failed)
    }

    // ---- the bridge message that says whether files are served ----

    @Test fun `the bridge's extensions are read, and absent means unknown`() {
        assertEquals(listOf("mobile", "files"), (parseMessage("""{"t":"bridge","bridge":{"protocol":1,"extensions":["mobile","files"]}}""") as Msg.BridgeInfo).extensions)
        assertNull((parseMessage("""{"t":"bridge","bridge":{"protocol":1}}""") as Msg.BridgeInfo).extensions)
    }

    @Test fun `a small picture is scaled up to the card's width, keeping its shape`() {
        assertEquals(360f to 180f, Visuals.pictureSize(96, 48, 360f, 320f))
    }

    @Test fun `a tall picture is capped at the maximum height, narrower than the card`() {
        assertEquals(150f to 300f, Visuals.pictureSize(100, 200, 360f, 300f))
    }

    @Test fun `a large picture is scaled down to the card`() {
        assertEquals(400f to 300f, Visuals.pictureSize(1600, 1200, 400f, 320f))
    }

    @Test fun `a picture with no size or a card with no room draws nothing`() {
        assertEquals(360f to 0f, Visuals.pictureSize(0, 0, 360f, 320f))
        assertEquals(0f to 0f, Visuals.pictureSize(10, 10, 0f, 320f))
    }
}
