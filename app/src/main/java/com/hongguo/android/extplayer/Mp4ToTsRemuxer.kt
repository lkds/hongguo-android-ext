// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Parses non-fragmented MP4 movie tables (moov) and losslessly remuxes H.264/HEVC + AAC
 * samples from any [SeekableMediaSource] directly into an ISO/IEC 13818-1 MPEG-TS stream.
 *
 * Used by [LoopbackMediaServer] to stitch multiple short-drama episodes into one continuous
 * virtual HLS playlist without re-encoding or loading an entire episode into RAM.
 */
internal object Mp4IndexParser {
    private const val MAX_MOOV_BYTES = 16 * 1024 * 1024
    private const val MAX_SAMPLES_PER_TRACK = 300_000
    private val VISUAL_CODECS = setOf("avc1", "avc3", "hvc1", "hev1")
    private val AUDIO_CODECS = setOf("mp4a")
    private val SAMPLE_RATE_TABLE = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000,
        22050, 16000, 12000, 11025, 8000, 7350,
    )

    enum class VideoCodec { H264, HEVC }
    enum class AudioCodec { AAC }

    data class VideoTrack(
        val timescale: Long,
        val codec: VideoCodec,
        val naluLengthSize: Int,
        val parameterSets: List<ByteArray>,
        val offsets: LongArray,
        val sizes: IntArray,
        val dtsTicks: LongArray,
        val ptsTicks: LongArray,
        val isSync: BooleanArray,
    )

    data class AudioTrack(
        val timescale: Long,
        val codec: AudioCodec,
        val audioObjectType: Int,
        val samplingFrequencyIndex: Int,
        val channelConfig: Int,
        val offsets: LongArray,
        val sizes: IntArray,
        val dtsTicks: LongArray,
    )

    data class ParsedMp4(
        val movieDurationMs: Long,
        val videoTrack: VideoTrack?,
        val audioTrack: AudioTrack?,
    )

    @Throws(IOException::class)
    fun extractDurationMs(source: SeekableMediaSource): Long =
        runCatching { parse(source).movieDurationMs }.getOrDefault(0L)

    @Throws(IOException::class)
    fun parse(source: SeekableMediaSource): ParsedMp4 {
        val moov = readMoovBytes(source)
        if (moov.size < 8) throw IOException("Invalid moov box")
        val moovEnd = moov.size
        val mvhd = findChildBox(moov, 8, moovEnd, "mvhd") ?: throw IOException("Missing mvhd box")
        val mvhdInfo = parseMvhd(moov, mvhd)
        val movieTimescale = mvhdInfo.first.coerceAtLeast(1L)
        val movieDurationMs = scaleToMs(mvhdInfo.second, movieTimescale)

        var videoTrack: VideoTrack? = null
        var audioTrack: AudioTrack? = null

        walkBoxes(moov, 8, moovEnd) { type, _, payloadStart, boxEnd ->
            if (type == "trak") {
                val mdia = findChildBox(moov, payloadStart, boxEnd, "mdia") ?: return@walkBoxes
                val hdlr = findChildBox(moov, mdia.payloadStart, mdia.end, "hdlr") ?: return@walkBoxes
                if (hdlr.end - hdlr.payloadStart < 12) return@walkBoxes
                val handler = ascii(moov, hdlr.payloadStart + 8, 4)
                if (handler == "vide" && videoTrack == null) {
                    videoTrack = parseVideoTrack(moov, payloadStart, boxEnd, mdia, movieTimescale)
                } else if (handler == "soun" && audioTrack == null) {
                    audioTrack = parseAudioTrack(moov, payloadStart, boxEnd, mdia, movieTimescale)
                }
            }
        }

        if (videoTrack == null && audioTrack == null) {
            throw IOException("No supported H.264/HEVC or AAC track in MP4")
        }
        return ParsedMp4(
            movieDurationMs = movieDurationMs,
            videoTrack = videoTrack,
            audioTrack = audioTrack,
        )
    }

    @Throws(IOException::class)
    private fun readMoovBytes(source: SeekableMediaSource): ByteArray {
        if (source is ProgressiveSessionMediaSource) {
            val bytes = source.session.openMovieIndex().readBytes()
            if (bytes.size >= 8 && ascii(bytes, 4, 4) == "moov") {
                return bytes
            }
        }
        val total = source.length
        if (total < 16L) throw IOException("MP4 source too short")
        source.openReader().use { reader ->
            val hdr = ByteArray(16)
            var offset = 0L
            var boxes = 0
            while (offset + 8L <= total && boxes++ < 4096) {
                val headRead = minOf(16L, total - offset).toInt()
                readExact(reader, offset, hdr, headRead)
                var size = u32(hdr, 0)
                var headerSize = 8
                val type = ascii(hdr, 4, 4)
                if (size == 1L) {
                    if (headRead < 16) throw IOException("Truncated extended box header")
                    size = u64(hdr, 8)
                    headerSize = 16
                } else if (size == 0L) {
                    size = total - offset
                }
                if (size < headerSize || offset + size > total) throw IOException("Invalid top-level MP4 box size")
                if (type == "moov") {
                    if (size > MAX_MOOV_BYTES) throw IOException("moov box exceeds limit: $size")
                    val moovBytes = ByteArray(size.toInt())
                    readExact(reader, offset, moovBytes, size.toInt())
                    return moovBytes
                }
                offset += size
            }
        }
        throw IOException("Missing moov box in MP4")
    }

    private fun parseVideoTrack(
        buf: ByteArray,
        trakPayload: Int,
        trakEnd: Int,
        mdia: BoxSpan,
        movieTimescale: Long,
    ): VideoTrack? {
        val mdhd = findChildBox(buf, mdia.payloadStart, mdia.end, "mdhd") ?: return null
        val timescale = parseMdhdTimescale(buf, mdhd).coerceAtLeast(1L)
        val minf = findChildBox(buf, mdia.payloadStart, mdia.end, "minf") ?: return null
        val stbl = findChildBox(buf, minf.payloadStart, minf.end, "stbl") ?: return null
        val stsd = findChildBox(buf, stbl.payloadStart, stbl.end, "stsd") ?: return null
        if (stsd.end - stsd.payloadStart < 8) return null

        var codec: VideoCodec? = null
        var naluLenSize = 4
        var paramSets: List<ByteArray> = emptyList()

        walkBoxes(buf, stsd.payloadStart + 8, stsd.end) { type, _, entryPayload, entryEnd ->
            if (codec == null && type in VISUAL_CODECS && entryEnd - entryPayload >= 78) {
                val childrenStart = entryPayload + 78
                if (type == "avc1" || type == "avc3") {
                    val avcC = findChildBox(buf, childrenStart, entryEnd, "avcC") ?: return@walkBoxes
                    val parsed = parseAvcC(buf, avcC.payloadStart, avcC.end) ?: return@walkBoxes
                    codec = VideoCodec.H264
                    naluLenSize = parsed.first
                    paramSets = parsed.second
                } else {
                    val hvcC = findChildBox(buf, childrenStart, entryEnd, "hvcC") ?: return@walkBoxes
                    val parsed = parseHvcC(buf, hvcC.payloadStart, hvcC.end) ?: return@walkBoxes
                    codec = VideoCodec.HEVC
                    naluLenSize = parsed.first
                    paramSets = parsed.second
                }
            }
        }
        val resolvedCodec = codec ?: return null

        val sizes = parseStsz(buf, findChildBox(buf, stbl.payloadStart, stbl.end, "stsz") ?: return null)
        val sampleCount = sizes.size
        if (sampleCount == 0 || sampleCount > MAX_SAMPLES_PER_TRACK) return null
        val offsets = parseChunkSampleOffsets(buf, stbl, sizes) ?: return null
        val dts = parseStts(buf, findChildBox(buf, stbl.payloadStart, stbl.end, "stts") ?: return null, sampleCount)
        val cttsOffsets = findChildBox(buf, stbl.payloadStart, stbl.end, "ctts")?.let { parseCtts(buf, it, sampleCount) }
        val isSync = parseStss(buf, findChildBox(buf, stbl.payloadStart, stbl.end, "stss"), sampleCount)

        val editShift = parseEditShiftTicks(buf, trakPayload, trakEnd, timescale, movieTimescale)
        var maxReorderLag = 0L
        val pts = LongArray(sampleCount)
        for (i in 0 until sampleCount) {
            val baseDts = dts[i] + editShift
            dts[i] = baseDts
            val ctts = cttsOffsets?.get(i) ?: 0L
            val p = baseDts + ctts
            pts[i] = p
            val lag = baseDts - p
            if (lag > maxReorderLag) maxReorderLag = lag
        }
        if (maxReorderLag > 0L) {
            // Pull DTS earlier by reorder depth so every PES packet satisfies PTS >= DTS
            // while preserving audio/video presentation alignment.
            for (i in 0 until sampleCount) {
                dts[i] -= maxReorderLag
            }
        }

        return VideoTrack(
            timescale = timescale,
            codec = resolvedCodec,
            naluLengthSize = naluLenSize,
            parameterSets = paramSets,
            offsets = offsets,
            sizes = sizes,
            dtsTicks = dts,
            ptsTicks = pts,
            isSync = isSync,
        )
    }

    private fun parseAudioTrack(
        buf: ByteArray,
        trakPayload: Int,
        trakEnd: Int,
        mdia: BoxSpan,
        movieTimescale: Long,
    ): AudioTrack? {
        val mdhd = findChildBox(buf, mdia.payloadStart, mdia.end, "mdhd") ?: return null
        val timescale = parseMdhdTimescale(buf, mdhd).coerceAtLeast(1L)
        val minf = findChildBox(buf, mdia.payloadStart, mdia.end, "minf") ?: return null
        val stbl = findChildBox(buf, minf.payloadStart, minf.end, "stbl") ?: return null
        val stsd = findChildBox(buf, stbl.payloadStart, stbl.end, "stsd") ?: return null
        if (stsd.end - stsd.payloadStart < 8) return null

        var config: Triple<Int, Int, Int>? = null
        walkBoxes(buf, stsd.payloadStart + 8, stsd.end) { type, _, entryPayload, entryEnd ->
            if (config == null && type in AUDIO_CODECS && entryEnd - entryPayload >= 28) {
                val version = u16(buf, entryPayload + 8)
                val extraSkip = when (version) {
                    1 -> 16
                    2 -> 36
                    else -> 0
                }
                val childrenStart = entryPayload + 28 + extraSkip
                if (childrenStart <= entryEnd) {
                    val esds = findChildBox(buf, childrenStart, entryEnd, "esds")
                        ?: findChildBox(buf, childrenStart, entryEnd, "wave")?.let {
                            findChildBox(buf, it.payloadStart, it.end, "esds")
                        }
                    if (esds != null) {
                        config = parseEsdsAudioConfig(buf, esds.payloadStart, esds.end)
                    }
                    if (config == null) {
                        val chanCount = u16(buf, entryPayload + 16).coerceIn(1, 7)
                        val sampleRate = (u32(buf, entryPayload + 24) ushr 16).toInt()
                        val freqIdx = SAMPLE_RATE_TABLE.indexOf(sampleRate).takeIf { it >= 0 } ?: 4
                        config = Triple(2, freqIdx, chanCount)
                    }
                }
            }
        }
        val aac = config ?: return null
        val sizes = parseStsz(buf, findChildBox(buf, stbl.payloadStart, stbl.end, "stsz") ?: return null)
        val sampleCount = sizes.size
        if (sampleCount == 0 || sampleCount > MAX_SAMPLES_PER_TRACK) return null
        val offsets = parseChunkSampleOffsets(buf, stbl, sizes) ?: return null
        val dts = parseStts(buf, findChildBox(buf, stbl.payloadStart, stbl.end, "stts") ?: return null, sampleCount)
        val editShift = parseEditShiftTicks(buf, trakPayload, trakEnd, timescale, movieTimescale)
        if (editShift != 0L) {
            for (i in 0 until sampleCount) dts[i] += editShift
        }

        return AudioTrack(
            timescale = timescale,
            codec = AudioCodec.AAC,
            audioObjectType = aac.first,
            samplingFrequencyIndex = aac.second,
            channelConfig = aac.third,
            offsets = offsets,
            sizes = sizes,
            dtsTicks = dts,
        )
    }

    private fun parseMvhd(buf: ByteArray, mvhd: BoxSpan): Pair<Long, Long> {
        val p = mvhd.payloadStart
        if (mvhd.end - p < 16) return 1L to 0L
        val version = buf[p].toInt() and 0xFF
        return if (version == 1 && mvhd.end - p >= 28) {
            u32(buf, p + 20).coerceAtLeast(1L) to u64(buf, p + 24)
        } else {
            u32(buf, p + 12).coerceAtLeast(1L) to u32(buf, p + 16)
        }
    }

    private fun parseMdhdTimescale(buf: ByteArray, mdhd: BoxSpan): Long {
        val p = mdhd.payloadStart
        if (mdhd.end - p < 16) return 1L
        val version = buf[p].toInt() and 0xFF
        return if (version == 1 && mdhd.end - p >= 24) {
            u32(buf, p + 20)
        } else {
            u32(buf, p + 12)
        }
    }

    private fun parseEditShiftTicks(
        buf: ByteArray,
        trakPayload: Int,
        trakEnd: Int,
        trackTimescale: Long,
        movieTimescale: Long,
    ): Long {
        val edts = findChildBox(buf, trakPayload, trakEnd, "edts") ?: return 0L
        val elst = findChildBox(buf, edts.payloadStart, edts.end, "elst") ?: return 0L
        val p = elst.payloadStart
        if (elst.end - p < 8) return 0L
        val version = buf[p].toInt() and 0xFF
        val entryCount = u32(buf, p + 4).toInt().coerceAtMost(8)
        var pos = p + 8
        var emptyDelayMovieTicks = 0L
        for (i in 0 until entryCount) {
            val segDur: Long
            val mediaTime: Long
            if (version == 1) {
                if (pos + 20 > elst.end) break
                segDur = u64(buf, pos)
                mediaTime = s64(buf, pos + 8)
                pos += 20
            } else {
                if (pos + 12 > elst.end) break
                segDur = u32(buf, pos)
                mediaTime = s32(buf, pos + 4).toLong()
                pos += 12
            }
            if (mediaTime < 0L) {
                emptyDelayMovieTicks += segDur
            } else {
                val delayTrackTicks = if (emptyDelayMovieTicks > 0L && movieTimescale > 0L) {
                    scaleTicks(emptyDelayMovieTicks, movieTimescale, trackTimescale)
                } else 0L
                return delayTrackTicks - mediaTime
            }
        }
        return if (emptyDelayMovieTicks > 0L && movieTimescale > 0L) {
            scaleTicks(emptyDelayMovieTicks, movieTimescale, trackTimescale)
        } else 0L
    }

    private fun parseAvcC(buf: ByteArray, start: Int, end: Int): Pair<Int, List<ByteArray>>? {
        if (end - start < 7) return null
        val naluLenSize = (buf[start + 4].toInt() and 0x03) + 1
        val numSps = buf[start + 5].toInt() and 0x1F
        var pos = start + 6
        val sets = ArrayList<ByteArray>(4)
        for (i in 0 until numSps) {
            if (pos + 2 > end) return null
            val len = u16(buf, pos)
            pos += 2
            if (pos + len > end) return null
            if (len > 0) sets.add(buf.copyOfRange(pos, pos + len))
            pos += len
        }
        if (pos >= end) return naluLenSize to sets
        val numPps = buf[pos++].toInt() and 0xFF
        for (i in 0 until numPps) {
            if (pos + 2 > end) return null
            val len = u16(buf, pos)
            pos += 2
            if (pos + len > end) return null
            if (len > 0) sets.add(buf.copyOfRange(pos, pos + len))
            pos += len
        }
        return naluLenSize to sets
    }

    private fun parseHvcC(buf: ByteArray, start: Int, end: Int): Pair<Int, List<ByteArray>>? {
        if (end - start < 23) return null
        val naluLenSize = (buf[start + 21].toInt() and 0x03) + 1
        val numArrays = buf[start + 22].toInt() and 0xFF
        var pos = start + 23
        val sets = ArrayList<ByteArray>(4)
        for (i in 0 until numArrays) {
            if (pos + 3 > end) break
            val naluType = buf[pos].toInt() and 0x3F
            val numNalus = u16(buf, pos + 1)
            pos += 3
            for (j in 0 until numNalus) {
                if (pos + 2 > end) return naluLenSize to sets
                val len = u16(buf, pos)
                pos += 2
                if (pos + len > end) return naluLenSize to sets
                if (len > 0 && naluType in 32..34) {
                    sets.add(buf.copyOfRange(pos, pos + len))
                }
                pos += len
            }
        }
        return naluLenSize to sets
    }

    private fun parseEsdsAudioConfig(buf: ByteArray, start: Int, end: Int): Triple<Int, Int, Int>? {
        var pos = start + 4 // skip FullBox version/flags
        fun readDescrLen(): Int {
            var len = 0
            for (i in 0 until 4) {
                if (pos >= end) return -1
                val b = buf[pos++].toInt() and 0xFF
                len = (len shl 7) or (b and 0x7F)
                if ((b and 0x80) == 0) return len
            }
            return len
        }

        while (pos < end) {
            val tag = buf[pos++].toInt() and 0xFF
            val len = readDescrLen()
            if (len < 0) return null
            val descrEnd = minOf(pos + len, end)
            when (tag) {
                0x03 -> { // ES_Descriptor
                    if (pos + 3 > descrEnd) return null
                    val flags = buf[pos + 2].toInt() and 0xFF
                    pos += 3
                    if ((flags and 0x80) != 0) pos += 2
                    if ((flags and 0x40) != 0 && pos < descrEnd) {
                        val urlLen = buf[pos++].toInt() and 0xFF
                        pos += urlLen
                    }
                    if ((flags and 0x20) != 0) pos += 2
                }
                0x04 -> { // DecoderConfigDescriptor
                    if (pos + 13 > descrEnd) return null
                    pos += 13
                }
                0x05 -> { // DecoderSpecificInfo -> AudioSpecificConfig
                    if (pos + 2 > descrEnd) return null
                    val b0 = buf[pos].toInt() and 0xFF
                    val b1 = buf[pos + 1].toInt() and 0xFF
                    val aot5 = (b0 ushr 3) and 0x1F
                    val freqIdx: Int
                    val chanCfg: Int
                    val aot: Int
                    if (aot5 == 31 && pos + 3 <= descrEnd) {
                        val b2 = buf[pos + 2].toInt() and 0xFF
                        aot = 32 + (((b0 and 0x07) shl 3) or ((b1 ushr 5) and 0x07))
                        freqIdx = ((b1 ushr 1) and 0x0F)
                        chanCfg = ((b1 and 0x01) shl 3) or ((b2 ushr 5) and 0x07)
                    } else {
                        aot = aot5
                        freqIdx = ((b0 and 0x07) shl 1) or ((b1 ushr 7) and 0x01)
                        chanCfg = (b1 ushr 3) and 0x0F
                    }
                    return Triple(aot.coerceAtLeast(1), freqIdx.coerceIn(0, 12), chanCfg.coerceIn(1, 7))
                }
                else -> pos = descrEnd
            }
        }
        return null
    }

    private fun parseStsz(buf: ByteArray, stsz: BoxSpan): IntArray {
        val p = stsz.payloadStart
        if (stsz.end - p < 12) return IntArray(0)
        val uniform = u32(buf, p + 4).toInt()
        val count = u32(buf, p + 8).toInt()
        if (count <= 0 || count > MAX_SAMPLES_PER_TRACK) return IntArray(0)
        val out = IntArray(count)
        if (uniform > 0) {
            out.fill(uniform)
        } else {
            if (stsz.end - p < 12 + count * 4) return IntArray(0)
            for (i in 0 until count) {
                out[i] = u32(buf, p + 12 + i * 4).toInt()
            }
        }
        return out
    }

    private fun parseChunkSampleOffsets(buf: ByteArray, stbl: BoxSpan, sizes: IntArray): LongArray? {
        val sampleCount = sizes.size
        val stsc = findChildBox(buf, stbl.payloadStart, stbl.end, "stsc") ?: return null
        if (stsc.end - stsc.payloadStart < 8) return null
        val stscEntries = u32(buf, stsc.payloadStart + 4).toInt()
        if (stscEntries <= 0 || stsc.end - stsc.payloadStart < 8 + stscEntries * 12) return null

        val firstChunks = IntArray(stscEntries)
        val samplesPerChunk = IntArray(stscEntries)
        for (i in 0 until stscEntries) {
            val base = stsc.payloadStart + 8 + i * 12
            firstChunks[i] = u32(buf, base).toInt()
            samplesPerChunk[i] = u32(buf, base + 4).toInt()
        }

        val stco = findChildBox(buf, stbl.payloadStart, stbl.end, "stco")
        val co64 = if (stco == null) findChildBox(buf, stbl.payloadStart, stbl.end, "co64") else null
        val chunkBox = stco ?: co64 ?: return null
        val width = if (stco != null) 4 else 8
        if (chunkBox.end - chunkBox.payloadStart < 8) return null
        val chunkCount = u32(buf, chunkBox.payloadStart + 4).toInt()
        if (chunkCount <= 0 || chunkBox.end - chunkBox.payloadStart < 8 + chunkCount * width) return null

        val offsets = LongArray(sampleCount)
        var sampleIdx = 0
        var runIdx = 0
        for (chunk1Based in 1..chunkCount) {
            while (runIdx + 1 < stscEntries && chunk1Based >= firstChunks[runIdx + 1]) {
                runIdx++
            }
            var curOffset = if (width == 4) {
                u32(buf, chunkBox.payloadStart + 8 + (chunk1Based - 1) * 4)
            } else {
                u64(buf, chunkBox.payloadStart + 8 + (chunk1Based - 1) * 8)
            }
            val inChunk = samplesPerChunk[runIdx]
            for (j in 0 until inChunk) {
                if (sampleIdx >= sampleCount) break
                offsets[sampleIdx] = curOffset
                curOffset += sizes[sampleIdx].toLong()
                sampleIdx++
            }
            if (sampleIdx >= sampleCount) break
        }
        return if (sampleIdx == sampleCount) offsets else null
    }

    private fun parseStts(buf: ByteArray, stts: BoxSpan, sampleCount: Int): LongArray {
        val out = LongArray(sampleCount)
        val p = stts.payloadStart
        if (stts.end - p < 8) return out
        val entryCount = u32(buf, p + 4).toInt()
        var pos = p + 8
        var curTime = 0L
        var idx = 0
        for (i in 0 until entryCount) {
            if (pos + 8 > stts.end || idx >= sampleCount) break
            val count = u32(buf, pos).toInt()
            val delta = u32(buf, pos + 4)
            pos += 8
            for (j in 0 until count) {
                if (idx >= sampleCount) break
                out[idx++] = curTime
                curTime += delta
            }
        }
        while (idx < sampleCount) {
            out[idx++] = curTime
        }
        return out
    }

    private fun parseCtts(buf: ByteArray, ctts: BoxSpan, sampleCount: Int): LongArray {
        val out = LongArray(sampleCount)
        val p = ctts.payloadStart
        if (ctts.end - p < 8) return out
        val version = buf[p].toInt() and 0xFF
        val entryCount = u32(buf, p + 4).toInt()
        var pos = p + 8
        var idx = 0
        for (i in 0 until entryCount) {
            if (pos + 8 > ctts.end || idx >= sampleCount) break
            val count = u32(buf, pos).toInt()
            val offset = if (version == 0) u32(buf, pos + 4) else s32(buf, pos + 4).toLong()
            pos += 8
            for (j in 0 until count) {
                if (idx >= sampleCount) break
                out[idx++] = offset
            }
        }
        return out
    }

    private fun parseStss(buf: ByteArray, stss: BoxSpan?, sampleCount: Int): BooleanArray {
        if (stss == null) {
            return BooleanArray(sampleCount) { true }
        }
        val out = BooleanArray(sampleCount)
        val p = stss.payloadStart
        if (stss.end - p < 8) return out
        val count = u32(buf, p + 4).toInt()
        var pos = p + 8
        for (i in 0 until count) {
            if (pos + 4 > stss.end) break
            val sampleNum = u32(buf, pos).toInt() - 1
            if (sampleNum in 0 until sampleCount) out[sampleNum] = true
            pos += 4
        }
        return out
    }

    private data class BoxSpan(val start: Int, val payloadStart: Int, val end: Int)

    private inline fun walkBoxes(
        buf: ByteArray,
        from: Int,
        end: Int,
        onBox: (type: String, start: Int, payloadStart: Int, end: Int) -> Unit,
    ) {
        var pos = from
        while (pos + 8 <= end) {
            var size = u32(buf, pos)
            var headerSize = 8
            val type = ascii(buf, pos + 4, 4)
            if (size == 1L) {
                if (pos + 16 > end) break
                size = u64(buf, pos + 8)
                headerSize = 16
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < headerSize || size > end - pos) break
            val boxEnd = pos + size.toInt()
            onBox(type, pos, pos + headerSize, boxEnd)
            pos = boxEnd
        }
    }

    private fun findChildBox(buf: ByteArray, from: Int, end: Int, wantedType: String): BoxSpan? {
        walkBoxes(buf, from, end) { type, start, payloadStart, boxEnd ->
            if (type == wantedType) return BoxSpan(start, payloadStart, boxEnd)
        }
        return null
    }

    @Throws(IOException::class)
    private fun readExact(reader: MediaChunkReader, offset: Long, dst: ByteArray, len: Int) {
        var pos = offset
        var off = 0
        var rem = len
        while (rem > 0) {
            val read = reader.read(pos, dst, off, rem)
            if (read <= 0) throw IOException("Unexpected EOF reading MP4 index at $pos")
            pos += read
            off += read
            rem -= read
        }
    }

    private fun ascii(buf: ByteArray, off: Int, len: Int): String =
        String(buf, off, len, StandardCharsets.ISO_8859_1)

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)

    private fun s32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    private fun u64(buf: ByteArray, off: Int): Long =
        (u32(buf, off) shl 32) or u32(buf, off + 4)

    private fun s64(buf: ByteArray, off: Int): Long = u64(buf, off)

    internal fun scaleTicks(ticks: Long, fromScale: Long, toScale: Long): Long {
        if (fromScale <= 0L) return ticks
        val q = ticks / fromScale
        val r = ticks % fromScale
        return q * toScale + (r * toScale) / fromScale
    }

    private fun scaleToMs(ticks: Long, timescale: Long): Long =
        if (ticks <= 0L || timescale <= 0L) 0L else scaleTicks(ticks, timescale, 1_000L)
}

