package com.jjrpf.grovemobile.app

import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/** The native app: a list of bridges, and each one's Grove page. */
class AppActivity : ComponentActivity() {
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
            GroveTheme(dark) { AppRoot(model) }
        }
        openFrom(intent)
    }

    // A tap on a notification opens that bridge's page, and the agent's pane when it names one.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    private fun openFrom(intent: Intent?) {
        intent?.getStringExtra(NoticeShower.EXTRA_BRIDGE)?.let { id -> model.openFromNotification(id, intent.getStringExtra(NoticeShower.EXTRA_PANE)) }
    }

    // Connections are kept only while the app is on screen. Waking it with the app closed is push's job.
    override fun onStart() {
        super.onStart()
        AppVisible.now = true
        model.start()
    }

    override fun onStop() {
        AppVisible.now = false
        model.stop()
        super.onStop()
    }
}
