// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PlaybackSourceSettingsTest {
    @Test
    fun legacySavedPriorityKeepsRelativeOrderAndInsertsJsModuleAtPositionTwo() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            controller.get().getSharedPreferences("playback-source-settings", Activity.MODE_PRIVATE)
                .edit().putString("order", "openhongguo,sdk,app,web").commit()
            val settings = PlaybackSourceSettings(controller.get(), openHongguoAvailable = true)
            assertEquals(
                listOf("openhongguo", "hongguo_js", "sdk", "app", "web"),
                settings.order(),
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sourceOrderContainsFiveRequestedProvidersAndKeepsUnhostedJsModuleDisabled() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val settings = PlaybackSourceSettings(controller.get(), openHongguoAvailable = true)
            assertEquals(
                listOf("openhongguo", "hongguo_js", "sdk", "app", "web"),
                settings.order(),
            )
            assertFalse(settings.sources.single { it.id == "hongguo_js" }.available)
            assertFalse("hongguo_js" in settings.enabled())
            assertFalse(settings.setEnabled("hongguo_js", true).contains("hongguo_js"))
            assertEquals(
                listOf("openhongguo", "hongguo_js", "sdk", "app", "web"),
                settings.order(),
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun hongguoWebSourceOnlyBecomesAvailableAfterAValidSelfHostedEndpointIsSaved() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val settings = HongguoWebSdkSettings(controller.get())
            val sources = PlaybackSourceSettings(controller.get(), openHongguoAvailable = true, sdkHelperSettings = settings)
            assertFalse(sources.sources.single { it.id == "sdk" }.available)
            assertFalse("sdk" in sources.enabled())

            settings.save("http://192.168.1.10:8787")
            assertTrue(sources.sources.single { it.id == "sdk" }.available)
            assertTrue(sources.setEnabled("sdk", true).contains("sdk"))

            settings.clear()
            assertFalse(sources.sources.single { it.id == "sdk" }.available)
            assertFalse("sdk" in sources.enabled())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
