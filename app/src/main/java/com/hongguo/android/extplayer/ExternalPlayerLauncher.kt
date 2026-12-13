// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.hongguo.android.BackgroundPlaybackService
import com.hongguo.android.DramaCard
import com.hongguo.android.DramaDetail
import com.hongguo.android.Episode
import com.hongguo.android.PreparedVideo
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

data class LaunchSpec(
    val videoUrl: String,
    val mimeType: String = "video/*",
    val title: String,
    val positionMs: Int,
    val sessionToken: String,
    val callerPackage: String,
    val danmakuUrl: String?,
    val targetPackage: String,
    val useExplicitAoLeiComponent: Boolean = false,
    val useChooser: Boolean = false,
    val excludeAoLeiStd: Boolean = false,
    val errorMessage: String? = null,
)

data class LaunchIntentResult(
    val intent: Intent?,
    val targetPackage: String,
    val errorMessage: String? = null,
)

data class ExternalLaunchOutcome(
    val ok: Boolean,
    val targetLabel: String = "",
    val errorMessage: String? = null,
)

internal object ExternalPlayerLauncher {
    internal fun computeBatchSlice(
        episodes: List<Episode>,
        startPosition: Int,
        configuredBatchSize: Int,
    ): List<Episode> {
        if (episodes.isEmpty()) return emptyList()
        val safeStart = startPosition.coerceIn(0, episodes.lastIndex)
        val count = when (configuredBatchSize) {
            ExternalPlayerPrefs.BATCH_ALL -> ExternalPlayerPrefs.MAX_BATCH_EPISODES
            in 1..ExternalPlayerPrefs.MAX_BATCH_EPISODES -> configuredBatchSize
            else -> ExternalPlayerPrefs.DEFAULT_BATCH_SIZE
        }
        val endExclusive = minOf(episodes.size, safeStart + count)
        return episodes.subList(safeStart, endExclusive)
    }

    internal fun formatExternalTitle(
        dramaTitle: String,
        episodes: List<Episode>,
        qualityLabel: String = "",
    ): String {
        val cleanTitle = dramaTitle.trim().ifBlank { "红果短剧" }
        val epRange = when {
            episodes.isEmpty() -> ""
            episodes.size == 1 -> "第${episodes.first().index}集"
            else -> "第${episodes.first().index}-${episodes.last().index}集"
        }
        val base = if (epRange.isNotEmpty()) "$cleanTitle $epRange" else cleanTitle
        val q = qualityLabel.trim()
        return if (q.isNotEmpty()) "$base [$q]" else base
    }

    internal fun buildDanmakuSpecs(
        episodes: List<Episode>,
        declaredDurationsMs: List<Long>,
    ): List<DanmakuEpisodeSpec> {
        val out = ArrayList<DanmakuEpisodeSpec>(episodes.size)
        var offsetMs = 0L
        episodes.forEachIndexed { idx, ep ->
            val dur = declaredDurationsMs.getOrNull(idx)?.takeIf { it > 0L }
                ?: ep.durationMs.takeIf { it > 0L }
                ?: 90_000L
            out.add(DanmakuEpisodeSpec(episodeId = ep.id, durationMs = dur, offsetInBatchMs = offsetMs))
            offsetMs += dur
        }
        return out
    }

