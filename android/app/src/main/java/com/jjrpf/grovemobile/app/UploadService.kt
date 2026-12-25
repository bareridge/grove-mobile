package com.jjrpf.grovemobile.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream

// The Android side of big uploads (BigUpload.kt has the rest): reading a picked file from any offset, asking
// whether the connection is metered, and a foreground service that keeps the process alive while bytes are
// going out, with one notification that shows how far it is.

/** A file the system's picker handed over, read through its content resolver. */
class AndroidSource(private val context: Context, private val uri: Uri) : UploadSource {
    override val size: Long get() = sizeOf(context, uri)

    override fun open(offset: Long): InputStream {
        val pfd = try { context.contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
        if (pfd != null) {
            // Closing this stream closes the descriptor, once.
            val fis = ParcelFileDescriptor.AutoCloseInputStream(pfd)
            try {
                if (offset > 0) {
                    try { fis.channel.position(offset) } catch (e: IOException) { skipFully(fis, offset) }
                }
            } catch (e: IOException) {
                fis.close()
                throw e
            }
            return fis
        }
        val s = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open that file.")
        try { skipFully(s, offset) } catch (e: IOException) { s.close(); throw e }
        return s
    }

    /** Whether the file can still be opened (a picked file's permission may be gone after the app was killed). */
    fun readable(): Boolean = try { open(0).close(); true } catch (e: Exception) { false }

    companion object {
        fun sizeOf(context: Context, uri: Uri): Long {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
                }
            } catch (e: Exception) { /* try the descriptor */ }
            return try { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1 } catch (e: Exception) { -1 }
        }

        private fun skipFully(s: InputStream, n: Long) {
            var left = n
            val sink = ByteArray(8192)
            while (left > 0) {
                val k = s.skip(left)
                if (k > 0) left -= k
                else {
                    val r = s.read(sink, 0, minOf(sink.size.toLong(), left).toInt())
                    if (r < 0) throw IOException("The file is shorter than expected.")
                    left -= r
                }
            }
        }
    }
}

/** Mobile data and metered hotspots count as metered. */
class AndroidNetworkGate(private val context: Context) : NetworkGate {
    override fun metered(): Boolean = try {
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
    } catch (e: Exception) { false }
}

/** The one [UploadManager] of the app, and the service that keeps it alive while it works. */
object UploadHub {
    @Volatile private var manager: UploadManager? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun get(context: Context): UploadManager {
        manager?.let { return it }
        synchronized(this) {
            manager?.let { return it }
            val app = context.applicationContext
            val m = UploadManager(
                FileUploadStore(File(app.filesDir, "uploads.json")),
                scope,
                AndroidNetworkGate(app),
                sources = { job -> AndroidSource(app, Uri.parse(job.uri)).takeIf { it.readable() } },
                onActive = { on -> if (on) UploadService.start(app) },
            )
            manager = m
            watchNetwork(app, m)
            return m
        }
    }

    /**
     * Follows the app's default network for as long as the process lives. Through a VPN that is the VPN's network,
     * whose metered flag Android takes from the network under it (unless the VPN calls itself metered).
     */
    private fun watchNetwork(app: Context, m: UploadManager) {
        val watch = NetworkWatch(scope, m::metered, m::unmetered)
        try {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = watch.changed(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                override fun onLost(network: Network) = watch.lost()
            })
        } catch (e: Exception) { /* no callback: the upload still waits for the tap */ }
    }
}

/**
 * Keeps the app running while a big upload is under way, so the screen going off, another app in front or a
 * switch from Wi-Fi to mobile data doesn't stop it. It stops itself when nothing is being sent: an upload waiting
 * for a tap (paused, asking about mobile data) needs no service. Not sticky: after a kill the app offers to resume.
 */
class UploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: Job? = null
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val hub = UploadHub.get(applicationContext)
        // Within seconds of startForegroundService: say what it is now, then keep it current.
        show(Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Uploads").setOngoing(true).build())
        if (lock == null) {
            lock = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grove:uploads")?.apply { setReferenceCounted(false); acquire(WAKE_LIMIT_MS) }
        }
        if (watching == null) {
            watching = scope.launch {
                hub.views.collect { views ->
                    if (views.values.none { it.phase.active }) { stopSelf(); return@collect }
                    show(build(UploadText.notification(views.values), views.values.filter { it.phase.active }))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun build(text: Pair<String, String>, active: List<UploadView>): Notification {
        val total = active.sumOf { it.total }
        val sent = active.sumOf { it.sent }
        val open = PendingIntent.getActivity(this, 0, Intent(this, AppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle(text.first).setContentText(text.second)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).setCategory(Notification.CATEGORY_PROGRESS)
        if (total > 0) b.setProgress(1000, (sent * 1000 / total).toInt(), false)
        return b.build()
    }

    private fun show(n: Notification) {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Uploads", NotificationManager.IMPORTANCE_LOW).apply { description = "Files going to your bridge, while they are being sent" })
        ServiceCompat.startForeground(this, ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    // Android 15 limits a data-sync service to about six hours: pause what is running (the bridge keeps what it has) instead of being killed.
    override fun onTimeout(startId: Int, fgsType: Int) {
        UploadHub.get(applicationContext).pauseAll()
        stopSelf()
    }

    override fun onTimeout(startId: Int) = onTimeout(startId, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override fun onDestroy() {
        watching?.cancel()
        watching = null
        scope.coroutineContext[Job]?.cancel()
        try { lock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        lock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "uploads"
        private const val ID = 4207
        private const val WAKE_LIMIT_MS = 6L * 60 * 60 * 1000

        fun start(context: Context) {
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, UploadService::class.java))
            } catch (e: Exception) {
                // Not allowed to start one from the background: the upload still runs while the app is open.
            }
        }
    }
}
