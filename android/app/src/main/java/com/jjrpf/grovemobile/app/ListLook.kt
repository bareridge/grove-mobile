package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jjrpf.grovemobile.BuildConfig

// How the Grove and Tickets lists are laid out. Several designs are here at once so they can be tried on a
// real phone: the edge build lets a person switch between them, a stable release always wears [ListLook.STABLE].
// Once one is chosen the others are deleted, with this switch.

/** The header over a list. */
enum class HeaderLook(val key: String, val label: String) {
    Classic("classic", "Old"), Bar("bar", "One line"), Search("search", "Search bar"), Two("two", "Two lines");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Bar }
}

/** The rows of a list, with their sizes. */
enum class RowLook(val key: String, val label: String, val avatar: Dp, val nestedAvatar: Dp, val padV: Dp, val padH: Dp, val nameSize: Float, val minHeight: Dp) {
    Classic("classic", "Old", 46.dp, 36.dp, 12.dp, 16.dp, 17f, 0.dp),
    Slim("slim", "Two lines", 36.dp, 30.dp, 8.dp, 14.dp, 16f, 0.dp),
    Line("line", "One line", 26.dp, 22.dp, 6.dp, 14.dp, 15.5f, 44.dp);

    val classic get() = this == Classic

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Slim }
}

data class ListLook(val header: HeaderLook, val rows: RowLook) {
    companion object {
        /** What the stable build shows, whatever is saved: the look people know, until one of the others is chosen. */
        val STABLE = ListLook(HeaderLook.Classic, RowLook.Classic)

        /** Where the designs can be tried: the edge app, and a debug build (a PR's own, for the virtual phone). */
        val TRYING = BuildConfig.RELEASE_CHANNEL == "edge" || BuildConfig.DEBUG

        /** The look to wear: the choice in Settings where the designs are being tried, else the stable one. */
        fun of(settings: Settings, trying: Boolean = TRYING) = if (trying) ListLook(settings.headerLook, settings.rowLook) else STABLE
    }
}

internal val LocalListLook = compositionLocalOf { ListLook.STABLE }

/** What a page's header says besides its search and filters. */
internal class HeaderInfo(val title: String, val note: String, val noteBad: Boolean, val onNote: () -> Unit, val tools: @Composable RowScope.() -> Unit, val banner: @Composable () -> Unit = {})

/** One choice of filter chips: [name] heads it in a menu, and the first chip is "everything". */
internal class FilterSet(val name: String, val chips: List<Pair<String, String>>, val current: String, val marks: Map<String, MarkStyle> = emptyMap(), val onPick: (String) -> Unit)

/** What the filter button says: the picked chips, or "All" when nothing is filtered out. */
internal fun filterSummary(picked: List<Pair<List<Pair<String, String>>, String>>): String =
    picked.filter { (chips, current) -> chips.isNotEmpty() && current != chips.first().first }
        .mapNotNull { (chips, current) -> chips.firstOrNull { it.first == current }?.second }.joinToString(" · ").ifEmpty { "All" }

/** A list page's title, search and filters, in the chosen look. The last of [sets] is the page's own filter. */
@Composable
internal fun ListHeader(info: HeaderInfo, query: String, onQuery: (String) -> Unit, placeholder: String, sets: List<FilterSet>) {
    val shown = sets.filter { it.chips.isNotEmpty() }
    when (LocalListLook.current.header) {
        HeaderLook.Classic -> {
            LargeHeader(info.title, info.note, noteBad = info.noteBad, onNote = info.onNote, tools = info.tools)
            info.banner()
            sets.dropLast(1).forEach { s -> FilterRow(s.chips, s.current, marks = s.marks, onPick = s.onPick) }
            SearchBox(query, onQuery, placeholder)
            sets.lastOrNull()?.let { s -> FilterRow(s.chips, s.current, marks = s.marks, onPick = s.onPick) }
        }
        HeaderLook.Bar -> { TitleLine(info, query, onQuery, placeholder) { FilterButton(shown) }; info.banner() }
        HeaderLook.Two -> {
            TitleLine(info, query, onQuery, placeholder) {}
            FilterLine(shown)
            info.banner()
        }
        HeaderLook.Search -> {
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                ToolButton("Back to the bridges", info.onNote) { Icon(IconKind.Back, Quiet, 24.dp) }
                Row(Modifier.weight(1f).height(44.dp).background(Panel, RoundedCornerShape(22.dp)).padding(start = 14.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(IconKind.Search, Quiet, 18.dp)
                    Spacer(Modifier.width(8.dp))
                    // The box also says where this is: the machine's name, in red while it is away.
                    SearchInput(query, onQuery, placeholder, hint = if (info.noteBad) info.note else "Search ${info.note}", hintBad = info.noteBad, modifier = Modifier.weight(1f))
                    if (query.isNotEmpty()) ToolButton("Clear the search", { onQuery("") }) { Icon(IconKind.Close, Quiet, 18.dp) }
                    FilterButton(shown)
                }
                info.tools(this)
            }
            info.banner()
        }
    }
}