    internal fun buildLaunchSpec(
        packageName: String,
        videoUrl: String,
        title: String,
        positionMs: Long,
        sessionToken: String,
        danmakuUrl: String?,
        targetPackage: String,
        forceChooser: Boolean = false,
        aoLeiProAvailable: Boolean = true,
        targetInstalled: Boolean = true,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): LaunchSpec {
        val effectiveTarget = if (forceChooser) ExternalPlayerPrefs.TARGET_ASK else targetPackage.trim()
        val safePos = positionMs.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val cleanDanmaku = danmakuUrl?.takeIf { it.isNotBlank() }
        if (videoUrl.isBlank()) {
            return LaunchSpec(
                videoUrl = videoUrl,
                title = title,
                positionMs = safePos,
                sessionToken = sessionToken,
                callerPackage = packageName,
                danmakuUrl = cleanDanmaku,
                targetPackage = effectiveTarget,
                errorMessage = "未获取到可外播的视频地址",
            )
        }
        if (effectiveTarget == ExternalPlayerPrefs.AOLEI_STD_PKG) {
            return LaunchSpec(
                videoUrl = videoUrl,
                title = title,
                positionMs = safePos,
                sessionToken = sessionToken,
                callerPackage = packageName,
                danmakuUrl = cleanDanmaku,
                targetPackage = effectiveTarget,
                errorMessage = "仅支持跳转 AoLei 播放器 Pro，不支持普通版",
            )
        }
        if (effectiveTarget.isEmpty()) {
            return LaunchSpec(
                videoUrl = videoUrl,
                title = title,
                positionMs = safePos,
                sessionToken = sessionToken,
                callerPackage = packageName,
                danmakuUrl = cleanDanmaku,
                targetPackage = effectiveTarget,
                useChooser = true,
                excludeAoLeiStd = sdkInt >= Build.VERSION_CODES.Q,
            )
        }
        if (effectiveTarget == ExternalPlayerPrefs.AOLEI_PRO_PKG) {
            if (!aoLeiProAvailable) {
                return LaunchSpec(
                    videoUrl = videoUrl,
                    title = title,
                    positionMs = safePos,
                    sessionToken = sessionToken,
                    callerPackage = packageName,
                    danmakuUrl = cleanDanmaku,
                    targetPackage = effectiveTarget,
                    errorMessage = "未安装 AoLei 播放器 Pro",
                )
            }
            return LaunchSpec(
                videoUrl = videoUrl,
                title = title,
                positionMs = safePos,
                sessionToken = sessionToken,
                callerPackage = packageName,
                danmakuUrl = cleanDanmaku,
                targetPackage = effectiveTarget,
                useExplicitAoLeiComponent = true,
            )
        }
        if (!targetInstalled) {
            return LaunchSpec(
                videoUrl = videoUrl,
                title = title,
                positionMs = safePos,
                sessionToken = sessionToken,
                callerPackage = packageName,
                danmakuUrl = cleanDanmaku,
                targetPackage = effectiveTarget,
                errorMessage = "未安装所选外部播放器",
            )
        }
        return LaunchSpec(
            videoUrl = videoUrl,
            title = title,
            positionMs = safePos,
            sessionToken = sessionToken,
            callerPackage = packageName,
            danmakuUrl = cleanDanmaku,
            targetPackage = effectiveTarget,
        )
    }

