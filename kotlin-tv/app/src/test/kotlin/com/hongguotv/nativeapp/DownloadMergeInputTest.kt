// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class DownloadMergeInputTest {
    @Test
    fun encodedMergeInputRetainsItsDownloadTaskId() {
        val id = "2d05ae48-1f76-4fd1-8b8d-7c5801a347ad"
        val task = TvDownloadTask(
            id = id,
            seriesId = "123456",
            seriesTitle = "測試短劇",
            episodeId = "987654",
            episodeNumber = 2,
            source = "hongguo",
            status = TvDownloadStatus.COMPLETED,
            filePath = "/data/user/0/com.hongguotv/files/downloads/episode.mp4",
            exportedUri = "content://downloads/tree/episode",
        )

        assertEquals(id, decodeDownloadMergeTaskId(encodeDownloadMergeInput(task)))
    }

    @Test
    fun mergeInputRejectsMalformedOrLegacyTaskIds() {
        assertNull(decodeDownloadMergeTaskId("""{"taskId":"../outside"}"""))
        assertNull(decodeDownloadMergeTaskId("""{"path":"/downloads/old.mp4"}"""))
        assertNull(decodeDownloadMergeTaskId("not-json"))
    }
}
