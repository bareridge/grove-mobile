package com.jjrpf.grovemobile.app

/**
 * Markdown as the agents write it, in full: headings (# and underlined), paragraphs, emphasis (* and _, nested),
 * strikethrough, code spans and fenced or indented blocks, links, images, autolinks, hard breaks, block quotes,
 * nested ordered, bullet and task lists, tables with alignment, rules and backslash escapes. Pure Kotlin: it makes
 * blocks and spans; MarkdownUi draws them. Text that is cut off mid-way (a streamed answer) still parses.
 */
data class Span(
    val text: String, val bold: Boolean = false, val italic: Boolean = false, val code: Boolean = false,
    val link: String? = null, val strike: Boolean = false, val image: Boolean = false,
)

enum class Align { Start, Center, End }

data class ListItem(val blocks: List<Block>, /** null: a plain item; true or false: a task, done or not. */ val task: Boolean? = null)

sealed class Block {
    data class Para(val spans: List<Span>) : Block()
    data class Heading(val level: Int, val spans: List<Span>) : Block()
    data class Code(val text: String, val lang: String = "") : Block()
    data class Quote(val blocks: List<Block>) : Block()
    data class Items(val ordered: Boolean, val items: List<ListItem>, val start: Int = 1) : Block()
    data class Table(val header: List<List<Span>>, val align: List<Align>, val rows: List<List<List<Span>>>) : Block()
    data object Rule : Block()
}

object ChatMarkdown {
    // ---- inline ----

    private const val PUNCT = """!"#$%&'()*+,-./:;<=>?@[\]^_`{|}~"""
    private val bareUrl = Regex("""^https?://[^\s<>]+""")

    fun spans(s: String): List<Span> {
        val out = mutableListOf<Span>()
        inline(s, Span(""), out)
        return merge(out)
    }

    /** Joins neighbours that look the same, and drops empty ones. */
    private fun merge(list: List<Span>): List<Span> {
        val out = mutableListOf<Span>()
        for (s in list) {
            if (s.text.isEmpty()) continue
            val l = out.lastOrNull()
            if (l != null && l.copy(text = "") == s.copy(text = "") && !s.image) out[out.size - 1] = l.copy(text = l.text + s.text) else out += s
        }
        return out
    }

    private fun isWord(c: Char?) = c != null && (c.isLetterOrDigit())

