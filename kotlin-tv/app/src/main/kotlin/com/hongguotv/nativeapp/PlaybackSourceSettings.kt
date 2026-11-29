// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context

/**
 * TV playback source preferences. The order is persisted independently from the app account/profile.
 * The SDK helper is intentionally marked unavailable until an Android-native adapter exists.
 */
internal class PlaybackSourceSettings(
    context: Context,
    private val openHongguoAvailable: Boolean = true,
    private val sdkHelperSettings: HongguoWebSdkSettings = HongguoWebSdkSettings(context),
) {
    data class Source(
        val id: String,
        val title: String,
        val description: String,
        val available: Boolean,
        val defaultEnabled: Boolean,
    )

    private val prefs = context.applicationContext.getSharedPreferences("playback-source-settings", Context.MODE_PRIVATE)

    /** Availability is derived from a saved self-hosted hongguo-web endpoint, not an APK binary. */
    val sources: List<Source>
        get() {
            val helperConfigured = sdkHelperSettings.isConfigured
            return listOf(
                Source(
                    "openhongguo",
                    "openhongguo 社區 Android SDK",
                    "按紅果原始 seriesId 批次查詢；只接受同系列、集數完整連續且可播放的目錄，不做劇名模糊映射",
                    openHongguoAvailable,
                    openHongguoAvailable,
                ),
                Source(
                    "sdk",
                    "hongguo-web 官方 SDK helper",
                    "連接自託管 Docker 服務；服務端執行官方 Python SDK helper、CENC 解密與 MP4 Range，需先設定伺服器網址",
                    helperConfigured,
                    helperConfigured,
                ),
                Source("app", "官方 App 播放來源", "使用目前原生 App 簽名播放模型與 TV 相容性處理；遠端策略包更新仍待移植", true, true),
                Source("web", "官網公開 MP4", "官方公開完整 MP4 兜底；畫質可能較低", true, true),
            )
        }

    @Synchronized
    fun order(): List<String> {
        val saved = prefs.getString("order", null).orEmpty().split(',').filter { it in sources.map(Source::id) }
        return (saved + sources.map(Source::id)).distinct()
    }

    @Synchronized
    fun enabled(): Set<String> {
        val saved = prefs.getStringSet("enabled", null)
        return if (saved == null) sources.filter { it.defaultEnabled }.mapTo(linkedSetOf(), Source::id)
        else saved.filterTo(linkedSetOf()) { id -> sources.any { it.id == id && it.available } }
    }

    @Synchronized
    fun move(id: String, delta: Int): List<String> {
        val current = order().toMutableList()
        val index = current.indexOf(id)
        val target = index + delta
        if (index < 0 || target !in current.indices) return current
        val value = current.removeAt(index)
        current.add(target, value)
        prefs.edit().putString("order", current.joinToString(",")).apply()
        return current
    }

    @Synchronized
    fun setEnabled(id: String, value: Boolean): Set<String> {
        val source = sources.firstOrNull { it.id == id } ?: return enabled()
        if (!source.available) return enabled()
        val next = enabled().toMutableSet()
        if (value) next += id else next -= id
        prefs.edit().putStringSet("enabled", next).apply()
        return next
    }

    @Synchronized
    fun reset() {
        prefs.edit().remove("order").remove("enabled").apply()
    }
}
