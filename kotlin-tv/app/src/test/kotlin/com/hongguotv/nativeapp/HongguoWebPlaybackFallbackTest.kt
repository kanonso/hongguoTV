// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import java.io.IOException
import java.nio.ByteBuffer
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class HongguoWebPlaybackFallbackTest {
    @Test
    fun openHongguoFailureFallsThroughToSelfHostedSdkHelperRangeStream() {
        val server = MockWebServer()
        val mp4 = ByteBuffer.allocate(16)
            .putInt(8).put("ftyp".toByteArray())
            .putInt(8).put("moov".toByteArray())
            .array()
        server.enqueue(MockResponse().setResponseCode(415).setBody("VVC tier is not browser compatible"))
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-15/16")
                .setBody(Buffer().write(mp4)),
        )
        server.start()
        val http = OkHttpClient()
        val repository = ContentRepository(http)
        try {
            val opened = openStream(
                http = http,
                repository = repository,
                id = "123456789",
                maxQuality = 720,
                supportsRendition = { true },
                recentSources = PlaybackSourceCache(),
                sourceOrder = listOf("openhongguo", "sdk"),
                enabledSources = setOf("openhongguo", "sdk"),
                openHongguoLadder = { throw IOException("fixture OpenHongguo failure") },
                sdkHelperLadder = {
                    StreamLadder(
                        listOf(
                            Rendition(
                                quality = 720,
                                codec = "unknown",
                                width = null,
                                height = null,
                                url = server.url("/api/stream/123456789?q=720p").toString(),
                                key = null,
                                source = "sdk",
                                authorization = "Bearer fixture-token",
                            ),
                            Rendition(
                                quality = 540,
                                codec = "unknown",
                                width = null,
                                height = null,
                                url = server.url("/api/stream/123456789?q=540p").toString(),
                                key = null,
                                source = "sdk",
                                authorization = "Bearer fixture-token",
                            ),
                        ),
                    )
                },
                supportsTrack = { true },
            ) ?: throw AssertionError("SDK helper fallback should open the stream")
            try {
                assertEquals("sdk", opened.video.info.source)
                assertEquals(16L, opened.video.total)
                val rejectedTier = server.takeRequest()
                assertEquals("720p", rejectedTier.requestUrl!!.queryParameter("q"))
                assertEquals("Bearer fixture-token", rejectedTier.getHeader("Authorization"))
                val request = server.takeRequest()
                assertEquals("/api/stream/123456789", request.requestUrl!!.encodedPath)
                assertEquals("540p", request.requestUrl!!.queryParameter("q"))
                assertNull(request.requestUrl!!.queryParameter("at"))
                assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            } finally {
                opened.close()
            }
        } finally {
            server.shutdown()
            http.dispatcher.executorService.shutdown()
            repository.http.dispatcher.executorService.shutdown()
        }
    }
}
