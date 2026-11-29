// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import dev.openhongguo.ContentKey
import dev.openhongguo.Playback
import dev.openhongguo.PlaybackResult
import dev.openhongguo.Stream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test

class OpenHongguoPlaybackResolverTest {
    @Test
    fun mapsProgressiveStreamsAndContentKey() {
        val result = PlaybackResult(
            playback = Playback(
                protected = true,
                streams = listOf(
                    Stream(
                        definition = "720p",
                        quality = "normal",
                        codec = "h264",
                        width = 1280,
                        height = 720,
                        url = "https://cdn.example/video.mp4",
                        backupUrl = "https://backup.example/video.mp4",
                        protected = true,
                        encryption = "cenc-aes-ctr",
                    ),
                ),
            ),
            contentKey = ContentKey(
                key = "00112233445566778899aabbccddeeff",
                version = "v1",
            ),
        )

        val ladder = result.toProgressiveStreamLadder()
        val rendition = ladder.renditions.single()

        assertEquals(720, rendition.quality)
        assertEquals("h264", rendition.codec)
        assertEquals(1280, rendition.width)
        assertEquals(720, rendition.height)
        assertEquals("https://cdn.example/video.mp4", rendition.url)
        assertEquals("https://backup.example/video.mp4", rendition.backupUrl)
        assertArrayEquals(
            byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
                0x88.toByte(), 0x99.toByte(), 0xaa.toByte(), 0xbb.toByte(),
                0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte()),
            requireNotNull(rendition.key),
        )
    }

    @Test
    fun filtersHlsDashAndVvcStreams() {
        val result = PlaybackResult(
            playback = Playback(
                streams = listOf(
                    Stream(definition = "1080p", codec = "h264", url = "https://cdn.example/live.m3u8", hls = true),
                    Stream(definition = "1080p", codec = "h264", url = "https://cdn.example/manifest.mpd", dash = true),
                    Stream(definition = "1080p", codec = "bytevc2", url = "https://cdn.example/vvc.mp4"),
                    Stream(definition = "720p", codec = "h264", url = "https://cdn.example/video.mp4"),
                ),
            ),
        )

        val ladder = result.toProgressiveStreamLadder()

        assertEquals(1, ladder.renditions.size)
        assertEquals(720, ladder.renditions.single().quality)
    }

    @Test
    fun refusesEncryptedPlaybackWithoutContentKey() {
        val result = PlaybackResult(
            playback = Playback(
                protected = true,
                streams = listOf(
                    Stream(
                        definition = "720p",
                        codec = "h264",
                        url = "https://cdn.example/encrypted.mp4",
                        protected = true,
                    ),
                ),
            ),
        )

        try {
            result.toProgressiveStreamLadder()
            fail("Expected missing content key to be rejected")
        } catch (problem: IOException) {
            assertNotNull(problem.message)
            assertEquals(true, problem.message!!.contains("內容金鑰"))
        }
    }
}
