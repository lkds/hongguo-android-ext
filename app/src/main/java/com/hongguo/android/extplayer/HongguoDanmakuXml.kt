// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import com.hongguo.android.danmaku.Danmaku
import com.hongguo.android.danmaku.DanmakuApi
import com.hongguo.android.danmaku.DanmakuRepository
import java.util.Locale

internal object HongguoDanmakuXml {
    private const val MAX_WINDOWS = 6
    private const val STEP_MS = DanmakuRepository.WINDOW_MS
    private const val DURATION_HINT_MS = 240_000L
    private const val WALL_BUDGET_MS = 4_000L

    fun fetchXml(seriesId: String, episodeId: String): String {
        if (seriesId.isBlank() || episodeId.isBlank()) return emptyXml()
        return try {
            val collected = ArrayList<Danmaku>(256)
            val deadline = System.currentTimeMillis() + WALL_BUDGET_MS
            var startMs = 0L
            for (windowIndex in 0 until MAX_WINDOWS) {
                if (System.currentTimeMillis() >= deadline || Thread.currentThread().isInterrupted) break
                val window = DanmakuApi.repository.window(seriesId, episodeId, DURATION_HINT_MS, startMs)
                collected += window.comments
                val next = window.nextStartMs
                if (next <= startMs) {
                    startMs += STEP_MS
                } else {
                    startMs = next
                }
                if (startMs >= MAX_WINDOWS * STEP_MS) break
            }
            formatDanmakuXml(collected)
        } catch (_: Throwable) {
            emptyXml()
        }
    }

    fun emptyXml(): String = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><i></i>"

    fun formatDanmakuXml(
        comments: List<Danmaku>,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val clean = DanmakuRepository.dedupe(comments)
        if (clean.isEmpty()) return emptyXml()
        val sb = StringBuilder(clean.size * 64 + 64)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>")
        clean.forEachIndexed { idx, dm ->
            val escaped = escapeXml(dm.text)
            if (escaped.isEmpty()) return@forEachIndexed
            val sec = String.format(Locale.US, "%.3f", dm.offsetMs.coerceAtLeast(0L) / 1000.0)
            val rowId = dm.id.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: (idx + 1).toString()
            sb.append("<d p=\"")
                .append(sec)
                .append(",1,25,16777215,")
                .append(timestampSec)
                .append(",0,0,")
                .append(rowId)
                .append("\">")
                .append(escaped)
                .append("</d>")
        }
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
