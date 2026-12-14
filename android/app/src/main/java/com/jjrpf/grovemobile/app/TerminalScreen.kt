package com.jjrpf.grovemobile.app

/**
 * A small terminal emulator: it takes the ANSI bytes the bridge's `frame` messages carry and keeps
 * the screen they draw, as a grid of cells. It covers what herdr's frames and the agents' own
 * interfaces use (cursor moves, erase, scroll, colours and text styles); anything else is skipped,
 * never half-applied. Plain Kotlin, so it is tested on the JVM; the Compose side only draws [Cell]s.
 *
 * Colours are `-1` (the default), `0..255` (the 256-colour palette) or `TRUE or 0xRRGGBB`.
 * Wide characters take one cell here: a line with emoji or CJK text can be a cell or two off.
 */
class TerminalScreen(cols: Int = 80, rows: Int = 24) {
    companion object {
        const val TRUE = 0x1000000
        const val BOLD = 1
        const val DIM = 2
        const val ITALIC = 4
        const val UNDERLINE = 8
        const val REVERSE = 16
        const val STRIKE = 32
    }

    data class Cell(val ch: Int, val fg: Int, val bg: Int, val attrs: Int)

    var cols = cols.coerceAtLeast(1); private set
    var rows = rows.coerceAtLeast(1); private set
    var cursorX = 0; private set
    var cursorY = 0; private set
    var cursorVisible = true; private set

    private var chars = IntArray(this.cols * this.rows) { ' '.code }
    private var fgs = IntArray(this.cols * this.rows) { -1 }
    private var bgs = IntArray(this.cols * this.rows) { -1 }
    private var attrs = IntArray(this.cols * this.rows)

    private var fg = -1
    private var bg = -1
    private var attr = 0
    private var wrapPending = false
    private var scrollTop = 0
    private var scrollBottom = this.rows - 1
    private var savedX = 0
    private var savedY = 0

    private enum class Mode { Ground, Esc, Csi, Osc, OscEsc, Skip1 }
    private var mode = Mode.Ground
    private val params = StringBuilder()
    private var utf = 0
    private var utfLeft = 0

    fun cell(x: Int, y: Int): Cell {
        val i = y * cols + x
        return Cell(chars[i], fgs[i], bgs[i], attrs[i])
    }

    /** The row's text, trailing blanks cut. */
    fun text(y: Int): String {
        val sb = StringBuilder()
        for (x in 0 until cols) sb.appendCodePoint(chars[y * cols + x].let { if (it < 32) 32 else it })
        return sb.toString().trimEnd()
    }

    fun reset() {
        fg = -1; bg = -1; attr = 0
        wrapPending = false
        scrollTop = 0; scrollBottom = rows - 1
        cursorX = 0; cursorY = 0
        cursorVisible = true
        mode = Mode.Ground; utfLeft = 0
        clearRange(0, cols * rows)
    }

    /** Changes the grid's size, keeping the top-left of what was drawn. A full frame follows a resize. */
    fun resize(newCols: Int, newRows: Int) {
        val c = newCols.coerceAtLeast(1)
        val r = newRows.coerceAtLeast(1)
        if (c == cols && r == rows) return
        val nChars = IntArray(c * r) { ' '.code }
        val nFg = IntArray(c * r) { -1 }
        val nBg = IntArray(c * r) { -1 }
        val nAttr = IntArray(c * r)
        for (y in 0 until minOf(r, rows)) for (x in 0 until minOf(c, cols)) {
            nChars[y * c + x] = chars[y * cols + x]
            nFg[y * c + x] = fgs[y * cols + x]
            nBg[y * c + x] = bgs[y * cols + x]
            nAttr[y * c + x] = attrs[y * cols + x]
        }
        chars = nChars; fgs = nFg; bgs = nBg; attrs = nAttr
        cols = c; rows = r
        cursorX = cursorX.coerceIn(0, c - 1); cursorY = cursorY.coerceIn(0, r - 1)
        scrollTop = 0; scrollBottom = r - 1
        wrapPending = false
    }

