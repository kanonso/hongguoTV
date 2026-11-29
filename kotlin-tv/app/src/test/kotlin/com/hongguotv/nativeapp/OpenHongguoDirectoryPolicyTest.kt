// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenHongguoDirectoryPolicyTest {
    @Test
    fun expectedCountRequiresAnExplicitEpisodeBadge() {
        assertEquals(154, OpenHongguoDirectoryPolicy.expectedCountFromBadge("全 154 集"))
        assertEquals(12, OpenHongguoDirectoryPolicy.expectedCountFromBadge("更新至第12集"))
        assertNull(OpenHongguoDirectoryPolicy.expectedCountFromBadge("玄幻 · 仙侠"))
    }

    @Test
    fun exactIdDirectoryMustContainEveryEpisodeInNumberOrder() {
        val episodes = (1..3).map { it to (1000 + it).toString() }
        assertTrue(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, episodes))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(4, episodes))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, listOf(1 to "1001", 3 to "1003", 2 to "1002")))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, listOf(1 to "1001", 2 to "1001", 3 to "1003")))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, listOf(1 to "1001", 2 to "1002", 3 to "bad")))
    }

    @Test
    fun missingMiddleEpisodeIsNotSilentlyRenumbered() {
        // Filtering a locked/unplayable episode must not turn original episodes 1,3,4 into 1,2,3.
        val filtered = listOf(1 to "1001", 3 to "1003", 4 to "1004")
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, filtered))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(4, filtered))
    }

    @Test
    fun duplicateAndOutOfRangeEpisodeNumbersAreRejected() {
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, listOf(1 to "1001", 1 to "1002", 3 to "1003")))
        assertFalse(OpenHongguoDirectoryPolicy.isCompleteDirectory(3, listOf(0 to "1000", 2 to "1002", 3 to "1003")))
    }
}
