package ai.datix.xload

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.io.File
import java.util.Collections

/** Download list, queue, settings and saving. One instance for the whole app. */
object Manager {
    lateinit var app: Context
        private set
    lateinit var engine: Engine
        private set
    val items: MutableList<DownloadItem> = Collections.synchronizedList(mutableListOf())
    private val limiters = mutableMapOf<String, SpeedLimiter>()
    val globalLimiter = SpeedLimiter()
    @Volatile var queueRunning = false
    private var started = false

    // settings
    private val prefs get() = app.getSharedPreferences("xload", Context.MODE_PRIVATE)
    var connections: Int
        get() = prefs.getInt("connections", 8)
        set(v) = prefs.edit().putInt("connections", v.coerceIn(1, 32)).apply()
    var maxActive: Int
        get() = prefs.getInt("maxActive", 3)
        set(v) = prefs.edit().putInt("maxActive", v.coerceIn(1, 10)).apply()
    var speedLimitKb: Int
        get() = prefs.getInt("speedLimitKb", 0)
        set(v) {
            prefs.edit().putInt("speedLimitKb", maxOf(0, v)).apply()
            globalLimiter.bytesPerSec = maxOf(0, v) * 1024L
        }
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", false)
        set(v) = prefs.edit().putBoolean("wifiOnly", v).apply()

    private val file get() = AtomicFile(File(app.filesDir, "downloads.json"))

    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        engine = Engine(app, globalLimiter) { save() }
        globalLimiter.bytesPerSec = speedLimitKb * 1024L
        load()
        Thread({ loop() }, "xload-manager").apply { isDaemon = true; start() }
    }

    fun limiterFor(d: DownloadItem): SpeedLimiter = synchronized(limiters) {
        limiters.getOrPut(d.id) { SpeedLimiter() }
    }

    // ---------------------------------------------------------------- saving
    private fun load() {
        try {
            val arr = JSONArray(String(file.readFully()))
            for (i in 0 until arr.length()) items.add(DownloadItem.fromJson(arr.getJSONObject(i)))
        } catch (_: Exception) {
            // first start, or nothing saved yet
        }
    }

    @Synchronized
    fun save() {
        val arr = JSONArray()
        synchronized(items) { items.forEach { arr.put(it.toJson()) } }
        val f = file
        val out = f.startWrite()
        try {
            out.write(arr.toString().toByteArray())
            f.finishWrite(out)                       // writes, syncs and swaps in one step
        } catch (e: Exception) {
            f.failWrite(out)
        }
    }

    // ----------------------------------------------------------------- items
    fun add(url: String, name: String?, startNow: Boolean, conns: Int = connections,
            referer: String = "", cookies: String = ""): DownloadItem {
        val d = DownloadItem(url = url, fileName = if (name.isNullOrBlank()) nameFromUrl(url) else safeName(name),
            nameLocked = !name.isNullOrBlank())
        d.connections = conns
        d.referer = referer
        d.cookies = cookies
        items.add(0, d)
        if (startNow) start(d) else d.status = QUEUED
        save()
        return d
    }

    fun start(d: DownloadItem) {
        if (wifiOnly && isMetered()) {
            d.status = QUEUED
            d.error = "Waiting for Wi-Fi"
            queueRunning = true
            return
        }
        engine.start(d)
        ensureService()
    }

    fun pause(d: DownloadItem) {
        engine.pause(d)
        save()
    }

    fun pauseAll() {
        queueRunning = false
        synchronized(items) { items.filter { it.running }.forEach { engine.pause(it) } }
        save()
    }

    fun resumeAll() {
        synchronized(items) { items.toList() }.filter { it.status in listOf(PAUSED, ERROR, STOPPED, QUEUED) }
            .forEach { start(it) }
    }

    fun restart(d: DownloadItem) {
        Thread {
            engine.restart(d)
            start(d)
            save()
        }.start()
    }

    fun remove(d: DownloadItem, deleteFile: Boolean) {
        Thread {
            engine.pause(d)
            d.thread?.join(5000)
            items.remove(d)
            val u = d.uri
            if (u != null && (d.status != COMPLETE || deleteFile)) {
                try { app.contentResolver.delete(Uri.parse(u), null, null) } catch (_: Exception) {}
            }
            save()
        }.start()
    }

    fun active() = synchronized(items) { items.filter { it.running } }
    fun totalSpeed() = active().sumOf { it.speed }
    fun hasWork() = synchronized(items) {
        items.any { it.running || it.status == QUEUED || (it.status == ERROR && it.retryable) }
    }

    private fun isMetered(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm?.isActiveNetworkMetered ?: false
    }

    fun ensureService() {
        try {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        } catch (_: Exception) {
            // not allowed from the background on new Android versions; the app starts it when opened
        }
    }

    // ------------------------------------------------------------ background
    private fun loop() {
        var lastSave = 0L
        while (true) {
            try {
                Thread.sleep(1000)
                tickQueue()
                tickRetry()
                val now = System.currentTimeMillis()
                if (active().isNotEmpty() && now - lastSave > 3000) {
                    save(); lastSave = now
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun tickQueue() {
        if (!queueRunning) {
            if (synchronized(items) { items.none { it.status == QUEUED } }) return
            queueRunning = true
        }
        if (wifiOnly && isMetered()) return
        val running = active().size
        val waiting = synchronized(items) { items.filter { it.status == QUEUED && !it.running } }.reversed()
        val free = maxOf(0, maxActive - running)
        waiting.take(free).forEach { it.fromQueue = true; it.error = ""; engine.start(it); ensureService() }
        if (waiting.isEmpty() && running == 0) queueRunning = false
    }

    /** Downloads stopped by a network problem are tried again every minute. */
    private fun tickRetry() {
        val now = System.currentTimeMillis()
        synchronized(items) { items.toList() }.forEach { d ->
            if (d.status == ERROR && d.retryable && !d.running) {
                if (d.retryAt == 0L) d.retryAt = now + 60_000
                else if (now >= d.retryAt) { d.retryAt = 0L; start(d) }
            }
        }
    }
}
