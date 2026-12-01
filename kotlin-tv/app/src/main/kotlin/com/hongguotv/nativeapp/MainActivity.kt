// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// TV 主页面入口：协调栏目切换、详情和正式播放；具体界面组件及数据请求由协作对象负责。

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.provider.DocumentsContract
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlin.math.roundToInt

private const val DOWNLOAD_DIRECTORY_REQUEST_CODE = 0xD017

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : Activity() {
    private val bg get() = TvStyle.background
    private val surface get() = TvStyle.surface
    private val accent get() = TvStyle.accent
    private val white get() = TvStyle.text
    private val muted get() = TvStyle.muted
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val playbackStrategyPack by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PlaybackStrategyPackManager(applicationContext)
    }
    private val processHostAbi: () -> String = {
        val processIs64Bit = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && android.os.Process.is64Bit()
        val processAbis = if (processIs64Bit) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        currentProcessHostAbi(processAbis.firstOrNull() ?: System.getProperty("os.arch").orEmpty())
    }
    private val repository = ContentRepository(
        playbackSession = PlaybackDeviceSession.shared,
        playbackStrategy = { playbackStrategyPack.policy() },
        processHostAbi = processHostAbi,
    )
    private var strategyCheckRunning = false
    private val strategyPackCheckRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            checkPlaybackStrategyPack(force = false) {}
            main.postDelayed(this, PlaybackStrategyPackManager.CHECK_INTERVAL_MS)
        }
    }

    private fun checkPlaybackStrategyPack(force: Boolean, finished: (PlaybackStrategyStatus) -> Unit) {
        if (strategyCheckRunning) return
        strategyCheckRunning = true
        io.execute {
            val status = runCatching { playbackStrategyPack.check(force) }
                .getOrElse { failure ->
                    playbackStrategyPack.status().copy(error = failure.message ?: "策略更新检查失败")
                }
            main.post {
                strategyCheckRunning = false
                finished(status)
            }
        }
    }

    private fun strategyStatusText(status: PlaybackStrategyStatus): String {
        val issued = status.issuedAt.ifBlank { "内置默认" }
        val checked = if (status.lastCheckAt > 0) {
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(status.lastCheckAt))
        } else "尚未检查"
        return "策略版本：${status.revision} · 路由：${status.routeCount} 条 · 来源：${status.source}\n发布时间：$issued\n最近检查：$checked\n" +
            (status.error.takeIf { it.isNotBlank() }?.let { "状态：$it" } ?: "签名校验：已启用")
    }
    private val hongguoWebSdkSettings by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HongguoWebSdkSettings(applicationContext)
    }
    private val hongguoWebSdkHelper by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HongguoWebSdkHelper(hongguoWebSdkSettings)
    }
    private val playbackSourceSettings by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PlaybackSourceSettings(applicationContext, openHongguoAdapter.isRuntimeAvailable, hongguoWebSdkSettings)
    }
    private val playbackQualitySettings by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PlaybackQualitySettings(applicationContext)
    }
    private val dramaSearchSettings by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DramaSearchSettings(applicationContext)
    }
    // Application-scoped queue: downloads must not retain or depend on this Activity.
    private val downloadManagerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TvDownloadRuntime.get(applicationContext, schedulePending = true).also {
            it.setPlaybackActive(player?.isPlaying == true)
        }
    }
    private val downloadManager by downloadManagerDelegate

    private val openHongguoAdapter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OpenHongguoAdapter(applicationContext)
    }
    private val phoneCatalog by lazy {
        PhoneControlCatalog(library, cloudAccount) { series, progress ->
            // Save while the old detail still identifies the playing episode.
            saveProgress()
            library.flush()
            releasePlayer()
            tvTools.close()
            openDetail(series, resume = true, cloudProgress = progress, fromPhone = true)
        }
    }
    private val phoneConsole by lazy {
        PhoneConsole(this, tvTools, phoneCatalog, ::phoneControl) { keyword, requestedPage, result ->
            saveProgress()
            releasePlayer()
            library.rememberSearch(keyword, ContentType.SHORT)
            searchDraft = keyword
            query = keyword
            submittedSearch = keyword
            collection = null
            tab = 7
            page = requestedPage
            catalog = result.items
            hasMore = result.hasMore
            catalogFocus = ""
            showCatalog(false)
        }
    }

    private fun phoneControl(body: JSONObject): JSONObject {
        val action = body.getString("action")
        val active = screen == "player" && detail != null
        if (action == "status") return JSONObject()
            .put("active", active).put("title", if (active) detail?.series?.title.orEmpty() else "")
            .put("episode", if (active) episodeIndex + 1 else 0)
            .put("episodes", if (active) detail?.episodes?.size ?: 0 else 0)
            .put("position", if (active) currentPosition() else 0)
            .put("duration", if (active) player?.duration?.coerceAtLeast(0) ?: 0 else 0)
            .put("playing", active && player?.isPlaying == true)
            .put("speed", library.playbackSpeed).put("quality", library.maxQuality)
            .put("scope", cloudAccount.historyScope).put("account", cloudAccount.accountLabel)
            .put("signedIn", cloudAccount.signedIn).put("accountStatus", cloudAccount.status)
            .put("message", phoneCatalog.message).put("reservation", phoneCatalog.reservationStatus())
            .put("catalogRevision", phoneCatalog.revision).put("favorite", phoneCatalog.favoriteStatus())
        if (action == "account") {
            tvTools.close()
            cloudAccount.show()
            return JSONObject().put("message", "请在电视完成账户操作")
        }
        if (action == "key") {
            val key = when (body.getString("value")) {
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                "back" -> KeyEvent.KEYCODE_BACK
                else -> throw IllegalArgumentException("Unknown key")
            }
            for (event in listOf(KeyEvent(KeyEvent.ACTION_DOWN, key), KeyEvent(KeyEvent.ACTION_UP, key))) {
                if (!tvTools.dispatchPhoneKey(event) && !cloudAccount.dispatchPhoneKey(event)) dispatchKeyEvent(event)
            }
            return JSONObject().put("message", "已发送遥控指令")
        }
        if (!active) return JSONObject().put("error", "请先选择剧目并在电视播放；首页可使用方向遥控")
        when (action) {
            "pause" -> requestPlayback(false)
            "resume" -> requestPlayback(true)
            "previous" -> skipEpisode(-1)
            "next" -> skipEpisode(1)
            "backward", "forward" -> {
                if (!playbackReady) return JSONObject().put("error", "播放器尚未准备完成")
                seekTo(currentPosition() + if (action == "forward") 15000 else -15000)
            }
            "episode" -> {
                val index = body.getInt("value") - 1
                require(index in detail!!.episodes.indices)
                playEpisode(index)
            }
            "speed" -> {
                val speed = body.getDouble("value").toFloat()
                require(speed in PlaybackSpeed.options)
                library.playbackSpeed = speed
                player?.setPlaybackSpeed(speed)
            }
            "quality" -> {
                val quality = body.getInt("value")
                require(quality in PlaybackQuality.options)
                if (library.maxQuality != quality || softwareQualityLimitedEpisode != null) {
                    softwareQualityLimitedEpisode = null
                    library.maxQuality = quality
                    playbackQualitySettings.isLocked = true
                    playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay)
                }
            }
            else -> throw IllegalArgumentException("Unknown command")
        }
        return JSONObject().put("message", "已执行")
    }

    // 榜单专用并行加载通道：最多四榜各自在途、互不取消，与全局单飞 work() 隔离。
    private val rankWorker = Executors.newFixedThreadPool(3)
    private val networkCleanup = Executors.newSingleThreadExecutor()
    private val prefetchWorker = Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient? = null
    private var playbackHttp: okhttp3.OkHttpClient? = null

    // 伴机兜底（bytevc2 锁定集）：会话与尝试标记随每次 playEpisode 重置。
    private var relayAttempted = false
    private var relaySessionId: String? = null
    private var relaySlowCount = 0
    private var relaySlowHintShown = false
    private var relaySpeedWatch: Runnable? = null
    private val relayStore by lazy { RelayStore(this) }
    private val relayHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val preparedNext =
        PreparedSlot<OpenedStream>({ android.os.SystemClock.elapsedRealtime() })
    private val recentPlaybackSources = PlaybackSourceCache()
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null

    private data class PendingEpisodePreparation(
        val key: String,
        val ticket: Long,
        val job: java.util.concurrent.Future<*>,
        val scope: RequestScope,
        val http: okhttp3.OkHttpClient,
    )

    private var promotedPreparation: PendingEpisodePreparation? = null
    private var lastPlaybackFailure = ""
    private var lastPlaybackDetail: String? = null
    private var autoRecoveredPlay = false
    private var queuedNext: OpenedStream? = null
    private var queuedHttp: okhttp3.OkHttpClient? = null
    private var queuedEpisode = -1
    private var episodeDuration = 0L
    private var prefetchedFor = ""
    private var readySince = 0L
    private lateinit var artwork: ArtworkLoader
    private var gradualPreloader: GradualPreloader? = null

    private fun startGradualPreloading() {
        if (gradualPreloader != null) return
        val warmer = GradualPreloader(allowed = {
            foreground && library.isLoaded && workJob?.isDone != false &&
                screen == "catalog" && !rankBrowser.isRefreshing(rankBrowser.board) &&
                (homeFeed?.canWarmCatalog() ?: true)
        })
        gradualPreloader = warmer
        fun extra(rows: List<Series>) {
            main.post {
                rows.take(6).forEach { item -> warmer.enqueue("cover:${item.id}") { artwork.warm(item.cover) } }
                rows.take(2).forEach { item -> warmer.enqueue("detail:${item.id}") { repository.warmDetail(item.id) } }
            }
        }
        warmer.enqueue("rank:ALL:1") { extra(repository.warmRankPage(RankBoard.ALL, 1).items) }
        warmer.enqueue("discovery") { extra(repository.warmDiscovery().items) }
        for (page in 2..5) warmer.enqueue("rank:ALL:$page") { repository.warmRankPage(RankBoard.ALL, page) }
        RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:1") { extra(repository.warmRankPage(board, 1).items) }
        }
        // One page per slot instead of fetching five pages and all covers in a startup burst.
        for (page in 2..5) RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:$page") { repository.warmRankPage(board, page) }
        }
        warmer.resume()
    }


    private data class DeferredUi(val apply: () -> Unit, val discard: () -> Unit = {})

    private var deferredWork: DeferredUi? = null
    private var initialCatalogPending = true
    private var restoreStoppedPage = false
    private var pendingDetail: Series? = null
    // 仅在当前详情中保留云端续播信息，并按账号会话隔离，不预先导入本机历史。
    private var detailCloudProgress: CloudProgress? = null
    private var detailCloudScope = -1
    private var seasonGeneration = 0
    private var seasonBanner: TextView? = null
    private var nextSeasonWork: RelatedWork? = null
    private var seasonSuppressed = false
    private var seasonPending = false
    private var detailAutoplay = true
    private var libraryLoadError: Throwable? = null
    private var workScope: RequestScope? = null
    private var workJob: java.util.concurrent.Future<*>? = null
    private var playerListener: Player.Listener? = null
    private lateinit var playbackTitle: TextView
    private var homePlayback = false
    private var directPlayback = false
    private var phonePlayback = false
    private var collection: String? = null
    private var hotContentType = ContentType.COMIC
    private var collectionReturn: CatalogState? = null
    private var collectionFocus = ""
    private var collectionBack: View? = null
    private val pageSize = 20
    private var continuousCatalog: ContinuousCatalogView? = null
    private val continuousPositions = linkedMapOf<String, ContinuousCatalogView.Position>()
    private var continuousKey = ""
    private var catalogScroll: ScrollView? = null
    private var catalogBody: LinearLayout? = null
    private var homePosition: HomeScreen.Position? = null
    private var catalogPageKey = ""
    private var openHongguoBrowse = false
    private val scrollPositions = mutableMapOf<String, Int>()
    private val catalogCards = linkedMapOf<String, View>()
    private val cardImages = linkedMapOf<String, Pair<ImageView, String>>()
    private var prefetchAttemptAt = 0L
    private var prefetchAttempts = 0
    private val homeFeedState = DramaFeedState()
    private var homeFeed: HomeFeedScreen? = null
    private var catalogShell: CatalogShell? = null
    private var homeFeedIdentity = ""
    private var homeScreen: HomeScreen? = null
    private var selectionPreview: SeriesPreview? = null
    private var homeFromCache = false
    private var homeUpdateCount = 0
    private var launchStarted = android.os.SystemClock.elapsedRealtime()
    private val activityStarted = launchStarted
    private var homeContentLogged = false
    private lateinit var library: Library
    private var searchDraft: String? = null
    private var searchSuggestions: SearchSuggestionsView? = null
    private var searchEditState: TvSearchPanel.EditState? = null
    private var tvSearchPanel: TvSearchPanel? = null
    private var submittedSearch: String? = null
    private val discoveryBrowser = DiscoveryBrowserState()
    private var discoveryScreen: DiscoveryScreen? = null
    private var rankingScreen: RankingScreen? = null
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater

    private data class DetailVisit(
        val detail: Detail,
        val episode: Int,
        val group: Int,
        val cloudProgress: CloudProgress?,
        val cloudScope: Int,
    )

    private val detailTrail = java.util.ArrayDeque<DetailVisit>()
    private var relatedSection: RelatedWorksView? = null
    private var producerDialog: ProducerWorksDialog? = null
    private var accountFavoriteButton: TextView? = null
    private var reservationOnline = true
    private val reservationFilters = mutableListOf<View>()
    private var accountHistoryScope = 0
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer = SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped = false
    private var playerView: PlayerView? = null
    private val bufferingIndicator = PlaybackBufferingIndicator(main) { visible ->
        playerView?.setShowBuffering(if (visible) PlayerView.SHOW_BUFFERING_ALWAYS else PlayerView.SHOW_BUFFERING_NEVER)
    }
    private val social by lazy {
        TvSocial(
            this,
            { player },
            {
                if (screen == "player" || screen == "detail")
                    detail?.let { data ->
                        data.episodes.getOrNull(episodeIndex)?.let { data.series.id to it }
                    }
                else null
            },
        )
    }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges = mutableMapOf<String, TextView>()
    private var favoriteStatus: TextView? = null
    private var favoriteCheck: TextView? = null
    private var homeUpdates: TextView? = null
    private val resumeCards = mutableListOf<View>()
    private var episodePanel: EpisodePanel? = null
    private val recovery = RecoveryBudget()
    private var retryPending = false
    private var autoRecovery = false
    private var recoveryScheduledAt = 0L
    private var recoveryDelayMillis = 0L

    /**
     * 恢复等待期的逐秒倒计时（issue #41 后续）：慢段单次等待最长 105 秒，静态文案看起来像死机。
     * 只按剩余毫秒刷新文本，调度权仍在 scheduleRecovery/retryRunnable；remaining 归零即停，
     * 由 retryRunnable 接管。
     */
    private val recoveryCountdown =
        object : Runnable {
            override fun run() {
                if (!retryPending) return
                val remaining =
                    recoveryScheduledAt + recoveryDelayMillis - android.os.SystemClock.uptimeMillis()
                if (remaining <= 0) return
                showRecoveryStatus(remaining)
                main.postDelayed(this, 1000)
            }
        }
    private var startPosition = 0L
    private var retryPosition = 0L
    private var requestedAutoplay = true
    private var waitingForFirstFrame = false
    private var hideAutoplayOverlay = false
    private var recoveryDisplayActive = false
    private var allowSlowRecovery = false
    private var waitForEmptyPlaybackModels = false
    private val slowRecoveryAllowed get() = allowSlowRecovery || waitForEmptyPlaybackModels
    private var playbackPreparationUntil = 0L
    private var recoveryAction: TextView? = null
    private var retryAutoplay = true
    private var foreground = false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered = false
    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            private fun changed() {
                main.post {
                    phoneConsole.networkChanged()
                    if (connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch()
                    if (foreground && screen == "player" && playError && autoRecovery)
                        scheduleRecovery()
                }
            }

            override fun onAvailable(network: Network) {
                changed()
            }

            override fun onLost(network: Network) {
                changed()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                changed()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                changed()
            }
        }
    private val retryRunnable = Runnable {
        retryPending = false
        if (foreground && screen == "player" && playError && autoRecovery) {
            if (!networkAvailable()) scheduleRecovery()
            else if (!slowRecoveryAllowed && android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil) scheduleRecovery()
            else if (recovery.consume()) {
                android.util.Log.i(
                    "HongguoTV",
                    "Automatic playback recovery ${recovery.attempts}/${recovery.total} at ${retryPosition}ms",
                )
                autoRecoveredPlay = true
                playEpisode(episodeIndex, retryPosition, retryAutoplay, recovering = true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation = 0
    private var screen = "catalog"
    private var tab = 0
    private var startupApplied = false
    private var settingsAccountStatus: TextView? = null
    private var settingsGroup = 0
    private val settingsPositions = IntArray(8)
    private var settingsSidebar = emptyList<View>()
    private var settingsRows = emptyList<View>()
    private var page = 1
    private var query = ""
    private var catalog = emptyList<Series>()
    private var hasMore = false
    private var catalogFocus = ""

    private data class CatalogState(
        val page: Int,
        val items: List<Series>,
        val hasMore: Boolean,
        val ranking: ComicRanking?,
    )

    private val rankBrowser = RankBrowserState()
    private var ranking: ComicRanking? = null
    private var rankRefresh: View? = null
    private var rankSubtitle: TextView? = null
    private val tabState = mutableMapOf<Int, CatalogState>()
    private val tabFocus = mutableMapOf<Int, String>()
    private val nav = mutableListOf<View>()
    private val typeButtons = mutableMapOf<ContentType, View>()
    private var searchInput: View? = null
    private var searchButton: View? = null
    private val searchActions = mutableListOf<View>()
    private var historyManage: View? = null
    private var detail: Detail? = null
    private var episodeIndex = 0
    private var group = 0
    private var synopsisExpanded = false
    private var player: ExoPlayer? = null
    private var playerDiagnostics: PlaybackDiagnostics? = null
    private var video: RemoteVideo? = null
    private var playbackReady = false
    private var pausedForLifecycle = false
    private lateinit var hud: LinearLayout
    private var seekHint: TextView? = null
    private var persistentBar: ProgressBar? = null
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel = false
    // Consume the entire shortcut press, even when ACTION_DOWN opens a focusable panel.
    private val playerShortcutKeys = mutableSetOf<Int>()
    private var playerBackDownTime: Long? = null
    private var pendingEpisodeTarget: Int? = null
    private var pendingEpisodeSwitch: Runnable? = null
    private var automaticEpisodeFrom = -1
    private var automaticEpisodeAt = -1L

    private fun cancelEpisodeSwitch() {
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeSwitch = null
        pendingEpisodeTarget = null
    }

    private fun playerModalOpen() =
        tvTools.showing || relayDialog != null || social.showing

    private fun playerControlsOpen() =
        panel || playError || recoveryDisplayActive ||
            (controls.visibility == View.VISIBLE && controls.childCount > 0)

    private var playbackClock: TextClock? = null
    private var transportPlay: TextView? = null
    private var sleepButton: TextView? = null
    private var relayDialog: AlertDialog? = null
    private var pendingSeek: Long? = null
    private var playError = false
    private var lastSaved = 0L
    private var quality = ""
    private var attemptedQuality = 0
    private var currentTrack: VideoTracks.Track? = null
    private var currentRendition: Rendition? = null
    private var currentTiers: List<Rendition> = emptyList()
    private var autoDowngrades = 0
    private var softwareQualityLimitedEpisode: String? = null
    private val stallGuard = PlaybackStallGuard()
    private var lastPlaybackDiagnosticAt = 0L
    private val tick =
        object : Runnable {
            override fun run() {
                if (!foreground || isDestroyed) return
                if (screen == "player") {
                    if (sleepTimer.poll()) stopForSleep()
                    updateClock()
                    if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                    maybePrefetch()
                    maybePrepareSeason()
                    updateSeasonBanner()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (android.util.Log.isLoggable("HGPlayback", android.util.Log.DEBUG) && now - lastPlaybackDiagnosticAt >= 1000) {
                        player?.let { p ->
                            val video = p.videoDecoderCounters?.also { it.ensureUpdated() }
                            val audio = p.audioDecoderCounters?.also { it.ensureUpdated() }
                            android.util.Log.d("HGPlayback",
                                "tMs=$now dropped=${video?.droppedBufferCount} skipped=${video?.skippedOutputBufferCount}" +
                                    " size=${p.videoSize.width}x${p.videoSize.height} state=${p.playbackState} playing=${p.isPlaying}" +
                                    " suppressed=${p.playbackSuppressionReason} position=${p.currentPosition} buffered=${p.totalBufferedDuration}" +
                                    " audio=${audio?.renderedOutputBufferCount} audioQueued=${audio?.queuedInputBufferCount}" +
                                    " audioMime=${p.audioFormat?.sampleMimeType} audioRate=${p.audioFormat?.sampleRate}" +
                                    " audioChannels=${p.audioFormat?.channelCount} video=${video?.renderedOutputBufferCount}")
                        }
                        lastPlaybackDiagnosticAt = now
                    }
                    player?.let { p ->
                        val frames = p.videoDecoderCounters?.renderedOutputBufferCount
                        if (stallGuard.offer(
                            episodeId = detail?.episodes?.getOrNull(episodeIndex).orEmpty(),
                            now = now,
                            frames = frames,
                            eligible = playbackReady && !waitingForFirstFrame && !playError &&
                                pendingSeek == null && p.isPlaying && root.hasWindowFocus() &&
                                p.playbackState == Player.STATE_READY && p.totalBufferedDuration >= 5000,
                        )) {
                            playerFailure(PlaybackException(
                                "视频解码停滞，正在尝试兼容恢复", null,
                                PlaybackException.ERROR_CODE_DECODING_FAILED,
                            ))
                        }
                    }
                    if (player?.isPlaying == true && now - lastSaved > 5000) {
                        saveProgress()
                        lastSaved = now
                    }
                }
                if (screen != "player") stallGuard.suspendObservation()
                main.postDelayed(this, 1000)
            }
        }
    private val hideHud = Runnable {
        if (screen == "player" && player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen() && !waitingForFirstFrame && root.hasWindowFocus())
            hidePlaybackOverlay()
    }
    private val seekRunnable = Runnable {
        pendingSeek?.let { player?.seekTo(it) }
        pendingSeek = null
    }

    private fun dp(value: Number) = (value.toFloat() * resources.displayMetrics.density).toInt()

    private fun widthDp() = resources.displayMetrics.widthPixels / resources.displayMetrics.density

    private fun lp(
        w: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        h: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
    ) = LinearLayout.LayoutParams(w, h)

    private fun rounded(color: Int, border: Int = Color.TRANSPARENT) =
        TvStyle.shape(this, color, border)

    private fun text(value: String, size: Float = 16f, color: Int = white) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun focusStyle(view: View, selected: Boolean = false) {
        view.id = View.generateViewId()
        view.isSelected = selected
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        fun paint(focused: Boolean) {
            view.background = TvStyle.card(this, focused, selected)
        }
        paint(false)
        view.setOnFocusChangeListener { _, focused -> paint(focused) }
    }

    // 统一创建可点击的文字按钮；将界面样式、焦点效果与业务回调连接起来。
    private fun button(label: String, selected: Boolean = false, onClick: () -> Unit): TextView =
        text(label, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(42)
            if (selected) setTextColor(accent)
            focusStyle(this, selected)
            setOnClickListener { onClick() }
        }

    private fun addButton(
        parent: LinearLayout,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val view = button(label, selected, onClick)
        parent.addView(
            view,
            lp().apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                rightMargin = dp(8)
            },
        )
        return view
    }

    // 启动入口：创建根容器，初始化账户、更新和媒体控制，再异步读取本机记录。
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        TvStyle.load(this)
        ContentRepository.deviceStore = PreferencesPlayerDeviceStore(
            getSharedPreferences("native-player-device", MODE_PRIVATE)
        )
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        library = Library(this)
        artwork = ArtworkLoader(this)
        tvTools = TvTools(this)
        root = FrameLayout(this).apply { background = TvVisual.backdrop(this@MainActivity) }
        setContentView(root)
        playbackStrategyPack.status()
        checkPlaybackStrategyPack(force = false) {}
        main.postDelayed(strategyPackCheckRunnable, PlaybackStrategyPackManager.CHECK_INTERVAL_MS)
        CodecCapabilities.init(this)
        CodecCapabilities.logDeviceCapabilities()
        cloudAccount =
            AccountController(this) { remote ->
                openDetail(remote.series, true, cloudProgress = remote)
            }
        cloudAccount.onHistoryChanged = {
            settingsAccountStatus?.text = accountSettingsLabel()
            if (homeFeedIdentity != cloudAccount.recommendationIdentity) {
                homeFeedState.refresh(resetRecommendations = true)
                homeFeedIdentity = cloudAccount.recommendationIdentity
                if (homeFeed != null || (screen == "catalog" && tab == 8 && library.isLoaded)) showCatalog()
            }
            homeFeed?.refreshAccountLabel()
            relatedSection?.refreshLabels()
            detail?.series?.let {
                accountFavoriteButton?.text = detailFavoriteLabel(it)
            }
            if (
                screen == "detail" &&
                    relatedSection != null &&
                    cloudAccount.signedIn &&
                    cloudAccount.reservationState(false).message == "尚未读取预约记录"
            )
                cloudAccount.refreshReservations()
            if (accountHistoryScope != cloudAccount.historyScope) {
                accountHistoryScope = cloudAccount.historyScope
                listOf(3, 4, 5).forEach {
                    tabState.remove(it)
                    tabFocus.remove(it)
                }
                if (accountCatalog()) {
                    page = 1
                    catalogFocus = ""
                }
            }
            if (screen == "catalog" && accountCatalog() && library.isLoaded) {
                val focusNav = nav.any { it.hasFocus() }
                val focusManage = historyManage?.hasFocus() == true
                showCatalog(focusNav = focusNav)
                if (focusManage) historyManage?.requestFocus()
                if (cloudAccount.signedIn) {
                    if (
                        tab == 5 &&
                            cloudAccount.reservationState(reservationOnline).message == "尚未读取预约记录"
                    )
                        cloudAccount.refreshReservations()
                    if (isFavorites() && cloudAccount.favoriteState().message == "尚未读取账户收藏")
                        cloudAccount.refreshFavorites()
                }
            }
        }
        updater =
            AppUpdater(this) {
                foreground &&
                    library.isLoaded &&
                    screen == "catalog" &&
                    homeFeed == null &&
                    !tvTools.showing &&
                    !cloudAccount.showing
            }
        connectivity = NetworkCompat.manager(this)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24)
                connectivity.registerDefaultNetworkCallback(networkCallback)
            else
                connectivity.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback,
                )
            networkRegistered = true
        }
        favoriteMonitor = FavoriteMonitor(library, repository) { refreshFavoriteLabels() }
        mediaSession =
            TvMediaSession(
                this,
                { if (foreground && screen == "player") requestPlayback(true) },
                { if (foreground && screen == "player") requestPlayback(false) },
                { position -> if (foreground && screen == "player") seekTo(position) },
                { direction -> skipEpisode(direction) },
                { if (foreground && screen == "player") returnToDetail() },
            )
        message(base(), "正在读取本机记录…")
        loadLibrary()
    }

    private fun showLibraryError(problem: Throwable) {
        val body = base()
        error(body, problem) {
            message(base(), "正在读取本机记录…")
            loadLibrary()
        }
    }

    // 本机记录加载成功后才展示内容；失败时保留错误并在前台提供重试入口。
    private fun loadLibrary() {
        libraryLoadError = null
        library.loadAsync(
            onFailure = { problem ->
                if (!isDestroyed) {
                    libraryLoadError = problem
                    if (foreground) showLibraryError(problem)
                }
            }
        ) {
            if (!isDestroyed && !startupApplied) {
                tab = library.initialTab()
                startupApplied = true
            }
            if (!isDestroyed && foreground) {
                showCatalog(load = true)
                refreshAccountSection()
                favoriteMonitor.check()
            }
        }
    }

    // 创建页面公共容器；清除旧视图后设置边距，可按需添加标题和返回按钮。
    private fun base(title: String? = null): LinearLayout {
        catalogShell = null
        root.removeAllViews()
        root.background = TvVisual.backdrop(this)
        val container = column()
        val horizontal = dp(widthDp() * .05f)
        val vertical = (resources.displayMetrics.heightPixels * .05f).toInt()
        container.setPadding(horizontal, vertical, horizontal, vertical)
        root.addView(container, FrameLayout.LayoutParams(-1, -1))
        if (title != null) {
            val heading = row()
            addButton(heading, "‹ 返回") { goBack() }
            heading.addView(
                text(title, 22f).apply { setTypeface(null, Typeface.BOLD) },
                lp(0, dp(44)).apply { weight = 1f },
            )
            container.addView(heading)
        }
        return container
    }

    private fun loadCover(view: ImageView, url: String) {
        var ancestor: View? = view
        var focused = false
        while (ancestor != null && ancestor !== root) {
            if (ancestor.isFocused) {
                focused = true
                break
            }
            ancestor = ancestor.parent as? View
        }
        artwork.load(
            view,
            url,
            if (focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE,
        )
    }

    private fun cancelWork() {
        deferredWork?.discard?.invoke()
        deferredWork = null
        workScope?.cancel()
        workScope = null
        workJob?.cancel(true)
        workJob = null
        cancelPromotedPreparation()
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }

    private fun invalidatePage() {
        cancelEpisodeSwitch()
        cancelNextSeason()
        playerBackDownTime = null
        generation++
        cancelWork()
        artwork.cancelPage()
    }

    private fun releaseCatalogViews() {
        producerDialog?.close()
        producerDialog = null
        settingsAccountStatus = null
        settingsSidebar = emptyList()
        settingsRows = emptyList()
        searchSuggestions?.close()
        searchSuggestions = null
        tvSearchPanel = null
        discoveryScreen?.close()
        discoveryScreen = null
        rankingScreen?.close()
        rankingScreen = null
        continuousCatalog?.let { view ->
            view.capture()?.let { continuousPositions[continuousKey] = it }
            view.close()
        }
        continuousCatalog = null
        while (continuousPositions.size > 20) continuousPositions.remove(
            continuousPositions.keys.first()
        )
        val closingFeed = homeFeed
        homeFeed = null
        closingFeed?.close()
        relatedSection = null
        accountFavoriteButton = null
        homeScreen?.let {
            homePosition = it.capturePosition()
        }
        catalogScroll?.let { scrollPositions[catalogPageKey] = it.scrollY }
        catalogBody = null
        homeScreen = null
        selectionPreview = null
        catalogScroll = null
        nav.clear()
        typeButtons.clear()
        searchInput = null
        searchButton = null
        searchActions.clear()
        historyManage = null
        rankRefresh = null
        rankSubtitle = null
        collectionBack = null
        favoriteBadges.clear()
        favoriteStatus = null
        favoriteCheck = null
        homeUpdates = null
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
    }

    // 后台执行耗时任务；回到主线程前校验页面代次，避免旧请求覆盖新页面。
    private fun <T> work(action: () -> T, done: (T) -> Unit, failed: (Throwable) -> Unit) {
        cancelWork()
        val ticket = generation
        val scope = RequestScope()
        workScope = scope
        workJob =
            io.submit {
                try {
                    val result = scope.run(action)
                    main.post {
                        val discard = {
                            if (result is java.io.Closeable) result.close()
                            Unit
                        }
                        if (isDestroyed || generation != ticket) discard()
                        else if (foreground) done(result)
                        else {
                            deferredWork?.discard?.invoke()
                            deferredWork = DeferredUi({ done(result) }, discard)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!isDestroyed && generation == ticket) {
                            if (foreground) failed(e) else deferredWork = DeferredUi({ failed(e) })
                        }
                    }
                }
            }
    }

    private fun message(parent: LinearLayout, label: String) {
        parent.addView(text(label, 17f, muted).apply { setPadding(0, dp(28), 0, dp(18)) })
    }

    private fun error(parent: LinearLayout, problem: Throwable, retry: () -> Unit) {
        message(parent, "暂时无法加载，请检查网络后重试。")
        val detail =
            if (problem is java.net.UnknownHostException) "无法连接内容网站"
            else if (problem is java.net.SocketTimeoutException) "连接超时"
            else problem.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(160)
        parent.addView(text(detail, 13f, muted))
        addButton(parent, "重试", onClick = retry).requestFocus()
    }

    // 导航按钮的点击入口：记录当前栏目状态，再切换到目标栏目。
    private fun switchTab(next: Int) {
        val keepNavigationFocus = nav.any { it.hasFocus() }
        if (tab == 7) {
            saveSearchDraft()
            continuousCatalog?.capture()?.let { catalogFocus = it.id }
        }
        leaveCollection()
        tabState[tab] = CatalogState(page, catalog, hasMore, ranking)
        tabFocus[tab] = catalogFocus
        if (next == 6) { settingsGroup = 0; settingsPositions[0] = 0 }
        if (next != 1) openHongguoBrowse = false
        tab = next
        val saved = tabState[next]
        page = saved?.page ?: 1
        catalog = saved?.items ?: emptyList()
        hasMore = saved?.hasMore ?: false
        ranking = saved?.ranking
        catalogFocus = tabFocus[next].orEmpty()
        showCatalog(load = ((next <= 2 || next == 7 && query.isNotBlank()) && catalog.isEmpty()), focusNav = keepNavigationFocus && next != 7 && next != 6)
        if (next == 7) tvSearchPanel?.entry()?.requestFocus()
        refreshAccountSection()
    }

    private fun switchContentType(type: ContentType) {
        if (hotContentType == type) return
        hotContentType = type
        collection = "hotMore"
        page = 1
        catalog = emptyList()
        hasMore = false
        ranking = null
        catalogFocus = ""
        showCatalog(load = true, focusType = true)
    }

    private fun leaveCollection() {
        if (collection == null) return
        collection = null
        collectionReturn?.let {
            page = it.page
            catalog = it.items
            hasMore = it.hasMore
            ranking = it.ranking
        }
        catalogFocus = collectionFocus
        collectionReturn = null
    }

    private fun showMoreHot() {
        if (collectionReturn == null) {
            collectionReturn = CatalogState(page, catalog, hasMore, ranking)
            collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        }
        collection = "hotMore"
        hotContentType = ContentType.COMIC
        page = 2
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showCollection(kind: String) {
        collectionReturn = CatalogState(page, catalog, hasMore, ranking)
        collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        collection = kind
        if (kind == "hot") hotContentType = ContentType.COMIC
        page = 1
        catalogFocus = ""
        showCatalog()
    }



    private fun isHistory() = tab == 4

    private fun isFavorites() = tab == 3

    private fun accountCatalog() = isHistory() || isFavorites() || tab == 5

    private fun refreshAccountSection() {
        if (!cloudAccount.signedIn) return
        if (isHistory()) cloudAccount.refreshHistory()
        if (isFavorites()) {
            cloudAccount.refreshFavorites()
            cloudAccount.refreshHistory()
        }
        if (tab == 5) {
            cloudAccount.refreshReservations()
            cloudAccount.refreshHistory()
        }
    }

    private fun mergedCloudProgress(id: String): CloudProgress? {
        val cloud = cloudAccount.progress(id) ?: return null
        val local = library.progress(id)
        return cloud.takeIf { local == null || it.updatedAt > local.updatedAt }
    }

    // 合并片单的卡片、预览与续播统一使用较新的观看进度。
    private fun collectionEpisodeTotal(series: Series): Int {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (series.source != "hongguo") null else if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series) else null
        val update = if (tab != 5) library.favoriteUpdate(series) else null
        return maxOf(
                EpisodeSummary.total(series.badge),
                EpisodeSummary.total(cloud?.series?.badge.orEmpty()),
                EpisodeSummary.total(local?.series?.badge.orEmpty()),
                cloud?.episodeCount ?: 0,
                update?.total ?: 0,
            )
    }

    private fun collectionPreviewSeries(series: Series): Series {
        if (tab !in 3..5 || (tab == 5 && !reservationOnline)) return series
        val total = collectionEpisodeTotal(series)
        return if (total > 0) series.copy(badge = "共 $total 集") else series
    }

    private fun collectionEpisodeLabel(series: Series): String {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (series.source != "hongguo") null else if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series) else null
        val update = if (tab != 5) library.favoriteUpdate(series) else null
        return EpisodeSummary.label(
            collectionEpisodeTotal(series),
            cloud?.episodeIndex ?: local?.episodeIndex,
            account = cloud != null,
            ready = cloudAccount.historyReady,
            loading = cloudAccount.historyLoading,
            markedWatched = cloud == null && library.watched(series),
            pending = tab == 5 && !reservationOnline,
            added = update?.added ?: 0,
        )
    }

    private fun localCatalog() = tab in 3..5 || (collection != null && collection != "hotMore")

    private fun localItems(): List<Series> =
        when (collection) {
            "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
            "later" -> library.later()
            "updates" ->
                library.favorites().filter { (library.favoriteUpdate(it)?.added ?: 0) > 0 }
            "resume" ->
                library.history().filterNot { library.watched(it.series) }.map { it.series }
            else ->
                when {
                isFavorites() -> (library.favorites() + cloudAccount.favoriteState().rows.map { it.series }).distinctBy { it.libraryKey }
                isHistory() -> (library.history().map { it.series to it.updatedAt } +
                    cloudAccount.historyRows().map { it.series to it.updatedAt })
                    .sortedByDescending { it.second }.distinctBy { it.first.libraryKey }.map { it.first }
                    tab == 5 ->
                        cloudAccount.reservationState(reservationOnline).rows.map { it.series }
                    else -> library.history().map { it.series }
                }
        }

    // 内容页总入口：复用顶部导航，只替换当前栏目的内容。
    private fun showCatalog(
        load: Boolean = false,
        focusNav: Boolean = false,
        focusType: Boolean = false,
    ) {
        val loadRemote = load && !localCatalog()
        relatedSection = null
        detailTrail.clear()
        reservationFilters.clear()
        initialCatalogPending = false
        restoreStoppedPage = false
        pendingDetail = null
        // Never cache a new page number with the previous page's results while a request is
        // pending.
        if (loadRemote) {
            val cached =
                if (tab == 0 && page == 1 && collection == null) library.cachedHome(ContentType.COMIC) else null
            catalog = cached?.items ?: emptyList()
            hasMore = cached?.hasMore ?: false
            ranking = null
            homeFromCache = cached != null
        }
        invalidatePage()
        screen = "catalog"
        releaseCatalogViews()
        val shell = catalogShell?.takeIf { it.parent === root } ?: CatalogShell(this, phone = { anchor -> phoneConsole.show(anchor) }) { next -> switchTab(next) }.also {
            root.removeAllViews()
            root.setBackgroundColor(TvStyle.background)
            root.addView(it, FrameLayout.LayoutParams(-1, -1))
            catalogShell = it
        }
        shell.clearBody()
        shell.select(tab)
        nav.addAll(shell.navigation)
        val container = shell.body
        if (tab != 0 && tab != 8 && foreground && library.isLoaded && !favoriteMonitor.running)
            main.post { if (foreground && screen == "catalog") favoriteMonitor.check() }
        if (tab == 6) {
            val body = column()
            container.addView(body, lp(-1, 0).apply { weight = 1f })
            settings(body)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 8) {
            favoriteMonitor.stop()
            homeFeedIdentity = cloudAccount.recommendationIdentity
            if (cloudAccount.recommendationLoading) {
                container.addView(text("正在恢复账号推荐…", 18f, muted))
                if (focusNav) nav[8].requestFocus()
                return
            }
            val feed =
                HomeFeedScreen(
                    this,
                    homeFeedState,
                    listOf(nav[8]),
                    { openDetail(it, resume = true, fromHome = true) },
                    { series, anchor ->
                        if (series.source == "hongguo" && cloudAccount.signedIn) accountFavoriteAction(series, anchor)
                        else {
                            library.toggle(series)
                            homeFeed?.refreshAccountLabel()
                            Toast.makeText(this, if (library.favorite(series)) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT).show()
                        }
                    },
                    { id -> if (cloudAccount.signedIn && catalog.firstOrNull { it.id == id }?.source != "openhongguo") cloudAccount.favoriteActionLabel(id)
                        else if (library.favorite(id)) "已收藏 · 本机" else "加入本机收藏" },
                    PublicFeedBackend(
                        library.maxQuality,
                        account = cloudAccount.recommendationCredentials(),
                        startupCache = cloudAccount.recommendationStartupCache(),
                        recentSources = recentPlaybackSources,
                        processHostAbi = processHostAbi,
                    ),
                    Media3TrialPlayback(this, library.playbackSpeed, library.frameMode) { library.videoDecoderMode },
                    autoPreview = library.homeAutoplay,
                    backgroundBusy = { gradualPreloader?.busy == true },
                    loadCover = ::loadCover,
                    related = ::showHomeRelated,
                    autoNext = library.autoNext,
                    restoreProgress = library::progress,
                    saveProgress = { progress, count, force ->
                        library.save(progress)
                        if (progress.series.source == "hongguo") cloudAccount.upload(CloudProgress(progress.series, progress.episodeId,
                            progress.episodeIndex, progress.position, progress.duration, progress.updatedAt),
                            count, force || progress.completed || !foreground)
                    },
                )
            homeFeed = feed
            container.addView(feed, lp(-1, 0).apply { weight = 1f })
            feed.start(foreground, focusNav)
            return
        }
        if (tab == 2) {
            val ranks =
                RankingScreen(
                    this,
                    rankBrowser,
                    nav,
                    tvTools,
                    ::loadCover,
                    { item -> openDetail(item, false) },
                    { item, anchor -> quickActions(item, anchor) },
                    { board, done ->
                        // 榜单加载走独立并行通道：不与全局 work() 互相取消，快速切换
                        // 多个榜单时各自的读取都会完成并写入会话缓存。
                        rankWorker.submit {
                            val result = runCatching { repository.rankSnapshot(board) }
                            main.post {
                                if (isDestroyed) return@post
                                result.fold(
                                    { done(it, null) },
                                    { done(null, it.message ?: "网络暂不可用") },
                                )
                            }
                        }
                    },
                )
            rankingScreen = ranks
            container.addView(ranks, lp(-1, 0).apply { weight = 1f })
            ranks.start(load, focusNav)
            return
        }
        if (tab == 1) {
            val sourceTabs = row().apply { setPadding(0, 0, 0, dp(8)) }
            addButton(sourceTabs, "红果发现", selected = !openHongguoBrowse) {
                if (openHongguoBrowse) {
                    openHongguoBrowse = false
                    page = 1
                    catalog = emptyList()
                    hasMore = false
                    showCatalog(load = true, focusNav = true)
                }
            }
            addButton(sourceTabs, "OpenHongguo 推荐目录", selected = openHongguoBrowse) {
                if (!openHongguoBrowse) {
                    openHongguoBrowse = true
                    page = 1
                    catalog = emptyList()
                    hasMore = false
                    showCatalog(load = true, focusNav = true)
                }
            }
            container.addView(sourceTabs)
            if (openHongguoBrowse) {
                val body = column()
                container.addView(body, lp(-1, 0).apply { weight = 1f })
                if (loadRemote) {
                    message(body, "正在加载 OpenHongguo 推荐目录…")
                    val requestedPage = page
                    work(
                        { openHongguoAdapter.discover(requestedPage) },
                        { result ->
                            catalog = result.items
                            hasMore = result.hasMore
                            ranking = null
                            body.removeAllViews()
                            catalogGrid(body, focusNav = focusNav)
                        },
                        { problem ->
                            body.removeAllViews()
                            error(body, problem) { showCatalog(load = true, focusNav = true) }
                        },
                    )
                } else {
                    catalogGrid(body, focusNav)
                }
                return
            }
            val browser = DiscoveryScreen(
                this, discoveryBrowser, nav[tab], ::loadCover,
                { openDetail(it, false) }, ::quickActions,
                { selection, cursor, done ->
                    work({ repository.filteredDiscovery(selection, cursor) },
                        { done(it, null) }, { done(null, it) })
                },
            )
            discoveryScreen = browser
            browser.setSideEntry(nav[1])
            container.addView(browser, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = browser.entry().id }
            browser.navigationChanged = { nav.forEach { it.nextFocusDownId = browser.entry().id } }
            browser.start(!focusNav)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 7) {
            val panel =
                TvSearchPanel(
                    this,
                    searchDraft ?: query,
                    library.searches().map { it.query },
                    nav[tab],
                    { keyword ->
                        suggestionsWithSelectedSource(
                            dramaSearchSettings.source(),
                            officialWebsiteSuggestions = { repository.searchSuggestions(keyword) },
                            openHongguoSuggestions = { openHongguoAdapter.suggestions(keyword) },
                        )
                    },
                    ::runSearch,

                )
            tvSearchPanel = panel
            searchEditState?.let { panel.restore(it) }
            if (query.isNotBlank()) { panel.resultTitle(query); panel.showResults() }
            searchInput = panel.input
            searchButton = panel.searchButton
            searchSuggestions = panel.suggestions
            panel.resultEntry = { continuousCatalog?.grid?.takeIf { catalog.isNotEmpty() } }
            container.addView(panel, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = panel.entry().id }
            if (query.isBlank()) {
                panel.results.addView(TvEmptyState(this, "想看什么？", "输入剧名或拼音，选择联想词或按搜索\n也可以用手机输入"), lp(-1, -1))
                panel.entry().requestFocus()
                return
            }
        } else if (tab > 2) {
            val personalTabs = row()
            listOf(3 to "收藏", 4 to "观看历史", 5 to "预约").forEach { (index, label) ->
                addButton(personalTabs, label, index == tab) { switchTab(index) }
            }
            container.addView(personalTabs)
            val heading = row().apply { setPadding(0, dp(4), 0, dp(4)) }
            heading.addView(
                text(
                        when (tab) {
                            3 -> "我的收藏"
                            4 -> "观看历史"
                            else -> "账户预约"
                        },
                        22f,
                    )
                    .apply { setTypeface(null, Typeface.BOLD) },
                lp(0, -2).apply { weight = 1f },
            )
            if (isFavorites())
                favoriteCheck =
                    addButton(heading, "检查更新") { favoriteMonitor.check(force = true) }
                        .apply { nextFocusUpId = nav[tab].id }
            if (isHistory() && library.history().isNotEmpty()) {
                historyManage =
                    addButton(heading, "管理本机记录") {
                            val rows = library.history()
                            tvTools.choose(
                                "选择要管理的本机观看记录",
                                rows.map { it.series.title },
                                historyManage,
                                { index -> manageHistory(rows[index].series, historyManage) },
                                "清空本机记录",
                            ) {
                                tvTools.confirm(
                                    "清空本机观看记录",
                                    "只删除这台电视的观看进度，账户历史和本机收藏均保留。",
                                    historyManage,
                                ) {
                                    library.clearHistory()
                                    catalogFocus = ""
                                    showCatalog()
                                }
                            }
                        }
                        .apply { nextFocusUpId = nav[tab].id }
            }
            if (accountCatalog()) {
                historyManage =
                    addButton(
                            heading,
                            if (!cloudAccount.signedIn) "登录红果"
                            else
                                when {
                                    isFavorites() -> "刷新收藏"
                                    isHistory() -> "刷新历史"
                                    else -> "刷新预约"
                                },
                        ) {
                            if (!cloudAccount.signedIn) cloudAccount.show()
                            else refreshAccountSection()
                        }
                        .apply { nextFocusUpId = nav[tab].id }
                addButton(heading, "账号管理") { cloudAccount.show() }
                    .apply { nextFocusUpId = nav[tab].id }
            }
            container.addView(heading)
            if (tab == 3 || tab == 4) {
                val note = if (!cloudAccount.signedIn) "本机记录 · 登录后在这里合并显示账户记录"
                    else if (tab == 3) "本机与账户收藏已合并 · 相同剧集只显示一次 · ${cloudAccount.favoriteState().message}"
                    else "本机与账户历史已合并 · 按最近观看排序 · ${cloudAccount.historyStatus}"
                container.addView(text(note, 12f, muted).apply { maxLines = 2 })
            }
            if (tab == 5) {
                val state = cloudAccount.reservationState(reservationOnline)
                val filters = row().apply { setPadding(0, dp(2), 0, dp(4)) }
                for (online in listOf(true, false)) {
                    val category = cloudAccount.reservationState(online)
                    val count = if (category.loaded) category.rows.size.toString() else "—"
                    reservationFilters +=
                        addButton(
                                filters,
                                "${if(online) "已上线" else "待上线"} · $count",
                                reservationOnline == online,
                            ) {
                                reservationOnline = online
                                page = 1
                                catalogFocus = ""
                                showCatalog()
                            }
                            .apply { nextFocusUpId = historyManage!!.id }
                }
                filters.addView(
                    text(
                            "${cloudAccount.accountLabel} · ${state.message}\n每类读取最近 20 部预约，以下数量为当前已加载数",
                            12f,
                            muted,
                        )
                        .apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(10), 0, 0, 0)
                        },
                    lp(0, -2).apply { weight = 1f },
                )
                container.addView(filters)
                historyManage?.nextFocusDownId =
                    reservationFilters[if (reservationOnline) 0 else 1].id
                nav.forEach { it.nextFocusDownId = historyManage!!.id }
            }
        }
        val body = column()
        catalogBody = body
        (tvSearchPanel?.results ?: container).addView(body, lp(-1, 0).apply { weight = 1f })
        if (localCatalog()) {
            catalog = localItems()
            ranking = null
            page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
            hasMore = page * pageSize < catalog.size
        }
        if (loadRemote) {
            if (tab == 0) catalogGrid(body, focusNav, focusType, loading = true)
            else {
                message(body, "正在加载…")
                if (tvSearchPanel != null) tvSearchPanel?.entry()?.requestFocus()
                else if (focusType) typeButtons[hotContentType]?.requestFocus()
                else nav[tab].requestFocus()
            }
            val requestTab = tab
            val requestPage = page
            val requestQuery = query
            val requestType = if (collection == "hotMore") hotContentType else ContentType.COMIC
            work(
                {
                    val result =
                        when (requestTab) {
                            0 -> repository.home(requestPage, requestType)
                            2 -> repository.comicRanking(requestPage)
                            else -> searchBySelectedOfficialSource(requestQuery, requestPage)
                        }
                    result
                },
                { result ->
                    if (requestTab == 0 && requestPage == 1 && collection == null)
                        library.cacheHome(requestType, result.items, result.hasMore)
                    run {
                        catalog = result.items
                        hasMore = result.hasMore
                        ranking = result.ranking
                        val keepNav = nav.any { it.hasFocus() }
                        val keepType = typeButtons.values.any { it.hasFocus() }
                        val keepInput = searchInput?.hasFocus() == true
                        val keepSuggestion =
                            tvSearchPanel?.findFocus() ?: searchSuggestions?.findFocus()
                        rankSubtitle?.text =
                            ranking?.updatedText?.ifBlank { "来源：红果漫剧热播榜" } ?: "来源：红果漫剧热播榜"
                        val focusResults = submittedSearch == requestQuery &&
                            !keepNav &&
                            tvSearchPanel?.entry()?.hasFocus() == true
                        homeScreen?.capturePosition()?.let { homePosition = it; catalogFocus = it.focus }
                        body.removeAllViews()
                        catalogGrid(body, keepNav || focusNav, keepType || focusType)
                        if (submittedSearch == requestQuery) submittedSearch = null
                        if (focusResults && catalog.isNotEmpty()) continuousCatalog?.enter()
                        else if (keepInput) searchInput?.requestFocus()
                        else if (keepSuggestion != null) keepSuggestion.requestFocus()
                    }
                },
                { problem ->
                    if (requestTab == 0 && requestPage == 1 && collection == null) {
                        homeScreen?.showStatus(if (catalog.isEmpty()) "热门暂时无法加载，请稍后重新进入首页" else "")
                        return@work
                    }
                    catalog = emptyList()
                    hasMore = false
                    ranking = null
                    rankSubtitle?.text = "榜单加载失败"
                    if (problem is SearchSessionExpiredException) {
                        page = 1
                        catalogFocus = ""
                        Toast.makeText(this, "搜索结果已过期，已回到第 1 页刷新", Toast.LENGTH_LONG).show()
                        showCatalog(true)
                    } else {
                        body.removeAllViews()
                        addCollectionHeader(body)
                        error(body, problem) { showCatalog(true) }
                        searchSuggestions?.updateNavigation()
                        if (focusType) typeButtons[hotContentType]?.requestFocus()
                        else if (resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                    }
                },
            )
        } else catalogGrid(body, focusNav, focusType)
    }

    private fun addCollectionHeader(body: LinearLayout) {
        collectionBack = null
        if (collection != null) {
            val heading = row()
            collectionBack =
                addButton(heading, "‹ 返回首页") {
                        leaveCollection()
                        showCatalog()
                    }
                    .apply {
                        nextFocusUpId = id
                        nextFocusDownId = id
                    }
            if (collection != "hot" && collection != "hotMore") heading.addView(
                text(
                    when (collection) {
                        "later" -> "稍后看"
                        "updates" -> "收藏有更新"
                        else -> "接着看"
                    },
                    22f,
                )
            )
            if (collection == "hot" || collection == "hotMore") {
                typeButtons.clear()
                val selected = if (collection == "hot") ContentType.COMIC else hotContentType
                ContentType.entries.forEach { type ->
                    typeButtons[type] = addButton(heading, type.label, selected == type) { switchContentType(type) }
                        .apply { nextFocusUpId = id; nextFocusDownId = id }
                }
            }
            body.addView(heading)
        }
    }

    private fun catalogGrid(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean = false,
        loading: Boolean = false,
    ) {
        if (tab == 0 && page == 1 && collection == null) {
            renderHome(body, focusNav, focusType, loading)
            return
        }
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
        addCollectionHeader(body)
        catalogPageKey =
            "$tab:${collection.orEmpty()}:$page:$query:${if(accountCatalog()) cloudAccount.historyScope else 0}:$reservationOnline"
        if (tab == 7 && collection == null) {
            renderContinuousDiscovery(body, focusNav, focusType)
            return
        }
        val preview = SeriesPreview(this)
        selectionPreview = preview
        body.addView(preview)
        val scroll =
            ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                clipToPadding = false
            }
        catalogScroll = scroll
        val list = column()
        scroll.addView(list)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        var restoringScroll = true
        val displayed =
            if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
            else if (tab == 0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if (displayed.isEmpty()) {
            val empty =
                when {
                    tab == 1 -> if (query.isBlank()) "该分类暂无剧集，可切换题材或输入关键词搜索" else "没有找到相关剧集，换个关键词试试"
                    isFavorites() ->
                        if (!cloudAccount.signedIn) "暂无收藏，可在剧集详情中收藏，或登录后合并显示账户收藏"
                        else if (cloudAccount.favoriteState().loading) "正在读取账户收藏…"
                        else if (!cloudAccount.favoriteState().loaded) "账户收藏读取失败，请按上方刷新重试"
                        else "暂无收藏，可在剧集详情中收藏，或在手机收藏后刷新"
                    isHistory() ->
                        if (!cloudAccount.signedIn) "暂无观看历史，播放后会自动记录；登录后可合并显示账户历史"
                        else if (cloudAccount.historyLoading) "正在读取账户观看历史…"
                        else if (!cloudAccount.historyReady) "账户历史读取失败，请按上方刷新重试"
                        else "暂无观看历史，播放后会自动记录"
                    tab == 5 ->
                        if (!cloudAccount.signedIn) "登录红果账号后，在这里同步手机预约"
                        else if (cloudAccount.reservationState(reservationOnline).loading)
                            "正在读取预约记录…"
                        else if (!cloudAccount.reservationState(reservationOnline).loaded)
                            "预约读取失败，请按上方刷新预约重试"
                        else if (reservationOnline) "当前没有已上线的预约" else "当前没有待上线的预约"
                    else -> "本页没有更多内容"
                }
            preview.visibility = View.GONE
            message(list, if (loading) "正在加载推荐…" else empty)
            if (!loading && (isHistory() || isFavorites())) {
                addButton(list, "去首页看看") { switchTab(0) }
            }
            if ((tab <= 2 || localCatalog()) && page > 1)
                addButton(list, "上一页") {
                    page--
                    showCatalog(!localCatalog())
                }
            if ((tab <= 2 || localCatalog()) && hasMore)
                addButton(list, "下一页") {
                    page++
                    showCatalog(!localCatalog())
                }
            if (resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId = resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId = it.id }
            }
            if (focusType) typeButtons[hotContentType]?.requestFocus()
            else if (collectionBack != null && !focusNav) collectionBack?.requestFocus()
            else if (focusNav || resumeCards.isEmpty()) nav[tab].requestFocus()
            else resumeCards.first().requestFocus()
            return
        }
        val cards = mutableListOf<View>()
        val count = 5
        val gap = dp(14)
        val width =
            ((resources.displayMetrics.widthPixels - dp(160) - gap * (count - 1)) / count).toInt()
        displayed.chunked(count).forEach { items ->
            val line = row()
            line.gravity = Gravity.TOP
            items.forEachIndexed { columnIndex, item ->
                val card = column()
                card.setPadding(dp(4), dp(4), dp(4), dp(6))
                focusStyle(card)
                card.contentDescription = item.title
                card.tag = item.id
                catalogCards[item.libraryKey] = card
                val position = if (tab == 2) ranking?.positions?.get(item.id) else null
                val artwork = FrameLayout(this)
                card.addView(
                    artwork,
                    lp(-1, ((width - dp(8)) / TvStyle.POSTER_ASPECT).roundToInt()),
                )
                val image =
                    ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                artwork.addView(image, FrameLayout.LayoutParams(-1, -1))
                loadCover(image, item.cover)
                cardImages[item.id] = image to item.cover
                if (tab == 2) {
                    val rankLabel = position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    artwork.addView(
                        text(rankLabel, 15f).apply {
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(8), dp(5), dp(8), dp(5))
                            background =
                                rounded(
                                    if ((position?.rank ?: Int.MAX_VALUE) <= 3) accent
                                    else Color.rgb(28, 31, 39)
                                )
                        },
                        FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START),
                    )
                    card.contentDescription =
                        "$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(
                    text(item.title, 14f).apply {
                        maxLines = 2
                        minLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(3), dp(5), dp(3), 0)
                    },
                    lp(-1, -2).apply { weight = 1f },
                )
                val cloud = if (item.source == "hongguo" && isHistory()) mergedCloudProgress(item.id) else null
                val progress =
                    cloud?.let {
                        WatchProgress(
                            it.series,
                            it.episodeId,
                            it.episodeIndex,
                            it.position,
                            it.duration,
                            false,
                            it.updatedAt,
                        )
                    }
                        ?: if (isHistory() || collection == "resume") library.progress(item)
                        else null
                val summary =
                    when {
                        tab == 5 -> collectionEpisodeLabel(item) + "\n" + selectionStatus(item)
                        tab == 3 -> collectionEpisodeLabel(item)
                        tab == 4 ->
                            collectionEpisodeLabel(item) +
                                (progress?.let { " · ${formatTime(it.position)}" } ?: "")
                        tab == 2 -> position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
                        else -> item.badge
                    }
                val badge =
                    text(summary, 12f, if (tab == 2) accent else muted)
                        .apply {
                            maxLines = if (tab == 5) 3 else if (tab == 3 || tab == 4) 2 else 1
                            minLines = maxLines
                            minHeight =
                                dp(if (tab == 5) 45 else if (tab == 3 || tab == 4) 31 else 18)
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(3), 0, 0, 0)
                        }
                card.addView(badge, lp(-1, -2))
                if (isFavorites()) favoriteBadges[item.libraryKey] = badge
                card.setOnClickListener {
                    if (reservationNotice(item, card)) return@setOnClickListener
                    catalogFocus = item.libraryKey
                    openDetail(
                        item,
                        isHistory() ||
                            collection == "resume" ||
                            collection == "updates",
                        cloudProgress =
                            if (item.source == "hongguo" && isHistory()) mergedCloudProgress(item.id) else null,
                    )
                }
                card.setOnLongClickListener {
                    catalogFocus = item.libraryKey
                    quickActions(item, card)
                    true
                }
                card.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_MENU) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            catalogFocus = item.libraryKey
                            quickActions(item, card)
                        }
                        true
                    } else false
                }
                card.setOnFocusChangeListener { _, focused ->
                    card.background = TvStyle.card(this, focused)
                    if (focused) {
                        catalogFocus = item.libraryKey
                        loadCover(image, item.cover)
                        preview.show(collectionPreviewSeries(item), selectionStatus(item))
                        if (!restoringScroll)
                            scroll.post {
                                scroll.smoothScrollTo(
                                    0,
                                    when {
                                        line.top < scroll.scrollY -> line.top
                                        line.bottom > scroll.scrollY + scroll.height ->
                                            if (line.height >= scroll.height) line.top
                                            else (line.bottom - scroll.height).coerceAtLeast(0)
                                        else -> scroll.scrollY
                                    },
                                )
                            }
                    }
                }
                // The row measures its tallest card, then stretches siblings to keep badges
                // aligned.
                line.addView(
                    card,
                    lp(width, -1).apply { if (columnIndex < count - 1) rightMargin = gap },
                )
                cards += card
            }
            list.addView(line, lp(-1, -2).apply { bottomMargin = dp(10) })
        }
        val paging = row()
        paging.gravity = Gravity.CENTER
        var prev: View? = null
        var next: View? = null
        if (tab <= 2 || localCatalog()) {
            prev =
                addButton(paging, "上一页") {
                        if (page > 1) {
                            page--
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = page > 1
                        isFocusable = page > 1
                        alpha = if (page > 1) 1f else .4f
                    }
            paging.addView(
                text(
                        if (localCatalog())
                            "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页"
                        else if (tab == 2 && ranking != null) "第 $page / ${ranking!!.totalPages} 页"
                        else "第 $page 页",
                        14f,
                        muted,
                    )
                    .apply { gravity = Gravity.CENTER },
                lp(dp(if (tab == 2) 135 else 95), dp(44)),
            )
            next =
                addButton(paging, "下一页") {
                        if (hasMore) {
                            page++
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = hasMore
                        isFocusable = hasMore
                        alpha = if (hasMore) 1f else .4f
                    }
            if (collection == "hot" && !hasMore && collectionReturn?.hasMore == true) {
                next =
                    addButton(paging, "下一批热门") {
                        showMoreHot()
                    }
            }
            list.addView(paging, lp(-1, dp(50)))
        }
        cards.forEachIndexed { index, card ->
            card.nextFocusLeftId = if (index % count == 0) nav[tab].id else cards[index - 1].id
            card.nextFocusRightId =
                if (index % count == count - 1 || index == cards.lastIndex) card.id
                else cards[index + 1].id
            card.nextFocusUpId =
                if (index < count)
                    (searchInput?.id
                        ?: collectionBack?.id
                        ?: reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id
                        ?: typeButtons[hotContentType]?.id
                        ?: rankRefresh?.id
                        ?: favoriteCheck?.id
                        ?: historyManage?.id
                        ?: resumeCards.getOrNull(minOf(index, 2))?.id
                        ?: nav[tab].id)
                else cards[index - count].id
            card.nextFocusDownId =
                if (index + count < cards.size) cards[index + count].id
                else if (index / count < cards.lastIndex / count) cards.last().id
                else
                    next?.takeIf { it.isFocusable }?.id
                        ?: prev?.takeIf { it.isFocusable }?.id
                        ?: card.id
        }
        nav.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: typeButtons[hotContentType]?.id
                    ?: rankRefresh?.id
                    ?: favoriteCheck?.id
                    ?: historyManage?.id
                    ?: cards.first().id
        }
        rankRefresh?.nextFocusDownId = cards.first().id
        historyManage?.nextFocusDownId =
            reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id ?: cards.first().id
        reservationFilters.forEach { it.nextFocusDownId = cards.first().id }
        favoriteCheck?.nextFocusDownId = cards.first().id
        collectionBack?.nextFocusDownId = cards.first().id
        typeButtons.values.forEach { it.nextFocusDownId = cards.first().id }
        resumeCards.forEachIndexed { index, v ->
            v.nextFocusDownId = cards[minOf(index, cards.lastIndex)].id
        }
        if (resumeCards.isNotEmpty())
            cards.take(count).forEachIndexed { index, v ->
                v.nextFocusUpId = resumeCards[minOf(index, resumeCards.lastIndex)].id
            }
        else
            homeUpdates?.let { updates ->
                updates.nextFocusUpId = typeButtons[hotContentType]?.id ?: nav[0].id
                updates.nextFocusDownId = cards.first().id
                cards.take(count).forEach { it.nextFocusUpId = updates.id }
            }
        typeButtons.values.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: resumeCards.firstOrNull()?.id
                    ?: homeUpdates?.id
                    ?: cards.first().id
        }
        searchInput?.nextFocusDownId = cards.first().id
        searchButton?.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id }
        if (focusType) typeButtons[hotContentType]?.requestFocus()
        else if (focusNav) nav[tab].requestFocus()
        else if (
            resumeCards.isNotEmpty() &&
                (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))
        )
            (resumeCards.firstOrNull { it.tag == catalogFocus } ?: resumeCards.first())
                .requestFocus()
        else cards[displayed.indexOfFirst { it.id == catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll = scrollPositions[catalogPageKey]
        scroll.post {
            if (catalogScroll !== scroll) return@post
            savedScroll?.let { scroll.scrollTo(0, it) }
            (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                val y =
                    when {
                        line.top < scroll.scrollY -> line.top
                        line.bottom > scroll.scrollY + scroll.height ->
                            if (line.height >= scroll.height) line.top
                            else line.bottom - scroll.height
                        else -> scroll.scrollY
                    }
                scroll.scrollTo(0, y.coerceAtLeast(0))
            }
            restoringScroll = false
        }
    }

    private fun renderContinuousDiscovery(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
    ) {
        val requestQuery = query
        continuousKey = requestQuery
        val upper = tvSearchPanel?.resultBackEntry() ?: searchInput ?: nav[tab]
        lateinit var browser: ContinuousCatalogView
        browser =
            ContinuousCatalogView(
                this,
                if (tvSearchPanel != null) {
                    if (widthDp() < 800) 2 else if (widthDp() < 1200) 3 else 4
                } else 6,
                upper,
                { item, recycled ->
                    if (tvSearchPanel != null) {
                        val card = recycled as? SearchResultCard ?: SearchResultCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    } else {
                        val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    }
                },
                { item -> catalogFocus = item.libraryKey },
                { item ->
                    catalogFocus = item.libraryKey
                    openDetail(item, false)
                },
                { item, anchor ->
                    catalogFocus = item.libraryKey
                    quickActions(item, anchor)
                },
                {
                    val nextPage = page + 1
                    if (nextPage > 100) {
                        hasMore = false
                        browser.append(emptyList(), false)
                    } else
                        work(
                            { searchBySelectedOfficialSource(requestQuery, nextPage) },
                            { result ->
                                if (continuousCatalog === browser) {
                                    val seen = catalog.mapTo(HashSet()) { it.id }
                                    catalog = catalog + result.items.filter { seen.add(it.id) }
                                    page = nextPage
                                    hasMore = result.hasMore && page < 100
                                    browser.append(result.items, hasMore)
                                    if (tvSearchPanel?.showingResults == true && catalog.size < 12 && hasMore && page < 5)
                                        browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
                                }
                            },
                            { problem ->
                                if (continuousCatalog === browser) {
                                    browser.fail(problem)
                                    if (problem is SearchSessionExpiredException)
                                        tvTools.confirm(
                                            "搜索结果已过期",
                                            "当前列表已保留，是否重新搜索？",
                                            browser.next,
                                        ) {
                                            runSearch(requestQuery)
                                        }
                                }
                            },
                        )
                },
            )
        if (tvSearchPanel != null) browser.useSearchPresentation()
        continuousCatalog = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        val position =
            catalogFocus
                .takeIf { it.isNotBlank() }
                ?.let { id ->
                    continuousPositions[continuousKey]?.takeIf { it.id == id }
                        ?: ContinuousCatalogView.Position(id, 0)
                }
        browser.show(catalog, hasMore && page < 100, position)
        if (tvSearchPanel?.showingResults == true && catalog.size < 12 && hasMore && page < 5)
            browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
        nav.forEach { it.nextFocusDownId = searchInput?.id ?: upper.id }
        searchInput?.nextFocusDownId = browser.grid.id
        searchButton?.nextFocusDownId = browser.grid.id
        searchActions.forEach { it.nextFocusDownId = browser.grid.id }
        searchSuggestions?.updateNavigation()
        tvSearchPanel?.let { panel ->
            panel.updateNavigation()
            browser.setSideEntry(if (panel.showingResults) panel.resultBackEntry() else panel.middleEntry() ?: panel.entry())
            nav.forEach { it.nextFocusDownId = panel.entry().id }
        }
        if (focusNav) nav[tab].requestFocus()
        else if (focusType) upper.requestFocus() else browser.enter()
    }

    private fun reservationNotice(series: Series, anchor: View): Boolean {
        if (tab != 5) return false
        val row =
            cloudAccount.reservationState(reservationOnline).rows.firstOrNull {
                it.series.id == series.id
            } ?: return true
        if (row.online) return false
        tvTools.info(series.title, reservationDescription(row) + "\n上线后可在「已上线」中打开观看。", anchor)
        return true
    }

    /** Homepage overlay reuses the account reservation flow without changing detail pages. */
    private fun showHomeRelated(series: Series, anchor: View) {
        fun stillCurrent() = screen == "catalog" && tab == 8 && homeFeedState.current?.id == series.id
        Toast.makeText(this, "正在读取相关作品…", Toast.LENGTH_SHORT).show()
        work(
            { RelatedWorks.ordered(series, repository.related(series.id)) },
            { rows ->
                if (stillCurrent()) {
                    if (rows.isEmpty()) tvTools.info("相关剧集", "暂无相关剧集或可预约作品", anchor)
                    else tvTools.choose(
                        "${series.title} · 相关剧集",
                        rows.map { "${it.series.title} · ${if (it.upcoming) cloudAccount.reservationLabel(it) else "查看剧集"}" },
                        anchor,
                        { index ->
                            val chosen = rows[index]
                            if (!chosen.upcoming) openDetail(chosen.series, false)
                            else if (!cloudAccount.signedIn) cloudAccount.show()
                            else {
                                val accountScope = cloudAccount.historyScope
                                cloudAccount.reserve(chosen) { message ->
                                    if (stillCurrent() && accountScope == cloudAccount.historyScope)
                                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        covers = rows.map { it.series.cover },
                        loadCover = ::loadCover,
                    )
                }
            },
            { if (stillCurrent()) tvTools.choose("相关剧集读取失败", listOf("重试"), anchor, { showHomeRelated(series, anchor) }) },
        )
    }

    private fun reservationDescription(row: CloudReservation): String {
        if (row.online) return "已上线 · 可观看"
        if (row.publishText.isNotBlank()) return "待上线 · ${row.publishText}"
        return if (row.publishAt > 0)
            "待上线 · 预计 " +
                java.text
                    .SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(row.publishAt))
        else "待上线 · 上线时间暂未公布"
    }

    private fun selectionStatus(series: Series): String {
        if (tab == 5)
            return cloudAccount
                .reservationState(reservationOnline)
                .rows
                .firstOrNull { it.series.id == series.id }
                ?.let(::reservationDescription)
                .orEmpty()
        if (series.source == "hongguo" && isHistory() && mergedCloudProgress(series.id) != null)
            return mergedCloudProgress(series.id)
                ?.let { "账号进度 · 第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                .orEmpty()
        val progress = library.progress(series)
        return listOf(
                if (library.favorite(series)) "已在本机收藏" else "",
                if (library.queued(series)) "稍后看" else "",
                if (library.watched(series)) "整剧已看完"
                else
                    progress
                        ?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                        .orEmpty(),
            )
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }

    private fun renderHome(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
        loading: Boolean,
    ) {
        homeUpdateCount = library.updatedFavorites()
        val preview = SeriesPreview(this)
        selectionPreview = preview
        val filter = nav[0]
        val shelves = homeShelves()
        val home =
            HomeScreen(
                this,
                filter,
                ::loadCover,
                { item, label ->
                    preview.show(
                        item,
                        if (label.startsWith("第 ")) selectionStatus(item)
                        else
                            listOf(label, selectionStatus(item))
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                    )
                },
                { item, resume -> openDetail(item, resume) },
                ::quickActions,
                { catalogFocus = it },
            )
        home.setSideEntry(nav[0])
        shelves.firstOrNull { it.key == "resume" }?.entries?.firstOrNull()?.let { entry ->
            home.setLeadingSection(HomeSpotlight(this, entry.series, entry.label, true, ::loadCover) { resume ->
                openDetail(entry.series, resume)
            })
        }
        homeScreen = home
        body.addView(home, lp(-1, 0).apply { weight = 1f })
        val hot = catalog.filterNot { it.id in library.hidden() }
        home.render(
            shelves,
            catalogFocus,
            !focusNav && !focusType,
            if (hasMore) {
                {
                    showMoreHot()
                }
            } else null,
            homePosition,
        )
        home.showStatus(if (loading && hot.isEmpty()) "正在加载热门…" else "")
        if (focusNav || focusType) nav[0].requestFocus()
        if (hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged = true
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}",
                )
            }
        }
        if (launchStarted > 0) {
            val started = launchStarted
            launchStarted = 0
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}",
                )
            }
        }
    }

    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent = library.history().filterNot { library.watched(it.series) }
        val updates = library.favorites().filter { (library.favoriteUpdate(it)?.added ?: 0) > 0 }
        val later = library.later()
        val hidden = library.hidden()
        val hot = catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf(
                "resume",
                "接着看",
                recent.take(8).map { p ->
                    HomeScreen.Entry(
                        p.series,
                        "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",
                        true,
                        if (p.duration > 0) (p.position * 100 / p.duration).toInt().coerceIn(0, 100)
                        else null,
                    )
                },
                if (recent.size > 8) {
                    { showCollection("resume") }
                } else null,
            ),
            HomeScreen.Shelf(
                "updates",
                "收藏有更新",
                updates.take(8).map { HomeScreen.Entry(it, library.favoriteLabel(it.id), true) },
                if (updates.size > 8) {
                    { showCollection("updates") }
                } else null,
            ),
            HomeScreen.Shelf(
                "later",
                "稍后看",
                later.take(10).map { HomeScreen.Entry(it, "稍后看 · 长按管理") },
                if (later.size > 10) {
                    { showCollection("later") }
                } else null,
            ),
            HomeScreen.Shelf(
                "hot",
                "热门发现",
                hot.take(10).map { HomeScreen.Entry(it, it.badge.ifBlank { "查看剧集" }) },
                if (hot.size > 10) {
                    { showCollection("hot") }
                } else null,
            ),
        )
    }

    private fun refreshLibraryCards(changedId: String, removed: Boolean = false) {
        if (screen != "catalog") return
        val home = homeScreen
        if (home != null) {
            home.updateShelves(homeShelves(), requestFocus = true)
            home.refreshSelection()
            return
        }
        if (removed && (localCatalog() || tab == 0)) {
            val oldIds = catalogCards.keys.toList()
            val index = oldIds.indexOf(changedId).coerceAtLeast(0)
            if (localCatalog()) {
                catalog = localItems()
                page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
                hasMore = page * pageSize < catalog.size
            }
            val remaining =
                if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
                else catalog.filterNot { it.id in library.hidden() }
            catalogFocus =
                remaining
                    .getOrNull(index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)))
                    ?.libraryKey
                    .orEmpty()
            val y = catalogScroll?.scrollY ?: 0
            scrollPositions[catalogPageKey] = y
            artwork.cancelPage()
            favoriteBadges.clear()
            catalogBody?.let { body ->
                body.removeAllViews()
                catalogGrid(body, false)
            }
        } else {
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { selectionPreview?.show(collectionPreviewSeries(it), selectionStatus(it)) }
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { favoriteBadges[changedId]?.text = collectionEpisodeLabel(it) }
        }
    }

    private fun quickActions(series: Series, anchor: View) {
        if (reservationNotice(series, anchor)) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions +=
            (if (
                library.progress(series) != null ||
                    series.source == "hongguo" && isHistory() && cloudAccount.progress(series.id) != null
            )
                "继续观看"
            else "直接播放") to
                {
                    openDetail(
                        series,
                        true,
                        cloudProgress =
                            if (series.source == "hongguo" && isHistory()) mergedCloudProgress(series.id) else null,
                    )
                }
        actions += "查看剧集详情" to { openDetail(series) }
        actions +=
            (if (series.source == "hongguo" && cloudAccount.signedIn) cloudAccount.favoriteActionLabel(series.id) else if (library.favorite(series)) "取消本机收藏" else "加入本机收藏") to {
                if (series.source == "hongguo" && cloudAccount.signedIn) accountFavoriteAction(series, anchor) else {
                    val added = library.toggle(series)
                    Toast.makeText(this, if (added) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT).show()
                }
            }
        actions +=
            (if (library.favorite(series)) "取消本机收藏" else "加入本机收藏") to
                {
                    val added = library.toggle(series)
                    Toast.makeText(this, if (added) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT)
                        .show()
                    refreshLibraryCards(
                        series.libraryKey,
                        !added && (isFavorites() || collection == "updates"),
                    )
                    if (added && series.source == "hongguo") favoriteMonitor.check()
                }
        actions += "查看完整标题" to { tvTools.info("完整标题", series.title, anchor) }
        if (isHistory() && library.progress(series) != null) actions += "管理本机观看记录" to { manageHistory(series, anchor) }
        tvTools.choose(
            series.title,
            actions.map { it.first },
            anchor,
            { actions[it].second() },
            compact = true,
        )
    }

    private fun detailFavoriteLabel(series: Series): String =
        if (series.source == "hongguo" && cloudAccount.signedIn) cloudAccount.favoriteActionLabel(series.id)
        else if (library.favorite(series)) "取消本机收藏" else "加入本机收藏"

    private fun accountFavoriteAction(series: Series, anchor: View?) {
        if (!cloudAccount.signedIn) {
            cloudAccount.show()
            return
        }
        if (cloudAccount.favoriteState().loading) {
            Toast.makeText(this, "账户收藏正在处理，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val pending = cloudAccount.favoriteNeedsRefresh(series.id)
        val add = cloudAccount.favoriteTarget(series.id)
        val scope = cloudAccount.historyScope
        val apply = {
            if (scope == cloudAccount.historyScope && cloudAccount.signedIn)
                cloudAccount.changeFavorite(series, add) { message ->
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
        }
        if (add || pending) apply()
        else tvTools.confirm("取消账户收藏", "将《${series.title}》从账户收藏中移除？", anchor, apply)
    }

    private fun refreshFavoriteLabels() {
        if (screen != "catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id, label) ->
            val value =
                catalog.firstOrNull { it.id == id }?.let(::collectionEpisodeLabel)
                    ?: return@forEach
            if (label.text.toString() != value) label.text = value
        }
        favoriteStatus?.text = favoriteMonitor.status
        favoriteCheck?.text = if (favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text = "收藏更新 ${library.updatedFavorites()} 部"
        val home = homeScreen
        if (
            screen == "catalog" &&
                tab == 0 &&
                page == 1 &&
                collection == null &&
                home != null &&
                library.updatedFavorites() != homeUpdateCount
        ) {
            // A stable resume key can be restored without moving the user's selection.
            if (
                !tvTools.showing &&
                    !updater.showing &&
                    currentFocus?.tag?.toString()?.startsWith("resume:") == true
            ) {
                homeUpdateCount = library.updatedFavorites()
                home.updateShelves(homeShelves())
            } else {
                home.showStatus("收藏更新 ${library.updatedFavorites()} 部")
            }
        }
    }

    private fun accountSettingsLabel() =
        if (cloudAccount.signedIn) "当前已登录红果账户" else "当前未登录，可继续使用本机收藏与历史"

    // 分类与内容并列显示；焦点位置仅在当前应用会话内记忆。
    private fun settings(parent: LinearLayout) {
        parent.addView(Space(this), lp(1, dp(20)))
        val layout = row().apply { gravity = Gravity.TOP }
        parent.addView(layout, lp(-1, 0).apply { weight = 1f })
        val sidebar = column()
        layout.addView(sidebar, lp(dp(170), -1).apply { rightMargin = dp(22) })
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = false }
        val content = column().apply {
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = TvVisual.panel(this@MainActivity)
        }
        scroll.addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        layout.addView(scroll, lp(0, -1).apply { weight = 1f })
        val categories = listOf("检查更新", "播放", "外观与操作", "账户", "关于应用", "播放来源", "下载管理", "找剧来源")
        val entries = mutableListOf<View>()
        fun setting(label: String, action: () -> Unit): TextView {
            val view = SettingsValueView(this).apply {
                text = label
                textSize = 16f
                minimumHeight = dp(46)
                focusStyle(this)
                setPadding(dp(20), dp(8), dp(18), dp(8))
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused ->
                    background = TvVisual.row(this@MainActivity, focused)
                    invalidate()
                }
                setOnClickListener { action() }
            }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(4) })
            entries += view
            return view
        }
        fun toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
            val view = row().apply {
                focusStyle(this)
                setPadding(dp(20), dp(11), dp(14), dp(11))
                minimumHeight = dp(46)
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused -> background = TvVisual.row(this@MainActivity, focused) }
            }
            view.addView(text(label, 15f), lp(0, -2).apply { weight = 1f })
            val control = SettingsSwitch(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (android.os.Build.VERSION.SDK_INT >= 23) thumbTintList = android.content.res.ColorStateList.valueOf(white)
                if (android.os.Build.VERSION.SDK_INT >= 23) trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, TvStyle.outline))
            }
            view.addView(control)
            view.setOnFocusChangeListener { _, focused ->
                view.background = TvVisual.row(this@MainActivity, focused)
                (view.getChildAt(0) as? TextView)?.setTextColor(TvVisual.primary)
                control.rowFocused = focused
            }
            fun describe() { view.contentDescription = "$label，${if (control.isChecked) "开启" else "关闭"}，按确定切换" }
            describe()
            view.setOnClickListener { control.isChecked = !control.isChecked; change(control.isChecked); describe() }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(8) })
            entries += view
        }
        lateinit var render: (Int) -> Unit
        val buttons = categories.mapIndexed { index, title ->
            button(title, onClick = {
                if (settingsGroup != index) render(index)
                settingsRows.getOrNull(settingsPositions[index].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
            }).apply {
                tag = "settings-category-$index"
                minHeight = dp(52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(22), dp(10), dp(12), dp(10))
                sidebar.addView(this, lp(-1, -2).apply { bottomMargin = dp(8) })
                setOnFocusChangeListener { _, focused ->
                    if (focused) render(index)
                    background = TvVisual.row(this@MainActivity, focused, settingsGroup == index, category = true)
                    setTextColor(if (focused || settingsGroup == index) TvVisual.focusedValue else muted)
                }
            }
        }
        settingsSidebar = buttons
        render = { index ->
            settingsGroup = index
            entries.clear()
            settingsAccountStatus = null
            content.removeAllViews()
            scroll.scrollTo(0, 0)
            content.addView(text(categories[index], 20f).apply { setTypeface(null, Typeface.BOLD) })
            content.addView(View(this).apply { setBackgroundColor(TvStyle.outline) }, lp(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            when (index) {
                0 -> {
                    content.addView(text("当前版本  ·  ${BuildConfig.VERSION_NAME}", 17f).apply {
                        setPadding(0, dp(4), 0, dp(12))
                    })
                    content.addView(text("主动检查新版本，查看更新并下载安装。", 15f, muted).apply {
                        setPadding(0, 0, 0, dp(16))
                    })
                    lateinit var updates: TextView
                    updates = setting("检查更新") { updater.show(updates) }
                    lateinit var route: TextView
                    route = setting("更新线路  ·  ${updater.updateRoute.label}") {
                        tvTools.choose(
                            title = "更新线路",
                            labels = AppUpdateRoute.entries.map { it.label },
                            anchor = route,
                            onChoice = { index ->
                                updater.updateRoute = AppUpdateRoute.entries[index]
                                route.text = "更新线路  ·  ${updater.updateRoute.label}"
                            },
                            selected = updater.updateRoute.ordinal,
                        )
                    }
                }
                1 -> {
                    lateinit var qualityButton: TextView
                    qualityButton = setting("默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton, false) }
                    lateinit var speed: TextView
                    speed = setting("默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(speed, false) }
                    lateinit var danmaku: TextView
                    danmaku = setting("弹幕设置") { social.settings(danmaku) }
                    lateinit var frame: TextView
                    frame = setting("画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame, false) }
                    lateinit var rotationButton: TextView
                    rotationButton = setting("画面旋转  ·  ${library.videoRotation}°") { showRotationPicker(rotationButton) }
                    lateinit var decoder: TextView
                    decoder = setting("解码方式  ·  ${library.videoDecoderMode.label}") { showVideoDecoderPicker(decoder, false) }
                    toggle("手動指定清晰度時鎖定（不可用時才嘗試下一來源）", playbackQualitySettings.isLocked) {
                        playbackQualitySettings.isLocked = it
                        if (it) softwareQualityLimitedEpisode = null
                    }
                    toggle("常驻播放进度", library.alwaysShowProgress) { library.alwaysShowProgress = it }
                    toggle("自动连播", library.autoNext) { library.autoNext = it }
                    toggle("跨季自动连播（需开启自动连播）", library.seasonAutoplay) { library.seasonAutoplay = it }
                }
                2 -> {
                    lateinit var theme: TextView
                    theme = setting("界面主题  ·  ${TvStyle.current.label}") {
                        tvTools.choose("界面主题", TvStyle.themes.map { it.label }, theme, { choice ->
                            TvStyle.select(this, TvStyle.themes[choice])
                            catalogShell = null
                            showCatalog()
                        }, selected = TvStyle.themes.indexOf(TvStyle.current))
                    }
                    val labels = listOf("首页", "找剧", "排行榜", "收藏", "观看历史", "账户预约", "设置", "搜索", "随心看")
                    lateinit var startup: TextView
                    startup = setting("启动页面  ·  ${labels[library.startupPage]}") {
                        tvTools.choose("启动页面", labels, startup, { choice ->
                            library.startupPage = choice
                            startup.text = "启动页面  ·  ${labels[choice]}"
                        }, selected = library.startupPage)
                    }
                    toggle("随心看自动播放", library.homeAutoplay) { library.homeAutoplay = it }
                    val clocks = listOf("关闭", "操作时显示", "始终显示")
                    lateinit var clock: TextView
                    clock = setting("播放时钟  ·  ${clocks[library.clockMode]}") {
                        tvTools.choose("播放时钟", clocks, clock, { choice ->
                            library.clockMode = choice
                            clock.text = "播放时钟  ·  ${clocks[choice]}"
                        }, selected = library.clockMode)
                    }
                }
                3 -> {
                    content.addView(text(accountSettingsLabel(), 15f, muted).apply {
                        settingsAccountStatus = this
                        setPadding(0, 0, 0, dp(14))
                    })
                    setting("登录与账户管理") { cloudAccount.show() }
                    setting("手机控制台 · 搜索 / 遥控 / 账户片单") { phoneConsole.show(null) }
                }
                5 -> {
                    content.addView(text("播放来源按上方优先级依次尝试。hongguo-web SDK helper 需先在同一局域网的 NAS／PC／Docker 主机部署服务，再设置 HTTP／HTTPS 地址；电视端只请求其 Range 媒体 API，官方 SDK 签名与 CENC 解密在服务器端完成。", 14f, muted).apply {
                        setPadding(0, 0, 0, dp(12))
                    })
                    val sourceRows = mutableListOf<View>()
                    fun refreshSources(restoreFocusTag: String? = null) {
                        val order = playbackSourceSettings.order()
                        val enabled = playbackSourceSettings.enabled()
                        sourceRows.forEach { content.removeView(it) }
                        sourceRows.clear()
                        order.forEachIndexed { position, id ->
                            val source = playbackSourceSettings.sources.first { it.id == id }
                            val row = row().apply {
                                focusStyle(this)
                                setPadding(dp(14), dp(10), dp(12), dp(10))
                                background = TvVisual.row(this@MainActivity, false)
                                minimumHeight = dp(62)
                                setOnFocusChangeListener { _, focused -> background = TvVisual.row(this@MainActivity, focused) }
                            }
                            val indexLabel = text("${position + 1}.", 16f, muted)
                            row.addView(indexLabel, lp(dp(36), -2))
                            val copy = column()
                            copy.addView(text(source.title, 15f))
                            val nativeFailure = if (id == "openhongguo" && !source.available)
                                openHongguoAdapter.runtimeFailureSummary else ""
                            val processAbi = if (id == "openhongguo")
                                "\n目前執行 ABI：${openHongguoAdapter.processAbi}" else ""
                            val description = source.description + processAbi +
                                if (nativeFailure.isNotBlank()) "\nAndroid 載入診斷：$nativeFailure" else ""
                            copy.addView(text(description, 12f, if (source.available) muted else Color.rgb(208, 151, 84)))
                            row.addView(copy, lp(0, -2).apply { weight = 1f })
                            val state = when {
                                !source.available && id == "sdk" -> "未設定服務"
                                !source.available && id == "openhongguo" -> "載入失敗"
                                !source.available -> "不可用"
                                id in enabled -> "已啟用"
                                else -> "已停用"
                            }
                            row.addView(text(state, 12f, if (source.available && id in enabled) accent else muted))
                            fun sourceAction(label: String, active: Boolean, tag: String, action: () -> Unit) {
                                val control = Button(this).apply {
                                    text = label
                                    isAllCaps = false
                                    isFocusable = true
                                    isEnabled = active
                                    textSize = 14f
                                    minWidth = dp(46)
                                    minHeight = dp(42)
                                    setPadding(dp(8), 0, dp(8), 0)
                                    focusStyle(this)
                                    this.tag = tag
                                    setOnClickListener { action() }
                                }
                                row.addView(control, lp(-2, -2).apply { leftMargin = dp(4) })
                            }
                            sourceAction("↑", position > 0, "source-up-$id") {
                                playbackSourceSettings.move(id, -1)
                                refreshSources("source-up-$id")
                            }
                            sourceAction("↓", position < order.lastIndex, "source-down-$id") {
                                playbackSourceSettings.move(id, 1)
                                refreshSources("source-down-$id")
                            }
                            sourceAction(if (id in enabled) "停用" else "啟用", source.available, "source-toggle-$id") {
                                playbackSourceSettings.setEnabled(id, id !in enabled)
                                refreshSources("source-toggle-$id")
                            }
                            row.setOnClickListener {
                                tvTools.info(source.title, source.description, row)
                            }
                            content.addView(row, lp(-1, -2).apply { bottomMargin = dp(6) })
                            sourceRows += row
                        }
                        restoreFocusTag?.let { tag ->
                            content.post { content.findViewWithTag<View>(tag)?.requestFocus() }
                        }
                    }
                    setting("設定 hongguo-web SDK Helper") {
                        showHongguoWebSdkSettings(currentFocus) { restoreTag ->
                            refreshSources(restoreTag)
                        }
                    }
                    setting("恢復預設來源順序") {
                        playbackSourceSettings.reset()
                        refreshSources()
                    }
                    refreshSources()

                    val strategyStatus = text(strategyStatusText(playbackStrategyPack.status()), 13f, muted).apply {
                        setPadding(0, dp(12), 0, dp(8))
                    }
                    content.addView(strategyStatus)
                    setting(if (playbackStrategyPack.status().enabled) "停用自動簽名策略更新" else "啟用自動簽名策略更新") {
                        val changed = playbackStrategyPack.setEnabled(!playbackStrategyPack.status().enabled)
                        strategyStatus.text = strategyStatusText(changed)
                    }
                    setting("立即檢查簽名策略更新") {
                        if (!strategyCheckRunning) {
                            strategyStatus.text = "正在檢查簽名策略……"
                            checkPlaybackStrategyPack(force = true) { next ->
                                strategyStatus.text = strategyStatusText(next)
                            }
                        } else {
                            strategyStatus.text = strategyStatusText(playbackStrategyPack.status()) + "\\n正在檢查中"
                        }
                    }
                    setting("回滾上一版簽名策略") {
                        val rolledBack = playbackStrategyPack.rollback()
                        strategyStatus.text = strategyStatusText(rolledBack)
                    }
                    setting("恢復內置簽名策略") {
                        val reset = playbackStrategyPack.resetToEmbedded()
                        strategyStatus.text = strategyStatusText(reset)
                    }
                }
                6 -> {
                    content.addView(text("下載續傳暫存與預設 MP4 都放在 hongguoTV 應用私有空間，不需要額外的「檔案與媒體」廣泛權限；只有匯出到 USB／外部資料夾時才需要系統資料夾選擇器。此 Sony TV 若沒有選擇器，仍可在 App 內下載、本機連續播放與刪除。HLS 離線快取由 App 管理。", 14f, muted).apply {
                        setPadding(0, 0, 0, dp(12))
                    })
                    setting("選擇 MP4 下載位置") { chooseDownloadDirectory() }
                    setting("恢復應用私有下載位置") {
                        downloadManager.setDownloadDirectory(null)
                        Toast.makeText(this, "已恢復應用私有下載位置", Toast.LENGTH_SHORT).show()
                    }
                    setting("查看目前下載目錄") {
                        tvTools.info("下載目錄", downloadManager.downloadDirectoryInfo(), content)
                    }
                    setting("打開下載管理") { showDownloadManager() }
                }
                7 -> {
                    val selectedSource = dramaSearchSettings.source()
                    content.addView(text(
                        "找劇可選官方 App 動態策略、官網搜尋、OpenHongguo 社區 SDK，或已設定的 hongguo-web SDK Helper；每次只查所選的一個來源，不混合也不自動切換。sfytj/hongguo JS 模組仍待 Android 宿主接入。",
                        14f, muted,
                    ).apply { setPadding(0, 0, 0, dp(12)) })
                    lateinit var searchSource: TextView
                    val sourceDescription = text(selectedSource.description, 13f, muted).apply {
                        setPadding(dp(20), 0, dp(12), dp(12))
                    }
                    searchSource = setting("目前找劇方式 · ${selectedSource.title}") {
                        val options = DramaSearchSource.values()
                        tvTools.choose(
                            title = "选择找剧方式",
                            labels = options.map { it.title },
                            anchor = searchSource,
                            onChoice = { choice ->
                                val next = options.getOrNull(choice) ?: DramaSearchSource.APP_DYNAMIC
                                if (next == DramaSearchSource.HONGGUO_JS_PENDING) {
                                    tvTools.info(
                                        "紅果 JS 站源模組尚未接入",
                                        "已追蹤 sfytj/hongguo 上游版本，但該模組需要宿主提供 fetch／加密／快取／HTML 解析／媒體解析等 24 個 host API，以及 BigInt 與 ES Module 執行環境。Android TV 尚未完成這些相容介面，因此目前不能啟用找劇或取流；上游更新仍會被檢查並列入更新 PR。",
                                        searchSource,
                                    )
                                    return@choose
                                }
                                if (next == DramaSearchSource.HONGGUO_WEB_HELPER && !hongguoWebSdkSettings.isConfigured) {
                                    showHongguoWebSdkSettings(searchSource) {
                                        if (hongguoWebSdkSettings.isConfigured) {
                                            dramaSearchSettings.select(next)
                                            searchSource.text = "目前找劇方式 · ${next.title}"
                                            sourceDescription.text = next.description
                                            tabState.remove(7)
                                            Toast.makeText(this, "已設定並切換為${next.title}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                    return@choose
                                }
                                dramaSearchSettings.select(next)
                                searchSource.text = "目前找劇方式 · ${next.title}"
                                sourceDescription.text = next.description
                                // Discard cached results so returning to the search tab reloads page 1
                                // using the newly selected provider.
                                tabState.remove(7)
                                Toast.makeText(this, "已切換為${next.title}，下次進入找劇時生效", Toast.LENGTH_SHORT).show()
                            },
                            selected = options.indexOf(dramaSearchSettings.source()).coerceAtLeast(0),
                        )
                    }
                    content.addView(sourceDescription)
                    setting("恢復預設找劇方式（官方 App 動態策略）") {
                        dramaSearchSettings.reset()
                        val defaultSource = dramaSearchSettings.source()
                        searchSource.text = "目前找劇方式 · ${defaultSource.title}"
                        sourceDescription.text = defaultSource.description
                        tabState.remove(7)
                    }
                }
                4 -> {
                    lateinit var about: TextView
                    about = setting("关于hongguoTV") {
                        tvTools.info("关于hongguoTV", "hongguoTV · 非官方客户端\n基于 N3urda/hongguoTV\n功能同步：tsukiyo-zero/hongguoTV\n版本：${BuildConfig.VERSION_NAME}\n整合项目：https://github.com/kanonso/hongguoTV\n\n本应用与红果官方无隶属关系。", about)
                    }
                    lateinit var license: TextView
                    license = setting("开源许可与第三方声明") {
                        val names = listOf(
                            "OPENHONGGUO-APACHE-2.0.txt",
                            "EDDSA-CC0-1.0.txt",
                            "JACKOTOM-GPL-3.0.txt",
                        )
                        val fullText = buildString {
                            append("本原生应用以 GPL-3.0-only 发布。完整许可证与第三方许可文本随 APK assets/licenses 分发。\n")
                            append("openhongguo Android SDK ${BuildConfig.OPENHONGGUO_VERSION}：Apache-2.0\n")
                            append("紅果 JS 站源模組 v${BuildConfig.HONGGUO_JS_MODULE_VERSION}：目前只追蹤上游版本，尚未接入 Android 宿主\n")
                            append("EdDSA-Java BloxBean patch 0.3.1：CC0 1.0\n")
                            append("jackotom/hongguo-drama：GPL-3.0\n\n")
                            names.forEach { name ->
                                append("\n========== $name ==========\n")
                                runCatching {
                                    assets.open("licenses/$name").bufferedReader().use { append(it.readText()) }
                                }.onFailure { append("无法读取许可证文件：${it.message}") }
                                append("\n")
                            }
                        }
                        tvTools.info("开源许可与第三方声明", fullText, license)
                    }
                }
            }
            settingsRows = entries.toList()
            settingsRows.forEachIndexed { position, view ->
                view.nextFocusLeftId = buttons[index].id
                view.nextFocusRightId = view.id
                view.nextFocusUpId = settingsRows.getOrNull(position - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = settingsRows.getOrNull(position + 1)?.id ?: view.id
                val paint = view.onFocusChangeListener
                view.setOnFocusChangeListener { target, focused ->
                    paint?.onFocusChange(target, focused)
                    if (focused) settingsPositions[index] = position
                }
            }
            buttons.forEachIndexed { category, view ->
                view.nextFocusRightId = settingsRows[settingsPositions[index].coerceAtMost(settingsRows.lastIndex)].id
                view.nextFocusUpId = buttons.getOrNull(category - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = buttons.getOrNull(category + 1)?.id ?: view.id
                view.background = TvVisual.row(this@MainActivity, view.hasFocus(), category == index, category = true)
                view.setTextColor(if (view.hasFocus() || category == index) TvVisual.focusedValue else muted)
            }
            nav.forEach { it.nextFocusDownId = buttons[index].id }
        }
        render(settingsGroup)
        parent.addView(text("↑↓ 选择  ·  → 进入选项  ·  ← 返回分类  ·  返回：分类 / 顶部导航", 12f, Color.rgb(112, 122, 140)).apply { setPadding(0, dp(12), 0, 0) })
        settingsRows.getOrNull(settingsPositions[settingsGroup].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
    }

    private fun chooseDownloadDirectory() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                downloadManager.downloadDirectoryUri()?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
            }
        }
        // Some Android TV firmware images omit DocumentsUI entirely. Check before
        // launching to avoid Android's generic "no app can perform this action" toast.
        // Downloads remain usable in app-private storage when no export picker exists.
        val pickerHandlers = packageManager.queryIntentActivities(
            picker,
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
        )
        if (pickerHandlers.none { it.activityInfo?.enabled == true && it.activityInfo?.exported == true }) {
            tvTools.info(
                "此電視不支援選擇外部資料夾",
                "此裝置沒有已啟用的系統文件選擇器（DocumentsUI）。下載仍會保存於 hongguoTV 應用程式私有空間，不需要額外的檔案／媒體權限，並可在「下載管理」中播放及管理；目前只無法匯出到 USB／外部資料夾。",
                root,
            )
            return
        }
        runCatching { startActivityForResult(picker, DOWNLOAD_DIRECTORY_REQUEST_CODE) }
            .onFailure {
                tvTools.info(
                    "選擇下載目錄失敗",
                    "系統資料夾選擇器無法啟動。下載仍會保存於應用程式私有空間。",
                    root,
                )
            }
    }

    private fun playDownloadedTask(task: TvDownloadTask) {
        val completed = downloadManager.snapshot()
            .filter { downloadGroupKey(it) == downloadGroupKey(task) && it.status == TvDownloadStatus.COMPLETED }
            .sortedBy { it.episodeNumber }
        val factory = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(this),
        )
        val playable = mutableListOf<Pair<TvDownloadTask, androidx.media3.exoplayer.source.MediaSource>>()
        completed.forEach { candidate ->
            val source = runCatching {
                if (candidate.mediaFormat == "hls") {
                    TvDownloadRuntime.createHlsMediaSource(applicationContext, candidate.id, candidate.mediaUri)
                } else {
                    val file = java.io.File(candidate.filePath)
                    check(file.isFile && file.canRead()) { "下载文件不存在" }
                    val item = MediaItem.Builder()
                        .setMediaId("download-${candidate.id}")
                        .setUri(android.net.Uri.fromFile(file))
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("${candidate.seriesTitle} · 第 ${candidate.episodeNumber} 集")
                                .build(),
                        )
                        .build()
                    factory.createMediaSource(item)
                }
            }.onFailure {
                android.util.Log.w("HongguoTV", "Skip unavailable downloaded episode ${candidate.episodeNumber}", it)
            }.getOrNull()
            if (source != null) playable += candidate to source
        }
        val startIndex = playable.indexOfFirst { it.first.id == task.id }
        if (startIndex < 0) {
            tvTools.info("本机播放", "下载文件不存在或离线媒体无法读取。", root)
            return
        }
        val mediaSources = playable.map { it.second }
        playDownloadedMediaSource("${task.seriesTitle} · 已下载 ${playable.size} 集") { player ->
            // ExoPlayer's playlist advances to the next available downloaded episode automatically.
            player.setMediaSources(mediaSources, startIndex, 0L)
        }
    }

    private fun playDownloadedFile(path: String, title: String) {
        val file = java.io.File(path)
        if (!file.isFile || !file.canRead()) {
            tvTools.info("本机视频", "下载文件不存在或无法读取。", root)
            return
        }
        playDownloadedMediaSource(title) { player ->
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(file)))
        }
    }

    private fun playDownloadedMediaSource(title: String, setSource: (androidx.media3.exoplayer.ExoPlayer) -> Unit) {
        try {
            sleepTimer.cancel()
            homePlayback = true
            phonePlayback = false
            directPlayback = false
            releasePlayer()
            screen = "player"
            playbackReady = false
            pausedForLifecycle = false
            waitingForFirstFrame = false
            playError = false
            requestedAutoplay = true
            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            val view = PlayerView(this).apply {
                useController = true
                controllerAutoShow = true
                controllerShowTimeoutMs = 5000
                resizeMode = frameResizeMode()
                setKeepContentOnPlayerReset(true)
                setShutterBackgroundColor(Color.BLACK)
            }
            playerView = view
            root.addView(view, FrameLayout.LayoutParams(-1, -1))
            val instance = ensurePlayer()
            view.player = instance
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (player !== instance || screen != "player") return
                    playbackReady = state == Player.STATE_READY
                    if (state == Player.STATE_ENDED) {
                        playbackText.text = "已下载影片播放完毕"
                        showHud()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player !== instance || screen != "player") return
                    playbackReady = false
                    requestedAutoplay = false
                    instance.pause()
                    android.util.Log.e("HongguoTV", "Downloaded media playback failed", error)
                    tvTools.info("本机播放失败", playbackFailureSummary(error), root)
                }
            }
            instance.addListener(listener)
            playerListener = listener
            setSource(instance)
            instance.prepare()
            instance.playWhenReady = true
            syncMediaSession()
            Toast.makeText(this, "本机播放：$title", Toast.LENGTH_SHORT).show()
        } catch (failure: Exception) {
            android.util.Log.e("HongguoTV", "Unable to start in-app downloaded playback", failure)
            runCatching { releasePlayer() }
            screen = "catalog"
            tvTools.info(
                "本机播放启动失败",
                playbackFailureSummary(failure),
                root,
            )
        }
    }

    private fun showDownloadRangeDialog(data: Detail, anchor: View? = null) {
        val total = data.episodes.size
        if (total <= 0) {
            tvTools.info("下载选集", "这部剧暂时没有可下载的集数。", anchor)
            return
        }
        val start = (episodeIndex + 1).coerceIn(1, total)
        val fromPicker = NumberPicker(this).apply {
            minValue = 1
            maxValue = total
            value = start
            wrapSelectorWheel = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val toPicker = NumberPicker(this).apply {
            minValue = 1
            maxValue = total
            value = start
            wrapSelectorWheel = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        fromPicker.setOnValueChangedListener { _, _, value ->
            if (toPicker.value < value) toPicker.value = value
        }
        toPicker.setOnValueChangedListener { _, _, value ->
            if (fromPicker.value > value) fromPicker.value = value
        }
        val fromColumn = column().apply {
            addView(text("从第几集开始", 13f, muted))
            addView(fromPicker, lp(dp(112), dp(112)))
        }
        val toColumn = column().apply {
            addView(text("到第几集结束", 13f, muted))
            addView(toPicker, lp(dp(112), dp(112)))
        }
        val content = row().apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(8))
            addView(fromColumn, lp(0, -2).apply { weight = 1f })
            addView(toColumn, lp(0, -2).apply { weight = 1f })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择下载集数 · 共 $total 集")
            .setView(content)
            .setPositiveButton("下载所选范围", null)
            .setNeutralButton("全部下载 $total 集") { _, _ ->
                downloadManager.enqueueAll(
                    data.series.id, data.series.title, data.episodes,
                    source = data.episodeSource, episodeCount = total,
                    maxQuality = library.maxQuality, startNumber = 1, seriesKey = data.series.libraryKey,
                )
                showDownloadManager(anchor)
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val first = fromPicker.value
                val last = toPicker.value
                if (first > last) {
                    Toast.makeText(this, "结束集数不能早于开始集数", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                downloadManager.enqueueAll(
                    data.series.id, data.series.title, data.episodes.subList(first - 1, last),
                    source = data.episodeSource, episodeCount = total,
                    maxQuality = library.maxQuality, startNumber = first, seriesKey = data.series.libraryKey,
                )
                dialog.dismiss()
                showDownloadManager(anchor)
            }
            fromPicker.requestFocus()
        }
        dialog.show()
    }

    private fun showHongguoWebSdkSettings(anchor: View?, onChanged: (String?) -> Unit) {
        val current = runCatching { hongguoWebSdkSettings.endpoint() }.getOrNull()
        val content = column().apply { setPadding(dp(20), dp(12), dp(20), dp(8)) }
        content.addView(text(
            "此選項連接你自行部署的 kid941005/hongguo-web 服務。請先在 NAS／PC／Docker 主機啟動服務，再填入電視可連線的網址。官方 Python SDK helper、設備註冊與 CENC 解密都在該主機執行；電視只接收解密後的 MP4 Range 串流。",
            13f, muted,
        ).apply { setPadding(0, 0, 0, dp(12)) })
        content.addView(text("服務網址", 13f))
        val baseUrl = EditText(this).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            hint = "http://192.168.1.10:8787"
            setText(current?.baseUrl.orEmpty())
            textSize = 15f
            isFocusable = true
            isFocusableInTouchMode = true
        }
        content.addView(baseUrl, lp(-1, dp(48)).apply { bottomMargin = dp(10) })
        content.addView(text("服務口令（TOKEN，可選）", 13f))
        val token = EditText(this).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "留空代表保留已保存的口令"
            textSize = 15f
            isFocusable = true
            isFocusableInTouchMode = true
        }
        content.addView(token, lp(-1, dp(48)))
        content.addView(text(
            "建議只在可信任的區域網路使用 HTTP；跨網際網路請使用 HTTPS 並設定 TOKEN。同一伺服器可留空保留口令；更換伺服器時必須重新輸入該伺服器的 TOKEN。",
            12f, muted,
        ).apply { setPadding(0, dp(10), 0, 0) })
        val dialog = AlertDialog.Builder(this)
            .setTitle("設定 hongguo-web SDK Helper")
            .setView(content)
            .setPositiveButton("保存", null)
            .setNeutralButton("清除設定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val address = baseUrl.text.toString().trim()
                val secret = token.text.toString()
                try {
                    hongguoWebSdkSettings.save(address, secret)
                    playbackSourceSettings.setEnabled("sdk", true)
                    dialog.dismiss()
                    onChanged("source-toggle-sdk")
                    Toast.makeText(this, "hongguo-web SDK helper 已設定並啟用", Toast.LENGTH_SHORT).show()
                } catch (failure: Exception) {
                    Toast.makeText(this, failure.message ?: "SDK helper 設定失敗", Toast.LENGTH_LONG).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                runCatching { hongguoWebSdkSettings.clear() }
                    .onSuccess {
                        dialog.dismiss()
                        onChanged(null)
                        Toast.makeText(this, "已清除 hongguo-web SDK helper 設定", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure {
                        Toast.makeText(this, it.message ?: "清除設定失敗", Toast.LENGTH_LONG).show()
                    }
            }
        }
        dialog.setOnDismissListener { anchor?.post { anchor.requestFocus() } }
        dialog.show()
        dialog.window?.setBackgroundDrawable(TvVisual.panel(this, modal = true))
        dialog.window?.setDimAmount(.6f)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(TvStyle.text)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(TvStyle.text)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(TvStyle.text)
        baseUrl.requestFocus()
    }

    private fun chooseSeasonMergePreset(seriesTasks: List<TvDownloadTask>) {
        val presets = TvSeasonMergePreset.values()
        val labels = presets.map { it.title }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("選擇合併畫質與檔案大小")
            .setItems(labels) { _, index ->
                presets.getOrNull(index)?.let { mergeDownloadedSeries(seriesTasks, it.id) }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun mergeDownloadedSeries(
        seriesTasks: List<TvDownloadTask>,
        presetId: String = TvSeasonMergePreset.COMPACT.id,
    ) {
        if (TvSeasonMergeState.isBusy(this)) {
            Toast.makeText(this, "已有背景合併任務正在進行", Toast.LENGTH_SHORT).show()
            return
        }
        val completed = seriesTasks.filter { it.status == TvDownloadStatus.COMPLETED }
            .sortedBy { it.episodeNumber }
        val mergeable = completed.filter {
            it.mediaFormat != "hls" &&
                (java.io.File(it.filePath).let { file -> file.isFile && file.canRead() } || it.exportedUri.isNotBlank())
        }
        if (mergeable.size < 2) {
            tvTools.info("合併本季", "至少需要 2 集已完成的 MP4 單檔下載。HLS 離線快取目前不能直接合併。", root)
            return
        }
        val title = seriesTasks.firstOrNull()?.seriesTitle.orEmpty()
        val started = TvSeasonMergeService.start(
            this,
            title,
            mergeable.map(::encodeDownloadMergeInput),
            downloadManager.downloadDirectoryUri()?.toString().orEmpty(),
            presetId,
        )
        Toast.makeText(
            this,
            if (started) "已在背景開始合併 ${mergeable.size} 集；可以繼續瀏覽或播放。" else "無法啟動背景合併，請稍後重試。",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun openSeasonMergeOutput() {
        val state = TvSeasonMergeState.read(this)
        val uri = runCatching {
            if (state.outputUri.isNotBlank()) android.net.Uri.parse(state.outputUri)
            else androidx.core.content.FileProvider.getUriForFile(
                this, "${packageName}.updates", java.io.File(state.outputPath),
            )
        }.getOrNull() ?: run {
            tvTools.info("合併影片", "找不到合併後的影片檔案。", root)
            return
        }
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newUri(contentResolver, "合併影片", uri)
        }
        runCatching { startActivity(Intent.createChooser(view, "選擇外部播放器")) }
            .onFailure { tvTools.info("無法開啟播放器", "影片已保存，請從檔案管理器開啟。", root) }
    }

    private fun showDownloadManager(anchor: View? = null) {
        downloadManager.pruneEmptyExportFolders()
        val list = column()
        val controls = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val bodyContent = column()
        val mergeStatusPanel = column()
        bodyContent.addView(controls)
        bodyContent.addView(mergeStatusPanel)
        bodyContent.addView(list)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(bodyContent, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        lateinit var dialog: AlertDialog
        fun renderMergeStatus() {
            mergeStatusPanel.removeAllViews()
            val state = TvSeasonMergeState.read(this)
            if (state.status !in setOf("QUEUED", "RUNNING", "FAILED", "INTERRUPTED", "COMPLETED")) return
            val panel = column().apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = TvVisual.panel(this@MainActivity)
            }
            val statusTitle = when (state.status) {
                "QUEUED" -> "背景合併排隊中"
                "RUNNING" -> "背景合併中 · ${state.progress}%"
                "FAILED" -> "背景合併失敗"
                "INTERRUPTED" -> "背景合併中斷"
                "COMPLETED" -> "合併完成 · ${TvSeasonMergePreset.fromId(state.presetId).title}"
                else -> state.status
            }
            panel.addView(text("$statusTitle · ${state.title}", 14f).apply { setTypeface(null, Typeface.BOLD) })
            if (state.status == "RUNNING" || state.status == "QUEUED") {
                val progress = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    this.progress = state.progress
                    isIndeterminate = state.status == "QUEUED"
                }
                panel.addView(progress, lp(-1, dp(8)))
            }
            if (state.error.isNotBlank()) panel.addView(text(state.error, 12f, muted).apply { setPadding(0, dp(5), 0, 0) })
            val actions = row()
            fun mergeAction(label: String, callback: () -> Unit) {
                val button = Button(this).apply {
                    text = label
                    isFocusable = true
                    isAllCaps = false
                    textSize = 12f
                    minHeight = dp(40)
                    focusStyle(this)
                    setOnClickListener { callback() }
                }
                actions.addView(button, lp(-2, -2).apply { rightMargin = dp(8) })
            }
            when (state.status) {
                "QUEUED", "RUNNING" -> mergeAction("取消合併") { TvSeasonMergeService.cancel(this@MainActivity) }
                "FAILED", "INTERRUPTED" -> {
                    mergeAction("重新合併") {
                        if (!TvSeasonMergeService.retry(this@MainActivity)) {
                            Toast.makeText(this@MainActivity, "目前無法重新啟動合併。", Toast.LENGTH_SHORT).show()
                        }
                    }
                    mergeAction("清除錯誤記錄") { TvSeasonMergeState.clear(this@MainActivity); renderMergeStatus() }
                }
                "COMPLETED" -> {
                    val output = java.io.File(state.outputPath)
                    val size = if (output.isFile) " · ${formatDownloadBytes(output.length())}" else ""
                    panel.addView(text("合併檔案$size", 12f, muted).apply { setPadding(0, dp(4), 0, dp(4)) })
                    mergeAction("開啟合併影片") { openSeasonMergeOutput() }
                    mergeAction("刪除合併檔") {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("刪除合併影片？")
                            .setMessage("會刪除 App 內合併檔及所選資料夾中的合併副本，不會刪除其他影片。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("刪除") { _, _ ->
                                val failure = TvSeasonMergeState.deleteOutput(this@MainActivity)
                                if (failure != null) {
                                    Toast.makeText(this@MainActivity, failure, Toast.LENGTH_LONG).show()
                                }
                                renderMergeStatus()
                            }
                            .show()
                    }
                }
            }
            panel.addView(actions)
            mergeStatusPanel.addView(panel, lp(-1, -2).apply { bottomMargin = dp(8) })
        }

        fun render(items: List<TvDownloadTask>) {
            renderMergeStatus();
            val restoreFocusTag = (currentFocus?.tag as? String)?.takeIf { it.startsWith("download-action:") }
            var firstAction: View? = null
            controls.removeAllViews()
            controls.addView(text("同时下载上限", 13f, muted), lp(-2, -2).apply { rightMargin = dp(10) })
            val limitButton = Button(this).apply {
                text = "${downloadManager.maxConcurrentDownloads()} 集"
                isFocusable = true
                isAllCaps = false
                textSize = 13f
                minHeight = dp(42)
                tag = "download-action:concurrency"
                focusStyle(this)
                setOnClickListener {
                    val next = if (downloadManager.maxConcurrentDownloads() >= 3) 1
                        else downloadManager.maxConcurrentDownloads() + 1
                    downloadManager.setMaxConcurrentDownloads(next)
                    render(downloadManager.snapshot())
                }
            }
            controls.addView(limitButton)
            if (firstAction == null) firstAction = limitButton
            list.removeAllViews()
            if (items.isEmpty()) {
                list.addView(text("下载队列为空。请先在剧集详情选择集数下载。", 15f, muted).apply {
                    setPadding(dp(18), dp(24), dp(18), dp(24))
                })
                return
            }
            items.groupBy(::downloadGroupKey).values.forEach { groupItems ->
                val ordered = groupItems.sortedBy { it.episodeNumber }
                val sample = ordered.first()
                val complete = ordered.count { it.status == TvDownloadStatus.COMPLETED }
                val downloading = ordered.count { it.status == TvDownloadStatus.DOWNLOADING }
                val waiting = ordered.count { it.status == TvDownloadStatus.PENDING }
                val header = row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(8), dp(10))
                    background = TvVisual.panel(this@MainActivity)
                }
                val providerLabel = when (sample.source) {
                    "openhongguo" -> "OpenHongguo"
                    "hongguo_web" -> "hongguo-web SDK"
                    else -> "红果"
                }
                header.addView(text(
                    "$providerLabel · ${sample.seriesTitle} · 共 ${ordered.size} 集 · 完成 $complete · 下载中 $downloading · 等待 $waiting",
                    14f,
                ).apply { setTypeface(null, Typeface.BOLD) }, lp(0, -2).apply { weight = 1f })
                val mergeableCount = ordered.count {
                    it.status == TvDownloadStatus.COMPLETED && it.mediaFormat != "hls" &&
                        (java.io.File(it.filePath).isFile || it.exportedUri.isNotBlank())
                }
                if (mergeableCount >= 2) {
                    val mergeButton = Button(this).apply {
                        text = "合并 $mergeableCount 集"
                        isFocusable = true
                        isAllCaps = false
                        textSize = 12f
                        minHeight = dp(40)
                        tag = "download-action:merge:${sample.source}:${sample.seriesKey.ifBlank { sample.seriesId }}"
                        focusStyle(this)
                        setOnClickListener { chooseSeasonMergePreset(ordered) }
                    }
                    if (firstAction == null) firstAction = mergeButton
                    header.addView(mergeButton, lp(-2, -2).apply { leftMargin = dp(8) })
                }
                if (ordered.none { it.status in setOf(TvDownloadStatus.PENDING, TvDownloadStatus.DOWNLOADING) }) {
                    val deleteGroupButton = Button(this).apply {
                        text = "刪除整組"
                        isFocusable = true
                        isAllCaps = false
                        textSize = 12f
                        minHeight = dp(40)
                        tag = "download-action:delete-group:${sample.source}:${sample.seriesKey.ifBlank { sample.seriesId }}"
                        focusStyle(this)
                        setOnClickListener {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("刪除整部劇的下載？")
                                .setMessage("會移除本組下載紀錄、App 內影片與已匯出的 MP4；不會影響其他劇集。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("刪除") { _, _ ->
                                    ordered.forEach { task ->
                                        downloadManager.remove(task.id, deleteFile = true) { failure ->
                                            if (failure != null) main.post {
                                                Toast.makeText(this@MainActivity, failure, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                }
                                .show()
                        }
                    }
                    if (firstAction == null) firstAction = deleteGroupButton
                    header.addView(deleteGroupButton, lp(-2, -2).apply { leftMargin = dp(8) })
                }
                list.addView(header, lp(-1, -2).apply { bottomMargin = dp(6) })
                ordered.forEach { task ->
                    val card = column().apply {
                        setPadding(dp(14), dp(12), dp(14), dp(12))
                        background = TvVisual.panel(this@MainActivity)
                    }
                    val status = when (task.status) {
                        TvDownloadStatus.PENDING -> "等待中"
                        TvDownloadStatus.DOWNLOADING -> "下载中"
                        TvDownloadStatus.PAUSED -> "已暂停"
                        TvDownloadStatus.INTERRUPTED -> "已中断，需要手动继续"
                        TvDownloadStatus.COMPLETED -> "已完成"
                        TvDownloadStatus.FAILED -> "失败"
                        TvDownloadStatus.CANCELLED -> "已取消"
                    }
                    card.addView(text("${task.seriesTitle} · 第 ${task.episodeNumber} 集", 15f).apply {
                        setTypeface(null, Typeface.BOLD)
                    })
                    val progressText = if (task.total > 0)
                        "$status · ${task.progress}% · ${formatDownloadBytes(task.bytes)} / ${formatDownloadBytes(task.total)}"
                    else status
                    card.addView(text(progressText, 12f, muted).apply { setPadding(0, dp(5), 0, dp(4)) })
                    if (task.error.isNotBlank()) card.addView(text(task.error, 12f, Color.rgb(208, 151, 84)))
                    val actions = row()
                    fun action(label: String, tag: String, callback: () -> Unit) {
                        val control = Button(this).apply {
                            text = label
                            isFocusable = true
                            isAllCaps = false
                            textSize = 12f
                            minHeight = dp(42)
                            setPadding(dp(10), 0, dp(10), 0)
                            this.tag = tag
                            focusStyle(this)
                            setOnClickListener { callback() }
                        }
                        if (firstAction == null) firstAction = control
                        actions.addView(control, lp(-2, -2).apply { rightMargin = dp(6) })
                    }
                    when (task.status) {
                        TvDownloadStatus.PENDING, TvDownloadStatus.DOWNLOADING -> {
                            action("暂停", "download-action:${task.id}:pause") { downloadManager.pause(task.id) }
                            action("取消", "download-action:${task.id}:cancel") { downloadManager.cancel(task.id) }
                        }
                        TvDownloadStatus.INTERRUPTED, TvDownloadStatus.PAUSED, TvDownloadStatus.FAILED -> {
                            action("继续／重试", "download-action:${task.id}:resume") { downloadManager.resume(task.id) }
                            action("取消", "download-action:${task.id}:cancel") { downloadManager.cancel(task.id) }
                        }
                        TvDownloadStatus.COMPLETED -> {
                            action("本机连续播放", "download-action:${task.id}:play") {
                                // Dismiss the download-management modal before replacing the Activity root
                                // with the in-app PlayerView. Otherwise playback is left behind the dialog.
                                if (::dialog.isInitialized && dialog.isShowing) dialog.dismiss()
                                playDownloadedTask(task)
                            }
                            action("删除文件", "download-action:${task.id}:delete") {
                                downloadManager.remove(task.id, deleteFile = true) { failure ->
                                    if (failure != null) main.post {
                                        Toast.makeText(this@MainActivity, failure, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }
                        TvDownloadStatus.CANCELLED -> action("移除记录", "download-action:${task.id}:remove") { downloadManager.remove(task.id) }
                    }
                    card.addView(actions)
                    list.addView(card, lp(-1, -2).apply { bottomMargin = dp(8) })
                }
            }
            if (restoreFocusTag != null) {
                scroll.post {
                    val restored = scroll.findViewWithTag<View>(restoreFocusTag)
                    if (restored != null) restored.requestFocus() else firstAction?.requestFocus()
                }
            } else if (firstAction != null) {
                firstAction?.requestFocus()
            }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("下载管理")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        val mergePreferences = getSharedPreferences(TvSeasonMergeState.PREFS, MODE_PRIVATE)
        val mergeStateObserver = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            main.post { if (::root.isInitialized && dialog.isShowing) renderMergeStatus() }
        }
        mergePreferences.registerOnSharedPreferenceChangeListener(mergeStateObserver)
        val stopObserving = downloadManager.observe { items ->
            main.post { if (::root.isInitialized && dialog.isShowing) render(items) }
        }
        dialog.setOnDismissListener {
            stopObserving()
            mergePreferences.unregisterOnSharedPreferenceChangeListener(mergeStateObserver)
        }
        dialog.show()
    }

    private fun formatDownloadBytes(value: Long): String {
        if (value < 1024) return "$value B"
        val mb = value / 1024.0 / 1024.0
        return if (mb < 1024) String.format(java.util.Locale.ROOT, "%.1f MB", mb)
        else String.format(java.util.Locale.ROOT, "%.2f GB", mb / 1024.0)
    }

    /**
     * Use exactly one selected provider: official App dynamic strategy, official website,
     * or the independent OpenHongguo community SDK. Never merge or silently switch providers.
     */
    private fun searchBySelectedOfficialSource(query: String, requestedPage: Int): CatalogPage {
        val source = dramaSearchSettings.source()
        Log.i("HongguoTV", "Drama search provider: ${source.id}")
        return searchWithSelectedSource(
            source,
            appDynamic = {
                repository.searchWithAppStrategy(query, requestedPage, ContentType.SHORT)
            },
            officialWebsite = {
                repository.searchAll(query, requestedPage, ContentType.SHORT)
            },
            openHongguo = {
                openHongguoAdapter.search(query, requestedPage)
            },
            hongguoWebHelper = {
                hongguoWebSdkHelper.search(query, requestedPage)
            },
        )
    }

    private fun saveSearchDraft() {
        (searchInput as? EditText)?.let { searchDraft = it.text.toString() }
    }

    private fun clearSearch() {
        query = ""
        searchDraft = ""
        page = 1
        catalog = emptyList()
        hasMore = false
        catalogFocus = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput?.windowToken, 0)
        showCatalog(load = false)
    }

    // 统一接收键盘、历史等来源的搜索词，保存历史并重置到第一页。
    private fun runSearch(value: String) {
        val clean = value.trim().take(80)
        if (clean.isEmpty()) {
            clearSearch()
            return
        }
        (searchInput as? EditText)?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
        library.rememberSearch(clean, ContentType.SHORT)
        searchEditState = tvSearchPanel?.capture()
        searchDraft = clean
        query = clean
        submittedSearch = clean
        tab = 7
        page = 1
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showSearchHistory(anchor: View) {
        val history = library.searches().distinctBy { it.query }
        if (history.isEmpty()) {
            tvTools.info("搜索历史", "搜索过的剧名会保存在这里，最多保留 20 条。", anchor)
            return
        }
        tvTools.choose(
            "搜索历史",
            history.map { it.query },
            anchor,
            { index -> runSearch(history[index].query) },
            "清空历史",
        ) {
            tvTools.confirm("清空搜索历史", "清除本机保存的搜索词？", anchor) { library.clearSearches() }
        }
    }

    private fun manageHistory(series: Series, anchor: View?) {
        tvTools.choose(
            series.title,
            listOf("继续观看", if (library.watched(series)) "恢复未看状态" else "标记整剧已看", "删除这条记录"),
            anchor,
            { index ->
                when (index) {
                    0 -> openDetail(series, true)
                    1 -> {
                        library.setWatched(series, !library.watched(series))
                        catalogFocus = series.libraryKey
                        showCatalog()
                    }
                    2 ->
                        tvTools.confirm("删除本机观看记录", "删除《${series.title}》的本机观看进度？收藏会保留。", anchor) {
                            library.removeHistory(series)
                            showCatalog()
                        }
                }
            },
        )
    }

    // 作品详情入口：衔接来源页面、详情数据与后续观看操作。
    private fun openDetail(
        series: Series,
        resume: Boolean = false,
        autoplay: Boolean = true,
        cloudProgress: CloudProgress? = null,
        fromRelated: Boolean = false,
        fromHome: Boolean = false,
        fromPhone: Boolean = false,
    ) {
        val trial = if (fromHome && resume) homeFeed?.currentPlayback(series.id) else null
        val trialEpisodeId = trial?.episodeId
        val trialSource = trial?.video?.preparedSource()
        val trialCapturedAt = android.os.SystemClock.elapsedRealtime()
        val trialMaxQuality = trialSource?.let { library.maxQuality }
        if (!fromRelated) detailTrail.clear()
        relatedSection = null
        val accountScope = cloudAccount.historyScope
        detailCloudScope = accountScope
        detailCloudProgress =
            if (series.source == "hongguo") cloudProgress ?: if (!resume || fromHome) cloudAccount.progress(series.id) else null else null
        pendingDetail = series
        detailAutoplay = autoplay
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        homePlayback = fromHome
        phonePlayback = fromPhone
        directPlayback = resume && !fromHome
        detail = null
        synopsisExpanded = false
        val body = base(series.title)
        message(body, "正在加载剧集…")
        work(
            {
                when (series.source) {
                    "openhongguo" -> {
                        val rows = openHongguoAdapter.listPlayableEpisodes(series.id)
                        Detail(series, rows.map { it.second }, episodeSource = "openhongguo")
                    }
                    "hongguo_web" -> hongguoWebSdkHelper.detail(series)
                    "hongguo" -> {
                        val expectedCount = OpenHongguoDirectoryPolicy.expectedCountFromBadge(series.badge)
                        if (expectedCount == null) {
                            // 列表卡片偶尔缺少集数徽标；先让官网页面给出可验证总数，
                            // 不以 OpenHongguo 未校验的目录替代红果官方分集。
                            repository.detail(series.id)
                        } else {
                            var communityFailure: Exception? = null
                            val communityDirectory = try {
                                openHongguoAdapter.listCompleteEpisodeDirectoryBySeriesId(series.id, expectedCount)
                            } catch (failure: Exception) {
                                if (failure is InterruptedException || Thread.currentThread().isInterrupted) throw failure
                                communityFailure = failure
                                null
                            }
                            if (communityDirectory != null) {
                                Detail(series, communityDirectory.map { it.second }, episodeSource = "openhongguo")
                            } else {
                                val officialEpisodes = try {
                                    repository.completeEpisodeDirectory(series.id, expectedCount)
                                } catch (officialFailure: Exception) {
                                    communityFailure?.let(officialFailure::addSuppressed)
                                    throw officialFailure
                                }
                                Detail(series, officialEpisodes, episodeSource = "hongguo")
                            }
                        }
                    }
                    "hongguo_web" -> hongguoWebSdkHelper.detail(series)
                    else -> repository.detail(series.id)
                }
            },
            { result ->
                detail = result
                library.observeFavorite(
                    series,
                    result.episodes.size,
                    System.currentTimeMillis(),
                    acknowledge = true,
                )
                if (
                    cloudProgress != null &&
                        (accountScope != cloudAccount.historyScope || !cloudAccount.signedIn)
                ) {
                    showCatalog()
                    return@work
                }
                val progress = detailProgress(result, preferCloud = cloudProgress != null && result.episodeSource == result.series.source)
                val target =
                    ResumePlayback.target(
                        result.episodes,
                        progress?.episodeId,
                        progress?.position ?: 0,
                        progress?.completed == true,
                    )
                episodeIndex = target.index
                group = episodeIndex / 20
                if (!resume) {
                    showDetail(false)
                    return@work
                }
                val episodeId = result.episodes.getOrNull(target.index)
                if (trial != null && trialSource != null && episodeId != null && episodeId == trialEpisodeId &&
                    trialMaxQuality == library.maxQuality &&
                    android.os.SystemClock.elapsedRealtime() - trialCapturedAt in 0..15_000
                ) {
                    cancelPrefetch()
                    val key = "$episodeId:$trialMaxQuality"
                    val opened = OpenedStream(trialSource.open(repository.http), trial.rendition, trial.tiers, trial.track)
                    preparedNext.complete(preparedNext.begin(key), key, opened)
                }
                playEpisode(target.index, target.position, autoplay = detailAutoplay)
            },
            { problem ->
                error(body, problem) {
                    if (cloudProgress != null && accountScope != cloudAccount.historyScope)
                        showCatalog()
                    else openDetail(series, resume, detailAutoplay, cloudProgress, fromRelated, fromHome, fromPhone)
                }
            },
        )
    }

    private fun detailProgress(data: Detail, preferCloud: Boolean = false): WatchProgress? =
        ResumePlayback.progress(
            data,
            library.progress(data.series),
            detailCloudProgress?.takeIf {
                data.episodeSource == data.series.source &&
                    cloudAccount.signedIn && detailCloudScope == cloudAccount.historyScope
            },
            preferCloud && data.episodeSource == data.series.source,
        )

    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        val data = detail ?: return showCatalog()
        val body = base("剧集详情")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val content = column()
        scroll.addView(content)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        val hero = row()
        hero.gravity = Gravity.TOP
        hero.setPadding(0, dp(12), 0, dp(12))
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = TvStyle.shape(this@MainActivity, TvStyle.surface, radius = 7)
            clipToOutline = true
        }
        hero.addView(
            image,
            lp(dp(123), (dp(123) / TvStyle.POSTER_ASPECT).roundToInt()).apply {
                rightMargin = dp(24)
            },
        )
        loadCover(image, data.series.cover)
        val info = column()
        hero.addView(info, lp(0, -2).apply { weight = 1f })
        info.addView(
            text(data.series.title, 26f).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        info.addView(
            text("${data.episodes.size} 集  ·  ${data.series.tags}", 13f, TvStyle.muted).apply {
                maxLines = 1
                setPadding(0, dp(8), 0, dp(8))
            }
        )
        val description = data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis =
            text(description, 14f, muted).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                maxLines = if (synopsisExpanded) 20 else 2
                ellipsize = TextUtils.TruncateAt.END
            }
        info.addView(synopsis)
        var production: Producer? = null
        var retryProducer: () -> Unit = {}
        lateinit var producerButton: TextView
        producerButton = addButton(info, "制作方 · 正在读取…") {
            val producer = production
            if (producer == null) retryProducer()
            else {
                producerDialog?.close()
                producerDialog = ProducerWorksDialog(this, repository, producer, data.series, producerButton, ::loadCover) { target ->
                    if (target.id != data.series.id) {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(DetailVisit(data, episodeIndex, group, detailCloudProgress, detailCloudScope))
                        openDetail(target, fromRelated = true)
                    }
                }
            }
        }
        producerButton.textSize = 13f
        producerButton.isEnabled = false
        val actions = row()
        actions.setPadding(0, dp(12), 0, 0)
        info.addView(actions)
        val progress = detailProgress(data)
        val resumeIndex =
            progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 } } ?: 0
        val watched = library.watched(data.series)
        val continueTarget =
            ResumePlayback.target(
                data.episodes,
                progress?.episodeId,
                progress?.position ?: 0,
                progress?.completed == true,
            )
        val play =
            addButton(
                actions,
                if (watched) "重新观看"
                else if (progress != null) "继续第 ${continueTarget.index+1} 集" else "开始观看",
            ) {
                // 点击时重新读取进度，避免账号切换后仍使用界面创建时捕获的旧账号记录。
                val current = detailProgress(data)
                val target =
                    ResumePlayback.target(
                        data.episodes,
                        current?.episodeId,
                        current?.position ?: 0,
                        current?.completed == true,
                    )
                playEpisode(if (watched) 0 else target.index, if (watched) 0 else target.position)
            }
        lateinit var detailComments: TextView
        detailComments =
            addButton(actions, "评论 · 第 ${episodeIndex+1} 集") { social.showComments(detailComments) }
        val secondary = row().apply { setPadding(0, dp(8), 0, 0) }
        info.addView(secondary)
        val downloadButton = addButton(secondary, "下载选集") { showDownloadRangeDialog(data, play) }
        accountFavoriteButton =
            addButton(secondary, detailFavoriteLabel(data.series)) {
                if (data.series.source == "hongguo" && cloudAccount.signedIn) {
                    accountFavoriteAction(data.series, accountFavoriteButton)
                } else {
                    favoriteMonitor.stop()
                    val saved = library.toggle(data.series)
                    if (saved)
                        library.observeFavorite(
                            data.series,
                            data.episodes.size,
                            System.currentTimeMillis(),
                            acknowledge = true,
                        )
                    accountFavoriteButton?.text = detailFavoriteLabel(data.series)
                }
            }
        lateinit var synopsisButton: TextView
        synopsisButton =
            addButton(secondary, if (synopsisExpanded) "收起简介" else "完整简介") {
                val previousScroll = scroll.scrollY
                synopsisExpanded = !synopsisExpanded
                synopsis.maxLines = if (synopsisExpanded) 20 else 2
                synopsisButton.text = if (synopsisExpanded) "收起简介" else "完整简介"
                scroll.post { scroll.scrollTo(0, previousScroll) }
            }
        content.addView(hero)
        if (data.episodeSource != data.series.source) {
            content.addView(text(
                "分集目录备援来源：OpenHongguo · 已核对剧名、季别与总集数；观看记录仍保留在原红果剧集",
                12f, muted,
            ).apply { setPadding(0, dp(8), 0, dp(2)); maxLines = 2 })
        }
        content.addView(text("选集分组 · 共 ${data.episodes.size} 集", 12f, muted).apply {
            setPadding(0, dp(12), 0, dp(6))
        })
        group = group.coerceIn(0, data.episodes.lastIndex / 20)
        val selector = EpisodeSelectorView(
            this, data.episodes.size, episodeIndex, group, resumeIndex, progress?.completed == true,
            onGroup = { index ->
                group = index
                showDetail(true)
                root.findViewWithTag<View>("episode-group-$index")?.requestFocus()
            },
            onJump = { focused, anchor ->
                tvTools.episodePicker(data.episodes.size, focused, anchor, ::playSelectedEpisode)
            },
            onSelect = ::playSelectedEpisode,
        )
        content.addView(selector)
        val groupButtons = selector.groupButtons
        val jump = selector.jump
        val episodes = selector.episodes
        val primary = listOf(play, detailComments)
        play.setTextColor(accent)
        val secondaryActions = listOf(downloadButton, accountFavoriteButton!!, synopsisButton)
        secondaryActions.forEach {
            it.textSize = 13f
            it.setTextColor(muted)
        }
        DetailActionFocus.wire(
            producer = producerButton,
            primary = primary,
            secondary = secondaryActions,
            groups = groupButtons,
            jump = jump,
            episodes = episodes,
            selectedGroup = group,
        )
        lateinit var section: RelatedWorksView
        fun loadRelated(force: Boolean = false) {
            section.loading()
            work(
                {
                    val related = runCatching { repository.related(data.series.id, force) }
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                    related to runCatching { repository.producer(data.series.id) }
                },
                { (related, credit) ->
                    related.fold({ section.show(RelatedWorks.ordered(data.series, it)) }, { section.failed() })
                    credit.fold({ producer ->
                        production = producer
                        producerButton.text = producer?.let { "制作方：${it.name} · 查看作品 ›" } ?: "制作方：暂无资料"
                        producerButton.isEnabled = producer != null
                    }, {
                        producerButton.text = "制作方资料读取失败 · 重试"
                        producerButton.isEnabled = true
                    })
                },
                { section.failed(); producerButton.text = "制作方资料读取失败 · 重试"; producerButton.isEnabled = true },
            )
        }
        section =
            RelatedWorksView(
                this,
                episodes,
                ::loadCover,
                cloudAccount::reservationLabel,
                { related, anchor ->
                    if (related.upcoming) {
                        if (!cloudAccount.signedIn) cloudAccount.show()
                        else {
                            val scope = cloudAccount.historyScope
                            cloudAccount.reserve(related) { message ->
                                if (screen == "detail" && detail?.series?.id == data.series.id &&
                                    scope == cloudAccount.historyScope)
                                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(
                            DetailVisit(
                                data,
                                episodeIndex,
                                group,
                                detailCloudProgress,
                                detailCloudScope,
                            )
                        )
                        openDetail(related.series, fromRelated = true)
                    }
                },
                { loadRelated(true) },
            )
        retryProducer = { loadRelated(true) }
        relatedSection = section
        content.addView(section)
        if (cloudAccount.signedIn && cloudAccount.reservationState(false).message == "尚未读取预约记录")
            cloudAccount.refreshReservations()
        loadRelated()
        if (
            cloudAccount.signedIn &&
                !cloudAccount.favoriteState().loaded &&
                !cloudAccount.favoriteState().loading
        )
            cloudAccount.refreshFavorites()
        if (focusEpisode)
            episodes
                .getOrNull((episodeIndex - group * 20).coerceIn(0, episodes.lastIndex))
                ?.requestFocus()
        else play.requestFocus()
    }

    // 正式播放入口：准备指定剧集的播放资源与播放器状态。
    private fun playEpisode(
        index: Int,
        position: Long = 0,
        autoplay: Boolean = true,
        recovering: Boolean = false,
        autoDowngrade: Boolean = false,
        automaticNext: Boolean = false,
        recreateView: Boolean = false,
    ) {
        val keepOverlayHidden = screen == "player" && !panel && hud.visibility != View.VISIBLE
        val restoreControls = automaticNext && panel && !playError
        val restoreControlTag = if (restoreControls) controls.findFocus()?.tag else null
        if (automaticNext) {
            if (pendingEpisodeTarget != null) return
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        } else {
            automaticEpisodeFrom = -1
            automaticEpisodeAt = -1L
        }
        cancelEpisodeSwitch()
        cancelNextSeason()
        seasonSuppressed = false
        updater.interrupt()
        social.reset()
        val data = detail ?: return
        var playbackStarted = android.os.SystemClock.elapsedRealtime()
        val keepRecoveryStatus = recovering || (screen == "player" && playError && index == episodeIndex)
        val reuse =
            screen == "player" && player != null && playerView != null && (!playError || recovering) && !recreateView
                && ((playerView?.videoSurfaceView is TextureView) == VideoRotation.usesTexture(library.videoRotation))
        library.setWatched(data.series, false)
        val selectedIndex = index.coerceIn(0, data.episodes.lastIndex)
        if (
            position == 0L &&
                autoplay &&
                !recovering &&
                !playError &&
                queuedEpisode == selectedIndex &&
                queuedNext != null &&
                player?.hasNextMediaItem() == true
        ) {
            requestedAutoplay = true
            pausedForLifecycle = false
            player?.seekToNextMediaItem()
            player?.play()
            return
        }
        val requestedId = data.episodes[selectedIndex]
        if (screen != "player" || softwareQualityLimitedEpisode != requestedId) softwareQualityLimitedEpisode = null
        val requestedQuality = library.maxQuality
        val maxQuality = if (!playbackQualitySettings.isLocked && softwareQualityLimitedEpisode != null)
            minOf(requestedQuality, SoftwareVideoFallback.QUALITY_LIMIT)
        else requestedQuality
        val prepareKey = "$requestedId:$maxQuality"
        // Retain a nearly completed prefetch while keeping most of the foreground deadline available.
        val pending =
            if (position == 0L && !recovering) claimPendingPreparation(prepareKey) else null
        val prefetched =
            if (!recovering && pending == null) preparedNext.take(prepareKey)
            else null
        val claimedHttp =
            if (prefetched != null) prefetchHttp.also { prefetchHttp = null } else null
        android.util.Log.i(
            "HongguoTV",
            "Episode transition target=${selectedIndex+1} cached=${prefetched!=null} warmupAttempts=$prefetchAttempts warmupRunning=${prefetchJob?.isDone==false}",
        )
        saveProgress()
        library.flush()
        invalidatePage()
        relayStopAsync() // 换集即结束上一会话；伴机兜底会另起新会话
        favoriteMonitor.stop()
        releaseCatalogViews()
        if (reuse) {
            cancelRecovery()
            cancelPrefetchState(keepPrepared = pending != null)
            tvTools.close()
            episodePanel?.dismiss()
            episodePanel = null
            playerListener?.let { player?.removeListener(it) }
            playerListener = null
            player?.stop()
            player?.clearMediaItems()
            video?.close()
            video = null
            closeTransport(playbackHttp)
            playbackHttp = null
            hideSeekHint()
            main.removeCallbacks(hideHud)
            main.removeCallbacks(seekRunnable)
            pendingSeek = null
        } else releasePlayer(keepPrepared = pending != null)
        artwork.cancelPage(clearMemory = true)
        playbackHttp = claimedHttp
        video = prefetched?.video
        var firstReady = true
        var firstFrame = true
        if (!recovering) {
            recovery.reset()
            allowSlowRecovery = false
            waitForEmptyPlaybackModels = false
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
            autoRecoveredPlay = false
        }
        autoRecovery = false
        readySince = 0
        startPosition = position.coerceAtLeast(0)
        requestedAutoplay = autoplay
        if (autoplay) sleepStopped = false
        screen = "player"
        episodeIndex = selectedIndex
        group = episodeIndex / 20
        panel = false
        playError = false
        waitingForFirstFrame = true
        hideAutoplayOverlay = (automaticNext || keepOverlayHidden) && !keepRecoveryStatus
        recoveryDisplayActive = keepRecoveryStatus
        relayAttempted = false
        relaySlowHintShown = false
        stopRelaySpeedWatch()
        playbackReady = false
        episodeDuration = 0
        quality = ""
        attemptedQuality = 0
        currentTrack = null
        currentRendition = null
        currentTiers = emptyList()
        if (!autoDowngrade) autoDowngrades = 0
        pausedForLifecycle = !autoplay
        player?.playWhenReady = requestedAutoplay
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!reuse) {
            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            val view =
                (if (VideoRotation.usesTexture(library.videoRotation))
                    layoutInflater.inflate(R.layout.video_player, root, false) as PlayerView else PlayerView(this)).apply {
                    useController = false
                    resizeMode = frameResizeMode()
                    isFocusable = false
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.BLACK)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                }
            playerView = view
            root.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoRotation() }
            view.post { if (playerView === view) applyVideoRotation() }
            persistentBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            root.addView(persistentBar, FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM))
            seekHint = text("", 18f, Color.WHITE).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rounded(Color.argb(150, 11, 15, 21))
                visibility = View.GONE
            }
            root.addView(seekHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            social.attach(root)
            playbackClock = TextClock(this).apply {
                format12Hour = "HH:mm"
                format24Hour = "HH:mm"
                textSize = 18f
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = rounded(Color.argb(150, 11, 15, 21))
                isFocusable = false
            }.also { clock ->
                root.addView(clock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    topMargin = (resources.displayMetrics.heightPixels * .05f).toInt()
                    rightMargin = dp(widthDp() * .05f)
                })
            }
            hud =
                column().apply {
                    setPadding(
                        dp(widthDp() * .05f),
                        dp(20),
                        dp(widthDp() * .05f),
                        (resources.displayMetrics.heightPixels * .05f).toInt(),
                    )
                    background =
                        GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.TRANSPARENT, Color.argb(240, 11, 15, 21)),
                        )
                }
            playbackTitle =
                text("", 23f, Color.WHITE).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(null, Typeface.BOLD)
                }
            hud.addView(playbackTitle)
            playbackText = text("", 15f, Color.LTGRAY).apply { setPadding(0, dp(10), 0, dp(9)) }
            hud.addView(playbackText)
            progressBar =
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progressTintList = android.content.res.ColorStateList.valueOf(accent)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
                }
            hud.addView(progressBar, lp(-1, dp(4)))
            hud.addView(
                text("观看时 ↑ 上一集  ↓ 下一集  ← → 快退/快进\n确认 暂停/继续并打开菜单 · 菜单键 打开菜单", 13f, Color.LTGRAY).apply {
                    setPadding(0, dp(12), 0, 0)
                }
            )
            controls =
                column().apply {
                    setPadding(0, dp(12), 0, 0)
                    visibility = View.GONE
                }
            hud.addView(controls)
            root.addView(
                ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    addView(hud)
                },
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM),
            )
        }
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        playbackText.text = preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, false)
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        main.removeCallbacks(hideHud)
        hud.visibility = if (hideAutoplayOverlay) View.GONE else View.VISIBLE
        updateClock()
        controls.removeAllViews()
        controls.visibility = if (recoveryDisplayActive) View.VISIBLE else View.GONE
        if (recoveryDisplayActive) {
            addButton(controls, "取消恢复") { stopPreparingPlayback() }
            addButton(controls, "返回选集") { returnToDetail(true) }
        }
        transportPlay = null
        sleepButton = null
        if (restoreControls) {
            showPanel()
            if (restoreControlTag != null) controls.findViewWithTag<View>(restoreControlTag)?.requestFocus()
        }
        syncMediaSession()
        val ticket = generation
        var usedPending = false
        work(
            {
                val remaining = if (slowRecoveryAllowed) 20_000L else
                    playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("播放准备超时")
                RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining)) {
                    val prepared =
                        prefetched
                            ?: pending?.let {
                                awaitPreparedEpisode(it, remaining).also { ready -> usedPending = ready != null }
                            }
                    prepared
                        ?: openStream(
                            repository.http,
                            repository,
                            requestedId,
                            maxQuality,
                            CodecCapabilities::supports,
                            recentPlaybackSources,
                            strictQuality = playbackQualitySettings.isLocked,
                            metadataAhead = data.episodes.drop(selectedIndex + 1).take(2),
                            sourceOrder = playbackSourceSettings.order(),
                            enabledSources = when (data.episodeSource) {
                                "openhongguo" -> playbackSourceSettings.enabled().intersect(setOf("openhongguo", "sdk"))
                                "hongguo_web" -> playbackSourceSettings.enabled().intersect(setOf("sdk"))
                                else -> playbackSourceSettings.enabled()
                            },
                            openHongguoLadder = {
                                if (data.episodeSource == "openhongguo") openHongguoAdapter.resolvePlayback(requestedId)
                                else if (data.episodeSource == "hongguo") openHongguoAdapter.resolvePlaybackBySeriesId(data.series.id, selectedIndex + 1, data.episodes.size)
                                else throw java.io.IOException("此劇集來源不使用 OpenHongguo 播放")
                            },
                            sdkHelperLadder = { hongguoWebSdkHelper.resolvePlayback(requestedId, maxQuality) },
                        ) {
                            it == null || CodecCapabilities.supports(it)
                        }
                        ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
                }
            },
            { opened ->
                if (promotedPreparation === pending) promotedPreparation = null
                if (pending != null) {
                    if (usedPending) playbackHttp = pending.http else closeTransport(pending.http)
                }
                val remote = opened.video
                video = remote
                applyOpenedStream(opened, requestedQuality)
                val p =
                    ensurePlayer()
                p.setPlaybackSpeed(library.playbackSpeed)
                val listener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                if (!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                    playerFailure(
                                        PlaybackException(
                                            "资源没有可解码的视频轨道",
                                            null,
                                            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                                        )
                                    )
                                    return
                                }
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (firstReady) {
                                    firstReady = false
                                    readySince = android.os.SystemClock.elapsedRealtime()
                                    android.util.Log.i(
                                        "HongguoTV",
                                        "Playback ready episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}",
                                    )
                                }
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    foreground &&
                                        requestedAutoplay &&
                                        !pausedForLifecycle &&
                                        library.autoNext &&
                                        episodeIndex < data.episodes.lastIndex
                                )
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                else {
                                    val continueSeason = requestedAutoplay
                                    requestedAutoplay = false
                                    p.pause()
                                    playbackText.text = "本集已结束"
                                    showPanel()
                                    if (continueSeason && foreground && !pausedForLifecycle && !sleepStopped && library.autoNext &&
                                        episodeIndex == data.episodes.lastIndex) finishSeason(data)
                                }
                            }
                        }

                        override fun onRenderedFirstFrame() {
                            if (active() && firstFrame) {
                                firstFrame = false
                                playbackFirstFrame()
                                android.util.Log.i(
                                    "HongguoTV",
                                    "Playback first frame episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}",
                                )
                            }
                        }

                        override fun onIsPlayingChanged(playing: Boolean) {
                            if (active()) {
                                if (hud.visibility == View.VISIBLE) showHud()
                                syncMediaSession()
                            }
                        }

                        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                            if (active()) syncMediaSession()
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (
                                player === p &&
                                    generation == ticket &&
                                    newPosition.mediaItem?.mediaId ==
                                        queuedNext?.let {
                                            data.episodes.getOrNull(queuedEpisode)
                                        } &&
                                    reason in
                                        listOf(
                                            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                            Player.DISCONTINUITY_REASON_SEEK,
                                        )
                            ) {
                                if (
                                    advanceQueuedEpisode(
                                        oldPosition.positionMs,
                                        reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                    )
                                ) {
                                    playbackStarted = android.os.SystemClock.elapsedRealtime()
                                    firstReady = true
                                    firstFrame = true
                                }
                            }
                            if (active()) syncMediaSession()
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active()) playerFailure(error)
                        }
                    }
                playerListener = listener
                p.addListener(listener)
                val source = episodeSource(remote, requestedId)
                p.setMediaSource(source)
                p.seekTo(position.coerceAtLeast(0))
                p.prepare()
                p.playWhenReady =
                    foreground && requestedAutoplay && !pausedForLifecycle && episodePanel == null
            },
            { problem ->
                cancelPromotedPreparation()
                playerFailure(problem)
            },
        )
        // work() 会先取消上一项工作，因此在它建立新任务之后绑定本次接管资源。
        promotedPreparation = pending
    }

    private fun claimPendingPreparation(key: String): PendingEpisodePreparation? {
        if (prefetchedFor != key || preparedNext.isFresh(key)) return null
        val job = prefetchJob?.takeIf { !it.isDone } ?: return null
        val ticket = preparedNext.ticketFor(key) ?: return null
        val scope = prefetchScope ?: return null
        val http = prefetchHttp ?: return null
        prefetchJob = null
        prefetchScope = null
        prefetchHttp = null
        prefetchedFor = ""
        return PendingEpisodePreparation(key, ticket, job, scope, http)
    }

    private fun awaitPreparedEpisode(pending: PendingEpisodePreparation, remainingMillis: Long): OpenedStream? {
        try {
            pending.job.get(minOf(400L, remainingMillis), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            cancelPreparedWork(pending)
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("播放准备已取消")
        } catch (_: java.util.concurrent.ExecutionException) {
            // A failed background request leaves the foreground path available.
        } catch (_: java.util.concurrent.CancellationException) {
            // Check the foreground scope below before using the network again.
        }
        RequestScope.ensureActive()
        return preparedNext.take(pending.key, pending.ticket)
    }

    private fun cancelPreparedWork(pending: PendingEpisodePreparation) {
        preparedNext.take(pending.key, pending.ticket)?.close()
        pending.scope.cancel()
        pending.job.cancel(true)
    }

    private fun cancelPromotedPreparation() {
        val pending = promotedPreparation ?: return
        promotedPreparation = null
        cancelPreparedWork(pending)
        closeTransport(pending.http)
    }

    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if (http == null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute {
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private fun cancelPrefetch() {
        cancelPrefetchState(keepPrepared = false)
    }

    private fun cancelPrefetchState(keepPrepared: Boolean) {
        clearQueuedEpisode()
        prefetchScope?.cancel()
        prefetchScope = null
        if (!keepPrepared) preparedNext.clear()
        prefetchJob?.cancel(true)
        prefetchJob = null
        closeTransport(prefetchHttp)
        prefetchHttp = null
        prefetchedFor = ""
    }

    private fun maybePrefetch() {
        val p = player ?: return
        val data = detail ?: return
        // External/community/helper episode IDs are not official App IDs; skip App-only prefetch.
        if (data.episodeSource != "hongguo") return
        if (
            !foreground ||
                !p.isPlaying ||
                !library.autoNext ||
                playError ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                episodeIndex >= data.episodes.lastIndex
        )
            return
        val id = data.episodes[episodeIndex + 1]
        val metadataAhead = data.episodes.drop(episodeIndex + 2).take(2)
        val quality = library.maxQuality
        val key = "$id:$quality"
        if (preparedNext.isFresh(key) || prefetchJob?.isDone == false) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                )
        )
            return
        if (
            prefetchAttempts >= 3 ||
                (prefetchAttempts > 0 && now - prefetchAttemptAt < 15_000) ||
                repository.shouldDeferPlaybackPrefetch() ||
                connectivity.isActiveNetworkMetered ||
                !networkAvailable()
        )
            return
        cancelPrefetch()
        prefetchedFor = key
        prefetchAttemptAt = now
        prefetchAttempts++
        val ticket = preparedNext.begin(key)
        val http = newPrefetchTransport()
        prefetchHttp = http
        val scope = RequestScope()
        prefetchScope = scope
        prefetchJob =
            prefetchWorker.submit {
                try {
                    val prepared =
                        scope.run {
                            RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) {
                                openStream(
                                    http,
                                    repository,
                                    id,
                                    quality,
                                    CodecCapabilities::supports,
                                    recentPlaybackSources,
                                    initialBytes = 32 * 1024,
                                    metadataAhead = metadataAhead,
                                    speculative = true,
                                    strictQuality = playbackQualitySettings.isLocked,
                                    sourceOrder = playbackSourceSettings.order(),
                                    enabledSources = playbackSourceSettings.enabled(),
                                ) {
                                    it == null || CodecCapabilities.supports(it)
                                } ?: throw java.io.IOException("没有电视可播放的清晰度")
                            }
                        }
                    if (preparedNext.complete(ticket, key, prepared)) {
                        android.util.Log.i(
                            "HongguoTV",
                            "Next episode header ready; handing media buffering to playback queue",
                        )
                        main.post { queuePreparedEpisode(key) }
                    }
                } catch (problem: Exception) {
                    android.util.Log.i(
                        "HongguoTV",
                        "Next episode preparation unavailable: ${problem.javaClass.simpleName}",
                    )
                }
            }
    }

    private fun newPrefetchTransport(): okhttp3.OkHttpClient =
        repository.http
            .newBuilder()
            .dispatcher(okhttp3.Dispatcher())
            .connectionPool(okhttp3.ConnectionPool())
            .build()

    private fun episodeSource(remote: RemoteVideo, id: String) =
        playbackSourceFactory { VideoDataSource(remote) }
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri("hongguotv://episode/$id")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
            )

    private fun queuePreparedEpisode(key: String) {
        val p = player ?: return
        val data = detail ?: return
        val next = episodeIndex + 1
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                next !in data.episodes.indices ||
                key != "${data.episodes[next]}:${library.maxQuality}" ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val prepared = preparedNext.take(key) ?: return
        queuedNext = prepared
        queuedHttp = prefetchHttp
        prefetchHttp = null
        queuedEpisode = next
        p.addMediaSource(episodeSource(prepared.video, data.episodes[next]))
        android.util.Log.i("HongguoTV", "Next episode added to playback queue target=${next+1}")
    }

    private fun clearQueuedEpisode() {
        val p = player
        if (queuedNext != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount)
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        queuedNext?.close()
        queuedNext = null
        queuedEpisode = -1
        closeTransport(queuedHttp)
        queuedHttp = null
    }

    /** Queue transition only: no stop, clearMediaItems, setMediaSource or prepare. */
    private fun advanceQueuedEpisode(oldPosition: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedNext ?: return false
        if (
            queuedEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedEpisode)
        )
            return false
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                oldPosition.coerceAtLeast(0),
                maxOf(episodeDuration, oldPosition),
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        if (EpisodeSourcePolicy.canSyncHongguoCloudProgress(old.series, data.episodeSource)) cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        val previous = video
        val previousHttp = playbackHttp
        social.reset()
        video = next.video
        playbackHttp = queuedHttp
        if (completed) {
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        }
        episodeIndex = queuedEpisode
        softwareQualityLimitedEpisode = null
        group = episodeIndex / 20
        queuedNext = null
        queuedHttp = null
        queuedEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        previous?.close()
        closeTransport(previousHttp)
        hideSeekHint()
        applyOpenedStream(next, library.maxQuality)
        autoDowngrades = 0
        pendingSeek = null
        startPosition = 0
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = p.duration.coerceAtLeast(0)
        readySince = android.os.SystemClock.elapsedRealtime()
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        if (panel && completed) {
            if (pendingEpisodeTarget == null) showPanel()
        } else {
            controls.removeAllViews()
            controls.visibility = View.GONE
            panel = false
        }
        // Preserve a hidden overlay for both automatic and remote episode switches.
        hideAutoplayOverlay = completed || hud.visibility != View.VISIBLE
        if (hideAutoplayOverlay && !panel && !playerModalOpen()) hidePlaybackOverlay()
        if (!panel) transportPlay = null
        saveProgress()
        syncMediaSession()
        android.util.Log.i("HongguoTV", "Playback queue transition episode=${episodeIndex+1}")
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }

    private fun networkAvailable(): Boolean = NetworkCompat.available(connectivity)

    private fun currentPosition(): Long =
        pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition

    private fun cancelRecovery() {
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(recoveryCountdown)
        retryPending = false
        autoRecovery = false
    }

    private fun showRecoveryStatus(remainingMillis: Long) {
        playbackText.text =
            recoveryStatusText(
                failure = lastPlaybackFailure,
                autoplay = retryAutoplay,
                slow = recovery.slow,
                attempt = recovery.attempts + 1,
                total = if (slowRecoveryAllowed) recovery.total else recovery.fastAttempts,
                remainingMillis = remainingMillis,
                positionText = formatTime(retryPosition),
            )
    }

    private fun scheduleRecovery() {
        if (!foreground || !playError || !autoRecovery || retryPending) return
        if (!recovery.remaining || (!slowRecoveryAllowed &&
            (recovery.slow || android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil))) {
            autoRecovery = false
            playbackText.text = (if (recovery.remaining)
                "$lastPlaybackFailure\n快速恢复暂未成功，可立即重试、换集或选择继续等待。"
                else recoveryExhaustedText(lastPlaybackFailure))
            recoveryAction?.apply {
                text = if (recovery.remaining) "继续等待恢复" else "恢复次数已用尽"
                isEnabled = recovery.remaining
            }
            return
        }
        if (!networkAvailable()) {
            playbackText.text =
                "$lastPlaybackFailure\n网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"
            return
        }
        val plannedDelay = recovery.delayMillis ?: return
        val delay = if (slowRecoveryAllowed) plannedDelay else minOf(plannedDelay,
            (playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
        recoveryScheduledAt = android.os.SystemClock.uptimeMillis()
        recoveryDelayMillis = delay
        showRecoveryStatus(delay)
        retryPending = true
        main.postDelayed(retryRunnable, delay)
        main.postDelayed(recoveryCountdown, 1000)
    }

    /** 按需展示的脱敏诊断详情（issue #38）：机型/系统/版本/失败阶段/恢复计数，便于截图定位。 */
    private fun playbackDiagnostics(): String =
        try {
            "\n" +
                diagnosticLine(
                    model = Build.MODEL,
                    androidVersion = Build.VERSION.RELEASE,
                    appVersion = BuildConfig.VERSION_NAME,
                    failure = lastPlaybackFailure,
                    recoveryAttempts = recovery.attempts,
                    total = recovery.total,
                    detail = lastPlaybackDetail,
                )
        } catch (_: Exception) {
            ""
        }

    /**
     * Requests recovery only for a batch of persistently late video frames. Media3 reports
     * processing offsets when its renderer stops, so this does not measure lip sync directly.
     */
    private fun playbackDriftListener(p: ExoPlayer): AnalyticsListener {
        val guard = PlaybackSyncGuard()
        return object : AnalyticsListener {
            private var bufferingStartedAt: Long? = null

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                if (player !== p) return
                val now = android.os.SystemClock.elapsedRealtime()
                if (state == Player.STATE_BUFFERING && bufferingStartedAt == null) {
                    bufferingStartedAt = now
                    val runtime = Runtime.getRuntime()
                    // No media URLs or account data: retain enough evidence for long-session stalls.
                    android.util.Log.i("HGPlayback", "Buffering start episode=${episodeIndex + 1} positionMs=${p.currentPosition} bufferedMs=${p.totalBufferedDuration} queue=${p.mediaItemCount} heapMb=${(runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)}")
                } else if (state != Player.STATE_BUFFERING) {
                    bufferingStartedAt?.let { started ->
                        android.util.Log.i("HGPlayback", "Buffering end state=$state elapsedMs=${now - started} bufferedMs=${p.totalBufferedDuration}")
                    }
                    bufferingStartedAt = null
                }
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int,
            ) {
                val window = guard.offer(totalProcessingOffsetUs, frameCount, p.isPlaying) ?: return
                android.util.Log.i("HongguoTV", "Video frame offset ${window.averageUs/1000}ms")
                if (window.resync)
                    main.post {
                        if (
                            player === p &&
                                playbackReady &&
                                p.isPlaying &&
                                pendingSeek == null &&
                                !playError
                        ) {
                            android.util.Log.w(
                                "HongguoTV",
                                "Resync after audio/video drift ${window.averageUs/1000}ms at ${formatTime(p.currentPosition)}",
                            )
                            p.seekTo(p.currentPosition)
                        }
                    }
            }
        }
    }

    private fun playedQualityLabel(opened: OpenedStream, maxQuality: Int): String {
        val rendition = opened.rendition ?: return opened.video.info.quality
        val label = if (rendition.quality > 0) "${rendition.quality}P" else "自动"
        if (rendition.quality > maxQuality) return label + "（兼容资源）"
        val ideal = opened.tiers.filter { it.quality in 1..maxQuality }.maxOfOrNull { it.quality }
        return if (ideal != null && rendition.quality < ideal) label + "（自动降清）" else label
    }

    private fun applyOpenedStream(opened: OpenedStream, maxQuality: Int) {
        quality = playedQualityLabel(opened, maxQuality)
        attemptedQuality = opened.rendition?.quality ?: 0
        currentTrack = opened.track
        currentRendition = opened.rendition
        currentTiers = opened.tiers
    }

    private fun lowerSoftwareVideoQuality(p: ExoPlayer) {
        if (playbackQualitySettings.isLocked || player !== p || !p.isPlaying ||
            attemptedQuality <= SoftwareVideoFallback.QUALITY_LIMIT
        ) return
        val id = p.currentMediaItem?.mediaId ?: return
        val ticket = generation
        main.post {
            if (player !== p || generation != ticket || !p.isPlaying || !foreground ||
                !playbackReady || playError || waitingForFirstFrame || pendingSeek != null || pendingEpisodeTarget != null ||
                playerModalOpen() || detail?.episodes?.getOrNull(episodeIndex) != id ||
                p.currentMediaItem?.mediaId != id || softwareQualityLimitedEpisode == id
            ) return@post
            val hasLowerTier = currentTiers.any {
                it.quality in 1..SoftwareVideoFallback.QUALITY_LIMIT && CodecCapabilities.supports(it)
            }
            if (!hasLowerTier) return@post

            softwareQualityLimitedEpisode = id
            android.util.Log.i("HongguoTV", "Reducing software HEVC playback from ${attemptedQuality}P after sustained dropped frames")
            playEpisode(episodeIndex, currentPosition(), p.playWhenReady)
        }
    }

    /** 懒建播放器（正式路径与伴机路径共用）；已存在则原样返回。 */
    private fun ensurePlayer(): ExoPlayer =
        player
            ?: run {
                // Older TVs recover poorly from starvation. Read ahead while bandwidth is
                // available, with the same startup thresholds and allocator byte target.
                val load =
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            if (Build.VERSION.SDK_INT <= 22) 50_000 else 15_000,
                            if (Build.VERSION.SDK_INT <= 22) 60_000 else 30_000,
                            1000,
                            2000,
                        )
                        .setTargetBufferBytes(12 * 1024 * 1024)
                        .build()
                val diagnostics = PlaybackDiagnostics("player")
                val renderers = playbackRenderers(this, diagnostics) { library.videoDecoderMode }
                ExoPlayer.Builder(this, renderers).setLoadControl(load).build().also {
                    player = it
                    playerDiagnostics = diagnostics
                    // Buffer the start of the queued episode once current media loading settles.
                    it.preloadConfiguration = ExoPlayer.PreloadConfiguration(2_000_000L)
                    it.addListener(bufferingIndicator)
                    it.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            if (downloadManagerDelegate.isInitialized()) downloadManager.setPlaybackActive(isPlaying)
                        }
                    })
                    playerView?.player = it
                    it.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    it.setHandleAudioBecomingNoisy(true)
                    it.addAnalyticsListener(diagnostics)
                    it.addAnalyticsListener(playbackDriftListener(it))
                    if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) {
                        it.addAnalyticsListener(SoftwareVideoFallback(it, diagnostics, ::lowerSoftwareVideoQuality))
                    }
                }
            }

    /** 解析 bytevc2 档并让伴机起转码会话；失败抛 RelayException。 */
    private fun relayOpen(episodeId: String): RelayPlayback {
        val host = relayStore.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(relayHttp, host, relayStore.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        health.optJSONObject("session")?.takeIf { it.optString("state") == "RUNNING" }
            ?.let { throw RelayException("伴机正被其他播放占用") }
        val pick =
            repository.rawVideoModel(episodeId)
                .filter { it.codec in setOf("bytevc2", "bvc2") }
                .maxByOrNull { it.quality }
                ?: throw RelayException("本集没有 bytevc2 档位，伴机无用武之地")
        val keyB64 =
            pick.key?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        val (sessionId, hlsUrl) =
            client.createSession(
                pick.url,
                keyB64,
                if (pick.quality > 0) "${pick.quality}P" else "自动",
            ) ?: throw RelayException("伴机会话创建失败（可能正被占用）")
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P" else "自动")
                if ((pick.width ?: 0) > 0 && (pick.height ?: 0) > 0)
                    append(" · ${pick.width}×${pick.height}")
            }
        return RelayPlayback(sessionId, hlsUrl, label)
    }

    /** 把当前播放器切到伴机 HLS（复用既有进度/界面机制）；须在主线程调用。 */
    private fun startRelaySource(
        p: ExoPlayer,
        hlsUrl: String,
        id: String,
        position: Long,
        qualityLabel: String,
    ) {
        p.stop()
        p.clearMediaItems()
        playbackReady = false
        playError = false
        panel = false
        quality = "伴机转码 $qualityLabel"
        progressBar.visibility = View.VISIBLE
        playbackText.text = "正在由伴机转码…"
        controls.removeAllViews()
        controls.visibility = View.GONE
        val source =
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                androidx.media3.datasource.DefaultDataSource.Factory(this),
            )
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(hlsUrl)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build(),
                )
        p.setMediaSource(source)
        p.seekTo(position.coerceAtLeast(0))
        p.prepare()
        p.playWhenReady = foreground && requestedAutoplay && !pausedForLifecycle
    }

    /** 伴机兜底入口（playerFailure 面板前调用）：起会话成功则切 HLS，失败回落错误面板。 */
    private fun attemptRelayPlayback(position: Long, autoplay: Boolean) {
        val data = detail
        if (data == null) {
            playerFailure(RelayException("伴机不可用"))
            return
        }
        playbackText.text = "正在由伴机转码…"
        progressBar.visibility = View.VISIBLE
        val requestedId = data.episodes[episodeIndex]
        val ticket = generation
        work(
            { relayOpen(requestedId) },
            { result ->
                relaySessionId = result.sessionId
                // 正式路径监听器可能仍挂着（硬解失败路径），换上伴机专用监听避免双重处理。
                playerListener?.let { player?.removeListener(it) }
                playerListener = null
                val p = ensurePlayer()
                val relayListener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == requestedId

                        override fun onRenderedFirstFrame() {
                            if (active() && waitingForFirstFrame) playbackFirstFrame()
                        }

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext &&
                                        !sleepStopped &&
                                        episodeIndex + 1 < data.episodes.size
                                ) {
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                } else if (foreground && requestedAutoplay && !pausedForLifecycle &&
                                    !sleepStopped && library.autoNext && episodeIndex == data.episodes.lastIndex) {
                                    finishSeason(data)
                                }
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active()) playerFailure(error)
                        }
                    }
                playerListener = relayListener
                p.addListener(relayListener)
                startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
                startRelaySpeedWatch(ticket)
                android.util.Log.i(
                    "HongguoTV",
                    "Relay playback started episode=${episodeIndex + 1} position=$position quality=${result.qualityLabel}",
                )
            },
            { problem ->
                // 伴机失败：回落既有错误面板（relayAttempted 已置位，不会循环重试伴机）。
                playerFailure(problem)
            },
        )
    }

    /** 结束伴机会话（尽力而为，网络失败静默——伴机侧有空闲超时兜底）。 */
    private fun relayStopAsync() {
        val sessionId = relaySessionId ?: return
        relaySessionId = null
        val host = relayStore.host
        if (host.isBlank()) return
        Thread {
            runCatching { RelayClient(relayHttp, host, relayStore.token).stop(sessionId) }
        }.apply { isDaemon = true }.start()
    }

    /** 轻量性能监控：转码速度持续 <1x 实时提示一次（伴机 /health 的 speed 字段）。 */
    private fun startRelaySpeedWatch(ticket: Int) {
        stopRelaySpeedWatch()
        val poll =
            object : Runnable {
                override fun run() {
                    if (generation != ticket || relaySessionId == null) return
                    val host = relayStore.host
                    Thread {
                            val speed =
                                runCatching {
                                        RelayClient(relayHttp, host, relayStore.token)
                                            .health()
                                            ?.optJSONObject("session")
                                            ?.optDouble("speed")
                                            ?: Double.NaN
                                    }
                                    .getOrDefault(Double.NaN)
                            main.post {
                                if (generation != ticket || relaySessionId == null) return@post
                                if (!speed.isNaN() && speed < 1.0) {
                                    relaySlowCount++
                                    if (relaySlowCount >= 2 && !relaySlowHintShown) {
                                        relaySlowHintShown = true
                                        playbackText.text =
                                            "伴机性能不足（转码 ${"%.1f".format(speed)}x 实时），建议降低清晰度或稍后重试"
                                    }
                                } else relaySlowCount = 0
                                main.postDelayed(this, 10_000)
                            }
                        }.apply { isDaemon = true }.start()
                }
            }
        relaySpeedWatch = poll
        main.postDelayed(poll, 8_000)
    }

    private fun stopRelaySpeedWatch() {
        relaySpeedWatch?.let { main.removeCallbacks(it) }
        relaySpeedWatch = null
        relaySlowCount = 0
    }

    /** 伴机设置：开关 + 局域网地址 + 连接测试。 */
    private fun showRelaySettings(anchor: TextView, onBack: (() -> Unit)? = null) {
        if (relayDialog != null) return
        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), 0)
            }
        val toggle =
            Switch(this).apply {
                isChecked = relayStore.enabled
                text = "启用伴机代解码（仅 bytevc2 兜底）"
            }
        val hostInput =
            EditText(this).apply {
                hint = "伴机地址，如 192.168.1.100:46521"
                setText(relayStore.host)
                setSingleLine(true)
            }
        val tokenInput =
            EditText(this).apply {
                hint = "伴机令牌（伴机电脑启动日志可查）"
                setText(relayStore.token)
                setSingleLine(true)
            }
        container.addView(toggle)
        container.addView(hostInput)
        container.addView(tokenInput)
        val searchStatus =
            TextView(this).apply {
                setTextColor(muted)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val searchButton = Button(this).apply { text = "搜索伴机" }
        val qrButton = Button(this).apply { text = "扫码输入" }
        searchButton.setOnClickListener {
            it.isEnabled = false
            searchStatus.text = "正在搜索局域网伴机（约 5 秒）…"
            val started =
                RelayDiscovery.discover(this@MainActivity, 5_000) { hosts ->
                    searchButton.isEnabled = true
                    when {
                        hosts.isEmpty() ->
                            searchStatus.text = "未发现伴机：请确认其电脑已启动伴机，或改用扫码/手动输入"
                        hosts.size == 1 -> {
                            hostInput.setText(hosts.first())
                            searchStatus.text = "已找到伴机 ${hosts.first()}"
                        }
                        else -> {
                            searchStatus.text = "发现 ${hosts.size} 台伴机，请选择"
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("发现多台伴机")
                                .setItems(hosts.toTypedArray()) { _, picked ->
                                    hostInput.setText(hosts[picked])
                                    searchStatus.text = "已选用 ${hosts[picked]}"
                                }
                                .show()
                        }
                    }
                }
            if (!started) {
                searchButton.isEnabled = true
                searchStatus.text = "此设备不支持自动发现，请改用扫码或手动输入"
            }
        }
        qrButton.setOnClickListener {
            tvTools.phoneInput(
                anchor,
                inputTitle = "手机输入伴机地址",
                pageTitle = "在电视上输入",
                pagePrompt = "输入伴机的局域网地址与令牌（示例 192.168.1.100:46521）。",
                inputPlaceholder = "伴机地址",
                extraFieldLabel = "伴机令牌",
                extraFieldPlaceholder = "8 位，伴机电脑启动日志可查",
            ) { host, token ->
                // 手机上留空的字段保持电视上原值（地址已配置时只需补令牌，反之亦然）。
                val normalized = RelayClient.normalizeHost(host ?: hostInput.text.toString())
                val trimmedToken = token?.trim().takeUnless { it.isNullOrEmpty() } ?: tokenInput.text.toString()
                when {
                    normalized == null ->
                        Toast.makeText(this@MainActivity, "无法确定伴机地址，请检查手机输入或地址栏", Toast.LENGTH_SHORT).show()
                    trimmedToken.isBlank() ->
                        Toast.makeText(this@MainActivity, "令牌不能为空（伴机电脑启动日志可查）", Toast.LENGTH_SHORT).show()
                    else -> {
                        hostInput.setText(normalized)
                        tokenInput.setText(trimmedToken)
                        searchStatus.text = "已填入 $normalized"
                    }
                }
            }
        }
        toolsRow.addView(searchButton, LinearLayout.LayoutParams(0, -2, 1f))
        toolsRow.addView(qrButton, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(toolsRow, LinearLayout.LayoutParams(-1, -2))
        container.addView(searchStatus)
        val dialog =
            AlertDialog.Builder(this)
                .setTitle("伴机代解码")
                .setView(container)
                .setPositiveButton("保存", null)
                .setNeutralButton("测试连接", null)
                .setNegativeButton("取消", null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (toggle.isChecked && (normalized == null || tokenInput.text.toString().isBlank())) {
                    val reason = if (normalized == null) "地址格式不对（示例 192.168.1.100:46521）" else "启用伴机需填写令牌（见伴机电脑启动日志）"
                    Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                relayStore.enabled = toggle.isChecked
                if (normalized != null) relayStore.host = normalized
                relayStore.token = tokenInput.text.toString().trim()
                relayDialog?.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (normalized == null) {
                    Toast.makeText(this, "地址格式不对（示例 192.168.1.100:46521）", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Toast.makeText(this, "正在连接 $normalized …", Toast.LENGTH_SHORT).show()
                val token = tokenInput.text.toString().trim()
                Thread {
                    val health = RelayClient(relayHttp, normalized, token).health()
                    val message =
                        when {
                            health == null -> "伴机不可达，请确认其电脑已启动伴机"
                            !health.optBoolean("ffmpegOk", false) -> "已连接，但伴机缺少 VVC 解码器（需 ffmpeg 7+）"
                            else -> "连接成功：果映伴机 ${health.optString("version")}"
                        }
                    runOnUiThread {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        dialog.setOnDismissListener {
            relayDialog = null
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        relayDialog = dialog
        if (onBack != null) dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    dialog.dismiss()
                    main.post { if (screen == "player" && anchor.isAttachedToWindow) onBack() }
                }
                true
            } else false
        }
        dialog.show()
    }

    private fun playerFailure(problem: Throwable) {
        // 已稳定出画面后的新故障开启新的快速恢复窗口，不能沿用几分钟前的启动截止时间。
        if (!waitingForFirstFrame && !playError) {
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
            allowSlowRecovery = false
            recovery.reset()
        }
        waitForEmptyPlaybackModels = hasEmptyPlaybackModels(problem)
        lastPlaybackFailure = playbackFailureSummary(problem)
        lastPlaybackDetail = diagnosticDetail(problem)
        retryPosition = currentPosition().coerceAtLeast(0)
        retryAutoplay = requestedAutoplay && !sleepStopped
        saveProgress()
        cancelRecovery()
        cancelPrefetch()
        // 确定性失败（本集无任何可解码档，bytevc2 锁定集）：重试与降档都只会得到同一结果，
        // 不再进入自动恢复预算，不给降档按钮；手动重试保留（供给可能随服务端转码翻转）。
        val noPlayableQuality =
            generateSequence(problem) { it.cause }.take(8).any { it is NoPlayableQualityException }
        // The device claimed support it doesn't have (MediaCodecList over-reporting): learn the
        // runtime verdict and retry one tier lower automatically instead of surfacing the panel.
        if (
            !playbackQualitySettings.isLocked &&
                !noPlayableQuality &&
                problem is PlaybackException &&
                problem.errorCode in
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException
                            .ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        ) {
            val track = currentTrack
            val rendition = currentRendition
            when {
                track != null ->
                    CodecCapabilities.learnFailure(track.fourcc, track.width, track.height)
                rendition != null ->
                    CodecCapabilities.learnFailure(
                        rendition.codec,
                        rendition.width,
                        rendition.height,
                    )
            }
            if (shouldAutoDowngrade(autoDowngrades, 2, currentTiers, attemptedQuality)) {
                autoDowngrades++
                android.util.Log.w(
                    "HongguoTV",
                    "Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)",
                )
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true)
                return
            }
        }
        // 伴机兜底：bytevc2 锁定集（阶梯耗尽）或硬解失败时，面板展示前先试一次局域网伴机
        // 转码；成功则把当前播放器切到伴机 HLS，失败原样落入下方错误面板，行为向后兼容。
        val relayEligible =
            noPlayableQuality ||
                (problem is PlaybackException && problem.errorCode in 3000..4999)
        if (!relayAttempted && relayStore.enabled && relayEligible) {
            relayAttempted = true
            attemptRelayPlayback(retryPosition, retryAutoplay)
            return
        }
        playError = true
        player?.pause()
        progressBar.visibility = View.GONE
        hud.visibility = View.VISIBLE
        controls.removeAllViews()
        controls.visibility = View.VISIBLE
        panel = true
        val decoding = problem is PlaybackException && problem.errorCode in 3000..4999
        val retryable =
            if (problem is PlaybackException)
                problem.errorCode in 2000..2999 ||
                    problem.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            else problem is java.io.IOException && !noPlayableQuality
        // 按钮直接指向阶梯里真实存在的更低档：没有就明说，不再让用户循环点一个必然重放
        // 同一流（如本集仅剩电视解不了的 1080P）的按钮。
        val lowerTier =
            if (noPlayableQuality) null else nextLowerQuality(attemptedQuality, currentTiers)
        playbackText.text =
            when {
                noPlayableQuality -> lastPlaybackFailure
                decoding && lowerTier != null -> "电视无法解码当前视频，可尝试更低清晰度。"
                decoding -> "电视无法解码当前视频，本集没有更低清晰度可用。"
                else -> "$lastPlaybackFailure · 可手动重试"
            }
        val actions = row()
        controls.addView(actions)
        val retryButton = addButton(actions, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        if (recovery.attempts == 0) retryButton.requestFocus()
        lowerTier?.let { lower ->
            addButton(actions, "尝试 ${lower}P") {
                library.maxQuality = lower
                playEpisode(episodeIndex, retryPosition, retryAutoplay)
            }
        }
        addButton(actions, "返回选集") { returnToDetail(true) }
        addButton(actions, "查看错误详情") { tvTools.info("播放诊断", playbackDiagnostics().trim(), currentFocus) }
        if (retryable && !sleepStopped) {
            recoveryAction = addButton(controls, "停止自动重试") {
                if (autoRecovery) {
                    cancelRecovery()
                    playbackText.text = "$lastPlaybackFailure\n自动恢复已停止，观看位置已保留。"
                    recoveryAction?.text = "继续等待恢复"
                } else {
                    allowSlowRecovery = true
                    autoRecovery = true
                    recoveryAction?.text = "停止自动重试"
                    scheduleRecovery()
                }
            }
            autoRecovery = true
            scheduleRecovery()
        }
        android.util.Log.w(
            "HongguoTV",
            "Playback failure: ${problem.javaClass.simpleName}; reason=$lastPlaybackFailure" +
                (if (problem is PlaybackException) " code=${problem.errorCodeName}" else ""),
        )
    }

    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        if (waitingForFirstFrame && !playError && !hideAutoplayOverlay) {
            hud.visibility = View.VISIBLE
            return
        }
        panel = false
        controls.visibility = View.GONE
        controls.clearFocus()
        hud.visibility = View.GONE
        updatePersistentProgress()
        updateClock()
    }

    // 只有真正输出首帧才清除恢复原因，READY 不代表屏幕已经出画面。
    private fun playbackFirstFrame() {
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        allowSlowRecovery = false
        waitForEmptyPlaybackModels = false
        if (!panel) {
            controls.removeAllViews()
            controls.visibility = View.GONE
        }
        if (autoRecoveredPlay) {
            autoRecoveredPlay = false
            Toast.makeText(this, "已恢复播放", Toast.LENGTH_SHORT).show()
        }
        if (hideAutoplayOverlay && !panel && !playerModalOpen()) {
            hideAutoplayOverlay = false
            hidePlaybackOverlay()
        } else showHud()
    }

    private fun stopPreparingPlayback() {
        invalidatePage()
        cancelRecovery()
        player?.stop()
        video?.close()
        video = null
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        playError = true
        progressBar.visibility = View.GONE
        playbackText.text = "$lastPlaybackFailure\n恢复已取消，观看位置已保留。"
        controls.removeAllViews()
        addButton(controls, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        addButton(controls, "返回选集") { returnToDetail(true) }
    }

    private fun updateClock() {
        playbackClock?.visibility = if (screen == "player" && library.clockMode != 0 &&
            (library.clockMode == 2 || hud.visibility == View.VISIBLE)) View.VISIBLE else View.GONE
    }

    private fun showHud() {
        if (screen != "player") return
        hideSeekHint()
        hideAutoplayOverlay = false
        hud.visibility = View.VISIBLE
        updateClock()
        updatePlaybackText()
        main.removeCallbacks(hideHud)
        if (player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen()) main.postDelayed(hideHud, 4500)
    }

    private fun updatePlaybackText() {
        updatePersistentProgress()
        transportPlay?.text = if (player?.playWhenReady == true) "暂停" else "播放"
        sleepButton?.text = "定时 ${sleepTimer.label()}"
        if (screen != "player" || playError) return
        if (waitingForFirstFrame && !sleepStopped) {
            playbackText.text = if (!requestedAutoplay && playbackReady)
                (if (recoveryDisplayActive) "$lastPlaybackFailure\n" else "") + "已准备好 · 保持暂停，按播放开始"
                else preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, video != null)
            return
        }
        if (sleepStopped) {
            playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
            return
        }
        if (!playbackReady) {
            playbackText.text =
                (if (!requestedAutoplay) "准备后保持暂停 · " else "") +
                    if (video == null) "正在获取播放地址…" else "正在缓冲…"
            return
        }
        val p = player ?: return
        val duration = p.duration.coerceAtLeast(0)
        val position = pendingSeek ?: p.currentPosition
        val state =
            when {
                p.playbackState == Player.STATE_BUFFERING -> "缓冲中"
                p.playbackState == Player.STATE_ENDED -> "本集已结束"
                !p.playWhenReady -> "已暂停"
                else -> "正在播放"
            }
        playbackText.text =
            "$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}" +
                (if (sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress =
            if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
    }

    private fun requestPlayback(play: Boolean) {
        requestedAutoplay = play
        pausedForLifecycle = !play
        if (play) sleepStopped = false
        if (!play) {
            player?.pause()
            retryAutoplay = false
            saveProgress()
        } else if (playError) {
            playEpisode(episodeIndex, retryPosition, true)
            return
        } else if (episodePanel == null) {
            if (player?.playbackState == Player.STATE_ENDED) player?.seekTo(0)
            player?.play()
        }
        if (!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud()
        updatePlaybackText()
        syncMediaSession()
        // Updating the label is sufficient; rebuilding here loses the focused control.
    }

    private fun togglePlayback() =
        requestPlayback(
            !(if (playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay)
        )

    private fun seekTo(position: Long) {
        val p = player ?: return
        if (!playbackReady || p.duration <= 0) return
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        p.seekTo(position.coerceIn(0, (p.duration - 500).coerceAtLeast(0)))
        updatePlaybackText()
        syncMediaSession()
        showHud()
    }

    private fun skipEpisode(direction: Int, pressedAt: Long = android.os.SystemClock.uptimeMillis()) {
        if (!foreground || screen != "player" || playerModalOpen() || episodePanel != null) return
        val data = detail ?: return
        // A queued key may predate the automatic transition already delivered on the main thread.
        val base = pendingEpisodeTarget ?: if (
            automaticEpisodeFrom >= 0 && pressedAt <= automaticEpisodeAt &&
            automaticEpisodeAt - pressedAt < 500
        ) automaticEpisodeFrom else episodeIndex
        val target = base + direction
        if (target !in data.episodes.indices) {
            Toast.makeText(this, if (direction < 0) "已经是第一集" else "已经是最后一集", Toast.LENGTH_SHORT).show()
            return
        }
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeTarget = target
        val ticket = generation
        if (hud.visibility == View.VISIBLE) playbackText.text = "即将播放第 ${target + 1} 集"
        val switch = Runnable {
            pendingEpisodeSwitch = null
            pendingEpisodeTarget = null
            if (foreground && screen == "player" && generation == ticket && detail === data) {
                if (target != episodeIndex) playEpisode(target)
                else {
                    if (panel) showPanel() else updatePlaybackText()
                }
            }
        }
        pendingEpisodeSwitch = switch
        // Coalesce taps before starting network/decoder work, not after starting each episode.
        main.postDelayed(switch, 160)
    }

    private fun syncMediaSession() {
        if (!foreground || screen != "player") {
            mediaSession.deactivate()
            return
        }
        val data = detail ?: return
        val p = player
        val state =
            when {
                playError -> android.media.session.PlaybackState.STATE_ERROR
                sleepStopped || !requestedAutoplay || (p != null && !p.playWhenReady) ->
                    android.media.session.PlaybackState.STATE_PAUSED
                p == null || !playbackReady || p.playbackState == Player.STATE_BUFFERING ->
                    android.media.session.PlaybackState.STATE_BUFFERING
                p.playbackState == Player.STATE_ENDED ->
                    android.media.session.PlaybackState.STATE_STOPPED
                p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
                else -> android.media.session.PlaybackState.STATE_PAUSED
            }
        mediaSession.update(
            data.series.title,
            episodeIndex,
            p?.duration?.coerceAtLeast(0) ?: 0,
            currentPosition(),
            library.playbackSpeed,
            state,
            episodeIndex > 0,
            episodeIndex < data.episodes.lastIndex,
        )
    }

    private fun stopForSleep() {
        cancelEpisodeSwitch()
        cancelNextSeason()
        sleepStopped = true
        requestedAutoplay = false
        retryAutoplay = false
        pausedForLifecycle = true
        cancelRecovery()
        cancelPrefetch()
        player?.pause()
        saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud()
        if (!playError && episodePanel == null) showPanel()
        syncMediaSession()
        Toast.makeText(this, "定时停止已生效", Toast.LENGTH_LONG).show()
    }

    private fun showSleepPicker(anchor: TextView) {
        val labels =
            listOf("关闭定时停止", "15 分钟后", "30 分钟后", "60 分钟后", "90 分钟后", "本集播完", "再播完 3 集", "再播完 5 集")
        tvTools.choose(
            "定时停止 · ${sleepTimer.label()}",
            labels,
            anchor,
            { choice ->
                when (choice) {
                    0 -> sleepTimer.cancel()
                    in 1..4 -> sleepTimer.afterMinutes(listOf(15, 30, 60, 90)[choice - 1])
                    else -> sleepTimer.afterEpisodes(listOf(1, 3, 5)[choice - 5])
                }
                if (sleepTimer.episodesLeft == 1) cancelPrefetch()
                if (anchor.tag != "playback-settings") anchor.text = "定时 ${sleepTimer.label()}"
                updatePlaybackText()
                showHud()
            },
            onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private fun applyVideoRotation() {
        val view=playerView ?: return
        if(root.width<=0 || root.height<=0) return
        val canvas=VideoRotation.canvas(root.width,root.height,library.videoRotation)
        val params=view.layoutParams as FrameLayout.LayoutParams
        if(params.width!=canvas.width || params.height!=canvas.height) {
            params.width=canvas.width; params.height=canvas.height; params.gravity=Gravity.CENTER; view.layoutParams=params
        }
        view.rotation=library.videoRotation.toFloat()
    }
    private fun showRotationPicker(anchor: TextView) {
        tvTools.choose("画面旋转 · 仅旋转视频",VideoRotation.options.map { "${it}°" },anchor,{ index ->
            val previous=library.videoRotation; val next=VideoRotation.options[index]
            if(previous==next) return@choose
            val rebuild=screen=="player" && playerView!=null && VideoRotation.requiresSurfaceRebuild(previous,next)
            val selectedEpisode=episodeIndex; val position=currentPosition()
            val autoplay=if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay
            val ticket=generation
            library.videoRotation=next
            if(rebuild) {
                // Let the picker finish dismissal before replacing its anchor and the video view.
                // Rebuild only for a SurfaceView/TextureView transition, never on a layout callback.
                main.post {
                    if(screen=="player" && generation==ticket)
                        playEpisode(selectedEpisode,position,autoplay,recreateView=true)
                }
            } else applyVideoRotation()
            if(anchor.tag!="playback-settings") anchor.text="画面旋转  ·  ${library.videoRotation}°"
        }, onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }
    private fun updatePersistentProgress() {
        val bar = persistentBar ?: return
        if (!library.isLoaded) return
        val visible = PlaybackProgressDisplay.visible(library.alwaysShowProgress, screen == "player", hud.visibility == View.VISIBLE, playError)
        bar.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) bar.progress = PlaybackProgressDisplay.value(currentPosition(), player?.duration ?: 0L)
    }

    private fun hideSeekHint() {
        seekHint?.apply {
            animate().cancel()
            visibility = View.GONE
        }
    }

    private fun frameResizeMode() =
        when (library.frameMode) {
            VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        }

    private fun showFramePicker(anchor: TextView, inPlayer: Boolean) {
        tvTools.choose(
            "全局画面模式",
            listOf("完整画面 · 保留比例与全部内容", "等比铺满 · 会裁掉部分画面与字幕", "拉伸铺满 · 画面比例会改变"),
            anchor,
            { index ->
                library.frameMode = VideoFrameMode.entries[index]
                playerView?.resizeMode = frameResizeMode()
                if (anchor.tag != "playback-settings")
                    anchor.text = (if (inPlayer) "画面 " else "画面模式  ·  ") + library.frameMode.label
            },
            selected = library.frameMode.ordinal,
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private fun seek(direction: Int, repeat: Int) {
        val p = player ?: return
        if (!playbackReady) return
        val duration = p.duration
        if (duration <= 0) return
        val step = if (repeat > 4) 30000 else 10000
        val target =
            ((pendingSeek ?: p.currentPosition) + direction * step).coerceIn(
                0,
                (duration - 500).coerceAtLeast(0),
            )
        main.removeCallbacks(seekRunnable)
        pendingSeek = target
        main.postDelayed(seekRunnable, 250)
        if (hud.visibility == View.VISIBLE) {
            updatePlaybackText()
            return
        }
        updatePersistentProgress()
        seekHint?.apply {
            animate().cancel()
            alpha = 1f
            text = formatTime(target)
            visibility = View.VISIBLE
            animate().alpha(0f).setStartDelay(900).setDuration(180)
                .withEndAction { visibility = View.GONE }.start()
        }
    }

    private fun showPanel() {
        seasonBanner?.visibility = View.GONE
        if (playError || recoveryDisplayActive) return
        if (episodePanel != null) { showHud(); return }
        cancelEpisodeSwitch()
        val focusedTag = controls.findFocus()?.tag
        panel = true
        showHud()
        controls.visibility = View.VISIBLE
        controls.removeAllViews()
        val primary = row()
        controls.addView(primary)
        fun item(row: LinearLayout, title: String, key: String, action: () -> Unit): TextView =
            PlaybackIconButton(this, key).apply {
                text = title
                tag = key
                setOnClickListener { action() }
                row.addView(this, LinearLayout.LayoutParams(dp(64), dp(52)).apply { rightMargin = dp(16) })
            }
        val play = item(primary, if (requestedAutoplay) "暂停" else "播放", "transport-play") {
            val play = !(player?.playWhenReady ?: requestedAutoplay)
            episodePanel?.dismiss()
            requestPlayback(play)
            hidePanel()
        }.also { transportPlay = it }
        lateinit var episodes: TextView
        episodes = item(primary, "选集", "episodes") { showEpisodePanel(episodes) }
        lateinit var speed: TextView
        speed = item(primary, "倍速 ${PlaybackSpeed.label(library.playbackSpeed)}", "speed") { showSpeedPicker(speed) }
        lateinit var danmaku: TextView
        danmaku = item(primary, "弹幕设置", "danmaku") { social.settings(danmaku) }
        lateinit var comments: TextView
        comments = item(primary, "本集评论", "comments") { social.showComments(comments) }
        lateinit var more: TextView
        more = item(primary, "更多设置", "playback-settings") { showPlaybackSettings(more) }
        val rows = mutableListOf(primary)
        if (nextSeasonWork != null) {
            val seasonal = row()
            controls.addView(seasonal)
            rows += seasonal
            addButton(seasonal, "取消本次跨季连播") {
                seasonSuppressed = true
                cancelNextSeason()
                showPanel()
            }
        }
        // Explicit paths keep focus inside the menu; episode shortcuts belong to fullscreen playback.
        val buttons = rows.map { row -> (0 until row.childCount).map { row.getChildAt(it) }.filter { it.isFocusable } }
        buttons.forEachIndexed { r, cells -> cells.forEachIndexed { c, view ->
            view.nextFocusLeftId = cells[maxOf(0, c - 1)].id
            view.nextFocusRightId = cells[minOf(cells.lastIndex, c + 1)].id
            view.nextFocusUpId = buttons[maxOf(0, r - 1)].let { it[minOf(c, it.lastIndex)].id }
            view.nextFocusDownId = buttons[minOf(buttons.lastIndex, r + 1)].let { it[minOf(c, it.lastIndex)].id }
        } }
        (buttons.flatten().firstOrNull { it.tag == focusedTag } ?: play).requestFocus()
        showHud()
    }

    private fun showPlaybackSettings(anchor: TextView) {
        tvTools.choose("更多设置", listOf(
            "清晰度 ${library.maxQuality}P", "解码方式 ${library.videoDecoderMode.label}",
            "画面 ${library.frameMode.label}",
            "定时 ${sleepTimer.label()}", "从头播放", "高级设置",
            "画面旋转 ${library.videoRotation}°",
            "常驻播放进度 ${if (library.alwaysShowProgress) "开启" else "关闭"}",
            "播放信息",
        ), anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) when (choice) {
                    0 -> showQualityPicker(anchor, true)
                    1 -> showVideoDecoderPicker(anchor, true)
                    2 -> showFramePicker(anchor, true)
                    3 -> showSleepPicker(anchor)
                    4 -> { seekTo(0); hidePanel() }
                    5 -> showAdvancedPlaybackSettings(anchor)
                    6 -> showRotationPicker(anchor)
                    7 -> { library.alwaysShowProgress = !library.alwaysShowProgress; updatePersistentProgress(); showPlaybackSettings(anchor) }
                    8 -> {
                        val format = if (playbackReady) player?.videoFormat else null
                        val decoder = if (playbackReady) playerDiagnostics?.videoDecoder else null
                        tvTools.info("播放信息", playbackVideoInfo(quality, format, decoder), anchor)
                    }
                }
            }
        })
    }

    private fun showAdvancedPlaybackSettings(anchor: TextView) {
        tvTools.choose("高级设置", listOf(
            "伴机代解码 ${if (relayStore.enabled) "开" else "关"}", "重置设备能力记录",
        ), anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) when (choice) {
                    0 -> showRelaySettings(anchor) { showAdvancedPlaybackSettings(anchor) }
                    1 -> {
                        val count = CodecCapabilities.learnedCount()
                        CodecCapabilities.resetLearned()
                        playbackText.text = if (count > 0) "已清除 $count 条设备能力记录" else "暂无设备能力记录"
                    }
                }
            }
        }, onBack = { showPlaybackSettings(anchor) })
    }

    private fun showVideoDecoderPicker(anchor: TextView, inPlayer: Boolean) {
        val modes = VideoDecoderMode.entries
        tvTools.choose("解码方式", modes.map { it.label }, anchor, { choice ->
            val mode = modes[choice]
            if (mode != library.videoDecoderMode) {
                library.videoDecoderMode = mode
                if (!inPlayer) {
                    anchor.text = "解码方式  ·  ${mode.label}"
                } else if (screen == "player" && anchor.isAttachedToWindow) {
                    softwareQualityLimitedEpisode = null
                    playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay, recreateView = true)
                }
            }
        }, selected = library.videoDecoderMode.ordinal,
            onBack = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun showSpeedPicker(anchor: TextView, inPlayer: Boolean = true) {
        val speeds = PlaybackSpeed.options
        tvTools.choose("全局默认倍速", speeds.map(PlaybackSpeed::label), anchor, { index ->
            library.playbackSpeed = speeds[index]
            if (inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "倍速 " else "默认倍速  ·  ") + PlaybackSpeed.label(library.playbackSpeed)
            if (inPlayer) { updatePlaybackText(); showHud() }
        }, selected = speeds.indexOf(library.playbackSpeed))
    }

    private fun showQualityPicker(anchor: TextView, inPlayer: Boolean) {
        val options = PlaybackQuality.options
        tvTools.choose("全局默认清晰度", options.map { "${it}P" }, anchor, { index ->
            val target = options[index]
            val changed = library.maxQuality != target || (inPlayer && softwareQualityLimitedEpisode != null)
            if (inPlayer) softwareQualityLimitedEpisode = null
            library.maxQuality = target
            playbackQualitySettings.isLocked = true
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "清晰度 " else "默认清晰度  ·  ") + "${target}P"
            if (inPlayer && changed)
                playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay)
        }, selected = options.indexOf(library.maxQuality),
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun playSelectedEpisode(index: Int) {
        val data = detail ?: return
        if (index !in data.episodes.indices) return
        val saved = detailProgress(data)
        playEpisode(index, if (saved?.episodeId == data.episodes[index] && !saved.completed) saved.position else 0)
    }

    private fun showEpisodePanel(anchor: View) {
        val data = detail ?: return
        if (episodePanel != null) { episodePanel?.dismiss(); return }
        val ticket = generation
        val overlayWasVisible = hud.visibility == View.VISIBLE
        requestedAutoplay = player?.playWhenReady ?: requestedAutoplay
        player?.pause()
        saveProgress()
        var resumeOnClose = true
        val next =
            EpisodePanel(
                this,
                data.episodes.size,
                episodeIndex,
                { current, view, located ->
                    tvTools.episodePicker(data.episodes.size, current, view, located)
                },
                { selected ->
                    if (selected == episodeIndex) episodePanel?.dismiss()
                    else {
                        resumeOnClose = false
                        episodePanel?.dismiss()
                        playSelectedEpisode(selected)
                    }
                },
                {
                    episodePanel = null
                    if (resumeOnClose && foreground && generation == ticket && screen == "player") {
                        if (requestedAutoplay && !sleepStopped && !pausedForLifecycle)
                            player?.play()
                        if (anchor.isAttachedToWindow) anchor.requestFocus()
                        if (overlayWasVisible) showHud() else hidePlaybackOverlay()
                    }
                },
                lastWatched =
                    library.progress(data.series)?.let {
                        data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 }
                    },
                lastCompleted = library.progress(data.series)?.completed == true,
            )
        episodePanel = next
        next.show(controls, anchor)
        showHud()
    }

    private fun hidePanel() {
        if (playError) return
        episodePanel?.dismiss()
        panel = false
        controls.visibility = View.GONE
        controls.clearFocus()
        showHud()
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis.coerceAtLeast(0) / 1000)
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    // 正式播放器与首页均写入同一本机片库，并复用账户上传节流。
    private fun saveProgress(completed: Boolean = false) {
        val p = player ?: return
        val data = detail ?: return
        if (!playbackReady || episodeIndex !in data.episodes.indices) return
        val progress =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                p.currentPosition.coerceAtLeast(0),
                p.duration.coerceAtLeast(0),
                completed || p.playbackState == Player.STATE_ENDED,
                System.currentTimeMillis(),
            )
        library.save(progress)
        if (EpisodeSourcePolicy.canSyncHongguoCloudProgress(progress.series, data.episodeSource)) cloudAccount.upload(
            CloudProgress(
                progress.series,
                progress.episodeId,
                progress.episodeIndex,
                progress.position,
                progress.duration,
                progress.updatedAt,
            ),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }

    private fun cancelNextSeason() {
        seasonGeneration++
        seasonPending = false
        seasonBanner?.let { (it.parent as? ViewGroup)?.removeView(it) }
        seasonBanner = null
        nextSeasonWork = null
    }

    private fun maybePrepareSeason() {
        val current = detail ?: return
        val p = player ?: return
        if (episodeIndex == current.episodes.lastIndex && p.duration > 0 &&
            p.currentPosition >= p.duration / 2 && p.isPlaying && !playError) offerNextSeason(current)
    }

    private fun updateSeasonBanner() {
        seasonBanner?.visibility = if (screen == "player" && !panel &&
            episodePanel == null && !tvTools.showing && !playError && !sleepStopped) View.VISIBLE else View.GONE
    }

    private fun offerNextSeason(current: Detail) {
        // Community episode IDs belong to openhongguo; never send them to Hongguo's related API.
        if (current.series.source != "hongguo") return
        if (!library.seasonAutoplay || !library.autoNext || seasonSuppressed || seasonPending || !foreground) return
        seasonPending = true
        val token = ++seasonGeneration
        work({ RelatedWorks.nextSeason(current.series, repository.related(current.series.id)) }, { next ->
            if (token != seasonGeneration || !foreground || detail?.series?.libraryKey != current.series.libraryKey) return@work
            nextSeasonWork = next
            if (next != null) {
                val banner = text("本季结束后播放《${next.series.title}》 · 取消请按菜单键，或确认打开菜单", 13f).apply {
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    background = TvStyle.shape(this@MainActivity, Color.argb(175, 12, 18, 28))
                }
                seasonBanner = banner
                root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    setMargins(dp(24), 0, dp(24), dp(20))
                })
                updateSeasonBanner()
            }
        }, { if (token == seasonGeneration) nextSeasonWork = null })
    }

    private fun finishSeason(current: Detail) {
        val next = nextSeasonWork ?: return
        if (current.series.source != "hongguo" || next.series.source != current.series.source ||
            !foreground || seasonSuppressed || !library.seasonAutoplay || !library.autoNext ||
            sleepStopped || pausedForLifecycle || detail?.series?.libraryKey != current.series.libraryKey) return
        val token = seasonGeneration
        playbackText.text = "正在加载下一季…"
        work({ repository.detail(next.series.id) }, { result ->
            if (token == seasonGeneration && foreground && !seasonSuppressed) {
                detailCloudProgress = null
                detail = result
                episodeIndex = 0
                group = 0
                playEpisode(0, 0, true)
            }
        }, { if (token == seasonGeneration) {
            cancelNextSeason()
            playbackText.text = "下一季暂时无法加载，请稍后手动选择"
            showPanel()
        } })
    }

    private fun releasePlayer(keepPrepared: Boolean = false) {
        if (player != null && downloadManagerDelegate.isInitialized()) downloadManager.setPlaybackActive(false)
        cancelNextSeason()
        social.reset()
        cancelRecovery()
        cancelPrefetchState(keepPrepared)
        relayStopAsync()
        cancelEpisodeSwitch()
        mediaSession.deactivate()
        tvTools.close()
        val wasForeground = foreground
        foreground = false
        val oldPanel = episodePanel
        episodePanel = null
        oldPanel?.dismiss()
        foreground = wasForeground
        hideSeekHint()
        main.removeCallbacks(hideHud)
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        video?.close()
        video = null
        player?.removeListener(bufferingIndicator)
        bufferingIndicator.clear()
        playerView?.player = null
        playerView = null
        seekHint = null
        persistentBar = null
        player?.release()
        player = null
        playerDiagnostics = null
        playbackReady = false
        transportPlay = null
        sleepButton = null
        closeTransport(playbackHttp)
        playbackHttp = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun returnToDetail(forceDetail: Boolean = false) {
        homePlayback = false
        sleepTimer.cancel()
        sleepStopped = false
        saveProgress()
        library.flush()
        invalidatePage()
        releasePlayer()
        if (directPlayback && !forceDetail && !phonePlayback) showCatalog()
        else {
            directPlayback = false
            phonePlayback = false
            showDetail(true)
        }
    }

    private fun goBack() {
        if (!library.isLoaded) {
            finish()
            return
        }
        if (screen == "catalog" && collection != null) {
            leaveCollection()
            showCatalog()
            return
        }
        // Navigation is the outermost level on every page, including the scan action.
        if (screen == "catalog" && catalogShell?.hasNavigationFocus == true) {
            tvTools.confirm("退出hongguoTV", "确定退出？", currentFocus) { finish() }
            return
        }
        if (screen == "catalog" && tab == 6) {
            if (settingsRows.any { it.hasFocus() }) { settingsSidebar.getOrNull(settingsGroup)?.requestFocus(); return }
            if (settingsSidebar.any { it.hasFocus() }) { nav[6].requestFocus(); return }
        }
        if (screen == "catalog" && tab == 8 && !nav[8].hasFocus()) {
            if (homeFeed?.back() == true) return
            nav[8].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 7 && tvSearchPanel != null && !nav[7].hasFocus()) {
            if (tvSearchPanel?.back() == true) return
            nav[7].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 1 && !nav[1].hasFocus()) {
            nav[1].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 2 && !nav[2].hasFocus()) {
            rankingScreen?.backToTop()
            nav[2].requestFocus()
            return
        }
        when (screen) {
            "player" ->
                if (episodePanel != null) episodePanel?.dismiss()
                else if (panel && !playError) hidePanel()
                else if (homePlayback || phonePlayback) returnToDetail(forceDetail = true)
                else if (waitingForFirstFrame) returnToDetail()
                else if (hud.visibility == View.VISIBLE && !playError) hidePlaybackOverlay()
                else returnToDetail()
            "detail" -> {
                val previous = detailTrail.pollLast()
                if (previous == null) showCatalog()
                else {
                    detail = previous.detail
                    detailCloudProgress = previous.cloudProgress
                    detailCloudScope = previous.cloudScope
                    episodeIndex = previous.episode
                    group = previous.group
                    showDetail(false)
                }
            }
            else ->
                if (tab == 7 && query.isNotBlank()) clearSearch()
                else if (collection != null) {
                    leaveCollection()
                    showCatalog()
                } else nav.getOrNull(tab)?.requestFocus()
        }
    }

    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed() = goBack()

    override fun onUserInteraction() {
        super.onUserInteraction()
        gradualPreloader?.yieldToUser()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (key in playerShortcutKeys) {
            if (event.action == KeyEvent.ACTION_UP) playerShortcutKeys.remove(key)
            // A fresh non-repeat down also handles remotes that lost an earlier up event.
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
            playerShortcutKeys.remove(key)
        }
        if (event.action == KeyEvent.ACTION_DOWN) gradualPreloader?.yieldToUser()
        if (screen == "catalog" && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) goBack()
            return true
        }
        if (screen == "player") {
            if (key == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    !playerModalOpen() && !playerControlsOpen()
                ) showPanel()
                return true
            }
            if (playerModalOpen()) {
                if (key == KeyEvent.KEYCODE_BACK) playerBackDownTime = null
                return super.dispatchKeyEvent(event)
            }
            if (panel && !playError && event.action == KeyEvent.ACTION_DOWN) showHud()
            if (key == KeyEvent.KEYCODE_BACK) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) playerBackDownTime = event.downTime
                    KeyEvent.ACTION_UP -> {
                        val paired = playerBackDownTime == event.downTime
                        playerBackDownTime = null
                        if (paired && !event.isCanceled) goBack()
                    }
                }
                return true
            }
            if (
                key in
                    listOf(
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_STOP,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND,
                    )
            ) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                        KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, 0)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, 0)
                        else -> togglePlayback()
                    }
                return true
            }
            if (!playerControlsOpen()) {
                if (
                    key in
                        listOf(
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT,
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN,
                        )
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT))
                            playerShortcutKeys.add(key)
                        when (key) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                                togglePlayback()
                                showPanel()
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> if (event.repeatCount == 0) skipEpisode(1, event.downTime)
                            KeyEvent.KEYCODE_DPAD_UP -> if (event.repeatCount == 0) skipEpisode(-1, event.downTime)
                            else -> showHud()
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!library.isLoaded) return
        when (screen) {
            "player" -> {
                val position = currentPosition()
                val autoplay = player?.playWhenReady == true && !pausedForLifecycle
                playEpisode(episodeIndex, position, autoplay)
            }
            "detail" -> if (detail != null) showDetail(false)
            else -> showCatalog()
        }
    }

    @android.annotation.SuppressLint("WrongConstant")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // ACTION_OPEN_DOCUMENT_TREE is launched with read+write+persistent grants.
        // Keep only those two URI grant bits before persisting the permission.
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != DOWNLOAD_DIRECTORY_REQUEST_CODE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            if ((flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) throw java.io.IOException("系統未授予資料夾寫入權限")
            contentResolver.takePersistableUriPermission(uri, flags)
            downloadManager.setDownloadDirectory(uri)
            Toast.makeText(this, "下載位置已保存；之後完成的 MP4 會複製到該資料夾。", Toast.LENGTH_LONG).show()
        } catch (failure: Exception) {
            tvTools.info("無法保存下載位置", failure.message ?: "系統沒有授予持久寫入權限。", root)
        }
    }

    override fun onResume() {
        super.onResume()
        phoneConsole.resume()
        foreground = true
        startGradualPreloading()
        gradualPreloader?.resume()
        social.foreground(true)
        main.removeCallbacks(tick)
        main.post(tick)
        updater.resume()
        if (library.isLoaded) {
            if (initialCatalogPending) showCatalog(load = true)
            else if (restoreStoppedPage) {
                restoreStoppedPage = false
                when (screen) {
                    "player" -> playEpisode(episodeIndex, startPosition, autoplay = false)
                    "detail" ->
                        if (detail != null) showDetail(false)
                        else
                            pendingDetail?.let {
                                // 后台期间详情请求可能被取消；重试时保留显式云端续播来源。
                                val cloud = detailCloudProgress
                                if (
                                    directPlayback &&
                                        cloud != null &&
                                        (!cloudAccount.signedIn ||
                                            detailCloudScope != cloudAccount.historyScope)
                                ) {
                                    showCatalog()
                                } else {
                                    openDetail(
                                        it,
                                        directPlayback,
                                        autoplay = false,
                                        cloudProgress = cloud.takeIf { directPlayback },
                                        fromPhone = phonePlayback,
                                    )
                                }
                            } ?: showCatalog()
                    else ->
                        showCatalog(
                            load =
                                !localCatalog() &&
                                    catalog.isEmpty() &&
                                    (tab == 0 || tab == 2 || tab == 7 && query.isNotBlank())
                        )
                }
            } else {
                val waiting = deferredWork
                deferredWork = null
                waiting?.apply?.invoke()
            }
            homeFeed?.resume()
            if (screen == "catalog" && tab != 0 && tab != 8) favoriteMonitor.check()
            if (screen == "player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }

    override fun onPause() {
        cancelEpisodeSwitch()
        playerShortcutKeys.clear()
        playerBackDownTime = null
        gradualPreloader?.pause()
        stallGuard.suspendObservation()
        cancelNextSeason()
        searchSuggestions?.cancel()
        social.foreground(false)
        updater.pause()
        homeFeed?.pause()
        foreground = false
        main.removeCallbacks(tick)
        cancelRecovery()
        cancelPrefetch()
        mediaSession.deactivate()
        sleepTimer.cancel()
        favoriteMonitor.stop()
        detailAutoplay = false
        requestedAutoplay = false
        pausedForLifecycle = true
        player?.pause()
        saveProgress()
        library.flush()
        super.onPause()
    }

    // 应用离开前台时暂停播放及后台活动，防止页面不可见时继续消耗资源。
    override fun onStop() {
        phoneConsole.stop()
        homeFeed?.close()
        homeFeed = null
        restoreStoppedPage = true
        generation++
        cancelWork()
        tvTools.close()
        if (screen == "player") {
            startPosition = currentPosition()
            saveProgress()
            releasePlayer()
        }
        artwork.cancelPage(clearMemory = true)
        library.flush()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) gradualPreloader?.pause()
        if (::artwork.isInitialized) artwork.trimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }

    // 页面销毁时释放播放器、请求和工作线程，避免资源继续持有旧 Activity。
    override fun onDestroy() {
        phoneConsole.stop()
        gradualPreloader?.close()
        generation++
        cancelWork()
        if (networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        social.destroy()
        favoriteMonitor.destroy()
        tvTools.destroy()
        updater.destroy()
        saveProgress()
        cloudAccount.destroy()
        releasePlayer()
        library.close()
        artwork.close()
        releaseCatalogViews()
        mediaSession.release()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        rankWorker.shutdownNow()
        prefetchWorker.shutdownNow()
        networkCleanup.shutdown()
        Thread(
                {
                    repository.http.dispatcher.cancelAll()
                    repository.http.connectionPool.evictAll()
                    repository.http.dispatcher.executorService.shutdown()
                },
                "hongguotv-network-cleanup",
            )
            .start()
        super.onDestroy()
    }
}
