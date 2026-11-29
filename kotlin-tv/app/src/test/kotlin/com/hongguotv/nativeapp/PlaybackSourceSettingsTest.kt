// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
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
