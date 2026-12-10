package dev.vis.ark.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.vis.ark.data.Prefs
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 10/10 IDM-style native multi-thread downloader:
 *  - OkHttp HTTP/2 + modern TLS with 32 max connections per host
 *  - Dynamic Segmentation (Work-Stealing): finished workers split the largest remaining active segment in half
 *  - Slow-Segment Rescue: stalls or severely slow connections are recycled and reconnected automatically
 *  - True Persistent Pause/Resume: per-segment byte offsets are checkpointed to state.meta on disk
 */
object IdmDownloader {
    private val main = Handler(Looper.getMainLooper())
    private const val MIN_SPLIT_BYTES = 512L * 1024L
    private const val MIN_INITIAL_SEG_BYTES = 256L * 1024L

    private val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(32, 2, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private class Segment(
        val id: Int,
        val start: Long,
        @Volatile var current: Long,
        @Volatile var end: Long,
    ) {
        val remaining: Long get() = (end - current + 1L).coerceAtLeast(0L)
        val isDone: Boolean get() = current > end
    }

    private fun workDir(ctx: Context, id: Long) = File(ctx.cacheDir, "idm_$id")
    private fun metaFile(dir: File) = File(dir, "state.meta")

    fun hasState(ctx: Context, id: Long): Boolean = metaFile(workDir(ctx, id)).exists()

    fun pause(d: Downloads.Active) {
        d.cancel = true
        runCatching { d.pool?.shutdownNow() }
        d.pool = null
    }

    fun discard(ctx: Context, d: Downloads.Active) {
        pause(d)
        thread { runCatching { workDir(ctx, d.id).deleteRecursively() } }
    }

    private fun saveMeta(dir: File, finalUrl: String, total: Long, segments: List<Segment>) {
        runCatching {
            val arr = JSONArray()
            synchronized(segments) {
                for (s in segments) {
                    arr.put(JSONObject().put("id", s.id).put("s", s.start).put("c", s.current).put("e", s.end))
                }
            }
            val obj = JSONObject()
                .put("url", finalUrl)
                .put("total", total)
                .put("segs", arr)
            val tmp = File(dir, "state.meta.tmp")
            tmp.writeText(obj.toString())
            tmp.renameTo(metaFile(dir))
        }
    }

    private fun loadMeta(dir: File): Triple<String, Long, MutableList<Segment>>? {
        val f = metaFile(dir)
        if (!f.exists()) return null
        return runCatching {
            val o = JSONObject(f.readText())
            val url = o.getString("url")
            val total = o.getLong("total")
            val arr = o.getJSONArray("segs")
            val list = mutableListOf<Segment>()
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                list += Segment(j.getInt("id"), j.getLong("s"), j.getLong("c"), j.getLong("e"))
            }
            if (total <= 0L || list.isEmpty()) null else Triple(url, total, list)
        }.getOrNull()
    }

