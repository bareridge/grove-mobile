package com.jjrpf.grovemobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction

private val TermBg = Color(Palette.TERMINAL_BG)
private val TermFg = Color(Palette.TERMINAL_FG)
private val TermText = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)

/**
 * The pane's live screen, a blocked agent's choices, the key bar (the keys a phone keyboard lacks,
 * with Ctrl and Alt that stick to the next key), and the keyboard: direct (each key goes as typed)
 * or composed (a text box with the keyboard's own features, sent on Send). [mode] and [enterAfter]
 * are remembered per pane by the caller.
 */
@Composable
fun PaneScreen(
    client: BridgeClient, pane: Pane, scope: kotlinx.coroutines.CoroutineScope,
    mode: InputMode, onMode: (InputMode) -> Unit, enterAfter: Boolean, onEnterAfter: (Boolean) -> Unit,
    onChat: (() -> Unit)? = null, onMore: (() -> Unit)? = null, moreLabel: String = "Worktree actions", onBack: () -> Unit,
) {
    val link = remember(pane.id) { PaneLink(client, pane, scope) }
    DisposableEffect(link) { onDispose { link.close() } }
    val conn by client.conn.collectAsState()
    val closed by link.closed.collectAsState()
    val problem by link.problem.collectAsState()
    val prompt by link.prompt.collectAsState()
    val notice = paneNotice(closed, conn == Conn.Online)
    var armed by remember(pane.id) { mutableStateOf<StickyKey?>(null) }
    var more by remember { mutableStateOf(false) }
    val directFocus = remember { FocusRequester() }
    // Set when the person switches to direct: the box takes focus (and the keyboard comes up) once it is drawn.
    var focusDirect by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current

    Column(Modifier.fillMaxSize().background(Bg).imePadding()) {
        Column(Modifier.statusBarsPadding()) {
            PaneHeader((if (pane.agent.isEmpty()) pane.name else LocalAgents.current.book.label(client.bridge.id, pane)).ifEmpty { "Terminal" }, paneSub(pane), pane.status, onBack, onMore, moreLabel)
            if (onChat != null) PaneModes(terminal = true, onChat = onChat, onTerminal = {})
        }
        // A tap on the screen in direct mode brings the keyboard up, as on a desktop terminal.
        val tapToType = if (mode == InputMode.Direct) Modifier.clickable(onClickLabel = "Type into the terminal", indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) {
            try { directFocus.requestFocus() } catch (_: IllegalStateException) {}
            keyboard?.show()
        } else Modifier
        Terminal(link, Modifier.weight(1f).fillMaxWidth().then(tapToType))
        notice?.let { Text(it, color = Warn, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) }
        problem?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) }
        prompt?.let { PromptCard(it, onChoose = link::choose) }
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            KeyGrid(armed, more) { k ->
                when {
                    k.modifier != null -> armed = if (armed == k.modifier) null else k.modifier
                    k.more -> more = !more
                    else -> { link.type(barKey(k, armed)); armed = null }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ModeToggle(mode) { m -> onMode(m); focusDirect = m == InputMode.Direct }
                when (mode) {
                    InputMode.Direct -> {
                        DirectBox(link, pane, armed, onUsed = { armed = null }, focus = directFocus, modifier = Modifier.weight(1f))
                        if (focusDirect) LaunchedEffect(Unit) {
                            try { directFocus.requestFocus() } catch (_: IllegalStateException) {}
                            keyboard?.show()
                            focusDirect = false
                        }
                    }
                    InputMode.Composed -> {
                        EnterToggle(enterAfter, onEnterAfter)
                        Box(Modifier.weight(1f)) { ComposedBox(link, pane, enterAfter) }
                    }
                }
            }
        }
    }
}

