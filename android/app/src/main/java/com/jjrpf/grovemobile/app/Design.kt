package com.jjrpf.grovemobile.app

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

// The look of web/style.css, in Compose: its tokens (colours, radii, type scale) and the pieces
// the Grove and Tickets pages are made of (large title, search box, filter chips, rounded cards
// with avatar rows, a floating pill tab bar, bottom sheets). The tokens live in GroveTheme.

internal val Panel @Composable get() = MaterialTheme.colorScheme.surface
internal val Panel2 @Composable get() = MaterialTheme.colorScheme.surfaceVariant
internal val Line @Composable get() = MaterialTheme.colorScheme.outlineVariant
internal val OnBg @Composable get() = MaterialTheme.colorScheme.onBackground
internal val Ok @Composable get() = Pal.ok.color()


/** Haptics are the phone's own setting: how firm the buzz under taps and results is, or none at all. */
internal val LocalHaptics = compositionLocalOf { "medium" }

private fun buzzOf(view: android.view.View, level: String, result: Boolean) {
    val kind = when (level) {
        "off" -> return
        "light" -> if (result) android.view.HapticFeedbackConstants.VIRTUAL_KEY else android.view.HapticFeedbackConstants.CLOCK_TICK
        "medium" -> if (result) android.view.HapticFeedbackConstants.LONG_PRESS else android.view.HapticFeedbackConstants.VIRTUAL_KEY
        else -> android.view.HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(kind)
    if (level == "strong" && result) view.postDelayed({ view.performHapticFeedback(kind) }, 90)
}

/** Plays the firmness the person just picked, so they feel it. */
internal fun buzzPreview(view: android.view.View, level: String) = buzzOf(view, level, true)

/** A short buzz for a tap, at the chosen firmness. */
@Composable
internal fun rememberBuzz(): () -> Unit {
    val level = LocalHaptics.current
    val view = androidx.compose.ui.platform.LocalView.current
    return remember(level, view) { { buzzOf(view, level, false) } }
}

/** A firmer buzz for results (a worktree finished, a refusal) and long-presses. */
@Composable
internal fun rememberBuzzLong(): () -> Unit {
    val level = LocalHaptics.current
    val view = androidx.compose.ui.platform.LocalView.current
    return remember(level, view) { { buzzOf(view, level, true) } }
}

@Composable
internal fun toneColor(t: Tone): Color = when (t) { Tone.Quiet -> Quiet; Tone.Ok -> Ok; Tone.Warn -> Warn; Tone.Bad -> Bad }

// ---- Header, search, filters ----

/** The large title with its page tools on the right (web's .large-bar). [note] is the small muted text beside the title. */
@Composable
fun LargeHeader(title: CharSequence, note: String? = null, noteBad: Boolean = false, onNote: (() -> Unit)? = null, tools: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 36.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp, color = OnBg)
        if (note != null) {
            Text(
                note, color = if (noteBad) Bad else Quiet, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp).weight(1f, fill = false).let { m -> if (onNote != null) m.clickable(onClick = onNote) else m },
            )
        }
        Spacer(Modifier.weight(1f))
        tools()
    }
}

/** A round 44dp tool button in the header. */
@Composable
fun ToolButton(description: CharSequence, onClick: () -> Unit, icon: @Composable () -> Unit) {
    val buzz = rememberBuzz()
    Box(
        Modifier.size(44.dp).clip(CircleShape).clickable(onClickLabel = description) { buzz(); onClick() }.semantics { contentDescription = description; role = Role.Button },
        contentAlignment = Alignment.Center,
    ) { icon() }
}

/** The filter chips under the search box (web's .filters): one is pressed. */
@Composable
fun FilterRow(chips: List<Pair<String, String>>, current: String, start: Dp = 22.dp, marks: Map<String, MarkStyle> = emptyMap(), onPick: (String) -> Unit) {
    if (chips.isEmpty()) return
    val buzz = rememberBuzz()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = start, end = start, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        chips.forEach { (k, label) ->
            val on = k == current
            Box(
                Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (on) OnBg.copy(alpha = 0.13f) else Panel)
                    .clickable { buzz(); onPick(k) }.padding(horizontal = 15.dp).semantics { role = Role.Tab; selected = on },
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    marks[k]?.let { MachineSquare(it, null, 20.dp) }
                    Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) OnBg else Quiet, maxLines = 1)
                }
            }
        }
    }
}

// ---- Groups, cards and rows ----

/** A group's title above its card (web's .group): small, bold, muted; [action] sits on the right (Prune). */
@Composable
fun GroupHeader(text: String, grove: String? = null, groveColor: Color? = null, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 12.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Quiet)
        if (grove != null) { Spacer(Modifier.width(8.dp)); GroveBadge(grove, groveColor ?: Quiet) }
        if (action != null) { Spacer(Modifier.weight(1f)); action() }
    }
}

