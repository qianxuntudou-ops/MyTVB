@file:Suppress("SpellCheckingInspection")

package com.mytvb.feature.player

import com.mytvb.core.common.coroutine.catchingRequest
import com.mytvb.core.common.json.GsonHolder
import android.content.Context
import android.os.SystemClock
import com.mytvb.R
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.MediaSource
import com.google.gson.Gson
import com.mytvb.core.common.media.VideoCodecSupport

import com.mytvb.model.episode.EpisodeListMerge
import com.mytvb.model.dm.DmMaskRepository
import com.mytvb.model.dm.DmModel
import com.mytvb.model.interaction.InteractionModel
import com.mytvb.model.interaction.InteractionVariableModel
import com.mytvb.feature.player.interaction.InteractionEngine
import com.mytvb.feature.player.interaction.InteractionRepository
import com.mytvb.model.player.PlayInfoModel
import com.mytvb.model.player.VideoSnapshotData
import com.mytvb.model.player.ViewPoint
import com.mytvb.model.subtitle.SubtitleData
import com.mytvb.model.subtitle.SubtitleInfoModel
import com.mytvb.model.subtitle.SubtitleItem
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.SubtitleItem as DetailSubtitleItem
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.model.video.quality.AudioQuality
import com.mytvb.model.video.quality.VideoCodecEnum
import com.mytvb.model.video.quality.VideoQuality
import com.mytvb.network.api.ApiService
import com.mytvb.network.security.NetworkSecurityGateway
import com.mytvb.network.session.NetworkSessionGateway
import com.mytvb.network.response.Base2Response
import com.mytvb.core.common.log.AppLog
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.core.ui.base.AppToast
import com.mytvb.feature.player.cache.PlayerMediaCache
import com.mytvb.network.cookie.CookieManager
import com.mytvb.repository.UserRepository
import com.mytvb.feature.player.settings.AfterPlayMode
import com.mytvb.feature.player.settings.PlayerSettings
import com.mytvb.feature.player.settings.PlayerSettingsStore
import com.mytvb.feature.player.settings.ResumePlaybackMode
import com.mytvb.feature.player.settings.SubtitleDefaultMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.CacheControl
import okhttp3.Request
import java.net.URL
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform
import java.util.concurrent.TimeUnit
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import com.mytvb.feature.player.progress.PlaybackProgressStore
import com.mytvb.feature.player.progress.PlaybackResumePositionPolicy
import com.mytvb.feature.player.sponsor.AvToBv
import com.mytvb.feature.player.sponsor.OfficialClipSegments
import com.mytvb.feature.player.sponsor.SponsorBlockUseCase
import com.mytvb.feature.player.sponsor.SponsorCategoryPrefs
import com.mytvb.feature.player.sponsor.SponsorSegment
import com.mytvb.feature.player.sponsor.SponsorSkipTargetPolicy

