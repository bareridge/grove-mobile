// The one place screenshot mode (GH-108) hides what the person is working on. Every screen draws
// text, takes input, names things for a screen reader and shows pictures through the functions here,
// which have the same names as Compose's own, so a screen calls them without knowing about the mode.
// ShotSourceTest fails when a file imports Compose's own instead.
//
// It fails closed: a text is a placeholder unless its characters were marked as the app's own fixed
// words with [own].
package com.jjrpf.grovemobile.app

import android.content.Context
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Indication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.foundation.Image as FoundationImage
import androidx.compose.foundation.clickable as foundationClickable
import androidx.compose.foundation.combinedClickable as foundationCombinedClickable
import androidx.compose.foundation.text.BasicTextField as FoundationTextField
import androidx.compose.material3.OutlinedTextField as MaterialOutlinedTextField
import androidx.compose.material3.Text as MaterialText
import androidx.compose.ui.semantics.clearAndSetSemantics as foundationClearAndSetSemantics
import androidx.compose.ui.semantics.semantics as foundationSemantics
import androidx.compose.ui.viewinterop.AndroidView as ComposeAndroidView

private const val OWN = "grove.own"

/** Marks [words] as the app's own fixed words, which stay readable in screenshot mode. Never for anything read from anywhere. */
fun own(words: String): AnnotatedString = AnnotatedString.Builder(words).apply { addStringAnnotation(OWN, "", 0, words.length) }.toAnnotatedString()

/** What stands in for one character: about as wide, and saying nothing. One UTF-16 unit for one, so spans stay where they are. */
private fun placeholder(c: Char): Char = when {
    c.isWhitespace() -> c
    c.isDigit() -> '0'
    c.isUpperCase() -> 'X'
    c.code >= 0x2E80 -> '□' // wide scripts, and the halves of an emoji
    c.isLetter() -> 'x'
    else -> '-'
}

/** [text] as screenshot mode shows it: a placeholder for every character not marked with [own]. Links and other annotations are dropped. */
fun masked(text: CharSequence): AnnotatedString {
    val a = text as? AnnotatedString
    val keep = BooleanArray(text.length)
    a?.getStringAnnotations(OWN, 0, text.length)?.forEach { r -> for (i in r.start until minOf(r.end, text.length)) keep[i] = true }
    val out = String(CharArray(text.length) { if (keep[it]) text[it] else placeholder(text[it]) })
    val b = AnnotatedString.Builder(out)
    a?.spanStyles?.forEach { b.addStyle(it.item, it.start, it.end) }
    a?.paragraphStyles?.forEach { b.addStyle(it.item, it.start, it.end) }
    // Marked again, so text that passes through twice reads the same.
    a?.getStringAnnotations(OWN, 0, text.length)?.forEach { b.addStringAnnotation(OWN, "", it.start, it.end) }
    return b.toAnnotatedString()
}

/** [text] as the screen should show it now. */
// Why something was refused is kept as a plain string on its way to the screen; it is a fixed sentence, so it stays readable.
fun shown(text: CharSequence): CharSequence = if (Shots.on && text.toString() != Shots.WHY) masked(text) else text

/** The same as a plain string, for semantics. */
fun said(text: CharSequence): String = shown(text).toString()

/** Joins the app's own words and other text, keeping which is which. */
fun words(vararg parts: CharSequence): AnnotatedString = AnnotatedString.Builder().apply {
    parts.forEach { if (it is AnnotatedString) append(it) else append(it.toString()) }
}.toAnnotatedString()

// ---- Text ----

@Composable
fun Text(
    text: CharSequence,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    val s = shown(text)
    if (s is AnnotatedString) {
        MaterialText(s, modifier, color, fontSize, fontStyle, fontWeight, fontFamily, letterSpacing, textDecoration, textAlign, lineHeight, overflow, softWrap, maxLines, minLines, emptyMap(), onTextLayout ?: {}, style)
    } else {
        MaterialText(s.toString(), modifier, color, fontSize, fontStyle, fontWeight, fontFamily, letterSpacing, textDecoration, textAlign, lineHeight, overflow, softWrap, maxLines, minLines, onTextLayout, style)
    }
}

// ---- Text fields. In screenshot mode a field holds the placeholder and takes no input. ----

