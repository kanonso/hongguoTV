// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context

/**
 * TV playback source preferences. The order is persisted independently from the app account/profile.
 * The hongguo-web helper is a configured self-hosted HTTP endpoint; it is not bundled as an APK runtime.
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
                    "openhongguo 社區 SDK（固定版 ${BuildConfig.OPENHONGGUO_VERSION} Android AAR）",
                    "使用獨立匿名設備檔案；按原始 seriesId 查詢，只接受同系列、集數完整連續的目錄，不做模糊 ID 映射",
                    openHongguoAvailable,
                    openHongguoAvailable,
                ),
                Source(
                    "hongguo_js",
                    "紅果 JS 站源模組（sfytj/hongguo v${BuildConfig.HONGGUO_JS_MODULE_VERSION}）",
                    "上游模組提供短劇／漫劇／AI 劇／聽書與小說目錄及取流；目前依賴 24 個宿主 API、BigInt 與 ES Module 執行環境，Android TV 尚未接入；上游亦未提供明確 LICENSE，故尚未打包或啟用",
                    false,
                    false,
                ),
                Source(
                    "sdk",
                    "hongguo-web 官方 SDK helper",
                    "連接自託管 Docker 服務；服務端執行官方 Python SDK helper、CENC 解密與 MP4 Range，需先設定伺服器網址",
                    helperConfigured,
                    helperConfigured,
                ),
                Source("app", "官方 App 動態策略", "使用已驗簽的專案策略包，依允許路由、欄位與簽名族呼叫官方 App 播放模型", true, true),
                Source("web", "官網公開 MP4", "官方公開完整 MP4 兜底；畫質可能較低", true, true),
            )
        }

    @Synchronized
    fun order(): List<String> {
        val ids = sources.map(Source::id)
        val storedOrder = prefs.getString("order", null)
        if (storedOrder.isNullOrBlank()) return ids
        val saved = storedOrder.split(',')
            .filter { it in ids }
            .distinct()
            .toMutableList()
        if (saved.isEmpty()) return ids
        // Migration: installs saved before the JS provider existed keep their relative order,
        // but the new provider is inserted at its requested #2 position (after OpenHongguo).
        if ("hongguo_js" !in saved) {
            val openHongguoIndex = saved.indexOf("openhongguo")
            val insertAt = if (openHongguoIndex >= 0) openHongguoIndex + 1 else 1.coerceAtMost(saved.size)
            saved.add(insertAt, "hongguo_js")
        }
        return (saved + ids).distinct()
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
