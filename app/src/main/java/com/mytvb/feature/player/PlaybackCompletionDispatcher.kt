package com.mytvb.feature.player

import com.mytvb.feature.player.settings.AfterPlayMode

/**
 * Both hosts execute the same completion policy; host-specific exit stays injected.
 *
 * 播完分发语义（issue#168 修订）：连播模式无下一条时按「播完自动退出」开关分流——
 * 开启=直接退出播放器（旧语义弹推荐页，把开关完全架空）；关闭=仍落推荐页（兜底保留），
 * 但推荐页 BACK 已改为收页回控制栏，控制栏重新可达。
 *
 * endPanelShowing=推荐页已在显示（用户 BACK 取消连播时弹出的那页）：视为用户已表达
 * 「不自动切下一个、正在挑内容」的意图，任何 plan 都不再执行自动动作，仅幂等维持推荐页。
 * 它同时治好 Fragment 宿主「取消连播后播完仍重建倒计时自动切集」的既有矛盾
 * （取消被无视，推荐页底下视频悄悄切走）。
 */
internal object PlaybackCompletionDispatcher {
    fun dispatch(
        plan: PlayerSessionCoordinator.ContinuationPlan,
        mode: AfterPlayMode,
        locked: Boolean = false,
        endPanelShowing: Boolean = false,
        play: (ContinuationPlaybackIntent) -> Unit,
        showRecommendations: () -> Unit,
        exit: () -> Unit,
        showController: () -> Unit
    ) {
        when (plan) {
            is PlayerSessionCoordinator.ContinuationPlan.PlayIntent ->
                if (endPanelShowing) showRecommendations() else play(plan.intent)
            // 退出开关开启时退出是明确意图（含合集/列表最后一条播完），任何模式都不再拦
            PlayerSessionCoordinator.ContinuationPlan.ExitPlayer ->
                if (endPanelShowing) showRecommendations() else exit()
            PlayerSessionCoordinator.ContinuationPlan.ShowController -> when {
                endPanelShowing -> showRecommendations()
                // 退出开关关闭+连播模式无下一条：仍落推荐页（连播池空不再无声退出的兜底）
                mode != AfterPlayMode.NOTHING && !locked -> showRecommendations()
                else -> showController()
            }
        }
    }
}
