// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.android.extplayer

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Serves temporary Bilibili-format danmaku XML files via content:// URI for external players
 * that reject or ignore loopback http://127.0.0.1 danmaku links.
 */
class ExternalDanmakuFileProvider : FileProvider() {
    companion object {
        private const val SUBDIR = "ext_danmaku"
        private const val MAX_KEEP = 5

        fun writeAndBuildUri(context: Context, token: String, xml: String): Uri? {
            if (token.isBlank() || xml.isBlank()) return null
            val app = context.applicationContext
            val safeName = token.replace(Regex("[^A-Za-z0-9_-]"), "").take(40).ifBlank { "danmaku" }
            return runCatching {
                val dir = File(app.cacheDir, SUBDIR).apply { mkdirs() }
                val existing = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
                existing.drop(MAX_KEEP - 1).forEach { runCatching { it.delete() } }
                val file = File(dir, "$safeName.xml")
                file.writeText(xml, Charsets.UTF_8)
                getUriForFile(app, "${app.packageName}.extfileprovider", file)
            }.getOrNull()
        }
    }
}
