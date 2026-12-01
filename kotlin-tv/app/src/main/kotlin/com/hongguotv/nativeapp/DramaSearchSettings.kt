// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.CatalogPage

/** Explicitly selectable catalogue providers. Search never silently merges or swaps providers. */
internal enum class DramaSearchSource(
    val id: String,
    val title: String,
    val description: String,
) {
    APP_DYNAMIC(
        "app_dynamic",
        "官方 App 動態策略",
        "使用目前通過驗簽的 app_search 路由、設備欄位及官方搜尋簽名族",
    ),
    OFFICIAL_WEBSITE(
        "official_website",
        "官網搜尋",
        "直接查詢官網公開搜尋 API，不呼叫官方 App 搜尋入口",
    ),
    OPENHONGGUO(
        "openhongguo",
        "openhongguo 社區 SDK",
        "使用本機 Apache-2.0 Android SDK 的匿名設備搜尋，不與官方 App／官網結果混合",
    ),
    HONGGUO_WEB_HELPER(
        "hongguo_web_helper",
        "hongguo-web 官方 SDK Helper",
        "使用已設定的自託管 hongguo-web 目錄 API 搜尋紅果短劇；詳情與取流由同一 Helper 服務提供",
    ),
    HONGGUO_JS_PENDING(
        "hongguo_js_pending",
        "紅果 JS 站源模組（待接入）",
        "上游 sfytj/hongguo 模組已追蹤版本，但需先實作 24 個 host API、BigInt/ES Module 執行與媒體解析；上游未提供明確 LICENSE，尚未打包，目前不可用",
    );

    companion object {
        fun fromId(id: String?): DramaSearchSource =
            values().firstOrNull { it.id == id } ?: APP_DYNAMIC
    }
}

/** Persists the user's explicit official search-provider choice independently of playback sources. */
internal class DramaSearchSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "drama-search-settings",
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun source(): DramaSearchSource =
        DramaSearchSource.fromId(prefs.getString("source", DramaSearchSource.APP_DYNAMIC.id))

    @Synchronized
    fun select(source: DramaSearchSource) {
        check(prefs.edit().putString("source", source.id).commit()) {
            "儲存找劇來源設定失敗"
        }
    }

    @Synchronized
    fun reset() {
        check(prefs.edit().remove("source").commit()) {
            "恢復預設找劇來源失敗"
        }
    }
}

/** Executes exactly the selected official provider; the other provider is never a hidden fallback. */
internal fun searchWithSelectedSource(
    source: DramaSearchSource,
    appDynamic: () -> CatalogPage,
    officialWebsite: () -> CatalogPage,
    openHongguo: () -> CatalogPage = { throw IllegalStateException("openhongguo 搜尋未設定") },
    hongguoWebHelper: () -> CatalogPage = { throw IllegalStateException("hongguo-web SDK Helper 搜尋未設定") },
): CatalogPage = when (source) {
    DramaSearchSource.APP_DYNAMIC -> appDynamic()
    DramaSearchSource.OFFICIAL_WEBSITE -> officialWebsite()
    DramaSearchSource.OPENHONGGUO -> openHongguo()
    DramaSearchSource.HONGGUO_WEB_HELPER -> hongguoWebHelper()
    DramaSearchSource.HONGGUO_JS_PENDING -> throw IllegalStateException("sfytj/hongguo JS 模組尚未接入 Android 宿主，不能用於找劇")
}

/** Suggestions are scoped to the same selected search provider; no hidden cross-provider request. */
internal fun suggestionsWithSelectedSource(
    source: DramaSearchSource,
    officialWebsiteSuggestions: () -> List<String>,
    openHongguoSuggestions: () -> List<String> = { emptyList() },
): List<String> = when (source) {
    DramaSearchSource.APP_DYNAMIC -> emptyList()
    DramaSearchSource.OFFICIAL_WEBSITE -> officialWebsiteSuggestions()
    DramaSearchSource.OPENHONGGUO -> openHongguoSuggestions()
    DramaSearchSource.HONGGUO_WEB_HELPER, DramaSearchSource.HONGGUO_JS_PENDING -> emptyList()
}
