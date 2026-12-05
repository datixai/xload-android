package ai.datix.xload

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.system.Os
import android.webkit.MimeTypeMap
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.io.FileOutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multi-connection download engine.
 *
 * A file is split into byte ranges that are downloaded at the same time over separate
 * connections and written straight into their place in one file in Downloads/Xload.
 * When a connection finishes early, the biggest remaining range is split again
 * (dynamic segmentation). Written data is forced to disk every 2 seconds and only that
 * confirmed amount is saved as progress, so a crash or a phone restart never leaves holes.
 */

const val QUEUED = "Queued"
const val DOWNLOADING = "Downloading"
const val PAUSED = "Paused"
const val COMPLETE = "Complete"
const val ERROR = "Error"
const val STOPPED = "Stopped"

private const val MIN_SEGMENT = 1L shl 20
private const val MIN_SPLIT = 512L * 1024
private const val SYNC_MS = 2000L

class Segment(var start: Long, var end: Long, var pos: Long = start) {
    // end is inclusive; -1 means the size is unknown
    var saved: Long = pos
    @Volatile var active = false
    @Volatile var state = "Waiting"
    var connNo = 0
    val done get() = end >= 0 && pos > end
    fun remaining() = if (end < 0) -1 else end - pos + 1
}

class FatalError(msg: String) : Exception(msg)
class TooManyConnections : Exception("server busy")

class SpeedLimiter(@Volatile var bytesPerSec: Long = 0) {
    private var allowance = 0.0
    private var last = System.nanoTime()
    fun consume(n: Int) {
        val rate = bytesPerSec
        if (rate <= 0) return
        var wait = 0L
        synchronized(this) {
            val now = System.nanoTime()
            allowance = minOf(rate.toDouble(), allowance + (now - last) / 1e9 * rate)
            last = now
            allowance -= n
            if (allowance < 0) wait = (-allowance / rate * 1000).toLong()
        }
        if (wait > 0) Thread.sleep(minOf(wait, 2000))
    }
}

object Net {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .build()
    const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/130.0 Mobile Safari/537.36 Xload/1.1"
}

fun humanSize(n: Long): String {
    if (n < 0) return "Unknown"
    var v = n.toDouble()
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "${n} B" else String.format("%.2f %s", v, units[i])
}

fun humanTime(sec: Double?): String {
    if (sec == null || sec < 0 || sec > 360000) return ""
    val s = sec.toLong()
    val h = s / 3600; val m = (s % 3600) / 60; val r = s % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${r}s"
        else -> "${r}s"
    }
}

fun safeName(name: String): String {
    val clean = name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim(' ', '.')
    return clean.take(200).ifEmpty { "download" }
}

fun nameFromUrl(url: String): String {
    val path = Uri.parse(url).path ?: ""
    val last = path.substringAfterLast('/')
    return safeName(try { URLDecoder.decode(last, "UTF-8") } catch (e: Exception) { last })
}

fun nameFromDisposition(v: String?): String? {
    if (v == null) return null
    Regex("filename\\*\\s*=\\s*[^']*'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(v)?.let {
        return safeName(URLDecoder.decode(it.groupValues[1].trim('"', ' '), "UTF-8"))
    }
    Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(v)?.let {
        return safeName(it.groupValues[1].trim())
    }
    return null
}

