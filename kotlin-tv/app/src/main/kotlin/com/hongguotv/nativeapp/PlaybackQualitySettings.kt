// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context

/**
 * An explicit quality choice is a lock: do not silently switch to a lower rendition.
 * Existing installs default to automatic mode to preserve their previous behavior.
 */
internal class PlaybackQualitySettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "playback-quality-settings",
        Context.MODE_PRIVATE,
    )

    var isLocked: Boolean
        @Synchronized get() = prefs.getBoolean("locked", false)
        @Synchronized set(value) {
            check(prefs.edit().putBoolean("locked", value).commit()) {
                "儲存清晰度模式失敗"
            }
        }
}
