package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The header and the rows of the Grove and Tickets lists: chosen from several tried in the edge app (docs/how-we-work.md).

/** What a page's header says besides its search and filters. */
internal class HeaderInfo(val title: String, val note: String, val noteBad: Boolean, val onNote: () -> Unit, val tools: @Composable RowScope.() -> Unit, val banner: @Composable () -> Unit = {})

/** One choice of filter chips, with the squares some of them wear. */
internal class FilterSet(val chips: List<Pair<String, String>>, val current: String, val marks: Map<String, MarkStyle> = emptyMap(), val onPick: (String) -> Unit)

/** A list page's header: a line with the title, search and tools, and a line of filter chips. */
@Composable
internal fun ListHeader(info: HeaderInfo, query: String, onQuery: (String) -> Unit, placeholder: String, sets: List<FilterSet>) {
    TitleLine(info, query, onQuery, placeholder)
    FilterLine(sets.filter { it.chips.isNotEmpty() })
    info.banner()
}

/** One line: the title and where it is, a search button and the page's tools. Searching takes the line over. */
@Composable
private fun TitleLine(info: HeaderInfo, query: String, onQuery: (String) -> Unit, placeholder: String) {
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
        } else {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = "Back to the bridges", onClick = info.onNote), verticalAlignment = Alignment.CenterVertically) {
                Text(info.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = OnBg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text(info.note, color = if (info.noteBad) Bad else Quiet, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 9.dp).weight(1f, fill = false))
            }
            ToolButton(placeholder.trimEnd('…'), { searching = true }) { Icon(IconKind.Search, OnBg, 23.dp) }
            info.tools(this)
        }
    }
}

@Composable
private fun SearchInput(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Text(placeholder, color = Quiet, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clearAndSetSemantics {})
        BasicTextField(
            value, onChange, singleLine = true, textStyle = TextStyle(color = OnBg, fontSize = 15.sp), cursorBrush = SolidColor(Accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder },
        )
    }
}

/** Every filter in one line of small chips that scrolls sideways, a hairline between two choices. */
@Composable
private fun FilterLine(sets: List<FilterSet>) {
    if (sets.isEmpty()) return
    val buzz = rememberBuzz()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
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

/** A row's name and the line about it, each kept to one line; [tag] (an epic's chip) sits beside the name. */
@Composable
internal fun RowWords(name: String, sub: String, tag: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = OnBg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        tag?.invoke()
    }
    RowSub(sub)
}

/** The small amber dot of a row that needs a person; a screen reader hears the words. */
@Composable
internal fun NeedsDot() = Box(Modifier.size(9.dp).background(Warn, CircleShape).semantics { contentDescription = "Needs you" })
