// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.View

/** Explicit D-pad graph for the detail actions and episode selector. */
internal object DetailActionFocus {
    fun wire(
        producer: View,
        primary: List<View>,
        secondary: List<View>,
        groups: List<View>,
        jump: View,
        episodes: List<View>,
        selectedGroup: Int,
    ) {
        require(primary.isNotEmpty())
        require(secondary.isNotEmpty())
        require(groups.isNotEmpty())
        val group = selectedGroup.coerceIn(groups.indices)
        producer.nextFocusDownId = primary.first().id
        primary.forEachIndexed { index, view ->
            view.nextFocusUpId = producer.id
            view.nextFocusLeftId = primary.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusRightId = primary.getOrNull(index + 1)?.id ?: view.id
            view.nextFocusDownId = secondary[minOf(index, secondary.lastIndex)].id
        }
        secondary.forEachIndexed { index, view ->
            view.nextFocusUpId = primary[minOf(index, primary.lastIndex)].id
            view.nextFocusLeftId = secondary.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusRightId = secondary.getOrNull(index + 1)?.id ?: view.id
            view.nextFocusDownId = groups[group].id
        }
        groups.forEachIndexed { index, view ->
            view.nextFocusLeftId = groups.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusRightId = groups.getOrNull(index + 1)?.id ?: jump.id
            view.nextFocusUpId = secondary.first().id
            view.nextFocusDownId = episodes.firstOrNull()?.id ?: view.id
        }
        jump.nextFocusLeftId = groups.last().id
        jump.nextFocusUpId = secondary.last().id
        jump.nextFocusDownId = episodes.firstOrNull()?.id ?: jump.id
        episodes.take(10).forEach { it.nextFocusUpId = groups[group].id }
    }
}
