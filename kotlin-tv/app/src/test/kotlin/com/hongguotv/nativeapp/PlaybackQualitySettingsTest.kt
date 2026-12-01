// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PlaybackQualitySettingsTest {
    @Test
    fun existingInstallDefaultsToAutomaticDowngrade() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(PlaybackQualitySettings(context).isLocked)
    }

    @Test
    fun legacySavedQualityMigratesToAnExplicitLock() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().putInt("quality", 1080).commit()

        assertTrue(PlaybackQualitySettings(context).isLocked)
    }

    @Test
    fun explicitAutomaticModeOverridesTheLegacyQualityMigration() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().putInt("quality", 1080).commit()
        context.getSharedPreferences("playback-quality-settings", Context.MODE_PRIVATE)
            .edit().putBoolean("locked", false).commit()

        assertFalse(PlaybackQualitySettings(context).isLocked)
    }

    @Test
    fun explicitQualityLockPersistsAcrossInstances() {
        val context = RuntimeEnvironment.getApplication()
        PlaybackQualitySettings(context).isLocked = true
        assertTrue(PlaybackQualitySettings(context).isLocked)

        PlaybackQualitySettings(context).isLocked = false
        assertFalse(PlaybackQualitySettings(context).isLocked)
    }

    @Test
    fun unknownOrMissingPreferenceRemainsAutomatic() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("playback-quality-settings", Context.MODE_PRIVATE)
            .edit().putString("locked", "invalid").commit()
        assertFalse(PlaybackQualitySettings(context).isLocked)
    }
}