/** The key bar: every main key on two rows (no scrolling), the arrows as an inverted T, and "more" for a third row. */
@Composable
private fun KeyGrid(armed: StickyKey?, more: Boolean, onKey: (BarKey) -> Unit) {
    val buzz = rememberBuzz()
    val rows = if (more) KeyBar.main + listOf(KeyBar.more) else KeyBar.main
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { k ->
                    val on = (k.modifier != null && k.modifier == armed) || (k.more && more)
                    val shape = RoundedCornerShape(10.dp)
                    Box(
                        Modifier.weight(1f).height(40.dp).clip(shape)
                            .background(if (on) Accent else Panel, shape)
                            .border(1.dp, if (on) Accent else Line, shape)
                            .clickable(role = Role.Button) { buzz(); onKey(k) }
                            .semantics { contentDescription = k.description; if (k.modifier != null || k.more) selected = on },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            k.label, color = if (on) MaterialTheme.colorScheme.onPrimary else OnBg, maxLines = 1,
                            fontSize = if (k.label.length > 3) 13.sp else 16.sp, fontWeight = FontWeight.SemiBold,
                            fontFamily = if (k.text != null) FontFamily.Monospace else null,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
        }
    }
}

/** Switches between direct and composed typing: a pill naming the mode in use. */
@Composable
private fun ModeToggle(mode: InputMode, onMode: (InputMode) -> Unit) {
    val buzz = rememberBuzz()
    val next = if (mode == InputMode.Direct) InputMode.Composed else InputMode.Direct
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier.height(44.dp).clip(shape).background(Panel, shape).border(1.dp, Line, shape)
            .clickable(role = Role.Switch, onClickLabel = if (next == InputMode.Direct) "Type key by key" else "Write, then send") { buzz(); onMode(next) }
            .semantics {
                contentDescription = if (mode == InputMode.Direct) "Typing: direct, each key as typed" else "Typing: composed, sent on Send"
                stateDescription = if (mode == InputMode.Direct) "Direct" else "Composed"
            }
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(if (mode == InputMode.Direct) "Direct" else "Text", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = OnBg)
        Text("⇄ " + if (mode == InputMode.Direct) "keys" else "on send", fontSize = 10.sp, color = Quiet)
    }
}

/** Whether Send presses Enter after the text (on: the line runs; off: it is only typed). */
@Composable
private fun EnterToggle(on: Boolean, onChange: (Boolean) -> Unit) {
    val buzz = rememberBuzz()
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(if (on) Accent.copy(alpha = 0.16f) else Color.Transparent, CircleShape)
            .border(1.dp, if (on) Accent.copy(alpha = 0.7f) else OnBg.copy(alpha = 0.14f), CircleShape)
            .toggleable(on, role = Role.Switch, onValueChange = { buzz(); onChange(it) })
            .semantics { contentDescription = "Enter after sending"; stateDescription = if (on) "On" else "Off, the text is only typed" },
        contentAlignment = Alignment.Center,
    ) { Text("⏎", color = if (on) Accent else Quiet, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clearAndSetSemantics {}) }
}

/**
 * Direct typing: a box the keyboard writes into, whose every change goes to the terminal at once
 * ([DirectInput] turns it into text, backspaces and Enter). Autocorrect is off and nothing is
 * capitalised, so what is typed is what the terminal gets.
 */
