package com.jjrpf.grovemobile.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The copy buttons, drawn by Compose under Robolectric: what lands on the clipboard and the "Copied" state. */
@RunWith(RobolectricTestRunner::class)
class CopyButtonUiTest {
    @get:Rule val compose = createComposeRule()

    private fun clip(): String {
        val cm = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return cm.primaryClip!!.getItemAt(0).text.toString()
    }

    @Test fun aCodeBlockCopiesExactlyItsText() {
        val code = "if [ \"\$a\" != '<b>' ]; then\n\techo \"tab\\there\" && exit 1\nfi"
        compose.setContent { Markdown("Here:\n\n```sh\n$code\n```\n\nAnd **more**.") }
        compose.onNodeWithText("Copy").performClick()
        assertEquals(code, clip())
        compose.onNodeWithText("Copied").assertExists()
        compose.mainClock.advanceTimeBy(COPIED_MS + 100)
        compose.onNodeWithText("Copy").assertExists()
    }

    @Test fun everyCodeBlockHasItsOwnButton() {
        compose.setContent { Markdown("```\none\n```\n\ntext\n\n```py\ntwo = 2\n```") }
        compose.onAllNodesWithContentDescription("Copy code").assertCountEquals(2)
        compose.onAllNodesWithContentDescription("Copy code")[1].performClick()
        assertEquals("two = 2", clip())
    }

    @Test fun copyMessageCopiesTheMarkdownAsWritten() {
        val text = "See `x` and **y**:\n\n- one\n- two"
        compose.setContent { CopyButton(copyText(ChatItem("1", "assistant", text = text)), "Copy message", showLabel = false) }
        compose.onNodeWithContentDescription("Copy message").performClick()
        assertEquals(text, clip())
    }
}