    fun start(ctx: Context, d: Downloads.Active) {
        val wantThreads = Prefs.aria2Threads.coerceIn(2, 32)
        main.post {
            d.state = Downloads.State.Running
            d.engine = "IDM"
            d.speed = ""
            d.connections = 0
            d.eta = ""
            d.cancel = false
            if (Downloads.active[d.id] == null) {
                Downloads.active[d.id] = d
                Browser.host?.snack("Downloading ${d.name} (${wantThreads}x IDM)")
            }
            Downloads.persistActiveNow()
        }
        Notifier.ensureChannels(ctx)

        thread(name = "idm-master-${d.id}") {
            val expectedTotal = d.total
            val dir = workDir(ctx, d.id).apply { mkdirs() }
            val outFile = File(dir, d.name)
            try {
                val cookie = if (!d.private) Fire.cookiesForUrl(d.url) else ""
                val ua = Engine.userAgent(false)

                // Check for saved pause/resume checkpoint first
                val resumed = if (outFile.exists()) loadMeta(dir) else null
                var finalUrl: String
                var total: Long
                val segments = mutableListOf<Segment>()
                var nextSegId = 0

                if (resumed != null) {
                    finalUrl = resumed.first
                    total = resumed.second
                    segments.addAll(resumed.third)
                    nextSegId = (segments.maxOfOrNull { it.id } ?: 0) + 1
                } else {
                    // Fresh probe with Range: bytes=0-0 via OkHttp
                    var probedUrl = d.url
                    var probedTotal = expectedTotal
                    var supportsRange = false

                    val probeReq = Request.Builder()
                        .url(d.url)
                        .header("User-Agent", ua)
                        .header("Accept", "*/*")
                        .header("Accept-Encoding", "identity")
                        .header("Range", "bytes=0-0")
                        .apply {
                            if (cookie.isNotBlank()) header("Cookie", cookie)
                            if (!d.referrer.isNullOrBlank() && d.referrer.startsWith("http")) header("Referer", d.referrer)
                        }.build()

                    client.newCall(probeReq).execute().use { resp ->
                        probedUrl = resp.request.url.toString()
                        val ct = resp.header("Content-Type") ?: ""
                        val cr = resp.header("Content-Range")
                        if (resp.code == 206 && cr != null) {
                            val parsed = cr.substringAfter('/', "").toLongOrNull() ?: -1L
                            if (parsed > 0L) probedTotal = parsed
                            val htmlTrap = !d.mime.contains("html", true) && ct.contains("text/html", true)
                            supportsRange = !htmlTrap && probedTotal >= MIN_SPLIT_BYTES
                        }
                    }

                    if (d.cancel) {
                        main.post { if (Downloads.active[d.id] === d) { d.state = Downloads.State.Paused; Downloads.persistActiveNow() } }
                        Notifier.cancel(ctx, d.id)
                        return@thread
                    }

                    if (!supportsRange || probedTotal <= 0L) {
                        runCatching { dir.deleteRecursively() }
                        Downloads.fallbackFromIdm(ctx, d, expectedTotal)
                        return@thread
                    }

                    finalUrl = probedUrl
                    total = probedTotal
                    val nInit = wantThreads.coerceAtMost((total / MIN_INITIAL_SEG_BYTES).toInt().coerceAtLeast(2))
                    val segSize = (total + nInit - 1L) / nInit
                    for (i in 0 until nInit) {
                        val s = i * segSize
                        val e = minOf(total - 1L, s + segSize - 1L)
                        if (s <= e) segments += Segment(nextSegId++, s, s, e)
                    }
                }

                val visualSlots = wantThreads.coerceAtMost(16).coerceAtLeast(2)
                val initialDone = segments.sumOf { (it.current - it.start).coerceAtLeast(0L) }
                val totalWritten = AtomicLong(initialDone)
                val activeConns = AtomicInteger(0)
                val currentBps = AtomicLong(0L)
                val failed = AtomicBoolean(false)
                val segLock = Any()

                // Queue of segments waiting to be picked up by workers
                val readyQueue = ArrayDeque<Segment>()
                synchronized(segLock) {
                    for (s in segments) if (!s.isDone) readyQueue.addLast(s)
                }

                if (readyQueue.isEmpty()) {
                    // Already 100% downloaded before pause/restart
                    finalizeFile(ctx, d, outFile, dir, total, expectedTotal)
                    return@thread
                }

                main.post {
                    d.total = total
                    d.written = initialDone
                    d.segments.clear()
                    repeat(visualSlots) { d.segments.add(0f) }
                }

                val raf = RandomAccessFile(outFile, "rw")
                if (raf.length() != total) raf.setLength(total)
                val channel = raf.channel
                val workerCount = wantThreads.coerceAtMost((total / MIN_INITIAL_SEG_BYTES).toInt().coerceAtLeast(2))
                val pool = Executors.newFixedThreadPool(workerCount)
                d.pool = pool

                val activeCalls = CopyOnWriteArrayList<okhttp3.Call>()
                val doneLatch = CountDownLatch(workerCount)

                // Helper: pop next ready segment or dynamically steal half of the largest active segment!
                fun acquireSegment(): Segment? = synchronized(segLock) {
                    while (readyQueue.isNotEmpty()) {
                        val s = readyQueue.removeFirst()
                        if (!s.isDone) return@synchronized s
                    }
                    // Work-stealing: find the active segment with the largest remaining bytes >= MIN_SPLIT_BYTES
                    val donor = segments
                        .filter { !it.isDone && it.remaining >= MIN_SPLIT_BYTES * 2L }
                        .maxByOrNull { it.remaining }
                        ?: return@synchronized null
                    val mid = donor.current + (donor.remaining / 2L)
                    if (mid <= donor.current || mid > donor.end) return@synchronized null
                    val stolen = Segment(nextSegId++, mid, mid, donor.end)
                    donor.end = mid - 1L
                    segments += stolen
                    stolen
                }

                // UI progress + periodic checkpoint saver
                val reporter = thread(name = "idm-ui-${d.id}", isDaemon = true) {
                    var lastTime = System.currentTimeMillis()
                    var lastBytes = totalWritten.get()
                    var lastMetaSave = lastTime
                    val slotSize = (total + visualSlots - 1L) / visualSlots
                    while (doneLatch.count > 0 && !d.cancel && !failed.get()) {
                        try { Thread.sleep(300) } catch (_: InterruptedException) { break }
                        val now = System.currentTimeMillis()
                        val w = totalWritten.get()
                        val dt = (now - lastTime).coerceAtLeast(1L)
                        val bps = ((w - lastBytes) * 1000L) / dt
                        lastTime = now
                        lastBytes = w
                        currentBps.set(bps.coerceAtLeast(0L))

                        val cn = activeConns.get()
                        val spd = android.text.format.Formatter.formatShortFileSize(ctx, bps.coerceAtLeast(0L)) + "/s"
                        val etaStr = if (total > w && bps > 0) {
                            val sec = (total - w) / bps
                            if (sec >= 60) "${sec / 60}m${sec % 60}s" else "${sec}s"
                        } else ""

                        // Project all dynamic segments onto visualSlots for smooth IDM-style parallel bars
                        val slotDone = LongArray(visualSlots)
                        synchronized(segLock) {
                            for (s in segments) {
                                val doneStart = s.start
                                val doneEnd = (s.current - 1L).coerceAtMost(s.end)
                                if (doneEnd < doneStart) continue
                                val firstSlot = (doneStart / slotSize).toInt().coerceIn(0, visualSlots - 1)
                                val lastSlot = (doneEnd / slotSize).toInt().coerceIn(0, visualSlots - 1)
                                for (k in firstSlot..lastSlot) {
                                    val kStart = k * slotSize
                                    val kEnd = minOf(total - 1L, kStart + slotSize - 1L)
                                    val ovStart = maxOf(doneStart, kStart)
                                    val ovEnd = minOf(doneEnd, kEnd)
                                    if (ovEnd >= ovStart) slotDone[k] += (ovEnd - ovStart + 1L)
                                }
                            }
                        }
                        val snap = FloatArray(visualSlots) { k ->
                            val kStart = k * slotSize
                            val kEnd = minOf(total - 1L, kStart + slotSize - 1L)
                            val kLen = (kEnd - kStart + 1L).coerceAtLeast(1L)
                            (slotDone[k].toFloat() / kLen).coerceIn(0f, 1f)
                        }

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

                        if (now - lastMetaSave >= 1500L) {
                            lastMetaSave = now
                            saveMeta(dir, finalUrl, total, segments)
                        }
                    }
                }

                // Launch all N workers immediately!
                for (wIdx in 0 until workerCount) {
                    pool.execute {
                        try {
                            while (!d.cancel && !failed.get()) {
                                val seg = acquireSegment() ?: break
                                activeConns.incrementAndGet()
                                var attempt = 0
                                try {
                                    while (!d.cancel && !failed.get() && !seg.isDone && attempt < 5) {
                                        attempt++
                                        val reqStart = seg.current
                                        val reqEnd = seg.end
                                        if (reqStart > reqEnd) break

                                        val req = Request.Builder()
                                            .url(finalUrl)
                                            .header("User-Agent", ua)
                                            .header("Accept", "*/*")
                                            .header("Accept-Encoding", "identity")
                                            .header("Range", "bytes=$reqStart-$reqEnd")
                                            .apply {
                                                if (cookie.isNotBlank()) header("Cookie", cookie)
                                                if (!d.referrer.isNullOrBlank() && d.referrer.startsWith("http")) header("Referer", d.referrer)
                                            }.build()

                                        val call = client.newCall(req)
                                        activeCalls += call
                                        try {
                                            call.execute().use { resp ->
                                                if (resp.code != 206) {
                                                    if (attempt < 5) Thread.sleep(400L * attempt)
                                                    return@use
                                                }
                                                val body = resp.body ?: return@use
                                                val inp = body.byteStream()
                                                val buf = ByteArray(64 * 1024)
                                                var checkAt = System.currentTimeMillis()
                                                var checkBytes = 0L

                                                while (!d.cancel && !failed.get()) {
                                                    val cur = seg.current
                                                    val endNow = seg.end // May shrink if another worker stole our tail!
                                                    if (cur > endNow) {
                                                        call.cancel()
                                                        break
                                                    }
                                                    val want = minOf(buf.size.toLong(), endNow - cur + 1L).toInt()
                                                    val n = inp.read(buf, 0, want)
                                                    if (n < 0) break

                                                    // Re-check endNow right before writing so we never overwrite a stolen tail
                                                    val allowed = minOf(n.toLong(), (seg.end - cur + 1L).coerceAtLeast(0L)).toInt()
                                                    if (allowed <= 0) {
                                                        call.cancel()
                                                        break
                                                    }
                                                    val bb = ByteBuffer.wrap(buf, 0, allowed)
                                                    var wOff = 0
                                                    while (bb.hasRemaining()) {
                                                        wOff += channel.write(bb, cur + wOff)
                                                    }
                                                    seg.current = cur + allowed
                                                    totalWritten.addAndGet(allowed.toLong())
                                                    checkBytes += allowed

                                                    // Slow-segment rescue: if this connection drops to < 12% of average per-thread speed for 4s, recycle it!
                                                    val now = System.currentTimeMillis()
                                                    if (now - checkAt >= 4_000L) {
                                                        val segBps = (checkBytes * 1000L) / (now - checkAt).coerceAtLeast(1L)
                                                        val avgPerConn = currentBps.get() / activeConns.get().coerceAtLeast(1)
                                                        if (seg.remaining > MIN_SPLIT_BYTES && avgPerConn > 128 * 1024 && segBps < (avgPerConn / 8)) {
                                                            // Force clean reconnect on a fresh socket
                                                            attempt = (attempt - 1).coerceAtLeast(0)
                                                            call.cancel()
                                                            break
                                                        }
                                                        checkAt = now
                                                        checkBytes = 0L
                                                    }
                                                }
                                            }
                                        } catch (_: Exception) {
                                            if (!d.cancel && !failed.get() && !seg.isDone && attempt < 5) {
                                                runCatching { Thread.sleep(400L * attempt) }
                                            }
                                        } finally {
                                            activeCalls.remove(call)
                                        }
                                    }
                                    if (!seg.isDone && !d.cancel) failed.set(true)
                                } finally {
                                    activeConns.decrementAndGet()
                                }
                            }
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                }

                // Wait for workers (if cancelled, abort all OkHttp calls immediately for instant pause!)
                while (!doneLatch.await(200, TimeUnit.MILLISECONDS)) {
                    if (d.cancel) {
                        activeCalls.forEach { runCatching { it.cancel() } }
                        break
                    }
                }
                if (d.cancel) {
                    activeCalls.forEach { runCatching { it.cancel() } }
                    doneLatch.await(3, TimeUnit.SECONDS)
                }
                pool.shutdownNow()
                d.pool = null
                reporter.interrupt()
                runCatching { channel.force(false) }
                runCatching { channel.close() }
                runCatching { raf.close() }

                if (d.cancel) {
                    // Save checkpoint so Resume continues from the exact byte of every segment!
                    saveMeta(dir, finalUrl, total, segments)
                    main.post {
                        if (Downloads.active[d.id] === d) {
                            d.written = totalWritten.get()
                            d.state = Downloads.State.Paused
                            Downloads.persistActiveNow()
                        }
                    }
                    Notifier.cancel(ctx, d.id)
                    return@thread
                }

                val allDone = synchronized(segLock) { segments.all { it.isDone } }
                if (!failed.get() && allDone) {
                    finalizeFile(ctx, d, outFile, dir, total, expectedTotal)
                } else {
                    runCatching { dir.deleteRecursively() }
                    Downloads.fallbackFromIdm(ctx, d, expectedTotal)
                }
            } catch (_: Exception) {
                d.pool?.shutdownNow()
                d.pool = null
                if (d.cancel) {
                    main.post { if (Downloads.active[d.id] === d) { d.state = Downloads.State.Paused; Downloads.persistActiveNow() } }
                    Notifier.cancel(ctx, d.id)
                } else {
                    runCatching { dir.deleteRecursively() }
                    Downloads.fallbackFromIdm(ctx, d, expectedTotal)
                }
            }
        }
    }

    private fun finalizeFile(ctx: Context, d: Downloads.Active, outFile: File, dir: File, total: Long, expectedTotal: Long) {
        val actualLen = if (outFile.exists()) outFile.length() else 0L
        val looksLikeHtml = !d.mime.contains("html", true) && !d.name.endsWith(".html", true) && !d.name.endsWith(".htm", true) && Downloads.isHtmlFile(outFile)
        if (actualLen == total && !looksLikeHtml) {
            Downloads.completeExternal(ctx, d, outFile, dir)
        } else {
            runCatching { dir.deleteRecursively() }
            Downloads.fallbackFromIdm(ctx, d, expectedTotal)
        }
    }
}
