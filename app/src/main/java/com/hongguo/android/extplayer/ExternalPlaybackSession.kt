// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.hongguo.android.DramaCard
import com.hongguo.android.LibraryStore
import com.hongguo.android.ThemePreferences
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class ExternalBatchEpisode(
    val episodeId: String,
    val episodeIndex: Int,
    val declaredDurationMs: Long,
    val actualDurationMs: Long = 0L,
)

data class CompletedBatchEpisode(
    val episodeId: String,
    val episodeIndex: Int,
    val durationMs: Long,
)

data class ExternalSessionRecord(
    val token: String,
    val seriesId: String,
    val episodeId: String,
    val episodeIndex: Int,
    val dramaTitle: String,
    val dramaCover: String,
    val episodeCount: Int,
    val summary: String,
    val historyOwner: String?,
    val startedAtMs: Long,
    val batchEpisodes: List<ExternalBatchEpisode> = emptyList(),
)

data class ExternalPlaybackProgress(
    val token: String,
    val seriesId: String,
    val episodeId: String,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val paused: Boolean,
    val completed: Boolean,
    val watchedWallMs: Long,
    val seq: Long,
    val batchCompleted: Boolean = completed,
    val completedEpisodes: List<CompletedBatchEpisode> = emptyList(),
    val lastBatchEpisodeId: String = episodeId,
    val lastBatchEpisodeIndex: Int = episodeIndex,
)

data class RawExternalResult(
    val token: String?,
    val positionMs: Long,
    val durationMs: Long,
    val paused: Boolean,
)

internal data class ResolvedTimelineProgress(
    val activeEpisodeId: String,
    val activeEpisodeIndex: Int,
    val activePositionMs: Long,
    val activeDurationMs: Long,
    val activeCompleted: Boolean,
    val batchCompleted: Boolean,
    val completedEpisodes: List<CompletedBatchEpisode>,
    val lastBatchEpisodeId: String,
    val lastBatchEpisodeIndex: Int,
)

internal object ExternalPlaybackSession {
    private const val PREFS_NAME = "hongguo_aolei_session"
    private const val KEY_TOKEN = "token"
    private const val KEY_SERIES_ID = "series_id"
    private const val KEY_EPISODE_ID = "episode_id"
    private const val KEY_EPISODE_INDEX = "episode_index"
    private const val KEY_DRAMA_TITLE = "drama_title"
    private const val KEY_DRAMA_COVER = "drama_cover"
    private const val KEY_EPISODE_COUNT = "episode_count"
    private const val KEY_SUMMARY = "summary"
    private const val KEY_HAS_OWNER = "has_owner"
    private const val KEY_OWNER = "owner"
    private const val KEY_STARTED_AT = "started_at_ms"
    private const val KEY_BATCH_JSON = "batch_episodes_json"
    private const val DEFAULT_EPISODE_DURATION_MS = 90_000L

