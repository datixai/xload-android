package ai.datix.xload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keeps downloads running while the app is in the background, with a progress notification. */
class DownloadService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Manager.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(DONE_CHANNEL, "Finished downloads",
            NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE_ALL) {
            Manager.pauseAll()
        }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFY_ID, build(), type)
        if (!running) {
            running = true
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xload:downloads").apply { acquire(24 * 3600_000L) }
            @Suppress("DEPRECATION")
            wifi = getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xload:wifi")?.apply { acquire() }
            Thread({ updateLoop() }, "xload-notify").apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    private fun updateLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        val announced = mutableSetOf<String>()
        synchronized(Manager.items) { Manager.items.filter { it.status == COMPLETE }.forEach { announced += it.id } }
        while (running) {
            Thread.sleep(1000)
            synchronized(Manager.items) { Manager.items.toList() }.forEach { d ->
                if (d.status == COMPLETE && announced.add(d.id)) notifyDone(nm, d)
            }
            if (!Manager.hasWork()) {
                running = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                break
            }
            nm.notify(NOTIFY_ID, build())
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun build(): Notification {
        val act = Manager.active()
        val pause = PendingIntent.getService(this, 1,
            Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(0, "Pause all", pause)
        if (act.isEmpty()) {
            b.setContentTitle("Xload").setContentText("Waiting for the queue or a retry")
        } else {
            val total = act.sumOf { maxOf(it.size, 0) }
            val got = act.sumOf { it.downloaded }
            b.setContentTitle("${act.size} downloading, ${humanSize(Manager.totalSpeed().toLong())}/s")
                .setContentText(if (act.size == 1) "${act[0].fileName}: ${humanSize(got)} of ${humanSize(total)}"
                                else "${humanSize(got)} of ${humanSize(total)}")
            if (total > 0) b.setProgress(1000, (got * 1000 / total).toInt(), false) else b.setProgress(0, 0, true)
        }
        return b.build()
    }

    private fun notifyDone(nm: NotificationManager, d: DownloadItem) {
        val n = NotificationCompat.Builder(this, DONE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Download complete")
            .setContentText("${d.fileName} (${humanSize(d.size)})")
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
        nm.notify(d.id.hashCode(), n)
    }

    override fun onDestroy() {
        running = false
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        Manager.save()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "downloads"
        const val DONE_CHANNEL = "done"
        const val NOTIFY_ID = 7
        const val ACTION_PAUSE_ALL = "ai.datix.xload.PAUSE_ALL"
    }
}

class XloadApp : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        Manager.init(this)
    }
}
