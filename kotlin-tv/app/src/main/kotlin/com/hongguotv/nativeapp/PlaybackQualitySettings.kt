// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context

/**
 * An explicit quality choice is a lock: do not silently switch to a lower rendition.
 * Existing installs default to automatic mode to preserve their previous behavior.
 */
internal class PlaybackQualitySettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("playback-quality-settings", Context.MODE_PRIVATE)
    private val legacyLibraryPrefs = app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)

    /**
     * Upgrade migration: older releases wrote a quality value only after the user selected one.
     * Preserve that explicit choice as a lock; a fresh install with no saved quality stays Auto.
     */
    var isLocked: Boolean
        @Synchronized get() = (prefs.all["locked"] as? Boolean) ?: (legacyLibraryPrefs.all["quality"] is Number)
        @Synchronized set(value) {
            check(prefs.edit().putBoolean("locked", value).commit()) {
                "儲存清晰度模式失敗"
            }
        }
}
