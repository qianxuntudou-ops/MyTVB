package com.mytvb.feature.radio.player

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.player.PlayerInstancePool
import com.mytvb.feature.player.PlayerPlaybackPolicy
import com.mytvb.feature.player.session.PlaybackService
import com.mytvb.feature.player.session.PlaybackSessionCoordinator
import com.mytvb.feature.player.session.PlaybackSessionInfo
import com.mytvb.feature.radio.data.RadioCatalogRepository
import com.mytvb.feature.radio.model.RadioStation
import com.mytvb.ui.activity.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeoutException

/**
 * 收音机纯音频播放控制器：
 * - 单例持有无 Surface 的 ExoPlayer（音频焦点托管 + 耳机拔出暂停 + 网络唤醒锁）；
 * - 切台前检查签名安全窗口，遇错按 [RadioFallbackPolicy] 自动续签重试或换备线；
 * - 看门狗监控起播/重缓冲超时，前后台通过 [ProcessLifecycleOwner] 衔接 [PlaybackSessionCoordinator]。
 */
class RadioPlayerController(
    private val context: Context,
    private val repository: RadioCatalogRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val watchdogTimeoutMs: Long = 20_000L,
    /** 屏幕亮灭探测，可注入测试；默认读 PowerManager.isInteractive，拿不到按亮屏处理（维持原超时行为）。 */
    internal val isScreenInteractive: () -> Boolean = {
        (context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true
    },
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(RadioPlaybackState())
    val state: StateFlow<RadioPlaybackState> = _state.asStateFlow()

    private var playerInitialized = false
    private var generation: Long = 0L
    private var currentStation: RadioStation? = null
    private var currentSourceIndex: Int = 0
    private var alreadyRefreshed: Boolean = false
    private var hasStarted: Boolean = false
    private var watchdogRunnable: Runnable? = null

    /** 看门狗到期分流：息屏冻结自续 / 亮屏照常换线失败（机制见 [RadioWatchdogGate]）。 */
    private val watchdogGate = RadioWatchdogGate(
        isScreenInteractive = isScreenInteractive,
        onSuspend = {
            AppLog.w(
                TAG,
                "radio_watchdog suspend screen_off: 息屏限网冻结换线，自续 ${watchdogTimeoutMs}ms " +
                    "台=${currentStation?.name} 线路=${currentSourceIndex + 1}",
            )
            armWatchdog()
        },
        onExpire = {
            handleError(TimeoutException("线路 ${currentSourceIndex + 1} ${watchdogTimeoutMs}ms 内未起播"))
        },
    )

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) return
            cancelWatchdog()
            hasStarted = true
            val cur = _state.value
            if (cur.station != null) {
                _state.value = cur.copy(
                    status = RadioPlaybackStatus.PLAYING,
                    buffering = false,
                )
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_IDLE -> {
                    cancelWatchdog()
                }

                Player.STATE_READY -> {
                    cancelWatchdog()
                    hasStarted = true
                    val cur = _state.value
                    if (cur.station != null) {
                        _state.value = cur.copy(
                            status = if (player.playWhenReady) {
                                RadioPlaybackStatus.PLAYING
                            } else {
                                RadioPlaybackStatus.PAUSED
                            },
                            buffering = false,
                        )
                    }
                }

                Player.STATE_BUFFERING -> {
                    val cur = _state.value
                    if (cur.station != null && hasStarted) {
                        _state.value = cur.copy(buffering = true)
                        if (player.playWhenReady) {
                            armWatchdog()
                        }
                    }
                }

                Player.STATE_ENDED -> {
                    if (currentStation != null) {
                        handleError(IllegalStateException("直播流意外结束"))
                    }
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                cancelWatchdog()
                val cur = _state.value
                if (cur.station != null &&
                    cur.status != RadioPlaybackStatus.IDLE &&
                    cur.status != RadioPlaybackStatus.ERROR
                ) {
                    _state.value = cur.copy(
                        status = RadioPlaybackStatus.PAUSED,
                        buffering = false,
                    )
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            handleError(error)
        }
    }

    @OptIn(UnstableApi::class)
    private val player: ExoPlayer by lazy {
        playerInitialized = true
        ExoPlayer.Builder(appContext)
            .setRenderersFactory(PlayerInstancePool.createRenderersFactory(appContext))
            .setLoadControl(
                // 电台低码率(64k~192k)对网络抖动敏感,旧 5s/15s/1.5s/3s 是全项目最薄一档:
                // 重缓冲只攒 3s 就续播,网络抖动即"播 3 秒断一次"的周期性卡顿
                // (2026-12-11 MuMu 实测播放 4 分钟进 BUFFERING 17 次 + AudioFlinger write blocked)。
                // 对齐直播档加厚,重缓冲攒 8s 再续播,同视频侧 issue#114 3s→10s 教训
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(10_000, 30_000, 1_500, 8_000)
                    .build()
            )
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { p ->
                PlayerPlaybackPolicy.apply(p)
                p.addListener(playerListener)
                // 视频侧 underrun 监听在 PlayerActivity,电台链路原本没有(只能靠 logcat AudioTrack 侧取证),
                // 补齐音频断供计数,局域网日志页可直接定位卡顿
                p.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioUnderrun(
                        eventTime: AnalyticsListener.EventTime,
                        bufferSize: Int,
                        bufferSizeMs: Long,
                        elapsedSinceLastFeedMs: Long
                    ) {
                        AppLog.w(
                            TAG,
                            "audio_underrun pos=${eventTime.eventPlaybackPositionMs}ms " +
                                "bufferSizeMs=$bufferSizeMs 台=${currentStation?.name}"
                        )
                    }
                })
            }
    }

    private val processLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            if (!playerInitialized) return
            if (_state.value.status != RadioPlaybackStatus.ERROR && (player.playWhenReady || player.isPlaying)) {
                PlaybackSessionCoordinator.startBackgroundIfAttached(
                    context = appContext,
                    player = player,
                    ignoreSetting = true,
                )
            }
        }

        override fun onStart(owner: LifecycleOwner) {
            if (playerInitialized && PlaybackSessionCoordinator.isAttachedTo(player)) {
                PlaybackService.stop(appContext)
            }
        }
    }

    init {
        val register = {
            ProcessLifecycleOwner.get().lifecycle.addObserver(processLifecycleObserver)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            register()
        } else {
            mainHandler.post(register)
        }
    }

    /** 切台：从第 0 条线路起播。播放前若目录已超过签名安全窗口先续签。 */
    fun play(station: RadioStation) {
        playInternal(station, 0)
    }

    /** 起播指定电台的 [startIndex] 线路。播放前若目录已超过签名安全窗口先续签。 */
    private fun playInternal(station: RadioStation, startIndex: Int) {
        val currentGeneration = ++generation
        cancelWatchdog()
        alreadyRefreshed = false
        hasStarted = false
        currentStation = station
        currentSourceIndex = startIndex
        if (playerInitialized) {
            player.stop()
        }
        _state.value = RadioPlaybackState(
            station = station,
            sourceIndex = startIndex,
            status = RadioPlaybackStatus.CONNECTING,
            buffering = false,
        )
        scope.launch {
            val fresh = if (repository.needsRefresh(station)) {
                try {
                    repository.refresh(station)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w(TAG, "续签失败，先用原地址试: ${station.name}", e)
                    station
                }
            } else {
                station
            }
            if (generation != currentGeneration) return@launch
            startSource(fresh, startIndex)
        }
    }

    fun togglePlayPause() {
        if (!playerInitialized || currentStation == null) return
        if (player.playWhenReady && _state.value.status != RadioPlaybackStatus.ERROR) {
            pause()
        } else {
            resume()
        }
    }

    fun pause() {
        if (currentStation == null) return
        generation++
        cancelWatchdog()
        if (playerInitialized) {
            player.playWhenReady = false
        }
    }

    fun resume() {
        if (_state.value.status == RadioPlaybackStatus.ERROR) {
            currentStation?.let { play(it) }
            return
        }
        val station = currentStation ?: return
        if (!playerInitialized) return
        val p = player
        if (!PlaybackSessionCoordinator.isAttachedTo(p)) {
            attachSession(station)
        }
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) {
            startSource(station, currentSourceIndex)
        } else {
            p.playWhenReady = true
            if (p.playbackState == Player.STATE_BUFFERING) {
                _state.value = _state.value.copy(
                    status = RadioPlaybackStatus.PLAYING,
                    buffering = true,
                )
                armWatchdog()
            }
        }
    }

    /** 停播、从协调器卸下、状态归 IDLE */
    fun stop() {
        generation++
        cancelWatchdog()
        val hadPlayer = playerInitialized
        currentStation = null
        currentSourceIndex = 0
        alreadyRefreshed = false
        hasStarted = false
        _state.value = RadioPlaybackState()
        if (hadPlayer) {
            if (PlaybackSessionCoordinator.isAttachedTo(player)) {
                PlaybackService.stop(appContext)
            }
            PlaybackSessionCoordinator.detach(player)
            player.stop()
        }
    }

    private fun startSource(station: RadioStation, index: Int) {
        val source = station.sources.getOrNull(index)
        if (source == null) {
            markFailed(station, IllegalStateException("电台无可用线路: ${station.name}"))
            return
        }
        currentStation = station
        currentSourceIndex = index
        hasStarted = false
        val p = player
        p.stop()
        p.setMediaItem(MediaItem.fromUri(source.url))
        p.prepare()
        p.playWhenReady = true
        _state.value = RadioPlaybackState(
            station = station,
            sourceIndex = index,
            status = RadioPlaybackStatus.CONNECTING,
            buffering = false,
        )
        armWatchdog()
        attachSession(station)
    }

    private fun attachSession(station: RadioStation) {
        PlaybackSessionCoordinator.attach(
            context = appContext,
            player = player,
            info = PlaybackSessionInfo(
                title = station.name,
                artist = station.program,
                isLive = true,
            ),
            activityIntent = openAppIntent(),
            stopOnTaskRemoved = true,
            onTaskRemovedStop = { stop() },
        )
    }

    private fun openAppIntent(): Intent =
        Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun handleError(error: Throwable) {
        val station = currentStation ?: return
        val src = station.sources.getOrNull(currentSourceIndex) ?: return
        val code = findHttpCode(error)
        val currentGeneration = generation
        when (val decision = RadioFallbackPolicy.decide(
            httpCode = code,
            sourceSigned = src.signed,
            alreadyRefreshed = alreadyRefreshed,
            sourceIndex = currentSourceIndex,
            sourceCount = station.sources.size,
        )) {
            RadioFallbackDecision.RefreshAndRetry -> {
                alreadyRefreshed = true
                cancelWatchdog()
                AppLog.w(TAG, "403 续签重试: ${station.name} 线路 ${currentSourceIndex + 1}", error)
                scope.launch {
                    val fresh = try {
                        repository.refresh(station)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.w(TAG, "续签失败换下一线路: ${station.name}", e)
                        if (generation == currentGeneration) {
                            fallbackToNextOrFail(station, e)
                        }
                        return@launch
                    }
                    if (generation != currentGeneration) return@launch
                    if (fresh.sources.isEmpty()) {
                        markFailed(fresh, error)
                        return@launch
                    }
                    val targetIndex = currentSourceIndex.coerceIn(0, fresh.sources.size - 1)
                    startSource(fresh, targetIndex)
                }
            }

            is RadioFallbackDecision.NextSource -> {
                AppLog.w(
                    TAG,
                    "换线路 → ${decision.index + 1}/${station.sources.size}: ${station.name}",
                    error,
                )
                startSource(station, decision.index)
            }

            RadioFallbackDecision.Fail -> {
                markFailed(station, error)
            }
        }
    }

    private fun fallbackToNextOrFail(station: RadioStation, error: Throwable) {
        when (val decision = RadioFallbackPolicy.decide(
            httpCode = null,
            sourceSigned = false,
            alreadyRefreshed = true,
            sourceIndex = currentSourceIndex,
            sourceCount = station.sources.size,
        )) {
            is RadioFallbackDecision.NextSource -> {
                AppLog.w(
                    TAG,
                    "换线路 → ${decision.index + 1}/${station.sources.size}: ${station.name}",
                    error,
                )
                startSource(station, decision.index)
            }

            RadioFallbackDecision.Fail,
            RadioFallbackDecision.RefreshAndRetry -> {
                markFailed(station, error)
            }
        }
    }

    private fun markFailed(station: RadioStation, error: Throwable) {
        cancelWatchdog()
        if (playerInitialized) {
            // 全线路失败要连同后台播放一起收尾：照 stop() 的现成停止路径先停服务、释放 session，
            // 否则息屏后台播放失败后前台服务与通知残留。前台失败时 session 未挂：
            // isAttachedTo=false 不动服务，detach() 对无会话是幂等空操作，无副作用。
            if (PlaybackSessionCoordinator.isAttachedTo(player)) {
                PlaybackService.stop(appContext)
            }
            PlaybackSessionCoordinator.detach(player)
            player.playWhenReady = false
            player.stop()
        }
        _state.value = _state.value.copy(
            status = RadioPlaybackStatus.ERROR,
            buffering = false,
        )
        AppLog.w(TAG, "全部线路失败: ${station.name}", error)
    }

    private fun armWatchdog() {
        cancelWatchdog()
        val expectedGeneration = generation
        val expectedIndex = currentSourceIndex
        val runnable = Runnable {
            watchdogRunnable = null
            if (generation != expectedGeneration || currentSourceIndex != expectedIndex) return@Runnable
            watchdogGate.onTimeout()
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, watchdogTimeoutMs)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    companion object {
        private const val TAG = "RadioPlayer"

        /** 进程级单例（照 PlaybackSessionCoordinator 形态） */
        val instance: RadioPlayerController by lazy {
            RadioPlayerController(
                KoinPlatform.getKoin().get<Context>().applicationContext,
                RadioCatalogRepository.instance,
            )
        }

        /** 沿 cause 链找 HTTP 状态码（HttpDataSource.InvalidResponseCodeException.responseCode），无则 null；用 identity 集合防环。 */
        @OptIn(UnstableApi::class)
        fun findHttpCode(error: Throwable): Int? {
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            while (current != null && visited.add(current)) {
                if (current is HttpDataSource.InvalidResponseCodeException) {
                    return current.responseCode
                }
                current = current.cause
            }
            return null
        }
    }
}

/**
 * 看门狗到期分流（无 Android 依赖，单测直测）：
 * 电视息屏待机时系统限网，流迟迟起不来不代表线路坏——息屏中到期走 [onSuspend]
 * （宿主自续同长看门狗，不 handleError/markFailed），亮屏走 [onExpire] 照常换线/失败。
 * 每次到期重新判定，亮屏后下一次到期自然恢复前台行为，无需额外恢复逻辑。
 */
internal class RadioWatchdogGate(
    private val isScreenInteractive: () -> Boolean,
    private val onSuspend: () -> Unit,
    private val onExpire: () -> Unit,
) {
    fun onTimeout() {
        if (isScreenInteractive()) {
            onExpire()
        } else {
            onSuspend()
        }
    }
}