/** The rounded card (22dp) a group's rows sit in. */
@Composable
fun GroupCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Panel), content = content)
}

/** The square at the start of a row; an epic's nested step has a smaller one. */
internal val ROW_SQUARE = 36.dp

/** The hairline between two rows, inset past the avatar. */
@Composable
fun RowDivider(start: Dp = 14.dp + ROW_SQUARE + 12.dp) {
    Box(Modifier.fillMaxWidth().padding(start = start, end = 16.dp).height(1.dp).background(Line))
}

/** A row of a card: avatar, main text and the right-hand end. Tap, and long-press for its sheet. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BoardRow(onClick: () -> Unit, onLong: (() -> Unit)? = null, nested: Boolean = false, avatar: (@Composable () -> Unit)?, end: (@Composable RowScope.() -> Unit)? = null, main: @Composable ColumnScope.() -> Unit) {
    val buzz = rememberBuzz()
    val buzzLong = rememberBuzzLong()
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = { buzz(); onClick() }, onLongClick = onLong?.let { { buzzLong(); it() } }, onLongClickLabel = onLong?.let { own("More actions") })
            .padding(start = if (nested) 40.dp else 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        avatar?.invoke()
        Column(Modifier.weight(1f), content = main)
        if (end != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = end)
    }
}

/** The repo's coloured letter (web's .avatar); [size] is a row's by default. */
@Composable
fun Avatar(name: String, size: Dp = ROW_SQUARE, term: Boolean = false) {
    val shape = RoundedCornerShape(if (size >= 46.dp) 13.dp else 11.dp)
    if (Shots.on) { Covered(Modifier.size(size).clip(shape)); return }
    Box(
        Modifier.size(size).clip(shape).background(if (term) Panel2 else Color(avatarColor(name))).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (term) Text(own(">_"), color = Quiet, fontSize = 15.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
        else Text(avatarLetter(name), color = Color.White, fontSize = (size.value * 0.48f).sp, fontWeight = FontWeight.Bold)
    }
}

/** The name line of a row: bold, one line, ellipsised only when it truly cannot fit (the full folder name is the point). */
@Composable
fun RowName(text: String) = Text(text, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = OnBg, softWrap = true)

@Composable
fun RowSub(text: String) {
    if (text.isNotEmpty()) Text(text, fontSize = 13.5.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** The small chip (web's .chip.small): PR state, epic, status, Started. */
@Composable
fun SmallChip(text: String, tone: Tone = Tone.Quiet, accent: Boolean = false, onClick: (() -> Unit)? = null) {
    val color = if (accent) Accent else toneColor(tone)
    Text(
        text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(if (accent) Accent.copy(alpha = 0.16f) else Panel2)
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/**
 * A machine's square (or a grove's, on a bridge with several): its symbol or emoji on its colour,
 * the person's pick from Settings. [name] is what a screen reader says (null when a label beside it already says it).
 */
@Composable
fun MachineSquare(mark: MarkStyle, name: String?, size: Dp = 22.dp) = Box(
    Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(Color(mark.color)).clearAndSetSemantics { if (name != null) contentDescription = name },
    contentAlignment = Alignment.Center,
) {
    val icon = mark.icon
    // A square's symbol may be the machine's initial: covered in screenshot mode.
    if (Shots.on) return@Box
    if (icon != null) Text(String(Character.toChars(icon)), color = Color.White, fontSize = (size.value * 0.62f).sp, fontFamily = MaterialIconsFont, maxLines = 1, softWrap = false)
    else Text(mark.text, color = Color.White, fontSize = (size.value * (if (mark.text.length > 1 && mark.text.all { it.isLetterOrDigit() }) 0.4f else 0.5f)).sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
}

/** Google's Material Icons font (Apache 2.0), for machine squares: each icon is one codepoint. */
val MaterialIconsFont = FontFamily(androidx.compose.ui.text.font.Font(com.jjrpf.grovemobile.R.font.material_icons))

/** The grove's coloured badge, shown with more than one grove. */
@Composable
fun GroveBadge(name: String, color: Color) =
    Text(name, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 2.dp))

val GROVE_COLORS = listOf(0xFF5FB3F9, 0xFFF0A35A, 0xFF7FD18A, 0xFFC88CF2, 0xFFF0707F, 0xFF4FD1C5)

/** The spinner shown on a working row (web's .spinner). */
@Composable
fun WorkingSpinner() {
    val t = rememberInfiniteTransition(label = "spin")
    val angle by t.animateFloat(0f, 360f, infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Restart), label = "angle")
    val c = Accent
    Box(Modifier.size(18.dp).rotate(angle).drawBehind {
        val w = 2.5.dp.toPx()
        drawArc(c.copy(alpha = 0.28f), 0f, 360f, false, topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w), style = Stroke(w))
        drawArc(c, -90f, 90f, false, topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w), style = Stroke(w, cap = StrokeCap.Round))
    }.semantics { contentDescription = own("Working"); stateDescription = own("In progress") })
}

/** A note card (web's .note): why something isn't drawn, or what a bridge said. */
@Composable
fun Note(text: String, bad: Boolean = false) =
    Text(text, color = if (bad) Bad else Quiet, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp).background(Panel, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp))

@Composable
fun EmptyNote(text: String) = Text(text, color = Quiet, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp))

@Composable
fun LinkButton(text: CharSequence, onClick: () -> Unit) {
    val buzz = rememberBuzz()
    Text(text, color = Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { buzz(); onClick() }.padding(horizontal = 4.dp, vertical = 6.dp))
}

// ---- The floating pill tab bar ----

data class TabSpec(val key: String, val label: CharSequence, val icon: IconKind, val badge: Int = 0)

/** The floating pill of pages (web's .tabbar), with the red needs-you badge. */
@Composable
fun FloatingTabBar(tabs: List<TabSpec>, current: String, onPick: (String) -> Unit, modifier: Modifier = Modifier, backdrop: Backdrop? = null) {
    if (tabs.size < 2) return
    val buzz = rememberBuzz()
    // Four tabs must fit a 360 dp phone: 4 x 80 plus gaps and padding is 342.
    val tabWidth = if (tabs.size > 3) 80.dp else 96.dp
    Row(
        modifier.navigationBarsPadding().padding(bottom = 14.dp)
            .shadow(14.dp, RoundedCornerShape(34.dp)).clip(RoundedCornerShape(34.dp)).let { if (backdrop != null) it.backdropBlur(backdrop, RoundedCornerShape(34.dp), Panel2.copy(alpha = Palette.TAB_BAR_TINT)) else it.background(Panel2) }
            .border(1.dp, OnBg.copy(alpha = 0.08f), RoundedCornerShape(34.dp)).padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.forEach { t ->
            val on = t.key == current
            Box(
                Modifier.width(tabWidth).clip(RoundedCornerShape(28.dp)).background(if (on) OnBg.copy(alpha = 0.09f) else Color.Transparent)
                    .clickable { buzz(); onPick(t.key) }.semantics { role = Role.Tab; selected = on; contentDescription = words(t.label, own(if (t.badge > 0) ", ${t.badge} need you" else "")) },
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(Modifier.padding(top = 8.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Icon(t.icon, if (on) Accent else Quiet, 26.dp)
                    Text(t.label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (on) Accent else Quiet)
                }
                if (t.badge > 0) Text(
                    if (t.badge > 99) "99+" else t.badge.toString(), color = Pal.onBadge.color(), fontSize = 12.sp, lineHeight = 20.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(start = tabWidth / 2 - 8.dp, top = 3.dp).defaultMinSize(minWidth = 20.dp, minHeight = 20.dp).background(Pal.badge.color(), RoundedCornerShape(10.dp)).padding(horizontal = 6.dp),
                )
            }
        }
    }
}

// ---- Bottom sheets ----

/** A bottom sheet (web's .sheet-card): rounded top, panel colour, scrolls when tall; a tall one stops below the status bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroveSheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val statusBar = WindowInsets.statusBars
    ModalBottomSheet(
        onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp), containerColor = Panel, scrimColor = Color.Black.copy(alpha = 0.6f),
        dragHandle = null,
        // The column pads for the navigation bar itself, so the sheet's own height is the column's.
        contentWindowInsets = { WindowInsets(0) },
    ) {
        Column(Modifier.belowTop { statusBar.getTop(this) + 12.dp.roundToPx() }.imePadding().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 20.dp).navigationBarsPadding(), content = content)
    }
}

/** Leaves at least [gap] of the height on offer free, so what is at the bottom of the screen never reaches its top. */
internal fun Modifier.belowTop(gap: androidx.compose.ui.unit.Density.() -> Int): Modifier = layout { measurable, c ->
    val p = measurable.measure(if (c.hasBoundedHeight) { val max = (c.maxHeight - gap()).coerceAtLeast(0); c.copy(minHeight = minOf(c.minHeight, max), maxHeight = max) } else c)
    layout(p.width, p.height) { p.place(0, 0) }
}

/**
 * A full-screen dialog window that sits edge-to-edge under the system bars with real insets, instead of
 * Compose's floating `Dialog` window whose `navigationBarsPadding()` reads zero while reaching under the bar.
 */
@Composable
internal fun FullScreenDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val parent = androidx.compose.runtime.rememberCompositionContext()
    val dark = Pal.dark
    val currentOnDismiss by androidx.compose.runtime.rememberUpdatedState(onDismissRequest)
    val currentContent by androidx.compose.runtime.rememberUpdatedState(content)
    val host = remember(context) {
        val dialog = androidx.activity.ComponentDialog(context, com.jjrpf.grovemobile.R.style.FullScreenDialog)
        dialog.setCanceledOnTouchOutside(false)
        dialog.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { currentOnDismiss() }
        })
        val composeView = androidx.compose.ui.platform.ComposeView(context).apply {
            setParentCompositionContext(parent)
            setContent {
                CompositionLocalProvider(androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides dialog) {
                    currentContent()
                }
            }
        }
        val win = dialog.window
        val root: android.view.View = if (win != null) {
            object : android.widget.FrameLayout(context), androidx.compose.ui.window.DialogWindowProvider {
                override val window: android.view.Window = win
            }.apply {
                addView(
                    composeView,
                    android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        } else {
            composeView
        }
        dialog.setContentView(root)
        win?.let { w ->
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
        }
        dialog to composeView
    }
    androidx.compose.runtime.SideEffect {
        host.first.window?.let { w ->
            val ctrl = androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
            ctrl.isAppearanceLightStatusBars = !dark
            ctrl.isAppearanceLightNavigationBars = !dark
        }
    }
    androidx.compose.runtime.DisposableEffect(host) {
        host.first.show()
        onDispose {
            host.second.disposeComposition()
            host.first.dismiss()
        }
    }
}

@Composable
fun SheetTitle(title: CharSequence, hint: CharSequence = "") {
    Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = OnBg)
    if (hint.isNotEmpty()) Text(hint, fontSize = 14.sp, color = Quiet, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp))
}

