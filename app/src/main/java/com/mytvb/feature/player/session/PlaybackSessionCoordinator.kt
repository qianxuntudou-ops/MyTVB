package com.mytvb.feature.player.session

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.settings.PlayerSettingsStore
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 媒体通知展示用的当前播放信息。由各宿主在起播/切集时提供，不依赖 player.mediaMetadata。
 */
data class PlaybackSessionInfo(
    val title: String,
    val artist: String = "",
    val isLive: Boolean = false
)

/**
 * 全局播放会话协调器。
 *
 * 把各宿主正在使用的 ExoPlayer 包进一个 MediaSession，供 [PlaybackService] 在切后台时
 * 以 mediaPlayback 前台服务托管。约定：
 *  - 同一时刻只包「当前正在播」的那一个 player，换 player 前必须先 [detach]；
 *  - 宿主释放 player / 退出播放页时必须 [detach]（传玩家实例做身份校验），
 *    否则 session 会攥住已 release 的实例；
 *  - 前台播放不启动 Service（不弹通知），仅在「后台播放」开启且宿主进入后台时启动。
 */
object PlaybackSessionCoordinator {

    private const val TAG = "PlaybackSession"
    private const val REQUEST_CODE_OPEN = 4101

    @Volatile
    private var session: MediaSession? = null

    @Volatile
    private var attachedPlayer: Player? = null

    @Volatile
    private var forwardingPlayer: MetadataForwardingPlayer? = null

    @Volatile
    var nowPlaying: PlaybackSessionInfo? = null
        private set

    @Volatile
    var openAppIntent: PendingIntent? = null
        private set

    /** 划掉最近任务时是否连播放一起停。电台直播流传 true；默认 false = 既有「在播就继续」。detach 时重置 false 并清空回调。 */
    @Volatile
    var stopOnTaskRemoved: Boolean = false
        private set

    @Volatile
    private var onTaskRemovedStop: (() -> Unit)? = null

    fun currentSession(): MediaSession? = session

    fun currentPlayer(): Player? = attachedPlayer

    fun isAttachedTo(player: Player?): Boolean = player != null && attachedPlayer === player

    /** 若当前会话要求划掉任务即停：执行回调并返回 true；否则 false。只给 PlaybackService.onTaskRemoved 调用。 */
    fun stopForTaskRemovedIfRequested(): Boolean {
        if (!stopOnTaskRemoved) return false
        val callback = onTaskRemovedStop
        stopOnTaskRemoved = false
        onTaskRemovedStop = null
        callback?.invoke()
        return true
    }

    /**
     * 把 player 挂到媒体会话。player 未变时只刷新展示信息。
     *
     * @param activityIntent 点击媒体通知回到播放页的 Intent；null 时通知不可点击。
     */
    @OptIn(UnstableApi::class)
    fun attach(
        context: Context,
        player: Player,
        info: PlaybackSessionInfo?,
        activityIntent: Intent? = null,
        stopOnTaskRemoved: Boolean = false,
        onTaskRemovedStop: (() -> Unit)? = null,
    ) {
        if (session != null && attachedPlayer === player) {
            nowPlaying = info
            info?.let { forwardingPlayer?.updateMetadata(it.toMediaMetadata()) }
            this.stopOnTaskRemoved = stopOnTaskRemoved
            this.onTaskRemovedStop = onTaskRemovedStop
            return
        }
        detach()
        val appContext = context.applicationContext
        openAppIntent = activityIntent?.let {
            PendingIntent.getActivity(
                appContext,
                REQUEST_CODE_OPEN,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val wrapper = MetadataForwardingPlayer(player).apply {
            info?.let { updateMetadata(it.toMediaMetadata()) }
        }
        val builder = MediaSession.Builder(appContext, wrapper)
        openAppIntent?.let(builder::setSessionActivity)
        session = builder.build()
        forwardingPlayer = wrapper
        attachedPlayer = player
        nowPlaying = info
        this.stopOnTaskRemoved = stopOnTaskRemoved
        this.onTaskRemovedStop = onTaskRemovedStop
        AppLog.i(TAG, "attach player=${player.hashCode()} title=${info?.title}")
    }

    @OptIn(UnstableApi::class)
    fun updateInfo(info: PlaybackSessionInfo?) {
        nowPlaying = info
        info?.let { forwardingPlayer?.updateMetadata(it.toMediaMetadata()) }
    }

    /** player 传 null = 无条件解绑；传具体实例时只有身份匹配才解绑，避免误杀新会话。 */
    fun detach(player: Player? = null) {
        val target = attachedPlayer
        if (player != null && target != null && player !== target) return
        if (target == null && session == null) return
        runCatching { session?.release() }
            .onFailure { AppLog.w(TAG, "release session failed", it) }
        session = null
        forwardingPlayer = null
        attachedPlayer = null
        nowPlaying = null
        openAppIntent = null
        stopOnTaskRemoved = false
        onTaskRemovedStop = null
        AppLog.i(TAG, "detach player=${target?.hashCode()}")
    }

    /** 「后台播放」开关实时读取（设置页切换后无需重进播放页）。 */
    fun isBackgroundPlaybackEnabled(context: Context): Boolean =
        PlayerSettingsStore.load(context).backgroundPlayback

    /**
     * 仅在「开关开启（或 ignoreSetting=true）+ 当前 player 确实挂在本会话上」时启动后台服务。
     *
     * 直接调 [PlaybackService.start] 存在竞态：切后台后立刻退出播放页会在 Service 启动前
     * detach，Service 拿不到 session 又必须满足 startForeground 契约（实测会抛
     * ForegroundServiceDidNotStartInTimeException 崩溃）。这里用身份校验把窗口关掉。
     */
    fun startBackgroundIfAttached(
        context: Context,
        player: Player?,
        ignoreSetting: Boolean = false,
    ): Boolean {
        if (player == null) return false
        if (!ignoreSetting && !isBackgroundPlaybackEnabled(context)) return false
        if (session == null || attachedPlayer !== player) return false
        PlaybackService.start(context)
        return true
    }

    private fun PlaybackSessionInfo.toMediaMetadata(): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .apply {
                if (isLive) {
                    setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                }
            }
            .build()

    /**
     * Media3 [Player.mediaMetadata] 为只读属性，通过 [ForwardingPlayer] 向 [MediaSession]
     * 透出协调器登记的标题/作者/电台类型，不改动底层 player 的 MediaSource/MediaItem。
     */
    @OptIn(UnstableApi::class)
    private class MetadataForwardingPlayer(
        player: Player,
    ) : ForwardingPlayer(player) {
        @Volatile
        private var overrideMetadata: MediaMetadata? = null
        private val listeners = CopyOnWriteArraySet<Player.Listener>()

        override fun addListener(listener: Player.Listener) {
            listeners.add(listener)
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            listeners.remove(listener)
            super.removeListener(listener)
        }

        override fun getMediaMetadata(): MediaMetadata =
            overrideMetadata ?: super.getMediaMetadata()

        fun updateMetadata(metadata: MediaMetadata?) {
            overrideMetadata = metadata
            val effective = metadata ?: super.getMediaMetadata()
            listeners.forEach { it.onMediaMetadataChanged(effective) }
        }
    }
}
