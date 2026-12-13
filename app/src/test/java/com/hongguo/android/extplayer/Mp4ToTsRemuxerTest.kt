package com.hongguo.android.extplayer

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.TsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal object TestMp4Fixture {
    // Minimal spec-valid H.264 Baseline 320x240 NALUs
    private val H264_SPS = byteArrayOf(
        0x67, 0x42, 0xC0.toByte(), 0x1E, 0xF4.toByte(), 0x0A, 0x0F, 0xC8.toByte(),
    )
    private val H264_PPS = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
    private val H264_IDR = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x08, 0x04)
    private val H264_P = byteArrayOf(0x41, 0x9A.toByte(), 0x25)

    // Minimal spec-valid HEVC Main 320x240 NALUs
    private val HEVC_VPS = byteArrayOf(
        0x40, 0x01, 0x0C, 0x00, 0x1F, 0xFF.toByte(), 0xE8.toByte(), 0x2C,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x0B, 0xA5.toByte(), 0x81.toByte(), 0x40,
    )
    private val HEVC_SPS = byteArrayOf(
        0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x5D, 0xA0.toByte(),
        0x0A, 0x08, 0x0F, 0x17, 0x2E, 0xFC.toByte(), 0x20, 0x80.toByte(),
    )
    private val HEVC_PPS = byteArrayOf(0x44, 0x01, 0xC0.toByte(), 0x43, 0x02)
    private val HEVC_IDR = byteArrayOf(0x26, 0x01, 0xAF.toByte(), 0x10, 0x20)
    private val HEVC_TRAIL = byteArrayOf(0x02, 0x01, 0xD0.toByte(), 0x10, 0x20)

    // Valid silent AAC-LC stereo 44100 Hz frame
    private val AAC_FRAME = byteArrayOf(0x21, 0x00, 0x49, 0x90.toByte(), 0x02, 0x19, 0x00, 0x23, 0x80.toByte())

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(8 + payload.size)
        out.putInt(8 + payload.size)
        out.put(type.toByteArray(StandardCharsets.ISO_8859_1))
        out.put(payload)
        return out.array()
    }

    private fun fullBox(type: String, version: Int, flags: Int, body: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(4 + body.size)
        out.putInt((version shl 24) or (flags and 0xFFFFFF))
        out.put(body)
        return box(type, out.array())
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    private fun lengthPrefixedSample(nalu: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(4 + nalu.size)
        out.putInt(nalu.size)
        out.put(nalu)
        return out.array()
    }

    private fun buildAvcC(): ByteArray = box(
        "avcC",
        ByteArrayOutputStream().apply {
            write(1)
            write(H264_SPS[1].toInt())
            write(H264_SPS[2].toInt())
            write(H264_SPS[3].toInt())
            write(0xFF) // 4-byte NALU lengths
            write(0xE1) // 1 SPS
            write((H264_SPS.size ushr 8) and 0xFF)
            write(H264_SPS.size and 0xFF)
            write(H264_SPS)
            write(1) // 1 PPS
            write((H264_PPS.size ushr 8) and 0xFF)
            write(H264_PPS.size and 0xFF)
            write(H264_PPS)
        }.toByteArray(),
    )

    private fun buildHvcC(): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write(1) // configurationVersion
        bos.write(ByteArray(20))
        bos.write(0xFF) // 4-byte NALU lengths
        bos.write(3) // 3 arrays (VPS, SPS, PPS)
        fun writeArray(type: Int, nalu: ByteArray) {
            bos.write(0x80 or (type and 0x3F))
            bos.write(0); bos.write(1)
            bos.write((nalu.size ushr 8) and 0xFF)
            bos.write(nalu.size and 0xFF)
            bos.write(nalu)
        }
        writeArray(32, HEVC_VPS)
        writeArray(33, HEVC_SPS)
        writeArray(34, HEVC_PPS)
        return box("hvcC", bos.toByteArray())
    }

    private fun buildEsds(): ByteArray {
        // ES_Descriptor -> DecoderConfig -> DecoderSpecificInfo (AOT=2 LC, 44100=idx 4, ch=2 => 0x12 0x10)
        val body = byteArrayOf(
            0x03, 0x19, 0x00, 0x01, 0x00,
            0x04, 0x11, 0x40, 0x15, 0x00, 0x00, 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00,
            0x05, 0x02, 0x12, 0x10,
            0x06, 0x01, 0x02,
        )
        return fullBox("esds", 0, 0, body)
    }

    fun buildSyntheticMp4(hevc: Boolean = false, durationMs: Long = 1_500L): ByteArray {
        val ftyp = box("ftyp", concat("isom".toByteArray(), ByteBuffer.allocate(4).putInt(512).array(), "isom".toByteArray()))
        val vSamples = if (hevc) {
            listOf(
                lengthPrefixedSample(HEVC_IDR),
                lengthPrefixedSample(HEVC_TRAIL),
                lengthPrefixedSample(HEVC_IDR),
                lengthPrefixedSample(HEVC_TRAIL),
            )
        } else {
            listOf(
                lengthPrefixedSample(H264_IDR),
                lengthPrefixedSample(H264_P),
                lengthPrefixedSample(H264_IDR),
                lengthPrefixedSample(H264_P),
            )
        }
        val aSamples = List(4) { AAC_FRAME.copyOf() }

        val mdatPayload = concat(
            *(vSamples + aSamples).toTypedArray(),
        )
        val mdatBox = box("mdat", mdatPayload)
        val mdatPayloadStart = ftyp.size + 8L

        val vOffsets = LongArray(vSamples.size)
        var cursor = mdatPayloadStart
        for (i in vSamples.indices) {
            vOffsets[i] = cursor
            cursor += vSamples[i].size
        }
        val aOffsets = LongArray(aSamples.size)
        for (i in aSamples.indices) {
            aOffsets[i] = cursor
            cursor += aSamples[i].size
        }

        val mvhd = fullBox(
            "mvhd",
            0,
            0,
            ByteBuffer.allocate(96).apply {
                putInt(0); putInt(0)
                putInt(1000) // timescale = 1000
                putInt(durationMs.toInt())
                putInt(0x00010000); putShort(0x0100)
                position(position() + 10 + 36 + 24)
                putInt(3) // next_track_id
            }.array(),
        )

        val videoTrak = buildVideoTrak(hevc, durationMs, vSamples.map { it.size }, vOffsets)
        val audioTrak = buildAudioTrak(durationMs, aSamples.map { it.size }, aOffsets)
        val moov = box("moov", concat(mvhd, videoTrak, audioTrak))

        return concat(ftyp, mdatBox, moov)
    }

    private fun buildVideoTrak(
        hevc: Boolean,
        durationMs: Long,
        sizes: List<Int>,
        offsets: LongArray,
    ): ByteArray {
        val tkhd = fullBox(
            "tkhd",
            0,
            1,
            ByteBuffer.allocate(80).apply {
                putInt(0); putInt(0); putInt(1); putInt(0)
                putInt(durationMs.toInt())
                position(position() + 48)
                putInt(320 shl 16); putInt(240 shl 16)
            }.array(),
        )
        val mdhd = fullBox(
            "mdhd",
            0,
            0,
            ByteBuffer.allocate(20).apply {
                putInt(0); putInt(0)
                putInt(30_000) // timescale
                putInt((durationMs * 30).toInt())
                putShort(0x55C4.toShort()); putShort(0)
            }.array(),
        )
        val hdlr = fullBox(
            "hdlr",
            0,
            0,
            concat(ByteArray(4), "vide".toByteArray(), ByteArray(13)),
        )
        val configBox = if (hevc) buildHvcC() else buildAvcC()
        val entryType = if (hevc) "hvc1" else "avc1"
        val sampleEntryHeader = ByteBuffer.allocate(78).apply {
            position(6)
            putShort(1) // data_reference_index
            position(24)
            putShort(320); putShort(240)
            putInt(0x00480000); putInt(0x00480000)
            position(position() + 4)
            putShort(1)
            position(position() + 32)
            putShort(24); putShort(-1)
        }.array()
        val sampleEntry = box(entryType, concat(sampleEntryHeader, configBox))
        val stsd = fullBox("stsd", 0, 0, concat(ByteBuffer.allocate(4).putInt(1).array(), sampleEntry))

        val delta = ((durationMs * 30) / sizes.size).toInt().coerceAtLeast(1000)
        val stts = fullBox(
            "stts",
            0,
            0,
            ByteBuffer.allocate(12).putInt(1).putInt(sizes.size).putInt(delta).array(),
        )
        // CTTS v1 with positive + negative offsets to verify reorder lag shift
        val ctts = fullBox(
            "ctts",
            1,
            0,
            ByteBuffer.allocate(4 + sizes.size * 8).apply {
                putInt(sizes.size)
                putInt(1); putInt(500)
                putInt(1); putInt(-500)
                putInt(1); putInt(0)
                putInt(1); putInt(500)
            }.array(),
        )
        val stss = fullBox(
            "stss",
            0,
            0,
            ByteBuffer.allocate(12).putInt(2).putInt(1).putInt(3).array(),
        )
        val stsc = fullBox(
            "stsc",
            0,
            0,
            ByteBuffer.allocate(16).putInt(1).putInt(1).putInt(1).putInt(1).array(),
        )
        val stsz = fullBox(
            "stsz",
            0,
            0,
            ByteBuffer.allocate(8 + sizes.size * 4).apply {
                putInt(0)
                putInt(sizes.size)
                sizes.forEach { putInt(it) }
            }.array(),
        )
        val stco = fullBox(
            "stco",
            0,
            0,
            ByteBuffer.allocate(4 + offsets.size * 4).apply {
                putInt(offsets.size)
                offsets.forEach { putInt(it.toInt()) }
            }.array(),
        )
        val stbl = box("stbl", concat(stsd, stts, ctts, stss, stsc, stsz, stco))
        val minf = box("minf", stbl)
        val mdia = box("mdia", concat(mdhd, hdlr, minf))
        return box("trak", concat(tkhd, mdia))
    }

    private fun buildAudioTrak(
        durationMs: Long,
        sizes: List<Int>,
        offsets: LongArray,
    ): ByteArray {
        val tkhd = fullBox(
            "tkhd",
            0,
            1,
            ByteBuffer.allocate(80).apply {
                putInt(0); putInt(0); putInt(2); putInt(0)
                putInt(durationMs.toInt())
            }.array(),
        )
        val mdhd = fullBox(
            "mdhd",
            0,
            0,
            ByteBuffer.allocate(20).apply {
                putInt(0); putInt(0)
                putInt(44_100)
                putInt(((durationMs * 44_100) / 1000).toInt())
                putShort(0x55C4.toShort()); putShort(0)
            }.array(),
        )
        val hdlr = fullBox(
            "hdlr",
            0,
            0,
            concat(ByteArray(4), "soun".toByteArray(), ByteArray(13)),
        )
        val entryHeader = ByteBuffer.allocate(28).apply {
            position(6)
            putShort(1) // data_ref_idx
            position(16)
            putShort(2) // channels
            putShort(16) // sample size
            position(24)
            putInt(44_100 shl 16)
        }.array()
        val mp4a = box("mp4a", concat(entryHeader, buildEsds()))
        val stsd = fullBox("stsd", 0, 0, concat(ByteBuffer.allocate(4).putInt(1).array(), mp4a))
        val stts = fullBox(
            "stts",
            0,
            0,
            ByteBuffer.allocate(12).putInt(1).putInt(sizes.size).putInt(1024).array(),
        )
        val stsc = fullBox(
            "stsc",
            0,
            0,
            ByteBuffer.allocate(16).putInt(1).putInt(1).putInt(sizes.size).putInt(1).array(),
        )
        val stsz = fullBox(
            "stsz",
            0,
            0,
            ByteBuffer.allocate(8 + sizes.size * 4).apply {
                putInt(0)
                putInt(sizes.size)
                sizes.forEach { putInt(it) }
            }.array(),
        )
        val stco = fullBox(
            "stco",
            0,
            0,
            ByteBuffer.allocate(8).apply {
                putInt(1)
                putInt(offsets[0].toInt())
            }.array(),
        )
        val stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco))
        val minf = box("minf", stbl)
        val mdia = box("mdia", concat(mdhd, hdlr, minf))
        return box("trak", concat(tkhd, mdia))
    }
}