    fun write(bytes: ByteArray) {
        for (b in bytes) feed(b.toInt() and 0xFF)
    }

    private fun feed(b: Int) {
        when (mode) {
            Mode.Ground -> ground(b)
            Mode.Esc -> escape(b)
            Mode.Csi -> {
                if (b in 0x20..0x3F) params.append(b.toChar())
                else if (b in 0x40..0x7E) { csi(b.toChar(), params.toString()); mode = Mode.Ground }
                else if (b == 0x1B) mode = Mode.Esc
                else if (b < 0x20) control(b) // a control inside a sequence still acts
                else mode = Mode.Ground
            }
            Mode.Osc -> if (b == 0x07) mode = Mode.Ground else if (b == 0x1B) mode = Mode.OscEsc
            Mode.OscEsc -> if (b == '\\'.code) mode = Mode.Ground else escape(b)
            Mode.Skip1 -> mode = Mode.Ground
        }
    }

    private fun ground(b: Int) {
        if (utfLeft > 0) {
            if (b and 0xC0 == 0x80) {
                utf = (utf shl 6) or (b and 0x3F)
                if (--utfLeft == 0) put(utf)
                return
            }
            utfLeft = 0 // a broken sequence: drop it and read this byte afresh
        }
        when {
            b < 0x20 -> control(b)
            b < 0x7F -> put(b)
            b == 0x7F -> {}
            b and 0xE0 == 0xC0 -> { utf = b and 0x1F; utfLeft = 1 }
            b and 0xF0 == 0xE0 -> { utf = b and 0x0F; utfLeft = 2 }
            b and 0xF8 == 0xF0 -> { utf = b and 0x07; utfLeft = 3 }
            else -> put(0xFFFD)
        }
    }

    private fun control(b: Int) {
        when (b) {
            0x1B -> { mode = Mode.Esc; params.setLength(0) }
            '\n'.code, 0x0B, 0x0C -> lineFeed()
            '\r'.code -> { cursorX = 0; wrapPending = false }
            0x08 -> { if (cursorX > 0) cursorX--; wrapPending = false }
            '\t'.code -> { cursorX = minOf(((cursorX / 8) + 1) * 8, cols - 1); wrapPending = false }
        }
    }

    private fun escape(b: Int) {
        mode = Mode.Ground
        when (b.toChar()) {
            '[' -> { mode = Mode.Csi; params.setLength(0) }
            ']' -> mode = Mode.Osc
            'P', '^', '_', 'X' -> mode = Mode.Osc // string sequences end like OSC
            '(', ')', '*', '+', '#', '%' -> mode = Mode.Skip1 // charset and size selections
            '7' -> { savedX = cursorX; savedY = cursorY }
            '8' -> { cursorX = savedX.coerceIn(0, cols - 1); cursorY = savedY.coerceIn(0, rows - 1); wrapPending = false }
            'M' -> reverseIndex()
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'c' -> reset()
            else -> {}
        }
    }

    private fun put(cp: Int) {
        if (wrapPending) { cursorX = 0; lineFeed(); wrapPending = false }
        val i = cursorY * cols + cursorX
        chars[i] = cp; fgs[i] = fg; bgs[i] = bg; attrs[i] = attr
        if (cursorX == cols - 1) wrapPending = true else cursorX++
    }

    private fun lineFeed() {
        if (cursorY == scrollBottom) scrollUp(1) else if (cursorY < rows - 1) cursorY++
    }

    private fun reverseIndex() {
        if (cursorY == scrollTop) scrollDown(1) else if (cursorY > 0) cursorY--
    }

    private fun clearRange(from: Int, to: Int) {
        for (i in from until to) { chars[i] = ' '.code; fgs[i] = -1; bgs[i] = bg; attrs[i] = 0 }
    }