internal object Mp4ToTsRemuxer {
    private const val TS_PACKET_SIZE = 188
    private const val PAT_PID = 0x0000
    private const val PMT_PID = 0x1000
    private const val VIDEO_PID = 0x0100
    private const val AUDIO_PID = 0x0101
    private const val BASE_PTS_90K = 90_000L
    private const val PCR_INTERVAL_90K = 3_600L // 40ms
    private const val FLUSH_BUFFER_SIZE = 64 * 1024

    private val ANNEX_B_START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    private val H264_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())
    private val HEVC_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x46, 0x01, 0x50)

    @Throws(IOException::class)
    fun remux(
        source: SeekableMediaSource,
        parsed: Mp4IndexParser.ParsedMp4,
        output: OutputStream,
        onProgress: (() -> Unit)? = null,
    ) {
        val video = parsed.videoTrack
        val audio = parsed.audioTrack
        if (video == null && audio == null) return

        var minTicks90k = Long.MAX_VALUE
        if (video != null && video.dtsTicks.isNotEmpty()) {
            for (t in video.dtsTicks) {
                val ts90 = Mp4IndexParser.scaleTicks(t, video.timescale, 90_000L)
                if (ts90 < minTicks90k) minTicks90k = ts90
            }
            for (t in video.ptsTicks) {
                val ts90 = Mp4IndexParser.scaleTicks(t, video.timescale, 90_000L)
                if (ts90 < minTicks90k) minTicks90k = ts90
            }
        }
        if (audio != null && audio.dtsTicks.isNotEmpty()) {
            for (t in audio.dtsTicks) {
                val ts90 = Mp4IndexParser.scaleTicks(t, audio.timescale, 90_000L)
                if (ts90 < minTicks90k) minTicks90k = ts90
            }
        }
        if (minTicks90k == Long.MAX_VALUE) minTicks90k = 0L
        val shift90k = BASE_PTS_90K - minTicks90k

        val writer = TsWriter(
            output = output,
            videoCodec = video?.codec,
            hasAudio = audio != null,
        )

        writer.writePatAndPmt()
        var lastPcr90k = Long.MIN_VALUE

        source.openReader().use { reader ->
            var vIdx = 0
            var aIdx = 0
            val vCount = video?.offsets?.size ?: 0
            val aCount = audio?.offsets?.size ?: 0
            var sampleScratch = ByteArray(128 * 1024)
            var progressCounter = 0

            while (vIdx < vCount || aIdx < aCount) {
                val vDts90 = if (vIdx < vCount) {
                    (Mp4IndexParser.scaleTicks(video!!.dtsTicks[vIdx], video.timescale, 90_000L) + shift90k)
                        .coerceAtLeast(BASE_PTS_90K)
                } else Long.MAX_VALUE

                val aDts90 = if (aIdx < aCount) {
                    (Mp4IndexParser.scaleTicks(audio!!.dtsTicks[aIdx], audio.timescale, 90_000L) + shift90k)
                        .coerceAtLeast(BASE_PTS_90K)
                } else Long.MAX_VALUE

                if (vDts90 <= aDts90 && video != null) {
                    val sampleSize = video.sizes[vIdx]
                    if (sampleSize > sampleScratch.size) {
                        sampleScratch = ByteArray(maxOf(sampleSize, sampleScratch.size * 2))
                    }
                    readExact(reader, video.offsets[vIdx], sampleScratch, sampleSize)
                    val pts90 = (Mp4IndexParser.scaleTicks(video.ptsTicks[vIdx], video.timescale, 90_000L) + shift90k)
                        .coerceAtLeast(vDts90)
                    val isSync = video.isSync[vIdx]
                    if (isSync && vIdx > 0) {
                        writer.writePatAndPmt()
                    }
                    val emitPcr = isSync || lastPcr90k == Long.MIN_VALUE || (vDts90 - lastPcr90k >= PCR_INTERVAL_90K)
                    if (emitPcr) lastPcr90k = vDts90
                    val annexB = buildVideoAnnexBPayload(
                        codec = video.codec,
                        naluLengthSize = video.naluLengthSize,
                        parameterSets = video.parameterSets,
                        sample = sampleScratch,
                        sampleSize = sampleSize,
                        isSync = isSync,
                    )
                    if (annexB.isNotEmpty()) {
                        writer.writeVideoSample(
                            payload = annexB,
                            pts90k = pts90,
                            dts90k = vDts90,
                            isSync = isSync,
                            emitPcr = emitPcr,
                        )
                    }
                    vIdx++
                } else if (audio != null) {
                    val sampleSize = audio.sizes[aIdx]
                    if (sampleSize > sampleScratch.size) {
                        sampleScratch = ByteArray(maxOf(sampleSize, sampleScratch.size * 2))
                    }
                    readExact(reader, audio.offsets[aIdx], sampleScratch, sampleSize)
                    val emitPcr = video == null && (lastPcr90k == Long.MIN_VALUE || aDts90 - lastPcr90k >= PCR_INTERVAL_90K)
                    if (emitPcr) lastPcr90k = aDts90
                    writer.writeAudioSample(
                        audio = audio,
                        sample = sampleScratch,
                        sampleSize = sampleSize,
                        pts90k = aDts90,
                        emitPcr = emitPcr,
                    )
                    aIdx++
                }

                if ((++progressCounter and 0x1F) == 0) {
                    onProgress?.invoke()
                }
            }
        }
        writer.flush()
    }

    private fun buildVideoAnnexBPayload(
        codec: Mp4IndexParser.VideoCodec,
        naluLengthSize: Int,
        parameterSets: List<ByteArray>,
        sample: ByteArray,
        sampleSize: Int,
        isSync: Boolean,
    ): ByteArray {
        val lenBytes = naluLengthSize.coerceIn(1, 4)
        var firstNaluType = -1
        var hasParamSetInSample = false
        var pos = 0
        var totalNaluBytes = 0
        var naluCount = 0

        while (pos + lenBytes <= sampleSize) {
            var naluLen = 0
            for (i in 0 until lenBytes) {
                naluLen = (naluLen shl 8) or (sample[pos + i].toInt() and 0xFF)
            }
            pos += lenBytes
            if (naluLen <= 0 || pos + naluLen > sampleSize) {
                if (naluLen == 0) continue
                break
            }
            val hdr = sample[pos].toInt() and 0xFF
            val type = if (codec == Mp4IndexParser.VideoCodec.H264) hdr and 0x1F else (hdr ushr 1) and 0x3F
            if (firstNaluType == -1) firstNaluType = type
            if ((codec == Mp4IndexParser.VideoCodec.H264 && (type == 7 || type == 8)) ||
                (codec == Mp4IndexParser.VideoCodec.HEVC && type in 32..34)
            ) {
                hasParamSetInSample = true
            }
            totalNaluBytes += 4 + naluLen
            naluCount++
            pos += naluLen
        }
        if (naluCount == 0) return ByteArray(0)

        val needAud = when (codec) {
            Mp4IndexParser.VideoCodec.H264 -> firstNaluType != 9
            Mp4IndexParser.VideoCodec.HEVC -> firstNaluType != 35
        }
        val aud = when {
            !needAud -> null
            codec == Mp4IndexParser.VideoCodec.H264 -> H264_AUD
            else -> HEVC_AUD
        }
        val includeParamSets = isSync && !hasParamSetInSample && parameterSets.isNotEmpty()
        var extraBytes = aud?.size ?: 0
        if (includeParamSets) {
            for (ps in parameterSets) extraBytes += 4 + ps.size
        }

        val out = ByteArray(extraBytes + totalNaluBytes)
        var outPos = 0
        if (aud != null) {
            System.arraycopy(aud, 0, out, outPos, aud.size)
            outPos += aud.size
        }
        if (includeParamSets) {
            for (ps in parameterSets) {
                System.arraycopy(ANNEX_B_START_CODE, 0, out, outPos, 4)
                outPos += 4
                System.arraycopy(ps, 0, out, outPos, ps.size)
                outPos += ps.size
            }
        }

        pos = 0
        while (pos + lenBytes <= sampleSize) {
            var naluLen = 0
            for (i in 0 until lenBytes) {
                naluLen = (naluLen shl 8) or (sample[pos + i].toInt() and 0xFF)
            }
            pos += lenBytes
            if (naluLen <= 0 || pos + naluLen > sampleSize) {
                if (naluLen == 0) continue
                break
            }
            System.arraycopy(ANNEX_B_START_CODE, 0, out, outPos, 4)
            outPos += 4
            System.arraycopy(sample, pos, out, outPos, naluLen)
            outPos += naluLen
            pos += naluLen
        }
        return if (outPos == out.size) out else out.copyOf(outPos)
    }

    private class TsWriter(
        private val output: OutputStream,
        private val videoCodec: Mp4IndexParser.VideoCodec?,
        private val hasAudio: Boolean,
    ) {
        private val sink = ByteArray(FLUSH_BUFFER_SIZE)
        private var sinkLen = 0
        private val pkt = ByteArray(TS_PACKET_SIZE)
        private var ccPat = 0
        private var ccPmt = 0
        private var ccVideo = 0
        private var ccAudio = 0

        fun writePatAndPmt() {
            // PAT section (1 pointer byte + 3 header bytes + 9 body bytes + 4 CRC bytes = 17 bytes)
            val patFull = ByteArray(17)
            patFull[0] = 0x00 // pointer_field
            patFull[1] = 0x00 // table_id PAT
            patFull[2] = 0xB0.toByte()
            patFull[3] = 0x0D // section_length = 13
            patFull[4] = 0x00
            patFull[5] = 0x01 // transport_stream_id = 1
            patFull[6] = 0xC1.toByte() // version 0, current_next=1
            patFull[7] = 0x00 // section_number
            patFull[8] = 0x00 // last_section_number
            patFull[9] = 0x00
            patFull[10] = 0x01 // program_number = 1
            patFull[11] = (0xE0 or ((PMT_PID ushr 8) and 0x1F)).toByte()
            patFull[12] = (PMT_PID and 0xFF).toByte()
            val patCrc = crc32Mpeg2(patFull, 1, 12)
            writeBe32(patFull, 13, patCrc)
            writePsiPacket(PAT_PID, patFull)

            // PMT streams
            val streams = ByteArray((if (videoCodec != null) 5 else 0) + (if (hasAudio) 5 else 0))
            var sp = 0
            if (videoCodec != null) {
                streams[sp++] = if (videoCodec == Mp4IndexParser.VideoCodec.HEVC) 0x24 else 0x1B
                streams[sp++] = (0xE0 or ((VIDEO_PID ushr 8) and 0x1F)).toByte()
                streams[sp++] = (VIDEO_PID and 0xFF).toByte()
                streams[sp++] = 0xF0.toByte()
                streams[sp++] = 0x00
            }
            if (hasAudio) {
                streams[sp++] = 0x0F // ISO/IEC 13818-7 AAC ADTS
                streams[sp++] = (0xE0 or ((AUDIO_PID ushr 8) and 0x1F)).toByte()
                streams[sp++] = (AUDIO_PID and 0xFF).toByte()
                streams[sp++] = 0xF0.toByte()
                streams[sp++] = 0x00
            }
            val sectionLen = 9 + streams.size + 4
            val pmtFull = ByteArray(1 + 3 + sectionLen)
            pmtFull[0] = 0x00 // pointer_field
            pmtFull[1] = 0x02 // table_id PMT
            pmtFull[2] = (0xB0 or ((sectionLen ushr 8) and 0x0F)).toByte()
            pmtFull[3] = (sectionLen and 0xFF).toByte()
            pmtFull[4] = 0x00
            pmtFull[5] = 0x01 // program_number = 1
            pmtFull[6] = 0xC1.toByte()
            pmtFull[7] = 0x00
            pmtFull[8] = 0x00
            val pcrPid = if (videoCodec != null) VIDEO_PID else AUDIO_PID
            pmtFull[9] = (0xE0 or ((pcrPid ushr 8) and 0x1F)).toByte()
            pmtFull[10] = (pcrPid and 0xFF).toByte()
            pmtFull[11] = 0xF0.toByte()
            pmtFull[12] = 0x00
            System.arraycopy(streams, 0, pmtFull, 13, streams.size)
            val pmtCrc = crc32Mpeg2(pmtFull, 1, 12 + streams.size)
            writeBe32(pmtFull, 13 + streams.size, pmtCrc)
            writePsiPacket(PMT_PID, pmtFull)
        }

        private fun writePsiPacket(pid: Int, section: ByteArray) {
            val cc = if (pid == PAT_PID) {
                val c = ccPat; ccPat = (ccPat + 1) and 0x0F; c
            } else {
                val c = ccPmt; ccPmt = (ccPmt + 1) and 0x0F; c
            }
            pkt[0] = 0x47
            pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = (0x10 or cc).toByte()
            val copyLen = minOf(section.size, 184)
            System.arraycopy(section, 0, pkt, 4, copyLen)
            for (i in 4 + copyLen until TS_PACKET_SIZE) {
                pkt[i] = 0xFF.toByte()
            }
            emitPacket()
        }

        fun writeVideoSample(
            payload: ByteArray,
            pts90k: Long,
            dts90k: Long,
            isSync: Boolean,
            emitPcr: Boolean,
        ) {
            val hasDts = dts90k != pts90k
            val headerLen = 9 + if (hasDts) 10 else 5
            val pesHeader = ByteArray(headerLen)
            pesHeader[0] = 0x00
            pesHeader[1] = 0x00
            pesHeader[2] = 0x01
            pesHeader[3] = 0xE0.toByte()
            pesHeader[4] = 0x00 // unbounded PES packet length for video
            pesHeader[5] = 0x00
            pesHeader[6] = 0x80.toByte()
            pesHeader[7] = if (hasDts) 0xC0.toByte() else 0x80.toByte()
            pesHeader[8] = if (hasDts) 10 else 5
            writeTimestamp33(pesHeader, 9, if (hasDts) 0x30 else 0x20, pts90k)
            if (hasDts) {
                writeTimestamp33(pesHeader, 14, 0x10, dts90k)
            }

            writePesPackets(
                pid = VIDEO_PID,
                ccIncrement = { val c = ccVideo; ccVideo = (ccVideo + 1) and 0x0F; c },
                part1 = pesHeader,
                part1Len = pesHeader.size,
                part2 = payload,
                part2Len = payload.size,
                pcr90k = if (emitPcr) dts90k else -1L,
                randomAccess = isSync,
            )
        }

        fun writeAudioSample(
            audio: Mp4IndexParser.AudioTrack,
            sample: ByteArray,
            sampleSize: Int,
            pts90k: Long,
            emitPcr: Boolean,
        ) {
            val adtsFrameLen = 7 + sampleSize
            val pesPacketLen = 8 + adtsFrameLen
            val pesAndAdts = ByteArray(14 + 7)
            // PES header (14 bytes: 9 base + 5 PTS)
            pesAndAdts[0] = 0x00
            pesAndAdts[1] = 0x00
            pesAndAdts[2] = 0x01
            pesAndAdts[3] = 0xC0.toByte()
            pesAndAdts[4] = ((pesPacketLen ushr 8) and 0xFF).toByte()
            pesAndAdts[5] = (pesPacketLen and 0xFF).toByte()
            pesAndAdts[6] = 0x80.toByte()
            pesAndAdts[7] = 0x80.toByte()
            pesAndAdts[8] = 5
            writeTimestamp33(pesAndAdts, 9, 0x20, pts90k)

            // 7-byte ADTS header
            val baseAot = if (audio.audioObjectType == 5 || audio.audioObjectType == 29) 2 else audio.audioObjectType.coerceIn(1, 4)
            val profileMinus1 = (baseAot - 1) and 0x03
            val freqIdx = audio.samplingFrequencyIndex and 0x0F
            val chan = audio.channelConfig and 0x07
            pesAndAdts[14] = 0xFF.toByte()
            pesAndAdts[15] = 0xF1.toByte()
            pesAndAdts[16] = ((profileMinus1 shl 6) or (freqIdx shl 2) or ((chan ushr 2) and 0x01)).toByte()
            pesAndAdts[17] = (((chan and 0x03) shl 6) or ((adtsFrameLen ushr 11) and 0x03)).toByte()
            pesAndAdts[18] = ((adtsFrameLen ushr 3) and 0xFF).toByte()
            pesAndAdts[19] = (((adtsFrameLen and 0x07) shl 5) or 0x1F).toByte()
            pesAndAdts[20] = 0xFC.toByte()

            writePesPackets(
                pid = AUDIO_PID,
                ccIncrement = { val c = ccAudio; ccAudio = (ccAudio + 1) and 0x0F; c },
                part1 = pesAndAdts,
                part1Len = pesAndAdts.size,
                part2 = sample,
                part2Len = sampleSize,
                pcr90k = if (emitPcr) pts90k else -1L,
                randomAccess = false,
            )
        }

        private inline fun writePesPackets(
            pid: Int,
            ccIncrement: () -> Int,
            part1: ByteArray,
            part1Len: Int,
            part2: ByteArray,
            part2Len: Int,
            pcr90k: Long,
            randomAccess: Boolean,
        ) {
            val totalLen = part1Len + part2Len
            var cursor = 0
            var first = true

            while (cursor < totalLen) {
                val remaining = totalLen - cursor
                val includePcr = first && pcr90k >= 0L
                val minAfBytes = if (includePcr) 8 else 0 // 1 byte afLen + 1 byte flags + 6 bytes PCR
                val maxPayload = 184 - minAfBytes
                val payloadLen = minOf(remaining, maxPayload)
                val pad = 184 - payloadLen

                pkt[0] = 0x47
                pkt[1] = ((if (first) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
                pkt[2] = (pid and 0xFF).toByte()
                val cc = ccIncrement()

                var pos = 4
                if (pad == 0) {
                    pkt[3] = (0x10 or cc).toByte()
                } else {
                    pkt[3] = (0x30 or cc).toByte()
                    val afLen = pad - 1
                    pkt[4] = afLen.toByte()
                    if (afLen > 0) {
                        var afFlags = 0
                        if (first && randomAccess) afFlags = afFlags or 0x40
                        if (includePcr) afFlags = afFlags or 0x10
                        pkt[5] = afFlags.toByte()
                        var afPos = 6
                        if (includePcr) {
                            pkt[afPos++] = ((pcr90k ushr 25) and 0xFF).toByte()
                            pkt[afPos++] = ((pcr90k ushr 17) and 0xFF).toByte()
                            pkt[afPos++] = ((pcr90k ushr 9) and 0xFF).toByte()
                            pkt[afPos++] = ((pcr90k ushr 1) and 0xFF).toByte()
                            pkt[afPos++] = (((pcr90k and 0x01) shl 7) or 0x7E).toByte()
                            pkt[afPos++] = 0x00
                        }
                        while (afPos < 4 + pad) {
                            pkt[afPos++] = 0xFF.toByte()
                        }
                    }
                    pos = 4 + pad
                }

                var toCopy = payloadLen
                while (toCopy > 0) {
                    if (cursor < part1Len) {
                        val avail1 = minOf(toCopy, part1Len - cursor)
                        System.arraycopy(part1, cursor, pkt, pos, avail1)
                        cursor += avail1
                        pos += avail1
                        toCopy -= avail1
                    } else {
                        val p2Offset = cursor - part1Len
                        System.arraycopy(part2, p2Offset, pkt, pos, toCopy)
                        cursor += toCopy
                        pos += toCopy
                        toCopy = 0
                    }
                }
                emitPacket()
                first = false
            }
        }

        private fun emitPacket() {
            if (sinkLen + TS_PACKET_SIZE > sink.size) {
                output.write(sink, 0, sinkLen)
                sinkLen = 0
            }
            System.arraycopy(pkt, 0, sink, sinkLen, TS_PACKET_SIZE)
            sinkLen += TS_PACKET_SIZE
        }

        fun flush() {
            if (sinkLen > 0) {
                output.write(sink, 0, sinkLen)
                sinkLen = 0
            }
            output.flush()
        }
    }

    private fun writeTimestamp33(dst: ByteArray, off: Int, prefixBits: Int, ts: Long) {
        dst[off] = (prefixBits or (((ts ushr 30) and 0x07).toInt() shl 1) or 0x01).toByte()
        dst[off + 1] = ((ts ushr 22) and 0xFF).toByte()
        dst[off + 2] = ((((ts ushr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        dst[off + 3] = ((ts ushr 7) and 0xFF).toByte()
        dst[off + 4] = (((ts and 0x7F).toInt() shl 1) or 0x01).toByte()
    }

    internal fun crc32Mpeg2(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1 // 0xFFFFFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            for (bit in 0 until 8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    private fun writeBe32(dst: ByteArray, off: Int, value: Int) {
        dst[off] = ((value ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[off + 3] = (value and 0xFF).toByte()
    }

    @Throws(IOException::class)
    private fun readExact(reader: MediaChunkReader, offset: Long, dst: ByteArray, len: Int) {
        var pos = offset
        var off = 0
        var rem = len
        while (rem > 0) {
            val read = reader.read(pos, dst, off, rem)
            if (read <= 0) throw IOException("Unexpected EOF reading sample at $pos")
            pos += read
            off += read
            rem -= read
        }
    }
}