@Composable
fun OutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = OutlinedTextFieldDefaults.shape,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
) {
    val off = Shots.on
    MaterialOutlinedTextField(
        if (off) said(value) else value, if (off) ({}) else onValueChange, modifier, enabled, readOnly || off, textStyle, label, placeholder,
        visualTransformation = visualTransformation, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        singleLine = singleLine, maxLines = maxLines, minLines = minLines, shape = shape, colors = colors,
    )
}

@Composable
fun BasicTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    cursorBrush: Brush = SolidColor(Color.Black),
) {
    val off = Shots.on
    FoundationTextField(
        if (off) said(value) else value, if (off) ({}) else onValueChange, modifier, enabled, readOnly || off, textStyle,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, singleLine = singleLine, maxLines = maxLines, minLines = minLines,
        visualTransformation = visualTransformation, cursorBrush = cursorBrush,
    )
}

@Composable
fun BasicTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    cursorBrush: Brush = SolidColor(Color.Black),
) {
    val off = Shots.on
    FoundationTextField(
        if (off) TextFieldValue(said(value.text)) else value, if (off) ({}) else onValueChange, modifier, enabled, readOnly || off, textStyle,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, singleLine = singleLine, maxLines = maxLines, minLines = minLines,
        visualTransformation = visualTransformation, cursorBrush = cursorBrush,
    )
}

// ---- What a screen reader hears. Reading Shots.on in semantics {} below makes a screen redraw its names when the mode changes. ----

var SemanticsPropertyReceiver.contentDescription: CharSequence
    get() = throw UnsupportedOperationException("set only")
    set(value) { this[SemanticsProperties.ContentDescription] = listOf(said(value)) }

var SemanticsPropertyReceiver.stateDescription: CharSequence
    get() = throw UnsupportedOperationException("set only")
    set(value) { this[SemanticsProperties.StateDescription] = said(value) }

fun Modifier.semantics(mergeDescendants: Boolean = false, properties: SemanticsPropertyReceiver.() -> Unit): Modifier {
    val masking = Shots.on
    // A new lambda each time the mode changes, so Compose reads the names again.
    return foundationSemantics(mergeDescendants) { if (masking || !masking) properties() }
}

fun Modifier.clearAndSetSemantics(properties: SemanticsPropertyReceiver.() -> Unit): Modifier {
    val masking = Shots.on
    return foundationClearAndSetSemantics { if (masking || !masking) properties() }
}

fun Modifier.clickable(enabled: Boolean = true, onClickLabel: CharSequence? = null, role: Role? = null, onClick: () -> Unit): Modifier =
    foundationClickable(enabled, onClickLabel?.let { said(it) }, role, onClick)

fun Modifier.clickable(
    interactionSource: MutableInteractionSource?,
    indication: Indication?,
    enabled: Boolean = true,
    onClickLabel: CharSequence? = null,
    role: Role? = null,
    onClick: () -> Unit,
): Modifier = foundationClickable(interactionSource, indication, enabled, onClickLabel?.let { said(it) }, role, onClick)

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.combinedClickable(
    enabled: Boolean = true,
    onClickLabel: CharSequence? = null,
    role: Role? = null,
    onLongClickLabel: CharSequence? = null,
    onLongClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = foundationCombinedClickable(enabled, onClickLabel?.let { said(it) }, role, onLongClickLabel?.let { said(it) }, onLongClick, onDoubleClick, onClick)

// ---- Pictures, web pages, the camera: covered whole ----

/** What stands where a picture or a page was. */
@Composable
fun Covered(modifier: Modifier) = Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))

@Composable
fun Image(bitmap: ImageBitmap, contentDescription: CharSequence?, modifier: Modifier = Modifier, alignment: Alignment = Alignment.Center, contentScale: ContentScale = ContentScale.Fit) {
    if (Shots.on) Covered(modifier)
    else FoundationImage(bitmap, contentDescription?.toString(), modifier, alignment, contentScale)
}

/** [cover] false only for a view that masks its own words ([SecureField]). */
@Composable
fun <T : View> AndroidView(factory: (Context) -> T, modifier: Modifier = Modifier, update: (T) -> Unit = {}, onRelease: (T) -> Unit = {}, cover: Boolean = true) {
    // Taken out altogether, not drawn over: a web page's words must not reach a screen reader either.
    if (cover && Shots.on) Covered(modifier)
    else ComposeAndroidView(factory = factory, modifier = modifier, onRelease = onRelease, update = update)
}
