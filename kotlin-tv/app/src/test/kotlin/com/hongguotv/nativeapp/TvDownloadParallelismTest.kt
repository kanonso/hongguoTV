// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

class TvDownloadParallelismTest {
    @Test
    fun identicalSeriesIdsFromDifferentProvidersNeverShareAGroup() {
        val hongguo = TvDownloadTask(
            id = "one", seriesId = "123456", seriesTitle = "同名剧", episodeId = "111",
            episodeNumber = 1, source = "hongguo", status = TvDownloadStatus.COMPLETED,
        )
        val community = hongguo.copy(id = "two", source = "openhongguo", episodeId = "222")
        assertEquals(false, downloadGroupKey(hongguo) == downloadGroupKey(community))
        assertEquals(downloadGroupKey(hongguo), downloadGroupKey(hongguo.copy(episodeNumber = 2)))
    }

    @Test
    fun fallbackSeriesAndNativeCommunitySeriesNeverShareAGroup() {
        val fallback = TvDownloadTask(
            id = "fallback", seriesId = "123456", seriesTitle = "同名剧",
            episodeId = "111", episodeNumber = 1, source = "openhongguo",
            seriesKey = "123456", status = TvDownloadStatus.COMPLETED,
        )
        val native = fallback.copy(
            id = "native", episodeId = "222", seriesKey = "openhongguo:123456",
        )
        val nextFallbackEpisode = fallback.copy(id = "fallback-2", episodeId = "112", episodeNumber = 2)

        assertEquals(false, downloadGroupKey(fallback) == downloadGroupKey(native))
        assertEquals(downloadGroupKey(fallback), downloadGroupKey(nextFallbackEpisode))
    }

    @Test
    fun legacyOpenHongguoTasksAreIsolatedWhenOriginalSeriesIdentityWasNotPersisted() {
        val legacy = TvDownloadTask(
            id = "legacy", seriesId = "123456", seriesTitle = "旧任务",
            episodeId = "111", episodeNumber = 1, source = "openhongguo",
            seriesKey = "legacy-openhongguo:123456", status = TvDownloadStatus.COMPLETED,
        )
        val native = legacy.copy(id = "native", seriesKey = "openhongguo:123456")
        val fallback = legacy.copy(id = "fallback", seriesKey = "123456")

        assertEquals(false, downloadGroupKey(legacy) == downloadGroupKey(native))
        assertEquals(false, downloadGroupKey(legacy) == downloadGroupKey(fallback))
    }

    @Test
    fun activePlaybackCapsDownloadsToOneWorkerAndRestoresTheUserLimitAfterwards() {
        assertEquals(1, effectiveDownloadLimit(1, playbackActive = true))
        assertEquals(1, effectiveDownloadLimit(3, playbackActive = true))
        assertEquals(3, effectiveDownloadLimit(3, playbackActive = false))
    }

    @Test
    fun configuredLimitDeterminesAvailableWorkers() {
        assertEquals(1, downloadWorkerSlots(1, 0))
        assertEquals(0, downloadWorkerSlots(1, 1))
        assertEquals(2, downloadWorkerSlots(3, 1))
        assertEquals(1, downloadWorkerSlots(3, 2))
        assertEquals(0, downloadWorkerSlots(2, 3))
    }

    @Test
    fun configuredLimitIsClampedToOneThroughThreeWorkers() {
        assertEquals(1, downloadWorkerSlots(0, 0))
        assertEquals(3, downloadWorkerSlots(99, 0))
        assertEquals(0, downloadWorkerSlots(-5, 1))
    }
}