/** A key and its value, the value right-aligned (web's .kv). */
@Composable
fun SheetKv(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(k, color = Quiet, fontSize = 14.sp)
        Text(v, color = OnBg, fontSize = 14.sp, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}

/** A pill button (web's .btn): [primary] is the accent one, [danger] the red one. */
@Composable
fun PillButton(text: CharSequence, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true) {
    val buzz = rememberBuzz()
    val bg = when { primary -> Accent; danger -> Bad.copy(alpha = 0.18f); else -> Panel2 }
    val fg = when { primary -> MaterialTheme.colorScheme.onPrimary; danger -> Bad; else -> OnBg }
    Box(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(bg).clickable(enabled = enabled) { buzz(); onClick() }.padding(horizontal = 18.dp)
            .semantics { role = Role.Button },
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (enabled) fg else fg.copy(alpha = 0.45f), fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/** The vertical menu of a sheet (web's .menu): items split by hairlines, the destructive one in red. */
@Composable
fun SheetMenu(items: List<Triple<CharSequence, Boolean, () -> Unit>>) {
    if (items.isEmpty()) return
    val buzz = rememberBuzz()
    Column(Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(16.dp)).background(Panel2).padding(horizontal = 14.dp)) {
        items.forEachIndexed { i, (label, danger, go) ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
            // A label may carry a second line, a hint, after a newline.
            // subSequence keeps which words are the app's own.
            val cut = label.indexOf('\n')
            val head = if (cut < 0) label else label.subSequence(0, cut)
            val hint = if (cut < 0) "" else label.subSequence(cut + 1, label.length)
            Column(Modifier.fillMaxWidth().clickable { buzz(); go() }.padding(horizontal = 8.dp, vertical = 15.dp)) {
                Text(head, fontSize = 17.sp, color = if (danger) Bad else OnBg)
                if (hint.isNotEmpty()) Text(hint, fontSize = 13.sp, color = Quiet)
            }
        }
    }
}

/** A text field in a sheet (web's .sheet-card input): label above, 48dp pill. */
@Composable
fun SheetField(label: String, value: String, onChange: (String) -> Unit, placeholder: String = "", keyboard: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text) {
    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Quiet, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
    Box(Modifier.fillMaxWidth().height(48.dp).background(Panel2, RoundedCornerShape(16.dp)).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = Quiet, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
        BasicTextField(value, onChange, singleLine = true, textStyle = TextStyle(color = OnBg, fontSize = 16.sp), cursorBrush = SolidColor(Accent), keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth().semantics { contentDescription = label })
    }
}

// ---- Icons (drawn, so the app needs no icon library) ----

enum class IconKind { Plus, Gear, Search, Leaf, Ticket, Repos, Back, Inbox, Clip, Copy, Check, Usage, More, Close }

@Composable
fun Icon(kind: IconKind, tint: Color, size: Dp = 26.dp) {
    Box(Modifier.size(size).drawBehind { drawIcon(kind, tint) }.clearAndSetSemantics {})
}

private fun DrawScope.drawIcon(kind: IconKind, tint: Color) {
    val s = size.minDimension / 24f
    val stroke = Stroke(1.7f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(x: Float, y: Float) = Offset(x * s, y * s)
    when (kind) {
        IconKind.More -> { drawCircle(tint, 1.6f * s, p(5f, 12f)); drawCircle(tint, 1.6f * s, p(12f, 12f)); drawCircle(tint, 1.6f * s, p(19f, 12f)) }
        IconKind.Close -> { drawLine(tint, p(6f, 6f), p(18f, 18f), 1.7f * s, StrokeCap.Round); drawLine(tint, p(18f, 6f), p(6f, 18f), 1.7f * s, StrokeCap.Round) }
        IconKind.Plus -> { drawLine(tint, p(12f, 5f), p(12f, 19f), 1.7f * s, StrokeCap.Round); drawLine(tint, p(5f, 12f), p(19f, 12f), 1.7f * s, StrokeCap.Round) }
        IconKind.Back -> drawPath(Path().apply { moveTo(14.5f * s, 5.5f * s); lineTo(8f * s, 12f * s); lineTo(14.5f * s, 18.5f * s) }, tint, style = stroke)
        IconKind.Search -> { drawCircle(tint, 6.5f * s, p(11f, 11f), style = stroke); drawLine(tint, p(16f, 16f), p(20.5f, 20.5f), 1.7f * s, StrokeCap.Round) }
        IconKind.Gear -> {
            drawCircle(tint, 3.2f * s, p(12f, 12f), style = stroke)
            drawCircle(tint, 7.2f * s, p(12f, 12f), style = stroke)
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                drawLine(tint, p(12f + (7.2f * cos(a)).toFloat(), 12f + (7.2f * sin(a)).toFloat()), p(12f + (9.6f * cos(a)).toFloat(), 12f + (9.6f * sin(a)).toFloat()), 2.6f * s, StrokeCap.Round)
            }
        }
        IconKind.Leaf -> {
            drawLine(tint, p(12f, 20.5f), p(12f, 11.5f), 1.7f * s, StrokeCap.Round)
            drawPath(Path().apply { moveTo(12f * s, 11.5f * s); cubicTo(12f * s, 7.5f * s, 9f * s, 5f * s, 5f * s, 5f * s); cubicTo(5f * s, 9f * s, 7.5f * s, 11.5f * s, 12f * s, 11.5f * s) }, tint, style = stroke)
            drawPath(Path().apply { moveTo(12f * s, 14.5f * s); cubicTo(12f * s, 11.1f * s, 14.6f * s, 9f * s, 18f * s, 9f * s); cubicTo(18f * s, 12.4f * s, 15.9f * s, 14.5f * s, 12f * s, 14.5f * s) }, tint, style = stroke)
        }
        IconKind.Ticket -> { drawCircle(tint, 8.5f * s, p(12f, 12f), style = stroke); drawCircle(tint, 1.6f * s, p(12f, 12f), style = stroke) }
        IconKind.Inbox -> {
            drawPath(Path().apply {
                moveTo(5.5f * s, 5.1f * s); lineTo(2f * s, 12f * s); lineTo(2f * s, 18f * s); quadraticTo(2f * s, 20f * s, 4f * s, 20f * s); lineTo(20f * s, 20f * s)
                quadraticTo(22f * s, 20f * s, 22f * s, 18f * s); lineTo(22f * s, 12f * s); lineTo(18.5f * s, 5.1f * s); quadraticTo(17.9f * s, 4f * s, 16.8f * s, 4f * s)
                lineTo(7.2f * s, 4f * s); quadraticTo(6.1f * s, 4f * s, 5.5f * s, 5.1f * s); close()
            }, tint, style = stroke)
            drawPath(Path().apply { moveTo(22f * s, 12f * s); lineTo(16f * s, 12f * s); lineTo(14f * s, 15f * s); lineTo(10f * s, 15f * s); lineTo(8f * s, 12f * s); lineTo(2f * s, 12f * s) }, tint, style = stroke)
        }
        IconKind.Clip -> {
            fun r(cx: Float, cy: Float, rad: Float) = androidx.compose.ui.geometry.Rect((cx - rad) * s, (cy - rad) * s, (cx + rad) * s, (cy + rad) * s)
            drawPath(Path().apply {
                moveTo(20f * s, 11f * s); lineTo(11.8f * s, 19.2f * s); arcTo(r(8.3f, 15.7f, 5f), 45f, 180f, false)
                lineTo(13f * s, 4f * s); arcTo(r(15.35f, 6.35f, 3.3f), 225f, 180f, false)
                lineTo(9.4f * s, 16.9f * s); arcTo(r(8.2f, 15.7f, 1.7f), 45f, 180f, false)
                lineTo(14.5f * s, 7f * s)
            }, tint, style = stroke)
        }
        IconKind.Copy -> {
            drawRoundRect(tint, p(9f, 9f), androidx.compose.ui.geometry.Size(11f * s, 11f * s), androidx.compose.ui.geometry.CornerRadius(2f * s), style = stroke)
            drawPath(Path().apply { moveTo(5f * s, 15f * s); quadraticTo(4f * s, 15f * s, 4f * s, 14f * s); lineTo(4f * s, 6f * s); quadraticTo(4f * s, 4f * s, 6f * s, 4f * s); lineTo(14f * s, 4f * s); quadraticTo(15f * s, 4f * s, 15f * s, 5f * s) }, tint, style = stroke)
        }
        IconKind.Check -> drawPath(Path().apply { moveTo(5f * s, 12.5f * s); lineTo(10f * s, 17.5f * s); lineTo(19.5f * s, 7f * s) }, tint, style = stroke)
        IconKind.Usage -> {
            drawLine(tint, p(6f, 19f), p(6f, 13f), 2.6f * s, StrokeCap.Round)
            drawLine(tint, p(12f, 19f), p(12f, 5f), 2.6f * s, StrokeCap.Round)
            drawLine(tint, p(18f, 19f), p(18f, 10f), 2.6f * s, StrokeCap.Round)
        }
        IconKind.Repos -> {
            drawRoundRect(tint, p(4f, 4f), androidx.compose.ui.geometry.Size(16f * s, 16f * s), androidx.compose.ui.geometry.CornerRadius(3f * s), style = stroke)
            drawLine(tint, p(4f, 9.5f), p(20f, 9.5f), 1.7f * s, StrokeCap.Round)
        }
    }
}

/** Provides the person's haptics choice to every control below. */
@Composable
fun WithHaptics(level: String, content: @Composable () -> Unit) = CompositionLocalProvider(LocalHaptics provides level, content = content)


// ---- Pane header, Chat/Terminal switch, composer ----

/** A pane's header (web's .bar): the inbox button back to the list, its name and place, and its state as a pill. */
@Composable
fun PaneHeader(title: String, sub: String, status: String, onBack: () -> Unit, onMore: (() -> Unit)? = null, moreLabel: CharSequence = own("Worktree actions")) {
    val buzz = rememberBuzz()
    val bar = LocalPaneBar.current
    Column {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = own("Back to the list")) { buzz(); onBack() }.semantics { contentDescription = own("Back to the list") }, contentAlignment = Alignment.Center) { Icon(IconKind.Inbox, Accent, 26.dp) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, fontSize = 12.5.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val (bg, fg) = when (status) {
            "blocked" -> Warn.copy(alpha = 0.16f) to Warn
            "working", "done" -> Accent.copy(alpha = 0.16f) to Accent
            else -> Panel2 to Quiet
        }
        Text(status.replaceFirstChar { it.uppercase() }.ifEmpty { "Idle" }, Modifier.defaultMinSize(minWidth = 42.dp).background(bg, RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp), color = fg, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        // The worktree's sheet (finish, mode, usage, remove...), the same one a row's long-press opens.
        if (onMore != null) Box(Modifier.size(42.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = moreLabel) { buzz(); onMore() }.semantics { contentDescription = moreLabel }, contentAlignment = Alignment.Center) { Icon(IconKind.More, OnBg, 24.dp) }
    }
    bar?.invoke()
    }
}

/** The Chat / Terminal switch (web's .modes). */
@Composable
fun PaneModes(terminal: Boolean, onChat: () -> Unit, onTerminal: () -> Unit) {
    val buzz = rememberBuzz()
    Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 6.dp).fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(own("Chat") to !terminal, own("Terminal") to terminal).forEach { (label, on) ->
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(13.dp)).background(if (on) Panel2 else Color.Transparent)
                    .clickable(role = Role.Tab) { if (!on) { buzz(); if (label.text == "Chat") onChat() else onTerminal() } }.semantics { selected = on }.padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) { Text(label, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) OnBg else Quiet) }
        }
    }
}

