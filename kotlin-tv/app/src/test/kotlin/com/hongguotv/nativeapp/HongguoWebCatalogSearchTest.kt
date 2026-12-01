// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Application
import com.hongguotv.core.Series
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class HongguoWebCatalogSearchTest {
    private fun helper(server: MockWebServer): HongguoWebSdkHelper {
        val app = RuntimeEnvironment.getApplication<Application>()
        val settings = HongguoWebSdkSettings(app)
        settings.save(server.url("/").toString(), "catalog-secret")
        return HongguoWebSdkHelper(settings)
    }

    @Test
    fun searchCallsOnlyTheConfiguredHongguoWebCatalogueAndMapsItems() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "source":"hongguo",
                      "page":2,
                      "hasMore":true,
                      "items":[
                        {
                          "id":"1234567890123",
                          "title":"測試短劇",
                          "cover":"https://cdn.example.test/cover.jpg",
                          "desc":"劇情簡介",
                          "remarks":"更新至 12 集",
                          "tags":["都市","愛情"]
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            val page = helper(server).search("測試短劇", 2)
            val request = server.takeRequest()

            assertEquals("GET", request.method)
            assertEquals("/api/search", request.requestUrl?.encodedPath)
            assertEquals("hongguo", request.requestUrl?.queryParameter("source"))
            assertEquals("測試短劇", request.requestUrl?.queryParameter("q"))
            assertEquals("2", request.requestUrl?.queryParameter("page"))
            assertEquals("Bearer catalog-secret", request.getHeader("Authorization"))
            assertEquals(1, page.items.size)
            assertEquals("hongguo_web", page.items.single().source)
            assertEquals("1234567890123", page.items.single().id)
            assertEquals("測試短劇", page.items.single().title)
            assertEquals("都市/愛情", page.items.single().tags)
            assertTrue(page.hasMore)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun detailUsesTheSameHelperProviderAndMapsItsEpisodeDirectory() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "source":"hongguo",
                      "id":"1234567890123",
                      "title":"測試短劇",
                      "cover":"https://cdn.example.test/cover.jpg",
                      "desc":"劇情簡介",
                      "remarks":"共 2 集",
                      "tags":["都市"],
                      "episodes":[
                        {"id":"987654321001","name":"第 1 集"},
                        {"id":"987654321002","name":"第 2 集"}
                      ]
                    }
                    """.trimIndent(),
                ),
            )
            val series = Series(
                id = "1234567890123",
                title = "測試短劇",
                source = "hongguo_web",
            )

            val detail = helper(server).detail(series)
            val request = server.takeRequest()

            assertEquals("/api/detail", request.requestUrl?.encodedPath)
            assertEquals("hongguo", request.requestUrl?.queryParameter("source"))
            assertEquals(series.id, request.requestUrl?.queryParameter("id"))
            assertEquals("Bearer catalog-secret", request.getHeader("Authorization"))
            assertEquals("hongguo_web", detail.series.source)
            assertEquals("hongguo_web", detail.episodeSource)
            assertEquals(listOf("987654321001", "987654321002"), detail.episodes)
            assertEquals("共 2 集", detail.series.badge)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun emptyCatalogueResultsStayEmptyAndNeverInventPagination() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"source":"hongguo","page":1,"hasMore":false,"items":[]}""",
                ),
            )
            val page = helper(server).search("不存在的劇名", 1)
            assertTrue(page.items.isEmpty())
            assertFalse(page.hasMore)
        } finally {
            server.shutdown()
        }
    }
}
