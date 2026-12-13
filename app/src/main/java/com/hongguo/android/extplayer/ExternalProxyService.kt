// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import com.hongguo.android.MainActivity
import com.hongguo.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Keeps the loopback HTTP Range / virtual HLS decrypting proxy alive in foreground-service
 * memory while Quest 3 / external VR theater sessions occupy the display.
 */
class ExternalProxyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ExternalMediaProxyServer.stop()
                mutableRunning.value = false
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "红果短剧" }
                val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE).orEmpty().ifBlank { "正在为外部播放器提供本地流" }
                ensureChannel(this)
                val notification = buildNotification(this, title, subtitle)
                val started = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    true
                } catch (_: Throwable) {
                    false
                }
                if (started) {
                    mutableRunning.value = true
                } else {
                    mutableRunning.value = false
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mutableRunning.value = false
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                stopForeground(true)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "hongguo_ext_proxy"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_START = "com.hongguo.android.extplayer.START"
        private const val ACTION_STOP = "com.hongguo.android.extplayer.STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_SUBTITLE = "subtitle"

        private val mutableRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = mutableRunning.asStateFlow()

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "外播本地流服务",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "外播期间保持本地媒体代理与弹幕转发服务运行"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun buildNotification(context: Context, title: String, subtitle: String): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPending = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopIntent = Intent(context, ExternalProxyService::class.java).setAction(ACTION_STOP)
            val stopPending = PendingIntent.getService(
                context,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val stopAction = Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_media_pause),
                "停止外播服务",
                stopPending,
            ).build()
            return builder
                .setSmallIcon(R.drawable.ic_logo)
                .setContentTitle("红果外播中 · $title")
                .setContentText(subtitle)
                .setContentIntent(openPending)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(stopAction)
                .build()
        }

        fun start(context: Context, title: String, subtitle: String) {
            val app = context.applicationContext
            val intent = Intent(app, ExternalProxyService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        fun updateSubtitle(context: Context, title: String, subtitle: String) {
            if (!mutableRunning.value) return
            val app = context.applicationContext
            runCatching {
                ensureChannel(app)
                val manager = app.getSystemService(NotificationManager::class.java) ?: return
                manager.notify(NOTIFICATION_ID, buildNotification(app, title, subtitle))
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, ExternalProxyService::class.java)) }
            mutableRunning.value = false
        }
    }
}
