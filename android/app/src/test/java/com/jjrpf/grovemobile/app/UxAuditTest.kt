package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The UX audit's changes (GH-34): the tui's words, what Settings and the Grove page show, and the one-server preview. */
class UxAuditTest {
    private fun row(kind: String = "quick", state: String = "active", workspace: String? = "w1", running: Boolean = false, nudge: Nudge? = null) =
        Row("g\u0000r", "desk", "demo", "quick-Thing", kind, state, "", "", "idle", false, workspace, null, running, nudge)

    @Test fun `the sheet uses grove tui's words`() {
        val labels = rowActions(row(state = "in review", running = true), hasPane = true).associate { it.kind to it.label }
        assertEquals("Park", labels.getValue(RowActionKind.Park).substringBefore('\n'))
        assertTrue(labels.getValue(RowActionKind.Park).substringAfter('\n').isNotEmpty()) // its meaning stays, as a second line
        assertEquals("Stop serving", labels.getValue(RowActionKind.Stop))
        assertEquals("Open", rowActions(row(workspace = null), hasPane = false).first { it.kind == RowActionKind.Open }.label)
        assertEquals("Pruning finished worktrees", actionLabel("prune", ""))
    }

    @Test fun `the nudge says who is told and what else does not change`() {
        val n = Nudge(9, listOf("sam", "kim"), "", 2)
        val text = nudgeNotice(n)
        assertTrue(text.contains("#9") && text.contains("@sam, @kim"))
        assertTrue(text.contains("Nothing else changes"))
    }

    @Test fun `Groves shown is offered only where a bridge has two groves`() {
        assertFalse(hasGroveChoice(null)) // not read yet
        assertFalse(hasGroveChoice(0))
        assertFalse(hasGroveChoice(1))
        assertTrue(hasGroveChoice(2))
    }

    @Test fun `a bridge's update line shows only once it has an answer`() {
        assertFalse(updateRowShown(null))
        assertTrue(updateRowShown(UpdateResult(false, "Up to date.")))
        assertTrue(updateRowShown(UpdateResult(true, "Updated 1 → 2")))
    }

    @Test fun `the notifications line says what is going on`() {
        val sub = Subscription("s", "fcm", "phone", NoticePrefs())
        assertEquals("Defaults for new devices, and the ongoing notification", notifyStatus(null, haveBridge = false))
        assertEquals("Checking…", notifyStatus(NotifyUi(), true))
        assertEquals("Not available in this build", notifyStatus(NotifyUi(loading = false, supported = false), true))
        assertEquals("On with the app closed", notifyStatus(NotifyUi(loading = false, bridgeCanPush = true, subscription = sub), true))
        assertEquals("This bridge can't push to the app yet", notifyStatus(NotifyUi(loading = false, bridgeCanPush = false), true))
        assertEquals("Off with the app closed", notifyStatus(NotifyUi(loading = false, bridgeCanPush = true), true))
    }

    @Test fun `Notifications is a page of Settings and the Grove page's row opens it`() {
        // The row opens Settings on this page; the Settings entry opens the same one.
        assertEquals("notifications", NOTIFICATIONS)
        assertEquals(listOf("Settings button", "Notifications"), Nav.route(Destination.Notifications))
    }

    @Test fun `a lone server is opened straight away, and only then`() {
        val one = PreviewPort(3000, "127.0.0.1", 1, "bun")
        val two = PreviewPort(5173, "127.0.0.1", 2, "vite")
        assertEquals(3000, Preview.soleServer(PreviewState.Ports(listOf(one))))
        assertNull(Preview.soleServer(PreviewState.Ports(listOf(one, two))))
        assertNull(Preview.soleServer(PreviewState.Ports(emptyList())))
        assertNull(Preview.soleServer(PreviewState.Ports(listOf(one), opening = 3000)))
        assertNull(Preview.soleServer(PreviewState.Ports(listOf(one), link = PreviewLink(3000, "/", 8443, null))))
        assertNull(Preview.soleServer(PreviewState.Missing("no")))
        assertNull(Preview.soleServer(null))
    }

    @Test fun `the look and haptics pickers keep their stored values`() {
        // The pickers write the same keys the radio rows did, so what was saved still reads back.
        ThemeChoice.entries.forEach { assertEquals(it, ThemeChoice.of(it.key)) }
        listOf("off", "light", "medium", "strong").forEach { h ->
            assertEquals(h, Settings.decode(Settings(haptics = h).encode()).haptics)
        }
        assertEquals(ThemeChoice.Light, Settings.decode(Settings(theme = ThemeChoice.Light).encode()).theme)
    }
}
