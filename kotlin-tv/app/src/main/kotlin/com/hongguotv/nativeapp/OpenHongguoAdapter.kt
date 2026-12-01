// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.Rendition
import com.hongguotv.core.Series
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.currentProcessHostAbi
import dev.openhongguo.ClientOptions
import dev.openhongguo.DiscoverOptions
import dev.openhongguo.SeriesSummary as OpenHongguoSeriesSummary
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.SearchOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * Android adapter for the official Apache-2.0 openhongguo SDK.
 *
 * The SDK owns a separate no-backup anonymous profile and its own network/signing stack.
 * All calls are made by the caller's background executor; this class bridges its suspend API
 * without blocking the Android main thread.
 */
internal fun probeOpenHongguoNativeLibrary(loadLibrary: () -> Unit): Throwable? =
    runCatching(loadLibrary).exceptionOrNull()

internal class OpenHongguoAdapter(context: Context) {
    private val appContext = context.applicationContext

    /**
     * Probe with Android's linker, not nativeLibraryDir. On API 23+ a correctly packaged
     * uncompressed/aligned .so may load directly from the APK without an extracted file.
     */
    private val nativeLoadFailure: Throwable? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        probeOpenHongguoNativeLibrary { System.loadLibrary("gojni") }
    }

    internal val isRuntimeAvailable: Boolean
        get() = nativeLoadFailure == null

    /** ABI of this app process, not merely the CPU ABI of the physical device. */
    internal val processAbi: String
        get() {
            val processIs64Bit = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && android.os.Process.is64Bit()
            val processAbis = if (processIs64Bit) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
            return currentProcessHostAbi(processAbis.firstOrNull() ?: System.getProperty("os.arch").orEmpty())
        }

    /** Short device-visible linker diagnostic for support; never includes URLs or credentials. */
    internal val runtimeFailureSummary: String
        get() = nativeLoadFailure?.let { failure ->
            (failure.javaClass.simpleName + ": " + failure.message.orEmpty())
                .replace(Regex("[\\r\\n\\u0000]"), " ")
                .take(160)
        }.orEmpty()

    private fun requireRuntime() {
        val failure = nativeLoadFailure ?: return
        throw IOException(
            "openhongguo Android SDK 原生函式庫載入失敗：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    }

    private val client: OpenhongguoClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OpenhongguoClient.create(
            appContext,
            ClientOptions(
                retryAttempts = 2,
                deviceResets = 1,
                logger = { /* SDK URLs are redacted; keep routine diagnostics out of UI/logcat. */ },
            ),
        )
    }
    private val cursorLock = Any()
    private val cursors = linkedMapOf<Pair<String, Int>, String>()
    private data class CachedDirectory(val expiresAtNanos: Long, val episodes: List<Pair<Int, String>>)
    private val directoryCacheLock = Any()
    private val completeDirectoryCache = linkedMapOf<Pair<String, Int>, CachedDirectory>()
    private val directoryCacheTtlNanos = 15L * 60L * 1_000_000_000L

    fun suggestions(keyword: String): List<String> {
        val normalized = keyword.trim().take(80)
        if (normalized.isBlank()) return emptyList()
        requireRuntime()
        return try {
            runBlocking(Dispatchers.IO) {
                client.suggest(normalized)
                    .map { it.text.ifBlank { it.keyword }.trim() }
                    .filter(String::isNotBlank)
                    .distinct()
                    .take(10)
            }
        } catch (failure: Exception) {
            throw IOException("openhongguo 搜索联想暂不可用", failure)
        }
    }

    fun search(keyword: String, page: Int): CatalogPage {
        require(keyword.isNotBlank() && keyword.length <= 80 && page in 1..100)
        requireRuntime()
        val normalized = keyword.trim()
        val cursor = synchronized(cursorLock) {
            if (page == 1) {
                cursors.keys.removeAll { it.first == normalized }
                null
            } else cursors[normalized to (page - 1)]
        }
        if (page > 1 && cursor.isNullOrBlank()) return CatalogPage(emptyList(), false)
        val result = try {
            runBlocking(Dispatchers.IO) {
                client.search(
                    normalized,
                    SearchOptions(cursor = cursor, pageSize = 20),
                )
            }
        } catch (failure: Exception) {
            throw IOException("openhongguo 搜索暂不可用", failure)
        }
        val items = result.items.mapNotNull(::toCatalogSeries).distinctBy { it.id }
        val next = result.cursor.takeIf { result.hasMore && it.isNotBlank() }
        synchronized(cursorLock) {
            if (next != null) cursors[normalized to page] = next
            while (cursors.size > 300) cursors.remove(cursors.keys.first())
        }
        return CatalogPage(items, next != null)
    }

    /** Browse the SDK public recommendation channel independently of Hongguo catalog. */
    fun discover(page: Int): CatalogPage {
        require(page in 1..100)
        requireRuntime()
        val key = "__openhongguo_discover__"
        val cursor = synchronized(cursorLock) {
            if (page == 1) {
                cursors.keys.removeAll { it.first == key }
                null
            } else cursors[key to (page - 1)]
        }
        if (page > 1 && cursor.isNullOrBlank()) return CatalogPage(emptyList(), false)
        val result = try {
            runBlocking(Dispatchers.IO) { client.discover(DiscoverOptions(cursor = cursor)) }
        } catch (failure: Exception) {
            throw IOException("openhongguo 推荐目录暂不可用", failure)
        }
        val items = result.items.mapNotNull(::toCatalogSeries).distinctBy { it.id }
        val next = result.cursor.takeIf { result.hasMore && it.isNotBlank() }
        synchronized(cursorLock) {
            if (next != null) cursors[key to page] = next
            while (cursors.size > 300) cursors.remove(cursors.keys.first())
        }
        return CatalogPage(items, next != null)
    }

    private fun toCatalogSeries(row: OpenHongguoSeriesSummary): Series? {
        val id = row.id.trim()
        val title = row.title.trim()
        if (!id.matches(Regex("[0-9]{6,30}")) || title.isBlank()) return null
        return Series(
            id = id,
            title = title,
            cover = safeHttps(row.coverUrl),
            description = row.description.trim(),
            badge = if (row.episodeCount > 0) "共 " + row.episodeCount + " 集" else "OpenHongguo",
            source = "openhongguo",
        )
    }
    private fun fetchSeriesBatchDetail(seriesId: String): dev.openhongguo.SeriesDetail {
        val details = try {
            runBlocking(Dispatchers.IO) { client.getSeriesBatch(listOf(seriesId)) }
        } catch (failure: Exception) {
            throw IOException("openhongguo 按红果剧集 ID 读取完整目录失败", failure)
        }
        return details.singleOrNull()
            ?: throw IOException("openhongguo 未返回与红果剧集 ID 对应的详情")
    }

    /**
     * Validate the batch detail returned for the exact upstream series ID.
     * Do not title-search across the community catalogue: same-title and multi-season
     * results are ambiguous, and large search result sets can exceed safe paging bounds.
     */
    private fun verifyCompleteSeriesDirectory(
        detail: dev.openhongguo.SeriesDetail,
        requestedSeriesId: String,
        expectedEpisodeCount: Int,
    ): List<Pair<Int, String>> {
        val series = detail.series
            ?: throw IOException("openhongguo 没有返回剧集详情")
        if (series.id != requestedSeriesId) {
            throw IOException("openhongguo 返回了不同剧集的目录，已拒绝映射")
        }
        if (series.episodeCount > 0 && series.episodeCount != expectedEpisodeCount) {
            throw IOException("openhongguo 总集数与红果原剧集不一致，已拒绝映射")
        }
        val rows = detail.episodes
        if (rows.any { it.seriesId != requestedSeriesId }) {
            throw IOException("openhongguo 分集所属剧集不一致，已拒绝映射")
        }
        // This TV detail model does not yet carry per-episode lock state. Fail closed rather than
        // silently dropping locked rows and renumbering the remaining episodes.
        if (rows.any { !it.playable }) {
            throw IOException("openhongguo 目录含不可播放分集；当前不能安全地显示为连续可播放目录")
        }
        val directory = rows.map { it.number to it.id }
        if (!OpenHongguoDirectoryPolicy.isCompleteDirectory(expectedEpisodeCount, directory)) {
            throw IOException("openhongguo 分集编号不连续、数量不符或 ID 重复，已拒绝映射")
        }
        return directory
    }

    /** Load the full directory by exact upstream series ID; no title-search mapping. */
    fun listPlayableEpisodes(seriesId: String): List<Pair<Int, String>> {
        require(seriesId.matches(Regex("[0-9]{6,30}")))
        requireRuntime()
        val detail = fetchSeriesBatchDetail(seriesId)
        val expectedCount = detail.series?.episodeCount?.takeIf { it in 1..10000 }
            ?: throw IOException("openhongguo 未提供可验证的总集数")
        return verifyCompleteSeriesDirectory(detail, seriesId, expectedCount)
    }

    /**
     * Resolve the Redguo series ID directly through getSeriesBatch([seriesId]).
     * The original Hongguo card ID is the join key; title matching is deliberately not used.
     */
    fun listCompleteEpisodeDirectoryBySeriesId(
        seriesId: String,
        expectedEpisodeCount: Int,
    ): List<Pair<Int, String>> {
        require(seriesId.matches(Regex("[0-9]{6,30}")))
        require(expectedEpisodeCount in 1..10000)
        requireRuntime()
        val cacheKey = seriesId to expectedEpisodeCount
        synchronized(directoryCacheLock) {
            val cached = completeDirectoryCache[cacheKey]
            if (cached != null && System.nanoTime() < cached.expiresAtNanos) return cached.episodes
            if (cached != null) completeDirectoryCache.remove(cacheKey)
        }

        val detail = fetchSeriesBatchDetail(seriesId)
        val verified = verifyCompleteSeriesDirectory(detail, seriesId, expectedEpisodeCount).toList()
        synchronized(directoryCacheLock) {
            while (completeDirectoryCache.size >= 100) {
                completeDirectoryCache.remove(completeDirectoryCache.keys.first())
            }
            completeDirectoryCache[cacheKey] = CachedDirectory(
                System.nanoTime() + directoryCacheTtlNanos,
                verified,
            )
        }
        return verified
    }

    /** Resolve one episode only after the exact-ID directory has passed all checks. */
    fun resolvePlaybackBySeriesId(
        seriesId: String,
        episodeNumber: Int,
        expectedEpisodeCount: Int,
    ): StreamLadder {
        require(episodeNumber in 1..expectedEpisodeCount)
        val directory = listCompleteEpisodeDirectoryBySeriesId(seriesId, expectedEpisodeCount)
        val episodeId = directory.getOrNull(episodeNumber - 1)
            ?.takeIf { it.first == episodeNumber }
            ?.second
            ?: throw IOException("openhongguo 没有对应集数，安全跳过该来源")
        return resolvePlayback(episodeId)
    }
    /** Resolve the complete SDK media model without discarding HLS, DASH or the separate audio track. */
    fun resolveMedia(episodeId: String): OpenHongguoResolvedMedia {
        require(episodeId.matches(Regex("[0-9]{1,30}")))
        requireRuntime()
        val result = try {
            runBlocking(Dispatchers.IO) { client.resolvePlayback(episodeId) }
        } catch (failure: Exception) {
            throw IOException("openhongguo 取源暂不可用", failure)
        }
        val key = result.contentKey?.key?.let(::decodeContentKey)
        val representations = result.playback.streams.mapNotNull { stream ->
            val url = safeHttps(stream.url)
            if (url.isBlank()) return@mapNotNull null
            val kind = when {
                stream.hls -> OpenHongguoMediaKind.HLS
                stream.dash -> OpenHongguoMediaKind.DASH
                else -> OpenHongguoMediaKind.PROGRESSIVE
            }
            OpenHongguoRepresentation(
                definition = stream.definition,
                quality = Regex("(\\d{3,4})").find(stream.definition)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                codec = stream.codec.ifBlank { "unknown" }.lowercase(),
                width = stream.width.takeIf { it > 0 },
                height = stream.height.takeIf { it > 0 },
                bitrate = stream.bitrate,
                size = stream.size,
                url = url,
                backupUrl = safeHttps(stream.backupUrl).ifBlank { null },
                kind = kind,
                protected = stream.protected,
                encryption = stream.encryption.lowercase(),
                contentKey = if (stream.protected && stream.encryption.equals("cenc-aes-ctr", true)) key?.clone() else null,
            )
        }
        if (representations.isEmpty()) {
            throw IOException(result.contentKeyError?.message ?: "openhongguo 没有可用的媒体 URL")
        }
        return OpenHongguoResolvedMedia(
            episodeId = result.playback.episodeId,
            expiresAt = result.playback.expiresAt,
            durationSeconds = result.playback.durationSeconds,
            audioUrl = safeHttps(result.playback.audioUrl),
            representations = representations,
            contentKeyError = result.contentKeyError?.message.orEmpty(),
        )
    }

    /** Resolve a complete, clear HLS representation for offline VOD download. */
    fun resolveHls(episodeId: String, maxQuality: Int): HlsDownloadPlan? {
        val media = resolveMedia(episodeId)
        val candidates = media.representations.filter {
            it.kind == OpenHongguoMediaKind.HLS && !it.protected && it.url.isNotBlank()
        }
        if (candidates.isEmpty()) return null
        val eligible = candidates.filter { it.quality in 1..maxQuality.coerceAtLeast(1) }
        val chosen = (eligible.ifEmpty { candidates }).maxWithOrNull(
            compareBy<OpenHongguoRepresentation> { it.quality }.thenBy { it.bitrate },
        ) ?: return null
        if (chosen.size > 2L * 1024 * 1024 * 1024) throw IOException("HLS 檔案超過 2 GB 下載上限")
        return HlsDownloadPlan(
            url = chosen.url,
            definition = chosen.definition,
            quality = chosen.quality,
            estimatedSize = chosen.size,
            backupUrl = chosen.backupUrl,
        )
    }

    /**
     * The current RemoteVideo playback reader accepts progressive MP4 streams only.
     * Keep that boundary explicit; HLS/DASH metadata remains available to the download pipeline.
     */
    fun resolvePlayback(episodeId: String): StreamLadder {
        val media = resolveMedia(episodeId)
        val rows = media.representations.mapNotNull { it.toProgressiveRendition() }
        if (rows.isEmpty()) {
            val formats = media.representations.map { it.kind }.distinct().joinToString("／") {
                when (it) {
                    OpenHongguoMediaKind.HLS -> "HLS"
                    OpenHongguoMediaKind.DASH -> "DASH"
                    OpenHongguoMediaKind.PROGRESSIVE -> "受保护或不兼容的 MP4"
                }
            }
            throw IOException(
                media.contentKeyError.ifBlank { "openhongguo 仅返回 $formats；当前播放器不接受这类串流" },
            )
        }
        return StreamLadder(rows)
    }

    private fun safeHttps(raw: String): String {
        val parsed = raw.trim().toHttpUrlOrNull() ?: return ""
        if (parsed.scheme != "https" || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.port != 443)
            return ""
        return parsed.toString()
    }

    private fun decodeContentKey(hex: String): ByteArray? {
        val value = hex.trim()
        if (value.length != 32 || !value.matches(Regex("[0-9a-fA-F]{32}"))) return null
        return ByteArray(16) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }
}
