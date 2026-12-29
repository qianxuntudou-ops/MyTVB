package com.mytvb.feature.radio

import com.mytvb.feature.radio.player.RadioWatchdogGate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 看门狗息屏冻结分流：
 * 息屏（电视待机）限网导致起播慢 ≠ 线路坏，到期须冻结换线（不 handleError/markFailed）由宿主自续；
 * 亮屏后下一次到期恢复照常换线/失败。
 */
class RadioWatchdogGateTest {

    private class Recorder {
        var suspendCount = 0
        var expireCount = 0

        fun gate(isInteractive: () -> Boolean) = RadioWatchdogGate(
            isScreenInteractive = isInteractive,
            onSuspend = { suspendCount++ },
            onExpire = { expireCount++ },
        )
    }

    @Test
    fun screenOff_timeout_suspendsRepeatedly_andNeverExpires() {
        val recorder = Recorder()
        val gate = recorder.gate(isInteractive = { false })

        // 息屏期间每次到期都冻结自续，不换线不失败，且自续无时长上限
        repeat(5) { gate.onTimeout() }

        assertEquals(5, recorder.suspendCount)
        assertEquals(0, recorder.expireCount)
    }

    @Test
    fun screenOn_timeout_expiresNormally() {
        val recorder = Recorder()
        val gate = recorder.gate(isInteractive = { true })

        gate.onTimeout()

        assertEquals(0, recorder.suspendCount)
        assertEquals(1, recorder.expireCount)
    }

    @Test
    fun screenOnRestored_nextTimeoutExpiresAfterSuspendStreak() {
        val recorder = Recorder()
        var screenOn = false
        val gate = recorder.gate(isInteractive = { screenOn })

        // 息屏中冻结两轮，亮屏后下一次到期自然恢复前台行为
        gate.onTimeout()
        gate.onTimeout()
        assertEquals(2, recorder.suspendCount)

        screenOn = true
        gate.onTimeout()

        assertEquals(2, recorder.suspendCount)
        assertEquals(1, recorder.expireCount)
    }
}
