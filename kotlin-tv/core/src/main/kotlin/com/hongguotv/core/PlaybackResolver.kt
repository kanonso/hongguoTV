// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException

/**
 * Resolves one episode to the same progressive rendition ladder consumed by the Media3 pipeline.
 * Implementations may use a platform SDK; the JVM core deliberately has no Android dependency.
 */
fun interface PlaybackResolver {
    @Throws(IOException::class)
    fun resolve(episodeId: String, speculative: Boolean): StreamLadder
}
