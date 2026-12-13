// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import com.hongguo.android.HongguoViewModel
import com.hongguo.android.Ink
import com.hongguo.android.Line
import com.hongguo.android.Muted
import com.hongguo.android.OnOrange
import com.hongguo.android.Orange
import com.hongguo.android.PreparedVideo
import com.hongguo.android.SoftOrange
import com.hongguo.android.StatusOk
import com.hongguo.android.preparationLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class ExternalPreparedEpisode(
    val card: DramaCard,
    val detail: DramaDetail,
    val episode: Episode,
    val episodePosition: Int,
    val video: PreparedVideo,
    val resumePositionMs: Long,
    val historyOwner: String?,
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
    var preparingStage by mutableStateOf("")
        private set
    var configVersion by mutableIntStateOf(0)
        private set

    private var preparingJob: Job? = null

    fun refresh() {
        config = ExternalPlayerPrefs.readConfig(context)
        options = ExternalPlayerPrefs.choicesForDialog(context)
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
        return "$autoText · ${ExternalPlayerPrefs.targetDisplayLabel(context, current)}"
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
        showMessage("已停止外播本地代理服务")
    }

    fun cancelPreparing() {
        preparingJob?.cancel()
        preparingJob = null
        preparingEpisode = null
        preparingStage = ""
    }

    fun prepareAndLaunch(
        detail: DramaDetail,
        episodePosition: Int,
        targetOverride: String? = null,
        forceChooser: Boolean = false,
    ) {
        val index = episodePosition.coerceIn(0, (detail.episodes.size - 1).coerceAtLeast(0))
        val episode = detail.episodes.getOrNull(index) ?: return
        preparingJob?.cancel()
        preparingEpisode = episode
        preparingStage = "resolving"
        preparingJob = scope.launch {
            try {
                val prepared = model.prepareEpisodeForExternal(detail, index) { stage ->
                    preparingStage = stage
                }
                preparingEpisode = null
                preparingStage = ""
                launchInternal(prepared, targetOverride = targetOverride, forceChooser = forceChooser)
            } catch (cancelled: CancellationException) {
                preparingEpisode = null
                preparingStage = ""
                throw cancelled
            } catch (failure: Exception) {
                preparingEpisode = null
                preparingStage = ""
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
        val index = episodePosition.coerceIn(0, (detail.episodes.size - 1).coerceAtLeast(0))
        val episode = detail.episodes.getOrNull(index) ?: return
        onBeforeLaunch?.invoke()
        val card = DramaCard(detail.id, detail.title, detail.cover, detail.episodes.size, detail.summary)
        val prepared = ExternalPreparedEpisode(
            card = card,
            detail = detail,
            episode = episode,
            episodePosition = index,
            video = preparedVideo,
            resumePositionMs = positionMs.coerceAtLeast(0L),
            historyOwner = model.currentHistoryOwnerId(),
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
        val outcome = ExternalPlayerLauncher.launchPreparedVideo(
            context = context,
            card = prepared.card,
            detail = prepared.detail,
            episode = prepared.episode,
            preparedVideo = prepared.video,
            positionMs = prepared.resumePositionMs,
            historyOwner = prepared.historyOwner,
            targetOverride = targetOverride,
            forceChooser = forceChooser,
            launchWithResult = launchWithResult,
        )
        if (outcome.ok) {
            model.onExternalPlaybackLaunched(prepared)
        } else {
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
            stage = host.preparingStage,
            onCancel = host::cancelPreparing,
        )
    }
}

@Composable
private fun ExternalPlayerDialog(host: ExternalPlayerHost) {
    val config = host.config
    val options = host.options
    val proxyRunning by ExternalProxyService.isRunning.collectAsStateWithLifecycle()
    val pickerContext = host.pickerContext
    val episode = pickerContext?.detail?.episodes?.getOrNull(pickerContext.episodePosition)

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
                .widthIn(max = 460.dp)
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
                        Text("选择播放器", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
                                .clickable { host.setPassDanmaku(!config.passDanmaku) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("外播时传递弹幕", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("通过本地代理提供弹幕 XML，供 AoLei Pro 等播放器加载", color = Muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = config.passDanmaku,
                                onCheckedChange = host::setPassDanmaku,
                                colors = SwitchDefaults.colors(checkedThumbColor = OnOrange, checkedTrackColor = Orange),
                            )
                        }
                    }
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
                    if (episode != null) {
                        Button(
                            onClick = host::launchNowFromPicker,
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = OnOrange),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("ext_launch_now"),
                        ) {
                            Icon(AppIcons.PlayFilled, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("立即外播 第 ${episode.index} 集", fontSize = 14.sp, fontWeight = FontWeight.Bold)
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
    stage: String,
    onCancel: () -> Unit,
) {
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
                        Text("正在准备第 ${episode.index} 集外播", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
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