/** The model chip and the context ring (web's .strip). */
@Composable
fun ChatStrip(model: String, pct: Int, onModel: () -> Unit = {}, onUsage: () -> Unit = {}, modelBusy: Boolean = false) {
    val buzz = rememberBuzz()
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        // While the agent works the model can't be switched: the chip is dimmed, and its tap says why (the Model sheet's title).
        Text(model, Modifier.height(34.dp).alpha(if (modelBusy) 0.45f else 1f).clip(RoundedCornerShape(17.dp)).clickable(role = Role.Button, onClickLabel = if (modelBusy) "The model can't be switched while the agent works" else "Choose the model") { buzz(); onModel() }.border(1.dp, OnBg.copy(alpha = 0.14f), RoundedCornerShape(17.dp)).padding(horizontal = 14.dp).wrapContentHeight(Alignment.CenterVertically), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        val color = if (pct >= 90) Bad else if (pct >= 70) Warn else Accent
        val track = Panel2
        Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).clickable(role = Role.Button, onClickLabel = own("Show usage")) { buzz(); onUsage() }.padding(start = 8.dp, end = 12.dp).semantics { contentDescription = "$pct percent of the context used" }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(24.dp).drawBehind {
                val w = 3.5f * size.minDimension / 28f
                val inset = w / 2
                val sz = androidx.compose.ui.geometry.Size(size.width - w, size.height - w)
                drawArc(track, 0f, 360f, false, androidx.compose.ui.geometry.Offset(inset, inset), sz, style = Stroke(w))
                if (pct > 0) drawArc(color, -90f, 360f * pct / 100f, false, androidx.compose.ui.geometry.Offset(inset, inset), sz, style = Stroke(w, cap = StrokeCap.Round))
            })
            Text("$pct%", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (pct >= 70) OnBg else Quiet)
        }
    }
}