    private fun scrollUp(n: Int) {
        val k = n.coerceIn(0, scrollBottom - scrollTop + 1)
        if (k == 0) return
        val from = (scrollTop + k) * cols
        val end = (scrollBottom + 1) * cols
        chars.copyInto(chars, scrollTop * cols, from, end); fgs.copyInto(fgs, scrollTop * cols, from, end)
        bgs.copyInto(bgs, scrollTop * cols, from, end); attrs.copyInto(attrs, scrollTop * cols, from, end)
        clearRange((scrollBottom + 1 - k) * cols, end)
    }

    private fun scrollDown(n: Int) {
        val k = n.coerceIn(0, scrollBottom - scrollTop + 1)
        if (k == 0) return
        val start = scrollTop * cols
        val to = (scrollTop + k) * cols
        val end = (scrollBottom + 1 - k) * cols
        chars.copyInto(chars, to, start, end); fgs.copyInto(fgs, to, start, end)
        bgs.copyInto(bgs, to, start, end); attrs.copyInto(attrs, to, start, end)
        clearRange(start, to)
    }

    private fun csi(final: Char, raw: String) {
        val priv = raw.startsWith("?") || raw.startsWith(">") || raw.startsWith("=") || raw.startsWith("<")
        val body = if (priv) raw.substring(1) else raw
        if (body.any { it !in '0'..'9' && it != ';' && it != ':' }) return // intermediates (a space, a quote): not ours
        val p = body.split(';').map { it.substringBefore(':').toIntOrNull() }
        fun n(i: Int, def: Int) = p.getOrNull(i)?.takeIf { it > 0 } ?: def
        if (priv) {
            if (raw.startsWith("?") && (final == 'h' || final == 'l') && p.any { it == 25 }) cursorVisible = final == 'h'
            return
        }
        when (final) {
            'A' -> { cursorY = maxOf(scrollTopFor(cursorY), cursorY - n(0, 1)); wrapPending = false }
            'B', 'e' -> { cursorY = minOf(scrollBottomFor(cursorY), cursorY + n(0, 1)); wrapPending = false }
            'C', 'a' -> { cursorX = minOf(cols - 1, cursorX + n(0, 1)); wrapPending = false }
            'D' -> { cursorX = maxOf(0, cursorX - n(0, 1)); wrapPending = false }
            'E' -> { cursorX = 0; cursorY = minOf(scrollBottomFor(cursorY), cursorY + n(0, 1)); wrapPending = false }
            'F' -> { cursorX = 0; cursorY = maxOf(scrollTopFor(cursorY), cursorY - n(0, 1)); wrapPending = false }
            'G', '`' -> { cursorX = (n(0, 1) - 1).coerceIn(0, cols - 1); wrapPending = false }
            'd' -> { cursorY = (n(0, 1) - 1).coerceIn(0, rows - 1); wrapPending = false }
            'H', 'f' -> { cursorY = (n(0, 1) - 1).coerceIn(0, rows - 1); cursorX = (n(1, 1) - 1).coerceIn(0, cols - 1); wrapPending = false }
            'J' -> when (p.getOrNull(0) ?: 0) {
                0 -> clearRange(cursorY * cols + cursorX, cols * rows)
                1 -> clearRange(0, cursorY * cols + cursorX + 1)
                else -> clearRange(0, cols * rows)
            }
            'K' -> when (p.getOrNull(0) ?: 0) {
                0 -> clearRange(cursorY * cols + cursorX, (cursorY + 1) * cols)
                1 -> clearRange(cursorY * cols, cursorY * cols + cursorX + 1)
                else -> clearRange(cursorY * cols, (cursorY + 1) * cols)
            }
            'X' -> clearRange(cursorY * cols + cursorX, minOf((cursorY + 1) * cols, cursorY * cols + cursorX + n(0, 1)))
            '@' -> shiftRight(n(0, 1))
            'P' -> shiftLeft(n(0, 1))
            'L' -> if (cursorY in scrollTop..scrollBottom) { val t = scrollTop; scrollTop = cursorY; scrollDown(n(0, 1)); scrollTop = t }
            'M' -> if (cursorY in scrollTop..scrollBottom) { val t = scrollTop; scrollTop = cursorY; scrollUp(n(0, 1)); scrollTop = t }
            'S' -> scrollUp(n(0, 1))
            'T' -> scrollDown(n(0, 1))
            'r' -> {
                val t = (n(0, 1) - 1).coerceIn(0, rows - 1)
                val b = (n(1, rows) - 1).coerceIn(0, rows - 1)
                if (t < b) { scrollTop = t; scrollBottom = b } else { scrollTop = 0; scrollBottom = rows - 1 }
                cursorX = 0; cursorY = 0; wrapPending = false
            }
            's' -> { savedX = cursorX; savedY = cursorY }
            'u' -> { cursorX = savedX.coerceIn(0, cols - 1); cursorY = savedY.coerceIn(0, rows - 1); wrapPending = false }
            'm' -> sgr(p)
            else -> {}
        }
    }

