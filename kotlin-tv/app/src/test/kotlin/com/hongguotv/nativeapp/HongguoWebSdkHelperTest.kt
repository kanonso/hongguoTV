// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HongguoWebSdkHelperTest {
    @Test
    fun acceptsLocalHttpAndHttpsEndpointsButRejectsUnsafeUrlParts() {
        assertEquals(
            "http://192.168.1.10:8787",
            HongguoWebSdkSettings.normalizeBaseUrl("  http://192.168.1.10:8787/  "),
        )
        assertEquals(
            "https://nas.example.test:9443/hongguo",
            HongguoWebSdkSettings.normalizeBaseUrl("https://nas.example.test:9443/hongguo/"),
        )
        assertNull(HongguoWebSdkSettings.normalizeBaseUrl("ftp://nas.example.test"))
        assertNull(HongguoWebSdkSettings.normalizeBaseUrl("https://user:pass@nas.example.test"))
        assertNull(HongguoWebSdkSettings.normalizeBaseUrl("https://nas.example.test/?token=secret"))
        assertNull(HongguoWebSdkSettings.normalizeBaseUrl("https://nas.example.test/#fragment"))
    }

    @Test
    fun createsServerDecryptedRangeTiersAndCarriesTheAccessTokenOnlyAsAt() {
        val ladder = buildHongguoWebSdkLadder(
            baseUrl = "http://192.168.1.10:8787/",
            token = "tv token&secret",
            episodeId = "123456789012345",
            maxQuality = 720,
        )
        val rows = ladder.renditions
        assertEquals(listOf(720, 540, 480, 360, 360), rows.map { it.quality })
        assertEquals(listOf("sdk", "sdk", "sdk", "sdk", "sdk"), rows.map { it.source })
        assertEquals("h264", rows.last().codec)
        assertTrue(rows.last().url.contains("q=compat"))
        assertTrue(rows.all { it.authorization == "Bearer tv token&secret" })
        assertTrue(rows.first().toString().contains("<redacted>"))
        assertFalse(rows.first().toString().contains("tv token&secret"))
        assertTrue(HongguoWebSdkEndpoint("http://192.168.1.10:8787", "tv token&secret").toString().contains("<redacted>"))

        val parsed = rows.first().url.toHttpUrlOrNull()!!
        assertEquals("/api/stream/123456789012345", parsed.encodedPath)
        assertEquals("720p", parsed.queryParameter("q"))
        assertNull(parsed.queryParameter("at"))
        assertFalse(rows.any { it.url.contains("tv token") })
    }

    @Test
    fun capsQualityToTheSelectedRangeAndKeepsCompatAsLastResort() {
        val ladder = buildHongguoWebSdkLadder(
            baseUrl = "https://nas.example.test:9443/hg",
            token = "",
            episodeId = "9988776655",
            maxQuality = 480,
        )
        assertEquals(listOf(480, 360, 360), ladder.renditions.map { it.quality })
        assertTrue(ladder.renditions.first().url.startsWith("https://nas.example.test:9443/hg/api/stream/"))
        assertTrue(ladder.renditions.none { it.url.contains("at=") })
        assertTrue(ladder.renditions.all { it.authorization == null })
        assertEquals("compat", ladder.renditions.last().url.toHttpUrlOrNull()!!.queryParameter("q"))
    }

    @Test
    fun rejectsInvalidEpisodeIdsBeforeBuildingAnEndpoint() {
        try {
            buildHongguoWebSdkLadder("http://192.168.1.10:8787", "", "not-an-id", 720)
            throw AssertionError("invalid episode id must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("episodeId"))
        }
    }
}