@UnstableApi
class Mp4ToTsRemuxerTest {
    private class ByteSource(private val bytes: ByteArray) : SeekableMediaSource {
        override val length: Long get() = bytes.size.toLong()
        override fun openReader(): MediaChunkReader = object : MediaChunkReader {
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                if (position >= bytes.size) return -1
                val avail = (bytes.size - position.toInt()).coerceAtMost(count)
                System.arraycopy(bytes, position.toInt(), buffer, offset, avail)
                return avail
            }
            override fun close() = Unit
        }
        override fun close() = Unit
    }

    private data class TsInspectionResult(
        val mimes: List<String>,
        val samples: Int,
        val tracks: List<Pair<Int, Int>>,
        val endTracksCalled: Boolean,
        val seekMapCalled: Boolean,
        val steps: Int,
        val seeks: Int,
    )

    private fun inspectWithMedia3TsExtractor(tsBytes: ByteArray): TsInspectionResult {
        val formats = mutableListOf<String>()
        val tracks = mutableListOf<Pair<Int, Int>>()
        var samples = 0
        var endTracksCalled = false
        var seekMapCalled = false
        var stream = ByteArrayInputStream(tsBytes)
        var input = DefaultExtractorInput(stream::read, 0L, tsBytes.size.toLong())
        @Suppress("DEPRECATION")
        val extractor = TsExtractor()
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                tracks.add(id to type)
                return object : TrackOutput {
                    override fun format(format: Format) {
                        format.sampleMimeType?.let { formats.add(it) }
                    }

                    override fun sampleData(
                        input: DataReader,
                        length: Int,
                        allowEndOfInput: Boolean,
                        sampleDataPart: Int,
                    ): Int {
                        val skip = ByteArray(minOf(length, 4096))
                        var rem = length
                        while (rem > 0) {
                            val r = input.read(skip, 0, minOf(skip.size, rem))
                            if (r <= 0) break
                            rem -= r
                        }
                        return length - rem
                    }

                    override fun sampleData(
                        data: ParsableByteArray,
                        length: Int,
                        sampleDataPart: Int,
                    ) {
                        data.skipBytes(length)
                    }

                    override fun sampleMetadata(
                        timeUs: Long,
                        flags: Int,
                        size: Int,
                        offset: Int,
                        cryptoData: TrackOutput.CryptoData?,
                    ) {
                        samples++
                    }
                }
            }

            override fun endTracks() {
                endTracksCalled = true
            }

            override fun seekMap(seekMap: SeekMap) {
                seekMapCalled = true
            }
        })

        val pos = PositionHolder()
        var steps = 0
        var seeks = 0
        while (steps++ < 10_000) {
            when (extractor.read(input, pos)) {
                Extractor.RESULT_CONTINUE -> continue
                Extractor.RESULT_SEEK -> {
                    seeks++
                    val seekPos = pos.position.coerceIn(0L, tsBytes.size.toLong()).toInt()
                    stream = ByteArrayInputStream(tsBytes, seekPos, tsBytes.size - seekPos)
                    input = DefaultExtractorInput(stream::read, seekPos.toLong(), tsBytes.size.toLong())
                }
                else -> break
            }
        }
        extractor.release()
        return TsInspectionResult(
            mimes = formats,
            samples = samples,
            tracks = tracks,
            endTracksCalled = endTracksCalled,
            seekMapCalled = seekMapCalled,
            steps = steps,
            seeks = seeks,
        )
    }

    @Test
    fun remuxesH264AndAacMp4ToValidMedia3MpegTs() {
        val mp4 = TestMp4Fixture.buildSyntheticMp4(hevc = false, durationMs = 2_400L)
        val source = ByteSource(mp4)
        val parsed = Mp4IndexParser.parse(source)

        assertEquals(2_400L, parsed.movieDurationMs)
        assertNotNull(parsed.videoTrack)
        assertNotNull(parsed.audioTrack)
        assertEquals(Mp4IndexParser.VideoCodec.H264, parsed.videoTrack!!.codec)
        assertEquals(4, parsed.videoTrack!!.offsets.size)
        assertTrue(parsed.videoTrack!!.ptsTicks[1] >= parsed.videoTrack!!.dtsTicks[1])
        assertEquals(4, parsed.audioTrack!!.offsets.size)

        val out = ByteArrayOutputStream()
        Mp4ToTsRemuxer.remux(source, parsed, out)
        val ts = out.toByteArray()

        assertTrue(ts.isNotEmpty())
        assertEquals(0, ts.size % 188)
        for (i in ts.indices step 188) {
            assertEquals(0x47, ts[i].toInt() and 0xFF)
        }

        val info = inspectWithMedia3TsExtractor(ts)
        assertTrue("Expected video/avc in $info", info.mimes.contains("video/avc"))
        assertTrue("Expected audio/mp4a-latm in $info", info.mimes.contains("audio/mp4a-latm"))
        assertTrue("Expected extracted samples, got $info", info.samples >= 4)
    }

    @Test
    fun remuxesHevcAndAacMp4ToValidMedia3MpegTs() {
        val mp4 = TestMp4Fixture.buildSyntheticMp4(hevc = true, durationMs = 1_800L)
        val source = ByteSource(mp4)
        val parsed = Mp4IndexParser.parse(source)

        assertEquals(1_800L, parsed.movieDurationMs)
        assertEquals(Mp4IndexParser.VideoCodec.HEVC, parsed.videoTrack!!.codec)
        assertEquals(3, parsed.videoTrack!!.parameterSets.size)

        val out = ByteArrayOutputStream()
        Mp4ToTsRemuxer.remux(source, parsed, out)
        val ts = out.toByteArray()

        assertEquals(0, ts.size % 188)
        val info = inspectWithMedia3TsExtractor(ts)
        assertTrue("Expected video/hevc in $info", info.mimes.contains("video/hevc"))
        assertTrue("Expected audio/mp4a-latm in $info", info.mimes.contains("audio/mp4a-latm"))
        assertTrue("Expected extracted samples, got $info", info.samples >= 4)
    }
}
