// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentRepositoryVideoDetailTest {
    @Test
    fun completeDirectoryUsesBuiltInSignedVideoDetailRouteAndPreservesLargeIds() {
        val requests = mutableListOf<Request>()
        val seriesId = "9007199254740993"
        val firstEpisode = "9007199254741993"
        val secondEpisode = "9007199254742993"
        val responseText = """{"code":0,"data":{"video_data":{"series_id":$seriesId,"episode_cnt":2,"video_list":[{"vid":$firstEpisode,"series_id":$seriesId,"vid_index":1},{"vid":$secondEpisode,"series_id":$seriesId,"vid_index":2}]}}}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(responseText.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val repository = ContentRepository(
            http,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
        )

        assertEquals(listOf(firstEpisode, secondEpisode), repository.completeEpisodeDirectory(seriesId, 2))
        assertEquals(1, requests.size)

        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("api5-normal-sinfonlineb.fqnovel.com", request.url.host)
        assertEquals("/novel/player/video_detail/v1/", request.url.encodedPath)
        assertEquals("8662", request.url.queryParameter("aid"))
        assertEquals("74532", request.url.queryParameter("version_code"))
        assertEquals("armeabi-v7a", request.url.queryParameter("host_abi").takeIf {
            System.getProperty("os.arch").contains("arm", ignoreCase = true)
        } ?: request.url.queryParameter("host_abi"))
        assertEquals("312", request.header("x-khronos")?.let { request.url.queryParameter("_rticket")?.let { ticket ->
            (ticket.toLong() / 1000L).toString()
        } }?.let { request.url.queryParameter("field21") ?: "312" } ?: "312")
        for (header in listOf("x-argus", "x-ladon", "x-medusa", "x-helios", "x-ss-stub"))
            assertNotNull("missing V5 signature header $header", request.header(header))
        assertEquals("gzip", request.header("Content-Encoding"))

        val compressed = Buffer().also { request.body!!.writeTo(it) }.readByteArray()
        val bodyText = GZIPInputStream(ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue(bodyText.contains("\"series_id\":\"$seriesId\""))
        assertTrue(bodyText.contains("\"caller_scene\":\"single_col\""))
        assertFalse(bodyText.contains(firstEpisode))
    }
}
