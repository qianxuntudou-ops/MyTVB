package com.mytvb.feature.player

import com.mytvb.feature.player.settings.AfterPlayMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackCompletionDispatcherTest {
    private fun dispatch(
        plan: PlayerSessionCoordinator.ContinuationPlan,
        mode: AfterPlayMode = AfterPlayMode.NOTHING,
        locked: Boolean = false,
        endPanelShowing: Boolean = false
    ): String {
        var action = ""
        PlaybackCompletionDispatcher.dispatch(plan, mode, locked, endPanelShowing,
            play = { action = "play" },
            showRecommendations = { action = "recommendations" },
            exit = { action = "exit" },
            showController = { action = "controller" })
        return action
    }

    private fun playIntent() = ContinuationPlaybackIntent(
        mode = AfterPlayMode.NEXT_EPISODE,
        kind = ContinuationPlaybackIntent.Kind.NEXT_EPISODE,
        title = "next",
        coverUrl = "",
        target = PlaybackPreloadTarget(
            cid = 1L,
            source = PlaybackPreloadTarget.Source.AUTOPLAY_COUNTDOWN
        )
    )

    @Test fun nothingModeKeepsExitAndControllerBehavior() {
        assertEquals("exit", dispatch(PlayerSessionCoordinator.ContinuationPlan.ExitPlayer))
        assertEquals("controller", dispatch(PlayerSessionCoordinator.ContinuationPlan.ShowController))
    }

    @Test fun exitPlanExitsEvenInAutoplayModeWhenSwitchOn() {
        // issue#168：退出开关开启=退出是明确意图（含合集/列表最后一条播完），
        // 连播模式无下一条不再重定向推荐页架空开关
        val mode = AfterPlayMode.entries.first { it != AfterPlayMode.NOTHING }
        assertEquals("exit", dispatch(PlayerSessionCoordinator.ContinuationPlan.ExitPlayer, mode))
        assertEquals("exit", dispatch(PlayerSessionCoordinator.ContinuationPlan.ExitPlayer, mode, locked = true))
    }

    @Test fun autoplayWithoutNextStillFallsBackToRecommendationsWhenSwitchOff() {
        // 退出开关关闭+连播模式无下一条：仍落推荐页（连播池空不再无声退出的兜底保留）；
        // 推荐页 BACK 已改为收页回控制栏（issue#168）。公益锁下不弹页，维持锁死语义
        val mode = AfterPlayMode.entries.first { it != AfterPlayMode.NOTHING }
        assertEquals("recommendations", dispatch(PlayerSessionCoordinator.ContinuationPlan.ShowController, mode))
        assertEquals("controller", dispatch(PlayerSessionCoordinator.ContinuationPlan.ShowController, mode, locked = true))
    }

    @Test fun playIntentStillPlaysWhenEndPanelHidden() {
        assertEquals("play", dispatch(PlayerSessionCoordinator.ContinuationPlan.PlayIntent(playIntent()), AfterPlayMode.NEXT_EPISODE))
    }

    @Test fun visibleEndPanelBlocksEveryAutomaticAction() {
        // 推荐页已在显示=用户已取消连播/正在挑内容，自动动作一律让位（幂等维持推荐页），
        // 同时治好 Fragment 宿主「取消连播后播完仍重建倒计时自动切集」
        assertEquals("recommendations", dispatch(PlayerSessionCoordinator.ContinuationPlan.PlayIntent(playIntent()), AfterPlayMode.NEXT_EPISODE, endPanelShowing = true))
        assertEquals("recommendations", dispatch(PlayerSessionCoordinator.ContinuationPlan.ExitPlayer, AfterPlayMode.NEXT_EPISODE, endPanelShowing = true))
        assertEquals("recommendations", dispatch(PlayerSessionCoordinator.ContinuationPlan.ShowController, AfterPlayMode.NEXT_EPISODE, endPanelShowing = true))
    }
}
