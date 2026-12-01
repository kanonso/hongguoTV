// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaybackQualitySelectionTest {
    private fun rendition(quality: Int, codec: String, id: String) =
        Rendition(quality, codec, quality, quality * 16 / 9, "https://example.invalid/$id.mp4", null)

    @Test
    fun fixed1080pReturnsOnly1080pAndNeverOffersLowerTiers() {
        val ladder = StreamLadder(
            listOf(
                rendition(720, "h264", "720"),
                rendition(1080, "hevc", "1080-hevc"),
                rendition(1080, "h264", "1080-avc"),
                rendition(480, "h264", "480"),
            ),
        )

        val selected = orderedPlaybackRenditions(ladder, 1080, strictQuality = true) { true }

        assertEquals(listOf(1080, 1080), selected.map { it.quality })
        assertEquals("https://example.invalid/1080-avc.mp4", selected.first().url)
    }

    @Test
    fun fixed1080pFailsInsteadOfSilentlyUsing720pWhen1080pIsMissing() {
        val ladder = StreamLadder(
            listOf(rendition(720, "h264", "720"), rendition(480, "h264", "480")),
        )

        assertThrows(RequestedQualityUnavailableException::class.java) {
            orderedPlaybackRenditions(ladder, 1080, strictQuality = true) { true }
        }
    }

    @Test
    fun fixedQualityCanTryAnotherSourceButNotAnUnsupportedCodec() {
        val ladder = StreamLadder(
            listOf(
                rendition(1080, "hevc", "1080-hevc"),
                rendition(720, "h264", "720"),
            ),
        )

        assertThrows(RequestedQualityUnavailableException::class.java) {
            orderedPlaybackRenditions(ladder, 1080, strictQuality = true) { it.codec == "h264" }
        }
    }

    @Test
    fun automaticModeKeepsBestFirstLowerQualityFallbacks() {
        val ladder = StreamLadder(
            listOf(
                rendition(480, "h264", "480"),
                rendition(1080, "h264", "1080"),
                rendition(720, "h264", "720"),
            ),
        )

        val selected = orderedPlaybackRenditions(ladder, 1080, strictQuality = false) { true }

        assertEquals(listOf(1080, 720, 480), selected.map { it.quality })
    }
}
