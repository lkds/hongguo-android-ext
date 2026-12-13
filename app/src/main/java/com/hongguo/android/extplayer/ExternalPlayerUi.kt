// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hongguo.android.AccentBorder
import com.hongguo.android.AccentInk
import com.hongguo.android.AppIcons
import com.hongguo.android.Canvas
import com.hongguo.android.CardSurface
import com.hongguo.android.Cream
import com.hongguo.android.DramaCard
import com.hongguo.android.DramaDetail
import com.hongguo.android.Episode
import com.hongguo.android.HongguoUiState
import com.hongguo.android.HongguoViewModel
import com.hongguo.android.Ink
import com.hongguo.android.Line
import com.hongguo.android.Muted
import com.hongguo.android.OnOrange
import com.hongguo.android.Orange
import com.hongguo.android.PlaybackQualities
import com.hongguo.android.PreparedVideo
import com.hongguo.android.SoftOrange
import com.hongguo.android.StatusOk
import com.hongguo.android.playbackQualityLabel
import com.hongguo.android.preparationLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal data class ExternalPreparedEpisode(
    val card: DramaCard,
    val detail: DramaDetail,
    val episode: Episode,
    val episodePosition: Int,
    val video: PreparedVideo,
    val resumePositionMs: Long,
    val historyOwner: String?,
    val danmakuFuture: CompletableFuture<DanmakuFetchResult>? = null,
    val contentDanmakuUri: Uri? = null,
    val danmakuCount: Int = -1,
)

internal data class ExternalAutoAdvanceTarget(
    val detail: DramaDetail,
    val episodePosition: Int,
)

internal data class ExternalPickerContext(
    val detail: DramaDetail,
    val episodePosition: Int,
    val preloadedVideo: PreparedVideo? = null,
    val resumePositionMs: Long = 0L,
    val onBeforeLaunch: (() -> Unit)? = null,
)