class DownloadItem(
    val id: String = UUID.randomUUID().toString().take(12),
    var url: String,
    var fileName: String,
    var nameLocked: Boolean = false,
) {
    var size = -1L
    var resumable = false
    var etag = ""
    var lastModified = ""
    var mime = "application/octet-stream"
    var uri: String? = null
    var segments: MutableList<Segment> = Collections.synchronizedList(mutableListOf())
    @Volatile var status = STOPPED
    @Volatile var error = ""
    var retryable = false
    var added = System.currentTimeMillis()
    var finished = 0L
    var connections = 8
    var referer = ""
    var cookies = ""

    // live values, not saved
    @Volatile var speed = 0.0
    @Volatile var eta: Double? = null
    @Volatile var retryAt = 0L
    var fromQueue = false
    internal val stop = AtomicBoolean(false)
    internal var thread: Thread? = null
    internal val calls = Collections.synchronizedSet(mutableSetOf<Call>())
    @Volatile internal var fatal: Exception? = null
    val lock = Any()

    val running get() = thread?.isAlive == true
    val downloaded: Long get() = synchronized(lock) { segments.sumOf { it.pos - it.start } }
    val progress: Double
        get() = if (status == COMPLETE) 100.0 else if (size > 0) downloaded * 100.0 / size else 0.0

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("url", url); put("fileName", fileName); put("nameLocked", nameLocked)
        put("size", size); put("resumable", resumable); put("etag", etag); put("lastModified", lastModified)
        put("mime", mime); put("uri", uri ?: ""); put("added", added); put("finished", finished)
        put("connections", connections); put("referer", referer); put("cookies", cookies)
        put("retryable", retryable); put("error", error)
        put("status", if (status == DOWNLOADING) PAUSED else status)
        val arr = JSONArray()
        synchronized(lock) {
            // only bytes confirmed on disk count as downloaded
            for (s in segments) arr.put(JSONArray().put(s.start).put(s.end).put(s.saved))
        }
        put("segments", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadItem {
            val d = DownloadItem(o.getString("id"), o.getString("url"), o.getString("fileName"),
                o.optBoolean("nameLocked"))
            d.size = o.optLong("size", -1); d.resumable = o.optBoolean("resumable")
            d.etag = o.optString("etag"); d.lastModified = o.optString("lastModified")
            d.mime = o.optString("mime", "application/octet-stream")
            d.uri = o.optString("uri").ifEmpty { null }
            d.added = o.optLong("added"); d.finished = o.optLong("finished")
            d.connections = o.optInt("connections", 8); d.referer = o.optString("referer")
            d.cookies = o.optString("cookies"); d.retryable = o.optBoolean("retryable")
            d.error = o.optString("error"); d.status = o.optString("status", STOPPED)
            val arr = o.optJSONArray("segments") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONArray(i)
                d.segments.add(Segment(s.getLong(0), s.getLong(1), s.getLong(2)))
            }
            return d
        }
    }
}

