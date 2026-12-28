package com.jjrpf.grovemobile.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands a downloaded update APK to Android's package installer via [FileProvider],
 * and opens the system "Install unknown apps" screen when permission hasn't been granted yet.
 */
object AppInstaller {
    const val APK_MIME = "application/vnd.android.package-archive"

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesIntent(context: Context): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun installApkIntent(context: Context, filePath: String): Intent? {
        val file = File(filePath)
        if (!file.isFile) return null
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * Launches the package installer for [filePath]. If the user hasn't allowed installs from this
     * app yet, opens Android's "Install unknown apps" setting instead and returns false.
     */
    fun launchInstall(context: Context, filePath: String): Boolean {
        if (Shots.refuse()) return false
        if (!canInstallPackages(context)) {
            context.startActivity(unknownSourcesIntent(context))
            return false
        }
        val intent = installApkIntent(context, filePath) ?: return false
        context.startActivity(intent)
        return true
    }

    /**
     * What a tap on Install does. Answers the file to install once Android allows it, when the person was sent to say so;
     * null otherwise, also when screenshot mode refused the tap, which must never install later by itself.
     */
    fun installOrWait(context: Context, filePath: String): String? {
        if (Shots.refuse()) return null
        return if (launchInstall(context, filePath)) null else filePath
    }
}
