// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.CatalogPage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class DramaSearchSettingsTest {
    @Test
    fun defaultsToOfficialAppDynamicStrategy() {
        val settings = DramaSearchSettings(RuntimeEnvironment.getApplication())
        assertEquals(DramaSearchSource.APP_DYNAMIC, settings.source())
    }

    @Test
    fun canSelectAndPersistEitherOfficialSearchProvider() {
        val context = RuntimeEnvironment.getApplication()
        val first = DramaSearchSettings(context)

        first.select(DramaSearchSource.OFFICIAL_WEBSITE)
        assertEquals(DramaSearchSource.OFFICIAL_WEBSITE, DramaSearchSettings(context).source())

        first.select(DramaSearchSource.APP_DYNAMIC)
        assertEquals(DramaSearchSource.APP_DYNAMIC, DramaSearchSettings(context).source())
    }

    @Test
    fun canSelectAndPersistOpenHongguoSearchMode() {
        val context = RuntimeEnvironment.getApplication()
        val settings = DramaSearchSettings(context)

        settings.select(DramaSearchSource.OPENHONGGUO)
        assertEquals(DramaSearchSource.OPENHONGGUO, DramaSearchSettings(context).source())
    }

    @Test
    fun openHongguoModeCallsOnlyCommunitySdkSearch() {
        var appCalls = 0
        var websiteCalls = 0
        var communityCalls = 0

        searchWithSelectedSource(
            DramaSearchSource.OPENHONGGUO,
            appDynamic = { appCalls++; CatalogPage(emptyList(), false) },
            officialWebsite = { websiteCalls++; CatalogPage(emptyList(), false) },
            openHongguo = { communityCalls++; CatalogPage(emptyList(), false) },
        )

        assertEquals(0, appCalls)
        assertEquals(0, websiteCalls)
        assertEquals(1, communityCalls)
    }

    @Test
    fun openHongguoModeUsesCommunitySuggestionsOnly() {
        var websiteCalls = 0
        var communityCalls = 0

        val suggestions = suggestionsWithSelectedSource(
            DramaSearchSource.OPENHONGGUO,
            officialWebsiteSuggestions = { websiteCalls++; listOf("官網") },
            openHongguoSuggestions = { communityCalls++; listOf("社區") },
        )

        assertEquals(listOf("社區"), suggestions)
        assertEquals(0, websiteCalls)
        assertEquals(1, communityCalls)
    }

    @Test
    fun canSelectAndPersistSelfHostedSdkHelperSearchMode() {
        val context = RuntimeEnvironment.getApplication()
        val settings = DramaSearchSettings(context)

        settings.select(DramaSearchSource.HONGGUO_WEB_HELPER)

        assertEquals(DramaSearchSource.HONGGUO_WEB_HELPER, DramaSearchSettings(context).source())
    }

    @Test
    fun helperModeCallsOnlyTheSelfHostedCatalogueProvider() {
        var appCalls = 0
        var websiteCalls = 0
        var communityCalls = 0
        var helperCalls = 0

        searchWithSelectedSource(
            DramaSearchSource.HONGGUO_WEB_HELPER,
            appDynamic = { appCalls++; CatalogPage(emptyList(), false) },
            officialWebsite = { websiteCalls++; CatalogPage(emptyList(), false) },
            openHongguo = { communityCalls++; CatalogPage(emptyList(), false) },
            hongguoWebHelper = { helperCalls++; CatalogPage(emptyList(), false) },
        )

        assertEquals(0, appCalls)
        assertEquals(0, websiteCalls)
        assertEquals(0, communityCalls)
        assertEquals(1, helperCalls)
    }

    @Test
    fun helperModeDoesNotRequestSuggestionsFromOtherProviders() {
        var websiteCalls = 0
        var communityCalls = 0

        val suggestions = suggestionsWithSelectedSource(
            DramaSearchSource.HONGGUO_WEB_HELPER,
            officialWebsiteSuggestions = { websiteCalls++; listOf("官網") },
            openHongguoSuggestions = { communityCalls++; listOf("社區") },
        )

        assertEquals(emptyList<String>(), suggestions)
        assertEquals(0, websiteCalls)
        assertEquals(0, communityCalls)
    }

    @Test
    fun pendingJsModuleCannotBeSelectedAsAWorkingSearchProvider() {
        try {
            searchWithSelectedSource(
                DramaSearchSource.HONGGUO_JS_PENDING,
                appDynamic = { CatalogPage(emptyList(), false) },
                officialWebsite = { CatalogPage(emptyList(), false) },
                openHongguo = { CatalogPage(emptyList(), false) },
                hongguoWebHelper = { CatalogPage(emptyList(), false) },
            )
            throw AssertionError("pending JS module must not be invoked")
        } catch (expected: IllegalStateException) {
            assertEquals(true, expected.message.orEmpty().contains("尚未接入 Android 宿主"))
        }
    }

    @Test
    fun appModeCallsOnlyTheAppDynamicStrategyProvider() {
        var appCalls = 0
        var websiteCalls = 0

        searchWithSelectedSource(
            DramaSearchSource.APP_DYNAMIC,
            appDynamic = { appCalls++; CatalogPage(emptyList(), false) },
            officialWebsite = { websiteCalls++; CatalogPage(emptyList(), false) },
        )

        assertEquals(1, appCalls)
        assertEquals(0, websiteCalls)
    }

    @Test
    fun websiteModeCallsOnlyTheOfficialWebsiteProvider() {
        var appCalls = 0
        var websiteCalls = 0

        searchWithSelectedSource(
            DramaSearchSource.OFFICIAL_WEBSITE,
            appDynamic = { appCalls++; CatalogPage(emptyList(), false) },
            officialWebsite = { websiteCalls++; CatalogPage(emptyList(), false) },
        )

        assertEquals(0, appCalls)
        assertEquals(1, websiteCalls)
    }

    @Test
    fun appModeDoesNotCallWebsiteAutocomplete() {
        var websiteCalls = 0
        val suggestions = suggestionsWithSelectedSource(
            DramaSearchSource.APP_DYNAMIC,
            officialWebsiteSuggestions = {
                websiteCalls++
                listOf("官網聯想詞")
            },
        )

        assertEquals(emptyList<String>(), suggestions)
        assertEquals(0, websiteCalls)
    }

    @Test
    fun websiteModeUsesWebsiteAutocomplete() {
        var websiteCalls = 0
        val suggestions = suggestionsWithSelectedSource(
            DramaSearchSource.OFFICIAL_WEBSITE,
            officialWebsiteSuggestions = {
                websiteCalls++
                listOf("官網聯想詞")
            },
        )

        assertEquals(listOf("官網聯想詞"), suggestions)
        assertEquals(1, websiteCalls)
    }

    @Test
    fun unknownStoredValueSafelyDefaultsToOfficialAppStrategy() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("drama-search-settings", Context.MODE_PRIVATE)
            .edit().putString("source", "unknown").commit()

        assertEquals(DramaSearchSource.APP_DYNAMIC, DramaSearchSettings(context).source())
    }
}
