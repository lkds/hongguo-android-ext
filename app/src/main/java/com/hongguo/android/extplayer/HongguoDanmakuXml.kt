// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import com.hongguo.android.danmaku.Danmaku
import com.hongguo.android.danmaku.DanmakuApi
import com.hongguo.android.danmaku.DanmakuRepository
import java.util.Locale

internal data class DanmakuEpisodeSpec(
    val episodeId: String,
    val durationMs: Long,
    val offsetInBatchMs: Long = 0L,
)

internal data class DanmakuFetchResult(
    val xml: String,
    val count: Int,
    val succeeded: Boolean,
)

internal object HongguoDanmakuXml {
    private const val MAX_WINDOWS_PER_EPISODE = 6
    private const val STEP_MS = DanmakuRepository.WINDOW_MS
    private const val DEFAULT_EPISODE_DURATION_MS = 120_000L
    private const val SINGLE_BUDGET_MS = 4_000L
    private const val BATCH_BUDGET_MS = 6_000L

    fun emptyXml(chatId: String = "1"): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>" +
            "<chatserver>chat.bilibili.com</chatserver>" +
            "<chatid>${escapeXml(chatId.ifBlank { "1" })}</chatid>" +
            "<mission>0</mission><maxlimit>3000</maxlimit><state>0</state><real_name>0</real_name><source>k-v</source>" +
            "</i>"

    fun fetchXml(seriesId: String, episodeId: String, durationMs: Long = DEFAULT_EPISODE_DURATION_MS): String =
        fetchSingle(seriesId, episodeId, durationMs).xml

    fun fetchSingle(
        seriesId: String,
        episodeId: String,
        durationMs: Long = DEFAULT_EPISODE_DURATION_MS,
        budgetMs: Long = SINGLE_BUDGET_MS,
    ): DanmakuFetchResult = fetchBatch(
        seriesId = seriesId,
        episodes = listOf(DanmakuEpisodeSpec(episodeId = episodeId, durationMs = durationMs, offsetInBatchMs = 0L)),
        budgetMs = budgetMs,
    )

    fun fetchBatch(
        seriesId: String,
        episodes: List<DanmakuEpisodeSpec>,
        budgetMs: Long = BATCH_BUDGET_MS,
    ): DanmakuFetchResult {
        if (seriesId.isBlank() || episodes.isEmpty()) {
            return DanmakuFetchResult(emptyXml(), count = 0, succeeded = false)
        }
        val deadline = System.currentTimeMillis() + budgetMs.coerceAtLeast(500L)
        val combined = ArrayList<Danmaku>(512)
        val seenKeys = HashSet<String>(512)
        var anyWindowOk = false

        for ((epIdx, spec) in episodes.withIndex()) {
            if (spec.episodeId.isBlank()) continue
            if (System.currentTimeMillis() >= deadline || Thread.currentThread().isInterrupted) break
            val effectiveDuration = spec.durationMs.takeIf { it > 0L } ?: DEFAULT_EPISODE_DURATION_MS
            val maxWindows = ((effectiveDuration + STEP_MS - 1L) / STEP_MS)
                .toInt()
                .coerceIn(1, MAX_WINDOWS_PER_EPISODE)
            var startMs = 0L
            for (windowIndex in 0 until maxWindows) {
                if (System.currentTimeMillis() >= deadline || Thread.currentThread().isInterrupted) break
                val window = try {
                    DanmakuApi.repository.window(seriesId, spec.episodeId, effectiveDuration, startMs)
                } catch (_: Throwable) {
                    break
                }
                anyWindowOk = true
                for (row in window.comments) {
                    val key = if (row.id.isNotEmpty()) {
                        "$epIdx:id:${row.id}"
                    } else {
                        "$epIdx:anon:${row.offsetMs}:${row.text}"
                    }
                    if (seenKeys.add(key)) {
                        combined.add(row.copy(offsetMs = (row.offsetMs.coerceAtLeast(0L) + spec.offsetInBatchMs)))
                    }
                }
                val next = window.nextStartMs
                startMs = if (next <= startMs) startMs + STEP_MS else next
                if (startMs >= effectiveDuration) break
            }
        }

        if (!anyWindowOk) {
            return DanmakuFetchResult(emptyXml(), count = 0, succeeded = false)
        }
        combined.sortWith(compareBy({ it.offsetMs }, { it.id }, { it.text }))
        val xml = formatDanmakuXml(combined, dedupeRows = false)
        return DanmakuFetchResult(xml = xml, count = combined.size, succeeded = true)
    }

    fun formatDanmakuXml(
        comments: List<Danmaku>,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        chatId: String = "1",
        dedupeRows: Boolean = true,
    ): String {
        val clean = if (dedupeRows) DanmakuRepository.dedupe(comments) else comments
        if (clean.isEmpty()) return emptyXml(chatId)
        val maxLimit = maxOf(3000, clean.size)
        val sb = StringBuilder(clean.size * 72 + 192)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>")
            .append("<chatserver>chat.bilibili.com</chatserver>")
            .append("<chatid>").append(escapeXml(chatId.ifBlank { "1" })).append("</chatid>")
            .append("<mission>0</mission>")
            .append("<maxlimit>").append(maxLimit).append("</maxlimit>")
            .append("<state>0</state><real_name>0</real_name><source>k-v</source>")

        var emitted = 0
        clean.forEachIndexed { idx, dm ->
            val escaped = escapeXml(dm.text)
            if (escaped.isEmpty()) return@forEachIndexed
            val sec = String.format(Locale.US, "%.5f", dm.offsetMs.coerceAtLeast(0L) / 1000.0)
            val rowId = dm.id.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: (idx + 1).toString()
            sb.append("<d p=\"")
                .append(sec)
                .append(",1,25,16777215,")
                .append(timestampSec)
                .append(",0,00000000,")
                .append(rowId)
                .append(",10\">")
                .append(escaped)
                .append("</d>")
            emitted++
        }
        if (emitted == 0) return emptyXml(chatId)
        sb.append("</i>")
        return sb.toString()
    }

    internal fun escapeXml(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                ch == '&' -> sb.append("&amp;")
                ch == '<' -> sb.append("&lt;")
                ch == '>' -> sb.append("&gt;")
                ch == '"' -> sb.append("&quot;")
                ch == '\'' -> sb.append("&apos;")
                ch.code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' -> Unit
                ch.code in 0xD800..0xDFFF -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }
}
