package com.jjrpf.grovemobile.app

import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity

/** The native app: a list of bridges, and each one's Grove page. */
class AppActivity : FragmentActivity() {
    private val model: AppModel by viewModels()
    private var camera: ShotCamera? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Screenshot mode ends when the app is closed: a fresh start never has it on.
        // Also the first use of Shots, before anything is composed (see its comment).
        if (savedInstanceState == null) { Shots.end(); Shots.report = false; Shots.pictures.clear() }
        val toast = Toast.makeText(applicationContext, "", Toast.LENGTH_SHORT)
        Shots.say = { words -> runOnUiThread { toast.setText(words); toast.show() } }
        val camera = ShotCamera(this, taken = { model.feedback.ui.value.draft.pictures.size + Shots.pictures.size }) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        this.camera = camera
        setContent {
            val settings by model.settings.collectAsState()
            val dark = settings.theme.isDark(isSystemInDarkTheme())
            // The bars follow the chosen look, not only the phone's.
            DisposableEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                onDispose {}
            }
            DisposableEffect(Shots.on) {
                if (Shots.on) camera.show() else model.resumeOutboxes()
                onDispose { camera.hide() }
            }
            GroveTheme(dark) { AppRoot(model) }
        }
        openFrom(intent)
        // A prompt link opens once: not again when the screen turns and this is made anew.
        if (savedInstanceState == null) openLink(intent)
    }

    override fun onDestroy() {
        camera?.hide()
        if (isFinishing) Shots.end()
        super.onDestroy()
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

    // Connections are kept only while the app is on screen (and a few seconds after, see [AppModel.leave]). Waking it with the app closed is push's job.
    override fun onStart() {
        super.onStart()
        AppVisible.now = true
        PromptHost.activity = this
        camera?.resume()
        model.start()
        // An upload that went on by itself while the app was away may have been refused its service then.
        if (UploadHub.get(applicationContext).busy) UploadService.start(applicationContext)
    }

    override fun onStop() {
        AppVisible.now = false
        if (PromptHost.activity === this) PromptHost.activity = null
        camera?.pause()
        // A turned screen is made again at once; a closed app isn't coming back.
        if (!isChangingConfigurations) { if (isFinishing) model.stop() else model.leave() }
        super.onStop()
    }
}