    @Suppress("DEPRECATION")
    internal fun buildLaunchIntent(
        packageName: String,
        pm: PackageManager,
        videoUrl: String,
        title: String,
        positionMs: Long,
        sessionToken: String,
        danmakuUrl: String?,
        targetPackage: String,
        forceChooser: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): LaunchIntentResult {
        val trimmedTarget = targetPackage.trim()
        val proComp = if (trimmedTarget == ExternalPlayerPrefs.AOLEI_PRO_PKG) {
            ExternalPlayerPrefs.proActivity(pm)
        } else null
        val aoLeiProAvailable = proComp != null ||
            ExternalPlayerPrefs.isPackageInstalled(pm, ExternalPlayerPrefs.AOLEI_PRO_PKG)
        val targetInstalled = trimmedTarget.isEmpty() ||
            ExternalPlayerPrefs.isPackageInstalled(pm, trimmedTarget)
        val spec = buildLaunchSpec(
            packageName = packageName,
            videoUrl = videoUrl,
            title = title,
            positionMs = positionMs,
            sessionToken = sessionToken,
            danmakuUrl = danmakuUrl,
            targetPackage = trimmedTarget,
            forceChooser = forceChooser,
            aoLeiProAvailable = aoLeiProAvailable,
            targetInstalled = targetInstalled,
            sdkInt = sdkInt,
        )
        if (spec.errorMessage != null) {
            return LaunchIntentResult(null, spec.targetPackage, spec.errorMessage)
        }

        val dmUri = spec.danmakuUrl?.let { raw ->
            if (raw.startsWith("content://", ignoreCase = true)) Uri.parse(raw) else null
        }

        val baseIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(spec.videoUrl), spec.mimeType)
            if (spec.title.isNotBlank()) {
                putExtra("title", spec.title)
                putExtra(Intent.EXTRA_TITLE, spec.title)
            }
            putExtra("position", spec.positionMs)
            putExtra("return_result", true)
            putExtra("caller_package", spec.callerPackage)
            if (spec.sessionToken.isNotBlank()) {
                putExtra("bvid", spec.sessionToken)
            }
            if (!spec.danmakuUrl.isNullOrBlank()) {
                putExtra("danmaku_uri", spec.danmakuUrl)
            }
            if (dmUri != null) {
                clipData = ClipData.newRawUri("danmaku", dmUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        if (spec.useChooser) {
            val chooser = Intent.createChooser(baseIntent, "选择外部播放器").apply {
                if (dmUri != null) {
                    clipData = ClipData.newRawUri("danmaku", dmUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (spec.excludeAoLeiStd) {
                    putExtra(
                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                        arrayOf(
                            ComponentName(
                                ExternalPlayerPrefs.AOLEI_STD_PKG,
                                ExternalPlayerPrefs.AOLEI_PRO_ACTIVITY,
                            )
                        ),
                    )
                }
            }
            return LaunchIntentResult(chooser, spec.targetPackage, null)
        }

        if (spec.useExplicitAoLeiComponent && proComp != null) {
            baseIntent.component = proComp
            return LaunchIntentResult(baseIntent, spec.targetPackage, null)
        }

        baseIntent.setPackage(spec.targetPackage)
        if (pm.resolveActivity(baseIntent, 0) == null) {
            val probe = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("file:///sdcard/video.mp4"), spec.mimeType)
                setPackage(spec.targetPackage)
            }
            val ri = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
                ?: pm.resolveActivity(probe, 0)
            if (ri?.activityInfo != null) {
                baseIntent.setPackage(null)
                baseIntent.component = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
            }
        }
        return LaunchIntentResult(baseIntent, spec.targetPackage, null)
    }

    fun launchPreparedVideo(
        context: Context,
        card: DramaCard,
        detail: DramaDetail,
        episode: Episode,
        preparedVideo: PreparedVideo,
        positionMs: Long,
        historyOwner: String?,
        targetOverride: String? = null,
        forceChooser: Boolean = false,
        launchWithResult: ((Intent) -> Unit)? = null,
    ): ExternalLaunchOutcome {
        val epPos = detail.episodes.indexOfFirst { it.id == episode.id }.takeIf { it >= 0 } ?: 0
        return launchPreparedBatch(
            context = context,
            card = card,
            detail = detail,
            startPosition = epPos,
            initialEpisode = episode,
            initialVideo = preparedVideo,
            positionMs = positionMs,
            historyOwner = historyOwner,
            episodeOpener = { _, ep ->
                throw IllegalStateException("Episode ${ep.index} opener not configured")
            },
            danmakuFuture = null,
            prefetchedContentDanmakuUri = null,
            prefetchedDanmakuCount = -1,
            targetOverride = targetOverride,
            forceChooser = forceChooser,
            launchWithResult = launchWithResult,
        )
    }

    fun launchPreparedBatch(
        context: Context,
        card: DramaCard,
        detail: DramaDetail,
        startPosition: Int,
        initialEpisode: Episode,
        initialVideo: PreparedVideo,
        positionMs: Long,
        historyOwner: String?,
        episodeOpener: (Int, Episode) -> SeekableMediaSource,
        danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
        prefetchedContentDanmakuUri: Uri? = null,
        prefetchedDanmakuCount: Int = -1,
        targetOverride: String? = null,
        forceChooser: Boolean = false,
        launchWithResult: ((Intent) -> Unit)? = null,
    ): ExternalLaunchOutcome {
        val cfg = ExternalPlayerPrefs.readConfig(context)
        val selectedTarget = targetOverride ?: cfg.targetPackage
        if (selectedTarget == ExternalPlayerPrefs.TARGET_INTERNAL && !forceChooser) {
            return ExternalLaunchOutcome(ok = false, errorMessage = "当前已选择红果内置播放器")
        }
        if (selectedTarget == ExternalPlayerPrefs.AOLEI_STD_PKG) {
            return ExternalLaunchOutcome(ok = false, errorMessage = "仅支持跳转 AoLei 播放器 Pro，不支持普通版")
        }

        val batchEpisodes = computeBatchSlice(detail.episodes, startPosition, cfg.batchSize)
            .takeIf { it.isNotEmpty() && it.first().id == initialEpisode.id }
            ?: listOf(initialEpisode)
        val isPlaylist = batchEpisodes.size > 1
        val qualityLabel = initialVideo.qualityLabel.trim()

        val initialSource = try {
            ExternalMediaProxyServer.createSource(context, initialVideo)
        } catch (ex: Throwable) {
            return ExternalLaunchOutcome(ok = false, errorMessage = "读取媒体源失败：${ex.message ?: "未知错误"}")
        }

        val firstActualDuration = Mp4IndexParser.extractDurationMs(initialSource)
        val initialDurations = batchEpisodes.mapIndexed { idx, ep ->
            if (idx == 0 && firstActualDuration > 0L) firstActualDuration
            else ep.durationMs.takeIf { it > 0L } ?: 90_000L
        }

        val danmakuSpecs = buildDanmakuSpecs(batchEpisodes, initialDurations)
        val danmakuProvider: (() -> DanmakuFetchResult)? = if (cfg.passDanmaku) {
            { HongguoDanmakuXml.fetchBatch(detail.id, danmakuSpecs) }
        } else null

        val sessionTokenRef = arrayOfNulls<String>(1)
        val hosted = try {
            if (isPlaylist) {
                val entries = batchEpisodes.mapIndexed { idx, ep ->
                    PlaylistEpisodeEntry(
                        episode = ep,
                        declaredDurationMs = initialDurations[idx],
                        initialSource = if (idx == 0) initialSource else null,
                    )
                }
                ExternalMediaProxyServer.hostPlaylist(
                    context = context,
                    episodes = entries,
                    episodeOpener = episodeOpener,
                    onEpisodeDurationResolved = { idx, actualMs ->
                        val tok = sessionTokenRef[0] ?: return@hostPlaylist
                        ExternalPlaybackSession.updateBatchEpisodeDuration(context, tok, idx, actualMs)
                    },
                    onEpisodeStarted = { _, ep ->
                        val suffix = if (qualityLabel.isNotEmpty()) " · $qualityLabel" else ""
                        ExternalProxyService.updateSubtitle(
                            context,
                            detail.title,
                            "第 ${ep.index} 集（${batchEpisodes.size}集连播）$suffix",
                        )
                    },
                    danmakuProvider = danmakuProvider,
                    danmakuFuture = danmakuFuture,
                    qualityLabel = qualityLabel,
                    danmakuMode = cfg.danmakuMode,
                )
            } else {
                ExternalMediaProxyServer.host(
                    context = context,
                    video = initialVideo,
                    danmakuProvider = danmakuProvider,
                    danmakuFuture = danmakuFuture,
                    qualityLabel = qualityLabel,
                    danmakuMode = cfg.danmakuMode,
                    source = initialSource,
                )
            }
        } catch (ex: Throwable) {
            runCatching { initialSource.close() }
            return ExternalLaunchOutcome(
                ok = false,
                errorMessage = "启动本地代理失败：${ex.message ?: "未知错误"}",
            )
        }
        sessionTokenRef[0] = hosted.token

        val effectiveDanmakuUrl = when {
            !cfg.passDanmaku -> null
            cfg.danmakuMode == ExternalPlayerPrefs.DANMAKU_MODE_CONTENT && prefetchedContentDanmakuUri != null -> {
                if (prefetchedDanmakuCount >= 0) {
                    ExternalMediaProxyServer.recordDanmakuPrepared(prefetchedDanmakuCount, cfg.danmakuMode)
                }
                prefetchedContentDanmakuUri.toString()
            }
            else -> hosted.danmakuUrl
        }

        val fullTitle = formatExternalTitle(detail.title, batchEpisodes, qualityLabel)
        val resolved = buildLaunchIntent(
            packageName = context.packageName,
            pm = context.packageManager,
            videoUrl = hosted.videoUrl,
            title = fullTitle,
            positionMs = positionMs,
            sessionToken = hosted.token,
            danmakuUrl = effectiveDanmakuUrl,
            targetPackage = selectedTarget,
            forceChooser = forceChooser,
        )
        val launchIntent = resolved.intent
        if (launchIntent == null) {
            ExternalMediaProxyServer.stop()
            return ExternalLaunchOutcome(
                ok = false,
                errorMessage = resolved.errorMessage ?: "无法创建外播请求",
            )
        }

        if (prefetchedContentDanmakuUri != null &&
            effectiveDanmakuUrl == prefetchedContentDanmakuUri.toString()
        ) {
            val grantTarget = launchIntent.component?.packageName
                ?: launchIntent.`package`
                ?: resolved.targetPackage.takeIf { it.isNotBlank() }
            if (!grantTarget.isNullOrBlank()) {
                runCatching {
                    context.grantUriPermission(
                        grantTarget,
                        prefetchedContentDanmakuUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
        }

        val sessionBatch = batchEpisodes.mapIndexed { idx, ep ->
            ExternalBatchEpisode(
                episodeId = ep.id,
                episodeIndex = ep.index,
                declaredDurationMs = initialDurations[idx],
                actualDurationMs = if (idx == 0 && firstActualDuration > 0L) firstActualDuration else 0L,
            )
        }
        val session = ExternalSessionRecord(
            token = hosted.token,
            seriesId = detail.id,
            episodeId = initialEpisode.id,
            episodeIndex = initialEpisode.index,
            dramaTitle = detail.title,
            dramaCover = detail.cover.ifBlank { card.cover },
            episodeCount = detail.episodes.size.coerceAtLeast(card.episodeCount),
            summary = detail.summary.ifBlank { card.summary },
            historyOwner = historyOwner,
            startedAtMs = System.currentTimeMillis(),
            batchEpisodes = sessionBatch,
        )
        ExternalPlaybackSession.saveSession(context, session)
        BackgroundPlaybackService.stop()

        val epRangeSub = if (batchEpisodes.size > 1) {
            "第 ${batchEpisodes.first().index}–${batchEpisodes.last().index} 集连播"
        } else {
            "第 ${initialEpisode.index} 集"
        }
        val qualSub = if (qualityLabel.isNotEmpty()) " · $qualityLabel" else ""
        ExternalProxyService.start(context, detail.title, "$epRangeSub$qualSub")

        val launched = AtomicBoolean(false)
        return try {
            if (launchWithResult != null) {
                launchWithResult(launchIntent)
            } else {
                context.startActivity(launchIntent)
            }
            launched.set(true)
            val label = when {
                forceChooser || selectedTarget.isBlank() -> "外部播放器"
                selectedTarget == ExternalPlayerPrefs.AOLEI_PRO_PKG -> ExternalPlayerPrefs.AOLEI_PRO_LABEL
                else -> ExternalPlayerPrefs.loadAppLabel(context.packageManager, selectedTarget, selectedTarget)
            }
            ExternalLaunchOutcome(ok = true, targetLabel = label)
        } catch (_: ActivityNotFoundException) {
            ExternalPlaybackSession.clearSessionIfTokenMatches(context, hosted.token)
            ExternalMediaProxyServer.stop()
            ExternalProxyService.stop(context)
            ExternalLaunchOutcome(ok = false, errorMessage = "未找到可用的外部播放器")
        } catch (sec: SecurityException) {
            ExternalPlaybackSession.clearSessionIfTokenMatches(context, hosted.token)
            ExternalMediaProxyServer.stop()
            ExternalProxyService.stop(context)
            ExternalLaunchOutcome(ok = false, errorMessage = "系统拒绝打开外部播放器：${sec.message ?: "权限受限"}")
        } catch (ex: Throwable) {
            if (!launched.get()) {
                ExternalPlaybackSession.clearSessionIfTokenMatches(context, hosted.token)
                ExternalMediaProxyServer.stop()
                ExternalProxyService.stop(context)
            }
            ExternalLaunchOutcome(ok = false, errorMessage = "启动外部播放器失败：${ex.message ?: "未知错误"}")
        }
    }
}