    private fun inline(s: String, base: Span, out: MutableList<Span>) {
        val buf = StringBuilder()
        fun text() { if (buf.isNotEmpty()) { out += base.copy(text = buf.toString()); buf.setLength(0) } }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] in PUNCT -> { buf.append(s[i + 1]); i += 2 }
                c == '\\' && i + 1 < s.length && s[i + 1] == '\n' -> { text(); out += base.copy(text = "\n"); i += 2 }
                c == '\n' -> {
                    // Two spaces before the break are a hard break; either way a chat line break is kept.
                    while (buf.isNotEmpty() && buf.last() == ' ') buf.setLength(buf.length - 1)
                    text(); out += base.copy(text = "\n"); i++
                    while (i < s.length && s[i] == ' ') i++
                }
                c == '`' -> {
                    var n = 0
                    while (i + n < s.length && s[i + n] == '`') n++
                    val fence = "`".repeat(n)
                    var j = i + n
                    var close = -1
                    while (j < s.length) {
                        val k = s.indexOf(fence, j)
                        if (k < 0) break
                        var e = k + n
                        if (e < s.length && s[e] == '`') { while (e < s.length && s[e] == '`') e++; j = e; continue }
                        close = k; break
                    }
                    if (close < 0) { buf.append(fence); i += n }
                    else {
                        text()
                        var code = s.substring(i + n, close).replace('\n', ' ')
                        if (code.length > 2 && code.startsWith(" ") && code.endsWith(" ") && code.isNotBlank()) code = code.substring(1, code.length - 1)
                        out += base.copy(text = code, code = true)
                        i = close + n
                    }
                }
                c == '!' && i + 1 < s.length && s[i + 1] == '[' -> {
                    val l = linkAt(s, i + 1)
                    if (l == null) { buf.append(c); i++ }
                    else { text(); out += base.copy(text = l.label.ifBlank { "image" }, link = l.url, image = true); i = l.end }
                }
                c == '[' -> {
                    val l = linkAt(s, i)
                    if (l == null) { buf.append(c); i++ }
                    else { text(); inline(l.label, base.copy(link = l.url), out); i = l.end }
                }
                c == '<' -> {
                    val e = s.indexOf('>', i)
                    val inner = if (e > i) s.substring(i + 1, e) else ""
                    if (inner.matches(Regex("""https?://\S+"""))) { text(); out += base.copy(text = inner, link = inner); i = e + 1 }
                    else if (inner.matches(Regex("""(?i)br\s*/?"""))) { text(); out += base.copy(text = "\n"); i = e + 1 }
                    else { buf.append(c); i++ }
                }
                c == 'h' && !isWord(s.getOrNull(i - 1)) && s.startsWith("http", i) && bareUrl.containsMatchIn(s.substring(i)) -> {
                    var url = bareUrl.find(s.substring(i))!!.value
                    while (url.isNotEmpty() && url.last() in ".,;:!?)'\"") { if (url.last() == ')' && url.count { it == '(' } >= url.count { it == ')' }) break; url = url.dropLast(1) }
                    text(); out += base.copy(text = url, link = base.link ?: url); i += url.length
                }
                c == '~' && s.startsWith("~~", i) -> {
                    val e = s.indexOf("~~", i + 2)
                    if (e > i + 2 && !s[i + 2].isWhitespace()) { text(); inline(s.substring(i + 2, e), base.copy(strike = true), out); i = e + 2 }
                    else { buf.append("~~"); i += 2 }
                }
                c == '*' || c == '_' -> {
                    var n = 0
                    while (i + n < s.length && s[i + n] == c) n++
                    val after = s.getOrNull(i + n)
                    val before = s.getOrNull(i - 1)
                    val opens = after != null && !after.isWhitespace() && (c == '*' || !isWord(before))
                    var done = false
                    if (opens) {
                        val k = minOf(n, 3)
                        val e = closer(s, i + n, c, k)
                        if (e > 0) {
                            text()
                            val extra = n - k // delimiters beyond three stay as text
                            if (extra > 0) out += base.copy(text = c.toString().repeat(extra))
                            val inner = s.substring(i + n, e)
                            val st = when (k) { 1 -> base.copy(italic = true); 2 -> base.copy(bold = true); else -> base.copy(bold = true, italic = true) }
                            inline(inner, st, out)
                            i = e + k
                            done = true
                        }
                    }
                    if (!done) { buf.append(c.toString().repeat(n)); i += n }
                }
                else -> { buf.append(c); i++ }
            }
        }
        text()
    }

    /** Where the delimiter [c]×[k] closes what opened before [from], or -1. Code spans and escapes are skipped. */
    private fun closer(s: String, from: Int, c: Char, k: Int): Int {
        var j = from
        while (j < s.length) {
            val d = s[j]
            if (d == '\\') { j += 2; continue }
            if (d == '`') { val e = s.indexOf('`', j + 1); if (e > 0) { j = e + 1; continue } }
            if (d == c) {
                var n = 0
                while (j + n < s.length && s[j + n] == c) n++
                val before = s[j - 1]
                val after = s.getOrNull(j + n)
                val ok = !before.isWhitespace() && (c == '*' || !isWord(after))
                if (ok && n >= k && j > from) return j + (n - k)
                j += n
                continue
            }
            j++
        }
        return -1
    }

    private class LinkAt(val label: String, val url: String, val end: Int)

    private fun linkAt(s: String, start: Int): LinkAt? {
        var depth = 0
        var j = start
        var close = -1
        while (j < s.length) {
            when (s[j]) {
                '\\' -> j++
                '`' -> { val e = s.indexOf('`', j + 1); if (e > 0) j = e }
                '[' -> depth++
                ']' -> { depth--; if (depth == 0) { close = j; break } }
            }
            j++
        }
        if (close < 0 || close + 1 >= s.length || s[close + 1] != '(') return null
        var p = close + 2
        var parens = 1
        val sb = StringBuilder()
        while (p < s.length) {
            val ch = s[p]
            if (ch == '(') parens++
            if (ch == ')') { parens--; if (parens == 0) break }
            sb.append(ch)
            p++
        }
        if (parens != 0) return null
        var dest = sb.toString().trim()
        val title = Regex("""\s+(".*"|'.*')$""").find(dest)
        if (title != null) dest = dest.removeRange(title.range).trim()
        if (dest.startsWith("<") && dest.endsWith(">")) dest = dest.substring(1, dest.length - 1)
        if (dest.isEmpty() || dest.any { it.isWhitespace() }) return null
        return LinkAt(s.substring(start + 1, close), dest, p + 1)
    }

    // ---- blocks ----

    private val atx = Regex("""^ {0,3}(#{1,6})(?:\s+(.*?))?(?:\s+#+)?\s*$""")
    private val fenceRe = Regex("""^( {0,3})(`{3,}|~{3,})\s*([^`\s]*)[^`]*$""")
    private val ruleRe = Regex("""^ {0,3}([-*_])(?:\s*\1){2,}\s*$""")
    private val markerRe = Regex("""^( *)([-*+]|\d{1,9}[.)])(?:( +)(.*)|\s*)$""")
    private val setext = Regex("""^ {0,3}(=+|-+)\s*$""")
    private val delimRow = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$""")
    private val quoteRe = Regex("""^ {0,3}> ?(.*)$""")

    fun blocks(text: String): List<Block> = parse(expandTabs(text.replace("\r\n", "\n").replace("\r", "\n").split("\n")))

    private val fenceAnywhere = Regex("^[\\s>]*(`{3,}|~{3,})")

    /**
     * Tabs become four spaces, so indentation reads the same however it was typed, except inside
     * fenced code (also in a list or a quote), which keeps its tabs: copying a block copies it as
     * written, and a Makefile or Go code needs its tabs.
     */
    private fun expandTabs(lines: List<String>): List<String> {
        var fence: Regex? = null
        var indent = 0
        return lines.map { raw ->
            val l = raw.replace("\t", "    ")
            val open = fence
            if (open != null) {
                if (open.matches(l)) { fence = null; l } else expandIndent(raw, indent)
            } else {
                fenceAnywhere.find(l)?.let { f ->
                    val m = f.groupValues[1]
                    fence = Regex("^[\\s>]*" + Regex.escape(m[0].toString()) + "{" + m.length + ",}\\s*$")
                    indent = f.range.first + f.value.length - m.length
                }
                l
            }
        }
    }

    /** Expands tabs only in the first [columns] columns of [line]: the indentation its list or quote owns, not the code's own. */
    private fun expandIndent(line: String, columns: Int): String {
        var col = 0
        var i = 0
        val out = StringBuilder()
        while (i < line.length && col < columns && (line[i] == ' ' || line[i] == '\t')) {
            if (line[i] == '\t') { out.append("    "); col += 4 } else { out.append(' '); col++ }
            i++
        }
        return out.append(line, i, line.length).toString()
    }

    private fun indentOf(l: String) = l.length - l.trimStart(' ').length

    private fun startsBlock(l: String): Boolean =
        atx.matches(l) || fenceRe.matches(l) || ruleRe.matches(l) || quoteRe.matches(l) || (markerRe.matches(l) && l.trim().length > 1 && !(l.trim().startsWith("-") && l.trim().all { it == '-' }))

    private fun parse(lines: List<String>): List<Block> {
        val out = mutableListOf<Block>()
        var para = mutableListOf<String>()
        fun flush() { if (para.isNotEmpty()) out += Block.Para(spans(para.joinToString("\n") { it.trim() })); para = mutableListOf() }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) { flush(); i++; continue }

            val f = fenceRe.find(line)
            if (f != null) {
                flush()
                val ch = f.groupValues[2][0]
                val len = f.groupValues[2].length
                val ind = f.groupValues[1].length
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && !Regex("^ {0,3}" + Regex.escape(ch.toString()) + "{" + len + ",}\\s*$").matches(lines[i])) {
                    body += lines[i].let { l -> l.substring(minOf(ind, indentOf(l))) }; i++
                }
                i++ // the closing fence; none when the text stopped inside the block
                out += Block.Code(body.joinToString("\n"), f.groupValues[3])
                continue
            }
            val h = atx.find(line)
            if (h != null) { flush(); out += Block.Heading(h.groupValues[1].length, spans(h.groupValues[2])); i++; continue }
            if (para.isEmpty() && indentOf(line) >= 4) {
                val body = mutableListOf<String>()
                while (i < lines.size && (lines[i].isBlank() || indentOf(lines[i]) >= 4)) { body += if (lines[i].isBlank()) "" else lines[i].substring(4); i++ }
                while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.size - 1)
                out += Block.Code(body.joinToString("\n"))
                continue
            }
            if (ruleRe.matches(line) && !(para.isNotEmpty() && setext.matches(line) && line.trim().startsWith("-"))) { flush(); out += Block.Rule; i++; continue }
            val st = setext.find(line)
            if (st != null && para.isNotEmpty()) {
                val level = if (st.groupValues[1][0] == '=') 1 else 2
                out += Block.Heading(level, spans(para.joinToString("\n") { it.trim() }))
                para = mutableListOf(); i++; continue
            }
            if (quoteRe.matches(line)) {
                flush()
                val q = mutableListOf<String>()
                while (i < lines.size && (quoteRe.matches(lines[i]) || (lines[i].isNotBlank() && q.isNotEmpty() && q.last().isNotBlank() && !startsBlock(lines[i])))) {
                    q += quoteRe.find(lines[i])?.groupValues?.get(1) ?: lines[i]; i++
                }
                out += Block.Quote(parse(q))
                continue
            }
            if (para.isEmpty() && line.contains('|') && i + 1 < lines.size && delimRow.matches(lines[i + 1]) && lines[i + 1].contains('-')) {
                val head = cells(line)
                val delim = cells(lines[i + 1])
                if (delim.isNotEmpty() && head.size == delim.size) {
                    val align = delim.map { d -> val t = d.trim(); when { t.startsWith(":") && t.endsWith(":") -> Align.Center; t.endsWith(":") -> Align.End; else -> Align.Start } }
                    val rows = mutableListOf<List<List<Span>>>()
                    i += 2
                    while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                        val r = cells(lines[i])
                        rows += List(head.size) { c -> spans(r.getOrElse(c) { "" }.trim()) }
                        i++
                    }
                    out += Block.Table(head.map { spans(it.trim()) }, align, rows)
                    continue
                }
            }
            val m = markerRe.find(line)
            if (m != null && (para.isEmpty() || !m.groupValues[2][0].isDigit() || m.groupValues[2].startsWith("1")) && (m.groupValues[3].isNotEmpty() || line.isNotBlank())) {
                // A bare "-" or "1." starts an empty item, but not in the middle of a paragraph.
                if (!(para.isNotEmpty() && m.groupValues[4].isBlank())) {
                    flush()
                    i = list(lines, i, out)
                    continue
                }
            }
            para += line
            i++
        }
        flush()
        return out
    }

    private fun cells(row: String): List<String> {
        var s = row.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var tick = false
        var k = 0
        while (k < s.length) {
            val c = s[k]
            if (c == '\\' && k + 1 < s.length && s[k + 1] == '|') { sb.append('|'); k += 2; continue }
            if (c == '`') tick = !tick
            if (c == '|' && !tick) { out += sb.toString(); sb.setLength(0) } else sb.append(c)
            k++
        }
        out += sb.toString()
        return out
    }

    /** Reads one list starting at [start]; returns the index after it. */
    private fun list(lines: List<String>, start: Int, out: MutableList<Block>): Int {
        val first = markerRe.find(lines[start])!!
        val base = first.groupValues[1].length
        val ordered = first.groupValues[2][0].isDigit()
        val startNo = if (ordered) first.groupValues[2].dropLast(1).toIntOrNull() ?: 1 else 1
        val items = mutableListOf<ListItem>()
        var i = start
        while (i < lines.size) {
            val m = markerRe.find(lines[i]) ?: break
            val ind = m.groupValues[1].length
            if (ind > base + 1) break
            if (m.groupValues[2][0].isDigit() != ordered) break
            val body = mutableListOf<String>()
            val width = ind + m.groupValues[2].length + maxOf(1, minOf(m.groupValues[3].length, 4))
            body += m.groupValues[4]
            i++
            var sawBlank = false
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) { body += ""; sawBlank = true; i++; continue }
                val li = indentOf(l)
                val mk = markerRe.find(l)
                val isMarker = mk != null
                if (li >= ind + 2 || (li > ind && !isMarker)) { body += l.substring(minOf(li, width)); sawBlank = false; i++; continue }
                if (isMarker && li <= ind + 1) break // a sibling (or a shallower item)
                if (!sawBlank && !startsBlock(l) && body.lastOrNull()?.isNotBlank() == true) { body += l.trim(); i++; continue } // lazy continuation
                break
            }
            while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.size - 1)
            var task: Boolean? = null
            val head = body.firstOrNull().orEmpty()
            val tm = Regex("""^\[([ xX])]\s+(.*)$""").find(head)
            if (tm != null) { task = tm.groupValues[1] != " "; body[0] = tm.groupValues[2] }
            items += ListItem(parse(body), task)
            // Blank lines between items keep the list going when the next marker is at this level.
            var j = i
            while (j < lines.size && lines[j].isBlank()) j++
            val next = if (j < lines.size) markerRe.find(lines[j]) else null
            if (next != null && next.groupValues[1].length <= base + 1 && next.groupValues[1].length >= base - 1 && next.groupValues[2][0].isDigit() == ordered) i = j else break
        }
        out += Block.Items(ordered, items, startNo)
        return i
    }
}