@Stable
internal class ExternalPlayerHost(
    private val context: Context,
    private val model: HongguoViewModel,
    private val scope: CoroutineScope,
    private val launchWithResult: (Intent) -> Unit,
    private val showMessage: (String) -> Unit,
) {
    var pickerOpen by mutableStateOf(false)
        private set
    var pickerContext by mutableStateOf<ExternalPickerContext?>(null)
        private set
    var config by mutableStateOf(ExternalPlayerPrefs.readConfig(context))
        private set
    var options by mutableStateOf(ExternalPlayerPrefs.choicesForDialog(context))
        private set
    var preparingEpisode by mutableStateOf<Episode?>(null)
        private set
    var preparingBatchLabel by mutableStateOf("")
        private set
    var preparingStage by mutableStateOf("")
        private set
    var configVersion by mutableIntStateOf(0)
        private set
    var pendingAutoAdvance by mutableStateOf<ExternalAutoAdvanceTarget?>(null)
        private set
    var proxyDiagnostics by mutableStateOf(ExternalMediaProxyServer.diagnostics)
        private set

    val modelState: StateFlow<HongguoUiState> get() = model.state

    private var preparingJob: Job? = null

    fun refresh() {
        config = ExternalPlayerPrefs.readConfig(context)
        options = ExternalPlayerPrefs.choicesForDialog(context)
        proxyDiagnostics = ExternalMediaProxyServer.diagnostics
        configVersion++
    }

    fun shouldAutoLaunch(): Boolean {
        refresh()
        return config.autoLaunch && config.targetPackage != ExternalPlayerPrefs.TARGET_INTERNAL
    }

    fun summary(): String {
        val current = config
        val autoText = if (current.autoLaunch && current.targetPackage != ExternalPlayerPrefs.TARGET_INTERNAL) {
            "自动外播已开启"
        } else {
            "自动外播已关闭"
        }
        val batchText = ExternalPlayerPrefs.batchSizeLabel(current.batchSize)
        return "$autoText · ${ExternalPlayerPrefs.targetDisplayLabel(context, current)} · $batchText"
    }

    fun openPicker(
        detail: DramaDetail? = null,
        episodePosition: Int = 0,
        preloadedVideo: PreparedVideo? = null,
        resumePositionMs: Long = 0L,
        onBeforeLaunch: (() -> Unit)? = null,
    ) {
        refresh()
        pickerContext = detail?.let {
            ExternalPickerContext(
                detail = it,
                episodePosition = episodePosition.coerceIn(0, (it.episodes.size - 1).coerceAtLeast(0)),
                preloadedVideo = preloadedVideo,
                resumePositionMs = resumePositionMs,
                onBeforeLaunch = onBeforeLaunch,
            )
        }
        pickerOpen = true
    }

    fun dismissPicker() {
        pickerOpen = false
        pickerContext = null
    }

    fun setAutoLaunch(enabled: Boolean) {
        ExternalPlayerPrefs.setAutoLaunch(context, enabled)
        refresh()
    }

    fun setPassDanmaku(enabled: Boolean) {
        ExternalPlayerPrefs.setPassDanmaku(context, enabled)
        refresh()
    }

    fun setBatchSize(size: Int) {
        ExternalPlayerPrefs.setBatchSize(context, size)
        refresh()
    }

    fun setAutoNextBatch(enabled: Boolean) {
        ExternalPlayerPrefs.setAutoNextBatch(context, enabled)
        refresh()
    }

    fun setDanmakuMode(mode: String) {
        ExternalPlayerPrefs.setDanmakuMode(context, mode)
        refresh()
    }

    fun setPreferredQuality(quality: String) {
        model.setDefaultPlaybackQuality(quality)
    }

    fun selectOption(option: ExternalPlayerOption) {
        if (!option.installed) {
            showMessage("未安装 ${option.label}")
            return
        }
        ExternalPlayerPrefs.setTarget(context, option.target, option.label, userPicked = true)
        refresh()
    }

    fun stopProxyService() {
        ExternalMediaProxyServer.stop()
        ExternalProxyService.stop(context)
        refresh()
        showMessage("已停止外播本地代理服务")
    }

    fun scheduleAutoNext(target: ExternalAutoAdvanceTarget) {
        pendingAutoAdvance = target
    }

    fun consumeAutoNextIfResumed(isResumed: Boolean) {
        if (!isResumed) return
        val target = pendingAutoAdvance ?: return
        pendingAutoAdvance = null
        prepareAndLaunch(target.detail, target.episodePosition)
    }

    fun cancelPreparing() {
        preparingJob?.cancel()
        preparingJob = null
        preparingEpisode = null
        preparingBatchLabel = ""
        preparingStage = ""
        model.syncInternalPlayerIfMismatched()
    }

    private fun batchRangeLabel(detail: DramaDetail, index: Int): String {
        val slice = ExternalPlayerLauncher.computeBatchSlice(detail.episodes, index, config.batchSize)
        return when {
            slice.size > 1 -> "第 ${slice.first().index}–${slice.last().index} 集"
            else -> "第 ${detail.episodes[index].index} 集"
        }
    }

    fun prepareAndLaunch(
        detail: DramaDetail,
        episodePosition: Int,
        targetOverride: String? = null,
        forceChooser: Boolean = false,
    ) {
        refresh()
        val index = episodePosition.coerceIn(0, (detail.episodes.size - 1).coerceAtLeast(0))
        val episode = detail.episodes.getOrNull(index) ?: return
        preparingJob?.cancel()
        preparingEpisode = episode
        preparingBatchLabel = batchRangeLabel(detail, index)
        preparingStage = "resolving"
        preparingJob = scope.launch {
            try {
                val prepared = model.prepareEpisodeForExternal(detail, index) { stage ->
                    preparingStage = stage
                }
                preparingEpisode = null
                preparingBatchLabel = ""
                preparingStage = ""
                launchInternal(prepared, targetOverride = targetOverride, forceChooser = forceChooser)
            } catch (cancelled: CancellationException) {
                preparingEpisode = null
                preparingBatchLabel = ""
                preparingStage = ""
                throw cancelled
            } catch (failure: Exception) {
                preparingEpisode = null
                preparingBatchLabel = ""
                preparingStage = ""
                model.syncInternalPlayerIfMismatched()
                showMessage(model.readableExternalError(failure))
            }
        }
    }

    fun launchPrepared(
        detail: DramaDetail,
        episodePosition: Int,
        preparedVideo: PreparedVideo,
        positionMs: Long,
        targetOverride: String? = null,
        forceChooser: Boolean = false,
        onBeforeLaunch: (() -> Unit)? = null,
    ) {
        refresh()
        val index = episodePosition.coerceIn(0, (detail.episodes.size - 1).coerceAtLeast(0))
        val episode = detail.episodes.getOrNull(index) ?: return
        onBeforeLaunch?.invoke()
        val cfg = config
        val batchSlice = ExternalPlayerLauncher.computeBatchSlice(detail.episodes, index, cfg.batchSize)
        val card = DramaCard(detail.id, detail.title, detail.cover, detail.episodes.size, detail.summary)

        val danmakuFuture: CompletableFuture<DanmakuFetchResult>? = if (cfg.passDanmaku) {
            val specs = ExternalPlayerLauncher.buildDanmakuSpecs(
                batchSlice,
                batchSlice.map { it.durationMs.takeIf { d -> d > 0L } ?: 90_000L },
            )
            CompletableFuture<DanmakuFetchResult>().also { fut ->
                scope.launch(Dispatchers.IO) {
                    val result = runCatching { HongguoDanmakuXml.fetchBatch(detail.id, specs) }
                        .getOrElse { DanmakuFetchResult(HongguoDanmakuXml.emptyXml(), count = 0, succeeded = false) }
                    fut.complete(result)
                }
            }
        } else null

        if (cfg.passDanmaku && cfg.danmakuMode == ExternalPlayerPrefs.DANMAKU_MODE_CONTENT && danmakuFuture != null) {
            preparingJob?.cancel()
            preparingEpisode = episode
            preparingBatchLabel = batchRangeLabel(detail, index)
            preparingStage = "processing"
            preparingJob = scope.launch {
                try {
                    val dmRes = withContext(Dispatchers.IO) {
                        runCatching { danmakuFuture.get(1_600L, TimeUnit.MILLISECONDS) }.getOrNull()
                    }
                    val contentUri = if (dmRes != null && dmRes.succeeded) {
                        val tempToken = "dm_${detail.id}_${episode.index}_${System.currentTimeMillis()}"
                        withContext(Dispatchers.IO) {
                            ExternalDanmakuFileProvider.writeAndBuildUri(context, tempToken, dmRes.xml)
                        }
                    } else null
                    preparingEpisode = null
                    preparingBatchLabel = ""
                    preparingStage = ""
                    val prepared = ExternalPreparedEpisode(
                        card = card,
                        detail = detail,
                        episode = episode,
                        episodePosition = index,
                        video = preparedVideo,
                        resumePositionMs = positionMs.coerceAtLeast(0L),
                        historyOwner = model.currentHistoryOwnerId(),
                        danmakuFuture = danmakuFuture,
                        contentDanmakuUri = contentUri,
                        danmakuCount = dmRes?.count ?: -1,
                    )
                    launchInternal(prepared, targetOverride = targetOverride, forceChooser = forceChooser)
                } catch (cancelled: CancellationException) {
                    preparingEpisode = null
                    preparingBatchLabel = ""
                    preparingStage = ""
                    throw cancelled
                }
            }
            return
        }

        val prepared = ExternalPreparedEpisode(
            card = card,
            detail = detail,
            episode = episode,
            episodePosition = index,
            video = preparedVideo,
            resumePositionMs = positionMs.coerceAtLeast(0L),
            historyOwner = model.currentHistoryOwnerId(),
            danmakuFuture = danmakuFuture,
        )
        launchInternal(prepared, targetOverride = targetOverride, forceChooser = forceChooser)
    }

    fun launchNowFromPicker() {
        val ctx = pickerContext ?: return
        val effectiveTarget = if (config.targetPackage == ExternalPlayerPrefs.TARGET_INTERNAL) {
            ExternalPlayerPrefs.TARGET_ASK
        } else {
            config.targetPackage
        }
        val forceChooser = effectiveTarget.isBlank()
        dismissPicker()
        val ready = ctx.preloadedVideo
        if (ready != null) {
            launchPrepared(
                detail = ctx.detail,
                episodePosition = ctx.episodePosition,
                preparedVideo = ready,
                positionMs = ctx.resumePositionMs,
                targetOverride = effectiveTarget,
                forceChooser = forceChooser,
                onBeforeLaunch = ctx.onBeforeLaunch,
            )
        } else {
            prepareAndLaunch(
                detail = ctx.detail,
                episodePosition = ctx.episodePosition,
                targetOverride = effectiveTarget,
                forceChooser = forceChooser,
            )
        }
    }

    private fun launchInternal(
        prepared: ExternalPreparedEpisode,
        targetOverride: String?,
        forceChooser: Boolean,
    ) {
        val outcome = ExternalPlayerLauncher.launchPreparedBatch(
            context = context,
            card = prepared.card,
            detail = prepared.detail,
            startPosition = prepared.episodePosition,
            initialEpisode = prepared.episode,
            initialVideo = prepared.video,
            positionMs = prepared.resumePositionMs,
            historyOwner = prepared.historyOwner,
            episodeOpener = { _, ep -> model.openExternalEpisodeSource(prepared.detail, ep) },
            danmakuFuture = prepared.danmakuFuture,
            prefetchedContentDanmakuUri = prepared.contentDanmakuUri,
            prefetchedDanmakuCount = prepared.danmakuCount,
            targetOverride = targetOverride,
            forceChooser = forceChooser,
            launchWithResult = launchWithResult,
        )
        if (outcome.ok) {
            model.onExternalPlaybackLaunched(prepared)
            refresh()
        } else {
            model.syncInternalPlayerIfMismatched()
            refresh()
            showMessage(outcome.errorMessage ?: "无法启动外部播放器")
        }
    }
}

