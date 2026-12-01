// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.documentfile.provider.DocumentFile
import androidx.media3.transformer.Effects
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import org.json.JSONArray

internal enum class TvSeasonMergePreset(
    val id: String,
    val title: String,
    val height: Int,
    val videoBitrate: Int,
    val audioBitrate: Int,
) {
    COMPACT("compact", "省空間 · 480p", 480, 450_000, 48_000),
    BALANCED("balanced", "均衡 · 720p", 720, 850_000, 64_000),
    HIGH("high", "清晰 · 1080p", 1080, 1_500_000, 96_000);

    companion object {
        fun fromId(id: String): TvSeasonMergePreset =
            values().firstOrNull { it.id == id } ?: COMPACT
    }
}

internal data class TvSeasonMergeSnapshot(
    val status: String,
    val title: String,
    val progress: Int,
    val outputPath: String,
    val outputUri: String,
    val destinationUri: String,
    val error: String,
    val inputPaths: List<String>,
    val presetId: String = TvSeasonMergePreset.COMPACT.id,
)

internal object TvSeasonMergeState {
    const val PREFS = "tv-season-merge"
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context): TvSeasonMergeSnapshot {
        val p = prefs(context)
        val paths = runCatching {
            val json = JSONArray(p.getString("input_paths", "[]"))
            List(json.length()) { json.getString(it) }
        }.getOrDefault(emptyList())
        return TvSeasonMergeSnapshot(
            status = p.getString("status", "IDLE").orEmpty(),
            title = p.getString("title", "").orEmpty(),
            progress = p.getInt("progress", 0).coerceIn(0, 100),
            outputPath = p.getString("output_path", "").orEmpty(),
            outputUri = p.getString("output_uri", "").orEmpty(),
            destinationUri = p.getString("destination_uri", "").orEmpty(),
            error = p.getString("error", "").orEmpty(),
            inputPaths = paths,
            presetId = p.getString("preset_id", TvSeasonMergePreset.COMPACT.id).orEmpty(),
        )
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun write(
        context: Context,
        status: String,
        title: String,
        paths: List<String>,
        destinationUri: String,
        progress: Int = 0,
        outputPath: String = "",
        outputUri: String = "",
        error: String = "",
        presetId: String = TvSeasonMergePreset.COMPACT.id,
    ) {
        val json = JSONArray().apply { paths.forEach { put(it) } }
        prefs(context).edit()
            .putString("status", status)
            .putString("title", title)
            .putString("input_paths", json.toString())
            .putString("destination_uri", destinationUri)
            .putInt("progress", progress.coerceIn(0, 100))
            .putString("output_path", outputPath)
            .putString("output_uri", outputUri)
            .putString("error", error.take(500))
            .putString("preset_id", TvSeasonMergePreset.fromId(presetId).id)
            .apply()
    }

    /**
     * Delete only the merged output owned by this app, plus its SAF export.
     * Source episodes are handled separately after a successful merge.
     */
    fun deleteOutput(context: Context): String? {
        val state = read(context)
        return try {
            val root = File(context.filesDir, "downloads/merged").canonicalFile
            if (state.outputPath.isNotBlank()) {
                val candidate = File(state.outputPath).canonicalFile
                if (!candidate.path.startsWith(root.path + File.separator)) {
                    throw IOException("合併檔路徑不在 App 合併目錄內，為安全起見拒絕刪除")
                }
                if (candidate.exists() && !candidate.delete()) {
                    throw IOException("無法刪除 App 內合併檔")
                }
            }
            if (state.outputUri.isNotBlank() &&
                !DownloadExportFolders.deleteExportedFile(
                    context, state.destinationUri, state.outputUri, state.title,
                )
            ) {
                throw IOException("無法刪除所選資料夾中的合併檔；請確認資料夾權限")
            }
            clear(context)
            null
        } catch (failure: Exception) {
            failure.message ?: "刪除合併檔失敗"
        }
    }

    fun updateProgress(context: Context, progress: Int) {
        prefs(context).edit().putInt("progress", progress.coerceIn(0, 100)).apply()
    }

    fun isBusy(context: Context): Boolean = read(context).status in setOf("QUEUED", "RUNNING")
}

