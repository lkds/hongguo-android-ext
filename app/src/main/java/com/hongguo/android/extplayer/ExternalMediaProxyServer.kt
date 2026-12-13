// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.Context
import android.net.Uri
import android.util.Log
import com.hongguo.android.Episode
import com.hongguo.android.PreparedVideo
import com.hongguo.api.service.ProgressiveMedia
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import kotlin.math.ceil

interface MediaChunkReader : Closeable {
    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int
}

interface SeekableMediaSource : Closeable {
    val length: Long

    @Throws(IOException::class)
    fun openReader(): MediaChunkReader
}

internal class ProgressiveSessionMediaSource(
    val session: ProgressiveMedia.Session,
) : SeekableMediaSource {
    override val length: Long get() = session.length()

    override fun openReader(): MediaChunkReader {
        val reader = session.newReader()
        return object : MediaChunkReader {
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int =
                reader.read(position, buffer, offset, count)

            override fun close() = reader.close()
        }
    }

    override fun close() {
        runCatching { session.close() }
    }
}

internal class LocalFileMediaSource(private val file: File) : SeekableMediaSource {
    override val length: Long = file.length()

    override fun openReader(): MediaChunkReader {
        val raf = RandomAccessFile(file, "r")
        return object : MediaChunkReader {
            @Synchronized
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                raf.seek(position)
                return raf.read(buffer, offset, count)
            }

            override fun close() = raf.close()
        }
    }

    override fun close() = Unit
}

internal class ContentUriMediaSource(
    context: Context,
    private val uri: Uri,
) : SeekableMediaSource {
    private val resolver = context.applicationContext.contentResolver

    override val length: Long by lazy {
        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            val len = afd.length
            if (len >= 0L) len else FileInputStream(afd.fileDescriptor).channel.use { it.size() }
        } ?: 0L
    }

    override fun openReader(): MediaChunkReader {
        val afd = resolver.openAssetFileDescriptor(uri, "r")
            ?: throw IOException("Unable to open content URI")
        val stream = FileInputStream(afd.fileDescriptor)
        val channel = stream.channel
        val startOffset = afd.startOffset.coerceAtLeast(0L)
        return object : MediaChunkReader {
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                val bb = ByteBuffer.wrap(buffer, offset, count)
                return channel.read(bb, startOffset + position)
            }

            override fun close() {
                runCatching { channel.close() }
                runCatching { stream.close() }
                runCatching { afd.close() }
            }
        }
    }

    override fun close() = Unit
}

internal data class PlaylistEpisodeEntry(
    val episode: Episode,
    val declaredDurationMs: Long,
    val initialSource: SeekableMediaSource? = null,
)

internal data class HostedMedia(
    val token: String,
    val videoUrl: String,
    val danmakuUrl: String?,
    val isPlaylist: Boolean = false,
)

internal data class ExternalProxyDiagnostics(
    val qualityLabel: String = "",
    val modeLabel: String = "",
    val danmakuCount: Int = -1,
    val danmakuRequests: Int = 0,
    val danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
)

internal sealed interface ParsedRange {
    data object None : ParsedRange
    data object Invalid : ParsedRange
    data class Bounded(val start: Long, val endInclusive: Long) : ParsedRange
}