    private fun scrollTopFor(y: Int) = if (y >= scrollTop) scrollTop else 0
    private fun scrollBottomFor(y: Int) = if (y <= scrollBottom) scrollBottom else rows - 1

    private fun shiftRight(k: Int) {
        val row = cursorY * cols
        val n = k.coerceAtMost(cols - cursorX)
        for (x in cols - 1 downTo cursorX + n) copyCell(row + x - n, row + x)
        clearRange(row + cursorX, row + cursorX + n)
    }

    private fun shiftLeft(k: Int) {
        val row = cursorY * cols
        val n = k.coerceAtMost(cols - cursorX)
        for (x in cursorX until cols - n) copyCell(row + x + n, row + x)
        clearRange(row + cols - n, row + cols)
    }

    private fun copyCell(from: Int, to: Int) { chars[to] = chars[from]; fgs[to] = fgs[from]; bgs[to] = bgs[from]; attrs[to] = attrs[from] }

    private fun sgr(p: List<Int?>) {
        if (p.isEmpty()) { fg = -1; bg = -1; attr = 0; return }
        var i = 0
        while (i < p.size) {
            val c = p[i] ?: 0
            when (c) {
                0 -> { fg = -1; bg = -1; attr = 0 }
                1 -> attr = attr or BOLD
                2 -> attr = attr or DIM
                3 -> attr = attr or ITALIC
                4 -> attr = attr or UNDERLINE
                7 -> attr = attr or REVERSE
                9 -> attr = attr or STRIKE
                22 -> attr = attr and (BOLD or DIM).inv()
                23 -> attr = attr and ITALIC.inv()
                24 -> attr = attr and UNDERLINE.inv()
                27 -> attr = attr and REVERSE.inv()
                29 -> attr = attr and STRIKE.inv()
                in 30..37 -> fg = c - 30
                39 -> fg = -1
                in 40..47 -> bg = c - 40
                49 -> bg = -1
                in 90..97 -> fg = c - 90 + 8
                in 100..107 -> bg = c - 100 + 8
                38, 48 -> {
                    var color = -2
                    when (p.getOrNull(i + 1)) {
                        5 -> { color = (p.getOrNull(i + 2) ?: 0).coerceIn(0, 255); i += 2 }
                        2 -> {
                            val r = (p.getOrNull(i + 2) ?: 0).coerceIn(0, 255)
                            val g = (p.getOrNull(i + 3) ?: 0).coerceIn(0, 255)
                            val bl = (p.getOrNull(i + 4) ?: 0).coerceIn(0, 255)
                            color = TRUE or (r shl 16) or (g shl 8) or bl
                            i += 4
                        }
                    }
                    if (color != -2) { if (c == 38) fg = color else bg = color }
                }
            }
            i++
        }
    }
}
