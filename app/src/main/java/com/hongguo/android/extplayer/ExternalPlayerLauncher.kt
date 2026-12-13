// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.ActivityNotFoundException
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
        }

        if (spec.useChooser) {
            val chooser = Intent.createChooser(baseIntent, "选择外部播放器").apply {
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
        val cfg = ExternalPlayerPrefs.readConfig(context)
        val selectedTarget = targetOverride ?: cfg.targetPackage
        if (selectedTarget == ExternalPlayerPrefs.TARGET_INTERNAL && !forceChooser) {
            return ExternalLaunchOutcome(ok = false, errorMessage = "当前已选择红果内置播放器")
        }
        if (selectedTarget == ExternalPlayerPrefs.AOLEI_STD_PKG) {
            return ExternalLaunchOutcome(ok = false, errorMessage = "仅支持跳转 AoLei 播放器 Pro，不支持普通版")
        }

        val danmakuProvider: (() -> String)? = if (cfg.passDanmaku) {
            { HongguoDanmakuXml.fetchXml(detail.id, episode.id) }
        } else {
            null
        }
        val hosted = try {
            ExternalMediaProxyServer.host(context, preparedVideo, danmakuProvider = danmakuProvider)
        } catch (ex: Throwable) {
            return ExternalLaunchOutcome(
                ok = false,
                errorMessage = "启动本地代理失败：${ex.message ?: "未知错误"}",
            )
        }

        val fullTitle = "${detail.title} 第${episode.index}集"
        val resolved = buildLaunchIntent(
            packageName = context.packageName,
            pm = context.packageManager,
            videoUrl = hosted.videoUrl,
            title = fullTitle,
            positionMs = positionMs,
            sessionToken = hosted.token,
            danmakuUrl = hosted.danmakuUrl,
            targetPackage = selectedTarget,
            forceChooser = forceChooser,
        )
        val launchIntent = resolved.intent
        if (launchIntent == null) {
            return ExternalLaunchOutcome(
                ok = false,
                errorMessage = resolved.errorMessage ?: "无法创建外播请求",
            )
        }

        val session = ExternalSessionRecord(
            token = hosted.token,
            seriesId = detail.id,
            episodeId = episode.id,
            episodeIndex = episode.index,
            dramaTitle = detail.title,
            dramaCover = detail.cover.ifBlank { card.cover },
            episodeCount = detail.episodes.size.coerceAtLeast(card.episodeCount),
            summary = detail.summary.ifBlank { card.summary },
            historyOwner = historyOwner,
            startedAtMs = System.currentTimeMillis(),
        )
        ExternalPlaybackSession.saveSession(context, session)
        BackgroundPlaybackService.stop()
        ExternalProxyService.start(context, detail.title, "第 ${episode.index} 集")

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
            ExternalProxyService.stop(context)
            ExternalLaunchOutcome(ok = false, errorMessage = "未找到可用的外部播放器")
        } catch (sec: SecurityException) {
            ExternalPlaybackSession.clearSessionIfTokenMatches(context, hosted.token)
            ExternalProxyService.stop(context)
            ExternalLaunchOutcome(ok = false, errorMessage = "系统拒绝打开外部播放器：${sec.message ?: "权限受限"}")
        } catch (ex: Throwable) {
            if (!launched.get()) {
                ExternalPlaybackSession.clearSessionIfTokenMatches(context, hosted.token)
                ExternalProxyService.stop(context)
            }
            ExternalLaunchOutcome(ok = false, errorMessage = "启动外部播放器失败：${ex.message ?: "未知错误"}")
        }
    }
}
