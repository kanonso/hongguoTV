// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.util.Log
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.PlaybackResolver
import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import dev.openhongguo.ClientOptions
import dev.openhongguo.ErrorCode
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.OpenhongguoException
import dev.openhongguo.PlaybackResult
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * openhongguo adapter for the app's existing progressive-MP4 Media3 pipeline.
 *
 * The SDK owns its anonymous-device profile and rotation policy. This adapter intentionally does
 * not persist or log media URLs, device tokens, or content keys.
 */
internal class OpenHongguoPlaybackResolver(context: Context) : PlaybackResolver {
    private val appContext = context.applicationContext
    private val client: OpenhongguoClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OpenhongguoClient.create(
            appContext,
            ClientOptions(
                retryAttempts = 3,
                deviceResets = 2,
                logger = { line -> Log.i(TAG, "SDK $line") },
            ),
        )
    }

    override fun resolve(episodeId: String, speculative: Boolean): StreamLadder {
        val timeoutMs = if (speculative) SPECULATIVE_TIMEOUT_MS else PLAYBACK_TIMEOUT_MS
        val result = try {
            runBlocking(Dispatchers.IO) {
                withTimeout(timeoutMs) { client.resolvePlayback(episodeId) }
            }
        } catch (problem: TimeoutCancellationException) {
            throw SocketTimeoutException("openhongguo 播放取源逾時").apply { initCause(problem) }
        } catch (problem: CancellationException) {
            throw InterruptedIOException("播放请求已取消").apply { initCause(problem) }
        } catch (problem: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("播放请求已取消").apply { initCause(problem) }
        } catch (problem: OpenhongguoException) {
            throw IOException("openhongguo 播放取源失败（${problem.code.name}）", problem)
        } catch (problem: LinkageError) {
            throw IOException("openhongguo 原生函式庫載入失敗", problem)
        }

        return result.toProgressiveStreamLadder().also { ladder ->
            Log.i(TAG, "SDK playback resolved episode=$episodeId progressiveStreams=${ladder.renditions.size}")
        }
    }

    private companion object {
        const val TAG = "HongguoTV"
        const val SPECULATIVE_TIMEOUT_MS = 1_700L
        const val PLAYBACK_TIMEOUT_MS = 9_000L
    }
}

/** Pure mapping function so SDK field-to-player compatibility can be unit tested. */
internal fun PlaybackResult.toProgressiveStreamLadder(): StreamLadder {
    val playback = playback
    val contentKey = contentKey?.key?.let(::decodeContentKey)

    val needsKey = playback.protected || playback.streams.any { it.protected }
    if (needsKey && contentKey == null) {
        val code = contentKeyError?.code?.name ?: ErrorCode.UNKNOWN.name
        throw IOException("此集為加密播放模型，但 SDK 未提供可用內容金鑰（$code）")
    }

    val renditions = playback.streams.mapNotNull { stream ->
        // The current RemoteVideo DataSource is a byte-range progressive MP4 reader. HLS and DASH
        // require their respective Media3 sources and must not be mistaken for a single MP4 file.
        if (stream.hls || stream.dash) return@mapNotNull null

        val url = stream.url.trim()
        if (!url.startsWith("https://") && !url.startsWith("http://")) return@mapNotNull null

        val codec = stream.codec.trim().lowercase()
        if (codec in UNSUPPORTED_VVC_CODECS) return@mapNotNull null

        Rendition(
            quality = ContentRepository.qualityNumber(stream.definition.ifBlank { stream.quality }),
            codec = codec,
            width = stream.width.takeIf { it > 0 },
            height = stream.height.takeIf { it > 0 },
            url = url,
            key = if (playback.protected || stream.protected) contentKey?.copyOf() else null,
            backupUrl = stream.backupUrl.trim().takeIf {
                it.startsWith("https://") || it.startsWith("http://")
            },
        )
    }

    if (renditions.isEmpty()) {
        throw IOException("openhongguo 沒有提供目前播放器可用的漸進式 MP4 碼流")
    }
    return StreamLadder(renditions)
}

private fun decodeContentKey(hex: String): ByteArray? {
    val value = hex.trim()
    if (value.length != 32 || value.any { it.digitToIntOrNull(16) == null }) return null
    return ByteArray(16) { index ->
        value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

private val UNSUPPORTED_VVC_CODECS = setOf("bytevc2", "bvc2", "vvc", "h266")
