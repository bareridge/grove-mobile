package com.jjrpf.grovemobile.app

import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity

/** The native app: a list of bridges, and each one's Grove page. */
class AppActivity : FragmentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by model.settings.collectAsState()
            val dark = settings.theme.isDark(isSystemInDarkTheme())
            // The bars follow the chosen look, not only the phone's.
            DisposableEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                onDispose {}
            }
            GroveTheme(dark) { CompositionLocalProvider(LocalListLook provides ListLook.of(settings)) { AppRoot(model) } }
        }
        openFrom(intent)
        // A prompt link opens once: not again when the screen turns and this is made anew.
        if (savedInstanceState == null) openLink(intent)
    }

    // A tap on a notification opens that bridge's page, and the agent's pane when it names one.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
        openLink(intent)
    }

    private fun openLink(intent: Intent?) {
        intent?.takeIf { it.action == Intent.ACTION_VIEW }?.let { model.openPromptLink(it.dataString) }
    }

    private fun openFrom(intent: Intent?) {
        intent?.getStringExtra(NoticeShower.EXTRA_BRIDGE)?.let { id ->
            if (intent.getBooleanExtra(NoticeShower.EXTRA_INBOX, false)) {
                model.openInboxFromNotification(id, intent.getStringExtra(NoticeShower.EXTRA_INBOX_FILE))
            } else {
                model.openFromNotification(id, intent.getStringExtra(NoticeShower.EXTRA_PANE))
            }
        }
    }

    // Connections are kept only while the app is on screen. Waking it with the app closed is push's job.
    override fun onStart() {
        super.onStart()
        AppVisible.now = true
        PromptHost.activity = this
        model.start()
        // An upload that went on by itself while the app was away may have been refused its service then.
        if (UploadHub.get(applicationContext).busy) UploadService.start(applicationContext)
    }

    override fun onStop() {
        AppVisible.now = false
        if (PromptHost.activity === this) PromptHost.activity = null
        model.stop()
        super.onStop()
    }
}
