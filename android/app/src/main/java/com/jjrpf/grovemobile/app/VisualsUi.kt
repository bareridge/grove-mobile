package com.jjrpf.grovemobile.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

/** What a chat row needs to draw visuals: how to load them, which pane they belong to, and whether this bridge can serve files. */
class VisualsEnv(val loader: VisualLoader, val pane: String, val canFetch: Boolean)

val LocalVisuals = compositionLocalOf<VisualsEnv?> { null }

@Composable
fun ProvideVisuals(env: VisualsEnv, content: @Composable () -> Unit) = CompositionLocalProvider(LocalVisuals provides env, content = content)

/** Under a chat item: the pictures and pages it holds or points to, each a card that opens full screen. */
@Composable
fun ItemVisuals(item: ChatItem) {
    val env = LocalVisuals.current ?: return
    val refs = remember(item.id, item.text, item.summary, item.resultText, env.canFetch) { Visuals.refs(item, env.canFetch) }
    if (refs.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        for (r in refs) VisualCard(env, r)
    }
}

@Composable
private fun VisualCard(env: VisualsEnv, ref: VisualRef) {
    var retry by remember(ref.key) { mutableStateOf(0) }
    val state by produceState<Visual?>(null, ref.key, env.pane, retry) { value = null; value = env.loader.load(env.pane, ref) }
    var full by remember(ref.key) { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val v = state
    Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, Line, shape).background(Surface)) {
        Text(ref.label, color = Quiet, fontSize = 12.sp, maxLines = 1, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
        when (v) {
            null -> Box(Modifier.fillMaxWidth().height(80.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.height(20.dp).semantics { contentDescription = "Loading ${ref.label}"; stateDescription = "In progress" }, strokeWidth = 2.dp, color = Accent) }
            is Visual.Failed -> Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(v.message, color = Quiet, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton({ retry++ }) { Text("Retry", color = Accent) }
            }
            is Visual.Image -> {
                val bmp by produceState<ImageBitmap?>(null, v) { value = withContext(Dispatchers.Default) { decodeBounded(v.bytes, 1600) } }
                bmp?.let { b ->
                    // Drawn at the card's width (a small picture scales up), never taller than 320dp: see Visuals.pictureSize.
                    BoxWithConstraints(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Open ${ref.label}") { full = true }, contentAlignment = Alignment.Center) {
                        val (w, h) = Visuals.pictureSize(b.width, b.height, maxWidth.value, 320f)
                        Image(b, ref.label, Modifier.size(w.dp, h.dp), contentScale = ContentScale.Fit)
                    }
                }
                    ?: Text("That picture can't be shown.", color = Quiet, fontSize = 13.sp, modifier = Modifier.padding(10.dp))
            }
            is Visual.Html -> Box(Modifier.fillMaxWidth().height(260.dp)) {
                SandboxedPage(v.html, Modifier.fillMaxSize())
                // The page below never gets the touch: a tap opens it full screen, and the list keeps scrolling.
                Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Open ${ref.label}") { full = true }.semantics { contentDescription = "Open ${ref.label}" })
            }
        }
    }
    if (full && v != null && v !is Visual.Failed) FullScreenVisual(ref, v) { full = false }
}

/**
 * An HTML visual's WebView: no network, no files, no bridge, no way to leave the page. Scripts run (a chart
 * needs them) in a page whose policy ([Visuals.sandboxHtml]) allows nothing but its own inline code and data.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SandboxedPage(html: String, modifier: Modifier) {
    val dark = isSystemInDarkTheme()
    val page = remember(html, dark) { Visuals.sandboxHtml(html, dark) }
    AndroidView(modifier = modifier, factory = { ctx ->
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = true
            settings.domStorageEnabled = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setGeolocationEnabled(false)
            setBackgroundColor(if (dark) 0xFF14161A.toInt() else 0xFFFFFFFF.toInt())
            webViewClient = object : WebViewClient() {
                // Nothing loads from anywhere but the page itself, and no link leaves it.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (request.url.scheme == "data" || request.url.scheme == "about") null
                    else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }
    }, update = { w ->
        if (w.tag != page) { w.tag = page; w.loadDataWithBaseURL(null, page, "text/html", "utf-8", null) }
    }, onRelease = { it.destroy() })
}

@Composable
private fun FullScreenVisual(ref: VisualRef, v: Visual, onClose: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Bg).statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(ref.label, color = Quiet, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 8.dp))
                TextButton({ share(context, ref, v) }) { Text("Share", color = Accent) }
                TextButton(onClose) { Text("Close", color = Accent) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (v) {
                    is Visual.Html -> SandboxedPage(v.html, Modifier.fillMaxSize())
                    is Visual.Image -> ZoomableImage(v)
                    is Visual.Failed -> {}
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(v: Visual.Image) {
    val bmp by produceState<ImageBitmap?>(null, v) { value = withContext(Dispatchers.Default) { decodeBounded(v.bytes, 2400) } }
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val t = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
    }
    bmp?.let {
        Image(it, null, Modifier.fillMaxSize().transformable(t).graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y), contentScale = ContentScale.Fit)
    }
}

/** Shares the picture or page as a file, through the app's FileProvider (a copy in the cache, replaced next time). */
private fun share(context: Context, ref: VisualRef, v: Visual) {
    val (bytes, mime) = when (v) {
        is Visual.Image -> v.bytes to v.mime
        is Visual.Html -> v.html.toByteArray(Charsets.UTF_8) to "text/html"
        is Visual.Failed -> return
    }
    try {
        val dir = File(context.cacheDir, "visuals").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, Visuals.shareName(ref, mime)).apply { writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) { /* nothing to share with, or no space: the card stays as it was */ }
}

/** A picture decoded no larger than about [max] pixels on its long side (null when it can't be read). */
private fun decodeBounded(bytes: ByteArray, max: Int): ImageBitmap? = try {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    var sample = 1
    while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
} catch (e: Exception) { null }