/**
 * Lets a picture or file pasted (or sent by the keyboard, like a GIF or sticker) into the box become an attachment:
 * each item with a Uri goes to [onPaste] with its type. Text is left to the box. Without [onPaste] this changes nothing.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun Modifier.pasteReceiver(onPaste: ((android.net.Uri, String) -> Unit)?): Modifier =
    if (onPaste == null) this else this.contentReceiver { content ->
        val data = content.clipEntry.clipData
        var took = false
        for (i in 0 until data.itemCount) {
            val uri = data.getItemAt(i).uri ?: continue
            val mime = data.description.getMimeType(0)
            onPaste(uri, mime); took = true
        }
        if (took) null else content
    }

/** The message box: a round attach button, a pill to write in, a round send button (web's .compose). */
@Composable
fun Composer(text: String, onText: (String) -> Unit, placeholder: String, canSend: Boolean, onAttach: (() -> Unit)?, onSend: () -> Unit, working: Boolean = false, onStop: () -> Unit = {}, imeAction: ImeAction = ImeAction.Default, onImeAction: (() -> Unit)? = null, onPaste: ((android.net.Uri, String) -> Unit)? = null) {
    val buzz = rememberBuzz()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onAttach != null) Box(Modifier.size(44.dp).clip(CircleShape).border(1.dp, OnBg.copy(alpha = 0.14f), CircleShape).clickable(role = Role.Button, onClickLabel = own("Attach a photo or file")) { buzz(); onAttach() }.semantics { contentDescription = own("Attach a photo or file") }, contentAlignment = Alignment.Center) { Icon(IconKind.Clip, Quiet, 22.dp) }
        Box(Modifier.weight(1f).heightIn(min = 44.dp, max = 140.dp).border(1.dp, OnBg.copy(alpha = 0.14f), RoundedCornerShape(22.dp)).padding(horizontal = 16.dp, vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) Text(placeholder, color = Quiet, fontSize = 16.sp, modifier = Modifier.clearAndSetSemantics {})
            BasicTextField(
                text, onText, Modifier.fillMaxWidth().pasteReceiver(onPaste).semantics { contentDescription = placeholder }, textStyle = androidx.compose.ui.text.TextStyle(color = OnBg, fontSize = 16.sp),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(Accent), maxLines = 6,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences, imeAction = imeAction),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onAny = { onImeAction?.invoke() ?: defaultKeyboardAction(imeAction) }),
            )
        }
        // While the agent works and nothing is written, the button is a red stop that interrupts it; write something and it is send again (queued).
        if (working && !canSend) Box(
            Modifier.size(44.dp).clip(CircleShape).border(1.dp, Bad.copy(alpha = 0.8f), CircleShape)
                .clickable(role = Role.Button, onClickLabel = own("Stop the agent")) { buzz(); onStop() }
                .semantics { contentDescription = own("Stop the agent") },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(15.dp).background(Bad, RoundedCornerShape(3.dp))) }
        else Box(
            Modifier.size(44.dp).clip(CircleShape).border(1.dp, if (canSend) Accent.copy(alpha = 0.7f) else OnBg.copy(alpha = 0.14f), CircleShape)
                .clickable(enabled = canSend, role = Role.Button, onClickLabel = own("Send")) { buzz(); onSend() }
                .semantics { contentDescription = own("Send") },
            contentAlignment = Alignment.Center,
        ) { Text(own("\u2191"), color = if (canSend) Accent else Quiet.copy(alpha = 0.6f), fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clearAndSetSemantics {}) }
    }
}


