package com.jjrpf.grovemobile.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.window.DialogWindowProvider
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The floating button of screenshot mode and the picture it takes. The button is a window of its
 * own on top of whichever window is frontmost (so it works over a sheet or a dialog), and is in no
 * picture, since a picture is made of the app's other windows. Only this app's windows are read:
 * no status bar, no notifications, no keyboard.
 *
 * Android 8 and 9 can't list an app's windows, so there a picture is the page alone, without a
 * sheet or dialog over it.
 */
internal class ShotCamera(private val activity: Activity, private val taken: () -> Int, private val buzz: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var button: LinearLayout? = null
    private var shoot: Button? = null
    private var under: View? = null
    private var x = 0
    private var y = 0

    private val follow = object : Runnable {
        override fun run() {
            place()
            handler.postDelayed(this, 250)
        }
    }

    fun show() {
        if (scope != null) return
        scope = MainScope()
        handler.post(follow)
    }

    /** Off screen there is nothing to follow. */
    fun pause() = handler.removeCallbacks(follow)

    fun resume() {
        if (scope == null) return
        handler.removeCallbacks(follow)
        handler.post(follow)
    }

    fun hide() {
        handler.removeCallbacks(follow)
        scope?.cancel()
        scope = null
        remove()
    }

    private fun remove() {
        button?.let { try { activity.windowManager.removeViewImmediate(it) } catch (_: Exception) {} }
        button = null
        under = null
    }

    /** This app's windows, back to front, without the button's. */
    private fun windows(): List<View> {
        val all = if (Build.VERSION.SDK_INT >= 29) WindowInspector.getGlobalWindowViews() else listOf(activity.window.decorView)
        return all.filter { it !== button && it.isShown && it.windowVisibility == View.VISIBLE && it.width > 0 && it.height > 0 }
    }

    /** Puts the button over the frontmost window that can carry one (a menu's popup can't). */
    private fun place() {
        val top = windows().lastOrNull { ((it.layoutParams as? WindowManager.LayoutParams)?.type ?: 0) < WindowManager.LayoutParams.FIRST_SUB_WINDOW } ?: return
        if (top === under && button?.isAttachedToWindow == true) return
        if (top.windowToken == null) return
        remove()
        val view = build()
        try {
            activity.windowManager.addView(view, params().also { it.token = top.windowToken })
            button = view
            under = top
        } catch (_: Exception) { /* that window is closing: the next turn tries again */ }
    }

    private fun params() = WindowManager.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).also { it.gravity = Gravity.END or Gravity.CENTER_VERTICAL; it.x = x; it.y = y }

    private fun label() = "📷 ${taken()}/${Feedback.MAX_PICTURES}"

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun build(): LinearLayout {
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        // Dragged out of the way of what is being pictured by its handle.
        val handle = TextView(activity).apply {
            text = "≡"
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(204, 0, 0, 0))
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(32)
            contentDescription = "Move the camera button"
        }
        var fromX = 0f
        var fromY = 0f
        handle.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                // The window is held by its right edge, so x grows to the left.
                x = (x - (e.rawX - fromX)).toInt().coerceAtLeast(0)
                y = (y + (e.rawY - fromY)).toInt()
                button?.let { try { activity.windowManager.updateViewLayout(it, params().also { p -> p.token = under?.windowToken }) } catch (_: Exception) {} }
            }
            fromX = e.rawX
            fromY = e.rawY
            true
        }
        val camera = Button(activity).apply {
            text = label()
            isAllCaps = false
            contentDescription = "Take a picture, ${taken()} of ${Feedback.MAX_PICTURES} taken"
            setOnClickListener { take() }
        }
        val done = Button(activity).apply {
            text = "Done"
            isAllCaps = false
            contentDescription = "Done taking pictures"
            setOnClickListener { Shots.end(toReport = true) }
        }
        shoot = camera
        box.addView(handle)
        box.addView(camera)
        box.addView(done)
        return box
    }

    private fun take() {
        if (taken() >= Feedback.MAX_PICTURES) { Shots.say("A report takes ${Feedback.MAX_PICTURES} pictures at most."); return }
        if (ScreenGuard.held) { Shots.say("This screen takes a secret: no pictures here."); return }
        scope?.launch {
            val shot = try { picture() } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
            // A secret field may have appeared while the picture was made.
            if (!Shots.on || ScreenGuard.held) return@launch
            if (shot == null) { Shots.say("Couldn't take that picture."); return@launch }
            Shots.pictures.add(shot)
            buzz()
            shoot?.text = label()
            shoot?.contentDescription = "Take a picture, ${taken()} of ${Feedback.MAX_PICTURES} taken"
        }
    }

    /** This app's windows as one picture, or null when one couldn't be copied. */
    suspend fun picture(): Bitmap? {
        val page = activity.window.decorView
        val out = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val origin = IntArray(2).also { page.getLocationOnScreen(it) }
        for (root in windows()) {
            val window = windowOf(root)
            // A popup that can't be drawn is left out of the picture: less in it, never more.
            val pixels = if (window != null) copy(window, root) ?: return null else drawn(root) ?: continue
            val at = IntArray(2).also { root.getLocationOnScreen(it) }
            // A dialog's dimming is the system's, not in its pixels.
            val attrs = window?.attributes
            if (root !== page && attrs != null && attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) canvas.drawColor(Color.argb((attrs.dimAmount * 255).toInt(), 0, 0, 0))
            canvas.drawBitmap(pixels, (at[0] - origin[0]).toFloat(), (at[1] - origin[1]).toFloat(), null)
            pixels.recycle()
        }
        return out
    }

    private fun windowOf(root: View): Window? = if (root === activity.window.decorView) activity.window else dialogIn(root)

    private fun dialogIn(v: View): Window? = when (v) {
        is DialogWindowProvider -> v.window
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { dialogIn(v.getChildAt(it)) }
        else -> null
    }

    private suspend fun copy(window: Window, root: View): Bitmap? = suspendCancellableCoroutine { done ->
        val b = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(window, b, { result -> done.resume(if (result == PixelCopy.SUCCESS) b else null) }, handler)
        } catch (e: IllegalArgumentException) {
            done.resume(null)
        }
    }

    /** A popup has no [Window] to copy from: it draws itself. */
    private fun drawn(root: View): Bitmap? = try {
        Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
    } catch (e: IllegalArgumentException) {
        null // a layer software drawing can't do
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
}