internal class LoopbackMediaServer(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val idleCheckPeriodMs: Long = DEFAULT_IDLE_CHECK_PERIOD_MS,
    private val onIdleShutdown: (() -> Unit)? = null,
) {
    private class PlaylistSlot(
        val index: Int,
        val entry: PlaylistEpisodeEntry,
    ) {
        val slotLock = Any()
        @Volatile var source: SeekableMediaSource? = entry.initialSource
        @Volatile var parsed: Mp4IndexParser.ParsedMp4? = null
        @Volatile var warmed: Boolean = false
        var activeReaders: Int = 0
    }

    private class ActiveEntry(
        val token: String,
        val singleSource: SeekableMediaSource?,
        val singleSessionTag: Any?,
        val slots: List<PlaylistSlot>?,
        val episodeOpener: ((Int, Episode) -> SeekableMediaSource)?,
        val onEpisodeDurationResolved: ((Int, Long) -> Unit)?,
        val onEpisodeStarted: ((Int, Episode) -> Unit)?,
        val danmakuProvider: (() -> DanmakuFetchResult)?,
        val danmakuFuture: CompletableFuture<DanmakuFetchResult>?,
    ) {
        val danmakuLock = Any()
        @Volatile var cachedDanmaku: DanmakuFetchResult? = null
        @Volatile var currentServingSlot: Int = 0

        fun hostsSession(tag: Any): Boolean {
            if (singleSessionTag === tag) return true
            val curSlots = slots ?: return false
            for (slot in curSlots) {
                val src = slot.source
                if (src is ProgressiveSessionMediaSource && src.session === tag) return true
            }
            return false
        }

        fun closeAllSources(keepTag: Any?, keepSource: SeekableMediaSource?) {
            val s = singleSource
            if (s != null && s !== keepSource &&
                (keepTag == null || singleSessionTag !== keepTag)) {
                runCatching { s.close() }
            }
            slots?.forEach { slot ->
                synchronized(slot.slotLock) {
                    val src = slot.source
                    slot.source = null
                    slot.parsed = null
                    if (src != null && src !== keepSource &&
                        (keepTag == null || (src as? ProgressiveSessionMediaSource)?.session !== keepTag)) {
                        runCatching { src.close() }
                    }
                }
            }
        }
    }

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ThreadPoolExecutor? = null
    private var prefetchPool: ThreadPoolExecutor? = null
    private var watchdog: ScheduledExecutorService? = null
    private var watchdogTask: ScheduledFuture<*>? = null
    private val running = AtomicBoolean(false)
    @Volatile private var active: ActiveEntry? = null
    @Volatile private var lastActivityNanos: Long = System.nanoTime()

    @Volatile var diagnostics: ExternalProxyDiagnostics = ExternalProxyDiagnostics()
        private set
    var onDiagnosticsChanged: ((ExternalProxyDiagnostics) -> Unit)? = null

    val isRunning: Boolean get() = running.get() && active != null
    val port: Int get() = synchronized(lock) { serverSocket?.localPort ?: -1 }

    fun isHostingSession(sessionTag: Any?): Boolean =
        sessionTag != null && active?.hostsSession(sessionTag) == true

    fun updateDiagnostics(
        qualityLabel: String? = null,
        modeLabel: String? = null,
        danmakuCount: Int? = null,
        danmakuMode: String? = null,
    ) {
        val next = synchronized(lock) {
            val cur = diagnostics
            cur.copy(
                qualityLabel = qualityLabel ?: cur.qualityLabel,
                modeLabel = modeLabel ?: cur.modeLabel,
                danmakuCount = danmakuCount ?: cur.danmakuCount,
                danmakuMode = danmakuMode ?: cur.danmakuMode,
            ).also { diagnostics = it }
        }
        onDiagnosticsChanged?.invoke(next)
    }

    fun incrementDanmakuRequests() {
        val next = synchronized(lock) {
            diagnostics.copy(danmakuRequests = diagnostics.danmakuRequests + 1).also { diagnostics = it }
        }
        onDiagnosticsChanged?.invoke(next)
    }

    fun recordExternalDanmakuPrepared(count: Int, mode: String) {
        updateDiagnostics(danmakuCount = count, danmakuMode = mode)
    }

    fun host(
        source: SeekableMediaSource,
        danmakuProvider: (() -> DanmakuFetchResult)? = null,
        danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
        sessionTag: Any? = null,
        qualityLabel: String = "",
        modeLabel: String = "单集 MP4",
        danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
    ): HostedMedia {
        val token = UUID.randomUUID().toString().replace("-", "")
        val newEntry = ActiveEntry(
            token = token,
            singleSource = source,
            singleSessionTag = sessionTag,
            slots = null,
            episodeOpener = null,
            onEpisodeDurationResolved = null,
            onEpisodeStarted = null,
            danmakuProvider = danmakuProvider,
            danmakuFuture = danmakuFuture,
        )
        val oldEntry: ActiveEntry?
        val boundPort: Int
        synchronized(lock) {
            ensureStartedLocked()
            oldEntry = active
            active = newEntry
            lastActivityNanos = System.nanoTime()
            boundPort = serverSocket?.localPort ?: throw IOException("Proxy server failed to bind")
            diagnostics = ExternalProxyDiagnostics(
                qualityLabel = qualityLabel,
                modeLabel = modeLabel,
                danmakuCount = -1,
                danmakuRequests = 0,
                danmakuMode = danmakuMode,
            )
        }
        onDiagnosticsChanged?.invoke(diagnostics)
        oldEntry?.closeAllSources(sessionTag, source)
        val videoUrl = "http://127.0.0.1:$boundPort/media/$token/episode.mp4"
        val danmakuUrl = if (danmakuProvider != null || danmakuFuture != null) {
            "http://127.0.0.1:$boundPort/danmaku/$token.xml"
        } else null
        return HostedMedia(token, videoUrl, danmakuUrl, isPlaylist = false)
    }

    fun hostPlaylist(
        episodes: List<PlaylistEpisodeEntry>,
        episodeOpener: (Int, Episode) -> SeekableMediaSource,
        onEpisodeDurationResolved: ((Int, Long) -> Unit)? = null,
        onEpisodeStarted: ((Int, Episode) -> Unit)? = null,
        danmakuProvider: (() -> DanmakuFetchResult)? = null,
        danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
        qualityLabel: String = "",
        danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
    ): HostedMedia {
        require(episodes.isNotEmpty()) { "Playlist must not be empty" }
        val token = UUID.randomUUID().toString().replace("-", "")
        val slots = episodes.mapIndexed { idx, item -> PlaylistSlot(idx, item) }
        val firstSource = episodes.first().initialSource
        val firstTag = (firstSource as? ProgressiveSessionMediaSource)?.session
        val newEntry = ActiveEntry(
            token = token,
            singleSource = null,
            singleSessionTag = null,
            slots = slots,
            episodeOpener = episodeOpener,
            onEpisodeDurationResolved = onEpisodeDurationResolved,
            onEpisodeStarted = onEpisodeStarted,
            danmakuProvider = danmakuProvider,
            danmakuFuture = danmakuFuture,
        )
        val oldEntry: ActiveEntry?
        val boundPort: Int
        synchronized(lock) {
            ensureStartedLocked()
            oldEntry = active
            active = newEntry
            lastActivityNanos = System.nanoTime()
            boundPort = serverSocket?.localPort ?: throw IOException("Proxy server failed to bind")
            diagnostics = ExternalProxyDiagnostics(
                qualityLabel = qualityLabel,
                modeLabel = "HLS ${episodes.size}集连播",
                danmakuCount = -1,
                danmakuRequests = 0,
                danmakuMode = danmakuMode,
            )
        }
        onDiagnosticsChanged?.invoke(diagnostics)
        oldEntry?.closeAllSources(firstTag, firstSource)
        if (slots.size > 1) {
            schedulePrefetch(newEntry, 1)
        }
        val playlistUrl = "http://127.0.0.1:$boundPort/hls/$token/playlist.m3u8"
        val danmakuUrl = if (danmakuProvider != null || danmakuFuture != null) {
            "http://127.0.0.1:$boundPort/danmaku/$token.xml"
        } else null
        return HostedMedia(token, playlistUrl, danmakuUrl, isPlaylist = true)
    }

    fun stop() {
        val entryToClose: ActiveEntry?
        val socketToClose: ServerSocket?
        val poolToShutdown: ThreadPoolExecutor?
        val prefetchToShutdown: ThreadPoolExecutor?
        val watchdogToShutdown: ScheduledExecutorService?
        synchronized(lock) {
            running.set(false)
            entryToClose = active
            active = null
            socketToClose = serverSocket
            serverSocket = null
            acceptThread = null
            poolToShutdown = pool
            pool = null
            prefetchToShutdown = prefetchPool
            prefetchPool = null
            watchdogTask?.cancel(true)
            watchdogTask = null
            watchdogToShutdown = watchdog
            watchdog = null
        }
        runCatching { socketToClose?.close() }
        runCatching { entryToClose?.closeAllSources(keepTag = null, keepSource = null) }
        runCatching { poolToShutdown?.shutdownNow() }
        runCatching { prefetchToShutdown?.shutdownNow() }
        runCatching { watchdogToShutdown?.shutdownNow() }
    }

    private fun ensureStartedLocked() {
        if (running.get() && serverSocket != null && serverSocket?.isClosed == false) return
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val threadIds = AtomicInteger(1)
        val workerFactory = ThreadFactory { runnable ->
            Thread(runnable, "hongguo-ext-http-${threadIds.getAndIncrement()}").apply { isDaemon = true }
        }
        val workers = ThreadPoolExecutor(
            2,
            24,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            workerFactory,
        ).apply { allowCoreThreadTimeOut(true) }
        val prefetchIds = AtomicInteger(1)
        val prefetchers = ThreadPoolExecutor(
            1,
            2,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(16),
            { runnable -> Thread(runnable, "hongguo-ext-prefetch-${prefetchIds.getAndIncrement()}").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        val reaper = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hongguo-ext-watchdog").apply { isDaemon = true }
        }
        serverSocket = ss
        pool = workers
        prefetchPool = prefetchers
        watchdog = reaper
        running.set(true)
        lastActivityNanos = System.nanoTime()

        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!running.get()) break
                    continue
                }
                val executor = synchronized(lock) { pool }
                if (executor == null || executor.isShutdown) {
                    runCatching { client.close() }
                    break
                }
                try {
                    executor.execute { handleClient(client) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }, "hongguo-ext-accept").apply {
            isDaemon = true
            start()
        }

        if (idleTimeoutMs > 0L) {
            val checkMs = idleCheckPeriodMs.coerceAtLeast(50L)
            watchdogTask = reaper.scheduleAtFixedRate({
                if (!running.get()) return@scheduleAtFixedRate
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastActivityNanos)
                if (elapsedMs >= idleTimeoutMs) {
                    Log.i(TAG, "Idle timeout (${elapsedMs}ms), stopping external media proxy")
                    stop()
                    runCatching { onIdleShutdown?.invoke() }
                }
            }, checkMs, checkMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun touchActivity() {
        lastActivityNanos = System.nanoTime()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            runCatching { client.soTimeout = 30_000 }
            runCatching { client.tcpNoDelay = true }
            val input = BufferedInputStream(client.getInputStream(), 8192)
            val output = BufferedOutputStream(client.getOutputStream(), 65536)
            val request = readHttpRequest(input) ?: return
            touchActivity()
            val entry = active
            if (entry == null) {
                writeStatus(output, 404, "Not Found")
                return
            }

            if (request.method != "GET" && request.method != "HEAD") {
                writeStatus(output, 405, "Method Not Allowed", extra = "Allow: GET, HEAD\r\n")
                return
            }

            val path = request.path.substringBefore('?')
            val headOnly = request.method == "HEAD"

            when {
                entry.singleSource != null &&
                    (path == "/media/${entry.token}/episode.mp4" || path == "/media/${entry.token}") -> {
                    serveMedia(entry.singleSource, request.rangeHeader, headOnly, output)
                }
                entry.slots != null && path == "/hls/${entry.token}/playlist.m3u8" -> {
                    servePlaylistM3u8(entry, headOnly, output)
                }
                entry.slots != null && path.startsWith("/hls/${entry.token}/ep/") -> {
                    val matcher = HLS_SEG_PATH.matcher(path)
                    if (matcher.matches() && matcher.group(1) == entry.token) {
                        val epIdx = matcher.group(2)?.toIntOrNull() ?: -1
                        servePlaylistSegment(entry, epIdx, headOnly, output)
                    } else {
                        writeStatus(output, 404, "Not Found")
                    }
                }
                path == "/danmaku/${entry.token}.xml" -> {
                    serveDanmaku(entry, headOnly, output)
                }
                else -> {
                    writeStatus(output, 404, "Not Found")
                }
            }
        }
    }

    private fun serveMedia(
        source: SeekableMediaSource,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val total = source.length
        if (total < 0L) {
            writeStatus(output, 500, "Internal Server Error")
            return
        }
        if (total == 0L) {
            if (rangeHeader != null && rangeHeader.trim().lowercase().startsWith("bytes=")) {
                writeStatus(output, 416, "Range Not Satisfiable", extra = "Content-Range: bytes */0\r\n")
                return
            }
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: video/mp4\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: 0\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()
            return
        }

        val parsed = parseByteRange(rangeHeader, total)
        val (statusCode, statusText, start, end) = when (parsed) {
            ParsedRange.Invalid -> {
                writeStatus(
                    output,
                    416,
                    "Range Not Satisfiable",
                    extra = "Content-Range: bytes */$total\r\n",
                )
                return
            }
            ParsedRange.None -> Quad(200, "OK", 0L, total - 1L)
            is ParsedRange.Bounded -> Quad(206, "Partial Content", parsed.start, parsed.endInclusive)
        }

        val contentLength = end - start + 1L
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (statusCode == 206) {
                append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
            }
            append("Content-Length: ").append(contentLength).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()
            if (headOnly) return

            source.openReader().use { reader ->
                val buffer = ByteArray(64 * 1024)
                var pos = start
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val count = reader.read(pos, buffer, 0, toRead)
                    if (count <= 0) break
                    output.write(buffer, 0, count)
                    pos += count
                    remaining -= count
                    touchActivity()
                }
                output.flush()
            }
        } catch (_: IOException) {
            // Normal when external player closes range socket mid-seek.
        }
    }

    private fun servePlaylistM3u8(
        entry: ActiveEntry,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val slots = entry.slots ?: run {
            writeStatus(output, 404, "Not Found")
            return
        }
        val boundPort = port
        if (boundPort <= 0) {
            writeStatus(output, 503, "Service Unavailable")
            return
        }
        val m3u8 = buildPlaylistM3u8(boundPort, entry.token, slots.map { it.entry })
        val bytes = m3u8.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(Charsets.UTF_8))
            if (!headOnly) output.write(bytes)
            output.flush()
            touchActivity()
        } catch (_: IOException) {
        }
    }

    private fun servePlaylistSegment(
        entry: ActiveEntry,
        epIdx: Int,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val slots = entry.slots
        val slot = slots?.getOrNull(epIdx)
        if (slot == null) {
            writeStatus(output, 404, "Not Found")
            return
        }

        val prepared = try {
            ensureSlotPrepared(entry, slot, retainReader = !headOnly)
        } catch (ex: Throwable) {
            Log.w(TAG, "Failed preparing HLS segment $epIdx: ${ex.message}")
            writeStatus(output, 502, "Bad Gateway")
            return
        }

        try {
            if (headOnly) {
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: video/mp2t\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.UTF_8))
                output.flush()
                touchActivity()
                return
            }

            entry.currentServingSlot = epIdx
            runCatching { entry.onEpisodeStarted?.invoke(epIdx, slot.entry.episode) }
            pruneOutOfWindowSlots(entry, centerIndex = epIdx)
            if (epIdx + 1 < slots.size) {
                schedulePrefetch(entry, epIdx + 1)
            }

            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: video/mp2t\r\n")
                append("Transfer-Encoding: chunked\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()

            val chunked = ChunkedHttpOutputStream(output)
            var streamFailed = false
            try {
                Mp4ToTsRemuxer.remux(prepared.first, prepared.second, chunked) {
                    touchActivity()
                }
            } catch (_: IOException) {
                streamFailed = true
            } finally {
                if (!streamFailed) {
                    runCatching { chunked.finish() }
                }
            }
        } catch (_: IOException) {
            // Normal if player disconnects when seeking/exiting.
        } finally {
            if (!headOnly) {
                synchronized(slot.slotLock) {
                    slot.activeReaders = (slot.activeReaders - 1).coerceAtLeast(0)
                }
            }
        }
    }

    private fun ensureSlotPrepared(
        entry: ActiveEntry,
        slot: PlaylistSlot,
        retainReader: Boolean,
    ): Pair<SeekableMediaSource, Mp4IndexParser.ParsedMp4> {
        synchronized(slot.slotLock) {
            if (active !== entry || !running.get()) {
                throw IOException("Session closed")
            }
            var src = slot.source
            if (src == null) {
                val opener = entry.episodeOpener ?: throw IOException("No episode opener configured")
                src = opener(slot.index, slot.entry.episode)
                slot.source = src
            }
            var parsed = slot.parsed
            if (parsed == null) {
                parsed = Mp4IndexParser.parse(src)
                slot.parsed = parsed
                if (parsed.movieDurationMs > 0L) {
                    runCatching { entry.onEpisodeDurationResolved?.invoke(slot.index, parsed.movieDurationMs) }
                }
            }
            if (retainReader) {
                slot.activeReaders++
            }
            return src to parsed
        }
    }

    private fun pruneOutOfWindowSlots(entry: ActiveEntry, centerIndex: Int) {
        val slots = entry.slots ?: return
        for (slot in slots) {
            if (slot.index in (centerIndex - 1)..(centerIndex + 1)) continue
            var toClose: SeekableMediaSource? = null
            synchronized(slot.slotLock) {
                if (slot.activeReaders == 0 && slot.source != null) {
                    toClose = slot.source
                    slot.source = null
                    slot.parsed = null
                }
            }
            if (toClose != null) {
                runCatching { toClose?.close() }
            }
        }
    }

    private fun schedulePrefetch(entry: ActiveEntry, slotIndex: Int) {
        val executor = synchronized(lock) { prefetchPool } ?: return
        if (executor.isShutdown) return
        val slot = entry.slots?.getOrNull(slotIndex) ?: return
        if (slot.warmed && slot.source != null) return
        runCatching {
            executor.execute {
                if (active !== entry || !running.get()) return@execute
                runCatching {
                    val (src, _) = ensureSlotPrepared(entry, slot, retainReader = false)
                    val shouldWarm = synchronized(slot.slotLock) {
                        if (slot.warmed) false else {
                            slot.warmed = true
                            true
                        }
                    }
                    if (shouldWarm && src is ProgressiveSessionMediaSource) {
                        src.openReader().use { reader ->
                            val buf = ByteArray(64 * 1024)
                            var off = 0L
                            val limit = minOf(src.length, 512L * 1024L)
                            while (off < limit && active === entry && running.get()) {
                                val count = reader.read(off, buf, 0, minOf(buf.size.toLong(), limit - off).toInt())
                                if (count <= 0) break
                                off += count
                            }
                        }
                    }
                }
            }
        }
    }

    private fun serveDanmaku(entry: ActiveEntry, headOnly: Boolean, output: OutputStream) {
        incrementDanmakuRequests()

        val provider = entry.danmakuProvider
        val future = entry.danmakuFuture
        if (provider == null && future == null) {
            writeStatus(output, 404, "Not Found")
            return
        }

        val resolved = resolveDanmaku(entry, provider, future)
        val bytes = resolved.xml.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/xml; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(Charsets.UTF_8))
            if (!headOnly) output.write(bytes)
            output.flush()
            touchActivity()
        } catch (_: IOException) {
        }
    }

    private fun resolveDanmaku(
        entry: ActiveEntry,
        provider: (() -> DanmakuFetchResult)?,
        future: CompletableFuture<DanmakuFetchResult>?,
    ): DanmakuFetchResult {
        entry.cachedDanmaku?.takeIf { it.succeeded }?.let { return it }
        synchronized(entry.danmakuLock) {
            entry.cachedDanmaku?.takeIf { it.succeeded }?.let { return it }
            var result: DanmakuFetchResult? = null
            if (future != null) {
                result = runCatching { future.get(4_500L, TimeUnit.MILLISECONDS) }.getOrNull()
            }
            if (result == null || !result.succeeded) {
                if (provider != null) {
                    result = runCatching { provider() }.getOrNull()
                }
            }
            if (result != null && result.succeeded) {
                entry.cachedDanmaku = result
                updateDiagnostics(danmakuCount = result.count)
                return result
            }
            val fallback = result ?: DanmakuFetchResult(HongguoDanmakuXml.emptyXml(), count = 0, succeeded = false)
            updateDiagnostics(danmakuCount = 0)
            return fallback
        }
    }

    private fun writeStatus(output: OutputStream, code: Int, message: String, extra: String = "") {
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(message).append("\r\n")
            append("Content-Length: 0\r\n")
            if (extra.isNotEmpty()) append(extra)
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private class ChunkedHttpOutputStream(private val raw: OutputStream) : OutputStream() {
        private val single = ByteArray(1)
        private var finished = false

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val header = (Integer.toHexString(len) + "\r\n").toByteArray(Charsets.ISO_8859_1)
            raw.write(header)
            raw.write(b, off, len)
            raw.write(CRLF)
        }

        override fun flush() = raw.flush()

        fun finish() {
            if (!finished) {
                finished = true
                raw.write(LAST_CHUNK)
                raw.flush()
            }
        }

        private companion object {
            val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
            val LAST_CHUNK = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        }
    }

    private data class HttpRequest(val method: String, val path: String, val rangeHeader: String?)
    private data class Quad(val status: Int, val text: String, val start: Long, val end: Long)

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val raw = ByteArrayOutputStream(512)
        var state = 0
        while (raw.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            raw.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null
        val text = raw.toString(Charsets.ISO_8859_1.name())
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.trim().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val path = parts[1]
        var range: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                range = line.substring(colon + 1).trim()
            }
        }
        return HttpRequest(method, path, range)
    }

    companion object {
        private const val TAG = "ExtMediaProxy"
        const val DEFAULT_IDLE_TIMEOUT_MS = 20L * 60L * 1000L
        const val DEFAULT_IDLE_CHECK_PERIOD_MS = 60_000L
        private const val DEFAULT_EPISODE_DURATION_MS = 90_000L
        private val HLS_SEG_PATH = Pattern.compile("^/hls/([A-Za-z0-9]+)/ep/([0-9]+)\\.ts$")

        internal fun buildPlaylistM3u8(
            port: Int,
            token: String,
            entries: List<PlaylistEpisodeEntry>,
        ): String {
            var maxSec = 10
            val durSecs = entries.map { entry ->
                val ms = entry.declaredDurationMs.takeIf { it > 0L } ?: DEFAULT_EPISODE_DURATION_MS
                val s = ms / 1000.0
                maxSec = maxOf(maxSec, ceil(s).toInt())
                s
            }
            return buildString {
                append("#EXTM3U\n")
                append("#EXT-X-VERSION:3\n")
                append("#EXT-X-TARGETDURATION:").append(maxSec).append('\n')
                append("#EXT-X-MEDIA-SEQUENCE:0\n")
                append("#EXT-X-PLAYLIST-TYPE:VOD\n")
                entries.forEachIndexed { idx, entry ->
                    if (idx > 0) {
                        append("#EXT-X-DISCONTINUITY\n")
                    }
                    append("#EXTINF:").append(String.format(Locale.US, "%.3f", durSecs[idx]))
                        .append(",第").append(entry.episode.index).append("集\n")
                    append("http://127.0.0.1:").append(port).append("/hls/").append(token)
                        .append("/ep/").append(idx).append(".ts\n")
                }
                append("#EXT-X-ENDLIST\n")
            }
        }

        internal fun parseByteRange(header: String?, totalLength: Long): ParsedRange {
            if (header.isNullOrBlank()) return ParsedRange.None
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return ParsedRange.None
            val spec = trimmed.substring(6).trim()
            // Ignore multi-range requests and return full content per RFC 9110 flexibility.
            if (spec.contains(',')) return ParsedRange.None
            val dash = spec.indexOf('-')
            if (dash < 0) return ParsedRange.Invalid
            val startRaw = spec.substring(0, dash).trim()
            val endRaw = spec.substring(dash + 1).trim()
            if (startRaw.isEmpty()) {
                val suffix = endRaw.toLongOrNull() ?: return ParsedRange.Invalid
                if (suffix <= 0L) return ParsedRange.Invalid
                val start = (totalLength - suffix).coerceAtLeast(0L)
                return ParsedRange.Bounded(start, totalLength - 1L)
            }
            val start = startRaw.toLongOrNull() ?: return ParsedRange.Invalid
            if (start < 0L || start >= totalLength) return ParsedRange.Invalid
            val end = if (endRaw.isEmpty()) {
                totalLength - 1L
            } else {
                val parsedEnd = endRaw.toLongOrNull() ?: return ParsedRange.Invalid
                if (parsedEnd < start) return ParsedRange.Invalid
                minOf(parsedEnd, totalLength - 1L)
            }
            return ParsedRange.Bounded(start, end)
        }
    }
}

