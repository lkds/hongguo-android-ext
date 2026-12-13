// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives playback progress broadcasts echoed by AoLei Pro (`com.pili.vrplayer.ACTION_PLAYBACK_RESULT`)
 * and routes validated session updates to [ExternalPlaybackSession].
 */
class AoLeiProgressReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ExternalPlayerPrefs.ACTION_PLAYBACK_RESULT) return
        val pending = runCatching { goAsync() }.getOrNull()
        ExternalPlaybackSession.handleAoLeiBroadcast(context.applicationContext, intent, pending)
    }
}