@UnstableApi
class VideoPlayerViewModel(
    private val apiService: ApiService,
    private val okHttpClient: OkHttpClient,
    private val cookieManager: CookieManager,
    private val sessionGateway: NetworkSessionGateway,
    private val securityGateway: NetworkSecurityGateway,
    private val appSettings: AppSettingsDataStore,
    private val noCookieApiService: ApiService,
    private val userRepository: UserRepository,
    context: Context,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {

    enum class EpisodeCatalogSource {
        PAGES,
        UGC_SEASON,
        PGC_EPISODES
    }

    companion object {
        private const val TAG = "VideoPlayerViewModel"
        private const val FIRST_FRAME_DEFERRED_WORK_DELAY_MS = 250L
        private const val FIRST_FRAME_SPONSOR_LOAD_DELAY_MS = 1_500L
        // 起播首帧看门狗：prepare 后超过该时长仍未 READY，进入首帧超时判定（先判因再决定是否换线）。
        private const val FIRST_FRAME_WATCHDOG_TIMEOUT_MS = 2_500L
        // 判因：缓冲前方已有这么多数据却还没出首帧 = 数据侧没问题，是解码/初始化慢。
        private const val FIRST_FRAME_ENOUGH_BUFFERED_MS = 1_500L
        // 判因：已 open 的流在该窗口内仍有新字节到达 = 数据在流动，不是断粮。
        private const val FIRST_FRAME_DATA_FLOW_WINDOW_MS = 1_000L
        // 判因为"数据正常"时顺延复查，最长等到该时长；仍未出首帧才按线路问题换线
        //（峰米 4K AV1 续播首帧 render 2.2s，2.5s 一刀切会把它掐掉并陷入换线死循环）。
        private const val FIRST_FRAME_RECHECK_INTERVAL_MS = 1_000L
        private const val FIRST_FRAME_MAX_WAIT_MS = 8_000L
        private const val ONLINE_WATCHING_REFRESH_MS = 60_000L
        private const val ONLINE_WATCHING_TICK_MS = 1_000L

        const val SAVED_AID = "saved_player_aid"
        const val SAVED_BVID = "saved_player_bvid"
        const val SAVED_CID = "saved_player_cid"
        const val SAVED_EP_ID = "saved_player_ep_id"
        const val SAVED_SEASON_ID = "saved_player_season_id"
        const val SAVED_EPISODE_INDEX = "saved_player_episode_index"
        const val SAVED_SEEK_POSITION_MS = "saved_player_seek_position_ms"
        const val SAVED_QUALITY_ID = "saved_player_quality_id"
        const val SAVED_AUDIO_QUALITY_ID = "saved_player_audio_quality_id"

        // 跨 VM 实例记录最近播放过的 cid，用于同视频重播热路径检测
        private val recentlyPlayedCids = linkedSetOf<Long>()
        private const val MAX_RECENTLY_PLAYED = 8

        @Synchronized
        fun isRecentlyPlayed(cid: Long): Boolean = cid in recentlyPlayedCids

        @Synchronized
        fun markRecentlyPlayed(cid: Long) {
            recentlyPlayedCids.remove(cid)
            recentlyPlayedCids.add(cid)
            if (recentlyPlayedCids.size > MAX_RECENTLY_PLAYED) {
                recentlyPlayedCids.remove(recentlyPlayedCids.first())
            }
        }

        // 同视频复用：缓存最近一次已准备完成的播放状态。
        @UnstableApi
        internal data class CachedPlayback(
            val bvid: String?,
            val cid: Long,
            val mediaSource: MediaSource,
            val playInfo: PlayInfoModel,
            val selectionSnapshot: VideoPlayerStreamResolver.SelectionSnapshot,
            val seamlessCatalog: SeamlessQualityCatalog? = null,
            val expiresAtMs: Long
        )
        private val cachedPlaybacks = LinkedHashMap<String, CachedPlayback>(2, 0.75f, true)
        private const val LAST_PLAYBACK_TTL_MS = 120_000L
        private const val MAX_CACHED_PLAYBACKS = 2

        @Synchronized
        internal fun getCachedPlayback(bvid: String?, cid: Long): CachedPlayback? {
            trimExpiredCachedPlaybacks()
            val cached = cachedPlaybacks[cachePlaybackKey(bvid, cid)] ?: return null
            if (System.currentTimeMillis() > cached.expiresAtMs) {
                cachedPlaybacks.remove(cachePlaybackKey(bvid, cid))
                return null
            }
            if (cached.bvid != bvid || cached.cid != cid) return null
            return cached
        }

        /**
         * fallback 换源后抹掉复用缓存里的无缝目录：缓存条目记录的 mediaSource/catalog 是
         * prepare 时的多档源，换源后已与 player 实际（单 representation 源）不符，若不抹掉，
         * zero-overhead 复用会把过期目录恢复进 VM，切档再次静默失败。
         */
        @Synchronized
        internal fun invalidateCachedSeamlessCatalog(bvid: String?, cid: Long) {
            val key = cachePlaybackKey(bvid, cid)
            val cached = cachedPlaybacks[key] ?: return
            if (cached.seamlessCatalog == null) return
            cachedPlaybacks[key] = cached.copy(seamlessCatalog = null)
        }

        /**
         * 无缝切档后回写复用缓存快照的档位：快照在 prepare 时写入，播放中切档若不回写，
         * 快速重进会恢复起播档而非用户最后选择的档（zero-overhead 复用读取此快照）。
         */
        @Synchronized
        internal fun updateCachedSelectionQuality(bvid: String?, cid: Long, qualityId: Int) {
            val key = cachePlaybackKey(bvid, cid)
            val cached = cachedPlaybacks[key] ?: return
            val snapshot = cached.selectionSnapshot
            if (snapshot.selectedQualityId == qualityId) return
            cachedPlaybacks[key] = cached.copy(
                selectionSnapshot = snapshot.copy(selectedQualityId = qualityId)
            )
        }

        @UnstableApi
        @Synchronized
        internal fun putCachedPlayback(
            bvid: String?,
            cid: Long,
            mediaSource: MediaSource,
            playInfo: PlayInfoModel,
            selectionSnapshot: VideoPlayerStreamResolver.SelectionSnapshot,
            seamlessCatalog: SeamlessQualityCatalog? = null
        ) {
            trimExpiredCachedPlaybacks()
            // 诊断：写入缓存时记录 uri，定位是否"写入即串台"（原因B）
            // 与读出时的 zero_overhead_reuse_hit.cacheUri 对照
            val putUri = catchingRequest {
                mediaSource.mediaItem.localConfiguration?.uri?.toString()
            }.getOrNull()?.substringAfterLast('/')
            AppLog.w(
                TAG,
                "putCachedPlayback bvid=$bvid cid=$cid uri=$putUri sizeBefore=${cachedPlaybacks.size}"
            )
            cachedPlaybacks[cachePlaybackKey(bvid, cid)] = CachedPlayback(
                bvid = bvid,
                cid = cid,
                mediaSource = mediaSource,
                playInfo = playInfo,
                selectionSnapshot = selectionSnapshot,
                seamlessCatalog = seamlessCatalog,
                expiresAtMs = System.currentTimeMillis() + LAST_PLAYBACK_TTL_MS
            )
            while (cachedPlaybacks.size > MAX_CACHED_PLAYBACKS) {
                cachedPlaybacks.remove(cachedPlaybacks.entries.first().key)
            }
        }

        @Synchronized
        fun clearCachedPlayback() {
            cachedPlaybacks.clear()
        }

        private fun cachePlaybackKey(bvid: String?, cid: Long): String {
            return "${com.mytvb.network.session.RequestSessionScope.capture().generation}#${bvid.orEmpty()}#$cid"
        }

        private fun trimExpiredCachedPlaybacks() {
            val now = System.currentTimeMillis()
            val iterator = cachedPlaybacks.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.expiresAtMs <= now) {
                    iterator.remove()
                }
            }
        }

        // 进程级播放 client（跨 VM 实例共享单例）：cachedPlaybacks 缓存的 mediaSource 会长期持有
        // DataSource.Factory 链直至本 client，若 DNS lambda 捕获 VM 实例，会把 VM 连同捕获 Activity
        // 的回调一起牵成静态泄漏（heap dump 实证）。故提升到 companion、按进程设置（ipv4_only）取值，
        // DNS 判定与回退逻辑保持不变。
        private val ipv4OnlyEnabled: () -> Boolean = {
            catchingRequest { KoinPlatform.getKoin().get<AppSettingsDataStore>() }
                .getOrNull()
                ?.getCachedString("ipv4_only") != "关"
        }
        // 播放 DNS 进程内缓存（TTL 300s、上限 64 host、LRU）：低配设备 SYSTEM 解析每次
        // 10~16s（cdn_net dns=16028ms），音视频流每几十秒 new 连接即重查 DNS 撞穿缓冲。
        // 套在 ipv4 过滤内侧：缓存存 SYSTEM 原始结果，ipv4_only 开关切换即时生效。
        private val playbackDns: CachingDns = CachingDns()
        private val playerOkHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .connectionPool(okhttp3.ConnectionPool(5, 30, TimeUnit.SECONDS))
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<java.net.InetAddress> {
                        val host = hostname.trim()
                        if (host.isBlank()) throw java.net.UnknownHostException("hostname is blank")
                        val addresses = playbackDns.lookup(host)
                        if (!ipv4OnlyEnabled()) return addresses
                        val ipv4 = addresses.filterIsInstance<java.net.Inet4Address>()
                        if (ipv4.isNotEmpty()) return ipv4
                        throw java.net.UnknownHostException("No IPv4 address for $host")
                    }
                })
                // issue #210：纯观测分段耗时（DNS/TCP/TLS/等响应头），拆解新建连接慢在哪一层；
                // 不改变任何网络行为。multiConnectionOkHttpClient 由本 client newBuilder 派生，
                // eventListenerFactory 随 newBuilder 复制，无需重复挂载。
                .eventListenerFactory(PlayerNetEventListener.FACTORY)
                .build()
        }

        // 媒体请求伪装 UA 与 Referer：singleConnectionFactory 与 multiConnection 工厂共用
        // 同一份字面量，防止两处各自维护后漂移。
        private const val PLAYER_HTTP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36"
        private const val PLAYER_HTTP_REFERER = "https://www.bilibili.com"

        // 多连接并发下载专用 client（由 playerOkHttpClient 派生，同享 ipv4_only DNS 判定）：
        // HTTP/2 会把多路请求复用到同一条 TCP 连接上，多连接叠不出带宽，所以并发下载固定走
        // HTTP/1.1（每条连接独立传输）；连接池放宽到覆盖并发数、空闲 60s，避免 worker 之间
        // 反复握手重建连接。
        private val multiConnectionOkHttpClient: OkHttpClient by lazy {
            playerOkHttpClient.newBuilder()
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .connectionPool(okhttp3.ConnectionPool(16, 60, TimeUnit.SECONDS))
                // 单块最大 2MB，30 秒下不完视为僵死连接，由超时触发换节点重试——
                // 兜住 OkHttp 读超时「有字节就不超时」管不到的龟速连接
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    data class PlayableEpisode(
        val cid: Long,
        val title: String,
        val panelTitle: String = title,
        val subtitle: String = "",
        val cover: String = "",
        val aid: Long = 0,
        val bvid: String = "",
        val epId: Long = 0L,
        val seasonId: Long = 0L,
        val pubDate: Long = 0L,
        val playCount: Long = 0L,
        val danmakuCount: Long = 0L,
        val duration: Long = 0L,
        // 合集面板「稿件卡片」与「分P宫格」两级标题（issue#190 3-4）：
        // archiveTitle = 卡片主标题（稿件名），pageTitle = 分P短名（单P为空）。
        val archiveTitle: String = title,
        val pageTitle: String = "",
        val pageNo: Int = 0,
        val source: EpisodeCatalogSource = EpisodeCatalogSource.PAGES
    )

    data class PlaybackRequest(
        val mediaSource: MediaSource,
        val aid: Long? = null,
        val bvid: String? = null,
        val cid: Long = 0L,
        val seekPositionMs: Long,
        val playWhenReady: Boolean,
        val replaceInPlace: Boolean,
        val reuseSameSource: Boolean = false,
        val durationMs: Long = 0L,
        val playbackIntentId: String = "",
        val continuationIntentId: String? = null,
        val startupTraceId: String = PlaybackStartupTrace.NO_TRACE,
        val startupTraceStartElapsedMs: Long = 0L
    )

    data class ContinuationSession(
        val id: String,
        val intent: ContinuationPlaybackIntent
    )

    data class ResumeProgressHint(
        val targetPositionMs: Long,
        // 静默恢复档（设置"开启但不提示"）：只做起播位置兜底校验，不显示提示条，
        // BACK 键不再有「从头播放」窗口（isResumeHintActive 恒 false）。
        val silent: Boolean = false
    )

    internal data class PlayRequestIdentity(
        val aid: Long?,
        val bvid: String?,
        val cid: Long,
        val epId: Long?
    )

    private enum class PlaybackStartSource {
        NORMAL,
        CONTINUATION
    }

    private data class PlaybackStartIntent(
        val id: String,
        val source: PlaybackStartSource,
        val aid: Long?,
        val bvid: String?,
        val cid: Long,
        val seasonId: Long,
        val epId: Long,
        val seekPositionMs: Long,
        val startEpisodeIndex: Int,
        val preferredQualityId: Int,
        val preferredAudioQualityId: Int,
        val startupTraceId: String,
        val startupTraceStartElapsedMs: Long,
        val isSteinsGate: Boolean,
        val preferLastPlayTime: Boolean?
    )

    internal data class PreparedPlayback(
        val identity: PlayRequestIdentity,
        val requestSession: com.mytvb.network.session.RequestSessionSnapshot,
        val playInfo: PlayInfoModel,
        val selectionSnapshot: VideoPlayerStreamResolver.SelectionSnapshot,
        val mediaSource: MediaSource,
        val dashSession: VideoPlaybackSession?,
        val seekToStart: Long,
        val playWhenReady: Boolean,
        val resumeHintPositionMs: Long?,
        val replaceInPlace: Boolean,
        val playbackIntentId: String,
        val continuationIntentId: String?,
        val requestDurationMs: Long,
        val startupTraceId: String,
        val startupTraceStartElapsedMs: Long,
        val cdnStates: List<VideoPlayerCdnFailoverState> = emptyList(),
        val seamlessCatalog: SeamlessQualityCatalog? = null
    )

    private data class PreloadedPlayback(
        val source: PlaybackPreloadTarget.Source,
        val preparedPlayback: PreparedPlayback
    )

    internal data class PlayInfoFetchResult(
        val requestedQualityId: Int,
        val response: VideoPlayerPlayInfoGateway.PlayInfoResult
    )

    private val _resumeHint = MutableStateFlow<ResumeProgressHint?>(null)
    val resumeHint: StateFlow<ResumeProgressHint?> = _resumeHint

    fun cancelResumeProgress() {
        _resumeHint.value = null
    }

    fun clearResumeHint() {
        _resumeHint.value = null
    }

    private fun publishResumeHint(positionMs: Long) {
        _resumeHint.value = ResumeProgressHint(
            targetPositionMs = positionMs,
            silent = currentSettings.resumeMode == ResumePlaybackMode.ON_SILENT
        )
    }

    private val gson = GsonHolder.DEFAULT
    private val appContext = context.applicationContext
    // playerOkHttpClient（含 ipv4_only 判定）已提升为 companion 单例：原先 DNS lambda 经实例属性
    // ipv4OnlyEnabled 捕获 VM this，被 cachedPlaybacks 静态缓存链持有后连坐 Activity
    // （见 companion 尾部注释）。
    private val singleConnectionFactory = OkHttpDataSource.Factory(playerOkHttpClient)
        .setUserAgent(PLAYER_HTTP_USER_AGENT)
        .setDefaultRequestProperties(
            mapOf(
                // 刻意不带 Origin：blbl 同款口径（PC UA + Referer、无 Origin）——
                // 部分 B 站 CDN 对带 Origin 的媒体请求 403/限速，表现为播放中卡顿。
                "Referer" to PLAYER_HTTP_REFERER
            )
        )
    // 多连接下载层：夹在缓存层内侧、OkHttp 外侧——开关开着且是 http(s) 分片时切块并发
    // 下载，否则整体委托 singleConnectionFactory 走原单连接链路，行为与未接线完全一致。
    // enabled lambda 捕获局部 context 而非 VM this：本工厂链会被 cachedPlaybacks 长期持有，
    // 捕获 VM 会连坐 Activity（同上方 playerOkHttpClient 提升单例的教训）。
    private val upstreamDataSourceFactory: DataSource.Factory = run {
        val context = appContext
        // 进程级全局连接预算跟随设置的线程数：与 Factory 的 concurrency 读同一函数，保持一致
        val threadCount = PlayerSettingsStore.multiConnectionThreadCount(context)
        MultiConnectionConnectionBudget.adjustLimit(threadCount)
        MultiConnectionDataSource.Factory(
            callFactory = multiConnectionOkHttpClient,
            requestHeaders = mapOf(
                "User-Agent" to PLAYER_HTTP_USER_AGENT,
                "Referer" to PLAYER_HTTP_REFERER
            ),
            fallbackFactory = singleConnectionFactory,
            enabled = { PlayerSettingsStore.isMultiConnectionDownloadEnabled(context) },
            supports = { CdnProfile.isMultiConnectionSupported(it) },
            candidateExpander = { CdnProfile.expandForMultiConnection(it) },
            concurrency = threadCount
        )
    }
    private val cacheDataSourceFactory = PlayerMediaCache.buildDataSourceFactory(
        appContext,
        upstreamDataSourceFactory
    )
    private val dataSourceFactory = DefaultDataSource.Factory(
        appContext,
        cacheDataSourceFactory
    )

    var useDashPlayback: Boolean = true

    // Keeps stream selection and fallback policy out of the ViewModel's lifecycle code.
    private val cdnPreconnector = CdnPreconnector(playerOkHttpClient)
    private val streamResolver = VideoPlayerStreamResolver(
        dataSourceFactory = dataSourceFactory,
        urlNormalizer = VideoPlayerUrlUtils::normalizeUrl,
        // 起播能力预检：与播放选择器同语义的 supportsFormat 判定（见 VideoCodecSupport），
        // 判定不可解的编码在候选列表后置；查询异常保守按可解处理。
        isCodecDecodable = { track ->
            VideoCodecSupport.isVideoTrackDecodable(
                context = appContext,
                mimeType = track.realMimeType,
                codecs = track.codecs,
                width = track.width,
                height = track.height,
                frameRate = track.realFrameRate.toFloatOrNull() ?: 0f
            )
        }
    )
    private val dashMediaSourceFactory = VideoPlayerDashMediaSourceFactory(
        dataSourceFactory = cacheDataSourceFactory,
        urlNormalizer = VideoPlayerUrlUtils::normalizeUrl
    )
    private val seamlessDashMediaSourceFactory = SeamlessDashMediaSourceFactory(
        baseDataSourceFactory = cacheDataSourceFactory,
        urlNormalizer = VideoPlayerUrlUtils::normalizeUrl
    )
    // 当前会话若挂的是多清晰度 DASH MPD 源则非空，selectVideoQuality 据此走无缝切换。
    private var currentSeamlessCatalog: SeamlessQualityCatalog? = null
    // 无缝会话当前生效的编码（初始=目录初始值；渲染器回读真实值后更新，见 onSeamlessVideoTrackChanged）。
    private var currentSeamlessCodec: VideoCodecEnum? = null
    // 无缝源真实挂载标志。catalog 只描述"最后一次构建的目录"，fallback 换源（首帧超时/卡顿/错误
    // 换线）会把 player 上的源换成单 representation 直链而目录残留——selectVideoQuality 必须以本标志
    // 确认源仍在线，否则 setTarget 后无人应用，切档被静默吞掉（issue 现场：首帧超时换 bcache 直链后
    // 切 360P 无效，UI 已切实际仍 4K）。
    private var seamlessSourceAttached: Boolean = false
    private val seamlessQualitySwitchEnabled: Boolean
        get() = com.mytvb.feature.player.settings.PlayerSettingsStore
            .load(appContext).seamlessQualitySwitch
    private val douyinWarmupManager = DouyinPlaybackWarmupManager(
        dataSourceFactory = cacheDataSourceFactory,
        urlNormalizer = VideoPlayerUrlUtils::normalizeUrl
    )
    private var currentDashSession: VideoPlaybackSession? = null
    private val qualityPolicy = VideoPlayerQualityPolicy()
    // Keeps episode-list construction and PGC header mapping out of playback request flow.
    private val episodeCatalogBuilder = VideoPlayerEpisodeCatalogBuilder(apiService, appContext)
    // Encapsulates PGC/UGC play-info retries and WBI-dependent requests away from UI state changes.
    private val playInfoGateway = VideoPlayerPlayInfoGateway(
        apiService = apiService,
        noCookieApiService = noCookieApiService,
        okHttpClient = okHttpClient,
        cookieManager = cookieManager,
        sessionGateway = sessionGateway,
        securityGateway = securityGateway,
        logTag = TAG
    )



    private val _videoInfo = MutableStateFlow<VideoDetailModel?>(null)
    val videoInfo: StateFlow<VideoDetailModel?> = _videoInfo

    private val _relatedVideos = MutableStateFlow<List<VideoModel>>(emptyList())
    val relatedVideos: StateFlow<List<VideoModel>> = _relatedVideos

    private val _episodes = MutableStateFlow<List<PlayableEpisode>>(emptyList())
    val episodes: StateFlow<List<PlayableEpisode>> = _episodes

    private val _selectedEpisodeIndex = MutableStateFlow(0)
    val selectedEpisodeIndex: StateFlow<Int> = _selectedEpisodeIndex

    private val _playbackRequest = MutableStateFlow<PlaybackRequest?>(null)
    val playbackRequest: StateFlow<PlaybackRequest?> = _playbackRequest

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition

    /** 「N人正在看」文案（服务端预格式化，如 "9.4万+"）；null 表示不显示。 */
    private val _onlineWatching = MutableStateFlow<String?>(null)
    val onlineWatching: StateFlow<String?> = _onlineWatching

    private val sponsorBlockUseCase = SponsorBlockUseCase()

    // 官方片头片尾（pgc playurl clip_info_list）：与空降助手相互独立、可并存。
    // pending 为 playinfo 就绪时的暂存，首帧后按 cid 装载，预载下一集不会冲掉当前集。
    private val officialClipUseCase = SponsorBlockUseCase()
    private var officialClipsCid: Long = 0L
    private var pendingOfficialClips: List<SponsorSegment> = emptyList()
    private var pendingOfficialClipsCid: Long = 0L

    sealed interface SponsorSkipUiState {
        data object Hidden : SponsorSkipUiState
        data class ShowButton(val segment: SponsorSegment) : SponsorSkipUiState
        /** targetPositionMs 为经尾部钳制后的实际跳转目标（非片段原始 endTimeMs）。 */
        data class AutoSkipped(val segment: SponsorSegment, val targetPositionMs: Long) : SponsorSkipUiState
        /** 静音型片段：到 endTimeMs 自动恢复音量，连续片段由 UI 侧顺延恢复点。 */
        data class Muted(val segment: SponsorSegment) : SponsorSkipUiState
    }

    private val _sponsorSkipState = MutableStateFlow<SponsorSkipUiState>(SponsorSkipUiState.Hidden)
    val sponsorSkipState: StateFlow<SponsorSkipUiState> = _sponsorSkipState
    private var sponsorSkipPending = false
    private var sponsorLoadJob: Job? = null
    private var pendingSponsorBvid: String? = null
    private var pendingSponsorCid: Long = 0L
    private var pendingSponsorLoadGeneration: Long = 0L

    private val _sponsorSegments = MutableStateFlow<List<SponsorSegment>>(emptyList())
    val sponsorSegments: StateFlow<List<SponsorSegment>> = _sponsorSegments

    /** 进度条跳过标记统一发布：空降片段 + 官方片头片尾。 */
    private fun publishSkipSegments() {
        _sponsorSegments.value = sponsorBlockUseCase.getSegments() + officialClipUseCase.getSegments()
    }

    /** 官方片头片尾：playinfo 就绪时暂存（开关关闭即清空），真正装载见 [applyPendingOfficialClips]。 */
    private fun applyOfficialClips(cid: Long, playInfo: PlayInfoModel) {
        AppLog.i(
            TAG,
            "official_clips apply cid=$cid enabled=${currentSettings.skipOfficialOpEd} " +
                "preview=$isPreviewPlayback raw=${playInfo.clipInfoList?.size ?: -1} " +
                "duration=${playInfo.timeLength} from=${playInfo.from}"
        )
        if (!currentSettings.skipOfficialOpEd) {
            pendingOfficialClips = emptyList()
            pendingOfficialClipsCid = 0L
            return
        }
        val segments = OfficialClipSegments.toSegments(playInfo.clipInfoList)
        pendingOfficialClips = segments
        pendingOfficialClipsCid = if (segments.isEmpty()) 0L else cid
        if (segments.isNotEmpty()) {
            AppLog.i(
                TAG,
                "official_clips prepared cid=$cid count=${segments.size} " +
                    "range=${segments.joinToString { "${it.startTimeMs}-${it.endTimeMs}ms ${it.category}" }}"
            )
        }
    }

    /** 首帧后装载官方片头片尾片段；cid 不匹配（预载的下一集）保持不动。 */
    private fun applyPendingOfficialClips(cid: Long) {
        AppLog.i(
            TAG,
            "official_clips apply_pending cid=$cid pendingCid=$pendingOfficialClipsCid " +
                "pending=${pendingOfficialClips.size}"
        )
        if (pendingOfficialClipsCid <= 0L || pendingOfficialClipsCid != cid) return
        officialClipUseCase.loadSegments(pendingOfficialClips)
        officialClipsCid = cid
        publishSkipSegments()
    }

    private fun resetOfficialClips() {
        officialClipUseCase.reset()
        officialClipsCid = 0L
        pendingOfficialClips = emptyList()
        pendingOfficialClipsCid = 0L
    }

    private val _viewPoints = MutableStateFlow<List<ViewPoint>>(emptyList())
    val viewPoints: StateFlow<List<ViewPoint>> = _viewPoints

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _qualities = MutableStateFlow<List<VideoQuality>>(emptyList())
    val qualities: StateFlow<List<VideoQuality>> = _qualities

    private val _selectedQuality = MutableStateFlow<VideoQuality?>(null)
    val selectedQuality: StateFlow<VideoQuality?> = _selectedQuality

    private val _audioQualities = MutableStateFlow<List<AudioQuality>>(emptyList())
    val audioQualities: StateFlow<List<AudioQuality>> = _audioQualities

    private val _selectedAudioQuality = MutableStateFlow<AudioQuality?>(null)
    val selectedAudioQuality: StateFlow<AudioQuality?> = _selectedAudioQuality

    private val _videoCodecs = MutableStateFlow<List<VideoCodecEnum>>(emptyList())
    val videoCodecs: StateFlow<List<VideoCodecEnum>> = _videoCodecs

    private val _selectedVideoCodec = MutableStateFlow<VideoCodecEnum?>(null)
    val selectedVideoCodec: StateFlow<VideoCodecEnum?> = _selectedVideoCodec

    private val _softwareDecoderEnabled = MutableStateFlow(PlayerSettingsStore.isSoftwareDecoderEnabled())
    val softwareDecoderEnabled: StateFlow<Boolean> = _softwareDecoderEnabled




    private val subtitleController = SubtitlePlaybackController(
        scope = viewModelScope,
        okHttpClient = okHttpClient,
        playInfoGateway = playInfoGateway,
        savedStateHandle = savedStateHandle,
        currentAid = { currentAid },
        currentBvid = { currentBvid },
        currentCid = { currentCid },
        currentPositionMs = { _currentPosition.value }
    )
    val subtitles: StateFlow<List<SubtitleInfoModel>> get() = subtitleController.subtitles
    val selectedSubtitleIndex: StateFlow<Int> get() = subtitleController.selectedSubtitleIndex
    val currentSubtitleText: StateFlow<String?> get() = subtitleController.currentSubtitleText
    fun selectSubtitle(index: Int) {
        // 用户手动选择轨道时记住语言，作为后续所有视频自动选择的最高优先级（选"关"不记录）。
        if (index >= 0) {
            subtitleController.subtitlesValue().getOrNull(index)?.lan
                ?.takeIf { it.isNotBlank() }
                ?.let(PlayerSettingsStore::saveSubtitlePreferredLan)
        }
        subtitleController.selectSubtitle(index)
    }

    // ==================== 弹幕系统（转发到 DanmakuPlaybackController）====================
    val danmaku: StateFlow<List<DmModel>> get() = danmakuController.danmaku
    internal val danmakuUpdates: Flow<DanmakuPlaybackController.DanmakuUpdate> get() = danmakuController.danmakuUpdates
    var onDmMaskReady: ((maskUrl: String, cid: Long, fps: Int) -> Unit)?
        get() = danmakuController.onDmMaskReady
        set(value) { danmakuController.onDmMaskReady = value }
    var onDmMaskReset: (() -> Unit)?
        get() = danmakuController.onDmMaskReset
        set(value) { danmakuController.onDmMaskReset = value }

    // ==================== 互动视频 ====================
    private val interactionEngine = InteractionEngine()
    private val interactionRepository = InteractionRepository(apiService)

    private val _interactionModel = MutableStateFlow<InteractionModel?>(null)
    val interactionModel: StateFlow<InteractionModel?> = _interactionModel

    private val _interactionHiddenVars = MutableStateFlow<List<InteractionVariableModel>?>(null)
    val interactionHiddenVars: StateFlow<List<InteractionVariableModel>?> = _interactionHiddenVars

    private var interactionProgressRestored = false
    private var interactionLoadingEdgeId: Long = -1L
    private var isSteinsGateVideo = false

    /**
     * 当前视频是否为充电专属且未解锁（详情 is_upower_exclusive=true 且 is_upower_play=false）。
     * 未解锁时 playurl 只下发试看片段，完整时长≫试看长度，ENDED 即试看到点。
     * 跟随各详情应用点刷新，换到普通/PGC 视频自动复位；same-video replay 跳过详情时
     * 沿用上一会话值（同一视频充电状态不会中途变化）。详情接口实测下发该字段
     * （推荐/历史接口不下发，issue#152）。
     */
    var isChargeExclusiveTrial: Boolean = false
        private set

    fun getInteractionEngine(): InteractionEngine = interactionEngine

    val dmMaskRepository = DmMaskRepository()

    private val _videoSnapshot = MutableStateFlow<VideoSnapshotData?>(null)
    val videoSnapshot: StateFlow<VideoSnapshotData?> = _videoSnapshot

    private val _riskControlVVoucher = MutableStateFlow<String?>(null)
    val riskControlVVoucher: StateFlow<String?> = _riskControlVVoucher

    private val _riskControlTryLookBypass = MutableStateFlow(false)
    val riskControlTryLookBypass: StateFlow<Boolean> = _riskControlTryLookBypass

    fun consumeRiskControlVVoucher(): String? {
        val value = _riskControlVVoucher.value
        _riskControlVVoucher.value = null
        return value
    }

    fun onGaiaVgateResult(gaiaVtoken: String) {
        val expiresAt = System.currentTimeMillis() + 12 * 60 * 60 * 1000L
        cookieManager.saveCookies(
            listOf(
                "x-bili-gaia-vtoken=$gaiaVtoken; domain=bilibili.com; path=/; secure; expires=$expiresAt"
            )
        )
        fallbackController.onGaiaVgateVerifiedAndRetry()
    }

    private var currentAid: Long? = null
    private var currentBvid: String? = null
    private var onlineWatchingObserverStarted = false
    private var currentCid: Long = 0L
    private var currentSeasonId: Long? = null
    private var currentEpId: Long? = null
    /** PGC 剧集类型（1番剧 2电影 3纪录片 4国创 5电视剧 6综艺），PGC 详情加载后回填，心跳 sub_type 用。 */
    private var currentSeasonType: Int = 0
    private var currentPlayInfo: PlayInfoModel? = null
    private var currentGraphVersion: Long = 0L

    /**
     * 当前会话是否为 PGC 试看流（play_check.play_detail=PLAY_PREVIEW）。
     * @Volatile：requestPreparedPlayback 在 IO 协程写，主线程（ENDED/Toast）读。
     */
    @Volatile
    var isPreviewPlayback: Boolean = false
        private set

    /** 当前播放的 cid，供 Activity 做按集去重的试看提示。 */
    val previewContextCid: Long get() = currentCid
    private var currentSettings: PlayerSettings = PlayerSettingsStore.load(appContext)

    /** 自定义快捷键切换空降助手：即时更新内存设置让当前视频立即生效，落盘由调用方完成。 */
    fun updateSponsorBlockEnabled(enabled: Boolean) {
        currentSettings = currentSettings.copy(sponsorBlockEnabled = enabled)
    }

    /** 自定义快捷键切换字幕三态：更新内存设置并即时应用到当前视频，落盘由调用方完成。 */
    fun applySubtitleModeNow(mode: SubtitleDefaultMode) {
        currentSettings = currentSettings.copy(subtitleDefaultMode = mode)
        subtitleController.applyModeNow(mode)
    }
    private val heartbeatReporter = PlaybackHeartbeatReporter(
        apiService = apiService,
        sessionGateway = sessionGateway,
        scope = viewModelScope,
        context = HeartbeatContextImpl()
    )

    private inner class HeartbeatContextImpl : PlaybackHeartbeatReporter.HeartbeatContext {
        override val currentAid: Long? get() = this@VideoPlayerViewModel.currentAid
        override val currentCid: Long get() = this@VideoPlayerViewModel.currentCid
        override val currentBvid: String? get() = this@VideoPlayerViewModel.currentBvid
        override val pendingSeekPositionMs: Long get() = this@VideoPlayerViewModel.pendingSeekPositionMs
        override val currentPositionMs: Long get() = _currentPosition.value
        override val durationMs: Long get() = _duration.value
        override val playInfoDurationMs: Long get() = currentPlayInfo?.timeLength ?: 0L
        override val qualityId: Int
            get() = (_selectedQuality.value?.id ?: selectedQualityId ?: currentPlayInfo?.quality ?: 0)
                .takeIf { it > 0 } ?: 80
        override val currentSeasonId: Long? get() = this@VideoPlayerViewModel.currentSeasonId
        override val currentEpId: Long? get() = this@VideoPlayerViewModel.currentEpId
        override val currentSeasonType: Int get() = this@VideoPlayerViewModel.currentSeasonType
    }

    private val danmakuController = DanmakuPlaybackController(
        playInfoGateway = playInfoGateway,
        scope = viewModelScope,
        context = DanmakuContextImpl()
    )

    private val fallbackController = PlaybackFallbackController(
        streamResolver = streamResolver,
        dashMediaSourceFactory = dashMediaSourceFactory,
        qualityPolicy = qualityPolicy,
        playInfoGateway = playInfoGateway,
        scope = viewModelScope,
        appContext = appContext,
        context = FallbackContextImpl()
    )

    private inner class DanmakuContextImpl : DanmakuPlaybackController.DanmakuPlaybackContext {
        override val currentCid: Long get() = this@VideoPlayerViewModel.currentCid
        override val currentAid: Long? get() = this@VideoPlayerViewModel.currentAid
        override val hasReachedFirstFrame: Boolean get() = this@VideoPlayerViewModel.hasReachedFirstFrame
        override val pendingSeekPositionMs: Long get() = this@VideoPlayerViewModel.pendingSeekPositionMs
        override val currentPositionMs: Long get() = _currentPosition.value
        override val durationMs: Long get() = _duration.value
        override val startupTraceId: String get() = currentStartupTraceId
        override val startupTraceStartElapsedMs: Long get() = currentStartupTraceStartElapsedMs
        override val videoLoadGeneration: Long get() = this@VideoPlayerViewModel.videoLoadGeneration
        override fun isActiveVideoLoad(loadGeneration: Long): Boolean =
            this@VideoPlayerViewModel.isActiveVideoLoad(loadGeneration)
    }

    private inner class FallbackContextImpl : PlaybackFallbackController.FallbackContext {
        // ===== 只读播放上下文（实时读 VM 字段） =====
        override val currentPlayInfo: PlayInfoModel? get() = this@VideoPlayerViewModel.currentPlayInfo
        override val currentCid: Long get() = this@VideoPlayerViewModel.currentCid
        override val currentAid: Long? get() = this@VideoPlayerViewModel.currentAid
        override val currentBvid: String? get() = this@VideoPlayerViewModel.currentBvid
        override val currentEpId: Long? get() = this@VideoPlayerViewModel.currentEpId
        override val currentSeasonId: Long? get() = this@VideoPlayerViewModel.currentSeasonId
        override val selectedQualityId: Int? get() = this@VideoPlayerViewModel.selectedQualityId
        override val selectedCodec: VideoCodecEnum? get() = this@VideoPlayerViewModel.selectedCodec
        override val requestedQualityId: Int? get() = this@VideoPlayerViewModel.requestedQualityId
        override val requestedCodec: VideoCodecEnum? get() = this@VideoPlayerViewModel.requestedCodec
        override val useDashPlayback: Boolean get() = this@VideoPlayerViewModel.useDashPlayback
        override val hardwareSupportedVideoCodecs: Set<VideoCodecEnum>
            get() = this@VideoPlayerViewModel.hardwareSupportedVideoCodecs
        override val activePlaybackIntentId: String get() = this@VideoPlayerViewModel.activePlaybackIntentId
        override val startupTraceId: String get() = this@VideoPlayerViewModel.currentStartupTraceId
        override val startupTraceStartElapsedMs: Long get() = this@VideoPlayerViewModel.currentStartupTraceStartElapsedMs

        // ===== 共享状态读（实时读 VM 字段，不缓存） =====
        override val dashSession: VideoPlaybackSession? get() = this@VideoPlayerViewModel.currentDashSession
        override val streamFallbackPlan: VideoPlayerStreamResolver.StreamFallbackPlan?
            get() = this@VideoPlayerViewModel.currentStreamFallbackPlan
        override val fallbackRouteIndex: Int get() = this@VideoPlayerViewModel.fallbackRouteIndex
        override val fallbackCdnIndex: Int get() = this@VideoPlayerViewModel.fallbackCdnIndex
        override val cdnStates: List<VideoPlayerCdnFailoverState>
            get() = this@VideoPlayerViewModel.currentCdnStates

        // ===== 共享状态写（提议新值，由 VM 主线程落地） =====
        override fun onDashSessionUpdated(session: VideoPlaybackSession?) {
            this@VideoPlayerViewModel.currentDashSession = session
        }

        override fun onStreamFallbackPlanUpdated(
            plan: VideoPlayerStreamResolver.StreamFallbackPlan?,
            routeIndex: Int,
            cdnIndex: Int
        ) {
            this@VideoPlayerViewModel.currentStreamFallbackPlan = plan
            this@VideoPlayerViewModel.fallbackRouteIndex = routeIndex
            this@VideoPlayerViewModel.fallbackCdnIndex = cdnIndex
        }

        override fun onCdnStatesUpdated(states: List<VideoPlayerCdnFailoverState>) {
            this@VideoPlayerViewModel.currentCdnStates = states
        }

        override fun isFirstFrameRendered(): Boolean = this@VideoPlayerViewModel.cdnSessionReadyRecorded

        // ===== VM 私有方法转发 =====
        override fun currentPlayRequestIdentity(): PlayRequestIdentity? =
            this@VideoPlayerViewModel.currentPlayRequestIdentity()

        override fun emitRiskControlTryLookBypass() {
            _riskControlTryLookBypass.value = true
        }

        // ===== UI/派发写 =====
        override fun emitPlaybackRequest(request: PlaybackRequest) {
            // 本回调仅 PlaybackFallbackController 换源时调用（加载主链 applyPreparedPlayback 直接
            // 赋值 _playbackRequest，不经此处）。fallback 派发的源（换CDN/切编码）是单 representation
            // 源而非多档 seamless MPD：必须同步失效 VM 目录/挂载标志/全局 target/复用缓存四处无缝
            // 状态——否则 selectVideoQuality 误判可无缝切换 → setTarget 后无人应用 → 切档静默失败；
            // warm reuse 也会把缓存里的过期目录恢复回来继续误导。
            if (this@VideoPlayerViewModel.currentSeamlessCatalog != null ||
                SeamlessQualitySelector.targetQn() > 0
            ) {
                AppLog.w(
                    "SeamlessQuality",
                    "seamless state dropped: fallback dispatched non-seamless source cid=${request.cid}"
                )
            }
            this@VideoPlayerViewModel.currentSeamlessCatalog = null
            this@VideoPlayerViewModel.currentSeamlessCodec = null
            this@VideoPlayerViewModel.seamlessSourceAttached = false
            SeamlessQualitySelector.clearTarget()
            invalidateCachedSeamlessCatalog(request.bvid, request.cid)
            _playbackRequest.value = request
            armFirstFrameWatchdog(request)
        }

        override fun setSelectedCodec(codec: VideoCodecEnum) {
            this@VideoPlayerViewModel.selectedCodec = codec
            _selectedVideoCodec.value = codec
        }

        override fun clearError() {
            _error.value = null
        }

        override fun reportError(message: String) {
            _error.value = message
        }

        // ===== 加载主链回调（转发到 VM 私有方法） =====
        override suspend fun requestPreparedPlayback(
            identity: PlayRequestIdentity,
            preferLastPlayTime: Boolean,
            replaceInPlace: Boolean,
            playbackPositionMs: Long,
            playWhenReady: Boolean,
            qualityCandidates: List<Int>
        ): PreparedPlayback? = this@VideoPlayerViewModel.requestPreparedPlayback(
            identity = identity,
            preferLastPlayTime = preferLastPlayTime,
            replaceInPlace = replaceInPlace,
            playbackPositionMs = playbackPositionMs,
            playWhenReady = playWhenReady,
            qualityCandidates = qualityCandidates
        )

        override fun applyPreparedPlayback(
            preparedPlayback: PreparedPlayback,
            resetFallbackAttempts: Boolean,
            countCurrentAttemptAsFallback: Boolean
        ) = this@VideoPlayerViewModel.applyPreparedPlayback(
            preparedPlayback = preparedPlayback,
            resetFallbackAttempts = resetFallbackAttempts,
            countCurrentAttemptAsFallback = countCurrentAttemptAsFallback
        )
    }

    private var requestedQualityId: Int? = null
    private var requestedAudioId: Int? = null
    private var requestedCodec: VideoCodecEnum? = null
    private var selectedQualityId: Int? = null
    private var selectedAudioId: Int? = null
    private var selectedCodec: VideoCodecEnum? = null
    private var pendingSeekPositionMs: Long = 0L
    private var pendingPlayWhenReady: Boolean = true
    private var didApplyLastPlayPosition = false
    private var launchStartEpisodeIndex: Int = -1
    private var activeRequestSession = com.mytvb.network.session.RequestSessionScope.capture()
    private var videoLoadGeneration: Long = 0L
    private var douyinWarmupJob: Job? = null

    private var currentStreamFallbackPlan: VideoPlayerStreamResolver.StreamFallbackPlan? = null
    private var fallbackRouteIndex: Int = 0
    private var fallbackCdnIndex: Int = 0
    // 当前激活播放使用的 CDN failover state（video + audio 各一个，最多 2 个）。
    // 卡顿时由 PlaybackFallbackController 通过 FallbackContext 读取并调 penalizeCurrentHost 降权。
    private var currentCdnStates: List<VideoPlayerCdnFailoverState> = emptyList()
    // 首帧看门狗：每次发布 PlaybackRequest 后 arm，READY/首帧/错误时 disarm；
    // 超时说明起播线路卡死（stall 检测不覆盖 BUFFERING 态），提前触发换线救援。
    private var firstFrameWatchdogJob: Job? = null
    // 武装时刻的起播位置快照：仅当宿主实时位置不可用（未挂 provider 或 player 未起播=0）时回退使用。
    private var armedWatchdogResumePositionMs: Long = 0L
    // 诊断与判因共用：宿主提供的实时播放状态快照，未挂或 player 已释放时返回 null。
    // 首帧看门狗到点时用其中的缓冲水位判断"起播慢是不是线路的锅"（数据够而首帧未出 =
    // 解码/初始化慢，换线无益）；rebuffer 日志用它带出实时缓冲水位与加载状态。
    internal var livePlaybackDiagProvider: (() -> PlaybackDiag?)? = null
    // 上次无缝切档（用户发起且实际生效）的时刻：切档会丢弃旧档队列只留 1.5s，其后的
    // BUFFERING 不是线路的锅，但三判据救援不区分原因。诊断日志据此算「距切档多久」。
    private var lastSeamlessSwitchAtElapsedMs = 0L
    // 本播放会话（当前 MediaSource）是否已记过 READY 健康分；同时用于区分起播与播放中途 rebuffer。
    private var cdnSessionReadyRecorded: Boolean = false
    private var preloadedPlayback: PreloadedPlayback? = null
    private var preloadingIdentity: PlayRequestIdentity? = null
    private var preloadJob: Job? = null
    private val continuationSessions = linkedMapOf<String, ContinuationPlaybackIntent>()
    private var activePlaybackIntentId: String = ""
    private var pendingContinuationIntentId: String? = null
    private var hasReachedFirstFrame: Boolean = false
    private var currentStartupTraceId: String = PlaybackStartupTrace.NO_TRACE
    private var currentStartupTraceStartElapsedMs: Long = 0L
    private var pendingPlayerExtrasCid: Long = 0L
    private var loadedPlayerExtrasCid: Long = 0L
    private val hardwareSupportedVideoCodecs: Set<VideoCodecEnum>
        get() = VideoCodecSupport.getHardwareSupportedCodecs()


    data class SavedPlayerSnapshot(
        val aid: Long,
        val bvid: String,
        val cid: Long,
        val epId: Long,
        val seasonId: Long,
        val episodeIndex: Int,
        val seekPositionMs: Long,
        val qualityId: Int,
        val audioQualityId: Int,
        val subtitleIndex: Int
    )

    fun savePlayerSnapshot() {
        val aid = currentAid ?: 0L
        val bvid = currentBvid.orEmpty()
        val cid = currentCid
        if (cid <= 0L && aid <= 0L && bvid.isBlank()) return
        val positionMs = _currentPosition.value.coerceAtLeast(0L)
            .takeIf { it > 0L } ?: pendingSeekPositionMs.coerceAtLeast(0L)
        if (bvid.isNotBlank() && cid > 0L && positionMs > 0L) {
            VideoPlayerPlayInfoCache.updateLastPlayPosition(bvid, cid, positionMs, cid)
        }
        savedStateHandle[SAVED_AID] = aid
        savedStateHandle[SAVED_BVID] = bvid
        savedStateHandle[SAVED_CID] = cid
        savedStateHandle[SAVED_EP_ID] = currentEpId ?: 0L
        savedStateHandle[SAVED_SEASON_ID] = currentSeasonId ?: 0L
        savedStateHandle[SAVED_EPISODE_INDEX] = _selectedEpisodeIndex.value
        savedStateHandle[SAVED_SEEK_POSITION_MS] = pendingSeekPositionMs.coerceAtLeast(0L)
        savedStateHandle[SAVED_QUALITY_ID] = requestedQualityId ?: selectedQualityId ?: 0
        savedStateHandle[SAVED_AUDIO_QUALITY_ID] = requestedAudioId ?: selectedAudioId ?: 0
        subtitleController.persistSelection()
    }

    fun consumeSavedSnapshot(): SavedPlayerSnapshot? {
        val aid = savedStateHandle.remove<Long>(SAVED_AID) ?: return null
        val bvid = savedStateHandle.remove<String>(SAVED_BVID).orEmpty()
        val cid = savedStateHandle.remove<Long>(SAVED_CID) ?: 0L
        if (cid <= 0L && aid <= 0L && bvid.isBlank()) return null
        val epId = savedStateHandle.remove<Long>(SAVED_EP_ID) ?: 0L
        val seasonId = savedStateHandle.remove<Long>(SAVED_SEASON_ID) ?: 0L
        val episodeIndex = savedStateHandle.remove<Int>(SAVED_EPISODE_INDEX) ?: 0
        val seekPositionMs = savedStateHandle.remove<Long>(SAVED_SEEK_POSITION_MS) ?: 0L
        val qualityId = savedStateHandle.remove<Int>(SAVED_QUALITY_ID) ?: 0
        val audioQualityId = savedStateHandle.remove<Int>(SAVED_AUDIO_QUALITY_ID) ?: 0
        val subtitleIndex = subtitleController.consumePersistedSelection()
        return SavedPlayerSnapshot(
            aid = aid,
            bvid = bvid,
            cid = cid,
            epId = epId,
            seasonId = seasonId,
            episodeIndex = episodeIndex,
            seekPositionMs = seekPositionMs,
            qualityId = qualityId,
            audioQualityId = audioQualityId,
            subtitleIndex = subtitleIndex
        )
    }

    /**
     * 启动「N人正在看」观察者（幂等）。
     *
     * 每秒检查一次当前 (bvid, cid)：变化时立即拉取（换视频/切集），同一视频播放期间
     * 每 [ONLINE_WATCHING_REFRESH_MS] 刷新一次。任何失败静默处理，绝不影响播放。
     */
    private fun ensureOnlineWatchingObserver() {
        if (onlineWatchingObserverStarted) return
        onlineWatchingObserverStarted = true
        viewModelScope.launch {
            var lastKey: String? = null
            var lastFetchMs = 0L
            while (isActive) {
                val bvid = currentBvid
                val cid = currentCid
                // 「显示观看人数」关闭时不显示：清空并跳过拉取（读内存缓存单键，设置变更即时感知）。
                val watchingEnabled =
                    appSettings.getCachedString(PlayerSettingsStore.KEY_SHOW_ONLINE_WATCHING) != "关"
                // 番剧/影视分集优先取自 pgc/web/season/section（不下发 bvid），入口 bvid 恒空；
                // 与空降助手同款 aid 本地换算兜底（见 prepareDeferredSponsorLoad），否则全程不拉取。
                val effectiveBvid = bvid?.takeIf { it.isNotBlank() }
                    ?: currentAid?.takeIf { it > 0L }?.let { AvToBv.convert(it) }
                if (effectiveBvid == null || cid <= 0L || !watchingEnabled) {
                    if (lastKey != null) {
                        lastKey = null
                        _onlineWatching.value = null
                    }
                } else {
                    val key = "$effectiveBvid#$cid"
                    val now = SystemClock.elapsedRealtime()
                    if (key != lastKey) {
                        lastKey = key
                        _onlineWatching.value = null
                        lastFetchMs = now
                        fetchOnlineWatching(effectiveBvid, cid)
                    } else if (now - lastFetchMs >= ONLINE_WATCHING_REFRESH_MS) {
                        lastFetchMs = now
                        fetchOnlineWatching(effectiveBvid, cid)
                    }
                }
                delay(ONLINE_WATCHING_TICK_MS)
            }
        }
    }

    private suspend fun fetchOnlineWatching(bvid: String, cid: Long) {
        catchingRequest { apiService.getOnlineTotal(bvid = bvid, cid = cid) }
            .onSuccess { response ->
                val text = if (response.isSuccess) response.data?.displayText() else null
                _onlineWatching.value = text
                AppLog.i(TAG, "online_watching fetch bvid=$bvid cid=$cid code=${response.code} text=$text")
            }
            .onFailure { throwable ->
                AppLog.i(TAG, "online_watching fetch failed bvid=$bvid cid=$cid err=${throwable.message}")
            }
    }

    fun loadVideoInfo(
        aid: Long? = null,
        bvid: String? = null,
        cid: Long = 0L,
        seasonId: Long = 0L,
        epId: Long = 0L,
        seekPositionMs: Long = 0L,
        startEpisodeIndex: Int = -1,
        preferredQualityId: Int = 0,
        preferredAudioQualityId: Int = 0,
        startupTraceId: String = PlaybackStartupTrace.NO_TRACE,
        startupTraceStartElapsedMs: Long = 0L,
        isSteinsGate: Boolean = false,
        preferLastPlayTime: Boolean? = null,
        playbackIntentId: String = UUID.randomUUID().toString()
    ) {
        ensureOnlineWatchingObserver()
        startPlayback(
            PlaybackStartIntent(
                id = playbackIntentId,
                source = if (playbackIntentId == pendingContinuationIntentId) {
                    PlaybackStartSource.CONTINUATION
                } else {
                    PlaybackStartSource.NORMAL
                },
                aid = aid,
                bvid = bvid,
                cid = cid,
                seasonId = seasonId,
                epId = epId,
                seekPositionMs = seekPositionMs,
                startEpisodeIndex = startEpisodeIndex,
                preferredQualityId = preferredQualityId,
                preferredAudioQualityId = preferredAudioQualityId,
                startupTraceId = startupTraceId,
                startupTraceStartElapsedMs = startupTraceStartElapsedMs,
                isSteinsGate = isSteinsGate,
                preferLastPlayTime = preferLastPlayTime
            )
        )
    }

    private fun startPlayback(startIntent: PlaybackStartIntent) {
        val aid = startIntent.aid
        val bvid = startIntent.bvid
        val cid = startIntent.cid
        val seasonId = startIntent.seasonId
        val epId = startIntent.epId
        val seekPositionMs = startIntent.seekPositionMs
        val startEpisodeIndex = startIntent.startEpisodeIndex
        val preferredQualityId = startIntent.preferredQualityId
        val preferredAudioQualityId = startIntent.preferredAudioQualityId
        val startupTraceId = startIntent.startupTraceId
        val startupTraceStartElapsedMs = startIntent.startupTraceStartElapsedMs
        val isSteinsGate = startIntent.isSteinsGate
        val preferLastPlayTime = startIntent.preferLastPlayTime

        activePlaybackIntentId = startIntent.id
        currentStartupTraceId = startupTraceId
        currentStartupTraceStartElapsedMs = startupTraceStartElapsedMs
        danmakuController.resetStartupTraceState()
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "playback_intent_created",
            message = "id=${startIntent.id} source=${startIntent.source} aid=${aid ?: 0L} " +
                "bvid=${bvid.orEmpty()} cid=$cid epId=$epId seasonId=$seasonId seek=$seekPositionMs"
        )
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "load_video_info",
            message = "intentId=${startIntent.id} aid=${aid ?: 0L} bvid=${bvid.orEmpty()} cid=$cid epId=$epId seasonId=$seasonId"
        )
        currentSettings = PlayerSettingsStore.load(appContext)
        currentAid = aid?.takeIf { it > 0L }
        currentBvid = bvid?.takeIf { it.isNotBlank() }
        currentCid = cid
        currentSeasonId = seasonId.takeIf { it > 0L }
        currentEpId = epId.takeIf { it > 0L }
        currentSeasonType = 0
        pendingSeekPositionMs = seekPositionMs.coerceAtLeast(0L)
        pendingPlayWhenReady = true
        // 新会话入口立刻清展示进度：换源完成前池里的 player 还挂着上个视频的源，
        // 常驻细进度条/章节条若继续用旧 position+duration 会先闪一帧上个视频的进度，
        // 直到新源挂载才跳正。宿主 UI 由 currentPosition/duration collector 同步刷新。
        resetPlaybackProgress()
        launchStartEpisodeIndex = startEpisodeIndex
        activeRequestSession = com.mytvb.network.session.RequestSessionScope.capture()
        val loadGeneration = ++videoLoadGeneration
        // 先清理上一条播放的预加载，再启动当前视频弹幕预热；否则后续初始化会把刚启动的弹幕预热取消掉。
        clearPreloadedPlaybackIfDifferent(currentPlayRequestIdentity(), cancelJob = true)
        viewModelScope.launch {
            catchingRequest { playInfoGateway.warmupWbiKeys() }
        }

        // 入口只预取弹幕 view 元数据；分片解析放到首帧后，避免与解码起播抢 CPU。
        if (cid > 0L && (aid ?: 0L) > 0L) {
            danmakuController.preloadView(cid = cid, aid = aid ?: 0L, loadGeneration = loadGeneration)
        }

        prepareDeferredSponsorLoad(
            bvid = bvid,
            cid = cid,
            loadGeneration = loadGeneration
        )

        viewModelScope.launch {
            _isLoading.value = true
            currentPlayInfo = null
            currentGraphVersion = 0L
            AppLog.i(TAG, "subtitle_trace reset_by_loadVideoInfo cid=$currentCid bvid=$currentBvid")
            loadedPlayerExtrasCid = 0L
            pendingPlayerExtrasCid = 0L
            requestedQualityId = preferredQualityId.takeIf { it > 0 } ?: currentSettings.defaultVideoQualityId
            requestedAudioId = preferredAudioQualityId.takeIf { it > 0 } ?: currentSettings.defaultAudioQualityId
            requestedCodec = currentSettings.defaultVideoCodec
            AppLog.i(TAG, "playback prefs: quality=$requestedQualityId audio=$requestedAudioId codec=$requestedCodec")
            selectedQualityId = null
            selectedAudioId = null
            selectedCodec = null
            didApplyLastPlayPosition = pendingSeekPositionMs > 0L
            heartbeatReporter.clear()
            fallbackController.reset()
            // 自动连播倒计时已经准备好的同一目标不能在入口重置时被清掉，否则会退回冷启动链路。
            clearPreloadedPlaybackIfDifferent(currentPlayRequestIdentity(), cancelJob = false)
            hasReachedFirstFrame = false
            currentDashSession = null
            subtitleController.resetForNewVideo(
                mode = currentSettings.subtitleDefaultMode,
                preferredLan = currentSettings.subtitlePreferredLan
            )
            danmakuController.clear()
            sponsorLoadJob?.cancel()
            sponsorBlockUseCase.reset()
            resetOfficialClips()
            _sponsorSkipState.value = SponsorSkipUiState.Hidden
            _sponsorSegments.value = emptyList()
            _viewPoints.value = emptyList()
            danmakuController.resetDmMask()
            _interactionModel.value = null
            _interactionHiddenVars.value = null
            interactionEngine.reset()
            interactionRepository.clearCache()
            interactionProgressRestored = false
            interactionLoadingEdgeId = -1L
            isSteinsGateVideo = isSteinsGate
            _videoSnapshot.value = null
            _error.value = null
            _qualities.value = emptyList()
            _selectedQuality.value = null
            _audioQualities.value = emptyList()
            _selectedAudioQuality.value = null
            _videoCodecs.value = emptyList()
            _selectedVideoCodec.value = null
            try {
                val effectivePreferLastPlayTime = preferLastPlayTime ?:
                    (currentSettings.resumeMode != ResumePlaybackMode.OFF)
                if (isPgcPlayback()) {
                    loadPgcVideoInfo(
                        preferLastPlayTime = effectivePreferLastPlayTime,
                        loadGeneration = loadGeneration
                    )
                    return@launch
                }
                loadUgcVideoInfo(
                    preferLastPlayTime = effectivePreferLastPlayTime,
                    loadGeneration = loadGeneration
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "loadVideoInfo exception: ${e.message}", e)
                _error.value = e.message ?: appContext.getString(R.string.player_error_init_failed)
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun playPrevious(): PlayableEpisode? {
        val episodes = _episodes.value
        val targetIndex = _selectedEpisodeIndex.value - 1
        if (targetIndex in episodes.indices) {
            return playEpisode(targetIndex)
        }
        return null
    }

    fun hasPreviousEpisode(): Boolean {
        val previousIndex = _selectedEpisodeIndex.value - 1
        return previousIndex in _episodes.value.indices
    }

    fun playNext(preferLastPlayTime: Boolean = true): PlayableEpisode? {
        val episodes = _episodes.value
        val targetIndex = _selectedEpisodeIndex.value + 1
        if (targetIndex in episodes.indices) {
            return playEpisode(targetIndex, preferLastPlayTime = preferLastPlayTime)
        }
        return null
    }

    fun hasNextEpisode(): Boolean {
        val episodes = _episodes.value
        val nextIndex = _selectedEpisodeIndex.value + 1
        return nextIndex in episodes.indices
    }

    fun getNextEpisode(): PlayableEpisode? {
        val nextIndex = _selectedEpisodeIndex.value + 1
        return _episodes.value.getOrNull(nextIndex)
    }

    /**
     * 播放选集目录里的第 [index] 集。
     * 返回实际切换目标（供宿主登记 currentVideo，见 PlayerSessionCoordinator.updateCurrentEpisode）；
     * index 非法或无法切换时返回 null。
     */
    fun playEpisode(index: Int, preferLastPlayTime: Boolean = true): PlayableEpisode? {
        val episode = _episodes.value.getOrNull(index) ?: return null
        // [诊断] issue#112：切集入口快照——记录切集前 pendingSeek/VM 会话身份与 player 实际挂载身份
        AppLog.i(
            TAG,
                "episode_switch_enter index=$index cid=${episode.cid} bvid=${episode.bvid} aid=${episode.aid} " +
                "preferLast=$preferLastPlayTime pendingSeek=${pendingSeekPositionMs}ms " +
                "vmCid=$currentCid vmBvid=$currentBvid attached=${PlayerInstancePool.attachedSourceKeyDescription()}"
        )
        // 同一集重复点选：就地重走 loadPlayUrl 会经 resetForPlaybackStart 清空弹幕引擎，
        // 而 applyPreparedPlayback 的弹幕重载门控按 cid 去重（cid 未变不重发），弹幕会
        // 永久消失。直接短路返回，宿主重复登记同一集幂等。
        if (episode.cid != 0L && episode.cid == currentCid && (episode.bvid.isBlank() || episode.bvid == currentBvid)) {
            AppLog.i(TAG, "episode_switch_skip index=$index cid=${episode.cid} reason=same_episode")
            return episode
        }
        reportPlaybackHeartbeat(force = true)
        savePlayerSnapshot()
        val targetBvid = episode.bvid.takeIf { it.isNotBlank() }
        val targetSeasonId = episode.seasonId.takeIf { it > 0L }
        val targetEpId = episode.epId.takeIf { it > 0L }
        if (
            isPgcPlayback() &&
            targetSeasonId != null &&
            currentSeasonId != null &&
            targetSeasonId != currentSeasonId
        ) {
            loadVideoInfo(
                aid = episode.aid,
                bvid = targetBvid,
                cid = episode.cid,
                seasonId = targetSeasonId,
                epId = targetEpId ?: 0L,
                preferLastPlayTime = preferLastPlayTime
            )
            return episode
        }
        if (
            !isPgcPlayback() &&
            targetBvid != null &&
            targetBvid != currentBvid
        ) {
            loadVideoInfo(
                aid = episode.aid,
                bvid = targetBvid,
                cid = episode.cid,
                preferLastPlayTime = preferLastPlayTime
            )
            return episode
        }
        _selectedEpisodeIndex.value = index
        pendingSeekPositionMs = 0L
        pendingPlayWhenReady = true
        // 就地切集同一套：新集换源前 player 仍挂旧集，常驻进度条先用旧集 position 画比例
        // 会「先显示上一集进度再跳正」，入口处先清零。
        resetPlaybackProgress()
        didApplyLastPlayPosition = false
        currentCid = episode.cid
        currentAid = episode.aid.takeIf { it > 0 } ?: currentAid
        // PGC 各集 bvid 互不相同：本集条目缺 bvid 时不能继承上一集（旧稿件号配新集 cid，
        // 会让连播预载与切集的 identity 永远不相等、预载被丢弃重来）。UGC 同稿件分 P
        // 共用同一 bvid，仍沿用当前值。
        currentBvid = episode.bvid.takeIf { it.isNotBlank() }
            ?: if (isPgcPlayback()) null else currentBvid.orEmpty()
        currentSeasonId = targetSeasonId ?: currentSeasonId
        currentEpId = targetEpId ?: currentEpId
        subtitleController.resetSession()
        AppLog.i(TAG, "subtitle_trace reset_by_selectEpisode cid=$currentCid bvid=$currentBvid")
        _interactionModel.value = null
        _interactionHiddenVars.value = null
        interactionEngine.reset()
        interactionRepository.clearCache()
        interactionProgressRestored = false
        interactionLoadingEdgeId = -1L
        danmakuController.markDmMaskIdle()
        // 就地切集（同季番剧/同bvid分P）不走 loadVideoInfo 的会话重置段：空降助手若不按
        // 新集重新准备，片段永远停留在入口那一次（番剧入口 bvid 常为空，等于整季无数据）；
        // 旧集片段残留还会按新集时间轴误触发跳过。generation 未递增仍为当前有效值。
        sponsorLoadJob?.cancel()
        sponsorBlockUseCase.reset()
        resetOfficialClips()
        _sponsorSkipState.value = SponsorSkipUiState.Hidden
        _sponsorSegments.value = emptyList()
        _viewPoints.value = emptyList()
        prepareDeferredSponsorLoad(
            bvid = currentBvid,
            cid = currentCid,
            loadGeneration = videoLoadGeneration
        )
        _videoSnapshot.value = null
        _error.value = null
        clearPreloadedPlaybackIfDifferent(currentPlayRequestIdentity(), cancelJob = false)
        loadPlayUrl(preferLastPlayTime = preferLastPlayTime)
        return episode
    }

    fun playRelatedVideo(video: VideoModel, preferLastPlayTime: Boolean = true) {
        val targetAid = video.aid.takeIf { it > 0L } ?: currentAid
        // 目标 bvid 只取条目自带值，不回退 currentBvid：APP 端推荐流条目 bvid 有意留空，
        // 回退会把「下一个视频」的 detail 定位到「上一个视频」的稿件上（bvid 优先于 aid），
        // 上下滑永远切到同一个稿件（issue#164）；bvid 留空走 view?aid= 解析链取真实稿件
        val targetBvid = video.bvid.takeIf { it.isNotBlank() }
        val targetSeasonId = video.playbackSeasonId.takeIf { it > 0L }
        val targetEpId = video.playbackEpId.takeIf { it > 0L }
        if (targetAid == null && targetBvid.isNullOrBlank() && targetEpId == null && targetSeasonId == null) {
            _error.value = appContext.getString(R.string.player_error_related_missing_id)
            return
        }
        reportPlaybackHeartbeat(force = true)
        val targetIdentity = PlayRequestIdentity(
            aid = targetAid,
            bvid = targetBvid?.takeIf { it.isNotBlank() },
            cid = video.cid,
            epId = targetEpId
        )
        clearPreloadedPlaybackIfDifferent(targetIdentity, cancelJob = false)
        loadVideoInfo(
            aid = targetAid,
            bvid = targetBvid,
            cid = video.cid,
            seasonId = targetSeasonId ?: 0L,
            epId = targetEpId ?: 0L,
            preferLastPlayTime = preferLastPlayTime,
            playbackIntentId = "douyin:${UUID.randomUUID()}"
        )
    }

    fun playInteractionChoice(cid: Long, edgeId: Long) {
        if (cid <= 0L) return
        AppLog.d(TAG, "playInteractionChoice: cid=$cid, edgeId=$edgeId")
        reportPlaybackHeartbeat(force = true)
        currentCid = cid
        pendingSeekPositionMs = 0L
        pendingPlayWhenReady = true
        // 换剧情节点等同换源：旧节点进度不能在常驻条上先画一帧。
        resetPlaybackProgress()
        didApplyLastPlayPosition = false
        currentSeasonId = null
        currentEpId = null
        currentSeasonType = 0
        subtitleController.resetSession()
        danmakuController.markDmMaskIdle()
        // 切剧情节点换 cid：旧节点空降片段按新节点时间轴会误触发跳过，须重置后按新 cid 重新准备。
        sponsorLoadJob?.cancel()
        sponsorBlockUseCase.reset()
        resetOfficialClips()
        _sponsorSkipState.value = SponsorSkipUiState.Hidden
        _sponsorSegments.value = emptyList()
        _viewPoints.value = emptyList()
        prepareDeferredSponsorLoad(
            bvid = currentBvid,
            cid = currentCid,
            loadGeneration = videoLoadGeneration
        )
        clearPreloadedPlaybackIfDifferent(currentPlayRequestIdentity(), cancelJob = false)
        loadPlayUrl(preferLastPlayTime = false)
        loadInteractionInfo(edgeId)
        AppLog.i(TAG, "subtitle_trace reset_by_playInteractionChoice cid=$currentCid bvid=$currentBvid")
        loadVideoSnapshot()
    }

    fun selectVideoQuality(
        quality: VideoQuality,
        currentPositionMs: Long,
        playWhenReady: Boolean
    ) {
        requestedQualityId = quality.id
        _selectedQuality.value = quality
        savePlayerSnapshot()
        warnHdrUnsupportedIfNecessary(quality.id)
        // 无缝切换：当前挂的是多清晰度 DASH MPD 且目标档在同编码下可用时，
        // 只改 TrackSelection 目标并丢弃旧档缓冲，不重建 MediaSource、不黑屏不重seek。
        val catalog = currentSeamlessCatalog
        val codec = currentSeamlessCodec
        // 双闸门：目录非空且源真实挂载（seamlessSourceAttached，fallback 换源会同步置 false）。
        // 缺任一条件都走下方重建路径——宁可短暂黑屏重 seek，也不能 setTarget 后无人应用静默吞掉切换。
        if (catalog != null && codec != null && seamlessSourceAttached && catalog.hasTrack(quality.id, codec)) {
            capturePlaybackSnapshot(currentPositionMs, playWhenReady)
            SeamlessQualitySelector.setTarget(quality.id, codec.id)
            lastSeamlessSwitchAtElapsedMs = SystemClock.elapsedRealtime()
            currentDashSession = currentDashSession?.copy(actualQualityId = quality.id)
            // 回写复用缓存快照档位：否则快速重进会恢复起播档而非用户刚选的档。
            updateCachedSelectionQuality(currentBvid, currentCid, quality.id)
            AppLog.i(
                TAG,
                "seamless quality switch qn=${quality.id} codec=${codec.id} " +
                    "pos=${currentPositionMs}ms available=${catalog.qualityIds}"
            )
            return
        }
        capturePlaybackSnapshot(currentPositionMs, playWhenReady)
        loadPlayUrl(preferLastPlayTime = false, replaceInPlace = true)
    }

    /**
     * HDR/杜比档位选择前的能力提示：解码器与显示 HDR 能力任一缺失时告知用户，
     * 避免选了杜比视界/HDR 后静默降级或播放失败被误认为「激活不了」。不阻断切换。
     */
    private fun warnHdrUnsupportedIfNecessary(qualityId: Int) {
        val isDolbyVisionTrack = VideoCodecSupport.isDolbyVisionTrack(qualityId, mimeType = null, codecs = null)
        val unsupportedNameRes = when {
            isDolbyVisionTrack -> if (VideoCodecSupport.isDolbyVisionSupported(appContext)) 0 else R.string.setting_quality_dolby_vision
            qualityId == 125 || qualityId == 129 -> if (VideoCodecSupport.isHdrSupported(appContext)) 0 else R.string.quality_hdr
            else -> 0
        }
        if (isDolbyVisionTrack) {
            // DV 档选择必打一条识别日志：真机排查「电视不进杜比视界模式」时据此
            // 区分「设备无 DV 解码器（含厂商别名）」与「解码器在但管线未点亮」。
            AppLog.i(
                TAG,
                "dolby vision track selected: qn=$qualityId deviceSupported=${VideoCodecSupport.isDolbyVisionSupported(appContext)}"
            )
        }
        if (unsupportedNameRes != 0) {
            val name = appContext.getString(unsupportedNameRes)
            AppToast.show(appContext, appContext.getString(R.string.player_hdr_unsupported_hint, name))
            AppLog.w(TAG, "hdr capability check failed: qn=$qualityId, may fail or fall back")
        }
    }

    /**
     * 渲染器层真实生效的视频轨回读（来自 onVideoInputFormatChanged 解析 Representation id）。
     * 初始挂载或目标档不可用时实际档可能与期望不一致，以实际为准纠正 UI 选择态与心跳档位。
     */
    fun onSeamlessVideoTrackChanged(qn: Int, codecid: Int) {
        if (currentSeamlessCatalog == null) return
        val codec = VideoCodecEnum.fromId(codecid)
        currentSeamlessCodec = codec
        // 诊断：实际生效的档位回调（初始挂载与切档都会到这），刷新切档时刻
        lastSeamlessSwitchAtElapsedMs = SystemClock.elapsedRealtime()
        if (qn > 0) {
            currentDashSession = currentDashSession?.copy(actualQualityId = qn, actualCodec = codec)
            val selected = _selectedQuality.value
            if (selected?.id != qn) {
                val actual = VideoQuality.fromId(qn)
                if (actual.id == qn) {
                    _selectedQuality.value = actual
                    requestedQualityId = qn
                    AppLog.i(TAG, "seamless actual track qn=$qn codec=$codec corrected from=${selected?.id}")
                }
            }
        }
    }

    fun selectAudioQuality(
        quality: AudioQuality,
        currentPositionMs: Long,
        playWhenReady: Boolean
    ) {
        AppLog.i(TAG, "selectAudioQuality: id=${quality.id} name=${quality.name} bandwidth=${quality.bandwidth} codecId=${quality.codecId}")
        // 无声预检：本机无 AC-3 解码器时切杜比全景声只会静默无声（media3 跳轨不报错），
        // 提前拦截并保持当前有声轨，避免用户误以为播放故障。
        if (quality.id == AudioQuality.AUDIO_DOLBY.id && !VideoCodecSupport.isDolbyAtmosTrackPlayable()) {
            AppLog.w(TAG, "dolby atmos audio blocked: no ac3/eac3 decoder on device, keep current track")
            AppToast.show(
                appContext,
                appContext.getString(
                    R.string.player_audio_track_silent_hint,
                    quality.displayName(appContext)
                )
            )
            return
        }
        requestedAudioId = quality.id
        _selectedAudioQuality.value = quality
        savePlayerSnapshot()
        capturePlaybackSnapshot(currentPositionMs, playWhenReady)
        rebuildPlayback()
    }

    fun selectVideoCodec(
        codec: VideoCodecEnum,
        currentPositionMs: Long,
        playWhenReady: Boolean
    ) {
        requestedCodec = codec
        _selectedVideoCodec.value = codec
        capturePlaybackSnapshot(currentPositionMs, playWhenReady)
        rebuildPlayback()
    }

    /**
     * 切换解码方式（硬解优先 / 软解）并带位置重建播放。
     *
     * 已打开的解码器不会中途更换，重建后 player 重新 prepare 会经
     * VideoCodecSupport.videoCodecSelector 重新选择解码器（带当前位置续播）。
     */
    fun setSoftwareDecoderEnabled(
        enabled: Boolean,
        currentPositionMs: Long,
        playWhenReady: Boolean
    ) {
        PlayerSettingsStore.saveSoftwareDecoderEnabled(enabled)
        _softwareDecoderEnabled.value = enabled
        AppLog.i(TAG, "software_decoder_switch enabled=$enabled pos=${currentPositionMs}ms")
        capturePlaybackSnapshot(currentPositionMs, playWhenReady)
        rebuildPlayback()
    }

    fun onSoftwareVideoDecoderDetected(
        decoderName: String,
        currentPositionMs: Long,
        playWhenReady: Boolean
    ) {
        // 仅记录诊断信息，不主动降级画质。卡顿与否交给用户自行判断并手动切换画质，
        // 避免设备支持硬解却被一次误判永久封顶到 720P 的问题。
        val currentQualityId = selectedQualityId ?: requestedQualityId ?: currentPlayInfo?.quality ?: 0
        AppLog.w(
            TAG,
            "software decoder detected (no auto-downgrade): decoder=$decoderName " +
                "quality=$currentQualityId codec=${selectedCodec ?: requestedCodec} " +
                "pos=${currentPositionMs}ms playWhenReady=$playWhenReady"
        )
    }



    /**
     * 写入播放进度。
     *
     * @return true 表示进度属于当前会话并已写入；false 表示被播放器挂载源归属校验丢弃
     *         （换源完成前旧源还在播，这条位置属于上一个视频）。宿主据此决定是否刷新
     *         常驻进度条，否则新视频打开瞬间会先画出上个视频的进度。
     */
    fun updatePlaybackPosition(
        positionMs: Long,
        durationMs: Long,
        publishProgressState: Boolean = true
    ): Boolean {
        // 跨视频进度隔离：复用的 player 实例在换源前可能还挂着上一个视频的源与位置
        // （softDetach 只 stop 不清 position）。VM 会话 cid 与 player 实际挂载 cid 不
        // 一致时，这里的 positionMs 属于上一个视频——写入会污染 pendingSeekPositionMs
        // （新视频起播被续播到上个视频的退出位置）与 _currentPosition（心跳把假进度
        // 错报给新视频，污染服务端历史）。cid 尚未确定（detail 未返回）时同样丢弃。
        if (!PlayerInstancePool.isAttachedCid(currentCid)) {
            // 排障锚点：常驻进度条排查「先显示上个视频进度」时看这条——只要换源窗口内
            // 出现 stale_source，就说明 player 还挂着旧源，UI 不应采纳该 position。
            if (publishProgressState) {
                AppLog.d(
                    TAG,
                    "playback_progress_dropped stale_source cid=$currentCid pos=${positionMs}ms " +
                        "dur=${durationMs}ms attached=${PlayerInstancePool.attachedSourceKeyDescription()}"
                )
            }
            return false
        }
        val sanitizedPositionMs = positionMs.coerceAtLeast(0L)
        val sanitizedDurationMs = durationMs.takeIf { it > 0L } ?: 0L
        if (!sponsorSkipPending) {
            pendingSeekPositionMs = sanitizedPositionMs
        }
        if (publishProgressState) {
            if (_currentPosition.value != sanitizedPositionMs) {
                _currentPosition.value = sanitizedPositionMs
            }
            if (_duration.value != sanitizedDurationMs) {
                _duration.value = sanitizedDurationMs
            }
        }
        subtitleController.updateSubtitleText(sanitizedPositionMs)
        checkSponsorBlock(sanitizedPositionMs)
        // 弹幕分段同步：检测 seek 跳变并补齐目标位置弹幕，同时更新 lastSync 和加载分段。
        // 整体由 controller 封装，pendingSeekPositionMs 已在上方写入。
        danmakuController.onPositionChanged(sanitizedPositionMs)
        return true
    }

    fun setLoading(loading: Boolean) {
        _isLoading.value = loading
    }

    fun resetPlaybackProgress() {
        _currentPosition.value = 0L
        _duration.value = 0L
    }

    fun setErrorMessage(message: String?) {
        _error.value = message
    }

    fun prepareContinuation(intent: ContinuationPlaybackIntent?): ContinuationSession? {
        if (intent == null) {
            clearPendingContinuation()
            return null
        }
        val identity = intent.target.toPlayRequestIdentity() ?: run {
            AppLog.w(TAG, "continuation_created_failed id=${intent.id} mode=${intent.mode} reason=invalid_identity")
            return null
        }
        continuationSessions[intent.id] = intent
        while (continuationSessions.size > 2) {
            continuationSessions.remove(continuationSessions.keys.first())
        }
        AppLog.i(
            TAG,
            "continuation_created id=${intent.id} mode=${intent.mode} kind=${intent.kind} " +
                "cid=${identity.cid} epId=${identity.epId ?: 0L} preferLastPlayTime=${intent.preferLastPlayTime}"
        )
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "continuation_created",
            message = "id=${intent.id} mode=${intent.mode} kind=${intent.kind} cid=${identity.cid} epId=${identity.epId ?: 0L}"
        )
        preloadPlayback(intent.target, continuationIntentId = intent.id)
        return ContinuationSession(id = intent.id, intent = intent)
    }

    /**
     * 播完重新分发时复用片尾提前创建的同目标延续会话：提前弹的连播卡按 session id
     * 幂等续接倒计时，若按新 intent 重开 session（id 是随机 UUID）会导致倒计时清零重数，
     * 片尾提前量失效。目标或模式已变（如推荐池刷新/设置变更）则返回 null 走正常新建。
     */
    fun findReusableContinuationSession(
        mode: AfterPlayMode,
        target: PlaybackPreloadTarget
    ): ContinuationSession? {
        val identity = target.toPlayRequestIdentity() ?: return null
        return continuationSessions.values.firstOrNull { entry ->
            entry.mode == mode && entry.target.toPlayRequestIdentity() == identity
        }?.let { ContinuationSession(id = it.id, intent = it) }
    }

    fun clearPendingContinuation() {
        continuationSessions.clear()
        pendingContinuationIntentId = null
        clearPreloadedPlayback(cancelJob = true)
        AppLog.i(TAG, "continuation_cleared")
    }

    /**
     * 执行连播切换。返回值=实际切到的目标视频（intent.video），供宿主登记
     * sessionCoordinator.updateCurrentVideo——连播链路不经过手动切换的登记点，
     * 缺了这步 detail 回调会以旧视频为 base 合并，评论区等仍指向上一个视频。
     */
    fun playContinuation(sessionId: String): VideoModel? {
        val intent = continuationSessions.remove(sessionId) ?: run {
            AppLog.w(TAG, "continuation_play_missing id=$sessionId")
            return null
        }
        continuationSessions.clear()
        val identity = intent.target.toPlayRequestIdentity() ?: run {
            _error.value = appContext.getString(R.string.player_error_continuation_missing_id)
            AppLog.w(TAG, "continuation_play_failed id=$sessionId reason=invalid_identity")
            return null
        }
        activePlaybackIntentId = intent.id
        pendingContinuationIntentId = intent.id
        val hasReadyPreload = preloadedPlayback?.preparedPlayback?.identity == identity
        val hasRunningPreload = preloadingIdentity == identity
        AppLog.i(
            TAG,
            "continuation_play id=${intent.id} mode=${intent.mode} kind=${intent.kind} " +
                "cid=${identity.cid} epId=${identity.epId ?: 0L} readyPreload=$hasReadyPreload runningPreload=$hasRunningPreload"
        )
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "continuation_play",
            message = "id=${intent.id} cid=${identity.cid} readyPreload=$hasReadyPreload runningPreload=$hasRunningPreload"
        )
        playContinuationIntent(intent, identity)
        return intent.video
    }

    private fun playContinuationIntent(
        intent: ContinuationPlaybackIntent,
        identity: PlayRequestIdentity
    ) {
        // 优先按原分集下标播放；如果列表已刷新导致下标不可信，则退回到 intent 里的精确身份。
        val episodeIndex = intent.episodeIndex
        val episode = episodeIndex?.let { _episodes.value.getOrNull(it) }
        if (episode != null && episode.matches(identity)) {
            playEpisode(episodeIndex, preferLastPlayTime = intent.preferLastPlayTime)
            return
        }

        reportPlaybackHeartbeat(force = true)
        savePlayerSnapshot()
        loadVideoInfo(
            aid = identity.aid,
            bvid = identity.bvid,
            cid = identity.cid,
            seasonId = intent.target.seasonId ?: 0L,
            epId = identity.epId ?: 0L,
            seekPositionMs = intent.startPositionMs,
            preferLastPlayTime = intent.preferLastPlayTime,
            playbackIntentId = intent.id
        )
    }

    private fun PlayableEpisode.matches(identity: PlayRequestIdentity): Boolean {
        return cid == identity.cid &&
            (identity.epId == null || epId == identity.epId) &&
            (identity.bvid.isNullOrBlank() || bvid.isBlank() || bvid == identity.bvid)
    }

    fun preloadPlayback(target: PlaybackPreloadTarget?) {
        preloadPlayback(target, continuationIntentId = null)
    }

    private fun preloadPlayback(target: PlaybackPreloadTarget?, continuationIntentId: String?) {
        val identity = target?.toPlayRequestIdentity()
        val currentIdentity = currentPlayRequestIdentity()

        if (target == null) {
            AppLog.i(TAG, "playback_preload_clear reason=null_target")
            clearPreloadedPlayback(cancelJob = true)
            return
        }
        if (!hasReachedFirstFrame && target.source != PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN && target.source != PlaybackPreloadTarget.Source.DOUYIN_MODE) {
            AppLog.i(TAG, "playback_preload_skip reason=before_first_frame source=${target.source}")
            return
        }
        if (
            target.source != PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN
            && target.source != PlaybackPreloadTarget.Source.DOUYIN_MODE
        ) {
            AppLog.i(TAG, "playback_preload_skip reason=unsupported_source source=${target.source}")
            return
        }

        if (identity == null || identity == currentIdentity) {
            AppLog.i(TAG, "playback_preload_clear reason=invalid_or_current identity=$identity current=$currentIdentity source=${target.source}")
            clearPreloadedPlayback(cancelJob = true)
            return
        }
        if (identity.cid <= 0L) {
            AppLog.i(TAG, "playback_preload_clear reason=invalid_cid identity=$identity source=${target.source}")
            clearPreloadedPlayback(cancelJob = true)
            return
        }
        val cachedPreload = preloadedPlayback
        if (cachedPreload?.preparedPlayback?.identity == identity && cachedPreload.source == target.source) {
            AppLog.i(TAG, "playback_preload_keep identity=$identity source=${target.source}")
            return
        }
        if (preloadingIdentity == identity) {
            AppLog.i(TAG, "playback_preload_keep_running identity=$identity source=${target.source}")
            return
        }


        preloadJob?.cancel()
        preloadedPlayback = null
        preloadingIdentity = identity
        AppLog.i(TAG, "playback_preload_begin identity=$identity current=$currentIdentity source=${target.source}")
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "continuation_preload_started",
            message = "id=${continuationIntentId.orEmpty()} source=${target.source} cid=${identity.cid} epId=${identity.epId ?: 0L}"
        )
        preloadJob = viewModelScope.launch {
            val preparedPlayback = catchingRequest {
                requestPreparedPlayback(
                    identity = identity,
                    preferLastPlayTime = false,
                    replaceInPlace = false,
                    playbackPositionMs = 0L,
                    playWhenReady = true,
                    playbackIntentId = continuationIntentId.orEmpty(),
                    continuationIntentId = continuationIntentId,
                    suppressUiSignals = true
                )
            }.getOrNull()
            if (preloadingIdentity != identity) {
                return@launch
            }
            preloadingIdentity = null
            preloadJob = null
            if (preparedPlayback == null) {
                AppLog.w(TAG, "playback_preload_failed identity=$identity source=${target.source}")
                return@launch
            }
            preloadedPlayback = PreloadedPlayback(
                source = target.source,
                preparedPlayback = preparedPlayback
            )
            AppLog.i(TAG, "playback_preload_ready identity=$identity source=${target.source}")
            val preloadAid = identity.aid?.takeIf { it > 0L }
            preloadAid?.let { aid ->
                danmakuController.preloadView(cid = identity.cid, aid = aid, loadGeneration = videoLoadGeneration)
            }
            if (target.source == PlaybackPreloadTarget.Source.DOUYIN_MODE) {
                warmupDouyinPlayback(
                    identity = identity,
                    aid = preloadAid,
                    preparedPlayback = preparedPlayback
                )
            }
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "continuation_preload_ready",
                message = "id=${continuationIntentId.orEmpty()} source=${target.source} cid=${identity.cid} epId=${identity.epId ?: 0L} " +
                    "quality=${preparedPlayback.selectionSnapshot.selectedQualityId} " +
                    "codec=${preparedPlayback.selectionSnapshot.selectedCodec} " +
                    "playWhenReady=${preparedPlayback.playWhenReady}"
            )
        }
    }

    private fun warmupDouyinPlayback(
        identity: PlayRequestIdentity,
        aid: Long?,
        preparedPlayback: PreparedPlayback
    ) {
        douyinWarmupJob?.cancel()
        douyinWarmupJob = viewModelScope.launch(Dispatchers.IO) {
            val mediaJob = launch {
                douyinWarmupManager.warmup(
                    playInfo = preparedPlayback.playInfo,
                    selection = preparedPlayback.selectionSnapshot
                )
            }
            val danmakuJob = aid
                ?.takeIf { it > 0L }
                ?.let {
                    launch {
                        danmakuController.warmupDouyinDanmakuSegment(
                            cid = identity.cid,
                            aid = it,
                            segmentIndex = 1
                        )
                    }
            }
            mediaJob.join()
            danmakuJob?.join()
            if (douyinWarmupJob == this.coroutineContext[Job]) {
                douyinWarmupJob = null
            }
        }
    }

    fun reportPlaybackHeartbeat(playType: Int = 0, force: Boolean = false, videoEnded: Boolean = false) {
        // 进度归属校验：VM 会话身份与 player 实际挂载源不一致（复用实例换源窗口、
        // 切集瞬间）时，position 属于别的视频，上报会把假进度写进服务端观看历史，
        // 之后这个视频在任何端都会带着错误进度续播。
        if (!PlayerInstancePool.isAttachedCid(currentCid)) {
            AppLog.d(
                TAG,
                "heartbeat_skip source_mismatch aid=$currentAid cid=$currentCid pos=${_currentPosition.value}ms"
            )
            return
        }
        saveLocalPlaybackProgress()
        // 连播/切集前的收尾补发：此时旧视频的 position 已停在总时长（已播完），若不按「播完」
        // 上报，会用真实进度覆盖掉 STATE_ENDED 刚写入的 -1 哨兵，官方历史记录又变回「差一秒」。
        val ended = videoEnded || (force && isAtPlaybackEnd())
        heartbeatReporter.reportPlaybackHeartbeat(playType, force, ended)
    }

    /** 当前播放位置是否已到总时长尾声（与心跳钉满阈值一致）。 */
    private fun isAtPlaybackEnd(): Boolean {
        val totalMs = maxOf(_duration.value, currentPlayInfo?.timeLength ?: 0L)
        return totalMs > 0L && _currentPosition.value >= totalMs - 500L
    }

    /**
     * 本地播放进度落盘（跟随心跳 2s 节拍，force 收尾时同链路再存一次）：
     * 供续播插层与 UP 空间卡片进度显示；>95% 视为看完由 Store 在 save 路径清除。
     */
    private fun saveLocalPlaybackProgress() {
        val bvid = currentBvid
        if (bvid.isNullOrBlank() || currentCid <= 0L) {
            AppLog.i(TAG, "local_progress_skip no_identity bvid=$bvid cid=$currentCid")
            return
        }
        // 看了几秒就退出的分P也要记下来（issue#190 3-3：下次从稿件级入口续播要回到这一 P）
        PlaybackProgressStore.rememberWatchedPage(bvid, currentCid)
        val positionMs = PlayerInstancePool.attachedPlayerPositionMs()
            ?: _currentPosition.value
        if (positionMs < 5000L) {
            AppLog.i(TAG, "local_progress_skip pos_too_small cid=$currentCid pos=$positionMs")
            return
        }
        PlaybackProgressStore.savePosition(bvid, currentCid, positionMs, duration.value)
        // 常规落盘打点已注释：跟随心跳 2s 一条（60s 30 条）且次次成功、无信息量；
        // 上方 skip 分支（无身份/位置过小）是异常信号，保留。排查进度保存时恢复。
        // AppLog.i(TAG, "local_progress_saved bvid=$bvid cid=$currentCid pos=$positionMs dur=${duration.value}")
    }

    private fun rebuildPlayback() {
        val playInfo = currentPlayInfo ?: return
        val selectionSnapshot = resolveSelectionSnapshot(playInfo) ?: run {
            _error.value = appContext.getString(R.string.player_error_quality_audio_unplayable)
            return
        }

        var dashMediaSource: MediaSource? = null
        var rebuiltSeamlessCatalog: SeamlessQualityCatalog? = null
        if (useDashPlayback) {
            val dashRoutePlan = streamResolver.resolveDashRoutePlan(
                playInfo = playInfo,
                lockedQualityId = selectionSnapshot.selectedQualityId ?: return,
                selectedAudioId = selectionSnapshot.selectedAudioId,
                preferredCodec = selectionSnapshot.selectedCodec,
                hardwareSupportedCodecs = hardwareSupportedVideoCodecs
            )
            if (dashRoutePlan != null && dashRoutePlan.routes.isNotEmpty()) {
                val route = dashRoutePlan.routes.first()
                val sessionExpiryMs = VideoPlayerUrlUtils.resolveSessionExpiryMs(route)
                try {
                    val sourceWithState = dashMediaSourceFactory.createMediaSourceWithCdnState(route)
                    dashMediaSource = sourceWithState.mediaSource
                    currentCdnStates = sourceWithState.cdnFailoverStates
                    if (seamlessQualitySwitchEnabled) {
                        val seamlessCatalog = streamResolver.buildSeamlessCatalog(
                            playInfo = playInfo,
                            initialQualityId = selectionSnapshot.selectedQualityId ?: return,
                            selectedAudioId = selectionSnapshot.selectedAudioId,
                            initialCodec = route.codec
                        )
                        val seamlessSource = seamlessCatalog?.let { catalog ->
                            catchingRequest { seamlessDashMediaSourceFactory.createMediaSource(catalog) }
                                .onFailure { e ->
                                    AppLog.w(TAG, "seamless rebuild failed, fallback progressive: ${e.message}", e)
                                }
                                .getOrNull()
                        }
                        if (seamlessSource != null) {
                            dashMediaSource = seamlessSource.mediaSource
                            currentCdnStates = seamlessSource.cdnFailoverStates
                            rebuiltSeamlessCatalog = seamlessSource.catalog
                        }
                    }
                    currentDashSession = VideoPlaybackSession(
                        identity = currentDashSession?.identity ?: SessionIdentity(
                            aid = currentAid,
                            bvid = currentBvid,
                            cid = currentCid,
                            epId = currentEpId
                        ),
                        requestedQualityId = selectionSnapshot.selectedQualityId,
                        requestedAudioId = selectionSnapshot.selectedAudioId,
                        requestedCodec = selectionSnapshot.selectedCodec,
                        actualQualityId = selectionSnapshot.selectedQualityId,
                        actualAudioId = dashRoutePlan.selectedAudioId,
                        actualCodec = route.codec,
                        playInfo = playInfo,
                        routePlan = dashRoutePlan,
                        currentRoute = route,
                        expiresAtMs = sessionExpiryMs
                    )
                } catch (cancelledOrError: Exception) {
                    if (cancelledOrError is kotlinx.coroutines.CancellationException) throw cancelledOrError
                    dashMediaSource = null
                }
            }
        }

        val progressiveSelection = if (dashMediaSource == null) {
            streamResolver.buildMediaSource(
                playInfo = playInfo,
                selectedQualityId = selectionSnapshot.selectedQualityId,
                selectedAudioId = selectionSnapshot.selectedAudioId,
                selectedCodec = selectionSnapshot.selectedCodec
            )
        } else null
        val mediaSource = dashMediaSource ?: progressiveSelection?.mediaSource ?: run {
            _error.value = appContext.getString(R.string.player_error_quality_audio_unplayable)
            return
        }
        // progressive 兜底路径也需要接管 CDN state；DASH 路径已在上面回填。
        if (progressiveSelection != null) {
            currentCdnStates = progressiveSelection.cdnFailoverStates
        }
        applySelectionSnapshot(selectionSnapshot)
        // 与 applyPreparedPlayback 同步维护无缝会话状态（切换编码/音轨重建后保持无缝能力）。
        currentSeamlessCatalog = rebuiltSeamlessCatalog
        seamlessSourceAttached = rebuiltSeamlessCatalog != null
        if (rebuiltSeamlessCatalog != null) {
            currentSeamlessCodec = rebuiltSeamlessCatalog.initialCodec
            SeamlessQualitySelector.setTarget(
                rebuiltSeamlessCatalog.initialQualityId,
                rebuiltSeamlessCatalog.initialCodec.id
            )
        } else {
            currentSeamlessCodec = null
            SeamlessQualitySelector.clearTarget()
        }
        _playbackRequest.value = PlaybackRequest(
            mediaSource = mediaSource,
            aid = currentAid,
            bvid = currentBvid,
            cid = currentCid,
            seekPositionMs = pendingSeekPositionMs,
            playWhenReady = pendingPlayWhenReady,
            replaceInPlace = true,
            durationMs = playInfo.timeLength,
            playbackIntentId = activePlaybackIntentId,
            startupTraceId = currentStartupTraceId,
            startupTraceStartElapsedMs = currentStartupTraceStartElapsedMs
        ).also { armFirstFrameWatchdog(it) }
    }

    private fun loadPlayUrl(
        preferLastPlayTime: Boolean,
        replaceInPlace: Boolean = false,
        loadGeneration: Long = videoLoadGeneration
    ) {
        val identity = currentPlayRequestIdentity()
        if (identity == null) {
            _error.value = appContext.getString(R.string.player_error_cid_invalid)
            return
        }
        if (!isPgcPlayback() && identity.bvid.isNullOrBlank()) {
            _error.value = appContext.getString(R.string.player_error_bvid_invalid)
            return
        }

        viewModelScope.launch {
            _isLoading.value = true
            try {
                val preparedPlayback = consumePreloadedPlayback(
                    identity = identity,
                    preferLastPlayTime = preferLastPlayTime,
                    replaceInPlace = replaceInPlace
                )
                val resolvedPlayback = preparedPlayback ?: requestPreparedPlayback(
                    identity = identity,
                    preferLastPlayTime = preferLastPlayTime,
                    replaceInPlace = replaceInPlace
                )
                if (!isActiveVideoLoad(loadGeneration)) {
                    return@launch
                }
                if (resolvedPlayback == null) {
                    _error.value = appContext.getString(R.string.player_error_play_url_request_failed)
                    return@launch
                }
                applyPreparedPlayback(resolvedPlayback)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "loadPlayUrl exception: ${e.message}", e)
                _error.value = e.message ?: appContext.getString(R.string.player_error_play_url_load_failed)
            } finally {
                _isLoading.value = false
            }
        }
    }

    private suspend fun loadPgcVideoInfo(
        preferLastPlayTime: Boolean,
        loadGeneration: Long
    ): Unit = coroutineScope {
        val seasonId = currentSeasonId
        val epId = currentEpId
        val initialIdentity = currentPlayRequestIdentity()
        val initialPreloadedPlayback = initialIdentity?.let { identity ->
            consumePreloadedPlayback(
                identity = identity,
                preferLastPlayTime = false,
                replaceInPlace = false
            )
        }
        val preparedPlaybackDeferred = initialIdentity
            ?.takeIf { initialPreloadedPlayback == null }
            ?.takeIf { it.cid > 0L && it.epId != null }
            ?.let { identity ->
                async {
                    requestPreparedPlayback(
                        identity = identity,
                        preferLastPlayTime = preferLastPlayTime,
                        replaceInPlace = false
                    )
                }
            }
        securityGateway.prewarmWebSession()
        val sectionsDeferred = async {
            seasonId?.takeIf { it > 0L }?.let {
                catchingRequest { apiService.getVideoEpisodeSections(it) }.getOrNull()
            }
        }
        val detailResponse = apiService.getVideoEpisodes(seasonId, epId)
        val detail = detailResponse.result
        if (!detailResponse.isSuccess || detail == null) {
            if (shouldFallbackToUgcPlayback(detailResponse)) {
                currentSeasonId = null
                currentEpId = null
                currentSeasonType = 0
                loadUgcVideoInfo(preferLastPlayTime = preferLastPlayTime, loadGeneration = loadGeneration)
                return@coroutineScope
            }
            AppLog.e(
                TAG,
                "loadPgcVideoInfo failure: code=${detailResponse.code}, message=${detailResponse.errorMessage}, seasonId=${seasonId ?: 0L}, epId=${epId ?: 0L}"
            )
            _error.value = detailResponse.message.ifBlank { appContext.getString(R.string.player_error_bangumi_detail_failed) }
            return@coroutineScope
        }

        val resolvedSeasonId = detail.seasonId.takeIf { it > 0L } ?: seasonId
        val sectionResult = sectionsDeferred.await()?.result ?: resolvedSeasonId
            ?.takeIf { it > 0L && it != seasonId }
            ?.let { apiService.getVideoEpisodeSections(it).result }
        val mergedDetail = detail.copy(
            // 与详情页同一规则：连载中正片后面补「下一集预告」，
            // 否则上次看到预告集时播放器选集里没有这集，进度对不上。
            episodes = EpisodeListMerge.mergeOngoingNextPreview(
                mainEpisodes = sectionResult?.mainSection?.episodes.orEmpty(),
                seasonEpisodes = detail.episodes.orEmpty(),
                isFinished = detail.publish?.isFinish == 1
            ),
            section = sectionResult?.section.orEmpty()
        )
        val episodeItems = episodeCatalogBuilder.buildPgcEpisodes(mergedDetail)
        val selectedIndex = episodeCatalogBuilder.resolvePgcEpisodeIndex(
            episodes = episodeItems,
            targetEpId = currentEpId,
            targetCid = currentCid,
            targetBvid = currentBvid,
            fallbackIndex = launchStartEpisodeIndex
        )
        val selectedEpisode = episodeItems.getOrNull(selectedIndex)

        currentSeasonId = resolvedSeasonId
        currentEpId = selectedEpisode?.epId ?: epId
        currentSeasonType = mergedDetail.type
        currentCid = selectedEpisode?.cid ?: currentCid
        currentAid = selectedEpisode?.aid?.takeIf { it > 0L } ?: currentAid
        currentBvid = selectedEpisode?.bvid?.takeIf { it.isNotBlank() } ?: currentBvid

        // 提前启动弹幕 view 请求，和 PlayInfo 并行
        danmakuController.preloadViewIfNeeded(loadGeneration)

        // 番剧常以 epId/ss 链接进入（入口 bvid 为空），loadVideoInfo 入口的
        // prepareDeferredSponsorLoad 已因 bvid 空直接跳过；detail 回填 bvid/cid 后
        // 补一次准备，第一集才有空降数据。入口已 prepare 的 UGC 场景为幂等覆盖。
        prepareDeferredSponsorLoad(
            bvid = currentBvid,
            cid = currentCid,
            loadGeneration = loadGeneration
        )

        _videoInfo.value = episodeCatalogBuilder.buildPgcVideoDetail(
            detail = mergedDetail,
            selectedEpisode = selectedEpisode,
            fallbackAid = currentAid ?: 0L,
            fallbackBvid = currentBvid.orEmpty(),
            fallbackCid = currentCid
        )
        // PGC 走的是会员/登录试看体系，与 UGC 充电专属无关，换到 PGC 时显式复位
        isChargeExclusiveTrial = false
        _episodes.value = episodeItems
        _selectedEpisodeIndex.value = selectedIndex
        _relatedVideos.value = emptyList()
        subtitleController.setSubtitles(emptyList())
        AppLog.i(TAG, "subtitle_trace tracks_clear_source=pgc cid=$currentCid bvid=$currentBvid")


        if (currentCid <= 0L) {
            _error.value = appContext.getString(R.string.player_error_no_playable_episode)
            return@coroutineScope
        }

        val resolvedIdentity = currentPlayRequestIdentity()
        val canReuseInitialPlayback = canReusePreparedPlayback(initialIdentity, resolvedIdentity)
        val preparedPlayback = if (initialPreloadedPlayback != null && canReuseInitialPlayback) {
            initialPreloadedPlayback
        } else if (
            preparedPlaybackDeferred != null &&
            canReuseInitialPlayback
        ) {
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "pgc_prepared_playback_reused",
                message = "cid=${resolvedIdentity?.cid ?: 0L} epId=${resolvedIdentity?.epId ?: 0L}"
            )
            preparedPlaybackDeferred.await()
        } else {
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "pgc_prepared_playback_not_reused",
                message = "initial=$initialIdentity resolved=$resolvedIdentity hasDeferred=${preparedPlaybackDeferred != null}"
            )
            null
        }
        if (!isActiveVideoLoad(loadGeneration)) {
            return@coroutineScope
        }
        if (preparedPlayback != null) {
            applyPreparedPlayback(preparedPlayback)
        } else {
            loadPlayUrl(preferLastPlayTime = preferLastPlayTime, loadGeneration = loadGeneration)
        }
    }

    private suspend fun loadVideoDetail(aid: Long?, bvid: String?) =
        com.mytvb.repository.cache.VideoMetadataCache.detail(aid, bvid) {
            apiService.getVideoDetail(aid, bvid)
        }

    private suspend fun loadUgcVideoInfo(preferLastPlayTime: Boolean, loadGeneration: Long) = coroutineScope {
        val initialIdentity = currentPlayRequestIdentity()

        // ── Same-video replay hot path ──────────────────────────────
        // When the user replays the exact same cid (e.g. exits player and
        // re-enters, or presses replay), we can skip getVideoDetail entirely
        // if we still have a valid cached PlayInfo.  This avoids one HTTP
        // round-trip and allows the early-PlayInfo async to finish faster
        // because it will hit the PlayInfo cache.
        if (initialIdentity != null &&
            initialIdentity.cid > 0L &&
            isRecentlyPlayed(initialIdentity.cid) &&
            !initialIdentity.bvid.isNullOrBlank() &&
            !activePlaybackIntentId.startsWith("douyin:")
        ) {
            val replayBvid = initialIdentity.bvid
            // Check PlayInfo cache for interaction flag (set by x/player/v2 on first play)
            val cachedIsSteinsGate = VideoPlayerPlayInfoCache.isSteinsGate(
                replayBvid, initialIdentity.cid
            )
            if (cachedIsSteinsGate) isSteinsGateVideo = true

            // ── Zero-overhead reuse: same bvid+cid, player still has MediaSource ──
            val cachedPlayback = getCachedPlayback(replayBvid, initialIdentity.cid)
            // 双重确认：VM 缓存命中只是"我有这个视频的复用快照"，不代表 player 实例当前
            // 挂的就是它（VM 缓存容量 2，player 单例只能挂 1 个，退出看别的视频后 player
            // 已被覆盖）。必须向 PlayerInstancePool 查询 player 实际挂载状态——它是唯一的
            // 事实源。不一致则放弃暖路径，fall through 到下方 cachedPlayInfo 分支重建源。
            val playerHasSameSource = PlayerInstancePool.isAttachedSource(
                replayBvid, initialIdentity.cid
            )
            // 编码偏好校验：zero-overhead 快照带着上次播放的实际编码（可能是档位回落的值），
            // 若本次请求的编码偏好（设置默认/用户切换）重算后会得到不同编码（且该档确实有
            // 偏好编码），说明快照已不符合当前意图——放弃复用走重建链让 resolveSelections
            // 重新解析（设置页改了默认编码后重进同一视频必须生效，issue#101 实测缓存快照
            // 把 HEVC 钉死、设置切 AV1 无效）。重算只是纯排序（buildCodecList），代价可忽略；
            // 偏好编码在该档不可用时排序结果与缓存一致，照常复用不受回落场景影响。
            val codecStillMatchesRequest = cachedPlayback?.let { cached ->
                streamResolver.buildCodecList(
                    playInfo = cached.playInfo,
                    qualityId = cached.selectionSnapshot.selectedQualityId,
                    preferredCodec = requestedCodec ?: selectedCodec,
                    hardwareSupportedCodecs = hardwareSupportedVideoCodecs
                ).firstOrNull()?.also { resolved ->
                    if (resolved != cached.selectionSnapshot.selectedCodec) {
                        AppLog.w(
                            TAG,
                            "zero_overhead_reuse_codec_mismatch: cached=${cached.selectionSnapshot.selectedCodec} " +
                                "requested=${requestedCodec ?: selectedCodec} resolves=$resolved — rebuild source"
                        )
                    }
                } == cached.selectionSnapshot.selectedCodec
            } ?: true
            // 画质档位校验：与上方编码校验同决策（issue#101 只修了编码这一半）。快照档位是上次
            // prepare 时的值，若用户设置的默认画质已变（且该档在本视频可用），复用会把旧档位
            // 顶掉新设置——放弃复用走重建。请求档位本视频没有时（上次已回落）不因此放弃，
            // 重建后同样回落，复用无害。
            val qualityStillMatchesRequest = cachedPlayback?.let { cached ->
                val requested = requestedQualityId
                val cachedQn = cached.selectionSnapshot.selectedQualityId
                when {
                    requested == null || requested <= 0 || cachedQn == requested -> true
                    cached.selectionSnapshot.qualities.any { it.id == requested } -> {
                        AppLog.w(
                            TAG,
                            "zero_overhead_reuse_quality_mismatch: cached=$cachedQn " +
                                "requested=$requested — rebuild source"
                        )
                        false
                    }
                    else -> true
                }
            } ?: true
            if (cachedPlayback != null && playerHasSameSource && codecStillMatchesRequest && qualityStillMatchesRequest) {
                // 诊断：对照"请求身份"与"VM 缓存命中内容"，防止跨视频串台。
                val cachedUri = catchingRequest {
                    cachedPlayback.mediaSource.mediaItem.localConfiguration?.uri?.toString()
                }.getOrNull()
                AppLog.w(
                    TAG,
                    "zero_overhead_reuse_hit reqBvid=$replayBvid reqCid=${initialIdentity.cid} " +
                        "cacheBvid=${cachedPlayback.bvid} cacheCid=${cachedPlayback.cid} " +
                        "cacheUri=${cachedUri?.substringAfterLast('/')}"
                )
                PlaybackStartupTrace.log(
                    traceId = currentStartupTraceId,
                    startElapsedMs = currentStartupTraceStartElapsedMs,
                    step = "zero_overhead_reuse",
                    message = "bvid=$replayBvid cid=${initialIdentity.cid} " +
                        "cacheBvid=${cachedPlayback.bvid} cacheCid=${cachedPlayback.cid} " +
                        "cacheUri=${cachedUri?.substringAfterLast('/')}"
                )
                applySelectionSnapshot(cachedPlayback.selectionSnapshot)
                currentPlayInfo = cachedPlayback.playInfo
                // zero-overhead 复用：player 上仍挂着同一 MediaSource（可能是多清晰度 MPD），
                // TrackSelection target 无人改动、保持用户上次选择的档位即可，这里只恢复 VM 侧目录状态。
                // 缓存目录可能已被 fallback 换源时抹掉（invalidateCachedSeamlessCatalog），恢复为
                // null 属预期——player 实际挂的已是单 representation 源，切档须走重建。
                currentSeamlessCatalog = cachedPlayback.seamlessCatalog
                currentSeamlessCodec = cachedPlayback.seamlessCatalog?.initialCodec
                seamlessSourceAttached = cachedPlayback.seamlessCatalog != null
                val playInfo = cachedPlayback.playInfo
                val resumePositionMs = if (preferLastPlayTime && !isSteinsGateVideo && currentGraphVersion <= 0L) {
                    val cachedResume = VideoPlayerPlayInfoCache.get(
                        replayBvid, initialIdentity.cid
                    )?.lastPlayTime?.takeIf { it > 5000L }
                    val serverResume = playInfo.lastPlayTime.takeIf { it > 5000L && playInfo.lastPlayCid == initialIdentity.cid }
                    (cachedResume ?: serverResume ?: pendingSeekPositionMs)
                        .takeIf { it > 5000L && (playInfo.timeLength - it) > 5000L }
                } else null
                val effectiveSeekMs = resumePositionMs ?: 0L
                _playbackRequest.value = PlaybackRequest(
                    mediaSource = cachedPlayback.mediaSource,
                    aid = initialIdentity.aid,
                    bvid = replayBvid,
                    cid = initialIdentity.cid,
                    seekPositionMs = effectiveSeekMs,
                    playWhenReady = true,
                    replaceInPlace = false,
                    reuseSameSource = true,
                    durationMs = playInfo.timeLength,
                    playbackIntentId = activePlaybackIntentId,
                    startupTraceId = currentStartupTraceId,
                    startupTraceStartElapsedMs = currentStartupTraceStartElapsedMs
                ).also { armFirstFrameWatchdog(it) }
                _error.value = null
                if (resumePositionMs != null) {
                    didApplyLastPlayPosition = true
                    publishResumeHint(resumePositionMs)
                }
                // 热起播不能被详情接口拖慢，但后台回写必须确认仍是同一次起播。
                val detailAid = currentAid
                val detailBvid = currentBvid
                viewModelScope.launch {
                    val detailResponse = loadVideoDetail(detailAid, detailBvid)
                    if (!isActiveVideoLoad(loadGeneration) || currentCid != initialIdentity.cid) {
                        return@launch
                    }
                    if (detailResponse.isSuccess && detailResponse.data != null) {
                        val detail = detailResponse.data
                        _videoInfo.value = detail
                        isChargeExclusiveTrial = detail.view?.isUpowerExclusive == true && detail.view?.isUpowerPlay == false
                        currentAid = detail.view?.aid ?: currentAid
                        currentBvid = detail.view?.bvid?.takeIf { it.isNotBlank() } ?: currentBvid
                        val episodeItems = episodeCatalogBuilder.buildUgcEpisodes(detail)
                        _episodes.value = episodeItems
                        _selectedEpisodeIndex.value = episodeItems.indexOfFirst {
                            it.cid == initialIdentity.cid || (it.bvid.isNotBlank() && it.bvid == replayBvid)
                        }.takeIf { it >= 0 } ?: 0
                        val related = detail.related.orEmpty()
                        val detailSubtitleTracks = detail.view?.subtitle?.list
                            ?.map { it.toSubtitleInfoModel() }
                            .orEmpty()
                        subtitleController.setSubtitles(detailSubtitleTracks)
                        AppLog.i(
                            TAG,
                            "subtitle_trace tracks_set_source=detail_hot cid=$currentCid bvid=$currentBvid " +
                                "detailCid=${detail.view?.cid} detailBvid=${detail.view?.bvid} " +
                                "count=${detailSubtitleTracks.size} " +
                                "stale=${initialIdentity.cid != currentCid} " +
                                "tracks=${subtitleTracksSummary(detailSubtitleTracks)}"
                        )
                        if (related.isNotEmpty()) {
                            _relatedVideos.value = related
                        }
                    }
                }
                if (loadedPlayerExtrasCid != initialIdentity.cid) {
                    pendingPlayerExtrasCid = initialIdentity.cid
                }
                return@coroutineScope
            }
            // ── End zero-overhead reuse ──────────────────────────────

            // 诊断：VM 缓存命中但 player 挂载的不是同一视频，放弃暖路径。
            // 会 fall through 到下方 cachedPlayInfo 分支重建 MediaSource（省 getPlayUrl）。
            if (cachedPlayback != null) {
                AppLog.w(
                    TAG,
                    "zero_overhead_reuse_skip reason=player_source_mismatch " +
                        "reqBvid=$replayBvid reqCid=${initialIdentity.cid} " +
                        "(VM 缓存命中但 player 挂的是别的视频，降级走 setMediaSource 冷路径)"
                )
                PlaybackStartupTrace.log(
                    traceId = currentStartupTraceId,
                    startElapsedMs = currentStartupTraceStartElapsedMs,
                    step = "zero_overhead_reuse_skip",
                    message = "reason=player_source_mismatch bvid=$replayBvid cid=${initialIdentity.cid}"
                )
            }

            val cachedPlayInfo = VideoPlayerPlayInfoCache.get(bvid = replayBvid, cid = initialIdentity.cid)
                ?.takeIf { fallbackController.hasPlayableMedia(it) }

            if (cachedPlayInfo != null) {

                // Reuse the existing PlayInfo cache — the early-PlayInfo async
                // inside requestPreparedPlayback will pick it up automatically.
                val preparedPlayback = requestPreparedPlayback(
                    identity = initialIdentity,
                    preferLastPlayTime = preferLastPlayTime,
                    replaceInPlace = false
                )
                if (!isActiveVideoLoad(loadGeneration)) return@coroutineScope
                if (preparedPlayback != null) {
                    // Interactive video: override seek to 0 regardless of what
                    // requestPreparedPlayback decided (cache flag is authoritative)
                    val effectivePlayback = if (isSteinsGateVideo && preparedPlayback.seekToStart > 0L) {
                        preparedPlayback.copy(seekToStart = 0L, resumeHintPositionMs = null)
                    } else {
                        preparedPlayback
                    }
                    applyPreparedPlayback(effectivePlayback)
                } else {
                    // Cache was present but build failed (e.g. codec issue) — fall through to cold path
                }
                // 热起播不能被详情接口拖慢，但后台回写必须确认仍是同一次起播。
                val detailAid = currentAid
                val detailBvid = currentBvid
                viewModelScope.launch {
                    val detailResponse = loadVideoDetail(detailAid, detailBvid)
                    if (!isActiveVideoLoad(loadGeneration) || currentCid != initialIdentity.cid) {
                        return@launch
                    }
                    if (detailResponse.isSuccess && detailResponse.data != null) {
                        val detail = detailResponse.data
                        _videoInfo.value = detail
                        isChargeExclusiveTrial = detail.view?.isUpowerExclusive == true && detail.view?.isUpowerPlay == false
                        currentAid = detail.view?.aid ?: currentAid
                        currentBvid = detail.view?.bvid?.takeIf { it.isNotBlank() } ?: currentBvid
                        val episodeItems = episodeCatalogBuilder.buildUgcEpisodes(detail)
                        _episodes.value = episodeItems
                        _selectedEpisodeIndex.value = episodeItems.indexOfFirst {
                            it.cid == initialIdentity.cid || (it.bvid.isNotBlank() && it.bvid == replayBvid)
                        }.takeIf { it >= 0 } ?: 0
                        val related = detail.related.orEmpty()
                        val detailSubtitleTracks = detail.view?.subtitle?.list
                            ?.map { it.toSubtitleInfoModel() }
                            .orEmpty()
                        subtitleController.setSubtitles(detailSubtitleTracks)
                        AppLog.i(
                            TAG,
                            "subtitle_trace tracks_set_source=detail_cached cid=$currentCid bvid=$currentBvid " +
                                "detailCid=${detail.view?.cid} detailBvid=${detail.view?.bvid} " +
                                "count=${detailSubtitleTracks.size} " +
                                "stale=${initialIdentity.cid != currentCid} " +
                                "tracks=${subtitleTracksSummary(detailSubtitleTracks)}"
                        )
                        if (related.isNotEmpty()) {
                            _relatedVideos.value = related
                        }
                    }
                }
                return@coroutineScope
            }
        }
        // ── End same-video replay hot path ──────────────────────────

        val initialPreloadedPlayback = initialIdentity?.let { identity ->
            consumePreloadedPlayback(
                identity = identity,
                preferLastPlayTime = false,
                replaceInPlace = false
            )
        }
        val preparedPlaybackDeferred = initialIdentity
            ?.takeIf { initialPreloadedPlayback == null }
            ?.takeIf { it.cid > 0L && !it.bvid.isNullOrBlank() }
            ?.let { identity ->
                async {
                    requestPreparedPlayback(
                        identity = identity,
                        preferLastPlayTime = preferLastPlayTime,
                        replaceInPlace = false
                    )
                }
            }
        var detailResponse = loadVideoDetail(currentAid, currentBvid)
        // bvid 为空且 /view/detail 失败时，用 /view?aid= 解析出真实 bvid 再重走全量 detail
        // （app 推荐流的超大 aid detail 接口不认；view?aid= 的平铺响应只用来取 bvid）
        if (!detailResponse.isSuccess && currentBvid.isNullOrBlank() && (currentAid ?: 0L) > 0L) {
            AppLog.i(TAG, "loadUgcVideoInfo: /view/detail failed(${detailResponse.code}), fallback /view?aid=$currentAid")
            val resolvedBvid = apiService.getVideoDetailByAid(currentAid!!)
                .data?.bvid?.takeIf { it.isNotBlank() }
            if (resolvedBvid != null) {
                currentBvid = resolvedBvid
                detailResponse = loadVideoDetail(currentAid, resolvedBvid)
            }
        }
        if (!detailResponse.isSuccess || detailResponse.data == null) {
            // 移动端推荐视频: web API 无法识别超大 aid，但有有效 cid，跳过详情直接播放
            if (currentBvid.isNullOrBlank() && (currentAid ?: 0L) > 0L && currentCid > 0L) {
                AppLog.i(TAG, "loadUgcVideoInfo: web detail failed, skip to playUrl with avid=$currentAid cid=$currentCid")
                loadPlayUrl(preferLastPlayTime = preferLastPlayTime, loadGeneration = loadGeneration)
                return@coroutineScope
            }
            AppLog.e(
                TAG,
                "loadUgcVideoInfo detail failure: code=${detailResponse.code}, message=${detailResponse.errorMessage}"
            )
            _error.value = detailResponse.message.ifBlank { appContext.getString(R.string.player_error_video_detail_failed) }
            return@coroutineScope
        }

        val detail = detailResponse.data
        _videoInfo.value = detail
        isChargeExclusiveTrial = detail.view?.isUpowerExclusive == true && detail.view?.isUpowerPlay == false
        currentAid = detail.view?.aid ?: currentAid
        currentBvid = detail.view?.bvid?.takeIf { it.isNotBlank() } ?: currentBvid
        isSteinsGateVideo = detail.view?.steinsGate == true

        // Auto-detect PGC from redirectUrl: if video detail points to a bangumi page,
        // switch to PGC playback path so the episode list shows all episodes.
        val redirectUrl = detail.view?.redirectUrl.orEmpty()
        val pgcEpId = parseEpIdFromBangumiUrl(redirectUrl)
        if (pgcEpId > 0L) {
            val pgcSeasonId = parseSeasonIdFromBangumiUrl(redirectUrl)
            currentEpId = pgcEpId
            currentSeasonId = pgcSeasonId.takeIf { it > 0L }
            loadPgcVideoInfo(
                preferLastPlayTime = preferLastPlayTime,
                loadGeneration = loadGeneration
            )
            return@coroutineScope
        }

        val episodeItems = episodeCatalogBuilder.buildUgcEpisodes(detail)
        _episodes.value = episodeItems
        // 目录标题诊断（issue#159 合集编辑标题 vs 投稿原标题）
        AppLog.i(TAG, "episode_catalog ugc count=${episodeItems.size} titles=${episodeItems.take(4).joinToString("|") { it.title }}")

        // 分P/合集 选择：优先按 cid 精确匹配；cid 未指定（搜索/收藏夹等稿件级入口）时，
        // 先按 bvid/aid 把「点击的那个稿件」定位进合集目录——合集场景点谁播谁。
        // 否则 cid=0 一律落到 index 0（合集第一集），用户点合集内任意视频都播同一集。
        // 注意：cid>0 时不加 bvid 匹配兜底——多P视频所有分P共用同一个 bvid，
        // 会导致 indexOfFirst 永远命中第一个分P，覆盖掉调用方传入的目标 cid（公益广告场景踩到）。
        val targetBvid = currentBvid?.takeIf { it.isNotBlank() }
        val targetAid = currentAid?.takeIf { it > 0L }
        fun matchesClickedArchive(episode: PlayableEpisode): Boolean =
            (targetBvid != null && episode.bvid == targetBvid) ||
                (targetAid != null && episode.aid == targetAid)
        var selectedIndex = if (currentCid > 0L) {
            episodeItems.indexOfFirst { it.cid == currentCid }.takeIf { it >= 0 }
                ?: run {
                    // 列表接口可能返回失效 cid（稿件重投稿后 cid 漂移，playurl -404）：
                    // 先用 detail 权威 cid 再匹配，再退「点击稿件在目录中唯一命中」的兜底。
                    // 多P稿件同 bvid 多集时不兜底（见上方公益广告防回归注释），仍落 index 0。
                    AppLog.w(
                        TAG,
                        "episode_select cid miss fallback: requestCid=$currentCid " +
                            "detailCid=${detail.view?.cid} requestBvid=$targetBvid"
                    )
                    episodeItems.indexOfFirst { it.cid == (detail.view?.cid ?: 0L) }
                        .takeIf { it >= 0 }
                        ?: episodeItems.indices
                            .filter { idx -> matchesClickedArchive(episodeItems[idx]) }
                            .singleOrNull()
                        ?: 0
                }
        } else {
            episodeItems.indexOfFirst(::matchesClickedArchive).takeIf { it >= 0 } ?: 0
        }

        // ── 续播定位：当前未指定 cid（如收藏夹入口）时，先查历史记录接口定位最后播放分P，
        // 未命中再降级为遍历探测（用分P cid 并发请求 playurl，取 last_play_time 最大的分P）。
        // 历史接口一次请求即可拿全「最后观看分P + 进度」，优于遍历探测的 O(N) 次 playurl 请求。
        // 探测范围限定在「点击稿件」自己的分P内：合集目录跨稿件探测会把点击目标换成合集里
        // 其他稿件（点 B 播 X），且点击稿件的 aid 配其他稿件 cid 属错配请求——
        // 几十集的合集等于长时间黑屏逐集发 playurl，还容易触发风控。
        val probeScopeIndices = if (targetBvid != null || targetAid != null) {
            episodeItems.indices.filter { index -> matchesClickedArchive(episodeItems[index]) }
        } else {
            episodeItems.indices.toList()
        }
        if (currentCid <= 0L && episodeItems.size > 1) {
            val historyResume = resolveResumeFromHistory(episodeItems)
            if (historyResume != null) {
                val (historyIndex, historyProgressMs) = historyResume
                AppLog.i(
                    TAG,
                    "history_resume applied: index=$historyIndex cid=${episodeItems[historyIndex].cid} " +
                        "progressMs=$historyProgressMs"
                )
                selectedIndex = historyIndex
                if (historyProgressMs > 0L) {
                    pendingSeekPositionMs = historyProgressMs
                }
            } else if (probeScopeIndices.size > 1) {
                val probeResult = probeLastPlayEpisode(episodeItems, probeScopeIndices)
                if (probeResult != null) {
                    val (probeIndex, probeTime) = probeResult
                    AppLog.i(TAG, "probe_resume found: index=$probeIndex cid=${episodeItems[probeIndex].cid} lastPlayTime=${probeTime}ms")
                    selectedIndex = probeIndex
                } else {
                    AppLog.i(TAG, "probe_resume not_found: no episode has last_play_time > 5000ms")
                }
            } else {
                AppLog.i(TAG, "probe_resume skipped: clicked archive has single page, scope=${probeScopeIndices.size}")
            }
        }
        AppLog.i(
            TAG,
            "episode_select: requestCid=$currentCid requestBvid=$targetBvid requestAid=$targetAid -> " +
                "index=$selectedIndex picked(cid=${episodeItems.getOrNull(selectedIndex)?.cid} " +
                "bvid=${episodeItems.getOrNull(selectedIndex)?.bvid} aid=${episodeItems.getOrNull(selectedIndex)?.aid}) " +
                "items=${episodeItems.size} probeScope=${probeScopeIndices.size}"
        )
        _selectedEpisodeIndex.value = selectedIndex
        val selectedEpisode = episodeItems.getOrNull(selectedIndex)
        currentCid = selectedEpisode?.cid
            ?: detail.view?.cid
            ?: currentCid
        currentAid = selectedEpisode?.aid?.takeIf { it > 0L } ?: currentAid
        currentBvid = selectedEpisode?.bvid?.takeIf { it.isNotBlank() } ?: currentBvid

        // 提前启动弹幕 view 请求，和 PlayInfo 并行
        danmakuController.preloadViewIfNeeded(loadGeneration)

        // 收藏夹等入口不带 cid，入口的 prepareDeferredSponsorLoad 因 cid<=0 被跳过；
        // 续播定位确定分P 后补一次准备。入口已 prepare 的场景为幂等覆盖。
        prepareDeferredSponsorLoad(
            bvid = currentBvid,
            cid = currentCid,
            loadGeneration = loadGeneration
        )

        if (currentCid <= 0L) {
            _error.value = appContext.getString(R.string.player_error_no_playable_page)
            return@coroutineScope
        }

        val related = detail.related.orEmpty()
        val detailSubtitleTracks = detail.view?.subtitle?.list
            ?.map { it.toSubtitleInfoModel() }
            .orEmpty()
        subtitleController.setSubtitles(detailSubtitleTracks)
        AppLog.i(
            TAG,
            "subtitle_trace tracks_set_source=detail_sync cid=$currentCid bvid=$currentBvid " +
                "detailCid=${detail.view?.cid} detailBvid=${detail.view?.bvid} " +
                "count=${detailSubtitleTracks.size} " +
                "tracks=${subtitleTracksSummary(detailSubtitleTracks)}"
        )
        subtitleController.maybeAutoSelectSubtitle()
        val resolvedIdentity = currentPlayRequestIdentity()
        val canReuse = preparedPlaybackDeferred != null &&
            canReusePreparedPlayback(initialIdentity, resolvedIdentity)
        val preparedPlayback = initialPreloadedPlayback ?: if (canReuse) {
            preparedPlaybackDeferred.await()
        } else null
        if (!isActiveVideoLoad(loadGeneration)) {
            return@coroutineScope
        }
        if (preparedPlayback != null) {
            val effectivePlayback = if (isSteinsGateVideo && preparedPlayback.seekToStart > 0L) {
                preparedPlayback.copy(seekToStart = 0L, resumeHintPositionMs = null)
            } else {
                preparedPlayback
            }
            applyPreparedPlayback(effectivePlayback)
        } else {
            loadPlayUrl(preferLastPlayTime = preferLastPlayTime, loadGeneration = loadGeneration)
        }

        AppLog.i(TAG, "related_source detail=${related.size} cid=$currentCid bvid=$currentBvid viewCid=${detail.view?.cid} viewBvid=${detail.view?.bvid}")
        if (related.isNotEmpty()) {
            _relatedVideos.value = related
        } else {
            viewModelScope.launch {
                val latestRelated = catchingRequest {
                    apiService.getRelated(currentAid, currentBvid).data.orEmpty()
                }.onFailure {
                    AppLog.w(TAG, "related_fallback failed aid=$currentAid bvid=$currentBvid err=${it.message}")
                }.getOrDefault(emptyList())
                val guardPass = currentCid == detail.view?.cid || currentBvid == detail.view?.bvid
                AppLog.i(TAG, "related_fallback got=${latestRelated.size} guardPass=$guardPass aid=$currentAid bvid=$currentBvid")
                if (guardPass) {
                    _relatedVideos.value = latestRelated
                }
            }
        }
    }

    /**
     * 先查历史记录接口定位用户最后播放的分P。
     *
     * 为什么优先历史接口而非遍历 playurl：历史接口 `x/web-interface/history/cursor` 一次请求
     * 就能同时拿到「最后观看分P（history.cid）」与「进度（progress）」，而遍历 playurl 需要对
     * 全部分P逐个请求（125P 最坏 25 批、5 秒），服务端压力与首屏延迟都明显更大。
     *
     * 匹配方式：历史记录列表从新到旧，用 aid/bvid 匹配目标视频，命中即用其 history.cid 定位分P。
     * `history.cid` 即用户最后观看的分P cid（语义最准，而非遍历法的 last_play_time 间接推断）。
     *
     * 分页策略：ps 上限 30，最多翻 3 页（90 条）。翻 3 页仍未命中则放弃（用户最近 90 条观看记录
     * 中都没有该视频，说明很久没看，继续翻页收益低、代价大），降级到遍历探测兜底。
     *
     * @param episodes 分P列表（用于把 history.cid 映射为分P索引）
     * @return Pair<分P索引, 进度毫秒>，未命中返回 null。
     */
    private suspend fun resolveResumeFromHistory(
        episodes: List<PlayableEpisode>
    ): Pair<Int, Long>? {
        val aid = currentAid
        val bvid = currentBvid?.takeIf { it.isNotBlank() }
        if ((aid == null || aid <= 0L) && bvid.isNullOrBlank()) return null
        if (!userRepository.isLoggedIn()) return null

        val resumeStartMs = System.currentTimeMillis()
        val maxPages = 6
        val pageSize = 30
        // 游标三元组：只带 view_at 定位不了同一秒的相邻条目，跨页会丢/重条目
        var viewAt = 0L
        var cursorMax = 0L
        var cursorBusiness = ""
        val matchedAid = aid?.takeIf { it > 0L }
        val matchedBvid = bvid

        for (page in 1..maxPages) {
            val result = userRepository.getHistory(
                viewAt = viewAt,
                pageSize = pageSize,
                max = cursorMax,
                business = cursorBusiness
            ).getOrNull()
            val history = result?.data ?: return null
            val list = history.list
            if (list.isEmpty()) break

            for (item in list) {
                val itemAid = item.history?.oid ?: item.kid
                val itemBvid = item.history?.bvid?.ifEmpty { item.bvid } ?: item.bvid
                val isMatch = (matchedAid != null && itemAid == matchedAid) ||
                    (matchedBvid != null && itemBvid == matchedBvid)
                if (!isMatch) continue

                val resumeCid = item.history?.cid
                if (resumeCid == null || resumeCid <= 0L) continue
                val episodeIndex = episodes.indexOfFirst { it.cid == resumeCid }
                if (episodeIndex < 0) continue

                // progress 字段单位是「秒」，转成毫秒与播放器进度对齐
                val resumeMs = (item.progress.takeIf { it > 0L } ?: 0L) * 1000L
                val durationMs = System.currentTimeMillis() - resumeStartMs
                AppLog.i(
                    TAG,
                    "history_resume hit: page=$page index=$episodeIndex cid=$resumeCid " +
                        "progressMs=$resumeMs durationMs=$durationMs"
                )
                return episodeIndex to resumeMs
            }

            viewAt = history.cursor?.viewAt
                ?: list.lastOrNull()?.viewAt
                ?: 0L
            cursorMax = history.cursor?.max ?: 0L
            cursorBusiness = history.cursor?.business.orEmpty()
            if (viewAt <= 0L) break
        }

        val durationMs = System.currentTimeMillis() - resumeStartMs
        AppLog.i(TAG, "history_resume not_found: pages=$maxPages durationMs=$durationMs")
        return null
    }

    /**
     * 从前往后分批探测用户最后播放的分P。
     *
     * 为什么不用二分：实测数据显示 playurl 的 last_play_time 在分P列表中呈极度稀疏分布
     * （125P 中仅 1 个分P有记录），二分采样命中率约 2%，几乎必定退化到全量扫描。
     *
     * 为什么从前往后：用户从第1P开始看，看到哪里停在哪里。从前往后按播放顺序找到
     * 第一个（也是唯一）有播放记录的分P即停止。
     *
     * 策略：从第0P开始，每批并发 5 个请求，批次内从后往前取最后一个 last_play_time > 5000ms 的分P。
     * 命中即停止，未命中继续下一批。最坏情况扫描全量。
     *
     * 探测请求用每个分集自己的 aid/bvid 配 cid：合集目录里每个分集是独立稿件，
     * 用入口稿件的 aid 配其他分集的 cid 属错配请求（结果失真或直接失败）。
     *
     * @param scopeIndices 允许探测的分P索引（限定在点击稿件自己的分P范围内），null 表示全量
     * @return Pair<分P索引, last_play_time毫秒>，若所有分P均无播放记录则返回 null。
     */
    private suspend fun probeLastPlayEpisode(
        episodes: List<PlayableEpisode>,
        scopeIndices: List<Int>? = null
    ): Pair<Int, Long>? = coroutineScope {
        val probeIndices = scopeIndices ?: episodes.indices.toList()
        if (probeIndices.isEmpty()) return@coroutineScope null

        val entryAid = currentAid
        val entryBvid = currentBvid?.takeIf { it.isNotBlank() }
        if ((entryAid == null || entryAid <= 0L) && entryBvid.isNullOrBlank()) return@coroutineScope null

        val qualityId = requestedQualityId ?: selectedQualityId ?: 80
        val fnval = 16
        val fourk = 0
        val batchSize = 5
        val probeStartMs = System.currentTimeMillis()

        suspend fun queryEpisode(index: Int): Pair<Int, Long> {
            val ep = episodes[index]
            val result = playInfoGateway.requestPlayInfo(
                aid = ep.aid.takeIf { it > 0L } ?: entryAid,
                bvid = ep.bvid.takeIf { it.isNotBlank() } ?: entryBvid,
                cid = ep.cid,
                epId = null, qualityId = qualityId,
                fnval = fnval, fourk = fourk,
                allowWbi = true, seasonId = 0L
            )
            val lastPlayTime = result?.data?.lastPlayTime ?: 0L
            AppLog.d(TAG, "probe_resume episode[$index] cid=${ep.cid} aid=${ep.aid} lastPlayTime=${lastPlayTime}ms")
            return index to lastPlayTime
        }

        // 从前往后分批探测
        var offset = 0
        while (offset < probeIndices.size) {
            val end = minOf(offset + batchSize - 1, probeIndices.size - 1)
            val batchIndices = (offset..end).map { probeIndices[it] }
            val batchResults = batchIndices.map { idx -> async { queryEpisode(idx) } }.awaitAll()

            // 在批次内从后往前找最后一个有效的
            val hit = batchResults.lastOrNull { it.second > 5000L }
            if (hit != null) {
                val probeDurationMs = System.currentTimeMillis() - probeStartMs
                val batchesDone = (offset / batchSize) + 1
                AppLog.i(TAG, "probe_resume hit: index=${hit.first} lastPlayTime=${hit.second}ms durationMs=$probeDurationMs batches=$batchesDone")
                return@coroutineScope hit.first to hit.second
            }

            offset = end + 1
        }

        val probeDurationMs = System.currentTimeMillis() - probeStartMs
        AppLog.i(TAG, "probe_resume not_found: episodes=${probeIndices.size} durationMs=$probeDurationMs")
        return@coroutineScope null
    }

    private fun canReusePreparedPlayback(
        initialIdentity: PlayRequestIdentity?,
        resolvedIdentity: PlayRequestIdentity?
    ): Boolean {
        if (initialIdentity == null || resolvedIdentity == null) {
            return false
        }
        if (initialIdentity.cid != resolvedIdentity.cid) {
            return false
        }
        if (initialIdentity.epId != resolvedIdentity.epId) {
            return false
        }
        if (initialIdentity.epId != null) {
            return true
        }
        val initialBvid = initialIdentity.bvid.orEmpty()
        val resolvedBvid = resolvedIdentity.bvid.orEmpty()
        return initialBvid.isNotBlank() && initialBvid == resolvedBvid
    }

    private suspend fun requestPreparedPlayback(
        identity: PlayRequestIdentity,
        preferLastPlayTime: Boolean,
        replaceInPlace: Boolean,
        playbackPositionMs: Long = pendingSeekPositionMs,
        playWhenReady: Boolean = pendingPlayWhenReady,
        qualityCandidates: List<Int> = qualityPolicy.buildCandidates(
            requestedQualityId ?: selectedQualityId
        ),
        playbackIntentId: String = activePlaybackIntentId,
        continuationIntentId: String? = pendingContinuationIntentId,
        suppressUiSignals: Boolean = false
    ): PreparedPlayback? {
        val requestSession = com.mytvb.network.session.RequestSessionScope.capture()
        val requestStartMs = System.currentTimeMillis()
        val hardwareCodecs = hardwareSupportedVideoCodecs
        val preferredQualityId = qualityCandidates.firstOrNull()
            ?: requestedQualityId
            ?: selectedQualityId
            ?: 80

        val cachedPlayInfo = identity.bvid
            ?.takeIf { !replaceInPlace && it.isNotBlank() && identity.epId == null }
            ?.let { bvid -> VideoPlayerPlayInfoCache.get(bvid = bvid, cid = identity.cid) }
            ?.takeIf { fallbackController.hasPlayableMedia(it) }
        val (initialPlayInfo, effectiveRequestedQualityId) = if (cachedPlayInfo != null) {
            isPreviewPlayback = false
            cachedPlayInfo to preferredQualityId
        } else {
            val playInfoFetch = fallbackController.requestPlayInfoWithQualityFallback(
                identity = identity,
                qualityCandidates = qualityCandidates,
                suppressUiSignals = suppressUiSignals
            )
            if (playInfoFetch == null) {
                AppLog.e(TAG, "loadPlayUrl requestPlayInfoWithQualityFallback returned null")
                return null
            }
            val response = playInfoFetch.response
            if (!response.isSuccess || response.data == null) {
                val vVoucher = response.vVoucher.trim()
                if (vVoucher.isNotBlank()) {
                    if (!suppressUiSignals) {
                        appSettings.putStringBlocking("gaia_vgate_v_voucher", vVoucher)
                        appSettings.putStringBlocking("gaia_vgate_v_voucher_saved_at_ms", System.currentTimeMillis().toString())
                        _riskControlVVoucher.value = vVoucher
                        _error.value = appContext.getString(R.string.player_risk_control_requesting_verify)
                    }
                } else if (response.isTryLookBypass) {
                    if (!suppressUiSignals) {
                        _error.value = appContext.getString(R.string.player_risk_control_try_look_fallback)
                        _riskControlTryLookBypass.value = true
                    }
                }
                AppLog.e(
                    TAG,
                    "loadPlayUrl response failure: code=${response.code}, message=${response.message}"
                )
                return null
            }
            isPreviewPlayback = response.isPreview
            response.data to playInfoFetch.requestedQualityId
        }

        identity.bvid
            ?.takeIf { it.isNotBlank() && identity.epId == null }
            ?.let { bvid -> VideoPlayerPlayInfoCache.put(bvid = bvid, cid = identity.cid, playInfo = initialPlayInfo, requestSession = requestSession) }

        applyOfficialClips(identity.cid, initialPlayInfo)

        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "playinfo_ready",
            message = "cid=${identity.cid} cached=${cachedPlayInfo != null} quality=$effectiveRequestedQualityId durationMs=${System.currentTimeMillis() - requestStartMs}"
        )

        if (isPreviewPlayback) {
            AppLog.w(
                TAG,
                "preview_playback cid=${identity.cid} epId=${identity.epId} — " +
                    "server returned PLAY_PREVIEW trial stream, full playback requires vip/login"
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            cdnPreconnector.forPlayInfo(initialPlayInfo)
        }

        val preferredAudioId = requestedAudioId ?: selectedAudioId
        val preferredCodec = requestedCodec ?: selectedCodec
        val dashPlaybackEnabled = useDashPlayback
        val cachedSteinsGate = VideoPlayerPlayInfoCache.isSteinsGate(identity.bvid.orEmpty(), identity.cid)
        val interactionVideo = currentGraphVersion > 0L || isSteinsGateVideo || cachedSteinsGate
        val startupTraceId = currentStartupTraceId
        val startupTraceStartElapsedMs = currentStartupTraceStartElapsedMs

        return withContext(Dispatchers.Default) {
            val sourceBuildStartMs = SystemClock.elapsedRealtime()
            val initialQualities = streamResolver.buildQualityList(initialPlayInfo)
            val resolvedQualityId = fallbackController.resolvePlayableQualityId(
                requestedQualityId = effectiveRequestedQualityId,
                playInfo = initialPlayInfo,
                availableQualities = initialQualities
            )

            var selectionSnapshot = streamResolver.resolveSelections(
                playInfo = initialPlayInfo,
                preferredQualityId = resolvedQualityId,
                preferredAudioId = preferredAudioId,
                preferredCodec = preferredCodec,
                hardwareSupportedCodecs = hardwareCodecs
            )
            if (selectionSnapshot.selectedQualityId != resolvedQualityId) {
                selectionSnapshot = selectionSnapshot.copy(selectedQualityId = resolvedQualityId)
            }

            var dashMediaSource: MediaSource? = null
            var preparedDashSession: VideoPlaybackSession? = null
            var preparedCdnStates: List<VideoPlayerCdnFailoverState> = emptyList()
            var preparedSeamlessCatalog: SeamlessQualityCatalog? = null
            if (dashPlaybackEnabled) {
                val dashRoutePlan = streamResolver.resolveDashRoutePlan(
                    playInfo = initialPlayInfo,
                    lockedQualityId = resolvedQualityId,
                    selectedAudioId = selectionSnapshot.selectedAudioId,
                    preferredCodec = selectionSnapshot.selectedCodec,
                    hardwareSupportedCodecs = hardwareCodecs
                )
                if (dashRoutePlan != null && dashRoutePlan.routes.isNotEmpty()) {
                    val firstRoute = dashRoutePlan.routes.first()

                    viewModelScope.launch(Dispatchers.IO) {
                        cdnPreconnector.forRoute(firstRoute)
                    }

                    val sessionExpiryMs = VideoPlayerUrlUtils.resolveSessionExpiryMs(firstRoute)
                    try {
                        // 初次构建不重排：firstRoute 的候选在 resolveDashRoutePlan 里刚排过
                        val sourceWithState = dashMediaSourceFactory.createMediaSourceWithCdnState(firstRoute, rerank = false)
                        dashMediaSource = sourceWithState.mediaSource
                        preparedCdnStates = sourceWithState.cdnFailoverStates
                        // 无缝优先：满足条件时把单档 Progressive+Merging 源替换为多清晰度 DASH MPD 源，
                        // 后续切档只改 track selection 不重建；构建失败静默回退旧链路。
                        if (seamlessQualitySwitchEnabled) {
                            val seamlessCatalog = streamResolver.buildSeamlessCatalog(
                                playInfo = initialPlayInfo,
                                initialQualityId = resolvedQualityId,
                                selectedAudioId = selectionSnapshot.selectedAudioId,
                                initialCodec = firstRoute.codec
                            )
                            if (seamlessCatalog != null) {
                                val seamlessSource = catchingRequest {
                                    seamlessDashMediaSourceFactory.createMediaSource(seamlessCatalog)
                                }.onFailure { e ->
                                    AppLog.w(TAG, "seamless source build failed, fallback progressive: ${e.message}", e)
                                }.getOrNull()
                                if (seamlessSource != null) {
                                    dashMediaSource = seamlessSource.mediaSource
                                    preparedCdnStates = seamlessSource.cdnFailoverStates
                                    preparedSeamlessCatalog = seamlessSource.catalog
                                }
                            } else {
                                AppLog.i(
                                    TAG,
                                    "seamless catalog unavailable cid=${identity.cid} quality=$resolvedQualityId, use progressive merge"
                                )
                            }
                        }
                        preparedDashSession = VideoPlaybackSession(
                            identity = SessionIdentity(
                                aid = identity.aid,
                                bvid = identity.bvid,
                                cid = identity.cid,
                                epId = identity.epId
                            ),
                            requestedQualityId = resolvedQualityId,
                            requestedAudioId = selectionSnapshot.selectedAudioId,
                            requestedCodec = selectionSnapshot.selectedCodec,
                            actualQualityId = resolvedQualityId,
                            actualAudioId = dashRoutePlan.selectedAudioId,
                            actualCodec = firstRoute.codec,
                            playInfo = initialPlayInfo,
                            routePlan = dashRoutePlan,
                            currentRoute = firstRoute,
                            expiresAtMs = sessionExpiryMs
                        )
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        AppLog.e(TAG, "dashMediaSource:failed cid=${identity.cid} error=${e.message}", e)
                        dashMediaSource = null
                        preparedDashSession = null
                        preparedCdnStates = emptyList()
                    }
                }
            }

            // 媒源构建耗时（选流 + 候选排序 + MPD/DataSource 搭建）：这段串行卡在点击与 prepare
            // 之间，是起播 blindSpot 的主要成分。峰米 4K 实测曾接近 1 秒。
            AppLog.i(
                TAG,
                "playback_diag source_build elapsedMs=${SystemClock.elapsedRealtime() - sourceBuildStartMs} " +
                    "dash=${dashMediaSource != null} seamless=${preparedSeamlessCatalog != null}"
            )
            val progressiveSelection = if (dashMediaSource == null) {
                streamResolver.buildMediaSource(
                    playInfo = initialPlayInfo,
                    selectedQualityId = resolvedQualityId,
                    selectedAudioId = selectionSnapshot.selectedAudioId,
                    selectedCodec = selectionSnapshot.selectedCodec
                )
            } else null
            val mediaSource: MediaSource = dashMediaSource ?: progressiveSelection?.mediaSource ?: run {
                AppLog.e(TAG, "loadPlayUrl mediaSource missing: cid=${identity.cid}")
                return@withContext null
            }
            // progressive 兜底路径接管 CDN state；DASH 路径的 state 已在 preparedCdnStates 中。
            val preparedCdnStatesFinal = preparedCdnStates.ifEmpty { progressiveSelection?.cdnFailoverStates.orEmpty() }

            // 互动视频不使用进度恢复，始终从头开始
            val effectivePreferLastPlayTime = preferLastPlayTime && !interactionVideo

            val useServerResume = effectivePreferLastPlayTime &&
                initialPlayInfo.lastPlayCid == identity.cid &&
                initialPlayInfo.lastPlayTime > 5000L

            // 续播候选：入口历史快照 / 本地进度 / 服务端 lastPlayTime 三者取最远者（防任一侧滞后回退）。
            // 本地进度按 cid 精确键读取；>95% 看完归零与尾部钳制由 Policy 统一处理。
            val localResumeMs = if (effectivePreferLastPlayTime && !identity.bvid.isNullOrBlank()) {
                PlaybackProgressStore.getPosition(identity.bvid!!, identity.cid)
            } else {
                0L
            }
            val rawResumePosition = PlaybackResumePositionPolicy.resolveResumePositionMs(
                entryMs = playbackPositionMs,
                localMs = localResumeMs,
                serverMs = if (useServerResume) initialPlayInfo.lastPlayTime else 0L,
                durationMs = initialPlayInfo.timeLength
            )
            // [诊断] issue#112：续播三源决策全景——entryMs 是会话级 pendingSeek（切集须为 0），
            // localMs 本地 (bvid,cid) 键，serverMs 须 lastPlayCid==cid。任一源带旧集进度即当次跳时间戳。
            AppLog.i(
                TAG,
                "resume_three_source cid=${identity.cid} bvid=${identity.bvid} epId=${identity.epId ?: 0L} " +
                    "entryMs=$playbackPositionMs localMs=$localResumeMs " +
                    "serverMs=${if (useServerResume) initialPlayInfo.lastPlayTime else 0L} " +
                    "(lastPlayCid=${initialPlayInfo.lastPlayCid} lastPlayTime=${initialPlayInfo.lastPlayTime} " +
                    "dur=${initialPlayInfo.timeLength}) preferLast=$effectivePreferLastPlayTime " +
                    "replace=$replaceInPlace → raw=$rawResumePosition"
            )

            val shouldResume = (replaceInPlace && playbackPositionMs > 0L) ||
                (effectivePreferLastPlayTime &&
                    rawResumePosition > 5000L &&
                    (initialPlayInfo.timeLength - rawResumePosition) > 5000L)

            val startPosition = rawResumePosition.takeIf { shouldResume } ?: 0L

            val resumeHintPositionMs = startPosition.takeIf { shouldResume && !replaceInPlace }
            com.mytvb.network.session.RequestSessionScope.requireCurrent(requestSession)
            PreparedPlayback(
                identity = identity,
                requestSession = requestSession,
                playInfo = initialPlayInfo,
                selectionSnapshot = selectionSnapshot,
                mediaSource = mediaSource,
                dashSession = preparedDashSession,
                seekToStart = startPosition,
                playWhenReady = playWhenReady,
                resumeHintPositionMs = resumeHintPositionMs,
                replaceInPlace = replaceInPlace,
                playbackIntentId = playbackIntentId,
                continuationIntentId = continuationIntentId,
                requestDurationMs = System.currentTimeMillis() - requestStartMs,
                startupTraceId = startupTraceId,
                startupTraceStartElapsedMs = startupTraceStartElapsedMs,
                cdnStates = preparedCdnStatesFinal,
                seamlessCatalog = preparedSeamlessCatalog
            )
        }
    }

    private fun applyPreparedPlayback(
        preparedPlayback: PreparedPlayback,
        resetFallbackAttempts: Boolean = true,
        countCurrentAttemptAsFallback: Boolean = false
    ) {
        com.mytvb.network.session.RequestSessionScope.requireCurrent(preparedPlayback.requestSession)
        clearPreloadedPlayback(cancelJob = false)
        currentPlayInfo = preparedPlayback.playInfo
        // 官方片头片尾：预载命中的切集路径（片尾连播倒计时/抖音模式）直接消费
        // requestPreparedPlayback 早先准备好的结果，不再经过它，而切集入口的
        // resetOfficialClips 已经把预载阶段暂存的片段清空了。这里按真正挂源播放的
        // 身份重新暂存，否则凡走预载进入的集永不装载官方片段、不跳片头片尾（issue#141）。
        applyOfficialClips(preparedPlayback.identity.cid, preparedPlayback.playInfo)
        currentDashSession = preparedPlayback.dashSession
        currentCdnStates = preparedPlayback.cdnStates
        applySelectionSnapshot(preparedPlayback.selectionSnapshot)
        // 无缝会话状态：挂新源前重置 TrackSelection 目标，避免上一个视频的档位串到新视频。
        val seamlessCatalog = preparedPlayback.seamlessCatalog
        currentSeamlessCatalog = seamlessCatalog
        seamlessSourceAttached = seamlessCatalog != null
        if (seamlessCatalog != null) {
            currentSeamlessCodec = seamlessCatalog.initialCodec
            SeamlessQualitySelector.setTarget(seamlessCatalog.initialQualityId, seamlessCatalog.initialCodec.id)
        } else {
            currentSeamlessCodec = null
            SeamlessQualitySelector.clearTarget()
        }
        if (preparedPlayback.resumeHintPositionMs != null) {
            didApplyLastPlayPosition = true
        }
        if (!preparedPlayback.replaceInPlace) {
            heartbeatReporter.beginNewReportSession()
            hasReachedFirstFrame = false
        }

        if (resetFallbackAttempts) {
            // 同视频重建只复位尝试计数，降档去重记忆留给切视频入口的 reset() 全清，
            // 否则降档重建自己会抹掉「已试过降档」的记录，错误风暴永不收敛（issue#101 海信现场）。
            fallbackController.resetAttemptState()
        }
        fallbackController.rememberCurrentFallbackAttempt(countAsFallback = countCurrentAttemptAsFallback)

        _playbackRequest.value = PlaybackRequest(
            mediaSource = preparedPlayback.mediaSource,
            aid = preparedPlayback.identity.aid,
            bvid = preparedPlayback.identity.bvid,
            cid = preparedPlayback.identity.cid,
            seekPositionMs = preparedPlayback.seekToStart,
            playWhenReady = preparedPlayback.playWhenReady,
            replaceInPlace = preparedPlayback.replaceInPlace,
            durationMs = preparedPlayback.playInfo.timeLength,
            playbackIntentId = preparedPlayback.playbackIntentId,
            continuationIntentId = preparedPlayback.continuationIntentId,
            startupTraceId = preparedPlayback.startupTraceId,
            startupTraceStartElapsedMs = preparedPlayback.startupTraceStartElapsedMs
        ).also {
            // [诊断] issue#112：最终发射的起播 seek 值与身份
            AppLog.i(
                TAG,
                "playback_request_emit cid=${preparedPlayback.identity.cid} bvid=${preparedPlayback.identity.bvid} " +
                    "seek=${preparedPlayback.seekToStart}ms replace=${preparedPlayback.replaceInPlace} " +
                    "resumeHint=${preparedPlayback.resumeHintPositionMs ?: 0L} " +
                    "intentId=${preparedPlayback.playbackIntentId}"
            )
            armFirstFrameWatchdog(it)
        }
        if (pendingContinuationIntentId == preparedPlayback.continuationIntentId) {
            pendingContinuationIntentId = null
        }
        putCachedPlayback(
            bvid = preparedPlayback.identity.bvid,
            cid = preparedPlayback.identity.cid,
            mediaSource = preparedPlayback.mediaSource,
            playInfo = preparedPlayback.playInfo,
            selectionSnapshot = preparedPlayback.selectionSnapshot,
            seamlessCatalog = preparedPlayback.seamlessCatalog
        )
        PlaybackStartupTrace.log(
            traceId = preparedPlayback.startupTraceId,
            startElapsedMs = preparedPlayback.startupTraceStartElapsedMs,
            step = "playback_request_emitted",
            message = "cid=${preparedPlayback.identity.cid} seek=${preparedPlayback.seekToStart} " +
                "intentId=${preparedPlayback.playbackIntentId} continuationId=${preparedPlayback.continuationIntentId.orEmpty()} " +
                "replace=${preparedPlayback.replaceInPlace} " +
                "playWhenReady=${preparedPlayback.playWhenReady} " +
                "quality=${preparedPlayback.selectionSnapshot.selectedQualityId} " +
                "codec=${preparedPlayback.selectionSnapshot.selectedCodec} " +
                "requestDurationMs=${preparedPlayback.requestDurationMs}"
        )
        preparedPlayback.resumeHintPositionMs?.let { targetPositionMs ->
            publishResumeHint(targetPositionMs)
        }
        _error.value = null
        if (loadedPlayerExtrasCid != preparedPlayback.identity.cid) {
            pendingPlayerExtrasCid = preparedPlayback.identity.cid
        }
        if (danmakuController.loadedCid != preparedPlayback.identity.cid) {
            pendingSeekPositionMs = preparedPlayback.seekToStart
            val danmakuAid = currentAid
                ?: preparedPlayback.identity.aid
                ?: 0L
            val fallbackSegmentCount = maxOf(
                1,
                ((preparedPlayback.playInfo.timeLength.coerceAtLeast(1L) - 1L) /
                    DanmakuPlaybackController.DANMAKU_SEGMENT_DURATION_MS + 1L).toInt()
            )
            val preloadSegment = ((preparedPlayback.seekToStart.coerceAtLeast(0L) /
                DanmakuPlaybackController.DANMAKU_SEGMENT_DURATION_MS) + 1L).toInt().coerceIn(1, fallbackSegmentCount)
            danmakuController.preloadInitialSegment(
                cid = preparedPlayback.identity.cid,
                aid = danmakuAid,
                segmentIndex = preloadSegment
            )
            if (hasReachedFirstFrame) {
                danmakuController.loadDanmaku(
                    cid = preparedPlayback.identity.cid,
                    aid = danmakuAid,
                    durationMs = preparedPlayback.playInfo.timeLength
                )
            } else {
                PlaybackStartupTrace.log(
                    traceId = preparedPlayback.startupTraceId,
                    startElapsedMs = preparedPlayback.startupTraceStartElapsedMs,
                    step = "danmaku_deferred_until_first_frame",
                    message = "cid=${preparedPlayback.identity.cid} aid=$danmakuAid"
                )
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            val plan = streamResolver.buildStreamFallbackPlan(
                playInfo = preparedPlayback.playInfo,
                lockedQualityId = requestedQualityId
                    ?: preparedPlayback.selectionSnapshot.selectedQualityId
                    ?: selectedQualityId
                    ?: 80,
                selectedAudioId = requestedAudioId ?: preparedPlayback.selectionSnapshot.selectedAudioId,
                preferredCodec = requestedCodec ?: preparedPlayback.selectionSnapshot.selectedCodec,
                hardwareSupportedCodecs = hardwareSupportedVideoCodecs
            )
            val routeIdx = plan
                ?.routes
                ?.indexOfFirst { it.codec == (requestedCodec ?: preparedPlayback.selectionSnapshot.selectedCodec) }
                ?.takeIf { it >= 0 }
                ?: 0
            withContext(Dispatchers.Main) {
                currentStreamFallbackPlan = plan
                fallbackRouteIndex = routeIdx
                fallbackCdnIndex = 0
            }
        }
    }

    fun onPlaybackFirstFrame() {
        hasReachedFirstFrame = true
        // 渲染首帧必然已过看门狗关注的起播阶段，双保险 disarm（正常路径在 STATE_READY 已停）。
        disarmFirstFrameWatchdog()
        val cid = currentCid.takeIf { it > 0L }
        if (cid == null) return
        if (danmakuController.loadedCid != cid) {
            val danmakuAid = currentAid ?: 0L
            viewModelScope.launch {
                // loadedCid 由 loadDanmaku 内部设置，此处调用前仍是旧值，
                // 仅用 currentCid 做切集检测；防重复由入口 loadedCid 门控 + loadDanmaku 内部 generation 保证。
                if (currentCid != cid) return@launch
                danmakuController.loadDanmaku(
                    cid = cid,
                    aid = danmakuAid,
                    durationMs = currentPlayInfo?.timeLength ?: 0L
                )
            }
        }
        scheduleDeferredSponsorLoadAfterFirstFrame(cid)
        applyPendingOfficialClips(cid)
        viewModelScope.launch {
            // 首帧后先把弹幕链路放出去，心跳/扩展信息延后一个很短的窗口，降低首显附近主线程抖动。
            delay(FIRST_FRAME_DEFERRED_WORK_DELAY_MS.milliseconds)
            if (currentCid != cid) return@launch
            markRecentlyPlayed(cid)
            reportPlaybackHeartbeat(playType = PlaybackHeartbeatReporter.PLAY_TYPE_START)
            if (pendingPlayerExtrasCid == cid && loadedPlayerExtrasCid != cid) {
                pendingPlayerExtrasCid = 0L
                loadedPlayerExtrasCid = cid
                loadPlayerExtras()
            }
        }
    }

    private fun prepareDeferredSponsorLoad(
        bvid: String?,
        cid: Long,
        loadGeneration: Long
    ) {
        sponsorLoadJob?.cancel()
        pendingSponsorBvid = null
        pendingSponsorCid = 0L
        pendingSponsorLoadGeneration = 0L
        // 番剧入口 bvid 常为空（epId/ss 链接进来且 season 接口未返回 bvid），用 aid 本地换算兜底
        val effectiveBvid = bvid?.takeIf { it.isNotBlank() }
            ?: currentAid?.takeIf { it > 0L }?.let { AvToBv.convert(it) }
        if (effectiveBvid == null || cid <= 0L || !currentSettings.sponsorBlockEnabled) {
            return
        }
        pendingSponsorBvid = effectiveBvid
        pendingSponsorCid = cid
        pendingSponsorLoadGeneration = loadGeneration
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "sponsor_load_deferred",
            message = "cid=$cid bvid=$bvid"
        )
    }

    private fun scheduleDeferredSponsorLoadAfterFirstFrame(cid: Long) {
        val bvid = pendingSponsorBvid ?: return
        val targetCid = pendingSponsorCid.takeIf { it == cid } ?: return
        val generation = pendingSponsorLoadGeneration
        if (generation <= 0L) return
        sponsorLoadJob?.cancel()
        sponsorLoadJob = viewModelScope.launch {
            delay(FIRST_FRAME_SPONSOR_LOAD_DELAY_MS.milliseconds)
            if (!isActiveVideoLoad(generation) || currentCid != targetCid) {
                return@launch
            }
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "sponsor_load_started",
                message = "cid=$targetCid bvid=$bvid"
            )
            // 跳过类型由用户逐类勾选（设置·空降助手）。全部关闭时不请求，避免空 category
            // 被服务端理解为「全部类别」。
            val sponsorCategories = SponsorCategoryPrefs.selectedCategories { key ->
                appSettings.getCachedString(key)
            }
            if (sponsorCategories.isEmpty()) {
                _sponsorSegments.value = emptyList()
                AppLog.d(TAG, "sponsor load skipped: 所有跳过类型均已关闭")
                return@launch
            }
            sponsorBlockUseCase.loadSegments(bvid, targetCid, sponsorCategories)
            if (!isActiveVideoLoad(generation) || currentCid != targetCid) {
                return@launch
            }
            sponsorBlockUseCase.lastError?.let { error ->
                AppLog.w(TAG, "sponsor load skipped: $error")
            }
            publishSkipSegments()
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "sponsor_load_ready",
                message = "cid=$targetCid count=${_sponsorSegments.value.size}"
            )
        }
    }

    fun handlePlaybackError(error: androidx.media3.common.PlaybackException, currentPositionMs: Long) {
        // 错误链即将换线重建：先停看门狗，避免错误重建与 2.5s 看门狗双触发竞争。
        disarmFirstFrameWatchdog()
        fallbackController.handlePlaybackError(error, currentPositionMs)
    }

    fun handlePlaybackStall(positionMs: Long, stalledMs: Long): Boolean =
        fallbackController.handlePlaybackStall(positionMs, stalledMs)

    /** 网络性卡顿救援（issue#114）：只换 CDN 不降画质。 */
    fun handleNetworkStall(positionMs: Long, stalledMs: Long): Boolean =
        fallbackController.handleNetworkStall(positionMs, stalledMs)

    /**
     * 起播零帧第二层救援（issue#196）：原地重建配额尽且首帧仍未出时，
     * 换编码 → 降画质重建（每视频整条链最多 1 次），失败返回 false 由宿主提示兜底。
     */
    fun handleZeroFrameAfterRebuild(positionMs: Long): Boolean =
        fallbackController.handleZeroFrameAfterRebuild(positionMs)

    /** 当前播放会话是否已渲染过首帧；起播零帧救援（issue#196）据此区分起播盲区与中途停摆。 */
    val playbackHasReachedFirstFrame: Boolean get() = hasReachedFirstFrame

    /**
     * 诊断：当前真正 open 过的流一览（v/a:host:码率），即救援链记账（FFT/BUFFERING/penalize）
     * 会波及的范围。无缝目录挂载时 cdnStates 含全部档位，这里只列实际承载过数据的。
     */
    internal fun cdnOpenedHostsDesc(): String {
        return currentCdnStates
            .filter { it.hasOpened() }
            .joinToString(prefix = "[", postfix = "]", separator = ", ") { state ->
                val host = state.currentHostUrl()?.let(CdnProfile::extractHost) ?: "?"
                "${if (state.isVideoStream) "v" else "a"}:$host:${state.streamBitrateBps / 1000}kbps"
            }
    }

    /**
     * 视频主承载流的 CDN state（供 CdnAdaptiveScheduler 的宿主快照采集）。
     * 无缝目录挂载时 cdnStates 含全部档位：取"最近一次收到字节最晚"的已 open 视频流
     *（= 当前真正承载画面的档位）。切档后旧档位的 state 仍排在前面但不再有 read，
     * 调度器若盯着它，EWMA 冻结在切档前的值，会按旧码率误判甚至错标好节点。
     * 按"最晚"而不是"最近窗口内"选：缓冲下满后二三十秒没有新字节是常态，窗口判断会误退回旧档位。
     */
    internal fun primaryVideoCdnState(): VideoPlayerCdnFailoverState? {
        val videoStates = currentCdnStates.filter { it.isVideoStream }
        return videoStates.filter { it.hasOpened() }.maxByOrNull { it.lastByteAtElapsedMs() }
            ?: videoStates.firstOrNull()
            ?: currentCdnStates.firstOrNull()
    }

    /**
     * 双宿主 onPlaybackStateChanged 的 CDN 健康分回流：
     * READY 首次记成功(+25)；BUFFERING 只记播放中途的 rebuffer(-55)——
     * 起播阶段（未 READY 过）由首帧看门狗负责，seek 引起的缓冲不是线路的锅。
     * 只归因到 video 主承载流的 state，不给其余清晰度/音轨候选洗白。
     * 同 host 的节流在 CdnProfile 内部（30s 一条）。
     */
    fun reportCdnPlaybackState(playbackState: Int, isSeeking: Boolean) {
        val primaryVideoState = currentCdnStates.firstOrNull { it.isVideoStream }
            ?: currentCdnStates.firstOrNull()
        if (playbackState == Player.STATE_BUFFERING && cdnSessionReadyRecorded) {
            // 诊断：播放中（READY 之后）的 BUFFERING 一律记一条，带原因线索——是否 seek、
            // 距上次无缝切档多久、实时缓冲水位与加载状态、已 open 流的 host。三判据救援
            // 不区分原因，卡顿归属（线路 / 切档 / 解码 / 调度器自身）靠这条与心跳对照判读。
        val nowMs = SystemClock.elapsedRealtime()
        AppLog.w(
            "PlaybackCdn",
            "cdn_diag rebuffer isSeeking=$isSeeking " +
                "sinceSeamlessSwitchMs=" +
                (if (lastSeamlessSwitchAtElapsedMs > 0L) nowMs - lastSeamlessSwitchAtElapsedMs else -1L) +
                " player={${livePlaybackDiagProvider?.invoke()?.format() ?: "n/a"}} opened=${cdnOpenedHostsDesc()}"
        )
        }
        when (playbackState) {
            Player.STATE_READY -> {
                disarmFirstFrameWatchdog()
                if (cdnSessionReadyRecorded) return
                cdnSessionReadyRecorded = true
                primaryVideoState?.currentHostUrl()?.let { url ->
                    CdnProfile.recordEvent(url, CdnProfile.CdnProfileEvent.READY)
                }
            }
            Player.STATE_BUFFERING -> {
                if (isSeeking || !cdnSessionReadyRecorded) return
                primaryVideoState?.currentHostUrl()?.let { url ->
                    CdnProfile.recordEvent(url, CdnProfile.CdnProfileEvent.BUFFERING)
                }
            }
        }
    }

    /** 起播后 2.5s 未 READY 视为首帧超时：记健康分并触发换线（对齐 BiliPai 看门狗）。 */
    private fun armFirstFrameWatchdog(request: PlaybackRequest) {
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
        cdnSessionReadyRecorded = false
        // 暂停态请求不会自然出首帧，监控无意义且换线 dispatch 会强制 playWhenReady=true，
        // 把暂停中的视频误播起来。
        if (!request.playWhenReady) return
        armedWatchdogResumePositionMs = request.seekPositionMs
        firstFrameWatchdogJob = viewModelScope.launch { fireFirstFrameWatchdogTimeout() }
    }

    /**
     * 看门狗到点：先判因，再决定是否换线。
     *
     * 峰米实测教训：4K AV1 续播首帧要 2.6s（CDN 仅 195ms，解码出帧 2.2s），2.5s 一刀切
     * 会把即将出帧的起播掐掉并换线重建，重建后又是 2.5s+，于是陷入"超时→重建→超时"
     * 死循环（23 秒 7 次 prepare），还把每个换到的机房节点都记成首帧超时。所以到点时
     * 若缓冲已够起播、或数据仍在到达，就不是线路问题：继续等，但有上限。
     *
     * 位置取宿主实时值优先：武装后 2.5s 内用户可能已主动 seek（新视频快进跳片头），
     * 武装时刻快照（新视频=0）会把用户 seek 的位置整体作废——换线重建从 0 起播，
     * 表现为"调进度时视频突然从头开始"。
     */
    private suspend fun fireFirstFrameWatchdogTimeout() {
        val armedAtMs = SystemClock.elapsedRealtime()
        delay(FIRST_FRAME_WATCHDOG_TIMEOUT_MS)
        var deferrals = 0
        val triage = StartupTriageState()
        while (true) {
            // READY 回调已 disarm 本 job，但协程取消是协作式的：到点瞬间可能与 READY 回调相邻
            if (cdnSessionReadyRecorded) return
            val diag = livePlaybackDiagProvider?.invoke()
            val nowMs = SystemClock.elapsedRealtime()
            val elapsedMs = nowMs - armedAtMs
            val dataHealthy = triage.isDataHealthy(
                diag = diag,
                nowMs = nowMs,
                hasRecentBytes = currentCdnStates.any { it.hasRecentBytes(FIRST_FRAME_DATA_FLOW_WINDOW_MS) }
            )
            if (elapsedMs < FIRST_FRAME_MAX_WAIT_MS && dataHealthy) {
                deferrals += 1
                AppLog.i(
                    "PlaybackCdn",
                    "cdn_diag first_frame_watchdog_deferred elapsedMs=$elapsedMs deferrals=$deferrals " +
                        "bufferedAheadMs=${diag?.bufferedAheadMs ?: -1L} opened=${cdnOpenedHostsDesc()}"
                )
                delay(FIRST_FRAME_RECHECK_INTERVAL_MS)
                continue
            }
            val liveMs = diag?.positionMs ?: 0L
            val resumePositionMs = if (liveMs > 0L) liveMs else armedWatchdogResumePositionMs
            AppLog.w(
                "PlaybackCdn",
                "cdn_health first_frame_timeout watchdog fired armedMs=$armedWatchdogResumePositionMs " +
                    "liveMs=$liveMs resumeMs=$resumePositionMs cdnStates=${currentCdnStates.size} " +
                    "elapsedMs=$elapsedMs deferrals=$deferrals dataHealthy=$dataHealthy " +
                    "player={${diag?.format() ?: "n/a"}} opened=${cdnOpenedHostsDesc()}"
            )
            if (!fallbackController.handleFirstFrameTimeout(resumePositionMs, dataHealthy)) {
                // 换线与刷新都未派发（候选/重试耗尽，或熔断）：放回原链，等 read 超时错误兜底。
                AppLog.w("PlaybackCdn", "first_frame_timeout: no fallback dispatched, wait for error chain")
            }
            return
        }
    }

    /**
     * 首帧迟迟不出时的起播判因状态：记录上一次检查点的缓冲水位，用来算缓冲的增速。
     *
     * 判"数据侧是否正常"要三条一起看：
     * - 缓冲前方已够起播 → 数据充足，是解码/初始化慢，换线无益；
     * - 已 open 的流最近没有新字节 → 断粮，该换线；
     * - 有字节在到、但两次检查之间缓冲增长不到实时的一半 → 慢而不断，等下去也攒不够起播量，
     *   同样按线路问题处理。只看"字节在到"会让这种线路白等到上限。
     *
     * 纯逻辑，JVM 可单测。
     */
    internal class StartupTriageState {
        private var lastAheadMs: Long = -1L
        private var lastCheckAtMs: Long = -1L

        fun isDataHealthy(
            diag: PlaybackDiag?,
            nowMs: Long,
            hasRecentBytes: Boolean,
            enoughBufferedMs: Long = FIRST_FRAME_ENOUGH_BUFFERED_MS
        ): Boolean {
            val aheadMs = diag?.bufferedAheadMs ?: -1L
            val lastAhead = lastAheadMs
            val lastCheckAt = lastCheckAtMs
            lastAheadMs = aheadMs
            lastCheckAtMs = nowMs
            if (aheadMs >= enoughBufferedMs) return true
            if (!hasRecentBytes) return false
            if (aheadMs >= 0L && lastAhead >= 0L && lastCheckAt > 0L) {
                val grewMs = aheadMs - lastAhead
                val spanMs = nowMs - lastCheckAt
                if (spanMs > 0L && grewMs * 2L < spanMs) return false
            }
            return true
        }
    }

    /**
     * 用户在起播期主动 seek：顺延看门狗计时，给 seek 后的重新缓冲留满 2.5s，
     * 避免剩余的几十毫秒计时在 seek 后瞬间开火换线、作废刚提交的 seek。
     * 仅在武装中生效（READY 后 job 已 disarm，调用是 no-op）。
     */
    fun extendFirstFrameWatchdogForUserSeek() {
        val job = firstFrameWatchdogJob ?: return
        job.cancel()
        firstFrameWatchdogJob = viewModelScope.launch { fireFirstFrameWatchdogTimeout() }
        AppLog.d("PlaybackCdn", "first_frame_watchdog extended for user seek")
    }

    private fun disarmFirstFrameWatchdog() {
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
    }


    private fun currentPlayRequestIdentity(): PlayRequestIdentity? {
        val cid = currentCid.takeIf { it > 0L } ?: return null
        return PlayRequestIdentity(
            aid = currentAid,
            bvid = currentBvid?.takeIf { it.isNotBlank() },
            cid = cid,
            epId = currentEpId?.takeIf { it > 0L }
        )
    }

    private fun PlaybackPreloadTarget.toPlayRequestIdentity(): PlayRequestIdentity? {
        val resolvedAid = aid?.takeIf { it > 0L }
        val resolvedBvid = bvid?.takeIf { it.isNotBlank() }
        val resolvedEpId = epId?.takeIf { it > 0L }
        if (resolvedAid == null && resolvedBvid.isNullOrBlank() && resolvedEpId == null) {
            return null
        }
        return PlayRequestIdentity(
            aid = resolvedAid,
            bvid = resolvedBvid,
            cid = cid.coerceAtLeast(0L),
            epId = resolvedEpId
        )
    }

    private fun consumePreloadedPlayback(
        identity: PlayRequestIdentity,
        preferLastPlayTime: Boolean,
        replaceInPlace: Boolean
    ): PreparedPlayback? {
        if (preferLastPlayTime || replaceInPlace) {
            AppLog.i(TAG, "playback_preload_skip_consume requested=$identity preferLast=$preferLastPlayTime replace=$replaceInPlace")
            return null
        }
        val preloaded = preloadedPlayback ?: run {
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "playback_preload_absent",
                message = "requested=$identity"
            )
            AppLog.i(TAG, "playback_preload_absent requested=$identity")
            return null
        }
        if (preloaded.preparedPlayback.identity != identity) {
            PlaybackStartupTrace.log(
                traceId = currentStartupTraceId,
                startElapsedMs = currentStartupTraceStartElapsedMs,
                step = "playback_preload_miss",
                message = "requested=$identity preloaded=${preloaded.preparedPlayback.identity} source=${preloaded.source}"
            )
            AppLog.i(TAG, "playback_preload_miss requested=$identity preloaded=${preloaded.preparedPlayback.identity} source=${preloaded.source}")
            return null
        }
        preloadedPlayback = null
        // 自动连播倒计时/抖音模式触发后必须直接播放，不能继承 ENDED/IDLE 阶段刷出来的暂停态。
        val effectivePlayWhenReady = if (
            preloaded.source == PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN
            || preloaded.source == PlaybackPreloadTarget.Source.DOUYIN_MODE
        ) {
            true
        } else {
            pendingPlayWhenReady
        }
        PlaybackStartupTrace.log(
            traceId = currentStartupTraceId,
            startElapsedMs = currentStartupTraceStartElapsedMs,
            step = "playback_preload_consumed",
            message = "cid=${identity.cid} epId=${identity.epId ?: 0L} source=${preloaded.source} " +
                "intentId=${preloaded.preparedPlayback.continuationIntentId.orEmpty()} " +
                "playWhenReady=$effectivePlayWhenReady " +
                "quality=${preloaded.preparedPlayback.selectionSnapshot.selectedQualityId} " +
                "codec=${preloaded.preparedPlayback.selectionSnapshot.selectedCodec}"
        )
        AppLog.i(
            TAG,
            "playback_preload_consumed requested=$identity source=${preloaded.source} playWhenReady=$effectivePlayWhenReady " +
                "quality=${preloaded.preparedPlayback.selectionSnapshot.selectedQualityId} " +
                "codec=${preloaded.preparedPlayback.selectionSnapshot.selectedCodec}"
        )
        return preloaded.preparedPlayback.copy(
            playWhenReady = effectivePlayWhenReady,
            replaceInPlace = false
        )
    }

    private fun clearPreloadedPlayback(cancelJob: Boolean) {
        if (preloadedPlayback != null || preloadingIdentity != null || preloadJob != null || douyinWarmupJob != null) {
            AppLog.i(
                TAG,
                "playback_preload_clear cancelJob=$cancelJob preloaded=${preloadedPlayback?.preparedPlayback?.identity} " +
                    "preloading=$preloadingIdentity hasJob=${preloadJob != null} hasWarmup=${douyinWarmupJob != null}"
            )
        }
        preloadedPlayback = null
        if (cancelJob) {
            preloadJob?.cancel()
            preloadJob = null
            preloadingIdentity = null
            danmakuController.cancelPreload()
            douyinWarmupJob?.cancel()
            douyinWarmupJob = null
        }
    }

    private fun clearPreloadedPlaybackIfDifferent(
        identity: PlayRequestIdentity?,
        cancelJob: Boolean
    ) {
        if (identity != null && preloadedPlayback?.preparedPlayback?.identity == identity) {
            AppLog.i(TAG, "playback_preload_preserve_preloaded identity=$identity")
            return
        }
        if (identity != null && preloadingIdentity == identity) {
            AppLog.i(TAG, "playback_preload_preserve_running identity=$identity")
            return
        }
        if (preloadedPlayback != null || preloadingIdentity != null) {
            AppLog.i(
                TAG,
                "playback_preload_clear_different target=$identity preloaded=${preloadedPlayback?.preparedPlayback?.identity} " +
                    "preloading=$preloadingIdentity cancelJob=$cancelJob"
            )
        }
        clearPreloadedPlayback(cancelJob = cancelJob)
    }

    private fun isActiveVideoLoad(loadGeneration: Long): Boolean {
        return loadGeneration == videoLoadGeneration &&
            com.mytvb.network.session.RequestSessionScope.isCurrent(activeRequestSession)
    }

    private fun shouldFallbackToUgcPlayback(response: Base2Response<*>): Boolean {
        if ((currentAid ?: 0L) <= 0L && currentBvid.isNullOrBlank()) {
            return false
        }
        val message = response.message.trim()
        return response.code == -404 ||
            message.contains("啥都木有") ||
            message.contains("啥都没有")
    }

    private fun loadPlayerExtras() {
        val cid = currentCid
        if (cid <= 0L) {
            _videoSnapshot.value = null
            return
        }
        AppLog.d(TAG, "viewpoints_trace extras_begin cid=$cid aid=$currentAid bvid=$currentBvid")

        viewModelScope.launch {
            val aid = currentAid
            val bvid = currentBvid
            val playerInfoDeferred = async {
                delay(750.milliseconds)
                playInfoGateway.requestPlayerInfoData(
                    aid = aid,
                    bvid = bvid,
                    cid = cid
                )
            }
            val snapshotDeferred = async {
                delay(2_500.milliseconds)
                playInfoGateway.requestVideoSnapshot(
                    aid = aid,
                    bvid = bvid,
                    cid = cid
                )
            }

            playerInfoDeferred.await()?.let { initialWrapper ->
                // playerInfo 整包归属校验：首帧后，这个请求会延迟 750ms 加网络往返后返回。
                // 如果请求期间切换视频，返回的数据包属于旧视频，应整体丢弃，避免字幕、蒙版和互动数据串台。
                // 与下方 snapshot 分支的陈旧性校验保持一致。
                if (currentCid != cid || currentAid != aid || currentBvid != bvid) {
                    AppLog.w(
                        TAG,
                        "subtitle_trace tracks_drop_source=playerInfo_stale " +
                            "reqCid=$cid reqBvid=$bvid curCid=$currentCid curBvid=$currentBvid"
                    )
                    return@let
                }
                var wrapper = initialWrapper
                var subtitleTracks = wrapper.subtitle?.subtitles.orEmpty()
                var detailTracks = subtitleController.subtitlesValue()
                var trustedTracks = trustedPlayerInfoSubtitleTracks(detailTracks, subtitleTracks)
                if (shouldRetryPlayerInfoSubtitleTracks(detailTracks, subtitleTracks)) {
                    AppLog.w(
                        TAG,
                        "subtitle_trace tracks_retry_source=playerInfo cid=$cid bvid=$bvid " +
                            "playerInfoCount=${subtitleTracks.size}"
                    )
                    delay(1_000.milliseconds)
                    val retryWrapper = playInfoGateway.requestPlayerInfoData(
                        aid = aid,
                        bvid = bvid,
                        cid = cid,
                        cacheBustTimestamp = System.currentTimeMillis()
                    )
                    if (currentCid != cid || currentAid != aid || currentBvid != bvid) {
                        AppLog.w(
                            TAG,
                            "subtitle_trace tracks_drop_source=playerInfo_retry_stale " +
                                "reqCid=$cid reqBvid=$bvid curCid=$currentCid curBvid=$currentBvid"
                        )
                        return@let
                    }
                    if (retryWrapper != null) {
                        wrapper = retryWrapper
                        subtitleTracks = wrapper.subtitle?.subtitles.orEmpty()
                        detailTracks = subtitleController.subtitlesValue()
                        trustedTracks = trustedPlayerInfoSubtitleTracks(detailTracks, subtitleTracks)
                    }
                }
                if (subtitleTracks.isNotEmpty()) {
                    AppLog.i(
                        TAG,
                        "subtitle_trace tracks_compare cid=$currentCid bvid=$currentBvid " +
                            "detailCount=${detailTracks.size} " +
                            "playerInfoCount=${subtitleTracks.size} " +
                            "trustedCount=${trustedTracks.size} " +
                            "detailTracks=${subtitleTracksSummary(detailTracks)} " +
                            "playerInfoTracks=${subtitleTracksSummary(subtitleTracks)}"
                    )
                    if (trustedTracks.isNotEmpty()) {
                        subtitleController.setSubtitles(trustedTracks)
                        AppLog.i(
                            TAG,
                            "subtitle_trace tracks_set_source=playerInfo cid=$currentCid bvid=$currentBvid " +
                                "count=${trustedTracks.size}"
                        )
                        subtitleController.maybeAutoSelectSubtitle()
                    } else {
                        AppLog.w(
                            TAG,
                            "subtitle_trace tracks_drop_source=playerInfo_unmatched cid=$currentCid " +
                                "bvid=$currentBvid"
                        )
                    }
                }
                val interaction = wrapper.interaction
                if (interaction != null && interaction.graphVersion > 0L && !currentBvid.isNullOrBlank() && (currentAid ?: 0L) > 0L) {
                    currentGraphVersion = interaction.graphVersion
                    VideoPlayerPlayInfoCache.markAsSteinsGate(currentBvid!!, currentCid)
                    // 仅在引擎未初始化（首次加载）时触发 loadInteractionInfo
                    // playInteractionChoice 已单独调用 loadInteractionInfo，避免竞态覆盖
                    if (interactionEngine.state.graphVersion == 0L) {
                        AppLog.d(TAG, "interaction: first load, graphVersion=${interaction.graphVersion}")
                        loadInteractionInfo(0L, interaction.graphVersion)
                    } else {
                        AppLog.d(TAG, "interaction: engine already initialized, skip reload")
                    }
                } else if (interaction == null) {
                    currentGraphVersion = 0L
                    _interactionModel.value = null
                    _interactionHiddenVars.value = null
                    interactionEngine.reset()
                    interactionRepository.clearCache()
                    interactionProgressRestored = false
                    interactionLoadingEdgeId = -1L
                }
                val dmMask = wrapper.dmMask
                if (dmMask != null && dmMask.maskUrl.isNotBlank()) {
                    danmakuController.applyDmMask(dmMask)
                } else {
                    danmakuController.applyDmMask(null)
                }
                _viewPoints.value = wrapper.viewPoints.orEmpty()
                AppLog.i(
                    TAG,
                    "viewpoints_trace applied cid=$cid vpCount=${wrapper.viewPoints?.size ?: -1} " +
                        "first=${wrapper.viewPoints?.firstOrNull()?.let { "${it.fromMs}-${it.toMs}ms ${it.content}" }}"
                )
            } ?: AppLog.e(TAG, "loadPlayerExtras failed: cid=$cid")

            val snapshot = snapshotDeferred.await()
            if (currentCid == cid && currentAid == aid && currentBvid == bvid) {
                _videoSnapshot.value = snapshot
            }
        }
    }

    private fun loadVideoSnapshot() {
        val cid = currentCid.takeIf { it > 0L } ?: run {
            _videoSnapshot.value = null
            return
        }
        val aid = currentAid
        val bvid = currentBvid
        if ((aid == null || aid <= 0L) && bvid.isNullOrBlank()) {
            _videoSnapshot.value = null
            return
        }

        viewModelScope.launch {
            val snapshot = playInfoGateway.requestVideoSnapshot(
                aid = aid,
                bvid = bvid,
                cid = cid
            )
            if (currentCid == cid && currentAid == aid && currentBvid == bvid) {
                _videoSnapshot.value = snapshot
            }
        }
    }

    private fun loadInteractionInfo(edgeId: Long = 0L, graphVersion: Long? = null) {
        val bvid = currentBvid ?: return
        val aid = currentAid ?: return
        val resolvedGraphVersion = graphVersion ?: currentGraphVersion
        if (resolvedGraphVersion <= 0L) return

        interactionLoadingEdgeId = edgeId
        AppLog.d(TAG, "loadInteractionInfo: edgeId=$edgeId, graphVersion=$resolvedGraphVersion")

        viewModelScope.launch {
            val model = interactionRepository.loadNode(bvid, aid, resolvedGraphVersion, edgeId)
            if (model == null) {
                AppLog.w(TAG, "loadInteractionInfo: failed to load node, edgeId=$edgeId")
                _interactionModel.value = null
                return@launch
            }

            // 防竞态：如果在此期间已有更新的 loadInteractionInfo 调用，丢弃本次结果
            if (interactionLoadingEdgeId != edgeId) {
                AppLog.w(TAG, "loadInteractionInfo: stale result for edgeId=$edgeId, current=${interactionLoadingEdgeId}")
                return@launch
            }

            if (edgeId == 0L) {
                interactionEngine.initialize(resolvedGraphVersion, model)
                AppLog.d(TAG, "loadInteractionInfo: initialized engine, edgeId=${model.edgeId}")
            } else {
                interactionEngine.processNode(model)
                AppLog.d(TAG, "loadInteractionInfo: processed node, edgeId=${model.edgeId}")
            }

            _interactionModel.value = model
            _interactionHiddenVars.value = model.hiddenVars

            // 预加载可见选项对应的下一跳节点。
            val questions = model.edges?.questions
            if (!questions.isNullOrEmpty()) {
                val visibleChoices = interactionEngine.getVisibleChoices(questions)
                val nextEdgeIds = visibleChoices.map { it.id }.distinct()
                if (nextEdgeIds.isNotEmpty()) {
                    interactionRepository.preloadNodes(bvid, aid, resolvedGraphVersion, nextEdgeIds)
                }
            }
        }
    }

    private fun capturePlaybackSnapshot(positionMs: Long, playWhenReady: Boolean) {
        pendingSeekPositionMs = positionMs.coerceAtLeast(0L)
        pendingPlayWhenReady = playWhenReady
    }

    private fun applySelectionSnapshot(snapshot: VideoPlayerStreamResolver.SelectionSnapshot) {
        selectedQualityId = snapshot.selectedQualityId
        selectedAudioId = snapshot.selectedAudioId
        selectedCodec = snapshot.selectedCodec
        // 编码偏好同步到 DefaultTrackSelector：应用层锁的编码要真正落到渲染器选轨上
        // （PR#104 遗留问题——此前 route plan 写 HEVC 实际却开 AV1 解码器）。
        PlayerInstancePool.setPreferredVideoCodec(selectedCodec)
        val audio = snapshot.audios.firstOrNull { it.id == selectedAudioId }
        AppLog.i(TAG, "applySelection: qualityId=$selectedQualityId audioId=$selectedAudioId " +
            "audioName=${audio?.name} audioCodecId=${audio?.codecId} audioBandwidth=${audio?.bandwidth} codec=$selectedCodec")
        _qualities.value = snapshot.qualities
        _selectedQuality.value = snapshot.qualities.firstOrNull { it.id == selectedQualityId }
        _audioQualities.value = snapshot.audios
        _selectedAudioQuality.value = snapshot.audios.firstOrNull { it.id == selectedAudioId }
        _videoCodecs.value = snapshot.codecs
        _selectedVideoCodec.value = snapshot.selectedCodec
    }

    private fun resolveSelectionSnapshot(
        playInfo: PlayInfoModel
    ): VideoPlayerStreamResolver.SelectionSnapshot? {
        val selectionSnapshot = streamResolver.resolveSelections(
            playInfo = playInfo,
            preferredQualityId = requestedQualityId ?: selectedQualityId,
            preferredAudioId = requestedAudioId ?: selectedAudioId,
            preferredCodec = requestedCodec ?: selectedCodec,
            hardwareSupportedCodecs = hardwareSupportedVideoCodecs
        )
        return selectionSnapshot.takeIf { it.selectedQualityId != null || it.selectedAudioId != null || it.selectedCodec != null }
    }









    // [诊断] 把字幕轨道列表压缩成 "lan=url尾段" 的短摘要，便于在日志里对照
    // detail 与 playerInfo 两个接口返回的轨道是否一致、是否串台。
    // url 只取最后一个 '/' 之后的部分并截断，避免日志被超长 url 淹没。


    private fun DetailSubtitleItem.toSubtitleInfoModel(): SubtitleInfoModel {
        return SubtitleInfoModel(
            id = id,
            idStr = "",
            lan = lan,
            lanDoc = lanDoc,
            isLock = isLock,
            subtitleUrl = subtitleUrl,
            type = type,
            aiStatus = aiStatus,
            aiType = aiType
        )
    }

    private fun isPgcPlayback(): Boolean {
        return (currentEpId ?: 0L) > 0L || (currentSeasonId ?: 0L) > 0L
    }

    private fun parseEpIdFromBangumiUrl(url: String): Long {
        if (!url.contains("/bangumi/play/ep")) return 0L
        return url.substringAfter("/bangumi/play/ep", "")
            .takeWhile { it.isDigit() }
            .toLongOrNull() ?: 0L
    }

    private fun parseSeasonIdFromBangumiUrl(url: String): Long {
        if (!url.contains("/bangumi/play/ss")) return 0L
        return url.substringAfter("/bangumi/play/ss", "")
            .takeWhile { it.isDigit() }
            .toLongOrNull() ?: 0L
    }

    private fun checkSponsorBlock(positionMs: Long) {
        val settings = currentSettings
        // 官方片头片尾与空降助手相互独立：任一在效即继续轮询
        val officialActive = officialClipsCid > 0L && officialClipsCid == currentCid
        if (!settings.sponsorBlockEnabled && !officialActive) return
        if (sponsorSkipPending) {
            if (positionMs >= pendingSeekPositionMs - 500L) {
                sponsorSkipPending = false
                pendingSeekPositionMs = positionMs
            }
            return
        }
        val officialResult = if (officialActive) {
            officialClipUseCase.checkPosition(positionMs, autoSkip = true)
        } else {
            null
        }
        val result = if (settings.sponsorBlockEnabled) {
            officialResult ?: sponsorBlockUseCase.checkPosition(positionMs, autoSkip = true)
        } else {
            officialResult
        }
        when {
            result == null -> {
                val current = _sponsorSkipState.value
                if (current is SponsorSkipUiState.ShowButton) {
                    _sponsorSkipState.value = SponsorSkipUiState.Hidden
                }
            }
            result.action == SponsorBlockUseCase.SkipAction.AUTO_SKIP -> {
                val targetMs = SponsorSkipTargetPolicy.resolveSkipTargetPositionMs(
                    requestedMs = result.segment.endTimeMs,
                    durationMs = duration.value,
                    category = result.segment.category
                )
                AppLog.i(
                    TAG,
                    "sponsor_auto_skip category=${result.segment.category} " +
                        "range=[${result.segment.startTimeMs},${result.segment.endTimeMs}] " +
                        "targetMs=$targetMs durationMs=${duration.value}"
                )
                _sponsorSkipState.value = SponsorSkipUiState.AutoSkipped(result.segment, targetMs)
                pendingSeekPositionMs = targetMs
                sponsorSkipPending = true
            }
            result.action == SponsorBlockUseCase.SkipAction.MUTE -> {
                AppLog.i(
                    TAG,
                    "sponsor_mute category=${result.segment.category} " +
                        "untilMs=${result.segment.endTimeMs}"
                )
                _sponsorSkipState.value = SponsorSkipUiState.Muted(result.segment)
            }
            result.action == SponsorBlockUseCase.SkipAction.SHOW_BUTTON -> {
                _sponsorSkipState.value = SponsorSkipUiState.ShowButton(result.segment)
            }
        }
    }

    fun sponsorUserSeek(positionMs: Long) {
        sponsorBlockUseCase.onUserSeek(positionMs)
        if (officialClipsCid > 0L && officialClipsCid == currentCid) {
            officialClipUseCase.onUserSeek(positionMs)
            // 用户主动拖回官方片头/片尾段内 = 想看，本集内不再自动跳该段
            val officialSegments = officialClipUseCase.getSegments()
            val landedInOfficial = officialSegments.any { positionMs >= it.startTimeMs && positionMs < it.endTimeMs }
            if (landedInOfficial) {
                officialClipUseCase.dismissCurrent()
            }
        }
        _sponsorSkipState.value = SponsorSkipUiState.Hidden
    }

    /**
     * VM 销毁即摘除持有宿主 Activity 的回调：livePlaybackDiagProvider 与 danmakuController.onDmMaskReady
     * 均由 Activity 以捕获 this 的 lambda 挂入，VM 被静态缓存链（cachedPlaybacks → mediaSource →
     * DataSource.Factory）引用期间会把 Activity 连坐滞留（heap dump 实证泄漏）。
     * cachedPlaybacks 本身是 companion 静态缓存（退出 2 分钟内重进秒开），有意跨实例保留，不在此清理。
     */
    override fun onCleared() {
        livePlaybackDiagProvider = null
        danmakuController.onDmMaskReady = null
        super.onCleared()
    }
}




