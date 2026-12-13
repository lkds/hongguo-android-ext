package com.hongguo.android.extplayer

import android.os.Build
import com.hongguo.android.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPlayerLauncherTest {
    @Test
    fun buildLaunchSpecTargetsAoLeiProWithExpectedPayloadAndDanmaku() {
        val spec = ExternalPlayerLauncher.buildLaunchSpec(
            packageName = "com.hongguo.android.ext",
            videoUrl = "http://127.0.0.1:45678/media/tok123/episode.mp4",
            title = "测试短剧 第3集",
            positionMs = 42_500L,
            sessionToken = "tok123",
            danmakuUrl = "http://127.0.0.1:45678/danmaku/tok123.xml",
            targetPackage = ExternalPlayerPrefs.AOLEI_PRO_PKG,
        )
        assertNull(spec.errorMessage)
        assertEquals("video/*", spec.mimeType)
        assertEquals("测试短剧 第3集", spec.title)
        assertEquals(42_500, spec.positionMs)
        assertEquals("tok123", spec.sessionToken)
        assertEquals("com.hongguo.android.ext", spec.callerPackage)
        assertEquals("http://127.0.0.1:45678/danmaku/tok123.xml", spec.danmakuUrl)
        assertTrue(spec.useExplicitAoLeiComponent)
        assertFalse(spec.useChooser)
    }

    @Test
    fun buildLaunchSpecRejectsStandardAoLeiAndBlankUrl() {
        val stdSpec = ExternalPlayerLauncher.buildLaunchSpec(
            packageName = "com.hongguo.android.ext",
            videoUrl = "http://127.0.0.1:45678/media/tok123/episode.mp4",
            title = "测试短剧 第1集",
            positionMs = 0L,
            sessionToken = "tok123",
            danmakuUrl = null,
            targetPackage = ExternalPlayerPrefs.AOLEI_STD_PKG,
        )
        assertNotNull(stdSpec.errorMessage)
        assertTrue(stdSpec.errorMessage!!.contains("AoLei"))

        val blankUrlSpec = ExternalPlayerLauncher.buildLaunchSpec(
            packageName = "com.hongguo.android.ext",
            videoUrl = "   ",
            title = "测试短剧",
            positionMs = -500L,
            sessionToken = "tok123",
            danmakuUrl = " ",
            targetPackage = ExternalPlayerPrefs.AOLEI_PRO_PKG,
        )
        assertNotNull(blankUrlSpec.errorMessage)
        assertEquals(0, blankUrlSpec.positionMs)
        assertNull(blankUrlSpec.danmakuUrl)
    }

    @Test
    fun buildLaunchSpecChooserExcludesAoLeiStandardOnAndroid10Plus() {
        val spec = ExternalPlayerLauncher.buildLaunchSpec(
            packageName = "com.hongguo.android.ext",
            videoUrl = "http://127.0.0.1:45678/media/tok123/episode.mp4",
            title = "剧名",
            positionMs = Long.MAX_VALUE,
            sessionToken = "tok123",
            danmakuUrl = null,
            targetPackage = ExternalPlayerPrefs.TARGET_ASK,
            sdkInt = Build.VERSION_CODES.Q,
        )
        assertNull(spec.errorMessage)
        assertTrue(spec.useChooser)
        assertTrue(spec.excludeAoLeiStd)
        assertEquals(Int.MAX_VALUE, spec.positionMs)

        val forced = ExternalPlayerLauncher.buildLaunchSpec(
            packageName = "com.hongguo.android.ext",
            videoUrl = "http://127.0.0.1:45678/media/tok123/episode.mp4",
            title = "剧名",
            positionMs = 1000L,
            sessionToken = "tok123",
            danmakuUrl = null,
            targetPackage = ExternalPlayerPrefs.AOLEI_PRO_PKG,
            forceChooser = true,
            sdkInt = Build.VERSION_CODES.P,
        )
        assertTrue(forced.useChooser)
        assertFalse(forced.excludeAoLeiStd)
    }

    @Test
    fun playerRankingPlacesAoLeiProFirstThenVrAndMediaPlayers() {
        val sorted = ExternalPlayerPrefs.sortPlayers(
            listOf(
                ExternalPlayerOption("com.android.browser", "Browser"),
                ExternalPlayerOption("org.videolan.vlc", "VLC"),
                ExternalPlayerOption("com.pili.vrplayer", "AoLei 播放器 Pro"),
                ExternalPlayerOption("com.aolei.vrplayer", "AoLei Alt"),
                ExternalPlayerOption("xyz.skybox.player", "SKYBOX VR"),
            )
        )
        assertEquals(
            listOf(
                "com.pili.vrplayer",
                "com.aolei.vrplayer",
                "xyz.skybox.player",
                "org.videolan.vlc",
                ExternalPlayerOption("com.android.browser", "Browser"),
            ),
            sorted.map { it.target },
        )
    }

    @Test
    fun batchSliceTitleAndDanmakuSpecsHandleMultiEpisodeStitching() {
        val episodes = (1..15).map { idx ->
            Episode("vid-$idx", idx, "第${idx}集", durationMs = 60_000L)
        }
        val slice1 = ExternalPlayerLauncher.computeBatchSlice(episodes, 0, 1)
        assertEquals(listOf("vid-1"), slice1.map { it.id })
        assertEquals("测试短剧 第1集 [1080p]", ExternalPlayerLauncher.formatExternalTitle("测试短剧", slice1, "1080p"))

        val slice10 = ExternalPlayerLauncher.computeBatchSlice(episodes, 2, 10)
        assertEquals(10, slice10.size)
        assertEquals(3, slice10.first().index)
        assertEquals(12, slice10.last().index)
        assertEquals("测试短剧 第3-12集 [1080p]", ExternalPlayerLauncher.formatExternalTitle("测试短剧", slice10, "1080p"))

        val sliceTail = ExternalPlayerLauncher.computeBatchSlice(episodes, 12, ExternalPlayerPrefs.BATCH_ALL)
        assertEquals(listOf(13, 14, 15), sliceTail.map { it.index })

        val specs = ExternalPlayerLauncher.buildDanmakuSpecs(sliceTail, listOf(50_000L, 65_000L, 70_000L))
        assertEquals(listOf(0L, 50_000L, 115_000L), specs.map { it.offsetInBatchMs })
    }
}