@Composable
private fun DirectBox(link: PaneLink, pane: Pane, armed: StickyKey?, onUsed: () -> Unit, focus: FocusRequester, modifier: Modifier = Modifier) {
    val input = remember(pane.id) { DirectInput() }
    fun atEnd() = TextFieldValue(input.boxText, TextRange(input.boxText.length))
    var box by remember(pane.id) { mutableStateOf(atEnd()) }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier.height(44.dp).border(1.dp, if (focused) Accent.copy(alpha = 0.7f) else OnBg.copy(alpha = 0.14f), shape).padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            when {
                armed != null -> "${armed.name} + the next key"
                focused -> "Keys go straight to ${pane.agent.ifEmpty { "the terminal" }}"
                else -> "Tap to type into ${pane.agent.ifEmpty { "the terminal" }}"
            },
            color = Quiet, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        BasicTextField(
            box,
            onValueChange = { v ->
                if (v.text != box.text) {
                    link.type(input.change(v.text, armed))
                    if (input.usedModifier) onUsed()
                }
                // Keep the keyboard's own state (a word being composed) while the box is as it says; otherwise start again at the end.
                box = if (v.text == input.boxText && v.selection.collapsed && v.selection.start == v.text.length) v else atEnd()
            },
            // The box is there for the keyboard, not to be read: its text is drawn clear, over the hint.
            textStyle = TextStyle(color = Color.Transparent, fontSize = 15.sp),
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Text, imeAction = ImeAction.Default),
            modifier = Modifier.fillMaxSize().focusRequester(focus).onFocusChanged { focused = it.isFocused }
                .onPreviewKeyEvent { e ->
                    val key = hardwareKey(e) ?: return@onPreviewKeyEvent false
                    if (e.type == KeyEventType.KeyDown) {
                        link.type(if (key.contains('+')) listOf(Typed.Keys(listOf(key))) else barKey(BarKey(key, key), armed))
                        if (armed != null) onUsed()
                    }
                    true
                }
                .semantics { contentDescription = "Keys typed here go straight to the terminal" },
        )
    }
}

/** Keys of a hardware keyboard the text box would otherwise swallow (and Ctrl or Alt with a letter or digit), by the bridge's names. */
private fun hardwareKey(e: KeyEvent): String? {
    if (e.isCtrlPressed || e.isAltPressed) {
        val code = e.key.nativeKeyCode
        val base = when (code) {
            in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z -> ('a' + (code - android.view.KeyEvent.KEYCODE_A)).toString()
            in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> ('0' + (code - android.view.KeyEvent.KEYCODE_0)).toString()
            else -> null
        }
        if (base != null) return (if (e.isCtrlPressed) "ctrl+" else "") + (if (e.isAltPressed) "alt+" else "") + base
    }
    return namedKey(e)
}

private fun namedKey(e: KeyEvent): String? = when (e.key) {
    Key.DirectionUp -> "up"
    Key.DirectionDown -> "down"
    Key.DirectionLeft -> "left"
    Key.DirectionRight -> "right"
    Key.Escape -> "esc"
    Key.Tab -> "tab"
    Key.MoveHome -> "home"
    Key.MoveEnd -> "end"
    Key.PageUp -> "pageup"
    Key.PageDown -> "pagedown"
    Key.Delete -> "delete"
    else -> null
}

/** Composed typing: a normal text box (autocorrect, suggestions, swipe typing), sent on Send, with Enter after it or not. */
@Composable
private fun ComposedBox(link: PaneLink, pane: Pane, enterAfter: Boolean) {
    var text by rememberSaveable(pane.id) { mutableStateOf("") }
    fun submit() {
        if (text.isEmpty() && !enterAfter) return
        link.sendText(text, submit = enterAfter)
        text = ""
    }
    Composer(
        text, { text = it }, "Type to ${pane.agent.ifEmpty { "the terminal" }}",
        canSend = text.isNotEmpty() || enterAfter, onAttach = null, onSend = ::submit,
        imeAction = ImeAction.Send, onImeAction = ::submit,
    )
}

@Composable
private fun PromptCard(p: ScreenPrompt, onChoose: (PromptOption) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).background(Panel, RoundedCornerShape(10.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Waiting for you", color = Warn, style = MaterialTheme.typography.labelLarge)
        if (p.context.isNotBlank()) Text(p.context.trim().takeLast(600), style = TermText, color = MaterialTheme.colorScheme.onSurface)
        if (p.options.isEmpty()) Text("The choices couldn't be read. Use the keys below, or Esc.", color = Quiet, style = MaterialTheme.typography.bodySmall)
        p.options.forEach { o ->
            val picked = o.index == p.selected
            Button(
                onClick = { onChoose(o) }, modifier = Modifier.fillMaxWidth(),
                colors = if (picked) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
            ) { Text(o.label, maxLines = 2) }
        }
    }
}

