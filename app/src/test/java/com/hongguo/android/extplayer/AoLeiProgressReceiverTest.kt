package com.hongguo.android.extplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AoLeiProgressReceiverTest {
    private val activeSession = ExternalSessionRecord(
        token = "session-token-1",
        seriesId = "series-1",
        episodeId = "ep-1",
        episodeIndex = 1,
        dramaTitle = "测试短剧",
        dramaCover = "https://example.com/cover.jpg",
        episodeCount = 60,
        summary = "简介",
        historyOwner = null,
        startedAtMs = 1_000_000L,
    )

    @Test
    fun extractResultSupportsIntLongAndRejectsInvalidPositions() {
        val fromInt = ExternalPlaybackSession.extractResultFromValues(
            rawPosition = 12_345,
            rawDuration = 90_000,
            token = "session-token-1",
            paused = true,
        )
        assertNotNull(fromInt)
        assertEquals(12_345L, fromInt!!.positionMs)
        assertEquals(90_000L, fromInt.durationMs)
        assertTrue(fromInt.paused)

        val fromLong = ExternalPlaybackSession.extractResultFromValues(
            rawPosition = 45_000L,
            rawDuration = null,
            token = null,
            paused = false,
        )
        assertNotNull(fromLong)
        assertEquals(45_000L, fromLong!!.positionMs)
        assertEquals(-1L, fromLong.durationMs)
        assertFalse(fromLong.paused)

        assertNull(ExternalPlaybackSession.extractResultFromValues(-1L, 90_000L, "tok", false))
        assertNull(ExternalPlaybackSession.extractResultFromValues(null, 90_000L, "tok", false))
        assertNull(ExternalPlaybackSession.extractResultFromValues("1234", 90_000L, "tok", false))
    }

    @Test
    fun broadcastDeliveryRequiresMatchingSessionToken() {
        val valid = RawExternalResult("session-token-1", 10_000L, 60_000L, false)
        val wrong = RawExternalResult("other-token", 10_000L, 60_000L, false)
        val missing = RawExternalResult(null, 10_000L, 60_000L, false)

        assertTrue(ExternalPlaybackSession.shouldDeliverBroadcast(activeSession, valid))
        assertFalse(ExternalPlaybackSession.shouldDeliverBroadcast(activeSession, wrong))
        assertFalse(ExternalPlaybackSession.shouldDeliverBroadcast(activeSession, missing))
        assertFalse(ExternalPlaybackSession.shouldDeliverBroadcast(null, valid))
    }

    @Test
    fun completionThresholdAndDeduplicationBehaveAccurately() {
        assertFalse(ExternalPlaybackSession.isCompleted(50_000L, 0L))
        assertFalse(ExternalPlaybackSession.isCompleted(94_000L, 100_000L))
        assertTrue(ExternalPlaybackSession.isCompleted(95_000L, 100_000L))
        assertTrue(ExternalPlaybackSession.isCompleted(28_000L, 30_000L)) // within last 3 seconds

        assertTrue(ExternalPlaybackSession.isDuplicateResult("k1", 1000L, "k1", 1200L))
        assertFalse(ExternalPlaybackSession.isDuplicateResult("k1", 1000L, "k1", 1600L))
        assertFalse(ExternalPlaybackSession.isDuplicateResult("k1", 1000L, "k2", 1100L))

        assertEquals("s1", ExternalPlaybackSession.resumePrefsKey(null, "s1"))
        assertEquals("account.3.u42.s1", ExternalPlaybackSession.resumePrefsKey("u42", "s1"))
    }

    @Test
    fun resolveTimelineProgressSplitsMultiEpisodeBatchAccurately() {
        val batchSession = activeSession.copy(
            batchEpisodes = listOf(
                ExternalBatchEpisode("ep-1", 1, 60_000L, 60_000L),
                ExternalBatchEpisode("ep-2", 2, 60_000L, 60_000L),
                ExternalBatchEpisode("ep-3", 3, 60_000L, 60_000L),
            ),
        )

        // Exited mid-episode 2 at 25s (total timeline 85s / 180s)
        val midEp2 = ExternalPlaybackSession.resolveTimelineProgress(batchSession, 85_000L, 180_000L)
        assertEquals("ep-2", midEp2.activeEpisodeId)
        assertEquals(2, midEp2.activeEpisodeIndex)
        assertEquals(25_000L, midEp2.activePositionMs)
        assertFalse(midEp2.activeCompleted)
        assertFalse(midEp2.batchCompleted)
        assertEquals(listOf("ep-1"), midEp2.completedEpisodes.map { it.episodeId })

        // Exited near end of episode 2 (58.5s in ep-2 => ep-1 and ep-2 done, batch not yet done)
        val endEp2 = ExternalPlaybackSession.resolveTimelineProgress(batchSession, 118_500L, 180_000L)
        assertEquals("ep-2", endEp2.activeEpisodeId)
        assertTrue(endEp2.activeCompleted)
        assertFalse(endEp2.batchCompleted)
        assertEquals(listOf("ep-1", "ep-2"), endEp2.completedEpisodes.map { it.episodeId })

        // Reached end of full batch (177s / 180s => all 3 episodes done, triggers auto-next batch)
        val fullBatch = ExternalPlaybackSession.resolveTimelineProgress(batchSession, 177_000L, 180_000L)
        assertTrue(fullBatch.activeCompleted)
        assertTrue(fullBatch.batchCompleted)
        assertEquals("ep-3", fullBatch.lastBatchEpisodeId)
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), fullBatch.completedEpisodes.map { it.episodeId })

        // Ignore per-segment reportedDuration (e.g., 60s) when timeline position is 85s
        val badPerSegDur = ExternalPlaybackSession.resolveTimelineProgress(batchSession, 85_000L, 60_000L)
        assertFalse(badPerSegDur.batchCompleted)
        assertEquals("ep-2", badPerSegDur.activeEpisodeId)
        assertEquals(25_000L, badPerSegDur.activePositionMs)

        // Batch JSON serialization roundtrip
        val encoded = ExternalPlaybackSession.encodeBatchJson(batchSession.batchEpisodes)
        assertEquals(batchSession.batchEpisodes, ExternalPlaybackSession.decodeBatchJson(encoded))
    }
}
