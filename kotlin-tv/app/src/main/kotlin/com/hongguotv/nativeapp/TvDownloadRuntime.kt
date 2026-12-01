// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.media3.common.util.UnstableApi
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.PlaybackDeviceSession
import java.io.IOException
import java.io.InterruptedIOException

private class DownloadStreamOpener(context: Context) {
    private val app = context.applicationContext
    private val strategyPack = PlaybackStrategyPackManager(app)
    private val repository = ContentRepository(
        playbackSession = PlaybackDeviceSession.shared,
        playbackStrategy = { strategyPack.policy() },
    )
    private val adapter = OpenHongguoAdapter(app)
    private val sdkHelperSettings = HongguoWebSdkSettings(app)
    private val sdkHelper = HongguoWebSdkHelper(sdkHelperSettings)
    private val sourceSettings = PlaybackSourceSettings(app, adapter.isRuntimeAvailable, sdkHelperSettings)
    private val qualitySettings = PlaybackQualitySettings(app)
    private val recentSources = PlaybackSourceCache()

    init {
        CodecCapabilities.init(app)
    }

    fun resolveHls(
        seriesId: String,
        episodeId: String,
        seriesTitle: String,
        episodeNumber: Int,
        episodeCount: Int,
        source: String,
        maxQuality: Int,
    ): HlsDownloadPlan? {
        if (source != "openhongguo") return null
        return try {
            adapter.resolveHls(episodeId, maxQuality)
        } catch (failure: Exception) {
            if (failure is InterruptedException ||
                failure is InterruptedIOException && failure.message == "播放请求已取消"
            ) throw failure
            // HLS is an optional optimization. If the community provider cannot supply a clear
            // VOD playlist, continue through the same verified MP4 source ladder instead of
            // failing the download before the SDK-helper fallback gets a chance.
            android.util.Log.i("HongguoTV", "OpenHongguo HLS unavailable; trying progressive source ladder")
            null
        }
    }

    fun open(
        seriesId: String,
        episodeId: String,
        seriesTitle: String,
        episodeNumber: Int,
        episodeCount: Int,
        source: String,
        maxQuality: Int,
    ): OpenedStream {
        val enabled = sourceSettings.enabled()
        val selected = when (source) {
            "openhongguo" -> enabled.intersect(setOf("openhongguo", "sdk"))
            "hongguo_web" -> enabled.intersect(setOf("sdk"))
            else -> enabled
        }
        return openStream(
            repository.http,
            repository,
            episodeId,
            maxQuality,
            CodecCapabilities::supports,
            recentSources,
            strictQuality = qualitySettings.isLocked,
            sourceOrder = sourceSettings.order(),
            enabledSources = selected,
            openHongguoLadder = {
                when (source) {
                    "openhongguo" -> adapter.resolvePlayback(episodeId)
                    "hongguo" -> adapter.resolvePlaybackBySeriesId(seriesId, episodeNumber, episodeCount)
                    else -> throw IOException("此下載來源不使用 OpenHongguo 播放")
                }
            },
            sdkHelperLadder = { sdkHelper.resolvePlayback(episodeId, maxQuality) },
        ) { track -> track == null || CodecCapabilities.supports(track) }
            ?: throw IOException("没有电视可播放的清晰度")
    }
}

/** A single process-wide queue using only application-context dependencies. */
@UnstableApi
internal object TvDownloadRuntime {
    @Volatile private var instance: TvDownloadManager? = null
    @Volatile private var hlsStore: HlsOfflineStore? = null

    fun get(context: Context, schedulePending: Boolean = false): TvDownloadManager {
        val app = context.applicationContext
        val value = instance ?: synchronized(this) {
            instance ?: run {
                val opener = DownloadStreamOpener(app)
                val offlineHls = HlsOfflineStore(app)
                hlsStore = offlineHls
                TvDownloadManager(
                    app,
                    open = { seriesId, episodeId, title, number, count, source, quality ->
                        opener.open(seriesId, episodeId, title, number, count, source, quality)
                    },
                    openHls = { seriesId, episodeId, title, number, count, source, quality ->
                        opener.resolveHls(seriesId, episodeId, title, number, count, source, quality)
                    },
                    hlsStore = offlineHls,
                    requestExecution = { DownloadTransferScheduler.request(app) },
                ).also { instance = it }
            }
        }
        if (schedulePending && value.hasRunnableTasks()) DownloadTransferScheduler.request(app)
        return value
    }

    fun createHlsMediaSource(context: Context, taskId: String, offlineUri: String): androidx.media3.exoplayer.hls.HlsMediaSource {
        get(context)
        val store = hlsStore ?: throw IOException("HLS 离线快取尚未初始化")
        return store.createMediaSource(taskId, offlineUri)
    }
}

/** Prefer quota-exempt user-initiated transfer jobs; old Android TV uses a visible FGS fallback. */
@UnstableApi
internal object DownloadTransferScheduler {
    private const val JOB_ID = 0x48475456
    @Volatile private var uidtScheduled = false

    fun request(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 34 && runCatching { scheduleUidt(app) }.getOrDefault(false)) return
        val intent = Intent(app, TvDownloadLegacyForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
    }

    @androidx.annotation.RequiresApi(34)
    private fun scheduleUidt(context: Context): Boolean = synchronized(this) {
        if (uidtScheduled) return@synchronized true
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
        if (scheduler.allPendingJobs.any { it.id == JOB_ID }) {
            uidtScheduled = true
            return@synchronized true
        }
        val info = android.app.job.JobInfo.Builder(
            JOB_ID,
            ComponentName(context, TvDownloadTransferJobService::class.java),
        )
            .setUserInitiated(true)
            .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY)
            .build()
        if (scheduler.schedule(info) != android.app.job.JobScheduler.RESULT_SUCCESS) return@synchronized false
        uidtScheduled = true
        true
    }

    fun jobStarted() { uidtScheduled = true }
    fun jobStopped(rescheduled: Boolean) { if (!rescheduled) uidtScheduled = false }
}