/**
 * Foreground service for long season merges. It owns the Transformer and never holds or blocks
 * MainActivity; progress and the final URI are persisted for the download-manager screen.
 */
@UnstableApi
internal class TvSeasonMergeService : Service() {
    companion object {
        const val ACTION_CANCEL = "com.hongguotv.nativeapp.action.CANCEL_SEASON_MERGE"
        private const val NOTIFICATION_ID = 0x48474D47
        private const val CHANNEL_ID = "tv-season-merge"
        private const val EXTRA_TITLE = "merge_title"
        private const val EXTRA_PATHS = "merge_paths"
        private const val EXTRA_DESTINATION = "merge_destination"
        private const val EXTRA_PRESET = "merge_preset"

        fun start(
            context: Context,
            title: String,
            inputPaths: List<String>,
            destinationUri: String,
            presetId: String = TvSeasonMergePreset.COMPACT.id,
        ): Boolean {
            if (inputPaths.size < 2 || TvSeasonMergeState.isBusy(context)) return false
            val safeTitle = title.trim().take(80).ifBlank { "短劇" }
            val preset = TvSeasonMergePreset.fromId(presetId)
            TvSeasonMergeState.write(
                context, "QUEUED", safeTitle, inputPaths, destinationUri, presetId = preset.id,
            )
            val intent = Intent(context, TvSeasonMergeService::class.java).apply {
                putExtra(EXTRA_TITLE, safeTitle)
                putStringArrayListExtra(EXTRA_PATHS, ArrayList(inputPaths))
                putExtra(EXTRA_DESTINATION, destinationUri)
                putExtra(EXTRA_PRESET, preset.id)
            }
            return try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                true
            } catch (failure: Exception) {
                TvSeasonMergeState.write(
                    context, "FAILED", safeTitle, inputPaths, destinationUri,
                    error = failure.message ?: "無法啟動背景合併服務", presetId = preset.id,
                )
                false
            }
        }

