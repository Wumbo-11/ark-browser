package dev.vis.ark.browser

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.vis.ark.MainActivity
import dev.vis.ark.R
import dev.vis.ark.data.Prefs
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.WebResponse
import org.mozilla.geckoview.WebNotification
import org.mozilla.geckoview.WebNotificationDelegate
import java.io.File
import java.net.URLDecoder
import kotlin.concurrent.thread

object Downloads {
    data class Item(val id: Long, val name: String, val uri: String, val mime: String, val size: Long, val time: Long, val source: String)

    enum class State { Running, Paused, Failed }

    /**
     * A download that hasn't finished. Saved (unless private) so it survives Android closing Ark: it comes back
     * paused, and Resume carries on from the bytes already written.
     */
    class Active(
        val id: Long, val name: String, val url: String, val mime: String, val private: Boolean, val referrer: String?,
        total: Long, written: Long, uri: String?, state: State,
    ) {
        var total by mutableLongStateOf(total)
        var written by mutableLongStateOf(written)
        var uri: String? = uri
        var state by mutableStateOf(state)
        var engine by mutableStateOf("Browser")
        var speed by mutableStateOf("")
        var connections by mutableIntStateOf(0)
        var eta by mutableStateOf("")
        /** Per-segment progress (0f..1f) for IDM-style parallel multi-thread downloads. */
        val segments = mutableStateListOf<Float>()
        @Volatile var cancel = false
        @Volatile var proc: Process? = null
        @Volatile var pool: java.util.concurrent.ExecutorService? = null
        val progress: Float get() = if (total > 0) (written.toFloat() / total).coerceIn(0f, 1f) else -1f
        /** Only an http(s) address can be fetched again; a PDF of a page or a blob can't. */
        val resumable get() = url.startsWith("http") && profile == 0
        /** The browser profile it was started in; only Personal's cookies reach the engine's own fetcher. */
        var profile = dev.vis.ark.data.Prefs.profile
    }