// ---- Frosted bars: the page behind is drawn blurred under the bar ----

/**
 * The content a frosted bar blurs. The source records what it draws into one layer, shows it, and keeps a blurred
 * copy; a bar on top draws the part of that copy that lies under it. Below Android 12 there is no blur, so the
 * bar gets a firmer tint instead.
 */
@Stable
class Backdrop internal constructor(
    internal val source: androidx.compose.ui.graphics.layer.GraphicsLayer,
    internal val blurred: androidx.compose.ui.graphics.layer.GraphicsLayer,
    /** The source blurred more and more, for a frost that fades in. */
    internal val steps: List<androidx.compose.ui.graphics.layer.GraphicsLayer>,
    /** The blur of the content over a solid page colour: opaque, so nothing sharp shows through it. */
    internal val opaque: androidx.compose.ui.graphics.layer.GraphicsLayer,
) {
    /** The page colour the [opaque] layer is drawn over: the theme's, so a light page never frosts dark. */
    internal var base by mutableStateOf(Color.Black)
    internal var origin by mutableStateOf(Offset.Zero)
    /** Where the fading bar is (window coordinates): the stepped layers only cover this, not the whole screen. */
    internal var region by mutableStateOf(androidx.compose.ui.geometry.Rect.Zero)
}

internal const val FROST_STEPS = 20

