package com.mytvb.feature.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackUiCoordinatorTest {

    @Test
    fun ambientChromeShowsSlimTimelineWhenBottomProgressIsEnabledFromInitialState() {
        val coordinator = PlaybackUiCoordinator()

        coordinator.syncAmbientChrome(showBottomProgressBar = true)

        assertEquals(PlaybackUiCoordinator.ChromeState.Hidden, coordinator.chromeState)
        assertEquals(PlaybackUiCoordinator.BottomOccupant.SlimTimeline, coordinator.bottomOccupant)
        assertEquals(PlaybackUiCoordinator.HudState.Ambient, coordinator.hudState)
        assertEquals(PlaybackUiCoordinator.FocusOwner.PlayerRoot, coordinator.focusOwner)
    }

    @Test
    fun ambientChromeHidesBottomOccupantWhenBottomProgressIsDisabled() {
        val coordinator = PlaybackUiCoordinator()
        coordinator.syncAmbientChrome(showBottomProgressBar = true)

        coordinator.syncAmbientChrome(showBottomProgressBar = false)

        assertEquals(PlaybackUiCoordinator.BottomOccupant.None, coordinator.bottomOccupant)
    }

    @Test
    fun backPressOnEndPanelDismissesPanelInsteadOfExiting() {
        // issue#168：播完推荐页按返回=收页回控制栏，不再直接退出播放器
        val coordinator = PlaybackUiCoordinator()
        var dismissed = false
        var cancelledAutoplay = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isEndPanelShowing = true,
            dismissEndPanel = { dismissed = true },
            isAutoPlayPending = true,
            isPlayerEnded = true,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = {},
            exitPlayer = { exited = true },
        )

        assertEquals(true, dismissed)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, hidController)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithPendingAndEndedCancelsAutoplayBeforeHidingPanel() {
        // issue#210 ①：播完连播倒计时（pending+ENDED）硬优先——即使面板可见，
        // BACK 也先取消连播并展示推荐页，不先关面板（issue#168 行为不变）
        val coordinator = PlaybackUiCoordinator()
        coordinator.transition(UiEvent.PanelOpened(PanelType.COMMENT))
        var dismissed = false
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isEndPanelShowing = false,
            dismissEndPanel = { dismissed = true },
            isAutoPlayPending = true,
            isPlayerEnded = true,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, cancelledAutoplay)
        assertEquals(false, hidPanel)
        assertEquals(false, hidController)
        assertEquals(false, exited)
        assertEquals(false, dismissed)
    }

    @Test
    fun backPressWithPendingNotEndedHidesPanelInsteadOfCancellingAutoplay() {
        // issue#210 ②：片尾提前预览（pending+未 ENDED）软优先——面板可见时 BACK
        // 只关面板，不被当成取消连播
        val coordinator = PlaybackUiCoordinator()
        coordinator.transition(UiEvent.PanelOpened(PanelType.OWNER))
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = true,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, hidPanel)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, hidController)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithPendingNotEndedHidesControllerBeforeCancellingAutoplay() {
        // issue#210 ③：片尾提前预览期间无面板、控制栏可见时 BACK 只收控制栏
        val coordinator = PlaybackUiCoordinator()
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = true,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, hidController)
        assertEquals(false, hidPanel)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithPendingNotEndedCancelsAutoplayWhenNothingLeftToConsume() {
        // issue#210 ④：片尾提前预览期间面板收完、控制栏不可见时 BACK 才取消连播
        val coordinator = PlaybackUiCoordinator()
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = true,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = false,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, cancelledAutoplay)
        assertEquals(false, hidPanel)
        assertEquals(false, hidController)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithoutPendingHidesVisiblePanel() {
        // issue#210 ⑤：无 pending 回归——面板可见时 BACK 关面板，不取消连播不退出
        val coordinator = PlaybackUiCoordinator()
        coordinator.transition(UiEvent.PanelOpened(PanelType.EPISODE))
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = false,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, hidPanel)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, hidController)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithoutPendingHidesControllerWhenNoPanel() {
        // issue#210 ⑤：无 pending 回归——无面板、控制栏可见时 BACK 收控制栏
        val coordinator = PlaybackUiCoordinator()
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = false,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = true,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, hidController)
        assertEquals(false, hidPanel)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, exited)
    }

    @Test
    fun backPressWithoutPendingExitsPlayerWhenChromeFullyHidden() {
        // issue#210 ⑤：无 pending 回归——面板收完、控制栏不可见时 BACK 退出播放器
        val coordinator = PlaybackUiCoordinator()
        var cancelledAutoplay = false
        var hidPanel = false
        var hidController = false
        var exited = false

        coordinator.handleBackPress(
            isSettingShowing = false,
            hideSetting = {},
            isAutoPlayPending = false,
            isPlayerEnded = false,
            cancelAutoPlayAndShowEndPanel = { cancelledAutoplay = true },
            isControllerFullyVisible = false,
            hideController = { hidController = true },
            hidePanel = { hidPanel = true },
            exitPlayer = { exited = true },
        )

        assertEquals(true, exited)
        assertEquals(false, cancelledAutoplay)
        assertEquals(false, hidPanel)
        assertEquals(false, hidController)
    }
}
