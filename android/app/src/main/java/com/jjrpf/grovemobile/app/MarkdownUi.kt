package com.jjrpf.grovemobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp


/** Spans as styled text: bold, italics, strikethrough, code chips and tappable links. */
@Composable
internal fun annotate(spans: List<Span>): AnnotatedString {
    val accent = Accent
    val chip = Panel2
    return buildAnnotatedString {
        for (s in spans) {
            val style = SpanStyle(
                fontWeight = if (s.bold) FontWeight.Bold else null,
                fontStyle = if (s.italic) FontStyle.Italic else null,
                fontFamily = if (s.code) FontFamily.Monospace else null,
                fontSize = if (s.code) 14.sp else TextUnitUnspecified,
                background = if (s.code) chip else Color.Unspecified,
                textDecoration = if (s.strike) TextDecoration.LineThrough else null,
            )
            val text = if (s.code) " ${s.text} " else if (s.image) "🖼 ${s.text}" else s.text
            if (s.link != null) {
                withLink(LinkAnnotation.Url(s.link, TextLinkStyles(SpanStyle(color = accent, textDecoration = if (s.strike) TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough)) else TextDecoration.Underline)))) {
                    withStyle(style) { append(text) }
                }
            } else withStyle(style) { append(text) }
        }
    }
}

private val TextUnitUnspecified = androidx.compose.ui.unit.TextUnit.Unspecified

/** Markdown drawn the way the web app draws it: spaced blocks, hanging list markers, quotes with a bar, code blocks, tables. */
@Composable
fun Markdown(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { ChatMarkdown.blocks(text) }
    MdBlocks(blocks, modifier, 0)
}

@Composable
private fun MdBlocks(blocks: List<Block>, modifier: Modifier, depth: Int) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (b in blocks) MdBlock(b, depth)
    }
}

@Composable
private fun MdBlock(b: Block, depth: Int) {
    when (b) {
        is Block.Para -> Text(annotate(b.spans), lineHeight = 22.sp)
        is Block.Heading -> Text(
            annotate(b.spans), fontWeight = FontWeight.Bold, lineHeight = (headingSize(b.level) + 6).sp, fontSize = headingSize(b.level).sp,
            color = if (b.level == 6) Quiet else Color.Unspecified, modifier = Modifier.padding(top = if (b.level <= 2) 6.dp else 4.dp),
        )
        is Block.Code -> CodeBlock(b)
        is Block.Rule -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(Line))
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(Line, RoundedCornerShape(2.dp)))
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides Quiet) {
                MdBlocks(b.blocks, Modifier.padding(start = 10.dp), depth)
            }
        }
        is Block.Items -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            b.items.forEachIndexed { i, item ->
                Row {
                    val marker = when {
                        item.task != null -> if (item.task) "☑" else "☐"
                        b.ordered -> "${b.start + i}."
                        depth == 0 -> "•"
                        depth == 1 -> "◦"
                        else -> "▪"
                    }
                    Text(marker, Modifier.width(if (b.ordered) 28.dp else 20.dp).padding(start = if (b.ordered) 0.dp else 4.dp), color = if (item.task == true) Accent else Quiet, textAlign = if (b.ordered) TextAlign.End else TextAlign.Start, lineHeight = 22.sp)
                    MdBlocks(item.blocks, Modifier.weight(1f).padding(start = if (b.ordered) 6.dp else 2.dp), depth + 1)
                }
            }
        }
        is Block.Table -> MdTable(b)
    }
}

private fun headingSize(level: Int) = when (level) { 1 -> 22; 2 -> 20; 3 -> 18; 4 -> 16; else -> 15 }

@Composable
private fun CodeBlock(b: Block.Code) {
    Column(Modifier.fillMaxWidth().background(Pal.codeBg.color(), RoundedCornerShape(10.dp)).border(1.dp, Line, RoundedCornerShape(10.dp))) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(b.lang, Modifier.weight(1f), color = Quiet, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            CopyButton(b.text, "Copy code")
        }
        Text(
            b.text, Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
            fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, softWrap = false,
        )
    }
}

/**
 * Puts exactly [text] on the clipboard (no line numbers, no styling) and shows "Copied" for a moment.
 * Kept out of any text selection around it, so selecting a message never picks up the button's word.
 */
@Composable
internal fun CopyButton(text: String, description: String, modifier: Modifier = Modifier, showLabel: Boolean = true) {
    val clipboard = LocalClipboardManager.current
    val buzz = rememberBuzz()
    var copies by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copies) { if (copies > 0) { copied = true; kotlinx.coroutines.delay(COPIED_MS); copied = false } }
    DisableSelection {
        Row(
            modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClickLabel = description) { clipboard.setText(AnnotatedString(text)); buzz(); copies++ }
                .semantics(mergeDescendants = true) { contentDescription = description; stateDescription = if (copied) "Copied" else "" }
                .testTag("copy")
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(if (copied) IconKind.Check else IconKind.Copy, if (copied) Accent else Quiet, 16.dp)
            if (showLabel) Text(if (copied) "Copied" else "Copy", color = if (copied) Accent else Quiet, fontSize = 12.sp)
        }
    }
}

internal const val COPIED_MS = 1500L

@Composable
private fun MdTable(t: Block.Table) {
    val widths = remember(t) {
        List(t.header.size) { c ->
            val longest = (listOf(t.header[c]) + t.rows.map { it[c] }).maxOf { cell -> cell.sumOf { s -> s.text.length } }
            (longest * 8 + 28).coerceIn(72, 260).dp
        }
    }
    Column(Modifier.horizontalScroll(rememberScrollState()).border(1.dp, Line, RoundedCornerShape(10.dp)).background(Panel, RoundedCornerShape(10.dp))) {
        MdRow(t.header, t.align, widths, header = true)
        t.rows.forEach { r -> Box(Modifier.fillMaxWidth().height(1.dp).background(Line)); MdRow(r, t.align, widths, header = false) }
    }
}

@Composable
private fun MdRow(cells: List<List<Span>>, align: List<Align>, widths: List<Dp>, header: Boolean) {
    Row(Modifier.then(if (header) Modifier.background(Panel2, RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)) else Modifier)) {
        cells.forEachIndexed { c, spans ->
            Text(
                annotate(spans), Modifier.widthIn(min = widths[c], max = widths[c]).padding(horizontal = 10.dp, vertical = 8.dp),
                fontWeight = if (header) FontWeight.SemiBold else null, fontSize = 14.sp,
                textAlign = when (align.getOrElse(c) { Align.Start }) { Align.Start -> TextAlign.Start; Align.Center -> TextAlign.Center; Align.End -> TextAlign.End },
            )
        }
    }
}
