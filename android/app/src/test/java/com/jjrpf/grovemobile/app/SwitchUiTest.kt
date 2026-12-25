package com.jjrpf.grovemobile.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The "Agent switches" sheet with more than one machine (a linked group's page). Made-up machines. */
@RunWith(RobolectricTestRunner::class)
class SwitchUiTest {
    @get:Rule val compose = createComposeRule()

    private val sent = ArrayList<Pair<String, JSONObject>>()

    private fun machine(bridge: String, name: String) = SwitchesOn(
        bridge, name, listOf(GroveInfo("local", "local", "", "", true)), mapOf("local" to SwitchRead("local", emptyList(), "")),
    ) { _, _, frame -> sent.add(bridge to JSONObject(frame("1"))) }

    @Test fun eachMachineHasItsNamedSectionAndItsOwnHandOver() {
        compose.setContent { GroveTheme { SwitchesSheet(listOf(machine("b1", "Lab-PC"), machine("b2", "Home-box")), onClose = {}) } }
        compose.onNodeWithText("Lab-PC").assertExists()
        compose.onNodeWithText("Home-box").assertExists()
        compose.onAllNodesWithText("Hand the Desk to another agent…")[1].performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Hand over").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("b2", sent.single().first)
        assertEquals("switch", sent.single().second.getString("action"))
        assertEquals(true, sent.single().second.getBoolean("desk"))
    }
}
