package com.mytvb.feature.player.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import com.mytvb.MyBLBLApplication
import com.mytvb.R
import com.mytvb.core.common.app.WebProcessReaper
import com.mytvb.core.common.log.AppLog

/**
 * 后台播放前台服务。
 *
 * 把 [PlaybackSessionCoordinator] 当前持有的 MediaSession 注册进 MediaSessionService，
 * 以 foregroundServiceType=mediaPlayback 在后台保持播放；通知与系统媒体控件由 media3 托管。
 *
 * 启动时机：宿主进入后台且「后台播放」开关开启（见各宿主的 onStop/onPause）。
 * 前台播放不启动本服务，避免常驻通知。
 */
open class PlaybackService : MediaSessionService() {

    /** 前台通知 ID：子类按进程覆写（主进程 4101 / :web 进程 4102），避免跨进程互相顶掉。 */
    protected open val notificationId: Int = 4101

    private lateinit var notificationProvider: PlaybackNotificationProvider

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
        notificationProvider = PlaybackNotificationProvider(this, notificationId)
        setMediaNotificationProvider(notificationProvider)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        PlaybackSessionCoordinator.currentSession()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = PlaybackSessionCoordinator.currentSession()
        if (session == null) {
            // 用 startService（非 startForegroundService）启动，没有 5 秒 startForeground 契约，
            // 拿不到 session 时直接退出是安全的；mediaPlayback 类型在无 active session 时
            // startForeground 本身就会失败，硬起反而会崩。
            // #211：但本服务经 exported intent-filter 暴露给系统（MediaSessionService），
            // 车机/系统媒体按键会用 startForegroundService 外部拉起，进程刚重建时拿不到
            // session 也会走进这条分支——此时 5 秒契约已生效，必须先 post 一条最小通知
            // 再立即移除收尾，否则系统以 RemoteServiceException 杀进程。
            // Android 14+ 理论上有 mediaPlayback 类型校验（无 active session 拒 startForeground），
            // 但实测 MuMu Android 15 并未拒、契约直接履行成功；若个别 ROM 拒绝，
            // runCatching 兜住记日志，契约无法履行属残余风险。
            AppLog.w(TAG, "no session, stop self")
            runCatching {
                startForeground(notificationId, buildForegroundContractNotification())
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }.onFailure { AppLog.w(TAG, "fgs contract startForeground failed", it) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runCatching { addSession(session) }
            .onFailure { AppLog.w(TAG, "addSession failed", it) }
        runCatching {
            startForeground(notificationId, notificationProvider.buildNotification())
        }.onFailure { AppLog.w(TAG, "startForeground failed", it) }
        AppLog.i(TAG, "foreground started title=${PlaybackSessionCoordinator.nowPlaying?.title}")
        return super.onStartCommand(intent, flags, startId)
    }

    fun refreshNotification() {
        if (PlaybackSessionCoordinator.currentSession() == null) return
        runCatching {
            startForeground(notificationId, notificationProvider.buildNotification())
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (PlaybackSessionCoordinator.stopForTaskRemovedIfRequested()) {
            stopSelf()
            return
        }
        // 用户从最近任务划掉 App：仍在播放则继续（后台播放语义），否则退出。
        val playing = PlaybackSessionCoordinator.currentSession()?.player?.isPlaying == true
        if (playing) super.onTaskRemoved(rootIntent) else stopSelf()
    }

    override fun onDestroy() {
        PlaybackSessionCoordinator.currentSession()?.let { runCatching { removeSession(it) } }
        if (instance === this) instance = null
        super.onDestroy()
        // instance 已置空：此时若 :web 进程已无页面（后台播放停止且无页面），立即回收整个进程；
        // 用同步版而非延迟版——进程随即进入缓存态可能被冻结，延迟退出会永远跑不到
        WebProcessReaper.exitIfIdleNow(this)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.background_playback),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
    }

    /** 无 session 时的最小前台契约通知（#211）：仅用于履行 startForegroundService 的 5 秒契约，post 后立即移除。 */
    private fun buildForegroundContractNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.background_playback))
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .build()

    companion object {
        private const val TAG = "PlaybackService"
        const val CHANNEL_ID = "myblbl_playback"

        @Volatile
        private var instance: PlaybackService? = null

        /** 本进程是否有运行中的播放服务（onCreate 赋值 / onDestroy 置空），供 :web 进程回收器判断 */
        fun hasRunningInstance(): Boolean = instance != null

        /** 宿主进入后台且后台播放开启时调用；必须已有 MediaSession 且挂的正是当前 player。 */
        fun start(context: Context) {
            if (PlaybackSessionCoordinator.currentSession() == null) return
            val appContext = context.applicationContext
            // :web 进程的 MediaSession 挂在本进程静态区，只有同进程的 CctvPlaybackService
            // 能读到 currentSession()；主进程仍走 PlaybackService。
            val serviceClass =
                if (MyBLBLApplication.isWebProcess()) CctvPlaybackService::class.java
                else PlaybackService::class.java
            val intent = Intent(appContext, serviceClass)
            // 刻意用 startService 而非 startForegroundService：后者一旦被调用，AMS 就强制要求
            // 5 秒内 startForeground，而「切后台后立刻退出播放页」会把 session 提前解绑，
            // mediaPlayback 类型拿不到 active session 时 startForeground 必失败，最终进程崩溃
            //（实测 ForegroundServiceDidNotStartInTimeException）。onStop 仍在前台可见性宽限期，
            // startService 通常被放行；被系统拒绝时也只是不保活，播放本身不受影响。
            runCatching { appContext.startService(intent) }
                .onFailure {
                    AppLog.w(TAG, "startService rejected, playback continues in-process", it)
                }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            // 与 start() 一致按进程选择组件：stopService 若指定另一进程的组件，
            // 会把那个进程正在运行的前台服务停掉（跨进程误停后台播放）。
            // 对未启动的组件 stopService 是空操作。
            val serviceClass =
                if (MyBLBLApplication.isWebProcess()) CctvPlaybackService::class.java
                else PlaybackService::class.java
            runCatching { appContext.stopService(Intent(appContext, serviceClass)) }
        }

        fun refresh() {
            instance?.refreshNotification()
        }
    }
}

/**
 * 极简媒体通知：标题/副标题取协调器登记的当前播放信息。
 * 电视端通知栏不常驻，通知主要承担「前台服务载体 + 点击回播放页」。
 */
private class PlaybackNotificationProvider(
    private val context: Context,
    private val notificationId: Int
) : MediaNotification.Provider {

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback
    ): MediaNotification =
        MediaNotification(notificationId, buildNotification())

    override fun handleCustomCommand(
        mediaSession: MediaSession,
        action: String,
        extras: Bundle
    ): Boolean = false

    fun buildNotification(): Notification {
        val info = PlaybackSessionCoordinator.nowPlaying
        val builder = NotificationCompat.Builder(context, PlaybackService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(info?.title ?: context.getString(R.string.background_playback))
            .setContentText(info?.artist.orEmpty())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        PlaybackSessionCoordinator.openAppIntent?.let(builder::setContentIntent)
        return builder.build()
    }
}
