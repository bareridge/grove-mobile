package com.jjrpf.grovemobile.app

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.core.app.NotificationManagerCompat

// What the phone itself does to notifications: Android 13+'s permission, notifications switched
// off for the app or for its urgent channel, and battery rules that hold a woken app back. The
// decision is plain Kotlin (tested on the JVM); reading the phone and opening its settings is below.

/** How the phone stands, as read from Android. */
data class DeviceState(
    /** Android 13+'s POST_NOTIFICATIONS is granted (always true before 13). */
    val permission: Boolean,
    /** Notifications aren't switched off for the whole app in the phone's settings. */
    val appNotifications: Boolean,
    /** The "Waiting on you" channel isn't switched off. */
    val urgentChannel: Boolean,
    /** Battery optimisation applies to the app (the phone's default): Doze can delay its wake-ups. */
    val batteryOptimised: Boolean,
    /** Battery use is "Restricted" for the app: Android may hold its pushes back altogether. */
    val backgroundRestricted: Boolean,
)

enum class Fix { AskPermission, NotificationSettings, BatterySettings, AppDetails }

/** One thing in the way, in words for a person, and what fixes it. [blocking]: nothing is shown until it is fixed. */
data class DeviceProblem(val text: String, val action: String, val fix: Fix, val blocking: Boolean)

/**
 * What to tell someone who has notifications turned on for a bridge (nothing before that: the
 * permission is asked when they turn it on). Blocking problems come first.
 */
fun deviceProblems(subscribed: Boolean, s: DeviceState, canAskPermission: Boolean): List<DeviceProblem> {
    if (!subscribed) return emptyList()
    val out = ArrayList<DeviceProblem>()
    if (!s.permission) out += DeviceProblem("Android isn't letting Grove show notifications, so nothing arrives.", "Allow notifications", if (canAskPermission) Fix.AskPermission else Fix.NotificationSettings, true)
    else if (!s.appNotifications) out += DeviceProblem("Notifications are switched off for Grove in the phone's settings.", "Turn them on", Fix.NotificationSettings, true)
    else if (!s.urgentChannel) out += DeviceProblem("\"Waiting on you\" notifications are switched off in the phone's settings.", "Turn them on", Fix.NotificationSettings, true)
    if (s.backgroundRestricted) out += DeviceProblem("Battery use is Restricted for Grove: Android may hold its notifications back.", "Change battery use", Fix.AppDetails, false)
    else if (s.batteryOptimised) out += DeviceProblem("Battery optimisation can delay notifications while the screen is off. Set Grove to not optimised (Tailscale too, so the bridge can be reached).", "Battery settings", Fix.BatterySettings, false)
    return out
}

object DeviceChecks {
    fun read(context: Context): DeviceState {
        val nm = context.getSystemService(NotificationManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val urgent = nm.getNotificationChannel(Channels.NEEDS_YOU)
        return DeviceState(
            permission = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            appNotifications = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            urgentChannel = urgent == null || urgent.importance != NotificationManager.IMPORTANCE_NONE,
            batteryOptimised = !power.isIgnoringBatteryOptimizations(context.packageName),
            backgroundRestricted = Build.VERSION.SDK_INT >= 28 && am.isBackgroundRestricted,
        )
    }

    /** The phone's own settings page for a fix. None of them needs a permission of ours. */
    fun settingsIntent(context: Context, fix: Fix): Intent = when (fix) {
        Fix.NotificationSettings, Fix.AskPermission -> Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
        Fix.BatterySettings -> Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        Fix.AppDetails -> Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null))
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Whether the native app is on screen, for a push handled in the same process (set by AppActivity). */
object AppVisible {
    @Volatile var now: Boolean = false
}