/** Fits the pane's screen to the room it is given and draws it. */
@Composable
private fun Terminal(link: PaneLink, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val rev by link.rev.collectAsState()
    val cell = remember { measurer.measure("M", TermText).size }
    BoxWithConstraints(modifier.background(TermBg)) {
        val padPx = with(LocalDensity.current) { 6.dp.toPx() }
        val cols = ((constraints.maxWidth - 2 * padPx) / cell.width).toInt()
        val rows = ((constraints.maxHeight - 2 * padPx) / cell.height).toInt()
        LaunchedEffect(cols, rows) { link.resize(cols, rows) }
        val lines = remember(rev) { screenText(link.screen) }
        Text(lines, style = TermText, softWrap = false, color = TermFg, modifier = Modifier.padding(6.dp).then(if (lines.text.isBlank()) Modifier.semantics { contentDescription = "Terminal" } else Modifier))
    }
}

private fun screenText(s: TerminalScreen): AnnotatedString = buildAnnotatedString {
    for (y in 0 until s.rows) {
        val cursorRow = s.cursorVisible && y == s.cursorY
        var x = 0
        while (x < s.cols) {
            val c = s.cell(x, y)
            val onCursor = cursorRow && x == s.cursorX
            var end = x + 1
            // A run is cells that look alike; the cursor's cell stands alone.
            while (!onCursor && end < s.cols && !(cursorRow && end == s.cursorX) && s.cell(end, y).let { it.fg == c.fg && it.bg == c.bg && it.attrs == c.attrs }) end++
            val run = StringBuilder()
            for (i in x until end) run.appendCodePoint(s.cell(i, y).ch.let { if (it < 32) 32 else it })
            withStyle(cellStyle(c, onCursor)) { append(run.toString()) }
            x = end
        }
        if (y < s.rows - 1) append('\n')
    }
}

private fun cellStyle(c: TerminalScreen.Cell, cursor: Boolean): SpanStyle {
    var fg = if (c.fg == -1) null else Color(ansiRgb(c.fg) or 0xFF000000.toInt())
    var bg = if (c.bg == -1) null else Color(ansiRgb(c.bg) or 0xFF000000.toInt())
    val reversed = (c.attrs and TerminalScreen.REVERSE) != 0
    if (reversed != cursor) {
        val f = fg ?: TermFg
        fg = bg ?: TermBg
        bg = f
    }
    return SpanStyle(
        color = fg ?: Color.Unspecified,
        background = bg ?: Color.Unspecified,
        fontWeight = if (c.attrs and TerminalScreen.BOLD != 0) FontWeight.Bold else null,
        fontStyle = if (c.attrs and TerminalScreen.ITALIC != 0) FontStyle.Italic else null,
        textDecoration = when {
            c.attrs and TerminalScreen.UNDERLINE != 0 && c.attrs and TerminalScreen.STRIKE != 0 -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
            c.attrs and TerminalScreen.UNDERLINE != 0 -> TextDecoration.Underline
            c.attrs and TerminalScreen.STRIKE != 0 -> TextDecoration.LineThrough
            else -> null
        },
    )
}

private val basic = intArrayOf(
    0x1A1B26, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xA9B1D6,
    0x414868, 0xFF899D, 0xB9F27C, 0xFF9E64, 0x7DA6FF, 0xC0A8FF, 0xA4DAFF, 0xC0CAF5,
)

/** A terminal colour (`TerminalScreen`'s encoding, not the default) as 0xRRGGBB. */
internal fun ansiRgb(color: Int): Int = when {
    color and TerminalScreen.TRUE != 0 -> color and 0xFFFFFF
    color < 16 -> basic[color.coerceAtLeast(0)]
    color < 232 -> {
        val i = color - 16
        fun level(v: Int) = if (v == 0) 0 else 55 + 40 * v
        (level(i / 36) shl 16) or (level(i / 6 % 6) shl 8) or level(i % 6)
    }
    else -> (8 + 10 * (color - 232)).let { (it shl 16) or (it shl 8) or it }
}
