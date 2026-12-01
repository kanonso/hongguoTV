// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStrategyDefaultsTest {
    @Test
    fun builtInVideoDetailRouteMatchesPublishedUpstreamContract() {
        val route = videoDetailStrategyRoute(null, "armv7l")!!
        assertEquals("video_detail", route.id)
        assertEquals("https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/", route.url)
        assertEquals("v5", route.auth)
        assertEquals(312, route.field21)
        assertEquals("74532", route.values["version_code"])
        assertEquals("7.4.5.32", route.values["version_name"])
        assertEquals("25053RT47C", route.values["device_type"])
        assertEquals("armeabi-v7a", route.values["host_abi"])
        assertEquals("okhttp/4.12.0", route.headers["user-agent"])
        assertEquals("application/json", route.headers["accept"])
        assertTrue(route.body.isEmpty())
    }

    @Test
    fun runtimeAbiIsReflectedInRouteWithoutAssumingArm64() {
        assertEquals("armeabi-v7a", currentProcessHostAbi("armv7l"))
        assertEquals("armeabi-v7a", currentProcessHostAbi("armv8l"))
        assertEquals("arm64-v8a", currentProcessHostAbi("aarch64"))
        assertEquals("x86", currentProcessHostAbi("i686"))
        assertEquals("x86_64", currentProcessHostAbi("amd64"))
    }

    @Test
    fun signedPolicyRouteOverridesBuiltInRoute() {
        val configured = PlaybackStrategyRoute(
            id = "video_detail",
            enabled = true,
            order = 1,
            auth = "v5",
            url = "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/",
            values = mapOf("version_code" to "75555"),
            body = emptyMap(),
            headers = emptyMap(),
            field21 = 313,
        )
        val policy = PlaybackStrategyPolicy(2, "primary", "2026-11-30T00:00:00Z", null, listOf(configured))
        assertEquals(configured, videoDetailStrategyRoute(policy, "armv7l"))
    }

    @Test
    fun explicitPolicyDisableDoesNotReenableBuiltInRoute() {
        val configured = PlaybackStrategyRoute(
            id = "video_detail",
            enabled = false,
            order = 1,
            auth = "v5",
            url = null,
            values = emptyMap(),
            body = emptyMap(),
            headers = emptyMap(),
            field21 = null,
        )
        val policy = PlaybackStrategyPolicy(2, "primary", "2026-11-30T00:00:00Z", null, listOf(configured))
        assertNull(videoDetailStrategyRoute(policy, "armv7l"))
    }
}