    private val persistenceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hongguo-ext-progress").apply { isDaemon = true }
    }
    private val mutableProgress = MutableSharedFlow<ExternalPlaybackProgress>(extraBufferCapacity = 16)
    val progressEvents: SharedFlow<ExternalPlaybackProgress> = mutableProgress.asSharedFlow()

    private val stateLock = Any()
    private val prefsLock = Any()
    private var lastDedupKey: String = ""
    private var lastDedupElapsedMs: Long = 0L
    private var lastRecordedWallAtMs: Long = 0L
    @Volatile private var pendingForResume: ExternalPlaybackProgress? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun encodeBatchJson(batch: List<ExternalBatchEpisode>): String {
        if (batch.isEmpty()) return ""
        val arr = JSONArray()
        for (ep in batch) {
            arr.put(
                JSONObject()
                    .put("id", ep.episodeId)
                    .put("idx", ep.episodeIndex)
                    .put("dec", ep.declaredDurationMs)
                    .put("act", ep.actualDurationMs)
            )
        }
        return arr.toString()
    }

    internal fun decodeBatchJson(raw: String?): List<ExternalBatchEpisode> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    if (id.isBlank()) continue
                    add(
                        ExternalBatchEpisode(
                            episodeId = id,
                            episodeIndex = obj.optInt("idx", 0),
                            declaredDurationMs = obj.optLong("dec", 0L),
                            actualDurationMs = obj.optLong("act", 0L),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("ApplySharedPref")
    fun saveSession(context: Context, record: ExternalSessionRecord) {
        synchronized(stateLock) {
            lastRecordedWallAtMs = record.startedAtMs
        }
        synchronized(prefsLock) {
            prefs(context).edit()
                .putString(KEY_TOKEN, record.token)
                .putString(KEY_SERIES_ID, record.seriesId)
                .putString(KEY_EPISODE_ID, record.episodeId)
                .putInt(KEY_EPISODE_INDEX, record.episodeIndex)
                .putString(KEY_DRAMA_TITLE, record.dramaTitle)
                .putString(KEY_DRAMA_COVER, record.dramaCover)
                .putInt(KEY_EPISODE_COUNT, record.episodeCount)
                .putString(KEY_SUMMARY, record.summary)
                .putBoolean(KEY_HAS_OWNER, record.historyOwner != null)
                .putString(KEY_OWNER, record.historyOwner.orEmpty())
                .putLong(KEY_STARTED_AT, record.startedAtMs)
                .putString(KEY_BATCH_JSON, encodeBatchJson(record.batchEpisodes))
                .commit()
        }
    }

    fun updateBatchEpisodeDuration(
        context: Context,
        token: String,
        batchIndex: Int,
        actualDurationMs: Long,
    ) {
        if (token.isBlank() || batchIndex < 0 || actualDurationMs <= 0L) return
        synchronized(prefsLock) {
            val cur = readSession(context) ?: return
            if (cur.token != token || batchIndex !in cur.batchEpisodes.indices) return
            val existing = cur.batchEpisodes[batchIndex]
            if (existing.actualDurationMs == actualDurationMs) return
            val updated = cur.batchEpisodes.toMutableList().apply {
                this[batchIndex] = existing.copy(actualDurationMs = actualDurationMs)
            }
            prefs(context).edit()
                .putString(KEY_BATCH_JSON, encodeBatchJson(updated))
                .apply()
        }
    }

    fun readSession(context: Context): ExternalSessionRecord? = synchronized(prefsLock) {
        val sp = prefs(context)
        val token = sp.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val seriesId = sp.getString(KEY_SERIES_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val episodeId = sp.getString(KEY_EPISODE_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val owner = if (sp.getBoolean(KEY_HAS_OWNER, false)) sp.getString(KEY_OWNER, null) else null
        return ExternalSessionRecord(
            token = token,
            seriesId = seriesId,
            episodeId = episodeId,
            episodeIndex = sp.getInt(KEY_EPISODE_INDEX, 0),
            dramaTitle = sp.getString(KEY_DRAMA_TITLE, "").orEmpty(),
            dramaCover = sp.getString(KEY_DRAMA_COVER, "").orEmpty(),
            episodeCount = sp.getInt(KEY_EPISODE_COUNT, 0),
            summary = sp.getString(KEY_SUMMARY, "").orEmpty(),
            historyOwner = owner,
            startedAtMs = sp.getLong(KEY_STARTED_AT, 0L),
            batchEpisodes = decodeBatchJson(sp.getString(KEY_BATCH_JSON, null)),
        )
    }

    fun clearSessionIfTokenMatches(context: Context, token: String) {
        synchronized(prefsLock) {
            val sp = prefs(context)
            if (sp.getString(KEY_TOKEN, null) == token) {
                sp.edit().clear().apply()
            }
        }
    }

    fun consumePendingProgress(): ExternalPlaybackProgress? =
        synchronized(stateLock) { pendingForResume.also { pendingForResume = null } }

    fun markProgressConsumed(seq: Long) {
        synchronized(stateLock) {
            if (pendingForResume?.seq == seq) pendingForResume = null
        }
    }

    internal fun isCompleted(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 0L || positionMs < 0L) return false
        val nearEndMs = (durationMs - 3_000L).coerceAtLeast(durationMs * 80L / 100L)
        val threshold = minOf(nearEndMs, durationMs * 95L / 100L)
        return positionMs >= threshold
    }

    internal fun resolveTimelineProgress(
        session: ExternalSessionRecord,
        positionMs: Long,
        reportedDurationMs: Long,
    ): ResolvedTimelineProgress {
        val safePos = positionMs.coerceAtLeast(0L)
        val batch = session.batchEpisodes
        if (batch.size <= 1) {
            val durMs = reportedDurationMs.takeIf { it > 0L }
                ?: batch.firstOrNull()?.let { it.actualDurationMs.takeIf { a -> a > 0L } ?: it.declaredDurationMs }
                ?: 0L
            val done = isCompleted(safePos, durMs)
            val completedList = if (done) {
                listOf(CompletedBatchEpisode(session.episodeId, session.episodeIndex, durMs.coerceAtLeast(safePos)))
            } else emptyList()
            return ResolvedTimelineProgress(
                activeEpisodeId = session.episodeId,
                activeEpisodeIndex = session.episodeIndex,
                activePositionMs = safePos,
                activeDurationMs = durMs.coerceAtLeast(0L),
                activeCompleted = done,
                batchCompleted = done,
                completedEpisodes = completedList,
                lastBatchEpisodeId = session.episodeId,
                lastBatchEpisodeIndex = session.episodeIndex,
            )
        }

        val durations = batch.map { ep ->
            ep.actualDurationMs.takeIf { it > 0L }
                ?: ep.declaredDurationMs.takeIf { it > 0L }
                ?: DEFAULT_EPISODE_DURATION_MS
        }
        val sumDurationMs = durations.sum()
        val last = batch.last()

        val totalValid = reportedDurationMs > 0L &&
            reportedDurationMs >= safePos &&
            reportedDurationMs >= (sumDurationMs * 60L) / 100L &&
            abs(reportedDurationMs - sumDurationMs) <= maxOf(sumDurationMs / 2L, 60_000L)
        val effectiveTotalMs = if (totalValid) reportedDurationMs else sumDurationMs

        if (isCompleted(safePos, effectiveTotalMs)) {
            val allDone = batch.mapIndexed { idx, ep ->
                CompletedBatchEpisode(ep.episodeId, ep.episodeIndex, durations[idx])
            }
            return ResolvedTimelineProgress(
                activeEpisodeId = last.episodeId,
                activeEpisodeIndex = last.episodeIndex,
                activePositionMs = durations.last(),
                activeDurationMs = durations.last(),
                activeCompleted = true,
                batchCompleted = true,
                completedEpisodes = allDone,
                lastBatchEpisodeId = last.episodeId,
                lastBatchEpisodeIndex = last.episodeIndex,
            )
        }

        var cursorStart = 0L
        var activeSlot = batch.lastIndex
        var activeStart = 0L
        for (i in batch.indices) {
            val dur = durations[i]
            if (safePos < cursorStart + dur || i == batch.lastIndex) {
                activeSlot = i
                activeStart = cursorStart
                break
            }
            cursorStart += dur
        }

        val completedList = ArrayList<CompletedBatchEpisode>(activeSlot + 1)
        for (i in 0 until activeSlot) {
            completedList.add(CompletedBatchEpisode(batch[i].episodeId, batch[i].episodeIndex, durations[i]))
        }

        val activeEp = batch[activeSlot]
        val activeDur = durations[activeSlot]
        val inEpPos = (safePos - activeStart).coerceIn(0L, activeDur)
        val activeDone = isCompleted(inEpPos, activeDur)
        if (activeDone) {
            completedList.add(CompletedBatchEpisode(activeEp.episodeId, activeEp.episodeIndex, activeDur))
        }
        val batchDone = activeDone && activeSlot == batch.lastIndex

        return ResolvedTimelineProgress(
            activeEpisodeId = activeEp.episodeId,
            activeEpisodeIndex = activeEp.episodeIndex,
            activePositionMs = inEpPos,
            activeDurationMs = activeDur,
            activeCompleted = activeDone,
            batchCompleted = batchDone,
            completedEpisodes = completedList,
            lastBatchEpisodeId = last.episodeId,
            lastBatchEpisodeIndex = last.episodeIndex,
        )
    }

    internal fun extractResultFromValues(
        rawPosition: Any?,
        rawDuration: Any?,
        token: String?,
        paused: Boolean,
    ): RawExternalResult? {
        val posMs = (rawPosition as? Number)?.toLong() ?: return null
        if (posMs < 0L) return null
        val durMs = (rawDuration as? Number)?.toLong() ?: -1L
        return RawExternalResult(token = token, positionMs = posMs, durationMs = durMs, paused = paused)
    }

    internal fun extractResult(intent: Intent?): RawExternalResult? {
        if (intent == null) return null
        val extras = intent.extras ?: return null
        @Suppress("DEPRECATION")
        val rawPos = extras.get("position")
        @Suppress("DEPRECATION")
        val rawDur = extras.get("duration")
        val token = intent.getStringExtra("bvid")
        val paused = intent.getBooleanExtra("paused", false)
        return extractResultFromValues(rawPos, rawDur, token, paused)
    }

    internal fun isDuplicateResult(
        prevKey: String,
        prevElapsedMs: Long,
        key: String,
        nowElapsedMs: Long,
        windowMs: Long = 450L,
    ): Boolean = key == prevKey && (nowElapsedMs - prevElapsedMs) in 0L..windowMs

    internal fun shouldDeliverBroadcast(session: ExternalSessionRecord?, raw: RawExternalResult?): Boolean {
        if (session == null || raw == null) return false
        val token = raw.token ?: return false
        return token == session.token
    }

    fun handleAoLeiBroadcast(
        context: Context,
        intent: Intent?,
        pendingResult: BroadcastReceiver.PendingResult? = null,
    ) {
        val raw = extractResult(intent)
        val session = readSession(context)
        if (!shouldDeliverBroadcast(session, raw) || raw == null || session == null) {
            pendingResult?.finish()
            return
        }
        processProgress(context, session, raw, pendingResult)
    }

    fun handleActivityResult(context: Context, data: Intent?) {
        val raw = extractResult(data) ?: return
        val session = readSession(context) ?: return
        if (!raw.token.isNullOrBlank() && raw.token != session.token) return
        processProgress(context, session, raw, pendingResult = null)
    }

    private fun processProgress(
        context: Context,
        session: ExternalSessionRecord,
        raw: RawExternalResult,
        pendingResult: BroadcastReceiver.PendingResult?,
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val dedupKey = "${session.token}:${raw.positionMs}:${raw.durationMs}:${raw.paused}"
        val watchedWallMs: Long
        synchronized(stateLock) {
            if (isDuplicateResult(lastDedupKey, lastDedupElapsedMs, dedupKey, nowElapsed)) {
                pendingResult?.finish()
                return
            }
            lastDedupKey = dedupKey
            lastDedupElapsedMs = nowElapsed
            val baseline = if (lastRecordedWallAtMs > 0L) lastRecordedWallAtMs else session.startedAtMs
            watchedWallMs = if (baseline in 1L until nowWall) {
                (nowWall - baseline).coerceAtMost(4L * 60L * 60L * 1000L)
            } else {
                0L
            }
            lastRecordedWallAtMs = nowWall
        }

        val resolved = resolveTimelineProgress(session, raw.positionMs, raw.durationMs)
        val event = ExternalPlaybackProgress(
            token = session.token,
            seriesId = session.seriesId,
            episodeId = resolved.activeEpisodeId,
            episodeIndex = resolved.activeEpisodeIndex,
            positionMs = resolved.activePositionMs,
            durationMs = resolved.activeDurationMs,
            paused = raw.paused,
            completed = resolved.activeCompleted,
            watchedWallMs = watchedWallMs,
            seq = nowElapsed,
            batchCompleted = resolved.batchCompleted,
            completedEpisodes = resolved.completedEpisodes,
            lastBatchEpisodeId = resolved.lastBatchEpisodeId,
            lastBatchEpisodeIndex = resolved.lastBatchEpisodeIndex,
        )

        synchronized(stateLock) {
            pendingForResume = event
        }
        mutableProgress.tryEmit(event)

        if (pendingResult == null) {
            persistenceExecutor.execute {
                persistFallback(context.applicationContext, session, event)
            }
            return
        }

        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.postDelayed(finishOnce, 7_500L)
        persistenceExecutor.execute {
            try {
                persistFallback(context.applicationContext, session, event)
            } finally {
                mainHandler.removeCallbacksAndMessages(null)
                finishOnce()
            }
        }
    }

    internal fun resumePrefsKey(owner: String?, seriesId: String): String =
        if (owner == null) seriesId else "account.${owner.length}.$owner.$seriesId"

    private fun persistFallback(
        appContext: Context,
        session: ExternalSessionRecord,
        event: ExternalPlaybackProgress,
    ) {
        val key = resumePrefsKey(session.historyOwner, session.seriesId)
        val themePrefs = appContext.getSharedPreferences(ThemePreferences.FILE, Context.MODE_PRIVATE)
        val editor = themePrefs.edit()
        for (doneEp in event.completedEpisodes) {
            editor.putLong("$key.${doneEp.episodeId}.position", 0L)
        }
        val resumePos = if (event.completed) 0L else event.positionMs.coerceAtLeast(0L)
        editor.putLong("$key.${event.episodeId}.position", resumePos)
            .putString("$key.episode", event.episodeId)
            .putInt("$key.index", event.episodeIndex)
            .apply()

        val card = DramaCard(
            id = session.seriesId,
            title = session.dramaTitle.ifBlank { "未命名短剧" },
            cover = session.dramaCover,
            episodeCount = session.episodeCount,
            summary = session.summary,
        )
        val store = LibraryStore(appContext).forHistoryOwner(session.historyOwner)
        for (doneEp in event.completedEpisodes) {
            if (doneEp.episodeId == event.episodeId) continue
            store.updatePosition(card, doneEp.episodeId, doneEp.episodeIndex, doneEp.durationMs, completed = true)
        }
        val existing = store.state.value.history.firstOrNull { it.card.id == session.seriesId }
        if (existing == null || existing.episodeId != event.episodeId) {
            store.recordPlayback(card, event.episodeId, event.episodeIndex, resumePos)
        }
        store.updatePosition(card, event.episodeId, event.episodeIndex, event.positionMs, event.completed)
    }
}
