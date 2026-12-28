package com.jjrpf.grovemobile.app

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A report from the app (GH-108), against a fake bridge: nothing is ever filed. */
class FeedbackTest {
    @get:Rule val tmp = TemporaryFolder()

    private val facts = FeedbackFacts("9.9.9", "abc1234", "15", "Example Phone")

    private class FakeBridge(var answer: (String, JSONObject) -> String?) : FeedbackBridge {
        val asked = mutableListOf<Pair<String, JSONObject>>()
        val uploaded = mutableListOf<String>()
        var uploadFails: String? = null
        override suspend fun feedback(type: String, fields: JSONObject, timeoutMs: Long): JSONObject? {
            asked += type to fields
            return answer(type, fields)?.let { JSONObject(it) }
        }
        override suspend fun uploadPicture(name: String, bytes: ByteArray): Pair<String?, String?> {
            uploadFails?.let { return null to it }
            uploaded += name
            return "/up/$name" to null
        }
    }

    private val filed = """{"t":"feedback.sent","ok":true,"url":"https://example.test/issues/1"}"""

    private fun controller(dir: File = tmp.root) = FeedbackController(FeedbackDrafts(dir), CoroutineScope(Dispatchers.Unconfined))

    @Test fun `the report has the versions and the phone, and its title is the first line`() {
        val d = FeedbackDraft(text = "\nThe list is cut off\nOn the second page.", kind = Feedback.IDEA)
        val f = Feedback.sendFields(d, facts, listOf("/up/a.png"))
        assertEquals("The list is cut off", f.getString("title"))
        assertEquals("app", f.getString("target"))
        assertEquals("idea", f.getString("kind"))
        assertEquals("The list is cut off\nOn the second page.\n\n- App: Grove Mobile 9.9.9\n- Bridge: abc1234\n- Android: 15\n- Phone: Example Phone", f.getString("text"))
        val status = FeedbackStatus(true, true, footer = "Sent with `grove feedback`.")
        assertTrue(Feedback.preview(d, facts, status).endsWith("Example Phone\n\n---\nSent with `grove feedback`.\n- Kind: idea"))
    }

    @Test fun `a bridge without the extension says grove needs an update`() {
        val s = Feedback.status(JSONObject("""{"t":"error","message":"unknown message feedback.check"}"""))
        assertFalse(s.ready)
        assertEquals(Feedback.UPDATE, s.message)
        assertEquals(Feedback.UPDATE, Feedback.status(JSONObject("""{"t":"feedback.status","ready":false,"reason":"old-grove","message":"x"}""")).message)
    }

    @Test fun `a sent report gives its link and clears the draft`() {
        val bridge = FakeBridge { _, _ -> filed }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.add(byteArrayOf(1, 2, 3))
        c.send(bridge, facts)
        assertEquals("https://example.test/issues/1", c.ui.value.filed?.url)
        assertEquals(listOf("feedback-1.png"), bridge.uploaded)
        assertEquals("/up/feedback-1.png", bridge.asked.single().second.getJSONArray("pictures").getString(0))
        assertTrue(controller().ui.value.draft.empty)
    }

    @Test fun `a failed send keeps the draft and sends again under the same id`() {
        val bridge = FakeBridge { _, _ -> null }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.add(byteArrayOf(1))
        c.send(bridge, facts)
        assertTrue(c.ui.value.problem.contains("kept"))
        // The app is closed and opened again: the draft is there, with its picture and its id.
        val again = controller()
        assertEquals("Broken", again.ui.value.draft.text)
        assertNotNull(again.picture(again.ui.value.draft.pictures.single()))
        bridge.answer = { _, _ -> filed }
        again.send(bridge, facts)
        assertEquals(bridge.asked[0].second.getString("request"), bridge.asked[1].second.getString("request"))
        assertNotNull(again.ui.value.filed)
    }

    @Test fun `a second tap while one send is under way sends nothing`() {
        val gate = CompletableDeferred<String>()
        var sends = 0
        val bridge = object : FeedbackBridge {
            override suspend fun feedback(type: String, fields: JSONObject, timeoutMs: Long): JSONObject { sends++; return JSONObject(gate.await()) }
            override suspend fun uploadPicture(name: String, bytes: ByteArray): Pair<String?, String?> = "/up" to null
        }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.send(bridge, facts)
        c.send(bridge, facts)
        assertEquals(1, sends)
        // A picture taken meanwhile is not taken into the draft being sent, so it isn't lost with it.
        assertFalse(c.add(byteArrayOf(1)))
        gate.complete(filed)
        assertNotNull(c.ui.value.filed)
    }

    @Test fun `send waits until every picture is taken in`() {
        var sends = 0
        var waiting = true
        val bridge = object : FeedbackBridge {
            override suspend fun feedback(type: String, fields: JSONObject, timeoutMs: Long): JSONObject { sends++; return JSONObject(filed) }
            override suspend fun uploadPicture(name: String, bytes: ByteArray): Pair<String?, String?> = "/up" to null
        }
        val c = FeedbackController(FeedbackDrafts(tmp.root), CoroutineScope(Dispatchers.Unconfined)) { waiting }
        c.edit { it.copy(text = "Broken") }
        c.send(bridge, facts)
        assertEquals(0, sends)
        waiting = false
        c.send(bridge, facts)
        assertEquals(1, sends)
    }

    @Test fun `a report that may have been filed takes a new id to send again`() {
        val bridge = FakeBridge { _, _ -> """{"t":"feedback.sent","ok":false,"reason":"unknown","message":"gh stopped."}""" }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.send(bridge, facts)
        assertTrue(c.ui.value.draft.maybeFiled)
        assertTrue(c.ui.value.problem.contains("may have been filed"))
        c.send(bridge, facts)
        assertNotEquals(bridge.asked[0].second.getString("request"), bridge.asked[1].second.getString("request"))
    }

    @Test fun `when gh can't attach, the text can go alone`() {
        val bridge = FakeBridge { _, f -> if (f.has("pictures")) """{"t":"feedback.sent","ok":false,"reason":"gh-too-old","message":"old gh"}""" else filed }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.add(byteArrayOf(1))
        c.send(bridge, facts)
        assertTrue(c.ui.value.offerTextOnly)
        c.send(bridge, facts, textOnly = true)
        assertNotNull(c.ui.value.filed)
    }

    @Test fun `a picture that doesn't upload files nothing`() {
        val bridge = FakeBridge { _, _ -> filed }.also { it.uploadFails = "too large" }
        val c = controller()
        c.edit { it.copy(text = "Broken") }
        c.add(byteArrayOf(1))
        c.send(bridge, facts)
        assertTrue(bridge.asked.isEmpty())
        assertNull(c.ui.value.filed)
    }

    @Test fun `marking up replaces the picture, so the original is gone from the phone`() {
        val c = controller()
        c.add(byteArrayOf(1, 2, 3))
        val before = c.ui.value.draft.pictures.single()
        c.flatten(before, byteArrayOf(9))
        val after = c.ui.value.draft.pictures.single()
        assertNotEquals(before, after)
        assertNull(c.picture(before))
        assertEquals(9, c.picture(after)!!.single().toInt())
    }
}
