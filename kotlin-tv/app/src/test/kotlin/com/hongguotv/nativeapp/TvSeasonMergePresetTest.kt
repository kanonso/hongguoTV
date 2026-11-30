// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSeasonMergePresetTest {
    @Test
    fun defaultsToTheCompactPresetForUnknownOrMissingSelections() {
        assertEquals(TvSeasonMergePreset.COMPACT, TvSeasonMergePreset.fromId(""))
        assertEquals(TvSeasonMergePreset.COMPACT, TvSeasonMergePreset.fromId("unknown"))
    }

    @Test
    fun presetsProgressFromSmallerToHigherResolutionAndBitrate() {
        val presets = TvSeasonMergePreset.values().toList()
        assertEquals(listOf(480, 720, 1080), presets.map { it.height })
        assertTrue(presets.zipWithNext().all { (a, b) -> a.videoBitrate < b.videoBitrate })
        assertTrue(presets.zipWithNext().all { (a, b) -> a.audioBitrate <= b.audioBitrate })
    }
}
