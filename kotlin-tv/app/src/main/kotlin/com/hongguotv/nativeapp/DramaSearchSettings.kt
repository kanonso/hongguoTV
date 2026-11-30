// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.CatalogPage

/** The two supported official search routes. Search never silently merges or swaps providers. */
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
): CatalogPage = when (source) {
    DramaSearchSource.APP_DYNAMIC -> appDynamic()
    DramaSearchSource.OFFICIAL_WEBSITE -> officialWebsite()
}

/** Website autocomplete is available only in website mode; App mode stays on local history. */
internal fun suggestionsWithSelectedSource(
    source: DramaSearchSource,
    officialWebsiteSuggestions: () -> List<String>,
): List<String> = when (source) {
    DramaSearchSource.APP_DYNAMIC -> emptyList()
    DramaSearchSource.OFFICIAL_WEBSITE -> officialWebsiteSuggestions()
}
