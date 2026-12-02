package com.mytvb.feature.player.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import com.mytvb.R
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
class PlaybackService : MediaSessionService() {

    private lateinit var notificationProvider: PlaybackNotificationProvider

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
        notificationProvider = PlaybackNotificationProvider(this)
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
            AppLog.w(TAG, "no session, stop self")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runCatching { addSession(session) }
            .onFailure { AppLog.w(TAG, "addSession failed", it) }
        runCatching {
            startForeground(NOTIFICATION_ID, notificationProvider.buildNotification())
        }.onFailure { AppLog.w(TAG, "startForeground failed", it) }
        AppLog.i(TAG, "foreground started title=${PlaybackSessionCoordinator.nowPlaying?.title}")
        return super.onStartCommand(intent, flags, startId)
    }

    fun refreshNotification() {
        if (PlaybackSessionCoordinator.currentSession() == null) return
        runCatching {
            startForeground(NOTIFICATION_ID, notificationProvider.buildNotification())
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

    companion object {
        private const val TAG = "PlaybackService"
        const val CHANNEL_ID = "myblbl_playback"
        const val NOTIFICATION_ID = 4101

        @Volatile
        private var instance: PlaybackService? = null

        /** 宿主进入后台且后台播放开启时调用；必须已有 MediaSession 且挂的正是当前 player。 */
        fun start(context: Context) {
            if (PlaybackSessionCoordinator.currentSession() == null) return
            val appContext = context.applicationContext
            val intent = Intent(appContext, PlaybackService::class.java)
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
            runCatching { appContext.stopService(Intent(appContext, PlaybackService::class.java)) }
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
    private val context: Context
) : MediaNotification.Provider {

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback
    ): MediaNotification =
        MediaNotification(PlaybackService.NOTIFICATION_ID, buildNotification())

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
