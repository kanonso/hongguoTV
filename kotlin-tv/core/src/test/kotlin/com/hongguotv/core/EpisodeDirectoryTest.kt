package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeDirectoryTest {
    private val seriesId = "7709114780467858456"
    private val ids = listOf("1001", "1002", "1003")

    private fun web(
        episodes: List<String>? = listOf("v1_a", "v1_b", "v1_c"),
        count: Int = 3,
    ): String {
        val detail = JSONObject().put("series_id", seriesId).put("series_name", "目录测试")
            .put("series_cover", "https://example.test/cover.jpg").put("series_intro", "简介")
            .put("episode_cnt", count)
        episodes?.let { detail.put("vid_list", JSONArray(it)) }
        return "<script>_ROUTER_DATA=" + JSONObject().put(
            "loaderData",
            JSONObject().put("detail_page", JSONObject().put("seriesDetail", detail)),
        ) + ";</script>"
    }

    private fun appDetail(
        rows: List<String> = listOf(
            """{"vid":9007199254740993123,"vid_index":1,"series_id":$seriesId}""",
            """{"vid":9007199254740993124,"vid_index":2,"series_id":$seriesId}""",
            """{"vid":9007199254740993125,"vid_index":3,"series_id":$seriesId}""",
        ),
        count: Int = 3,
    ): String =
        """{"code":0,"data":{"video_data":{"series_id":$seriesId,"episode_cnt":$count,"video_list":[${rows.joinToString(",")}]}}}"""

    private fun appPolicy(): PlaybackStrategyPolicy = PlaybackStrategyPolicy(
        revision = 2,
        keyId = "test",
        issuedAt = "2026-11-29T00:00:00Z",
        expiresAt = null,
        routes = listOf(
            PlaybackStrategyRoute(
                id = "video_detail",
                enabled = true,
                order = 10,
                auth = "v5",
                url = "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/",
                values = mapOf(
                    "aid" to "8662",
                    "app_name" to "novelread",
                    "version_code" to "74532",
                    "version_name" to "7.4.5.32",
                    "update_version_code" to "74532",
                    "manifest_version_code" to "74532",
                    "os" to "android",
                    "ssmix" to "a",
                    "channel" to "update_64",
                    "device_platform" to "android",
                    "device_type" to "25053RT47C",
                    "device_brand" to "Redmi",
                    "os_version" to "16",
                    "os_api" to "36",
                    "ac" to "wifi",
                    "language" to "zh",
                    "host_abi" to "arm64-v8a",
                ),
                body = emptyMap(),
                headers = mapOf(
                    "user-agent" to "com.phoenix.read/74532 (Android 16)",
                    "accept" to "application/json",
                ),
                field21 = 312,
            ),
        ),
    )

    private fun disabledVideoDetailPolicy(): PlaybackStrategyPolicy = PlaybackStrategyPolicy(
        revision = 3,
        keyId = "test",
        issuedAt = "2026-11-30T00:00:00Z",
        expiresAt = null,
        routes = listOf(
            PlaybackStrategyRoute(
                id = "video_detail",
                enabled = false,
                order = 10,
                auth = "v5",
                url = null,
                values = emptyMap(),
                body = emptyMap(),
                headers = emptyMap(),
                field21 = null,
            ),
        ),
    )

    private fun repository(
        requests: MutableList<Request>,
        page: String = web(),
        app: String = appDetail(),
        strategy: PlaybackStrategyPolicy? = null,
    ): ContentRepository {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val responseBody = when {
                request.url.encodedPath == "/detail" -> page
                request.url.encodedPath.endsWith("/video_detail/v1/") -> app
                else -> throw AssertionError("Unexpected legacy or unknown red-fruit request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responseBody.toResponseBody()).build()
        }.build()
        return ContentRepository(
            http,
            playbackSession = PlaybackDeviceSession {
                DeviceRegister.Registered("1234567890123456789", "2234567890123456789")
            },
            playbackStrategy = { strategy },
        )
    }

    @Test
    fun completeNumericWebsiteDirectoryIsUsedOnlyAsPublicFallback() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests, page = web(ids), strategy = disabledVideoDetailPolicy()).detail(seriesId)
        assertEquals(ids, detail.episodes)
        assertEquals("目录测试", detail.series.title)
        assertEquals("https://example.test/cover.jpg", detail.series.cover)
        assertEquals("简介", detail.series.description)
        assertEquals(1, requests.size)
        assertEquals("/detail", requests.single().url.encodedPath)
    }

    @Test
    fun signedOfficialAppVideoDetailRouteIsUsedBeforeWebsitePreview() {
        val requests = mutableListOf<Request>()
        val detail = repository(requests, strategy = appPolicy()).detail(seriesId)
        assertEquals(
            listOf("9007199254740993123", "9007199254740993124", "9007199254740993125"),
            detail.episodes,
        )
        assertEquals(2, requests.size)
        val appRequest = requests.last()
        assertEquals("POST", appRequest.method)
        assertEquals("/novel/player/video_detail/v1/", appRequest.url.encodedPath)
        assertNotNull(appRequest.header("x-medusa"))
        assertNotNull(appRequest.header("x-helios"))
    }

    @Test
    fun explicitlyDisabledVideoDetailDoesNotCallOfficialDirectoryApi() {
        val requests = mutableListOf<Request>()
        try {
            repository(requests, page = web(), strategy = disabledVideoDetailPolicy()).detail(seriesId)
            fail("A preview-only website directory must not be accepted as complete")
        } catch (failure: IOException) {
            assertTrue(failure.message.orEmpty().contains("video_detail"))
        }
        assertEquals(1, requests.size)
        assertEquals(listOf("/detail"), requests.map { it.url.encodedPath })
    }

    @Test
    fun truncatedNumericWebsitePreviewIsRejected() {
        val requests = mutableListOf<Request>()
        try {
            repository(requests, page = web(listOf("1001", "1002")), strategy = disabledVideoDetailPolicy()).detail(seriesId)
            fail("A truncated directory must not be shown as complete")
        } catch (_: IOException) {
            // Expected: the signed policy explicitly disables the built-in App route.
        }
        assertEquals(listOf("/detail"), requests.map { it.url.encodedPath })
    }

    @Test
    fun signedAppDirectoryMustMatchSeriesCountAndSequence() {
        val requests = mutableListOf<Request>()
        val duplicateRows = listOf(
            """{"vid":9007199254740993123,"vid_index":1,"series_id":$seriesId}""",
            """{"vid":9007199254740993123,"vid_index":2,"series_id":$seriesId}""",
            """{"vid":9007199254740993125,"vid_index":3,"series_id":$seriesId}""",
        )
        try {
            repository(requests, strategy = appPolicy(), app = appDetail(duplicateRows)).detail(seriesId)
            fail("Duplicate episode IDs must be rejected")
        } catch (failure: IOException) {
            assertTrue((failure.cause?.message ?: failure.message).orEmpty().contains("重复"))
        }
        assertEquals(2, requests.size)
    }

    @Test
    fun appDirectoryWithWrongSeasonIdIsRejected() {
        val requests = mutableListOf<Request>()
        val otherSeries = "7709114780467858457"
        val response = appDetail().replace(seriesId, otherSeries)
        try {
            repository(requests, strategy = appPolicy(), app = response).detail(seriesId)
            fail("A different series ID must not be mapped")
        } catch (failure: IOException) {
            assertTrue((failure.cause?.message ?: failure.message).orEmpty().contains("不同剧集"))
        }
        assertEquals(2, requests.size)
    }

    @Test
    fun explicitDisablePreventsDirectoryApiWhenWebsiteHasOnlyObfuscatedPreviewIds() {
        val requests = mutableListOf<Request>()
        try {
            repository(requests, page = web(), strategy = disabledVideoDetailPolicy()).detail(seriesId)
            fail("Obfuscated previews must not be treated as playable episode IDs")
        } catch (_: IOException) {
            // Expected because this test explicitly disables the built-in video_detail route.
        }
        assertTrue(requests.none { it.url.encodedPath == "/reading/bookapi/directory/all_items/v/" })
        assertTrue(requests.none { it.url.encodedPath == "/novel/player/video_detail/v1/" })
    }
}
