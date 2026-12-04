package com.mytvb.feature.player.session

/** :web 进程的后台播放前台服务，逻辑与主进程 [PlaybackService] 一致，仅通知 ID 不同（4102，避免与主进程通知互相顶掉）。 */
class CctvPlaybackService : PlaybackService() {

    override val notificationId: Int = 4102
}