class Engine(private val ctx: Context, private val globalLimiter: SpeedLimiter,
             private val onFinish: (DownloadItem) -> Unit) {

    fun start(d: DownloadItem) {
        if (d.running || d.status == COMPLETE) return
        d.stop.set(false); d.fatal = null; d.error = ""; d.retryable = false
        d.status = DOWNLOADING
        d.thread = Thread({ run(d) }, "dl-${d.id}").apply { isDaemon = true; start() }
    }

    fun pause(d: DownloadItem) {
        d.stop.set(true)
        synchronized(d.calls) { d.calls.forEach { it.cancel() } }
        if (d.status == DOWNLOADING || d.status == QUEUED) d.status = PAUSED
    }

    // ------------------------------------------------------------------ probe
    private fun request(d: DownloadItem, range: String?, ifRange: String? = null): Request {
        val b = Request.Builder().url(d.url)
            .header("User-Agent", Net.UA)
            .header("Accept-Encoding", "identity")
        if (range != null) b.header("Range", range)
        if (ifRange != null) b.header("If-Range", ifRange)
        if (d.referer.isNotEmpty()) b.header("Referer", d.referer)
        if (d.cookies.isNotEmpty()) b.header("Cookie", d.cookies)
        return b.build()
    }

    private fun probe(d: DownloadItem) {
        val call = Net.client.newCall(request(d, "bytes=0-0"))
        d.calls.add(call)
        try {
            call.execute().use { r ->
                if (r.code in listOf(400, 401, 403, 404, 405, 410, 451)) throw FatalError("Server answered HTTP ${r.code}")
                if (r.code >= 500) throw IOException("HTTP ${r.code}")
                if (r.code == 206) {
                    val total = Regex("/(\\d+)").find(r.header("Content-Range") ?: "")?.groupValues?.get(1)
                    d.size = total?.toLongOrNull() ?: -1
                    d.resumable = d.size > 0
                } else {
                    d.size = r.header("Content-Length")?.toLongOrNull() ?: -1
                    d.resumable = false
                }
                val enc = (r.header("Content-Encoding") ?: "identity").lowercase()
                if (enc != "identity" && enc.isNotEmpty()) d.resumable = false
                d.etag = r.header("ETag") ?: ""
                d.lastModified = r.header("Last-Modified") ?: ""
                val ctype = (r.header("Content-Type") ?: "").substringBefore(';').trim()
                if (!d.nameLocked) {
                    d.fileName = nameFromDisposition(r.header("Content-Disposition"))
                        ?: nameFromUrl(r.request.url.toString()).let { if (it == "download" || !it.contains('.')) {
                            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(ctype)
                            if (ext != null) "$it.$ext" else it
                        } else it }
                }
                val ext = d.fileName.substringAfterLast('.', "").lowercase()
                d.mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: ctype.ifEmpty { "application/octet-stream" }
            }
        } finally {
            d.calls.remove(call)
        }
    }

    // ------------------------------------------------------------ file access
    private fun createEntry(d: DownloadItem): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, d.fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, d.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Xload")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw FatalError("Could not create the file in Downloads/Xload")
        // the system may rename duplicates, e.g. "file (1).zip"
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) d.fileName = it.getString(0)
        }
        return uri
    }

    private fun openChannel(d: DownloadItem): Pair<ParcelFileDescriptor, FileChannel>? {
        val u = d.uri ?: return null
        return try {
            // keep the unfinished file from expiring while it is paused
            ctx.contentResolver.update(Uri.parse(u), ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }, null, null)
            val pfd = ctx.contentResolver.openFileDescriptor(Uri.parse(u), "rw") ?: return null
            Pair(pfd, FileOutputStream(pfd.fileDescriptor).channel)
        } catch (e: Exception) {
            null
        }
    }

    private fun checkSpace(d: DownloadItem) {
        if (d.size <= 0) return
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        val need = d.size - d.downloaded + 64L * 1024 * 1024
        if (free < need) throw FatalError("Not enough free space: needs ${humanSize(need)}, ${humanSize(free)} free.")
    }

    // -------------------------------------------------------------- main loop
    private fun plan(d: DownloadItem): MutableList<Segment> {
        val list = Collections.synchronizedList(mutableListOf<Segment>())
        if (d.resumable && d.size > 0) {
            val n = maxOf(1L, minOf(d.connections.toLong(), d.size / MIN_SEGMENT)).toInt()
            val step = d.size / n
            for (i in 0 until n) {
                val start = i * step
                val end = if (i == n - 1) d.size - 1 else (i + 1) * step - 1
                list.add(Segment(start, end))
            }
        } else {
            list.add(Segment(0, if (d.size > 0) d.size - 1 else -1))
        }
        return list
    }

    private fun run(d: DownloadItem) {
        var pfd: ParcelFileDescriptor? = null
        try {
            val fresh = d.segments.isEmpty()
            if (fresh || !d.resumable) {
                var attempts = 0
                while (true) {
                    try { probe(d); break } catch (e: FatalError) { throw e } catch (e: IOException) {
                        if (d.stop.get()) { d.status = PAUSED; return }
                        attempts++
                        if (attempts > 10) { d.retryable = true; throw e }
                        d.error = "Connecting failed, retry $attempts"
                        Thread.sleep(minOf(1000L shl attempts, 30000L))
                    }
                }
                d.error = ""
                checkSpace(d)
                if (d.uri != null) {
                    try { ctx.contentResolver.delete(Uri.parse(d.uri), null, null) } catch (_: Exception) {}
                }
                d.uri = createEntry(d).toString()
                synchronized(d.lock) { d.segments = plan(d) }
            }
            var opened = openChannel(d)
            if (opened == null) {
                // the unfinished file was removed: start this file again
                d.uri = createEntry(d).toString()
                synchronized(d.lock) { d.segments.forEach { it.pos = it.start; it.saved = it.start } }
                opened = openChannel(d) ?: throw FatalError("Could not open the file for writing")
            }
            pfd = opened.first
            val ch = opened.second
            if (d.size > 0 && ch.size() != d.size) Os.ftruncate(pfd.fileDescriptor, d.size)
            checkSpace(d)

            val workers = mutableListOf<Thread>()
            var lastBytes = d.downloaded
            var lastT = System.nanoTime()
            while (true) {
                synchronized(d.lock) {
                    var activeCount = d.segments.count { it.active }
                    for (s in d.segments.toList()) {
                        if (!s.active && !s.done && activeCount < d.connections) {
                            activeCount++
                            s.active = true
                            val used = d.segments.filter { it.active && it !== s }.map { it.connNo }.toSet()
                            s.connNo = (1..999).first { it !in used }
                            workers += Thread({ worker(d, s, ch) }).apply { isDaemon = true; start() }
                        }
                    }
                    val active = d.segments.count { it.active }
                    if (d.resumable && active < d.connections && !d.stop.get() && d.fatal == null) split(d)
                }
                Thread.sleep(500)
                if (d.stop.get()) break
                val now = System.nanoTime()
                val got = d.downloaded
                val inst = (got - lastBytes) / ((now - lastT) / 1e9)
                d.speed = if (d.speed == 0.0) inst else d.speed * 0.7 + inst * 0.3
                lastBytes = got; lastT = now
                if (d.size > 0 && d.speed > 1) d.eta = (d.size - got) / d.speed
                val allDone = synchronized(d.lock) { d.segments.all { it.done } }
                val anyActive = synchronized(d.lock) { d.segments.any { it.active } }
                if (allDone) break
                if (d.fatal != null && !anyActive) break
            }
            d.stop.set(true)
            synchronized(d.calls) { d.calls.forEach { it.cancel() } }
            workers.forEach { it.join(5000) }
            d.speed = 0.0; d.eta = null
            val allDone = synchronized(d.lock) { d.segments.all { it.done } }
            if (d.fatal != null && !allDone) {
                d.status = ERROR; d.error = d.fatal?.message ?: "Error"
                return
            }
            if (!allDone) {
                if (d.status == DOWNLOADING) d.status = PAUSED
                return
            }
            finish(d, ch)
        } catch (e: Exception) {
            d.speed = 0.0; d.eta = null
            d.status = ERROR
            d.error = e.message ?: e.toString()
            if (e is IOException) d.retryable = true
        } finally {
            try { pfd?.close() } catch (_: Exception) {}
            if (d.status == COMPLETE || d.status == ERROR) onFinish(d)
        }
    }

    private fun split(d: DownloadItem) {
        if (d.segments.any { !it.active && !it.done }) return
        val best = d.segments.filter { it.active && it.end >= 0 }.maxByOrNull { it.remaining() } ?: return
        if (best.remaining() < 2 * MIN_SPLIT) return
        val mid = best.pos + best.remaining() / 2
        val n = Segment(mid, best.end)
        best.end = mid - 1
        d.segments.add(n)
        d.segments.sortBy { it.start }
    }

    private fun worker(d: DownloadItem, s: Segment, ch: FileChannel) {
        var attempts = 0
        try {
            while (!d.stop.get() && !s.done && d.fatal == null) {
                try {
                    val progressed = fetch(d, s, ch)
                    if (s.done || (s.end < 0 && progressed == null)) return
                    if (progressed == true) { attempts = 0; continue }
                    if (d.stop.get()) return
                    throw IOException("connection closed early")
                } catch (e: FatalError) {
                    d.fatal = e; return
                } catch (e: TooManyConnections) {
                    synchronized(d.lock) {
                        val others = d.segments.count { it.active && it !== s }
                        if (others > 0) {
                            d.connections = maxOf(1, minOf(d.connections, others))
                            s.state = "Waiting (server allows fewer connections)"
                            return
                        }
                    }
                    attempts++
                    s.state = "Retry $attempts: server busy"
                    sleepUnlessStopped(d, minOf(1000L shl attempts, 30000L))
                } catch (e: Exception) {
                    if (d.stop.get()) return
                    attempts++
                    s.state = "Retry $attempts: ${e.message?.take(50)}"
                    if (attempts > 10) {
                        d.retryable = true
                        d.fatal = IOException("Failed after ${attempts - 1} retries: ${e.message}")
                        return
                    }
                    sleepUnlessStopped(d, minOf(1000L shl attempts, 30000L))
                }
            }
        } finally {
            synchronized(d.lock) {
                s.active = false
                s.state = when {
                    s.done -> "Complete"
                    d.fatal != null -> "Failed"
                    else -> "Paused"
                }
            }
        }
    }

    private fun sleepUnlessStopped(d: DownloadItem, ms: Long) {
        var left = ms
        while (left > 0 && !d.stop.get()) { Thread.sleep(minOf(left, 250)); left -= 250 }
    }

    /** Downloads one range. Returns true if bytes arrived, null when an unknown-size stream ends. */
    private fun fetch(d: DownloadItem, s: Segment, ch: FileChannel): Boolean? {
        var range: String? = null
        var ifRange: String? = null
        if (d.resumable) {
            range = "bytes=${s.pos}-" + (if (s.end >= 0) s.end.toString() else "")
            ifRange = if (d.etag.isNotEmpty() && !d.etag.startsWith("W/")) d.etag
                      else d.lastModified.ifEmpty { null }
        } else if (s.pos != 0L) {
            synchronized(d.lock) { s.pos = 0; s.saved = 0 }
        }
        s.state = "Connecting..."
        val call = Net.client.newCall(request(d, range, ifRange))
        d.calls.add(call)
        try {
            call.execute().use { r ->
                s.state = "Receiving data..."
                when {
                    r.code in listOf(400, 401, 403, 404, 405, 410, 451) ->
                        throw FatalError("Server answered HTTP ${r.code} (the link may have expired)")
                    r.code == 429 || r.code == 503 -> throw TooManyConnections()
                    r.code >= 400 -> throw IOException("HTTP ${r.code}")
                }
                if (d.resumable && r.code != 206) {
                    throw FatalError("The file changed on the server (or resume is no longer allowed). " +
                        "Use Restart to download the current version.")
                }
                if (d.resumable) {
                    val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(r.header("Content-Range") ?: "")
                        ?: throw IOException("no valid Content-Range")
                    if (m.groupValues[1].toLong() != s.pos) throw IOException("server sent the wrong range")
                    val total = m.groupValues[3]
                    if (total != "*" && d.size > 0 && total.toLong() != d.size) {
                        throw FatalError("The file size on the server changed. Use Restart.")
                    }
                    val et = r.header("ETag") ?: ""
                    if (d.etag.isNotEmpty() && et.isNotEmpty() && !d.etag.startsWith("W/") && et != d.etag) {
                        throw FatalError("The file changed on the server. Use Restart.")
                    }
                }
                val body = r.body ?: throw IOException("empty response")
                val input = body.byteStream()
                val buf = ByteArray(64 * 1024)
                var gotAny = false
                var lastSync = System.currentTimeMillis()
                try {
                    while (true) {
                        if (d.stop.get()) return gotAny
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        val writeAt = synchronized(d.lock) { s.pos }
                        val endNow = synchronized(d.lock) { s.end }
                        val len = if (endNow >= 0) minOf(n.toLong(), endNow - writeAt + 1).toInt() else n
                        if (len > 0) {
                            val bb = ByteBuffer.wrap(buf, 0, len)
                            var at = writeAt
                            try {
                                while (bb.hasRemaining()) at += ch.write(bb, at)
                            } catch (e: IOException) {
                                throw FatalError("Could not write to storage (${e.message}). Free some space and resume.")
                            }
                            synchronized(d.lock) { s.pos = writeAt + len }
                        }
                        gotAny = true
                        if (s.done) return true
                        if (System.currentTimeMillis() - lastSync >= SYNC_MS) {
                            sync(d, s, ch); lastSync = System.currentTimeMillis()
                        }
                        Manager.limiterFor(d).consume(len)
                        globalLimiter.consume(len)
                    }
                } finally {
                    try { sync(d, s, ch) } catch (_: Exception) {}
                }
                if (s.end < 0) {
                    synchronized(d.lock) { s.end = s.pos - 1; d.size = s.pos }
                    return null
                }
                return gotAny
            }
        } finally {
            d.calls.remove(call)
        }
    }

    private fun sync(d: DownloadItem, s: Segment, ch: FileChannel) {
        val p = synchronized(d.lock) { s.pos }
        ch.force(false)
        synchronized(d.lock) { if (p > s.saved) s.saved = p }
    }

    private fun finish(d: DownloadItem, ch: FileChannel) {
        if (d.size > 0) {
            var expect = 0L
            synchronized(d.lock) {
                for (s in d.segments.sortedBy { it.start }) {
                    if (s.start != expect || !s.done || s.saved <= s.end) {
                        s.pos = s.saved
                        throw IOException("Check failed near byte $expect; resume to fetch the missing part")
                    }
                    expect = s.end + 1
                }
            }
            if (expect != d.size) throw IOException("Check failed at the end of the file; resume to finish")
            if (ch.size() > d.size) ch.truncate(d.size)
        }
        ch.force(true)
        ctx.contentResolver.update(Uri.parse(d.uri), ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
        d.finished = System.currentTimeMillis()
        d.status = COMPLETE
    }

    /** Throw away progress and start from zero. */
    fun restart(d: DownloadItem) {
        pause(d)
        d.thread?.join(5000)
        d.uri?.let { try { ctx.contentResolver.delete(Uri.parse(it), null, null) } catch (_: Exception) {} }
        d.uri = null
        synchronized(d.lock) { d.segments.clear() }
        d.size = -1
        d.status = STOPPED
    }
}
