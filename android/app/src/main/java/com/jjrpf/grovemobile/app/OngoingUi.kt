package com.jjrpf.grovemobile.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jjrpf.grovemobile.R
import java.text.DateFormat
import java.util.Date

// The Android side of #76: the last read of what is in flight is kept in preferences, and the ongoing
// notification and the home-screen widget are drawn from it. The counts are made in Ongoing.kt.

/** Where the last [OngoingSnapshot] is kept, so the widget and a push wake can draw it with the app closed. */
class OngoingStore(context: Context) {
    private val p = context.getSharedPreferences("grove-ongoing", Context.MODE_PRIVATE)
    fun read(): OngoingSnapshot = OngoingSnapshot.decode(p.getString("snapshot", null))
    fun write(s: OngoingSnapshot) = p.edit().putString("snapshot", s.encode()).apply()
}

object OngoingUi {
    const val CHANNEL = "ongoing"
    private const val ID = 7600
    private const val ROWS = 4
    /** The switch as it was last drawn by [refresh], in this process. */
    @Volatile private var drawnEnabled: Boolean? = null

    /** Reads the panes of every bridge in [read], keeps the result, and redraws the notification and every widget. */
    fun refresh(context: Context, read: List<BridgePanes>, hidden: (String) -> Set<String>, known: List<Bridge>, enabled: Boolean) {
        val store = OngoingStore(context)
        val old = store.read()
        val ids = known.map { it.id }.toSet()
        val prev = old.copy(machines = old.machines.filter { it.bridgeId in ids })
        val next = Ongoing.compute(read, hidden, prev, System.currentTimeMillis(), known.map { it.id })
        // The open app comes here on every change of any pane: draw only when what is shown would differ.
        if (!ongoingChanged(old, next) && enabled == drawnEnabled) return
        store.write(next)
        drawnEnabled = enabled
        draw(context, next, enabled)
    }

    fun hasWidgets(context: Context): Boolean =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, OngoingWidget::class.java)).isNotEmpty()

    /** Redraws from the kept snapshot: the notification when [enabled] and there is something going on, and the widgets. */
    fun draw(context: Context, s: OngoingSnapshot, enabled: Boolean) {
        notification(context, s, enabled)
        val mgr = AppWidgetManager.getInstance(context)
        val ids = mgr.getAppWidgetIds(ComponentName(context, OngoingWidget::class.java))
        if (ids.isNotEmpty()) mgr.updateAppWidget(ids, widgetViews(context, s))
    }

    private fun open(context: Context, s: OngoingSnapshot, code: Int): PendingIntent {
        val intent = Intent(context, AppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        s.latest?.let { intent.putExtra(NoticeShower.EXTRA_BRIDGE, it.bridgeId).putExtra(NoticeShower.EXTRA_PANE, it.paneId) }
        return PendingIntent.getActivity(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notification(context: Context, s: OngoingSnapshot, enabled: Boolean) {
        val nm = NotificationManagerCompat.from(context)
        if (!Ongoing.shows(enabled, s) || !NoticeShower.allowed(context)) { nm.cancel(ID); return }
        val sys = context.getSystemService(NotificationManager::class.java)
        // Low importance: it sits in the shade without a sound or a pop-up; waiting on you still has its own channel.
        if (sys.getNotificationChannel(CHANNEL) == null) sys.createNotificationChannel(NotificationChannel(CHANNEL, "Agents in flight", NotificationManager.IMPORTANCE_LOW).apply { description = "What your agents are doing, while any are working" })
        val lines = s.machines.filter { it.total > 0 }.map { (if (s.machines.size > 1) "${it.name}: " else "") + Ongoing.line(it) }
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(Ongoing.title(s)).setContentText(Ongoing.body(s))
            .setStyle(NotificationCompat.InboxStyle().also { st -> lines.forEach { st.addLine(it) } })
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setShowWhen(true).setWhen(s.at) // when it was last read: it can't be fresher than the last connection
            .setContentIntent(open(context, s, ID))
        try { nm.notify(ID, b.build()) } catch (_: SecurityException) {}
    }

    private fun widgetViews(context: Context, s: OngoingSnapshot): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_ongoing)
        v.setTextViewText(R.id.widget_title, if (s.at == 0L) "Grove" else Ongoing.title(s))
        val rows = intArrayOf(R.id.widget_row0, R.id.widget_row1, R.id.widget_row2, R.id.widget_row3)
        val shown = s.machines.take(ROWS)
        rows.forEachIndexed { i, id ->
            val m = shown.getOrNull(i)
            v.setViewVisibility(id, if (m == null) View.GONE else View.VISIBLE)
            if (m != null) v.setTextViewText(id, "${m.name}: ${Ongoing.line(m)}" + if (i == ROWS - 1 && s.machines.size > ROWS) " (+${s.machines.size - ROWS} more)" else "")
        }
        v.setTextViewText(R.id.widget_foot, if (s.at == 0L) "Open Grove to read your machines" else "as of " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.at)))
        v.setOnClickPendingIntent(R.id.widget_root, open(context, s, ID + 1))
        return v
    }
}

/** The home-screen widget: agents needing you, working and done, per machine. A tap opens the app, on the agent that changed last. */
class OngoingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val settings = Settings.decode(context.getSharedPreferences("grove-native", 0).getString("settings", null))
        OngoingUi.draw(context, OngoingStore(context).read(), settings.ongoing)
    }
}
