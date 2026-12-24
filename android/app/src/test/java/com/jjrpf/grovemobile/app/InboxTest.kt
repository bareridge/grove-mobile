package com.jjrpf.grovemobile.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Taildrop Inbox (docs/bridge-protocol.md#inbox) against a fake bridge: protocol fixtures,
// every state in plain words, target selection, incomplete file confirmation, notification
// routing, and zero content preview or logging. Made-up values only.
class InboxTest {
    private val fixtureInbox = """{
      "t": "inbox",
      "id": 40,
      "state": "receiving",
      "files": [
        {
          "file": "20261213093000-1a2b-report.pdf",
          "name": "report.pdf",
          "bytes": 48211,
          "type": "application/pdf",
          "image": false,
          "at": 1797154200000,
          "from": "pixel-phone",
          "futureField": 123
        },
        {
          "file": "20261213094500-3c4d-cut.bin",
          "name": "cut.bin",
          "bytes": 4,
          "type": "application/octet-stream",
          "image": false,
          "at": 1797154700000,
          "incomplete": true
        }
      ],
      "bytes": 48215,
      "limit": 1048576000,
      "maxFile": 104857600
    }"""

    private val fixtureAssigned = """{
      "t": "inbox.assigned",
      "id": 42,
      "file": "20261213093000-1a2b-report.pdf",
      "grove": "local",
      "repo": "demo",
      "folder": "quick-Thing",
      "path": "/home/me/dev/demo/quick-Thing/.grove/attachments/20261213093001-9f3c-report.pdf",
      "relative": ".grove/attachments/20261213093001-9f3c-report.pdf",
      "name": "20261213093001-9f3c-report.pdf",
      "bytes": 48211,
      "type": "application/pdf",
      "image": false
    }"""

    @Test fun `parses inbox and inbox assigned protocol fixtures and ignores unknown fields`() {
        val msg = parseMessage(fixtureInbox) as Msg.Inbox
        assertEquals(40, msg.id)
        assertEquals("receiving", msg.snapshot.state)
        assertEquals(48215L, msg.snapshot.bytes)
        assertEquals(1048576000L, msg.snapshot.limit)
        assertEquals(104857600L, msg.snapshot.maxFile)
        assertEquals(2, msg.snapshot.files.size)

        val first = msg.snapshot.files[0]
        assertEquals("20261213093000-1a2b-report.pdf", first.file)
        assertEquals("report.pdf", first.name)
        assertEquals(48211L, first.bytes)
        assertEquals("application/pdf", first.type)
        assertFalse(first.image)
        assertFalse(first.incomplete)
        assertEquals("pixel-phone", first.from)

        val second = msg.snapshot.files[1]
        assertEquals("cut.bin", second.name)
        assertTrue(second.incomplete)

        val assigned = parseMessage(fixtureAssigned) as Msg.InboxAssigned
        assertEquals(42, assigned.id)
        assertEquals("quick-Thing", assigned.assigned.folder)
        assertEquals(".grove/attachments/20261213093001-9f3c-report.pdf", assigned.assigned.relative)
        assertEquals("@/home/me/dev/demo/quick-Thing/.grove/attachments/20261213093001-9f3c-report.pdf ", Inbox.mention(assigned.assigned))

        assertNull(parseMessage("""{"t":"inbox"}"""))
        assertNull(parseMessage("""{"t":"inbox.assigned","id":1}"""))
    }

    @Test fun `a bridge without inbox extension shows nothing new`() {
        assertFalse(Inbox.supported(null))
        assertFalse(Inbox.supported(emptySet()))
        assertFalse(Inbox.supported(setOf("mobile", "share")))
        assertTrue(Inbox.supported(setOf("mobile", "inbox")))
    }

    @Test fun `every bridge state is described in plain words`() {
        val off = Inbox.describeStatus(supported = false, connected = true, offlineWhy = "", snapshot = null)
        assertEquals("Inbox is off", off.headline)
        assertTrue(off.isOff)
        assertTrue(off.detail.contains("config.json") && off.detail.contains("GM_INBOX=1") && off.detail.contains("tailscale set --operator"))

        val offState = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("off", "", emptyList(), 0, 0, 0))
        assertEquals("Inbox is off", offState.headline)
        assertTrue(offState.isOff)

        val checking = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = null)
        assertEquals("Waiting", checking.headline)

        val waiting = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("waiting", "", emptyList(), 0, 0, 0))
        assertEquals("Waiting", waiting.headline)
        assertEquals(Tone.Ok, waiting.tone)

        val receivingEmpty = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("receiving", "", emptyList(), 0, 1000, 100))
        assertEquals("Receiving", receivingEmpty.headline)
        assertFalse(receivingEmpty.needsAttention)

        val receivingFiles = (parseMessage(fixtureInbox) as Msg.Inbox).snapshot
        val receiving = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = receivingFiles)
        assertEquals("Receiving", receiving.headline)
        assertTrue(receiving.detail.contains("2 files"))
        assertTrue(receiving.needsAttention)

        val lowDisk = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("low-disk", "Under 500 MB free.", emptyList(), 0, 0, 0))
        assertEquals("Disk nearly full", lowDisk.headline)
        assertEquals(Tone.Warn, lowDisk.tone)
        assertTrue(lowDisk.needsAttention)

        val otherBridge = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("other-bridge", "", emptyList(), 0, 0, 0))
        assertEquals("Another bridge has the inbox", otherBridge.headline)
        assertEquals(Tone.Warn, otherBridge.tone)
        assertTrue(otherBridge.needsAttention)

        val tailscaleDown = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("error", "Tailscale isn't running or is logged out.", emptyList(), 0, 0, 0))
        assertEquals("Tailscale not running", tailscaleDown.headline)
        assertEquals(Tone.Bad, tailscaleDown.tone)

        val operatorNeeded = Inbox.describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = InboxSnapshot("error", "This user is not the Tailscale operator.", emptyList(), 0, 0, 0))
        assertEquals("Tailscale operator needed", operatorNeeded.headline)

        val offline = Inbox.describeStatus(supported = true, connected = false, offlineWhy = "No route to host", snapshot = null)
        assertEquals("Offline", offline.headline)
        assertEquals("No route to host", offline.detail)
        assertEquals(Tone.Bad, offline.tone)
    }

    @Test fun `targets list running agents first by urgency then other worktrees`() {
        val groves = listOf(
            GroveInfo("local", "Local", "", "", true),
            GroveInfo("wsl", "WSL", "", "", true),
        )
        val rows = listOf(
            Row("local\u0000r1", "local", "demo", "feat-idle", "ticket", "active", "", "", "idle", false, "w1", null),
            Row("local\u0000r2", "local", "demo", "feat-blocked", "ticket", "active", "", "", "blocked", true, "w2", null),
            Row("wsl\u0000r3", "wsl", "api", "quick-parked", "quick", "parked", "", "", "", false, null, null),
        )
        val panes = listOf(
            Pane("w1:p1", "w1", "feat-idle", "Claude", "claude", "working", "", chat = true),
            Pane("w2:p1", "w2", "feat-blocked", "Claude", "claude", "blocked", "", chat = true),
        )
        val (running, other) = InboxTargets.build(GroveState(groves, rows, emptyList(), emptyList(), ""), panes)
        assertEquals(2, running.size)
        assertEquals(1, other.size)
        assertEquals("feat-blocked", running[0].folder)
        assertEquals("feat-idle", running[1].folder)
        assertEquals("quick-parked", other[0].folder)
        assertTrue(running[0].subline.contains("Local"))
        assertTrue(other[0].subline.contains("WSL"))
    }

    private class FakeInboxBridge(
        val assignError: String? = null,
        val removeError: String? = null,
    ) : Link {
        val calls = ArrayList<Pair<String, JSONObject>>()

        override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
            calls += type to fields
            if (type == "inbox.remove" && removeError != null) throw BridgeError(removeError)
            return Msg.Ok(1, false)
        }

        override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
            calls += type to fields
            if (type == "inbox.assign") {
                if (assignError != null) throw BridgeError(assignError)
                val file = fields.getString("file")
                val grove = fields.optString("grove", "local")
                val repo = fields.getString("repo")
                val folder = fields.getString("folder")
                return Msg.InboxAssigned(
                    1,
                    InboxAssignedFile(
                        file = file,
                        grove = grove,
                        repo = repo,
                        folder = folder,
                        path = "/home/me/dev/$repo/$folder/.grove/attachments/20261213-abcd-report.pdf",
                        relative = ".grove/attachments/20261213-abcd-report.pdf",
                        name = "20261213-abcd-report.pdf",
                        bytes = 48211,
                        type = "application/pdf",
                        image = false,
                    ),
                )
            }
            return Msg.Ok(1, false)
        }
    }

    @Test fun `assigning a file copies to attachments and opens chat with mention without sending`() = runBlocking {
        val bridge = FakeInboxBridge()
        val actions = InboxActions("b1", bridge)
        val file = InboxFile("20261213093000-1a2b-report.pdf", "report.pdf", 48211, "application/pdf", false, 1797154200000)
        val chatPane = Pane("w1:p1", "w1", "quick-Thing", "Claude", "claude", "idle", "", chat = true)
        val target = InboxTarget("local", "Local", "demo", "quick-Thing", "idle", chatPane, "Claude", "demo/quick-Thing")

        val outcome = actions.assign(file, target, listOf(chatPane)) as InboxAssignOutcome.OpenChat
        assertEquals("b1", outcome.bridgeId)
        assertEquals(chatPane, outcome.pane)
        assertEquals("@/home/me/dev/demo/quick-Thing/.grove/attachments/20261213-abcd-report.pdf ", outcome.draft)

        // Only inbox.assign was sent; never `send`.
        assertEquals(1, bridge.calls.size)
        val (type, fields) = bridge.calls.single()
        assertEquals("inbox.assign", type)
        assertEquals("20261213093000-1a2b-report.pdf", fields.getString("file"))
        assertEquals("local", fields.getString("grove"))
        assertEquals("demo", fields.getString("repo"))
        assertEquals("quick-Thing", fields.getString("folder"))
    }

    @Test fun `assigning to a worktree without chat saves attachment and reports path`() = runBlocking {
        val bridge = FakeInboxBridge()
        val actions = InboxActions("b1", bridge)
        val file = InboxFile("20261213093000-1a2b-report.pdf", "report.pdf", 48211, "application/pdf", false, 1797154200000)
        val target = InboxTarget("", "", "demo", "quick-Thing", "parked", null, "quick-Thing", "demo · parked")

        val outcome = actions.assign(file, target, emptyList()) as InboxAssignOutcome.SavedOnly
        assertEquals(".grove/attachments/20261213-abcd-report.pdf", outcome.assigned.relative)
        assertNull(outcome.terminalPane)
        assertFalse(bridge.calls.single().second.has("grove"))
    }

    @Test fun `incomplete file requires confirmation before assigning and bridge errors are preserved`() = runBlocking {
        val bridge = FakeInboxBridge()
        val actions = InboxActions("b1", bridge)
        val inc = InboxFile("20261213094500-3c4d-cut.bin", "cut.bin", 4, "application/octet-stream", false, 1797154700000, incomplete = true)
        val chatPane = Pane("w1:p1", "w1", "quick-Thing", "Claude", "claude", "idle", "", chat = true)
        val target = InboxTarget("local", "", "demo", "quick-Thing", "idle", chatPane, "Claude", "")

        val refused = actions.assign(inc, target, listOf(chatPane), confirmedIncomplete = false) as InboxAssignOutcome.Failed
        assertTrue(refused.message.contains("Confirm"))
        assertTrue(bridge.calls.isEmpty())

        val ok = actions.assign(inc, target, listOf(chatPane), confirmedIncomplete = true)
        assertTrue(ok is InboxAssignOutcome.OpenChat)

        val errBridge = FakeInboxBridge(assignError = "That file is over 10 MB.")
        val failed = InboxActions("b1", errBridge).assign(inc, target, listOf(chatPane), confirmedIncomplete = true) as InboxAssignOutcome.Failed
        assertEquals("That file is over 10 MB.", failed.message)
    }

    @Test fun `removing a file sends inbox remove and surfaces bridge errors`() = runBlocking {
        val okBridge = FakeInboxBridge()
        val file = InboxFile("20261213093000-1a2b-report.pdf", "report.pdf", 48211, "application/pdf", false, 1797154200000)
        assertNull(InboxActions("b1", okBridge).remove(file))
        assertEquals("inbox.remove", okBridge.calls.single().first)
        assertEquals("20261213093000-1a2b-report.pdf", okBridge.calls.single().second.getString("file"))

        val errBridge = FakeInboxBridge(removeError = "No such file in the inbox.")
        assertEquals("No such file in the inbox.", InboxActions("b1", errBridge).remove(file))
    }

    @Test fun `inbox notices route single file to file sheet and several to inbox list`() {
        val n1 = Notice("id1", "agent", "file received", "", "", "File received: report.pdf", "47.1 KB", "inbox:20261213093000-1a2b-report.pdf", null, null, 1000)
        val n2 = Notice("id2", "agent", "file received", "", "", "File may be incomplete: cut.bin", "4 B", "inbox:20261213094500-3c4d-cut.bin", null, null, 2000)
        val turnedAway = Notice("id3", "agent", "file received", "", "", "File not kept: huge.iso", "too large", "inbox:huge.iso", null, null, 3000)

        assertEquals(Tap.InboxOf("b1", "20261213093000-1a2b-report.pdf"), planNotifications("b1", listOf(n1)).single().tap)
        assertEquals(Tap.InboxOf("b1", "20261213094500-3c4d-cut.bin"), planNotifications("b1", listOf(n2)).single().tap)
        assertEquals(Tap.InboxOf("b1", null), planNotifications("b1", listOf(turnedAway)).single().tap)

        val batch = planNotifications("b1", listOf(n1, n2))
        assertEquals(3, batch.size)
        assertTrue(batch.last().summary)
        assertEquals(Tap.InboxOf("b1", null), batch.last().tap)

        val nonInbox = Notice("id4", "pr", "approved", "", "", "PR approved", "", "pr:1", null, "https://example.test/pr/1", 4000)
        val mixed = planNotifications("b1", listOf(n1, nonInbox))
        assertEquals(Tap.BridgeOf("b1"), mixed.last().tap)
    }

    @Test fun `first time guide mentions Share, Tailscale and computer name, and settings persist dismissal`() {
        val tip = Inbox.howToSend("Lab-PC")
        assertTrue(tip.contains("Share") && tip.contains("Tailscale") && tip.contains("Lab-PC"))

        val s = Settings(inboxTipSeen = true)
        assertTrue(Settings.decode(s.encode()).inboxTipSeen)
        assertFalse(Settings.decode(Settings().encode()).inboxTipSeen)
    }

    @Test fun `inbox code never logs file details or uses android Log`() {
        val srcDir = File("src/main/java/com/jjrpf/grovemobile/app")
        if (!srcDir.exists()) return
        for (name in listOf("Inbox.kt", "InboxUi.kt")) {
            val text = File(srcDir, name).readText()
            assertFalse("$name must not import android.util.Log", text.contains("android.util.Log"))
            assertFalse("$name must not call Log.", text.contains("Log."))
            assertFalse("$name must not call println", text.contains("println"))
        }
    }
}
