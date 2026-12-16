package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// `preview.ports` and `preview` answers in the shape docs/bridge-protocol.md#previews describes, made-up values.
class PreviewTest {
    private val ports = """{"t":"preview.ports","id":"preview-30","grove":"local","repo":"demo","folder":"quick-Thing","ports":[
        {"port":5173,"address":"::1","pid":4242,"command":"node vite"},
        {"port":8080,"address":"0.0.0.0","pid":4300,"command":"python3 manage.py"},
        {"port":0,"address":"::","pid":1,"command":"nope"}],"future":{"x":1}}"""
    private val opened = """{"t":"preview","id":"preview-31","grove":"local","repo":"demo","folder":"quick-Thing","port":5173,"address":"::1",
        "path":"/__grove/preview/0123456789abcdef0123456789abcdef","httpsPort":8443}"""

    @Test fun `the requests name the worktree, and a grove only when there is one`() {
        val l = JSONObject(Preview.list("preview-30", "local", "demo", "quick-Thing"))
        assertEquals("preview.list", l.getString("t"))
        assertEquals("local", l.getString("grove"))
        assertEquals("quick-Thing", l.getString("folder"))
        assertFalse(JSONObject(Preview.list("preview-30", "", "demo", "quick-Thing")).has("grove"))
        val o = JSONObject(Preview.open("preview-31", "local", "demo", "quick-Thing", 5173))
        assertEquals("preview.open", o.getString("t"))
        assertEquals(5173, o.getInt("port"))
        val c = JSONObject(Preview.close("preview-32", "/__grove/preview/abc"))
        assertEquals("preview.close", c.getString("t"))
        assertEquals("/__grove/preview/abc", c.getString("path"))
    }

    @Test fun `the ports are read, an impossible one is left out, and only the asked request is answered`() {
        val a = Preview.answerOf(ports, "preview-30") as Preview.Answer.Ports
        assertEquals(listOf(PreviewPort(5173, "::1", 4242, "node vite"), PreviewPort(8080, "0.0.0.0", 4300, "python3 manage.py")), a.ports)
        assertEquals("node vite · pid 4242", Preview.describe(a.ports[0]))
        assertNull(Preview.answerOf(ports, "preview-9"))
        assertNull(Preview.answerOf(ports, ""))
        assertNull(Preview.answerOf("""{"t":"ok","id":"preview-30"}""", "preview-30"))
        assertEquals(Preview.Answer.Ports(emptyList()), Preview.answerOf("""{"t":"preview.ports","id":"preview-5","ports":[]}""", "preview-5"))
    }

    @Test fun `an opened link is read, and one with no usable path isn't offered`() {
        val a = Preview.answerOf(opened, "preview-31") as Preview.Answer.Opened
        assertEquals(PreviewLink(5173, "/__grove/preview/0123456789abcdef0123456789abcdef", 8443, null), a.link)
        assertTrue(Preview.answerOf("""{"t":"preview","id":"preview-31","port":5173,"path":"","httpsPort":8443}""", "preview-31") is Preview.Answer.Failed)
        assertTrue(Preview.answerOf("""{"t":"preview","id":"preview-31","port":5173,"path":"http://evil.example/","httpsPort":8443}""", "preview-31") is Preview.Answer.Failed)
    }

    @Test fun `the bridge's own words are shown, and no extension says how to turn it on`() {
        val e = Preview.answerOf("""{"t":"error","id":"preview-31","message":"Nothing in quick-Thing listens on port 5173."}""", "preview-31")
        assertEquals(Preview.Answer.Failed("Nothing in quick-Thing listens on port 5173."), e)
        val off = Preview.answerOf("""{"t":"error","id":"preview-30","message":"unknown message preview.list"}""", "preview-30") as Preview.Answer.Failed
        assertTrue(off.why.contains("GM_PREVIEW=1"))
        assertEquals("The bridge refused.", (Preview.answerOf("""{"t":"error","id":"preview-30"}""", "preview-30") as Preview.Answer.Failed).why)
    }

    @Test fun `the address is the bridge's own url, else its host on the preview's https port`() {
        val link = PreviewLink(5173, "/__grove/preview/abc", 8443, null)
        assertEquals("https://box.example.test:8443/__grove/preview/abc", Preview.urlOf(link, "https://box.example.test:7341"))
        assertEquals("https://box.example.test:8443/__grove/preview/abc", Preview.urlOf(link, "https://box.example.test"))
        assertEquals("https://box.example.test:9443/__grove/preview/abc", Preview.urlOf(link.copy(httpsPort = 9443), "https://box.example.test:7341/"))
        assertEquals("https://[fd7a::1]:8443/__grove/preview/abc", Preview.urlOf(link, "https://[fd7a::1]:7341"))
        assertEquals("https://other.test:8443/x", Preview.urlOf(link.copy(url = "https://other.test:8443/x"), "https://box.example.test:7341"))
        // A `url` that isn't http(s) is not taken (it would be opened by the system).
        assertEquals("https://box.example.test:8443/__grove/preview/abc", Preview.urlOf(link.copy(url = "intent://x"), "https://box.example.test:7341"))
        assertNull(Preview.urlOf(link, "https://"))
    }
}