/** One line: the title and where it is, [extra], a search button and the page's tools. Searching takes the line over. */
@Composable
private fun TitleLine(info: HeaderInfo, query: String, onQuery: (String) -> Unit, placeholder: String, extra: @Composable () -> Unit) {
    var searching by rememberSaveable { mutableStateOf(false) }
    val open = searching || query.isNotEmpty()
    val close = { searching = false; onQuery("") }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 2.dp).height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        if (open) {
            BackHandler(onBack = close)
            val focus = remember { FocusRequester() }
            // Opening the search brings the keyboard up; a page that only still has a search in it doesn't.
            LaunchedEffect(searching) { if (searching) runCatching { focus.requestFocus() } }
            Row(Modifier.weight(1f).height(40.dp).background(Panel, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(IconKind.Search, Quiet, 18.dp)
                Spacer(Modifier.width(8.dp))
                SearchInput(query, onQuery, placeholder, modifier = Modifier.weight(1f).focusRequester(focus))
            }
            ToolButton("Close the search", close) { Icon(IconKind.Close, OnBg, 22.dp) }
            extra()
        } else {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = "Back to the bridges", onClick = info.onNote), verticalAlignment = Alignment.CenterVertically) {
                Text(info.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = OnBg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text(info.note, color = if (info.noteBad) Bad else Quiet, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 9.dp).weight(1f, fill = false))
            }
            extra()
            ToolButton(placeholder.trimEnd('…'), { searching = true }) { Icon(IconKind.Search, OnBg, 23.dp) }
            info.tools(this)
        }
    }
}

@Composable
private fun SearchInput(value: String, onChange: (String) -> Unit, placeholder: String, hint: String = placeholder, hintBad: Boolean = false, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Text(hint, color = if (hintBad) Bad else Quiet, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clearAndSetSemantics {})
        BasicTextField(
            value, onChange, singleLine = true, textStyle = TextStyle(color = OnBg, fontSize = 15.sp), cursorBrush = SolidColor(Accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder },
        )
    }
}

/** All the filters behind one small button that says what is picked; lit while something is filtered out. */
@Composable
private fun FilterButton(sets: List<FilterSet>) {
    if (sets.isEmpty()) return
    val buzz = rememberBuzz()
    var open by remember { mutableStateOf(false) }
    val words = filterSummary(sets.map { it.chips to it.current })
    val on = words != "All"
    Box {
        Row(
            Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (on) Accent.copy(alpha = 0.16f) else Panel2).clickable(role = Role.Button, onClickLabel = "Choose what is shown") { buzz(); open = true }
                .padding(start = 13.dp, end = 9.dp).semantics(mergeDescendants = true) { contentDescription = "Shown: $words" },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(words, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = if (on) Accent else Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp).clearAndSetSemantics {})
            Spacer(Modifier.width(3.dp))
            Icon(IconKind.Down, if (on) Accent else Quiet, 16.dp)
        }
        DropdownMenu(open, { open = false }) {
            sets.forEach { s ->
                if (sets.size > 1) Text(s.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Quiet, modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp))
                s.chips.forEach { (k, label) ->
                    DropdownMenuItem(
                        { Text(label, color = if (k == s.current) Accent else OnBg) }, { buzz(); open = false; s.onPick(k) },
                        modifier = Modifier.semantics { selected = k == s.current },
                        leadingIcon = s.marks[k]?.let { m -> { MachineSquare(m, null, 20.dp) } },
                        trailingIcon = if (k == s.current) ({ Icon(IconKind.Check, Accent, 18.dp) }) else null,
                    )
                }
            }
        }
    }
}

