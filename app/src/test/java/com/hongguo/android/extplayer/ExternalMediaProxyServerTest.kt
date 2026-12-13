package com.hongguo.android.extplayer

import com.hongguo.android.danmaku.Danmaku
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ExternalMediaProxyServerTest {
    private class ByteSource(
        private val bytes: ByteArray,
        private val maxChunk: Int = Int.MAX_VALUE,
    ) : SeekableMediaSource {
        val closed = AtomicBoolean(false)
        override val length: Long get() = bytes.size.toLong()

        override fun openReader(): MediaChunkReader = object : MediaChunkReader {
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                if (position >= bytes.size) return -1
                val available = (bytes.size - position.toInt()).coerceAtMost(count).coerceAtMost(maxChunk)
                System.arraycopy(bytes, position.toInt(), buffer, offset, available)
                return available
            }

            override fun close() = Unit
        }

        override fun close() {
            closed.set(true)
        }
    }

    @Test
    fun parseByteRangeHandlesStandardAndEdgeCases() {
        assertEquals(ParsedRange.None, LoopbackMediaServer.parseByteRange(null, 1000L))
        assertEquals(ParsedRange.None, LoopbackMediaServer.parseByteRange("items=0-10", 1000L))
        assertEquals(ParsedRange.None, LoopbackMediaServer.parseByteRange("bytes=0-10, 20-30", 1000L))

        assertEquals(ParsedRange.Bounded(10L, 29L), LoopbackMediaServer.parseByteRange("bytes=10-29", 1000L))
        assertEquals(ParsedRange.Bounded(50L, 999L), LoopbackMediaServer.parseByteRange("bytes=50-", 1000L))
        assertEquals(ParsedRange.Bounded(984L, 999L), LoopbackMediaServer.parseByteRange("bytes=-16", 1000L))
        assertEquals(ParsedRange.Bounded(0L, 999L), LoopbackMediaServer.parseByteRange("bytes=-5000", 1000L))
        assertEquals(ParsedRange.Bounded(900L, 999L), LoopbackMediaServer.parseByteRange("bytes=900-99999", 1000L))

        assertEquals(ParsedRange.Invalid, LoopbackMediaServer.parseByteRange("bytes=1000-", 1000L))
        assertEquals(ParsedRange.Invalid, LoopbackMediaServer.parseByteRange("bytes=100-50", 1000L))
        assertEquals(ParsedRange.Invalid, LoopbackMediaServer.parseByteRange("bytes=-0", 1000L))
        assertEquals(ParsedRange.Invalid, LoopbackMediaServer.parseByteRange("bytes=abc-def", 1000L))
        assertEquals(ParsedRange.Invalid, LoopbackMediaServer.parseByteRange("bytes=0", 1000L))
    }

    @Test
    fun servesFullRangeHeadErrorsAndDanmakuOverLoopbackHttp() {
        val payload = ByteArray(128 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val source = ByteSource(payload, maxChunk = 4096)
        val server = LoopbackMediaServer(idleTimeoutMs = 60_000L)
        try {
            val hosted = server.host(
                source = source,
                danmakuProvider = {
                    HongguoDanmakuXml.formatDanmakuXml(
                        listOf(
                            Danmaku("101", 1250L, "stale-dup", 1),
                            Danmaku("101", 1250L, "太精彩了 <script> & \"测试\"", 5),
                            Danmaku("102", 4500L, "二刷\u0007打卡", 2),
                        ),
                        timestampSec = 1_700_000_000L,
                    )
                },
            )
            assertTrue(server.isRunning)

            // 1. Full GET 200
            val fullConn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
            }
            assertEquals(200, fullConn.responseCode)
            assertEquals("video/mp4", fullConn.contentType)
            assertEquals("bytes", fullConn.getHeaderField("Accept-Ranges"))
            assertEquals(payload.size.toLong(), fullConn.contentLengthLong)
            assertArrayEquals(payload, fullConn.inputStream.readBytes())
            fullConn.disconnect()

            // 2. HEAD 200
            val headConn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
            }
            assertEquals(200, headConn.responseCode)
            assertEquals(payload.size.toLong(), headConn.contentLengthLong)
            assertEquals(0, headConn.inputStream.readBytes().size)
            headConn.disconnect()

            // 3. Bounded Range 206
            val rangeConn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=100-4195")
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 100-4195/${payload.size}", rangeConn.getHeaderField("Content-Range"))
            assertArrayEquals(payload.copyOfRange(100, 4196), rangeConn.inputStream.readBytes())
            rangeConn.disconnect()

            // 4. Suffix Range 206
            val suffixConn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=-64")
            }
            assertEquals(206, suffixConn.responseCode)
            assertEquals("bytes ${payload.size - 64}-${payload.size - 1}/${payload.size}", suffixConn.getHeaderField("Content-Range"))
            assertArrayEquals(payload.copyOfRange(payload.size - 64, payload.size), suffixConn.inputStream.readBytes())
            suffixConn.disconnect()

            // 5. Out-of-bounds Range 416
            val invalidRangeConn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=9999999-")
            }
            assertEquals(416, invalidRangeConn.responseCode)
            assertEquals("bytes */${payload.size}", invalidRangeConn.getHeaderField("Content-Range"))
            invalidRangeConn.disconnect()

            // 6. Bad token 404
            val badUrl = hosted.videoUrl.replace(hosted.token, "0000000000000000")
            val notFoundConn = (URL(badUrl).openConnection() as HttpURLConnection)
            assertEquals(404, notFoundConn.responseCode)
            notFoundConn.disconnect()

            // 7. Danmaku XML
            val danmakuUrl = hosted.danmakuUrl
            assertNotNull(danmakuUrl)
            val dmConn = (URL(danmakuUrl).openConnection() as HttpURLConnection)
            assertEquals(200, dmConn.responseCode)
            assertTrue(dmConn.contentType.startsWith("application/xml"))
            val xml = dmConn.inputStream.readBytes().toString(Charsets.UTF_8)
            dmConn.disconnect()
            assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>"))
            assertTrue(xml.contains("p=\"1.250,1,25,16777215,1700000000,0,0,101\""))
            assertTrue(xml.contains("&lt;script&gt; &amp; &quot;测试&quot;"))
            assertFalse(xml.contains("stale-dup"))
            assertTrue(xml.contains("二刷打卡"))
            assertFalse(xml.contains("\u0007"))
        } finally {
            server.stop()
            assertTrue(source.closed.get())
        }
    }

    @Test
    fun supportsConcurrentRangeReadsAndLocalFileSource() {
        val tempFile = File.createTempFile("hongguo-ext-test-", ".mp4")
        val payload = ByteArray(256 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        tempFile.writeBytes(payload)
        val server = LoopbackMediaServer(idleTimeoutMs = 60_000L)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val hosted = server.host(LocalFileMediaSource(tempFile))
            val tasks = (0 until 12).map { i ->
                Callable {
                    val start = i * 16_384
                    val end = start + 8_191
                    val conn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=$start-$end")
                    }
                    try {
                        assertEquals(206, conn.responseCode)
                        val read = ByteArrayOutputStream().use { out ->
                            conn.inputStream.copyTo(out)
                            out.toByteArray()
                        }
                        assertArrayEquals(payload.copyOfRange(start, end + 1), read)
                    } finally {
                        conn.disconnect()
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
            server.stop()
            tempFile.delete()
        }
    }

    @Test
    fun sessionReplacementAndIdleShutdownManageSourceLifecycle() {
        val tagA = Any()
        val tagB = Any()
        val srcA1 = ByteSource(ByteArray(32))
        val srcA2 = ByteSource(ByteArray(32))
        val srcB = ByteSource(ByteArray(32))
        val shutdownCount = AtomicInteger(0)
        val shutdownLatch = CountDownLatch(1)
        val server = LoopbackMediaServer(
            idleTimeoutMs = 150L,
            idleCheckPeriodMs = 30L,
            onIdleShutdown = {
                shutdownCount.incrementAndGet()
                shutdownLatch.countDown()
            },
        )
        try {
            server.host(srcA1, sessionTag = tagA)
            assertTrue(server.isHostingSession(tagA))
            assertFalse(server.isHostingSession(tagB))

            // Same session tag does not close the shared ProgressiveMedia.Session prematurely.
            server.host(srcA2, sessionTag = tagA)
            assertFalse(srcA1.closed.get())

            // Switching to a different session tag closes the prior source.
            server.host(srcB, sessionTag = tagB)
            assertTrue(srcA2.closed.get())
            assertTrue(server.isHostingSession(tagB))

            assertTrue(shutdownLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, shutdownCount.get())
            assertFalse(server.isRunning)
            assertTrue(srcB.closed.get())
        } finally {
            server.stop()
        }
    }
}