internal object ExternalMediaProxyServer {
    @Volatile private var appContext: Context? = null

    private val server = LoopbackMediaServer(
        onIdleShutdown = {
            appContext?.let { ExternalProxyService.stop(it) }
        }
    )

    val isRunning: Boolean get() = server.isRunning
    val diagnostics: ExternalProxyDiagnostics get() = server.diagnostics

    fun isHostingSession(session: ProgressiveMedia.Session?): Boolean =
        server.isHostingSession(session)

    fun recordDanmakuPrepared(count: Int, mode: String) {
        server.recordExternalDanmakuPrepared(count, mode)
    }

    fun createSource(context: Context, video: PreparedVideo): SeekableMediaSource {
        val session = video.session
        return when {
            session != null -> ProgressiveSessionMediaSource(session)
            video.path.startsWith("content://") -> ContentUriMediaSource(context, Uri.parse(video.path))
            else -> LocalFileMediaSource(File(video.path))
        }
    }

    fun host(
        context: Context,
        video: PreparedVideo,
        danmakuProvider: (() -> DanmakuFetchResult)? = null,
        danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
        qualityLabel: String = "",
        danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
        source: SeekableMediaSource? = null,
    ): HostedMedia {
        appContext = context.applicationContext
        val resolvedSource = source ?: createSource(context, video)
        return server.host(
            source = resolvedSource,
            danmakuProvider = danmakuProvider,
            danmakuFuture = danmakuFuture,
            sessionTag = video.session,
            qualityLabel = qualityLabel,
            modeLabel = "单集 MP4",
            danmakuMode = danmakuMode,
        )
    }

    fun hostPlaylist(
        context: Context,
        episodes: List<PlaylistEpisodeEntry>,
        episodeOpener: (Int, Episode) -> SeekableMediaSource,
        onEpisodeDurationResolved: ((Int, Long) -> Unit)? = null,
        onEpisodeStarted: ((Int, Episode) -> Unit)? = null,
        danmakuProvider: (() -> DanmakuFetchResult)? = null,
        danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
        qualityLabel: String = "",
        danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
    ): HostedMedia {
        appContext = context.applicationContext
        return server.hostPlaylist(
            episodes = episodes,
            episodeOpener = episodeOpener,
            onEpisodeDurationResolved = onEpisodeDurationResolved,
            onEpisodeStarted = onEpisodeStarted,
            danmakuProvider = danmakuProvider,
            danmakuFuture = danmakuFuture,
            qualityLabel = qualityLabel,
            danmakuMode = danmakuMode,
        )
    }

    fun stop() = server.stop()
}
