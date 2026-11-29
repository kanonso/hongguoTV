// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
class DetailActionFocusTest {
    @Test
    fun downloadActionIsInTheDpadPathBetweenPlayAndFavorite() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val context = controller.get()
            fun view() = TextView(context).apply { id = View.generateViewId() }
            val producer = view()
            val play = view()
            val comments = view()
            val download = view()
            val favorite = view()
            val synopsis = view()
            val groups = List(4) { view() }
            val jump = view()
            val episodes = List(20) { view() }

            DetailActionFocus.wire(
                producer = producer,
                primary = listOf(play, comments),
                secondary = listOf(download, favorite, synopsis),
                groups = groups,
                jump = jump,
                episodes = episodes,
                selectedGroup = 1,
            )

            assertEquals(play.id, producer.nextFocusDownId)
            assertEquals(download.id, play.nextFocusDownId)
            assertEquals(comments.id, play.nextFocusRightId)
            assertEquals(play.id, download.nextFocusUpId)
            assertEquals(favorite.id, download.nextFocusRightId)
            assertEquals(groups[1].id, download.nextFocusDownId)
            assertEquals(download.id, favorite.nextFocusLeftId)
            assertEquals(synopsis.id, favorite.nextFocusRightId)
            assertEquals(groups[1].id, synopsis.nextFocusDownId)
            assertEquals(download.id, groups[1].nextFocusUpId)
            assertEquals(episodes.first().id, groups[1].nextFocusDownId)
            assertEquals(groups[1].id, episodes[0].nextFocusUpId)
            assertEquals(groups[3].id, jump.nextFocusLeftId)
            assertEquals(synopsis.id, jump.nextFocusUpId)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
