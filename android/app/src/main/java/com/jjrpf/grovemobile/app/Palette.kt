package com.jjrpf.grovemobile.app

/**
 * Every colour the native app draws, for the dark look (web/style.css's tokens) and the light one, as ARGB.
 * Plain Kotlin, so the JVM tests can check both looks (PaletteTest); `GroveTheme` hands the chosen one to the
 * screens. A colour written anywhere else would ignore the theme, so PaletteTest refuses one.
 */
data class Palette(
    val dark: Boolean,
    /** --bg: the page, and the base a frosted bar blurs the page over. */
    val bg: Long,
    /** --panel: cards. */
    val panel: Long,
    /** --panel2: raised controls, and the frosted bars' tint. */
    val panel2: Long,
    /** --line */
    val line: Long,
    /** --text */
    val text: Long,
    /** --muted */
    val muted: Long,
    /** --accent, and the text on it. */
    val accent: Long,
    val onAccent: Long,
    val warn: Long,
    val bad: Long,
    val ok: Long,
    /** Code in the chat: blocks, tool calls and their results. */
    val codeBg: Long,
    /** A message you sent. */
    val userBubble: Long,
    /** The count on a tab, white on red in both looks. */
    val badge: Long,
    val onBadge: Long,
) {
    companion object {
        val Dark = Palette(
            dark = true,
            bg = 0xFF0E0F11, panel = 0xFF1B1C1F, panel2 = 0xFF26272B, line = 0xFF2B2C31,
            text = 0xFFF2F2F4, muted = 0xFF8E8F97, accent = 0xFF7EA4F5, onAccent = 0xFF0E0F11,
            warn = 0xFFF0B35A, bad = 0xFFF0707F, ok = 0xFF8FD18A,
            codeBg = 0xFF0E1014, userBubble = 0xFF2B3242, badge = 0xFFF0525F, onBadge = 0xFFFFFFFF,
        )
        val Light = Palette(
            dark = false,
            bg = 0xFFF2F3F6, panel = 0xFFFFFFFF, panel2 = 0xFFE8EAF0, line = 0xFFDDE0E7,
            text = 0xFF14161A, muted = 0xFF626876, accent = 0xFF3D63C9, onAccent = 0xFFFFFFFF,
            warn = 0xFF8F5A00, bad = 0xFFB3213F, ok = 0xFF2F7A2A,
            codeBg = 0xFFE9EBF0, userBubble = 0xFFDCE4F7, badge = 0xFFF0525F, onBadge = 0xFFFFFFFF,
        )

        fun of(dark: Boolean) = if (dark) Dark else Light

        /** The terminal is drawn dark in both looks, as a terminal is (the web app's is black too). */
        const val TERMINAL_BG = 0xFF0E1014
        const val TERMINAL_FG = 0xFFD7DAE0

        /** The frosted bars' tints: [panel2] at these opacities over the blurred page. */
        const val PROMPT_BAR_TINT = 0.4f
        const val TAB_BAR_TINT = 0.55f
    }
}

/** [top] at [alpha] drawn over the opaque [under]: what the eye sees. */
fun over(top: Long, alpha: Float, under: Long): Long {
    fun ch(c: Long, shift: Int) = ((c shr shift) and 0xFF).toFloat()
    fun mix(shift: Int) = Math.round(ch(top, shift) * alpha + ch(under, shift) * (1 - alpha)).toLong()
    return (0xFFL shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
}

/** WCAG relative luminance of an opaque ARGB colour. */
fun luminance(c: Long): Double {
    fun lin(shift: Int): Double {
        val v = ((c shr shift) and 0xFF) / 255.0
        return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * lin(16) + 0.7152 * lin(8) + 0.0722 * lin(0)
}

/** WCAG contrast ratio of two opaque colours, 1 to 21. */
fun contrast(a: Long, b: Long): Double {
    val la = luminance(a)
    val lb = luminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}
