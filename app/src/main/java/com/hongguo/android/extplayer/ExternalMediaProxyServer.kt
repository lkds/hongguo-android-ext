// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.Context
import android.net.Uri
import android.util.Log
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
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

internal data class HostedMedia(
    val token: String,
    val videoUrl: String,
    val danmakuUrl: String?,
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
    private class ActiveEntry(
        val token: String,
        val source: SeekableMediaSource,
        val sessionTag: Any?,
        val danmakuProvider: (() -> String)?,
    ) {
        val danmakuLock = Any()
        @Volatile var cachedDanmaku: ByteArray? = null
    }

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ThreadPoolExecutor? = null
    private var watchdog: ScheduledExecutorService? = null
    private var watchdogTask: ScheduledFuture<*>? = null
    private val running = AtomicBoolean(false)
    @Volatile private var active: ActiveEntry? = null
    @Volatile private var lastActivityNanos: Long = System.nanoTime()

    val isRunning: Boolean get() = running.get() && active != null
    val port: Int get() = synchronized(lock) { serverSocket?.localPort ?: -1 }

    fun isHostingSession(sessionTag: Any?): Boolean =
        sessionTag != null && active?.sessionTag === sessionTag

    fun host(
        source: SeekableMediaSource,
        danmakuProvider: (() -> String)? = null,
        sessionTag: Any? = null,
    ): HostedMedia {
        val token = UUID.randomUUID().toString().replace("-", "")
        val newEntry = ActiveEntry(token, source, sessionTag, danmakuProvider)
        val oldEntry: ActiveEntry?
        val boundPort: Int
        synchronized(lock) {
            ensureStartedLocked()
            oldEntry = active
            active = newEntry
            lastActivityNanos = System.nanoTime()
            boundPort = serverSocket?.localPort ?: throw IOException("Proxy server failed to bind")
        }
        if (oldEntry != null && oldEntry.source !== source &&
            (sessionTag == null || oldEntry.sessionTag !== sessionTag)) {
            runCatching { oldEntry.source.close() }
        }
        val videoUrl = "http://127.0.0.1:$boundPort/media/$token/episode.mp4"
        val danmakuUrl = if (danmakuProvider != null) "http://127.0.0.1:$boundPort/danmaku/$token.xml" else null
        return HostedMedia(token, videoUrl, danmakuUrl)
    }

    fun stop() {
        val entryToClose: ActiveEntry?
        val socketToClose: ServerSocket?
        val poolToShutdown: ThreadPoolExecutor?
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
            watchdogTask?.cancel(true)
            watchdogTask = null
            watchdogToShutdown = watchdog
            watchdog = null
        }
        runCatching { socketToClose?.close() }
        runCatching { entryToClose?.source?.close() }
        runCatching { poolToShutdown?.shutdownNow() }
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
        val reaper = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hongguo-ext-watchdog").apply { isDaemon = true }
        }
        serverSocket = ss
        pool = workers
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
                path == "/media/${entry.token}/episode.mp4" || path == "/media/${entry.token}" -> {
                    serveMedia(entry, request.rangeHeader, headOnly, output)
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
        entry: ActiveEntry,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val total = entry.source.length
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

            entry.source.openReader().use { reader ->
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

    private fun serveDanmaku(entry: ActiveEntry, headOnly: Boolean, output: OutputStream) {
        val provider = entry.danmakuProvider
        if (provider == null) {
            writeStatus(output, 404, "Not Found")
            return
        }
        val bytes = entry.cachedDanmaku ?: synchronized(entry.danmakuLock) {
            entry.cachedDanmaku ?: runCatching { provider().toByteArray(Charsets.UTF_8) }
                .getOrElse { HongguoDanmakuXml.emptyXml().toByteArray(Charsets.UTF_8) }
                .also { entry.cachedDanmaku = it }
        }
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

    fun isHostingSession(session: ProgressiveMedia.Session?): Boolean =
        server.isHostingSession(session)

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
        danmakuProvider: (() -> String)? = null,
    ): HostedMedia {
        appContext = context.applicationContext
        val source = createSource(context, video)
        return server.host(source, danmakuProvider = danmakuProvider, sessionTag = video.session)
    }

    fun stop() = server.stop()
}
