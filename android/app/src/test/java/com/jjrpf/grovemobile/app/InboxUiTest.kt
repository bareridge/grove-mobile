package com.jjrpf.grovemobile.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric UI tests for the Taildrop Inbox screen: every bridge state, first-time guide,
 * file rows without content preview, incomplete file confirmation, remove confirmation, and
 * agent selection.
 */
@RunWith(RobolectricTestRunner::class)
class InboxUiTest {
    @get:Rule val compose = createComposeRule()

    private val bridge = Bridge("b1", "Lab-PC", "https://lab.example.ts.net")

    private fun computer(
        supported: Boolean = true,
        connected: Boolean = true,
        offlineWhy: String = "",
        snapshot: InboxSnapshot? = InboxSnapshot("waiting", "", emptyList(), 0, 1000, 100),
        runningAgents: List<InboxTarget> = emptyList(),
        otherWorktrees: List<InboxTarget> = emptyList(),
    ) = ComputerInbox(
        bridge = bridge,
        supported = supported,
        connected = connected,
        offlineWhy = offlineWhy,
        snapshot = snapshot,
        runningAgents = runningAgents,
        otherWorktrees = otherWorktrees,
        panes = runningAgents.mapNotNull { it.pane },
    )

    @Test fun showsFirstTimeGuideAndDismisses() {
        var dismissed = false
        compose.setContent {
            GroveTheme {
                InboxContent(
                    computers = listOf(computer()),
                    tipSeen = false,
                    onDismissTip = { dismissed = true },
                    onAssign = { _, _, _, _ -> InboxAssignOutcome.Failed("unused") },
                    onRemove = { _, _ -> null },
                    onBack = {},
                    launch = {},
                    now = 1_000_000L,
                )
            }
        }
        compose.onNodeWithText("How to send a file here").assertIsDisplayed()
        compose.onNodeWithText("Got it").performClick()
        assertTrue(dismissed)
    }

    @Test fun rendersEveryBridgeStateInPlainWords() {
        val states = listOf(
            computer(supported = false, snapshot = null) to "Inbox is off",
            computer(snapshot = InboxSnapshot("waiting", "", emptyList(), 0, 0, 0)) to "Waiting",
            computer(snapshot = InboxSnapshot("receiving", "", emptyList(), 0, 0, 0)) to "Receiving",
            computer(snapshot = InboxSnapshot("low-disk", "", emptyList(), 0, 0, 0)) to "Disk nearly full",
            computer(snapshot = InboxSnapshot("other-bridge", "", emptyList(), 0, 0, 0)) to "Another bridge has the inbox",
            computer(snapshot = InboxSnapshot("error", "Tailscale isn't running or is logged out.", emptyList(), 0, 0, 0)) to "Tailscale not running",
            computer(connected = false, offlineWhy = "Tailscale is disconnected.") to "Offline",
        )
        var current by mutableStateOf(states[0].first)
        compose.setContent {
            GroveTheme {
                InboxContent(
                    computers = listOf(current),
                    tipSeen = true,
                    onDismissTip = {},
                    onAssign = { _, _, _, _ -> InboxAssignOutcome.Failed("unused") },
                    onRemove = { _, _ -> null },
                    onBack = {},
                    launch = {},
                    now = 1_000_000L,
                )
            }
        }
        for ((comp, expectedHeadline) in states) {
            current = comp
            compose.onNodeWithText(expectedHeadline).assertExists()
        }
    }

    @Test fun incompleteFileAsksConfirmationBeforeAssigningAndRemoveAsksConfirmation() {
        val complete = InboxFile("20261213-a-report.pdf", "report.pdf", 2048, "application/pdf", false, 940_000L, from = "pixel-phone")
        val incomplete = InboxFile("20261213-b-cut.bin", "cut.bin", 64, "application/octet-stream", false, 940_000L, incomplete = true)
        val pane = Pane("w1:p1", "w1", "quick-Thing", "Claude", "claude", "idle", "", chat = true)
        val target = InboxTarget("local", "Local", "demo", "quick-Thing", "idle", pane, "Claude", "demo/quick-Thing · claude · idle")

        var assignedConfirmed: Boolean? = null
        var removedFile: String? = null
        var picked: Pair<String, InboxFile>? = null

        compose.setContent {
            GroveTheme {
                InboxContent(
                    computers = listOf(
                        computer(
                            snapshot = InboxSnapshot("receiving", "", listOf(complete, incomplete), 2112, 10000, 1000),
                            runningAgents = listOf(target),
                        ),
                    ),
                    tipSeen = true,
                    onDismissTip = {},
                    picked = "b1" to incomplete,
                    onPick = { b, f -> picked = if (b != null && f != null) b to f else null },
                    onAssign = { _, f, _, confirmed ->
                        assignedConfirmed = confirmed
                        InboxAssignOutcome.OpenChat("b1", pane, "@/tmp/${f.name} ", InboxAssignedFile(f.file, "local", "demo", "quick-Thing", "/tmp/${f.name}", ".grove/attachments/${f.name}", f.name, f.bytes, f.type, f.image))
                    },
                    onRemove = { _, f ->
                        removedFile = f.file
                        null
                    },
                    onBack = {},
                    launch = { block -> runBlocking { block() } },
                    now = 1_000_000L,
                )
            }
        }

        // List row shows name, size, when, from device, and incomplete chip.
        compose.onNodeWithText("report.pdf").assertExists()
        compose.onNodeWithText("2.0 KB · 1 min ago · from pixel-phone").assertExists()
        compose.onNodeWithText("Possibly incomplete").assertExists()

        // Tapping Give to an agent on an incomplete file asks confirmation first.
        compose.onNodeWithText("Give to an agent").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Use possibly incomplete file?").assertExists()
        // Both the file sheet and the confirmation dialog have a "Give to an agent" button; click the dialog's.
        compose.onAllNodesWithText("Give to an agent").let { nodes ->
            nodes[nodes.fetchSemanticsNodes().size - 1].performSemanticsAction(SemanticsActions.OnClick)
        }

        // After confirming, the agent picker opens and picking the agent assigns with confirmed = true.
        compose.onNodeWithText("Running agents").assertExists()
        compose.onNodeWithText("Claude").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(true, assignedConfirmed)

        // Clicking Remove asks for confirmation before deleting.
        compose.onNodeWithText("Remove").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Remove cut.bin?").assertExists()
        compose.onAllNodesWithText("Remove").let { nodes ->
            nodes[nodes.fetchSemanticsNodes().size - 1].performSemanticsAction(SemanticsActions.OnClick)
        }
        assertEquals("20261213-b-cut.bin", removedFile)
    }
}
