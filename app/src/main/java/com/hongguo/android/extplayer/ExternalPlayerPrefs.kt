// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import com.hongguo.tv.TvMode
import java.util.Locale

data class ExternalPlayerOption(
    val target: String,
    val label: String,
    val activityName: String = "",
    val installed: Boolean = true,
)

data class ExternalPlayerConfig(
    val autoLaunch: Boolean,
    val targetPackage: String,
    val targetLabel: String,
    val userPicked: Boolean,
    val passDanmaku: Boolean,
    val batchSize: Int = ExternalPlayerPrefs.DEFAULT_BATCH_SIZE,
    val autoNextBatch: Boolean = true,
    val danmakuMode: String = ExternalPlayerPrefs.DANMAKU_MODE_HTTP,
)

internal object ExternalPlayerPrefs {
    const val PREFS_NAME = "hongguo_ext_player"
    const val AOLEI_PRO_PKG = "com.pili.vrplayer"
    const val AOLEI_PRO_ACTIVITY = "com.pili.vrplayer.OpenActivity"
    const val AOLEI_PRO_LABEL = "AoLei 播放器 Pro"
    const val AOLEI_STD_PKG = "com.pili.vrplayer.std"
    const val AOLEI_ALT_PKG = "com.aolei.vrplayer"
    const val TARGET_INTERNAL = "internal"
    const val TARGET_ASK = ""
    const val ACTION_PLAYBACK_RESULT = "com.pili.vrplayer.ACTION_PLAYBACK_RESULT"
    const val BATCH_ALL = 0
    const val DEFAULT_BATCH_SIZE = 10
    const val MAX_BATCH_EPISODES = 60
    val BATCH_OPTIONS = listOf(1, 5, 10, 20, BATCH_ALL)
    const val DANMAKU_MODE_HTTP = "http"
    const val DANMAKU_MODE_CONTENT = "content"

    private const val KEY_AUTO_LAUNCH = "auto_launch"
    private const val KEY_AUTO_LAUNCH_CONFIGURED = "auto_launch_configured"
    private const val KEY_TARGET_PACKAGE = "target_package"
    private const val KEY_TARGET_LABEL = "target_label"
    private const val KEY_USER_PICKED = "user_picked"
    private const val KEY_PASS_DANMAKU = "pass_danmaku"
    private const val KEY_BATCH_SIZE = "batch_size"
    private const val KEY_AUTO_NEXT_BATCH = "auto_next_batch"
    private const val KEY_DANMAKU_MODE = "danmaku_mode"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun isPackageInstalled(context: Context, pkg: String): Boolean =
        isPackageInstalled(context.packageManager, pkg)

