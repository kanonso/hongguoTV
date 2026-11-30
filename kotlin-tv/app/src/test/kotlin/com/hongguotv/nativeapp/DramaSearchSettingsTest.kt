// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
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
        val settings = DramaSearchSettings(RuntimeEnvironment.getApplication<Context>())
        assertEquals(DramaSearchSource.APP_DYNAMIC, settings.source())
    }

    @Test
    fun canSelectAndPersistEitherOfficialSearchProvider() {
        val context = RuntimeEnvironment.getApplication<Context>()
        val first = DramaSearchSettings(context)

        first.select(DramaSearchSource.OFFICIAL_WEBSITE)
        assertEquals(DramaSearchSource.OFFICIAL_WEBSITE, DramaSearchSettings(context).source())

        first.select(DramaSearchSource.APP_DYNAMIC)
        assertEquals(DramaSearchSource.APP_DYNAMIC, DramaSearchSettings(context).source())
    }

    @Test
    fun unknownStoredValueSafelyDefaultsToOfficialAppStrategy() {
        val context = RuntimeEnvironment.getApplication<Context>()
        context.getSharedPreferences("drama-search-settings", Context.MODE_PRIVATE)
            .edit().putString("source", "unknown").commit()

        assertEquals(DramaSearchSource.APP_DYNAMIC, DramaSearchSettings(context).source())
    }
}