    val items = mutableStateListOf<Item>()
    val active = mutableStateMapOf<Long, Active>()
    private val main = Handler(Looper.getMainLooper())
    private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        val arr = runCatching { JSONArray(Prefs.getString("downloads") ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            items += Item(o.getLong("id"), o.getString("name"), o.getString("uri"), o.optString("mime"), o.optLong("size"), o.optLong("time"), o.optString("source"))
        }
        // Downloads that were still going when Ark was closed come back paused (or, if every byte had already
        // arrived, as finished files).
        val pend = runCatching { JSONArray(Prefs.getString("downloadsActive") ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until pend.length()) {
            val o = pend.getJSONObject(i)
            val d = Active(o.getLong("id"), o.getString("name"), o.getString("url"), o.optString("mime"), false, o.optString("referrer").ifBlank { null },
                o.optLong("total", -1), o.optLong("written"), o.optString("uri").ifBlank { null }, if (o.optString("state") == "Failed") State.Failed else State.Paused)
            if (d.total > 0 && d.written >= d.total && d.uri != null) finish(Browser.app, d, notify = false)
            else active[d.id] = d
        }
    }

    fun all(): List<Item> { load(); return items }
    fun pending(): List<Active> { load(); return active.values.sortedByDescending { it.id } }

    private fun persist() {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("uri", it.uri).put("mime", it.mime).put("size", it.size).put("time", it.time).put("source", it.source)) }
        Prefs.putString("downloads", arr.toString())
    }

    internal fun persistActiveNow() = persistActive()

    private fun persistActive() {
        val arr = JSONArray()
        active.values.filter { !it.private && it.resumable && (it.uri != null || IdmDownloader.hasState(Browser.app, it.id)) }.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("mime", it.mime).put("referrer", it.referrer ?: "")
                .put("total", it.total).put("written", it.written).put("uri", it.uri ?: "").put("state", it.state.name))
        }
        Prefs.putString("downloadsActive", arr.toString())
    }

    private fun header(r: WebResponse, name: String) = r.headers.entries.firstOrNull { it.key.equals(name, true) }?.value

    private fun fileName(r: WebResponse, mime: String): String {
        val cd = header(r, "content-disposition")
        if (cd != null) {
            Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;]+)""").find(cd)?.let { return URLDecoder.decode(it.groupValues[1], "UTF-8").trim('"') }
            Regex("""filename\s*=\s*"?([^";]+)"?""").find(cd)?.let { return it.groupValues[1].trim() }
        }
        var n = if (r.uri.startsWith("http")) URLUtil.guessFileName(r.uri, cd, mime) else "download"
        if (!n.contains('.')) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n += ".$it" }
        return n.replace(Regex("""[\\/:*?"<>|]"""), "_")
    }

    /** Download a URL through Gecko's network stack (keeps cookies), e.g. from a long-press menu. */
    fun fetch(ctx: Context, url: String, referrer: String?, private: Boolean) {
        Browser.host?.snack("Downloading…")
        request(url, referrer, private, 0).accept({ r -> if (r != null) save(ctx, r, private, referrer) }, { e -> Browser.host?.snack("Download failed: ${e?.message}") })
    }

    private fun request(url: String, referrer: String?, private: Boolean, from: Long): org.mozilla.geckoview.GeckoResult<WebResponse> {
        val req = WebRequest.Builder(url).apply {
            if (referrer != null && referrer.startsWith("http")) referrer(referrer)
            if (from > 0) header("Range", "bytes=$from-")
        }.build()
        return GeckoWebExecutor(Engine.runtime).fetch(req, if (private) GeckoWebExecutor.FETCH_FLAGS_PRIVATE else GeckoWebExecutor.FETCH_FLAGS_NONE)
    }

    fun aria2Bin(ctx: Context): File? {
        val f = File(ctx.applicationInfo.nativeLibraryDir, "libaria2next.so")
        return if (f.exists() && f.canExecute()) f else null
    }

    private fun canUseAria2(ctx: Context, url: String): Boolean =
        Prefs.aria2Enabled && (url.startsWith("http://") || url.startsWith("https://")) && aria2Bin(ctx) != null

    fun save(ctx: Context, r: WebResponse, private: Boolean, referrer: String? = null) {
        load()
        val body = r.body ?: run { Browser.host?.snack("Nothing to download"); return }
        val mime = header(r, "content-type")?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val name = fileName(r, mime)
        val total = header(r, "content-length")?.toLongOrNull() ?: -1L
        val d = Active(System.currentTimeMillis(), name, r.uri, mime, private, referrer, total, 0, null, State.Running)
        // Skip multi-thread for tiny files (< 256 KB) where single-stream Gecko is already instant.
        val tiny = total in 1L..(256L * 1024L)
        val isHttp = r.uri.startsWith("http://") || r.uri.startsWith("https://")
        if (!tiny && Prefs.aria2Enabled && isHttp) {
            thread(name = "close-gecko-body") { runCatching { body.close() } }
            IdmDownloader.start(ctx, d)
        } else {
            start(ctx, d, body, append = false)
        }
    }

    internal fun completeExternal(ctx: Context, d: Active, outFile: File, workDir: File) {
        try {
            val dest = target(ctx, d)
            val len = outFile.length()
            ctx.contentResolver.openOutputStream(dest, "wt")!!.use { o ->
                outFile.inputStream().use { it.copyTo(o, 128 * 1024) }
            }
            d.total = len
            d.written = len
            runCatching { workDir.deleteRecursively() }
            main.post { d.segments.clear(); finish(ctx, d, notify = true) }
        } catch (e: Exception) {
            runCatching { workDir.deleteRecursively() }
            main.post {
                if (active[d.id] === d) {
                    d.segments.clear()
                    d.state = State.Failed; persistActive()
                    Browser.host?.snack("Failed to save ${d.name}: ${e.message}")
                }
            }
            Notifier.cancel(ctx, d.id)
        }
    }

    internal fun fallbackFromIdm(ctx: Context, d: Active, expectedTotal: Long) {
        d.written = 0L
        d.total = expectedTotal
        main.post { d.segments.clear() }
        if (canUseAria2(ctx, d.url)) startAria2(ctx, d) else fallbackToGecko(ctx, d)
    }

    /**
     * IDM-style native HTTP Range multi-thread downloader: splits the file into N equal segments and
     * downloads all N connections simultaneously from second 0. Falls back to aria2-next or GeckoView
     * if the server doesn't support HTTP Range requests.
     */
    private fun startMultiThread(ctx: Context, d: Active) {
        val wantThreads = Prefs.aria2Threads.coerceIn(2, 32)
        main.post {
            d.state = State.Running
            d.engine = "IDM"
            d.speed = ""
            d.connections = 0
            d.eta = ""
            d.segments.clear()
            d.cancel = false
            if (active[d.id] == null) {
                active[d.id] = d
                Browser.host?.snack("Downloading ${d.name} (${wantThreads}x multi-thread)")
            }
            persistActive()
        }
        Notifier.ensureChannels(ctx)
        thread(name = "idm-${d.id}") {
            val expectedTotal = d.total
            val workDir = File(ctx.cacheDir, "idm_${d.id}").apply { mkdirs() }
            val outFile = File(workDir, d.name)
            try {
                val cookie = if (!d.private) Fire.cookiesForUrl(d.url) else ""
                val ua = Engine.userAgent(false)

                // 1. Probe with Range: bytes=0-0 to verify 206 Partial Content and get exact total size & final URL.
                var finalUrl = d.url
                var total = expectedTotal
                var supportsRange = false
                run {
                    var conn: java.net.HttpURLConnection? = null
                    try {
                        conn = (java.net.URL(finalUrl).openConnection() as java.net.HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 15_000
                            readTimeout = 15_000
                            setRequestProperty("User-Agent", ua)
                            setRequestProperty("Accept", "*/*")
                            setRequestProperty("Accept-Encoding", "identity")
                            setRequestProperty("Range", "bytes=0-0")
                            if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
                            if (!d.referrer.isNullOrBlank() && d.referrer.startsWith("http")) setRequestProperty("Referer", d.referrer)
                        }
                        val code = conn.responseCode
                        finalUrl = conn.url.toString()
                        val ct = conn.contentType ?: ""
                        val cr = conn.getHeaderField("Content-Range")
                        if (code == 206 && cr != null) {
                            val parsedTotal = cr.substringAfter('/', "").toLongOrNull() ?: -1L
                            if (parsedTotal > 0L) total = parsedTotal
                            val htmlTrap = !d.mime.contains("html", true) && ct.contains("text/html", true)
                            supportsRange = !htmlTrap && total >= 512L * 1024L
                        }
                        runCatching { conn.inputStream?.close() }
                    } finally {
                        conn?.disconnect()
                    }
                }

                if (d.cancel) {
                    runCatching { workDir.deleteRecursively() }
                    main.post { if (active[d.id] === d) { d.state = State.Paused; persistActive() } }
                    Notifier.cancel(ctx, d.id)
                    return@thread
                }

                if (!supportsRange || total <= 0L) {
                    runCatching { workDir.deleteRecursively() }
                    if (canUseAria2(ctx, d.url)) startAria2(ctx, d) else fallbackToGecko(ctx, d)
                    return@thread
                }

                // 2. Partition into N segments (at least 256 KB per segment) and launch all N threads at once!
                val nSeg = wantThreads.coerceAtMost((total / (256L * 1024L)).toInt().coerceAtLeast(2))
                val segSize = (total + nSeg - 1L) / nSeg
                val segProgress = FloatArray(nSeg)
                val totalWritten = java.util.concurrent.atomic.AtomicLong(0L)
                val activeConns = java.util.concurrent.atomic.AtomicInteger(0)
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)

                main.post {
                    d.total = total
                    d.written = 0L
                    d.segments.clear()
                    repeat(nSeg) { d.segments.add(0f) }
                }

                val raf = java.io.RandomAccessFile(outFile, "rw")
                raf.setLength(total)
                val channel = raf.channel
                val pool = java.util.concurrent.Executors.newFixedThreadPool(nSeg)
                d.pool = pool

                // Progress reporter loop on a lightweight daemon thread
                val doneLatch = java.util.concurrent.CountDownLatch(nSeg)
                val reporter = thread(name = "idm-ui-${d.id}", isDaemon = true) {
                    var lastTime = System.currentTimeMillis()
                    var lastBytes = 0L
                    while (doneLatch.count > 0 && !d.cancel && !failed.get()) {
                        try { Thread.sleep(300) } catch (_: InterruptedException) { break }
                        val now = System.currentTimeMillis()
                        val w = totalWritten.get()
                        val dt = (now - lastTime).coerceAtLeast(1L)
                        val bps = ((w - lastBytes) * 1000L) / dt
                        lastTime = now
                        lastBytes = w
                        val cn = activeConns.get()
                        val spd = android.text.format.Formatter.formatShortFileSize(ctx, bps.coerceAtLeast(0L)) + "/s"
                        val etaStr = if (total > w && bps > 0) {
                            val sec = (total - w) / bps
                            if (sec >= 60) "${sec / 60}m${sec % 60}s" else "${sec}s"
                        } else ""
                        val snap = segProgress.copyOf()
                        main.post {
                            d.written = w
                            d.connections = cn
                            d.speed = spd
                            d.eta = etaStr
                            if (d.segments.size == snap.size) {
                                for (k in snap.indices) d.segments[k] = snap[k]
                            }
                        }
                        Notifier.progress(ctx, d.id, d.name, if (total > 0) (w.toFloat() / total).coerceIn(0f, 1f) else -1f)
                    }
                }

                // Launch all N segment workers immediately (true IDM parallel downloading from t=0)
                for (i in 0 until nSeg) {
                    val segStart = i * segSize
                    val segEnd = minOf(total - 1L, segStart + segSize - 1L)
                    if (segStart > segEnd) {
                        segProgress[i] = 1f
                        doneLatch.countDown()
                        continue
                    }
                    val segTotal = segEnd - segStart + 1L
                    pool.execute {
                        var pos = segStart
                        var ok = false
                        var attempt = 0
                        activeConns.incrementAndGet()
                        try {
                            while (attempt < 4 && !d.cancel && !failed.get() && pos <= segEnd) {
                                attempt++
                                var conn: java.net.HttpURLConnection? = null
                                try {
                                    conn = (java.net.URL(finalUrl).openConnection() as java.net.HttpURLConnection).apply {
                                        instanceFollowRedirects = true
                                        connectTimeout = 15_000
                                        readTimeout = 25_000
                                        setRequestProperty("User-Agent", ua)
                                        setRequestProperty("Accept", "*/*")
                                        setRequestProperty("Accept-Encoding", "identity")
                                        setRequestProperty("Range", "bytes=$pos-$segEnd")
                                        if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
                                        if (!d.referrer.isNullOrBlank() && d.referrer.startsWith("http")) setRequestProperty("Referer", d.referrer)
                                    }
                                    val code = conn.responseCode
                                    if (code != 206) {
                                        if (attempt >= 4) break
                                        Thread.sleep(500L * attempt)
                                        continue
                                    }
                                    conn.inputStream.use { inp ->
                                        val buf = ByteArray(64 * 1024)
                                        while (!d.cancel && !failed.get() && pos <= segEnd) {
                                            val want = minOf(buf.size.toLong(), segEnd - pos + 1L).toInt()
                                            val n = inp.read(buf, 0, want)
                                            if (n < 0) break
                                            val bb = java.nio.ByteBuffer.wrap(buf, 0, n)
                                            var writtenNow = 0
                                            while (bb.hasRemaining()) {
                                                writtenNow += channel.write(bb, pos + writtenNow)
                                            }
                                            pos += n
                                            totalWritten.addAndGet(n.toLong())
                                            segProgress[i] = ((pos - segStart).toFloat() / segTotal).coerceIn(0f, 1f)
                                        }
                                    }
                                    if (pos > segEnd) { ok = true; break }
                                } catch (_: Exception) {
                                    if (!d.cancel && !failed.get() && attempt < 4) runCatching { Thread.sleep(500L * attempt) }
                                } finally {
                                    conn?.disconnect()
                                }
                            }
                            if (!ok && !d.cancel) failed.set(true)
                        } finally {
                            activeConns.decrementAndGet()
                            doneLatch.countDown()
                        }
                    }
                }

                doneLatch.await()
                pool.shutdownNow()
                d.pool = null
                reporter.interrupt()
                runCatching { channel.close() }
                runCatching { raf.close() }

                if (d.cancel) {
                    runCatching { workDir.deleteRecursively() }
                    main.post { if (active[d.id] === d) { d.state = State.Paused; d.segments.clear(); persistActive() } }
                    Notifier.cancel(ctx, d.id)
                    return@thread
                }

                val actualLen = if (outFile.exists()) outFile.length() else 0L
                val looksLikeHtml = !d.mime.contains("html", true) && !d.name.endsWith(".html", true) && !d.name.endsWith(".htm", true) && isHtmlFile(outFile)
                if (!failed.get() && actualLen == total && !looksLikeHtml) {
                    val dest = target(ctx, d)
                    ctx.contentResolver.openOutputStream(dest, "wt")!!.use { o ->
                        outFile.inputStream().use { it.copyTo(o, 128 * 1024) }
                    }
                    d.total = actualLen
                    d.written = actualLen
                    runCatching { workDir.deleteRecursively() }
                    main.post { d.segments.clear(); finish(ctx, d, notify = true) }
                    return@thread
                }

                // If parallel range failed mid-way, fall back to aria2-next or GeckoView cleanly.
                runCatching { workDir.deleteRecursively() }
                d.written = 0L
                d.total = expectedTotal
                main.post { d.segments.clear() }
                if (canUseAria2(ctx, d.url)) startAria2(ctx, d) else fallbackToGecko(ctx, d)
            } catch (_: Exception) {
                d.pool?.shutdownNow()
                d.pool = null
                runCatching { workDir.deleteRecursively() }
                if (d.cancel) {
                    main.post { if (active[d.id] === d) { d.state = State.Paused; d.segments.clear(); persistActive() } }
                    Notifier.cancel(ctx, d.id)
                } else {
                    d.written = 0L
                    d.total = expectedTotal
                    main.post { d.segments.clear() }
                    if (canUseAria2(ctx, d.url)) startAria2(ctx, d) else fallbackToGecko(ctx, d)
                }
            }
        }
    }

    internal fun isHtmlFile(f: File): Boolean {
        if (!f.exists() || f.length() == 0L) return false
        return runCatching {
            val head = ByteArray(512)
            val n = f.inputStream().use { it.read(head) }
            if (n <= 0) false
            else {
                val s = String(head, 0, n, Charsets.UTF_8).trimStart().lowercase()
                s.startsWith("<!doctype html") || s.startsWith("<html") || s.startsWith("<?xml") ||
                    s.contains("<title>just a moment") || s.contains("cf-browser-verification")
            }
        }.getOrDefault(false)
    }

    private val aria2SizeRe = Regex("""(\d+(?:\.\d+)?)(TiB|GiB|MiB|KiB|B)/(\d+(?:\.\d+)?)(TiB|GiB|MiB|KiB|B)""")
    private val aria2PctRe = Regex("""\((\d{1,3})%\)""")
    private val aria2CnRe = Regex("""CN:(\d+)""")
    private val aria2DlRe = Regex("""DL:([0-9.]+(?:TiB|GiB|MiB|KiB|B))""")
    private val aria2EtaRe = Regex("""ETA:([0-9a-zA-Z]+)""")

    private fun toBytes(num: Double, unit: String): Long = when (unit) {
        "KiB" -> (num * 1024.0).toLong()
        "MiB" -> (num * 1024.0 * 1024.0).toLong()
        "GiB" -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
        "TiB" -> (num * 1024.0 * 1024.0 * 1024.0 * 1024.0).toLong()
        else -> num.toLong()
    }

    private fun startAria2(ctx: Context, d: Active) {
        val bin = aria2Bin(ctx) ?: return fallbackToGecko(ctx, d)
        val threads = Prefs.aria2Threads.coerceIn(1, 32)
        main.post {
            d.state = State.Running
            d.engine = "aria2"
            d.speed = ""
            d.connections = 0
            d.eta = ""
            d.cancel = false
            if (active[d.id] == null) {
                active[d.id] = d
                Browser.host?.snack("Downloading ${d.name} (${threads}x aria2)")
            }
            persistActive()
        }
        Notifier.ensureChannels(ctx)
        thread(name = "aria2-${d.id}") {
            val expectedTotal = d.total
            val workDir = File(ctx.cacheDir, "aria2_${d.id}").apply { mkdirs() }
            val outFile = File(workDir, d.name)
            try {
                val cookie = if (!d.private) Fire.cookiesForUrl(d.url) else ""
                val cmd = mutableListOf(
                    bin.absolutePath,
                    "--max-connection-per-server=$threads",
                    "--split=$threads",
                    "--min-split-size=1M",
                    "--file-allocation=none",
                    "--continue=true",
                    "--allow-overwrite=true",
                    "--auto-file-renaming=false",
                    "--check-certificate=false",
                    "--max-tries=3",
                    "--retry-wait=1",
                    "--connect-timeout=15",
                    "--timeout=30",
                    "--summary-interval=1",
                    "--console-log-level=notice",
                    "--dir=${workDir.absolutePath}",
                    "--out=${d.name}",
                    "--user-agent=${Engine.userAgent(false)}",
                    "--header=Accept: */*",
                )
                if (cookie.isNotBlank()) {
                    cmd += "--header=Cookie: $cookie"
                }
                if (!d.referrer.isNullOrBlank() && d.referrer.startsWith("http")) {
                    cmd += "--referer=${d.referrer}"
                }
                cmd += d.url

                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                d.proc = proc
                var lastNotify = 0L
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (d.cancel) break
                        val m = aria2SizeRe.find(line)
                        if (m != null) {
                            val w = toBytes(m.groupValues[1].toDoubleOrNull() ?: 0.0, m.groupValues[2])
                            val t = toBytes(m.groupValues[3].toDoubleOrNull() ?: 0.0, m.groupValues[4])
                            if (t > 0) d.total = t
                            if (w > 0) d.written = w
                        } else {
                            val pm = aria2PctRe.find(line)
                            if (pm != null && d.total > 0) {
                                val pct = pm.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: 0
                                d.written = (d.total * pct) / 100L
                            }
                        }
                        aria2CnRe.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { d.connections = it }
                        aria2DlRe.find(line)?.groupValues?.get(1)?.let { d.speed = "$it/s" }
                        aria2EtaRe.find(line)?.groupValues?.get(1)?.let { d.eta = it }
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 450) {
                            lastNotify = now
                            Notifier.progress(ctx, d.id, d.name, d.progress)
                        }
                    }
                }
                val code = proc.waitFor()
                d.proc = null

                if (d.cancel) {
                    main.post { if (active[d.id] === d) { d.state = State.Paused; persistActive() } }
                    Notifier.cancel(ctx, d.id)
                    return@thread
                }
                val actualLen = if (outFile.exists()) outFile.length() else 0L
                val sizeMismatch = expectedTotal > 1024L && actualLen < (expectedTotal * 95L / 100L)
                val looksLikeHtml = !d.mime.contains("html", true) && !d.name.endsWith(".html", true) && !d.name.endsWith(".htm", true) && isHtmlFile(outFile)
                if (code == 0 && actualLen > 0L && !sizeMismatch && !looksLikeHtml) {
                    val dest = target(ctx, d)
                    ctx.contentResolver.openOutputStream(dest, "wt")!!.use { o ->
                        outFile.inputStream().use { it.copyTo(o, 128 * 1024) }
                    }
                    d.total = actualLen
                    d.written = actualLen
                    runCatching { workDir.deleteRecursively() }
                    main.post { finish(ctx, d, notify = true) }
                    return@thread
                }
                // Failed, Cloudflare HTML challenge, or truncated size: fall back cleanly to GeckoView's own network stack.
                d.written = 0
                d.total = expectedTotal
                runCatching { workDir.deleteRecursively() }
                fallbackToGecko(ctx, d)
            } catch (_: Exception) {
                d.proc = null
                if (d.cancel) {
                    main.post { if (active[d.id] === d) { d.state = State.Paused; persistActive() } }
                    Notifier.cancel(ctx, d.id)
                } else {
                    runCatching { workDir.deleteRecursively() }
                    fallbackToGecko(ctx, d)
                }
            }
        }
    }

    private fun fallbackToGecko(ctx: Context, d: Active) {
        if (d.cancel || active[d.id] !== d) return
        main.post {
            d.engine = "Browser (fallback)"
            d.connections = 1
            d.speed = ""
            d.eta = ""
        }
        request(d.url, d.referrer, d.private, 0).accept({ r ->
            val body = r?.body
            if (body == null || d.cancel || active[d.id] !== d) {
                runCatching { body?.close() }
                main.post {
                    if (active[d.id] === d && !d.cancel) {
                        d.state = State.Failed; persistActive()
                        Browser.host?.snack("Download failed: ${d.name}")
                    }
                }
                return@accept
            }
            start(ctx, d, body, append = false)
        }, { e ->
            main.post {
                if (active[d.id] === d) {
                    d.state = State.Failed; persistActive()
                    Browser.host?.snack("Download failed: ${e?.message ?: d.name}")
                }
            }
        })
    }

    fun saveStream(ctx: Context, body: java.io.InputStream, name: String, mime: String, total: Long, source: String, private: Boolean) {
        load()
        start(ctx, Active(System.currentTimeMillis(), name, source, mime, private, null, total, 0, null, State.Running), body, append = false)
    }

    /** Creates the (pending) file in Downloads the first time; later runs append to it. */
    private fun target(ctx: Context, d: Active): Uri {
        d.uri?.let { return Uri.parse(it) }
        val resolver = ctx.contentResolver
        val uri = if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, d.name)
                put(MediaStore.Downloads.MIME_TYPE, d.mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw Exception("Storage unavailable")
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!.apply { mkdirs() }
            var f = File(dir, d.name); var i = 1
            while (f.exists()) f = File(dir, d.name.substringBeforeLast('.') + " ($i)." + d.name.substringAfterLast('.', "bin")).also { i++ }
            FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        }
        d.uri = uri.toString()
        return uri
    }

    private fun start(ctx: Context, d: Active, body: java.io.InputStream, append: Boolean) {
        main.post {
            d.state = State.Running
            if (active[d.id] == null) { active[d.id] = d; Browser.host?.snack("Downloading ${d.name}") }
            persistActive()
        }
        Notifier.ensureChannels(ctx)
        thread(name = "download-${d.id}") {
            try {
                val out = target(ctx, d)
                main.post { persistActive() }
                ctx.contentResolver.openOutputStream(out, if (append) "wa" else "wt")!!.use { o ->
                    body.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var last = System.currentTimeMillis()
                        var lastBytes = d.written
                        while (!d.cancel) {
                            val n = input.read(buf); if (n < 0) break
                            o.write(buf, 0, n)
                            val w = d.written + n
                            d.written = w
                            val now = System.currentTimeMillis()
                            if (now - last > 500) {
                                val dt = (now - last).coerceAtLeast(1L)
                                val bps = ((w - lastBytes) * 1000L) / dt
                                last = now
                                lastBytes = w
                                d.speed = android.text.format.Formatter.formatShortFileSize(ctx, bps) + "/s"
                                if (d.total > w && bps > 0) {
                                    val sec = (d.total - w) / bps
                                    d.eta = if (sec >= 60) "${sec / 60}m${sec % 60}s" else "${sec}s"
                                } else d.eta = ""
                                Notifier.progress(ctx, d.id, d.name, d.progress)
                                main.post { persistActive() }
                            }
                        }
                    }
                }
                if (d.cancel) {
                    main.post { if (active[d.id] === d) { d.state = State.Paused; persistActive() } }
                    Notifier.cancel(ctx, d.id)
                    return@thread
                }
                main.post { finish(ctx, d, notify = true) }
            } catch (e: Exception) {
                main.post {
                    if (active[d.id] !== d) return@post
                    if (d.resumable && !d.private && d.uri != null) {
                        d.state = State.Failed; persistActive()
                        Browser.host?.snack("Download stopped: ${d.name}", "Retry") { resume(ctx, d) }
                    } else {
                        discard(ctx, d)
                        Browser.host?.snack("Download failed: ${e.message ?: d.name}")
                    }
                }
                Notifier.cancel(ctx, d.id)
            }
        }
    }

    /** Every byte is in: the file becomes visible in Downloads and joins the list. */
    private fun finish(ctx: Context, d: Active, notify: Boolean) {
        val uri = Uri.parse(d.uri ?: return)
        if (Build.VERSION.SDK_INT >= 29) runCatching { ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
        val item = Item(d.id, d.name, uri.toString(), d.mime, d.written, System.currentTimeMillis(), d.url.take(500))
        active.remove(d.id); persistActive()
        if (!d.private) { items.add(0, item); persist() }
        if (notify) {
            Browser.host?.snack("Downloaded ${d.name}", "Open") { open(ctx, item) }
            Notifier.done(ctx, d.id, item)
        }
    }

    fun pause(d: Active) {
        d.cancel = true
        runCatching { d.proc?.destroy() }
        d.proc = null
        IdmDownloader.pause(d)
    }

    /**
     * Carries on from the bytes already saved, asking the site for the rest (HTTP Range). A site that sends the
     * whole file again starts it over cleanly.
     */
    fun resume(ctx: Context, d: Active) {
        if (!d.resumable || d.state == State.Running) return
        if (IdmDownloader.hasState(ctx, d.id)) {
            IdmDownloader.start(ctx, d)
            return
        }
        if (canUseAria2(ctx, d.url) && File(ctx.cacheDir, "aria2_${d.id}").exists()) {
            startAria2(ctx, d)
            return
        }
        d.state = State.Running
        d.cancel = false
        val from = if (d.uri != null) d.written else 0L
        request(d.url, d.referrer, d.private, from).accept({ r ->
            val body = r?.body ?: run { main.post { d.state = State.Failed; persistActive() }; return@accept }
            // Removed or paused while the site was answering: leave it as it is.
            if (active[d.id] !== d || d.cancel) {
                runCatching { body.close() }
                main.post { if (active[d.id] === d) { d.state = State.Paused; persistActive() } }
                return@accept
            }
            val code = r.statusCode
            if (code == 416 && d.total > 0 && d.written >= d.total) { runCatching { body.close() }; main.post { finish(ctx, d, notify = true) }; return@accept }
            // Anything but the rest of the file (206) or the whole file again (200) is an error page: keep what's saved.
            if (code != 206 && code != 200) {
                runCatching { body.close() }
                main.post { d.state = State.Failed; persistActive(); Browser.host?.snack("Couldn't resume ${d.name} (the site answered $code)") }
                return@accept
            }
            val partial = code == 206 && from > 0
            if (!partial) {
                d.written = 0
                (r.headers.entries.firstOrNull { it.key.equals("content-length", true) }?.value?.toLongOrNull())?.let { d.total = it }
            } else if (d.total <= 0) {
                r.headers.entries.firstOrNull { it.key.equals("content-range", true) }?.value?.substringAfter('/')?.toLongOrNull()?.let { d.total = it }
            }
            start(ctx, d, body, append = partial)
        }, { e -> main.post { d.state = State.Failed; persistActive(); Browser.host?.snack("Couldn't resume: ${e?.message ?: d.name}") } })
    }

    /** Stops a download and deletes what it had saved so far. */
    fun discard(ctx: Context, d: Active) {
        d.cancel = true
        runCatching { d.proc?.destroy() }
        d.proc = null
        IdmDownloader.discard(ctx, d)
        active.remove(d.id); persistActive()
        Notifier.cancel(ctx, d.id)
        thread { runCatching { File(ctx.cacheDir, "aria2_${d.id}").deleteRecursively() } }
        d.uri?.let { u -> thread { runCatching { ctx.contentResolver.delete(Uri.parse(u), null, null) } } }
    }

    fun openIntent(item: Item) = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(item.uri), item.mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun open(ctx: Context, item: Item) {
        runCatching { ctx.startActivity(Intent.createChooser(openIntent(item), item.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Browser.host?.snack("No app can open this file") }
    }

    fun remove(ctx: Context, item: Item, deleteFile: Boolean) {
        items.remove(item); persist()
        if (deleteFile) runCatching { ctx.contentResolver.delete(Uri.parse(item.uri), null, null) }
    }

    fun clear() { items.clear(); persist() }
}

/** Android notifications for downloads and for websites (Web Notifications API). */
object Notifier : WebNotificationDelegate {
    private const val DL = "downloads"
    private const val WEB = "web"
    private val web = HashMap<String, Pair<Int, WebNotification>>()
    private var nextWebId = 50_000
    private lateinit var ctx: Context

    fun ensureChannels(c: Context) {
        ctx = c.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(DL) == null) nm.createNotificationChannel(NotificationChannel(DL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        if (nm.getNotificationChannel(WEB) == null) nm.createNotificationChannel(NotificationChannel(WEB, "Website notifications", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun allowed() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun nm() = ctx.getSystemService(NotificationManager::class.java)

    fun progress(c: Context, id: Long, name: String, p: Float) {
        ensureChannels(c); if (!allowed()) return
        val n = NotificationCompat.Builder(ctx, DL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, (p * 100).toInt().coerceAtLeast(0), p < 0).build()
        nm().notify(id.toInt(), n)
    }

    fun done(c: Context, id: Long, item: Downloads.Item) {
        ensureChannels(c); if (!allowed()) return
        val pi = PendingIntent.getActivity(ctx, id.toInt(), Downloads.openIntent(item), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, DL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(item.name).setContentText("Download complete").setContentIntent(pi).setAutoCancel(true).build()
        nm().notify(id.toInt(), n)
    }

    fun cancel(c: Context, id: Long) { ensureChannels(c); nm().cancel(id.toInt()) }

    override fun onShowNotification(notification: WebNotification) {
        if (!::ctx.isInitialized || !allowed()) return
        ensureChannels(ctx)
        val key = notification.tag.ifBlank { "n${nextWebId}" }
        val id = web[key]?.first ?: nextWebId++
        web[key] = id to notification
        val open = Intent(ctx, MainActivity::class.java).setAction(MainActivity.ACTION_WEB_NOTIFICATION).putExtra("tag", key)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, WEB).setSmallIcon(R.drawable.ic_stat_ark)
            .setContentTitle(notification.title ?: notification.origin)
            .setContentText(notification.text).setSubText(notification.origin?.let { Uri.parse(it).host })
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.text))
            .setSilent(notification.silent).setContentIntent(pi).setAutoCancel(true).build()
        nm().notify(id, n)
    }

    override fun onCloseNotification(notification: WebNotification) {
        val key = notification.tag
        web.remove(key)?.let { nm().cancel(it.first) }
    }

    fun click(tag: String?) {
        val n = web.remove(tag ?: return) ?: return
        runCatching { n.second.click() }
    }
}
