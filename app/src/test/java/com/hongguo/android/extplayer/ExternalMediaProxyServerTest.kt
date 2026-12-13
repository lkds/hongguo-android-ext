package com.hongguo.android.extplayer

import com.hongguo.android.Episode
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
                    DanmakuFetchResult(
                        xml = HongguoDanmakuXml.formatDanmakuXml(
                            listOf(
                                Danmaku("101", 1250L, "stale-dup", 1),
                                Danmaku("101", 1250L, "太精彩了 <script> & \"测试\"", 5),
                                Danmaku("102", 4500L, "二刷\u0007打卡", 2),
                            ),
                            timestampSec = 1_700_000_000L,
                        ),
                        count = 2,
                        succeeded = true,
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
            assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i><chatserver>chat.bilibili.com</chatserver>"))
            assertTrue(xml.contains("p=\"1.25000,1,25,16777215,1700000000,0,00000000,101,10\""))
            assertTrue(xml.contains("&lt;script&gt; &amp; &quot;测试&quot;"))
            assertFalse(xml.contains("stale-dup"))
            assertTrue(xml.contains("二刷打卡"))
            assertFalse(xml.contains("\u0007"))
            assertEquals(1, server.diagnostics.danmakuRequests)
            assertEquals(2, server.diagnostics.danmakuCount)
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

    @Test
    fun servesVirtualHlsPlaylistWithLazyRemuxedSegmentsAndMergedDanmaku() {
        val mp4Ep1 = TestMp4Fixture.buildSyntheticMp4(hevc = false, durationMs = 2_000L)
        val mp4Ep2 = TestMp4Fixture.buildSyntheticMp4(hevc = false, durationMs = 3_000L)
        val src1 = ByteSource(mp4Ep1)
        val src2 = ByteSource(mp4Ep2)
        val lazyOpenCount = AtomicInteger(0)
        val resolvedDurations = mutableListOf<Pair<Int, Long>>()
        val startedIndices = mutableListOf<Int>()
        val server = LoopbackMediaServer(idleTimeoutMs = 60_000L)
        try {
            val hosted = server.hostPlaylist(
                episodes = listOf(
                    PlaylistEpisodeEntry(Episode("ep1", 1, "第一集", durationMs = 2_000L), 2_000L, initialSource = src1),
                    PlaylistEpisodeEntry(Episode("ep2", 2, "第二集", durationMs = 3_000L), 3_000L, initialSource = null),
                ),
                episodeOpener = { idx, _ ->
                    lazyOpenCount.incrementAndGet()
                    assertEquals(1, idx)
                    src2
                },
                onEpisodeDurationResolved = { idx, dur ->
                    synchronized(resolvedDurations) { resolvedDurations.add(idx to dur) }
                },
                onEpisodeStarted = { idx, _ ->
                    synchronized(startedIndices) { startedIndices.add(idx) }
                },
                danmakuProvider = {
                    val xml = HongguoDanmakuXml.formatDanmakuXml(
                        listOf(
                            Danmaku("1", 500L, "第一集弹幕", 1),
                            Danmaku("2", 2_500L, "第二集弹幕", 2),
                        ),
                        timestampSec = 1_700_000_000L,
                        dedupeRows = false,
                    )
                    DanmakuFetchResult(xml, count = 2, succeeded = true)
                },
                qualityLabel = "1080p",
            )
            assertTrue(hosted.isPlaylist)
            assertTrue(hosted.videoUrl.endsWith("/playlist.m3u8"))

            val m3u8Conn = (URL(hosted.videoUrl).openConnection() as HttpURLConnection)
            assertEquals(200, m3u8Conn.responseCode)
            assertTrue(m3u8Conn.contentType.contains("mpegurl"))
            val m3u8 = m3u8Conn.inputStream.readBytes().toString(Charsets.UTF_8)
            m3u8Conn.disconnect()
            assertTrue(m3u8.contains("#EXTM3U"))
            assertTrue(m3u8.contains("#EXT-X-DISCONTINUITY"))
            assertTrue(m3u8.contains("/hls/${hosted.token}/ep/0.ts"))
            assertTrue(m3u8.contains("/hls/${hosted.token}/ep/1.ts"))
            assertTrue(m3u8.contains("#EXT-X-ENDLIST"))

            val ep0Url = "http://127.0.0.1:${server.port}/hls/${hosted.token}/ep/0.ts"
            val ep0Conn = (URL(ep0Url).openConnection() as HttpURLConnection)
            assertEquals(200, ep0Conn.responseCode)
            assertTrue(ep0Conn.contentType.startsWith("video/mp2t"))
            val ep0Ts = ep0Conn.inputStream.readBytes()
            ep0Conn.disconnect()
            assertTrue(ep0Ts.isNotEmpty())
            assertEquals(0, ep0Ts.size % 188)
            assertEquals(0x47, ep0Ts[0].toInt() and 0xFF)

            val ep1Url = "http://127.0.0.1:${server.port}/hls/${hosted.token}/ep/1.ts"
            val ep1Conn = (URL(ep1Url).openConnection() as HttpURLConnection)
            assertEquals(200, ep1Conn.responseCode)
            val ep1Ts = ep1Conn.inputStream.readBytes()
            ep1Conn.disconnect()
            assertTrue(ep1Ts.isNotEmpty())
            assertEquals(0, ep1Ts.size % 188)
            assertTrue(lazyOpenCount.get() >= 1)
            assertTrue(resolvedDurations.contains(0 to 2_000L))
            assertTrue(resolvedDurations.contains(1 to 3_000L))
            assertTrue(startedIndices.containsAll(listOf(0, 1)))

            val dmConn = (URL(hosted.danmakuUrl).openConnection() as HttpURLConnection)
            assertEquals(200, dmConn.responseCode)
            val dmXml = dmConn.inputStream.readBytes().toString(Charsets.UTF_8)
            dmConn.disconnect()
            assertTrue(dmXml.contains("第一集弹幕"))
            assertTrue(dmXml.contains("第二集弹幕"))
            assertTrue(dmXml.contains("p=\"2.50000,"))
            assertEquals("1080p", server.diagnostics.qualityLabel)
            assertEquals(1, server.diagnostics.danmakuRequests)
        } finally {
            server.stop()
            assertTrue(src1.closed.get())
            assertTrue(src2.closed.get())
        }
    }
}