    @Suppress("DEPRECATION")
    fun proActivity(pm: PackageManager): ComponentName? {
        val component = ComponentName(AOLEI_PRO_PKG, AOLEI_PRO_ACTIVITY)
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0L))
            } else {
                pm.getActivityInfo(component, 0)
            }
            if (info.exported && info.enabled && info.applicationInfo.enabled) component else null
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun isAoLeiProInstalled(context: Context): Boolean {
        val pm = context.packageManager
        return proActivity(pm) != null || isPackageInstalled(pm, AOLEI_PRO_PKG)
    }

    @Suppress("DEPRECATION")
    fun loadAppLabel(pm: PackageManager, pkg: String, fallback: String): String {
        return try {
            val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(ai)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    fun ensureDefaultPlayer(context: Context) {
        val sp = prefs(context)
        val pm = context.packageManager
        var target = sp.getString(KEY_TARGET_PACKAGE, TARGET_ASK).orEmpty()
        var userPicked = sp.getBoolean(KEY_USER_PICKED, false)
        val ed = sp.edit()
        var changed = false

        val invalidTarget = target == AOLEI_STD_PKG ||
            (target.isNotEmpty() && target != TARGET_INTERNAL && !isPackageInstalled(pm, target))
        if (invalidTarget) {
            target = TARGET_ASK
            userPicked = false
            ed.putString(KEY_TARGET_PACKAGE, TARGET_ASK)
            ed.putString(KEY_TARGET_LABEL, "")
            ed.putBoolean(KEY_USER_PICKED, false)
            changed = true
        }

        val proInstalled = isAoLeiProInstalled(context)
        if (!userPicked) {
            if (proInstalled) {
                val proLabel = loadAppLabel(pm, AOLEI_PRO_PKG, AOLEI_PRO_LABEL)
                if (target != AOLEI_PRO_PKG || sp.getString(KEY_TARGET_LABEL, "") != proLabel) {
                    target = AOLEI_PRO_PKG
                    ed.putString(KEY_TARGET_PACKAGE, AOLEI_PRO_PKG)
                    ed.putString(KEY_TARGET_LABEL, proLabel)
                    changed = true
                }
            } else if (target == AOLEI_PRO_PKG || target == AOLEI_STD_PKG) {
                target = TARGET_ASK
                ed.putString(KEY_TARGET_PACKAGE, TARGET_ASK)
                ed.putString(KEY_TARGET_LABEL, "")
                changed = true
            }
        } else if (target.isNotEmpty() && target != TARGET_INTERNAL) {
            val curLabel = sp.getString(KEY_TARGET_LABEL, "").orEmpty()
            val freshLabel = loadAppLabel(pm, target, curLabel.ifEmpty { target })
            if (freshLabel != curLabel) {
                ed.putString(KEY_TARGET_LABEL, freshLabel)
                changed = true
            }
        }

        if (!sp.getBoolean(KEY_AUTO_LAUNCH_CONFIGURED, false)) {
            val defaultAuto = TvMode.isVrHeadset(context) && proInstalled
            if (!sp.contains(KEY_AUTO_LAUNCH) || sp.getBoolean(KEY_AUTO_LAUNCH, false) != defaultAuto) {
                ed.putBoolean(KEY_AUTO_LAUNCH, defaultAuto)
                changed = true
            }
        }

        if (changed) ed.apply()
    }

    fun readConfig(context: Context): ExternalPlayerConfig {
        ensureDefaultPlayer(context)
        val sp = prefs(context)
        val rawBatch = sp.getInt(KEY_BATCH_SIZE, DEFAULT_BATCH_SIZE)
        val batchSize = if (rawBatch in BATCH_OPTIONS) rawBatch else DEFAULT_BATCH_SIZE
        val dmMode = sp.getString(KEY_DANMAKU_MODE, DANMAKU_MODE_HTTP)
            ?.takeIf { it == DANMAKU_MODE_HTTP || it == DANMAKU_MODE_CONTENT }
            ?: DANMAKU_MODE_HTTP
        return ExternalPlayerConfig(
            autoLaunch = sp.getBoolean(KEY_AUTO_LAUNCH, false),
            targetPackage = sp.getString(KEY_TARGET_PACKAGE, TARGET_ASK).orEmpty(),
            targetLabel = sp.getString(KEY_TARGET_LABEL, "").orEmpty(),
            userPicked = sp.getBoolean(KEY_USER_PICKED, false),
            passDanmaku = sp.getBoolean(KEY_PASS_DANMAKU, true),
            batchSize = batchSize,
            autoNextBatch = sp.getBoolean(KEY_AUTO_NEXT_BATCH, true),
            danmakuMode = dmMode,
        )
    }

    fun shouldAutoLaunchExternal(context: Context): Boolean {
        val cfg = readConfig(context)
        return cfg.autoLaunch && cfg.targetPackage != TARGET_INTERNAL
    }

    fun shouldAutoAdvanceExternal(context: Context): Boolean {
        val cfg = readConfig(context)
        return cfg.autoNextBatch && cfg.targetPackage != TARGET_INTERNAL && cfg.targetPackage.isNotBlank()
    }

    fun batchSizeLabel(size: Int): String = when (size) {
        1 -> "单集"
        BATCH_ALL -> "剩余全部"
        else -> "${size}集连播"
    }

    fun batchChipLabel(size: Int): String = when (size) {
        1 -> "单集"
        BATCH_ALL -> "全部"
        else -> "${size}集"
    }

    fun setAutoLaunch(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_LAUNCH, enabled)
            .putBoolean(KEY_AUTO_LAUNCH_CONFIGURED, true)
            .apply()
    }

    fun setPassDanmaku(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_PASS_DANMAKU, enabled)
            .apply()
    }

    fun setBatchSize(context: Context, size: Int) {
        val normalized = if (size in BATCH_OPTIONS) size else DEFAULT_BATCH_SIZE
        prefs(context).edit()
            .putInt(KEY_BATCH_SIZE, normalized)
            .apply()
    }

    fun setAutoNextBatch(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_NEXT_BATCH, enabled)
            .apply()
    }

    fun setDanmakuMode(context: Context, mode: String) {
        val normalized = if (mode == DANMAKU_MODE_CONTENT) DANMAKU_MODE_CONTENT else DANMAKU_MODE_HTTP
        prefs(context).edit()
            .putString(KEY_DANMAKU_MODE, normalized)
            .apply()
    }

    fun setTarget(context: Context, target: String, label: String, userPicked: Boolean = true) {
        if (target == AOLEI_STD_PKG) return
        prefs(context).edit()
            .putString(KEY_TARGET_PACKAGE, target)
            .putString(KEY_TARGET_LABEL, label)
            .putBoolean(KEY_USER_PICKED, userPicked)
            .apply()
    }

    internal fun rankPlayerPackage(pkg: String, label: String): Int {
        val lowPkg = pkg.lowercase(Locale.ROOT)
        val lowLbl = label.lowercase(Locale.ROOT)
        return when {
            lowPkg == AOLEI_PRO_PKG -> 0
            lowPkg == AOLEI_STD_PKG -> 1
            lowPkg.contains("vrplayer") || lowPkg.contains("aolei") || lowLbl.contains("aolei") -> 2
            lowPkg.contains("skybox") || lowPkg.contains("4xvr") || lowPkg.contains("moon") ||
                lowPkg.contains("heresphere") || lowPkg.contains("deovr") || lowPkg.contains("bigscreen") ||
                lowPkg.contains("pigasus") || lowPkg.contains("mpv") || lowPkg.contains("vlc") ||
                lowPkg.contains("mxtech") || lowPkg.contains("kodi") || lowPkg.contains("nova") -> 3
            else -> 4
        }
    }

    internal fun sortPlayers(players: Collection<ExternalPlayerOption>): List<ExternalPlayerOption> =
        players.sortedWith(
            compareBy<ExternalPlayerOption>(
                { rankPlayerPackage(it.target, it.label) },
                { it.label.lowercase(Locale.ROOT) },
            )
        )

    @Suppress("DEPRECATION")
    fun queryExternalPlayers(context: Context): List<ExternalPlayerOption> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val found = LinkedHashMap<String, ExternalPlayerOption>()

        val proComp = proActivity(pm)
        if (proComp != null || isPackageInstalled(pm, AOLEI_PRO_PKG)) {
            found[AOLEI_PRO_PKG] = ExternalPlayerOption(
                target = AOLEI_PRO_PKG,
                label = loadAppLabel(pm, AOLEI_PRO_PKG, AOLEI_PRO_LABEL),
                activityName = proComp?.className ?: AOLEI_PRO_ACTIVITY,
                installed = true,
            )
        }

        fun collect(sampleUri: String, pkg: String? = null) {
            val probe = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(sampleUri), "video/*")
                if (!pkg.isNullOrEmpty()) setPackage(pkg)
            }
            val matches: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    probe,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            }
            for (ri in matches) {
                val ai = ri.activityInfo ?: continue
                if (ai.packageName == selfPkg || ai.packageName == AOLEI_STD_PKG) continue
                if (!found.containsKey(ai.packageName)) {
                    val label = ri.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: loadAppLabel(pm, ai.packageName, ai.packageName)
                    found[ai.packageName] = ExternalPlayerOption(
                        target = ai.packageName,
                        label = label,
                        activityName = ai.name,
                        installed = true,
                    )
                }
            }
        }

        collect("http://127.0.0.1/sample.mp4")
        collect("https://example.com/video.mp4")
        collect("file:///sdcard/video.mp4")
        collect("http://127.0.0.1/sample.mp4", AOLEI_PRO_PKG)
        collect("file:///sdcard/video.mp4", AOLEI_PRO_PKG)
        collect("file:///sdcard/video.mp4", AOLEI_ALT_PKG)

        return sortPlayers(found.values)
    }

    fun choicesForDialog(context: Context): List<ExternalPlayerOption> {
        val detected = queryExternalPlayers(context)
        val result = ArrayList<ExternalPlayerOption>(detected.size + 3)
        if (detected.none { it.target == AOLEI_PRO_PKG }) {
            result += ExternalPlayerOption(
                target = AOLEI_PRO_PKG,
                label = "$AOLEI_PRO_LABEL（未安装）",
                activityName = AOLEI_PRO_ACTIVITY,
                installed = false,
            )
        }
        result += detected
        result += ExternalPlayerOption(target = TARGET_ASK, label = "每次询问", installed = true)
        result += ExternalPlayerOption(target = TARGET_INTERNAL, label = "红果内置播放器", installed = true)
        return result
    }

    fun targetDisplayLabel(context: Context, config: ExternalPlayerConfig = readConfig(context)): String {
        return when (config.targetPackage) {
            TARGET_INTERNAL -> "红果内置播放器"
            TARGET_ASK -> "每次询问"
            AOLEI_PRO_PKG -> if (isAoLeiProInstalled(context)) {
                config.targetLabel.ifBlank { AOLEI_PRO_LABEL }
            } else {
                "$AOLEI_PRO_LABEL（未安装）"
            }
            else -> config.targetLabel.ifBlank { config.targetPackage }
        }
    }

    fun summary(context: Context): String {
        val cfg = readConfig(context)
        val autoText = if (cfg.autoLaunch && cfg.targetPackage != TARGET_INTERNAL) "自动外播已开启" else "自动外播已关闭"
        return "$autoText · ${targetDisplayLabel(context, cfg)}"
    }
}