        fun cancel(context: Context) {
            val intent = Intent(context, TvSeasonMergeService::class.java).setAction(ACTION_CANCEL)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            }
        }

        fun retry(context: Context): Boolean {
            val state = TvSeasonMergeState.read(context)
            if (state.inputPaths.size < 2 || state.status in setOf("QUEUED", "RUNNING")) return false
            return start(context, state.title, state.inputPaths, state.destinationUri, state.presetId)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val exportExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); runnable.run() },
            "hongguo-merge-export").apply { isDaemon = true }
    }
    private var transformer: Transformer? = null
    private var progressPoll: Runnable? = null
    private var output: File? = null
    private lateinit var current: TvSeasonMergeSnapshot
    private var started = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = TvSeasonMergeState.read(this)
        startAsForeground()
        if (intent?.action == ACTION_CANCEL) {
            cancelMerge()
            return START_NOT_STICKY
        }
        if (started) return START_STICKY
        val saved = TvSeasonMergeState.read(this)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: saved.title
        val paths = intent?.getStringArrayListExtra(EXTRA_PATHS) ?: ArrayList(saved.inputPaths)
        val destination = intent?.getStringExtra(EXTRA_DESTINATION) ?: saved.destinationUri
        val presetId = TvSeasonMergePreset.fromId(
            intent?.getStringExtra(EXTRA_PRESET) ?: saved.presetId,
        ).id
        if (paths.size < 2 || title.isBlank()) {
            fail("合併任務資料不完整")
            return START_NOT_STICKY
        }
        current = TvSeasonMergeSnapshot("RUNNING", title, 0, "", "", destination, "", paths, presetId)
        started = true
        runMerge()
        return START_STICKY
    }

    private fun runMerge() {
        try {
            val downloadRoot = File(filesDir, "downloads").canonicalFile
            val inputs = current.inputPaths.map { raw -> resolveDownloadMergeInput(this, raw) }
            if (inputs.size < 2) throw IOException("至少需要兩集已完成的 MP4")
            val safeTitle = safeDramaFolderName(current.title)
            val outDir = File(downloadRoot, "merged").apply { if (!exists() && !mkdirs()) throw IOException("無法建立合併目錄") }
            output = File(outDir, "${safeTitle}_合併_${System.currentTimeMillis()}.mp4")
            TvSeasonMergeState.write(
                this, "RUNNING", current.title, current.inputPaths, current.destinationUri,
                outputPath = output!!.absolutePath, presetId = current.presetId,
            )
            val preset = TvSeasonMergePreset.fromId(current.presetId)
            val edited = inputs.map { input ->
                EditedMediaItem.Builder(MediaItem.fromUri(input.uri))
                    .setEffects(
                        Effects(
                            emptyList(),
                            listOf(Presentation.createForHeight(preset.height)),
                        ),
                    )
                    .build()
            }
            val composition = Composition.Builder(
                listOf(EditedMediaItemSequence.Builder(edited).build())
            ).build()
            // Rescale each episode and request the selected AVC/AAC bitrate preset. Hardware
            // encoders may still choose a nearby supported rate, so actual output size is reported
            // from the completed file rather than promised from the requested bitrate.
            val encoderFactory = DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder().setBitrate(preset.videoBitrate).build(),
                )
                .setRequestedAudioEncoderSettings(
                    AudioEncoderSettings.Builder().setBitrate(preset.audioBitrate).build(),
                )
                .build()
            val worker = Transformer.Builder(this)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) {
                        stopProgressPolling()
                        exportExecutor.execute {
                            val exported = exportOutput(output!!)
                            main.post { complete(exported.first, exported.second) }
                        }
                    }

                    override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
                        stopProgressPolling()
                        fail("合併失敗：${exception.message.orEmpty().take(180)}")
                    }
                })
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .build()
            transformer = worker
            worker.start(composition, output!!.absolutePath)
            startProgressPolling(worker, inputs.size)
            updateNotification("正在合併 ${inputs.size} 集", 0, true)
        } catch (failure: Exception) {
            fail(failure.message ?: "無法開始合併")
        }
    }

    private fun startProgressPolling(worker: Transformer, episodeCount: Int) {
        val holder = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (transformer !== worker) return
                val state = runCatching { worker.getProgress(holder) }.getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    TvSeasonMergeState.updateProgress(this@TvSeasonMergeService, holder.progress)
                    updateNotification("正在合併 ${episodeCount} 集", holder.progress, false)
                }
                if (state != Transformer.PROGRESS_STATE_NOT_STARTED) main.postDelayed(this, 1000)
            }
        }
        progressPoll = poll
        main.post(poll)
    }

    private fun stopProgressPolling() {
        progressPoll?.let(main::removeCallbacks)
        progressPoll = null
    }

    private fun exportOutput(source: File): Pair<String, String> {
        if (current.destinationUri.isBlank()) return "" to ""
        var created: DocumentFile? = null
        return try {
            val root = DocumentFile.fromTreeUri(this, Uri.parse(current.destinationUri))
                ?: throw IOException("所選下載目錄已失效")
            if (!root.isDirectory || !root.canWrite()) throw IOException("所選下載目錄不可寫入")
            val safeTitle = current.title.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                .trim().take(48).ifBlank { "短劇" }
            val folder = root.findFile(safeTitle)?.takeIf { it.isDirectory }
                ?: root.createDirectory(safeTitle)
                ?: throw IOException("無法建立短劇子資料夾")
            DownloadExportFolders.remember(this, safeTitle)
            val baseName = source.name
            val name = if (folder.findFile(baseName) == null) baseName
                else baseName.removeSuffix(".mp4") + "_${System.currentTimeMillis()}.mp4"
            created = folder.createFile("video/mp4", name) ?: throw IOException("無法建立合併 MP4")
            val sink = contentResolver.openOutputStream(created!!.uri, "w")
                ?: throw IOException("無法開啟目標檔案")
            var copied = 0L
            source.inputStream().buffered().use { input ->
                sink.buffered().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                    }
                    output.flush()
                }
            }
            if (copied != source.length()) throw IOException("合併檔案複製不完整")
            created!!.uri.toString() to ""
        } catch (failure: Exception) {
            created?.let { runCatching { it.delete() } }
            "" to "輸出到所選資料夾失敗：${failure.message.orEmpty().take(140)}（內部合併檔仍保留）"
        }
    }

    private fun complete(uri: String, error: String) {
        val file = output
        val exportSucceeded = uri.isNotBlank() && error.isBlank()
        if (exportSucceeded && file?.exists() == true && !file.delete()) {
            android.util.Log.w("HongguoTV", "Could not remove internal merge duplicate after SAF export")
        }
        val retainedPath = file?.takeIf { it.exists() }?.absolutePath.orEmpty()
        TvSeasonMergeState.write(this, "COMPLETED", current.title, current.inputPaths,
            current.destinationUri, 100, retainedPath, uri, error,
            current.presetId,
        )
        // Remove original queue entries and their two staged/exported copies only after there is
        // a usable merged output and its selected-folder export (when requested) succeeded.
        if (error.isBlank() && (file?.isFile == true || uri.isNotBlank())) {
            current.inputPaths.mapNotNull(::decodeDownloadMergeTaskId).distinct().forEach { taskId ->
                runCatching { TvDownloadRuntime.get(applicationContext).remove(taskId, deleteFile = true) }
                    .onFailure { android.util.Log.w("HongguoTV", "Merged source cleanup failed", it) }
            }
        }
        // Do not leave a completed notification in the Android notification shade.
        transformer = null
        stopServiceNow()
    }

    private fun fail(message: String) {
        stopProgressPolling()
        output?.delete()
        TvSeasonMergeState.write(
            this, "FAILED", current.title, current.inputPaths,
            current.destinationUri, TvSeasonMergeState.read(this).progress,
            error = message, presetId = current.presetId,
        )
        transformer = null
        stopServiceNow()
    }

    private fun cancelMerge() {
        stopProgressPolling()
        transformer?.let { runCatching { it.cancel(); it.removeAllListeners() } }
        transformer = null
        output?.delete()
        TvSeasonMergeState.write(this, "CANCELLED", current.title, current.inputPaths,
            current.destinationUri, error = "使用者已取消", presetId = current.presetId)
        stopServiceNow()
    }

    private fun interruptMerge() {
        stopProgressPolling()
        transformer?.let { runCatching { it.cancel(); it.removeAllListeners() } }
        transformer = null
        output?.delete()
        TvSeasonMergeState.write(this, "INTERRUPTED", current.title, current.inputPaths,
            current.destinationUri, error = "背景合併遭系統中止，可在下載管理重新合併",
            presetId = current.presetId)
        stopServiceNow()
    }

    private fun stopServiceNow() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
        stopSelf()
    }

    private fun startAsForeground() {
        val notification = buildNotification("正在準備合併", 0, true)
        when {
            Build.VERSION.SDK_INT >= 35 ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            Build.VERSION.SDK_INT >= 29 ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "影片合併", NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "顯示背景影片合併進度"; setShowBadge(false) })
        }
    }

    private fun updateNotification(text: String, progress: Int, indeterminate: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text, progress, indeterminate))
    }

    private fun buildNotification(text: String, progress: Int, indeterminate: Boolean): Notification {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val content = PendingIntent.getActivity(this, NOTIFICATION_ID, open, flags)
        val cancelIntent = PendingIntent.getService(this, NOTIFICATION_ID + 1,
            Intent(this, TvSeasonMergeService::class.java).setAction(ACTION_CANCEL), flags)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        val notification = builder.setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("hongguoTV · ${current.title}")
            .setContentText(text)
            .setContentIntent(content)
            .setOngoing(text.startsWith("正在"))
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
        if (text.startsWith("正在")) {
            notification.addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "取消合併", cancelIntent,
            ).build())
        }
        return notification.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        interruptMerge()
    }

    override fun onDestroy() {
        stopProgressPolling()
        if (TvSeasonMergeState.read(this).status in setOf("QUEUED", "RUNNING")) interruptMerge()
        exportExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

}