@Composable
fun rememberBackdrop(radiusDp: Float = 18f): Backdrop {
    val source = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val blurred = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val opaque = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val steps = List(FROST_STEPS) { androidx.compose.ui.graphics.rememberGraphicsLayer() }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val px = with(density) { radiusDp.dp.toPx() }
    if (android.os.Build.VERSION.SDK_INT >= 31) {
        blurred.renderEffect = androidx.compose.ui.graphics.BlurEffect(px, px, androidx.compose.ui.graphics.TileMode.Clamp)
        opaque.renderEffect = androidx.compose.ui.graphics.BlurEffect(px, px, androidx.compose.ui.graphics.TileMode.Clamp)
        // Rising blur for a frost that fades in: none at the first step, about four times the base at the last.
        steps.forEachIndexed { i, l ->
            // The first step has no blur at all, so the frost fades in from nothing.
            val r = with(density) { ((i / (FROST_STEPS - 1f)) * radiusDp * 3.8f).dp.toPx() }
            l.renderEffect = if (r < 0.5f) null else androidx.compose.ui.graphics.BlurEffect(r, r, androidx.compose.ui.graphics.TileMode.Clamp)
        }
    }
    val base = MaterialTheme.colorScheme.background
    return remember(source, blurred) { Backdrop(source, blurred, steps, opaque) }.also { it.base = base }
}

