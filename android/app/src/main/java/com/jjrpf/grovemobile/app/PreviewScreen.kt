package com.jjrpf.grovemobile.app

import android.annotation.SuppressLint
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/** Whose servers the page lists: a worktree ([bridgeId] picks the machine) and its grove. */
data class PreviewFocus(val bridgeId: String, val grove: String, val repo: String, val folder: String)

/** Opens a worktree's Servers page from anywhere under AppRoot (its sheet), or null where it can't be opened. */
internal val LocalOpenPreview = compositionLocalOf<((PreviewFocus) -> Unit)?> { null }

/**
 * A worktree's Servers page: the ports its processes listen on (`preview.list`), and for each a
 * link through the bridge's preview listener (`preview.open`) that opens in the app's own browser
 * or the system's. What there is to preview, and whether it may be shown, is the bridge's to say.
 */
@Composable
fun PreviewScreen(model: AppModel, focus: PreviewFocus, onBack: () -> Unit) {
    val bridges by model.bridges.collectAsState()
    val bridge = bridges.firstOrNull { it.id == focus.bridgeId }
    if (bridge == null) { BackHandler(onBack = onBack); Column(Modifier.fillMaxSize().statusBarsPadding()) { LargeHeader(focus.folder, note = "Preview") { ToolButton("Back", onBack) { Icon(IconKind.Back, OnBg) } }; EmptyNote("That machine isn't in the list any more.") }; return }
    val client = model.client(bridge)
    val conn by client.conn.collectAsState()
    val state by client.preview.collectAsState()
    val uri = LocalUriHandler.current
    // The address being browsed in the app; Back leaves it, then the page.
    var browsing by rememberSaveable { mutableStateOf<String?>(null) }
    val buzz = rememberBuzz()

    // Ask when the page opens, and again when the machine comes back online.
    LaunchedEffect(conn) { if (conn == Conn.Online) client.askPreview(focus.grove, focus.repo, focus.folder) }

    // With exactly one server there is nothing to choose: open it, and show it, once. Back then lands on the page as before.
    var autoOpened by rememberSaveable { mutableStateOf(false) }
    var autoShown by rememberSaveable { mutableStateOf(false) }
    val sole = Preview.soleServer(state)
    LaunchedEffect(sole) { if (sole != null && !autoOpened) { autoOpened = true; client.openPreview(focus.grove, focus.repo, focus.folder, sole) } }
    val ready = (state as? PreviewState.Ports)?.link
    LaunchedEffect(ready) {
        if (autoOpened && !autoShown && ready != null) {
            autoShown = true
            Preview.urlOf(ready, bridge.url)?.let { browsing = it }
        }
    }

    val address = browsing
    if (address != null) {
        PreviewBrowser(address, focus.folder, onClose = { browsing = null })
        return
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader(focus.folder, note = "Preview on ${bridge.name}") { ToolButton("Back", onBack) { Icon(IconKind.Back, OnBg) } }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (conn is Conn.Offline) { item { EmptyNote("Offline: ${(conn as Conn.Offline).why}") }; return@LazyColumn }
            when (val s = state) {
                null, PreviewState.Asking -> item { EmptyNote("Looking for servers…") }
                is PreviewState.Missing -> item { EmptyNote(s.why) }
                is PreviewState.Ports -> {
                    if (s.ports.isEmpty()) item { EmptyNote("Nothing in ${focus.folder} listens on a port. Ask its agent to start the dev server, then Refresh.") }
                    else item {
                        GroupCard {
                            s.ports.forEachIndexed { i, p ->
                                if (i > 0) RowDivider(16.dp)
                                PortLine(p, busy = s.opening == p.port, opened = s.link?.takeIf { it.port == p.port }) { client.openPreview(focus.grove, focus.repo, focus.folder, p.port) }
                            }
                        }
                    }
                    if (s.note.isNotEmpty()) item { Note(s.note, bad = true) }
                    s.link?.let { link ->
                        val address = Preview.urlOf(link, bridge.url)
                        item {
                            GroupHeader("Port ${link.port}")
                        }
                        item {
                            if (address == null) Note("The bridge sent no address for it, and this bridge's own has no host.", bad = true)
                            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PillButton("Open here", { buzz(); browsing = address }, Modifier.weight(1f), primary = true)
                                PillButton("In browser", { buzz(); uri.openUri(address) }, Modifier.weight(1f))
                            }
                        }
                    }
                    item { Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.Center) { LinkButton("Refresh") { client.askPreview(focus.grove, focus.repo, focus.folder) } } }
                }
            }
            item {
                Text(
                    "The page is the dev server's own, shown through the bridge behind your Tailscale login. One preview at a time per browser: opening another replaces it.",
                    color = Quiet, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun PortLine(p: PreviewPort, busy: Boolean, opened: PreviewLink?, onOpen: () -> Unit) {
    val buzz = rememberBuzz()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = !busy, role = Role.Button) { buzz(); onOpen() }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Port ${p.port}", color = OnBg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            val sub = Preview.describe(p)
            if (sub.isNotEmpty()) Text(sub, color = Quiet, fontSize = 13.sp)
        }
        Text(if (busy) "Opening…" else if (opened != null) "Ready" else "›", color = if (opened != null) Ok else Quiet, fontSize = if (busy || opened != null) 14.sp else 20.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

/** The preview in the app: a WebView of the bridge's preview address. Back steps back through its pages, then closes it. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PreviewBrowser(address: String, title: String, onClose: () -> Unit) {
    var web by remember { mutableStateOf<WebView?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val uri = LocalUriHandler.current
    BackHandler { val w = web; if (w != null && w.canGoBack()) w.goBack() else onClose() }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader(title, note = "Preview") {
            ToolButton("Close", onClose) { Icon(IconKind.Back, OnBg) }
        }
        failure?.let { Note(it, bad = true) }
        AndroidView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true // a dev server's page is an app
                    settings.domStorageEnabled = true
                    // The page is the dev server's: it gets no access to the phone's files or to other apps' content.
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webViewClient = object : WebViewClient() {
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (request.isForMainFrame) failure = "Couldn't load it: ${error.description}. Is Tailscale connected, and the bridge's preview listener on?"
                        }
                        override fun onPageFinished(view: WebView, url: String) { failure = null }
                    }
                    loadUrl(address)
                    web = this
                }
            },
            onRelease = { it.destroy(); web = null },
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("Reload", { web?.reload() }, Modifier.weight(1f))
            PillButton("In browser", { uri.openUri(web?.url ?: address) }, Modifier.weight(1f))
        }
    }
}
