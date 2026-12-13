package com.hongguo.android.extplayer

import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
    internal val AAC_FRAME = byteArrayOf(0x21, 0x00, 0x49, 0x90.toByte(), 0x02, 0x19, 0x00, 0x23, 0x80.toByte())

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

    private data class VideoPesInfo(
        val pts90k: Long,
        val dts90k: Long,
        val annexBNaluTypes: List<Int>,
    )

    private data class AudioPesInfo(
        val pts90k: Long,
        val frameLength: Int,
        val aacPayload: ByteArray,
    )

    private data class ParsedTsSummary(
        val pmtPid: Int,
        val pcrPid: Int,
        val streamTypes: Map<Int, Int>,
        val pcrValues: List<Long>,
        val randomAccessCount: Int,
        val videoPesList: List<VideoPesInfo>,
        val audioPesList: List<AudioPesInfo>,
    )

    private fun readTimestamp33(buf: ByteArray, off: Int): Long {
        val b0 = buf[off].toLong() and 0xFFL
        val b1 = buf[off + 1].toLong() and 0xFFL
        val b2 = buf[off + 2].toLong() and 0xFFL
        val b3 = buf[off + 3].toLong() and 0xFFL
        val b4 = buf[off + 4].toLong() and 0xFFL
        return (((b0 ushr 1) and 0x07L) shl 30) or
            (b1 shl 22) or
            (((b2 ushr 1) and 0x7FL) shl 15) or
            (b3 shl 7) or
            ((b4 ushr 1) and 0x7FL)
    }

    private fun splitAnnexBNaluTypes(payload: ByteArray, hevc: Boolean): List<Int> {
        assertTrue("Video Annex-B payload too short: ${payload.size}", payload.size >= 5)
        assertEquals(0x00, payload[0].toInt() and 0xFF)
        assertEquals(0x00, payload[1].toInt() and 0xFF)
        assertEquals(0x00, payload[2].toInt() and 0xFF)
        assertEquals(0x01, payload[3].toInt() and 0xFF)
        val types = mutableListOf<Int>()
        var i = 0
        while (i + 4 < payload.size) {
            if (payload[i] == 0.toByte() &&
                payload[i + 1] == 0.toByte() &&
                payload[i + 2] == 0.toByte() &&
                payload[i + 3] == 1.toByte()
            ) {
                val hdr = payload[i + 4].toInt() and 0xFF
                val naluType = if (hevc) (hdr ushr 1) and 0x3F else hdr and 0x1F
                types.add(naluType)
                i += 4
            } else {
                i++
            }
        }
        return types
    }

    private fun inspectMpegTs(tsBytes: ByteArray, hevc: Boolean): ParsedTsSummary {
        assertTrue("TS output must not be empty", tsBytes.isNotEmpty())
        assertEquals("TS length must be a multiple of 188", 0, tsBytes.size % 188)

        var pmtPid = -1
        var pcrPid = -1
        val streamTypes = linkedMapOf<Int, Int>()
        val ccByPid = mutableMapOf<Int, Int>()
        val pcrValues = mutableListOf<Long>()
        var randomAccessCount = 0

        val activePesByPid = mutableMapOf<Int, ByteArrayOutputStream>()
        val rawPesByPid = mutableMapOf<Int, MutableList<ByteArray>>()

        fun flushActivePes(pid: Int) {
            val buf = activePesByPid.remove(pid) ?: return
            if (buf.size() > 0) {
                rawPesByPid.getOrPut(pid) { mutableListOf() }.add(buf.toByteArray())
            }
        }

        for (offset in tsBytes.indices step 188) {
            assertEquals("Sync byte mismatch at $offset", 0x47, tsBytes[offset].toInt() and 0xFF)
            val b1 = tsBytes[offset + 1].toInt() and 0xFF
            val b2 = tsBytes[offset + 2].toInt() and 0xFF
            val b3 = tsBytes[offset + 3].toInt() and 0xFF

            assertEquals("Transport error indicator must be 0", 0, b1 and 0x80)
            val pusi = (b1 and 0x40) != 0
            val pid = ((b1 and 0x1F) shl 8) or b2
            val hasAf = (b3 and 0x20) != 0
            val hasPayload = (b3 and 0x10) != 0
            val cc = b3 and 0x0F

            if (hasPayload && pid != 0x1FFF) {
                val prevCc = ccByPid[pid]
                if (prevCc != null) {
                    assertEquals(
                        "Continuity counter mismatch on PID 0x${pid.toString(16)}",
                        (prevCc + 1) and 0x0F,
                        cc,
                    )
                }
                ccByPid[pid] = cc
            }

            var pos = offset + 4
            val pktEnd = offset + 188
            if (hasAf) {
                val afLen = tsBytes[pos++].toInt() and 0xFF
                assertTrue("Invalid adaptation_field_length=$afLen at $offset", afLen <= 183 && pos + afLen <= pktEnd)
                if (afLen > 0) {
                    val afFlags = tsBytes[pos].toInt() and 0xFF
                    if ((afFlags and 0x40) != 0) randomAccessCount++
                    if ((afFlags and 0x10) != 0) {
                        assertTrue("Adaptation field too short for PCR: $afLen", afLen >= 7)
                        assertTrue("PCR emitted before PMT set pcrPid", pcrPid >= 0)
                        assertEquals("PCR PID mismatch", pcrPid, pid)
                        val p0 = tsBytes[pos + 1].toLong() and 0xFFL
                        val p1 = tsBytes[pos + 2].toLong() and 0xFFL
                        val p2 = tsBytes[pos + 3].toLong() and 0xFFL
                        val p3 = tsBytes[pos + 4].toLong() and 0xFFL
                        val p4 = tsBytes[pos + 5].toLong() and 0xFFL
                        val pcrBase = (p0 shl 25) or (p1 shl 17) or (p2 shl 9) or (p3 shl 1) or ((p4 ushr 7) and 0x01L)
                        pcrValues.add(pcrBase)
                    }
                }
                pos += afLen
            }

            if (!hasPayload || pos >= pktEnd) continue

            if (pid == 0x0000) {
                assertTrue("PAT packet must have PUSI=1", pusi)
                val pointerField = tsBytes[pos++].toInt() and 0xFF
                assertEquals(0, pointerField)
                val secStart = pos
                assertEquals(0x00, tsBytes[secStart].toInt() and 0xFF)
                val hdrHi = tsBytes[secStart + 1].toInt() and 0xFF
                assertTrue("PAT section_syntax_indicator must be 1", (hdrHi and 0x80) != 0)
                val secLen = ((hdrHi and 0x0F) shl 8) or (tsBytes[secStart + 2].toInt() and 0xFF)
                val totalSecLen = 3 + secLen
                assertTrue("PAT section exceeds TS packet", secStart + totalSecLen <= pktEnd)
                val secBytes = tsBytes.copyOfRange(secStart, secStart + totalSecLen)
                assertEquals("PAT CRC-32/MPEG-2 mismatch", 0, Util.crc32(secBytes, 0, totalSecLen, -1))
                var p = 8
                while (p + 4 <= totalSecLen - 4) {
                    val progNum = ((secBytes[p].toInt() and 0xFF) shl 8) or (secBytes[p + 1].toInt() and 0xFF)
                    val progPid = ((secBytes[p + 2].toInt() and 0x1F) shl 8) or (secBytes[p + 3].toInt() and 0xFF)
                    if (progNum == 1) pmtPid = progPid
                    p += 4
                }
                assertEquals(0x1000, pmtPid)
            } else if (pid == pmtPid && pmtPid >= 0) {
                assertTrue("PMT packet must have PUSI=1", pusi)
                val pointerField = tsBytes[pos++].toInt() and 0xFF
                assertEquals(0, pointerField)
                val secStart = pos
                assertEquals(0x02, tsBytes[secStart].toInt() and 0xFF)
                val hdrHi = tsBytes[secStart + 1].toInt() and 0xFF
                assertTrue("PMT section_syntax_indicator must be 1", (hdrHi and 0x80) != 0)
                val secLen = ((hdrHi and 0x0F) shl 8) or (tsBytes[secStart + 2].toInt() and 0xFF)
                val totalSecLen = 3 + secLen
                assertTrue("PMT section exceeds TS packet", secStart + totalSecLen <= pktEnd)
                val secBytes = tsBytes.copyOfRange(secStart, secStart + totalSecLen)
                assertEquals("PMT CRC-32/MPEG-2 mismatch", 0, Util.crc32(secBytes, 0, totalSecLen, -1))
                pcrPid = ((secBytes[8].toInt() and 0x1F) shl 8) or (secBytes[9].toInt() and 0xFF)
                val progInfoLen = ((secBytes[10].toInt() and 0x0F) shl 8) or (secBytes[11].toInt() and 0xFF)
                var p = 12 + progInfoLen
                while (p + 5 <= totalSecLen - 4) {
                    val streamType = secBytes[p].toInt() and 0xFF
                    val esPid = ((secBytes[p + 1].toInt() and 0x1F) shl 8) or (secBytes[p + 2].toInt() and 0xFF)
                    val esInfoLen = ((secBytes[p + 3].toInt() and 0x0F) shl 8) or (secBytes[p + 4].toInt() and 0xFF)
                    streamTypes[esPid] = streamType
                    p += 5 + esInfoLen
                }
            } else if (pid == 0x0100 || pid == 0x0101) {
                if (pusi) {
                    flushActivePes(pid)
                    activePesByPid[pid] = ByteArrayOutputStream()
                }
                val stream = activePesByPid[pid]
                assertNotNull("Orphaned continuation PES packet on PID 0x${pid.toString(16)}", stream)
                stream!!.write(tsBytes, pos, pktEnd - pos)
            }
        }
        flushActivePes(0x0100)
        flushActivePes(0x0101)

        val videoPesList = mutableListOf<VideoPesInfo>()
        var prevVideoDts = Long.MIN_VALUE
        for (pes in rawPesByPid[0x0100].orEmpty()) {
            assertTrue("Video PES header truncated", pes.size >= 9)
            assertEquals(0x00, pes[0].toInt() and 0xFF)
            assertEquals(0x00, pes[1].toInt() and 0xFF)
            assertEquals(0x01, pes[2].toInt() and 0xFF)
            assertEquals(0xE0, pes[3].toInt() and 0xFF)
            val ptsDtsFlags = (pes[7].toInt() and 0xC0) ushr 6
            val hdrDataLen = pes[8].toInt() and 0xFF
            val elemStart = 9 + hdrDataLen
            assertTrue(elemStart <= pes.size)
            assertTrue("Video PES must carry PTS", (ptsDtsFlags and 0x02) != 0 && hdrDataLen >= 5)
            val pts = readTimestamp33(pes, 9)
            val dts = if ((ptsDtsFlags and 0x01) != 0) {
                assertTrue(hdrDataLen >= 10)
                readTimestamp33(pes, 14)
            } else pts
            assertTrue("Video PTS ($pts) must be >= DTS ($dts)", pts >= dts)
            assertTrue("Video DTS regressed: $dts < $prevVideoDts", dts >= prevVideoDts)
            prevVideoDts = dts
            val elem = pes.copyOfRange(elemStart, pes.size)
            videoPesList.add(VideoPesInfo(pts90k = pts, dts90k = dts, annexBNaluTypes = splitAnnexBNaluTypes(elem, hevc)))
        }

        val audioPesList = mutableListOf<AudioPesInfo>()
        var prevAudioPts = Long.MIN_VALUE
        for (pes in rawPesByPid[0x0101].orEmpty()) {
            assertTrue("Audio PES header truncated", pes.size >= 9)
            assertEquals(0x00, pes[0].toInt() and 0xFF)
            assertEquals(0x00, pes[1].toInt() and 0xFF)
            assertEquals(0x01, pes[2].toInt() and 0xFF)
            assertEquals(0xC0, pes[3].toInt() and 0xFF)
            val pesPacketLen = ((pes[4].toInt() and 0xFF) shl 8) or (pes[5].toInt() and 0xFF)
            val ptsDtsFlags = (pes[7].toInt() and 0xC0) ushr 6
            val hdrDataLen = pes[8].toInt() and 0xFF
            val elemStart = 9 + hdrDataLen
            assertTrue(elemStart <= pes.size)
            assertTrue("Audio PES must carry PTS", (ptsDtsFlags and 0x02) != 0 && hdrDataLen >= 5)
            val pts = readTimestamp33(pes, 9)
            assertTrue("Audio PTS must strictly increase: $pts <= $prevAudioPts", pts > prevAudioPts)
            prevAudioPts = pts

            val elem = pes.copyOfRange(elemStart, pes.size)
            assertEquals("Audio PES packet length mismatch", 8 + elem.size, pesPacketLen)
            assertTrue("Audio ADTS frame missing", elem.size >= 7)
            assertEquals(0xFF, elem[0].toInt() and 0xFF)
            assertEquals(0xF1, elem[1].toInt() and 0xFF)
            val profileMinus1 = (elem[2].toInt() ushr 6) and 0x03
            val freqIdx = (elem[2].toInt() ushr 2) and 0x0F
            val chan = ((elem[2].toInt() and 0x01) shl 2) or ((elem[3].toInt() ushr 6) and 0x03)
            val frameLen = ((elem[3].toInt() and 0x03) shl 11) or
                ((elem[4].toInt() and 0xFF) shl 3) or
                ((elem[5].toInt() ushr 5) and 0x07)
            assertEquals(1, profileMinus1)
            assertEquals(4, freqIdx)
            assertEquals(2, chan)
            assertEquals(elem.size, frameLen)

            val aacPayload = elem.copyOfRange(7, elem.size)
            assertArrayEquals(TestMp4Fixture.AAC_FRAME, aacPayload)
            audioPesList.add(AudioPesInfo(pts90k = pts, frameLength = frameLen, aacPayload = aacPayload))
        }

        return ParsedTsSummary(
            pmtPid = pmtPid,
            pcrPid = pcrPid,
            streamTypes = streamTypes,
            pcrValues = pcrValues,
            randomAccessCount = randomAccessCount,
            videoPesList = videoPesList,
            audioPesList = audioPesList,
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

        val summary = inspectMpegTs(ts, hevc = false)
        assertEquals(0x1000, summary.pmtPid)
        assertEquals(0x0100, summary.pcrPid)
        assertEquals(mapOf(0x0100 to 0x1B, 0x0101 to 0x0F), summary.streamTypes)
        assertTrue("Expected >= 2 PCR values, got ${summary.pcrValues}", summary.pcrValues.size >= 2)
        assertTrue(summary.pcrValues.first() >= 90_000L)
        assertTrue(summary.pcrValues.last() > summary.pcrValues.first())
        assertEquals(2, summary.randomAccessCount)

        assertEquals(4, summary.videoPesList.size)
        assertEquals(listOf(9, 7, 8, 5), summary.videoPesList[0].annexBNaluTypes)
        assertEquals(listOf(9, 1), summary.videoPesList[1].annexBNaluTypes)
        assertEquals(listOf(9, 7, 8, 5), summary.videoPesList[2].annexBNaluTypes)
        assertEquals(listOf(9, 1), summary.videoPesList[3].annexBNaluTypes)

        assertEquals(4, summary.audioPesList.size)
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

        val summary = inspectMpegTs(ts, hevc = true)
        assertEquals(0x1000, summary.pmtPid)
        assertEquals(0x0100, summary.pcrPid)
        assertEquals(mapOf(0x0100 to 0x24, 0x0101 to 0x0F), summary.streamTypes)
        assertTrue("Expected >= 2 PCR values, got ${summary.pcrValues}", summary.pcrValues.size >= 2)
        assertTrue(summary.pcrValues.last() > summary.pcrValues.first())

        assertEquals(4, summary.videoPesList.size)
        assertEquals(listOf(35, 32, 33, 34, 19), summary.videoPesList[0].annexBNaluTypes)
        assertEquals(listOf(35, 1), summary.videoPesList[1].annexBNaluTypes)
        assertEquals(listOf(35, 32, 33, 34, 19), summary.videoPesList[2].annexBNaluTypes)
        assertEquals(listOf(35, 1), summary.videoPesList[3].annexBNaluTypes)

        assertEquals(4, summary.audioPesList.size)
    }
}