/** Marks the content a [backdropBlur] bar sits over. */
fun Modifier.backdropSource(b: Backdrop): Modifier = this
    .onGloballyPositioned { b.origin = it.positionInWindow() }
    .drawWithContent {
        b.source.record { this@drawWithContent.drawContent() }
        drawLayer(b.source)
        b.blurred.record { drawLayer(b.source) }
        b.opaque.record { drawRect(b.base); drawLayer(b.source) }
        val r = b.region
        if (r.width >= 1f && r.height >= 1f) {
            val sz = androidx.compose.ui.unit.IntSize(r.width.toInt(), r.height.toInt())
            b.steps.forEach { st -> st.record(size = sz) { translate(b.origin.x - r.left, b.origin.y - r.top) { drawLayer(b.source) } } }
        }
    }

/**
 * A frosted background: the blurred [b] under this bar, in [shape], with [tint] over it. With [fadeIn] above zero
 * the frost starts clear at the top edge and is full by that fraction of the way down, in a few steps. With [opaque]
 * the blur is of the page over its own colour (the theme's background), so nothing sharp shows through.
 */
@Composable
fun Modifier.backdropBlur(b: Backdrop, shape: androidx.compose.ui.graphics.Shape, tint: Color, fadeIn: Float = 0f, opaque: Boolean = false): Modifier {
    var pos by remember { mutableStateOf(Offset.Zero) }
    val blur = android.os.Build.VERSION.SDK_INT >= 31
    return this.onGloballyPositioned {
        pos = it.positionInWindow()
        if (fadeIn > 0f) b.region = androidx.compose.ui.geometry.Rect(pos, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat()))
    }.drawBehind {
        val path = androidx.compose.ui.graphics.Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawBehind)) }
        clipPath(path) {
            val dx = b.origin.x - pos.x
            val dy = b.origin.y - pos.y
            // With a solid page colour the blur is of content over that colour: opaque, no sharp content shows through.
            if (blur && fadeIn <= 0f) translate(dx, dy) { drawLayer(if (opaque) b.opaque else b.blurred) }
            if (blur && fadeIn > 0f) {
                // The blurred layers have no background of their own: without a solid one the sharp text shows through.
                drawRect(tint.copy(alpha = 1f))
                val band = size.height * fadeIn / b.steps.size
                b.steps.forEachIndexed { i, layer ->
                    clipRect(top = i * band, bottom = (i + 1) * band) { drawLayer(layer) }
                }
                clipRect(top = size.height * fadeIn) { drawLayer(b.steps.last()) }
            }
            val t = if (blur) tint else tint.copy(alpha = 0.96f)
            if (fadeIn > 0f) drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(0f to Color.Transparent, fadeIn to t, 1f to t))
            else drawRect(t)
        }
    }
}