internal val LocalExternalPlayerHost = compositionLocalOf<ExternalPlayerHost?> { null }

@Composable
internal fun ExternalPlayerOverlays(host: ExternalPlayerHost) {
    if (host.pickerOpen) {
        ExternalPlayerDialog(host)
    }
    val loadingEpisode = host.preparingEpisode
    if (loadingEpisode != null) {
        ExternalPreparingDialog(
            episode = loadingEpisode,
            batchLabel = host.preparingBatchLabel,
            stage = host.preparingStage,
            onCancel = host::cancelPreparing,
        )
    }
}

@Composable
private fun ExternalPlayerDialog(host: ExternalPlayerHost) {
    val config = host.config
    val options = host.options
    val uiState by host.modelState.collectAsStateWithLifecycle()
    val proxyRunning by ExternalProxyService.isRunning.collectAsStateWithLifecycle()
    val diag = host.proxyDiagnostics
    val pickerContext = host.pickerContext
    val detail = pickerContext?.detail
    val episode = if (pickerContext != null && detail != null) {
        detail.episodes.getOrNull(pickerContext.episodePosition)
    } else null

    Dialog(
        onDismissRequest = host::dismissPicker,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = CardSurface,
            border = BorderStroke(1.dp, Line),
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .testTag("ext_player_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("选择播放器与外播设置", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = host.summary(),
                            color = Muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Cream)
                            .clickable(role = Role.Button, onClick = host::dismissPicker),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(AppIcons.Close, contentDescription = "关闭", tint = Muted, modifier = Modifier.size(16.dp))
                    }
                }

                // Switches card
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Canvas,
                    border = BorderStroke(1.dp, Line),
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { host.setAutoLaunch(!config.autoLaunch) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("点击播放时自动外播", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("开启后在详情页/选集点击即直接跳转外部播放器", color = Muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = config.autoLaunch,
                                onCheckedChange = host::setAutoLaunch,
                                colors = SwitchDefaults.colors(checkedThumbColor = OnOrange, checkedTrackColor = Orange),
                            )
                        }
                        HorizontalDivider(color = Line.copy(alpha = 0.6f), modifier = Modifier.padding(horizontal = 14.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { host.setAutoNextBatch(!config.autoNextBatch) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("播完自动续播下一批", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("外播返回后若本批已看完，自动拉起后续剧集继续播放", color = Muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = config.autoNextBatch,
                                onCheckedChange = host::setAutoNextBatch,
                                colors = SwitchDefaults.colors(checkedThumbColor = OnOrange, checkedTrackColor = Orange),
                            )
                        }
                        HorizontalDivider(color = Line.copy(alpha = 0.6f), modifier = Modifier.padding(horizontal = 14.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { host.setPassDanmaku(!config.passDanmaku) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("外播时传递弹幕", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("自动抓取剧集弹幕并转换为 B 站 XML 供外播器加载", color = Muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = config.passDanmaku,
                                onCheckedChange = host::setPassDanmaku,
                                colors = SwitchDefaults.colors(checkedThumbColor = OnOrange, checkedTrackColor = Orange),
                            )
                        }
                        if (config.passDanmaku) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("弹幕通道", color = Muted, fontSize = 12.sp)
                                listOf(
                                    ExternalPlayerPrefs.DANMAKU_MODE_HTTP to "本地 HTTP",
                                    ExternalPlayerPrefs.DANMAKU_MODE_CONTENT to "文件 URI",
                                ).forEach { (mode, label) ->
                                    val selected = config.danmakuMode == mode
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (selected) SoftOrange else CardSurface)
                                            .border(1.dp, if (selected) AccentBorder else Line, RoundedCornerShape(10.dp))
                                            .clickable { host.setDanmakuMode(mode) }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (selected) Orange else Ink,
                                            fontSize = 11.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Batch stitching selector
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Canvas,
                    border = BorderStroke(1.dp, Line),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("连播拼集模式（虚拟 HLS）", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ExternalPlayerPrefs.BATCH_OPTIONS.forEach { size ->
                                val selected = config.batchSize == size
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) SoftOrange else CardSurface)
                                        .border(1.dp, if (selected) AccentBorder else Line, RoundedCornerShape(12.dp))
                                        .clickable { host.setBatchSize(size) }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                ) {
                                    Text(
                                        text = ExternalPlayerPrefs.batchChipLabel(size),
                                        color = if (selected) Orange else Ink,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        Text(
                            text = "单集直出 MP4；选多集将按需边解密边无损转为虚拟 HLS 连播，换集不重载播放器。",
                            color = Muted,
                            fontSize = 11.sp,
                        )
                    }
                }

                // Resolution selector
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Canvas,
                    border = BorderStroke(1.dp, Line),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("外播默认分辨率", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("", "1080p", "720p", "480p").filter { it in PlaybackQualities }.forEach { quality ->
                                val selected = uiState.playbackQuality == quality
                                val label = if (quality.isEmpty()) "最高(自动)" else playbackQualityLabel(quality)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) SoftOrange else CardSurface)
                                        .border(1.dp, if (selected) AccentBorder else Line, RoundedCornerShape(12.dp))
                                        .clickable { host.setPreferredQuality(quality) }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                ) {
                                    Text(
                                        text = label,
                                        color = if (selected) Orange else Ink,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        Text(
                            text = "「最高(自动)」默认选取设备硬解支持的最高分辨率（如 1080p），标题中会标注实际清晰度。",
                            color = Muted,
                            fontSize = 11.sp,
                        )
                    }
                }

                if (diag.modeLabel.isNotEmpty() || diag.danmakuCount >= 0 || diag.danmakuRequests > 0) {
                    val qText = diag.qualityLabel.ifBlank { "默认最高" }
                    val dmCountText = if (diag.danmakuCount >= 0) "${diag.danmakuCount} 条" else "待请求"
                    val dmModeText = if (diag.danmakuMode == ExternalPlayerPrefs.DANMAKU_MODE_CONTENT) "文件URI" else "HTTP"
                    Text(
                        text = "上次外播状态：$qText · ${diag.modeLabel} · 弹幕($dmModeText) $dmCountText · 播放器拉取 ${diag.danmakuRequests} 次",
                        color = Muted,
                        fontSize = 11.sp,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("目标播放器", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    options.forEach { option ->
                        val selected = config.targetPackage == option.target
                        val shape = RoundedCornerShape(14.dp)
                        Surface(
                            onClick = { host.selectOption(option) },
                            shape = shape,
                            color = if (selected) SoftOrange else Canvas,
                            border = BorderStroke(1.dp, if (selected) AccentBorder else Line),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = Orange,
                                        unselectedColor = Muted,
                                    ),
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = option.label,
                                        color = if (option.installed) Ink else Muted,
                                        fontSize = 14.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (option.target == ExternalPlayerPrefs.AOLEI_PRO_PKG) {
                                        Text(
                                            text = if (option.installed) "推荐 · 支持 Quest 3 VR 巨幕与进度回传" else "未检测到安装，可选择其他播放器或系统询问",
                                            color = if (option.installed) StatusOk else Muted,
                                            fontSize = 11.sp,
                                        )
                                    } else if (option.target.isNotEmpty() && option.target != ExternalPlayerPrefs.TARGET_INTERNAL) {
                                        Text(option.target, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }

                if (proxyRunning) {
                    OutlinedButton(
                        onClick = host::stopProxyService,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Line),
                    ) {
                        Text("停止后台外播服务", color = AccentInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (detail != null && episode != null) {
                        val slice = ExternalPlayerLauncher.computeBatchSlice(
                            detail.episodes,
                            pickerContext.episodePosition,
                            config.batchSize,
                        )
                        val launchText = if (slice.size > 1) {
                            "立即外播 第 ${slice.first().index}–${slice.last().index} 集"
                        } else {
                            "立即外播 第 ${episode.index} 集"
                        }
                        Button(
                            onClick = host::launchNowFromPicker,
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = OnOrange),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("ext_launch_now"),
                        ) {
                            Icon(AppIcons.PlayFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(launchText, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    TextButton(
                        onClick = host::dismissPicker,
                        modifier = Modifier.heightIn(min = 46.dp),
                    ) {
                        Text("关闭", color = Muted, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalPreparingDialog(
    episode: Episode,
    batchLabel: String,
    stage: String,
    onCancel: () -> Unit,
) {
    val label = batchLabel.ifBlank { "第 ${episode.index} 集" }
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = CardSurface,
            border = BorderStroke(1.dp, Line),
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().testTag("ext_preparing_dialog"),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.4.dp, color = Orange)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("正在准备${label}外播", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(preparationLabel(stage), color = Muted, fontSize = 12.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) {
                        Text("取消", color = AccentInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