/** Every filter in one line of small chips that scrolls sideways, a hairline between two choices. */
@Composable
private fun FilterLine(sets: List<FilterSet>, start: Dp = 16.dp) {
    if (sets.isEmpty()) return
    val buzz = rememberBuzz()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = start, end = 16.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        sets.forEachIndexed { i, s ->
            if (i > 0) Box(Modifier.width(1.dp).height(18.dp).background(Line))
            s.chips.forEach { (k, label) ->
                val on = k == s.current
                Row(
                    Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (on) OnBg.copy(alpha = 0.13f) else Panel).clickable { buzz(); s.onPick(k) }.padding(horizontal = 12.dp).semantics { role = Role.Tab; selected = on },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    s.marks[k]?.let { MachineSquare(it, null, 18.dp) }
                    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) OnBg else Quiet, maxLines = 1)
                }
            }
        }
    }
}

// ---- Rows ----

/**
 * The words of a thin row: the name and the line about it, under each other or side by side. The name stays on one
 * line; [tag] (an epic's chip) sits beside it. [brief] is all a one-line row says besides the name, when [sub] is too long for it.
 */
@Composable
internal fun RowWords(name: String, sub: String, brief: String? = null, tag: (@Composable () -> Unit)? = null) {
    val look = LocalListLook.current.rows
    val title: @Composable (Modifier) -> Unit = { m -> Text(name, fontSize = look.nameSize.sp, fontWeight = FontWeight.Bold, color = OnBg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = m) }
    if (look == RowLook.Line) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        title(Modifier.weight(2f, fill = false))
        tag?.invoke()
        if (brief != null) Text(brief, fontSize = 13.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 90.dp))
        else if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { title(Modifier.weight(1f, fill = false)); tag?.invoke() }
        if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The small amber dot a thin row has instead of the "Needs you" chip; a screen reader hears the words. */
@Composable
internal fun NeedsDot() = Box(Modifier.size(9.dp).background(Warn, CircleShape).semantics { contentDescription = "Needs you" })

/** The line about a worktree in a thin row: its repo, what its agent does, and what it is about. The ticket is left out where the name has it, and so is an idle agent. */
fun slimSubline(r: Row, agentKind: String = ""): String = buildList {
    add(r.repo)
    if (r.ticket.isNotEmpty() && r.folder != r.ticket && !r.folder.startsWith("${r.ticket}-")) add(r.ticket)
    if (r.agentTop.isNotEmpty() && r.agentTop != "-" && r.agentText.isNotEmpty()) { if (r.agentText != "idle") add(r.agentText) }
    else if (r.agentTop.isEmpty() && r.agent.isNotEmpty() && r.agent != "-") add(r.agent)
    modeOf(r, agentKind)?.let { add("${modeLabel(it.mode)} mode") }
    add(r.summary)
}.filter { it.isNotEmpty() }.joinToString(" · ")

// ---- Trying them (the edge build and debug builds) ----

/** The two choices, for Settings and the end of the list; nothing in a stable build. */
@Composable
internal fun LookPicker(settings: Settings, trying: Boolean = ListLook.TRYING, update: ((Settings) -> Settings) -> Unit) {
    if (!trying) return
    Column(Modifier.fillMaxWidth().padding(top = 18.dp).background(Panel, RoundedCornerShape(16.dp)).padding(top = 12.dp, bottom = 6.dp)) {
        Text("Try the list layouts", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = OnBg, modifier = Modifier.padding(start = 16.dp, bottom = 8.dp))
        LookChoice("Top", HeaderLook.entries.map { it.key to it.label }, settings.headerLook.key) { k -> update { it.copy(headerLook = HeaderLook.of(k)) } }
        LookChoice("Rows", RowLook.entries.map { it.key to it.label }, settings.rowLook.key) { k -> update { it.copy(rowLook = RowLook.of(k)) } }
    }
}

@Composable
private fun LookChoice(label: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, color = Quiet, modifier = Modifier.width(54.dp).padding(start = 16.dp, bottom = 4.dp))
        FilterLine(listOf(FilterSet(label, options, current, onPick = onPick)), start = 4.dp)
    }
}
