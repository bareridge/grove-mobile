package com.jjrpf.grovemobile.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screenshot mode (GH-108) masks in one place, Mask.kt. That only holds while nothing draws, names or
 * shows anything some other way, so this reads the sources: a screen that imports Compose's own
 * fails here.
 */
class ShotSourceTest {
    private val main = File("src/main/java/com/jjrpf/grovemobile/app")

    private val forbidden = listOf(
        """androidx\.compose\.material3\.(Text|TextField|OutlinedTextField)\b""",
        """androidx\.compose\.foundation\.text\.(BasicText|BasicTextField|BasicText2|ClickableText)\b""",
        """androidx\.compose\.foundation\.(Image|clickable|combinedClickable)\b""",
        """androidx\.compose\.ui\.semantics\.(semantics|clearAndSetSemantics|contentDescription|stateDescription|paneTitle|text|editableText|onClick|onLongClick)\b""",
        """androidx\.compose\.ui\.viewinterop\.AndroidView\b""",
        // A wildcard would bring Compose's own in unseen.
        """^import androidx\.compose\.(material3|foundation|foundation\.text|ui\.semantics)\.\*""",
        """\bdrawText\s*\(""",
    ).map { Regex(it) }

    /** Files that show pictures or words outside Compose, and mask them themselves or are never in the mode. */
    private val ownViews = setOf("SecretsUi.kt", "ShotCamera.kt")

    @Test fun `every screen goes through the mask`() {
        val files = main.walk().filter { it.extension == "kt" && it.name != "Mask.kt" }.toList()
        assertTrue("no sources found in ${main.absolutePath}", files.size > 30)
        val found = files.flatMap { f ->
            f.readLines().withIndex().filter { (_, line) -> forbidden.any { it.containsMatchIn(line) } }.map { (i, line) -> "${f.name}:${i + 1}: ${line.trim()}" }
        }
        assertTrue("Use Mask.kt's functions of the same name instead:\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test fun `no screen builds a view with words of its own`() {
        val view = Regex("""\b(TextView|EditText|Button|WebView)\s*\(\s*(ctx|context|activity)\b""")
        val web = setOf("VisualsUi.kt", "PreviewScreen.kt") // their web views are inside Mask's AndroidView, which takes them out
        val found = main.walk().filter { it.extension == "kt" && it.name !in ownViews && it.name !in web }.flatMap { f ->
            f.readLines().filter { view.containsMatchIn(it) }.map { "${f.name}: ${it.trim()}" }
        }.toList()
        assertTrue(found.joinToString("\n"), found.isEmpty())
    }
}
