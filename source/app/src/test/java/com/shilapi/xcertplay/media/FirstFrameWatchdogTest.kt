package com.shilapi.xcertplay.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 首帧看门狗回归：四死角（无帧催帧、同配置重发不解除武装、nanoTime≈0、3 次预算）。 */
class FirstFrameWatchdogTest {

    @Test
    fun requestsKeyFrameEvery1500msEvenWithoutFramesOrDecoder() {
        val requester = KeyFrameRequester()
        var now = 0L // 故意从 0 开始：nanoTime()==0 是合法值，不能当“没发过”
        assertTrue(requester.shouldRequest(now, wanted = true))
        assertFalse(requester.shouldRequest(now + 500_000_000L, wanted = true))
        assertTrue(requester.shouldRequest(now + 1_500_000_000L, wanted = true))
        assertTrue(requester.shouldRequest(now + 3_000_000_000L, wanted = true))
    }

    @Test
    fun hardResetNeedsFramesDecoderSurfaceWindowAndBudget() {
        val w = FirstFrameWatchdog()
        var now = 1L
        w.onNewSession(now)
        // 没收到帧：过了 8 秒也不能硬重置（静止画面不重建）
        assertFalse(w.shouldHardReset(now + 9_000_000_000L, decoderReady = true, surfaceVisible = true))
        w.onFrameArrived()
        // 不足 8 秒不重置
        assertFalse(w.shouldHardReset(now + 7_999_999_999L, decoderReady = true, surfaceVisible = true))
        // 解码器未就绪 / Surface 不可见不重置
        assertFalse(w.shouldHardReset(now + 8_000_000_000L, decoderReady = false, surfaceVisible = true))
        assertFalse(w.shouldHardReset(now + 8_000_000_000L, decoderReady = true, surfaceVisible = false))
        // 三条件齐备才重置
        assertTrue(w.shouldHardReset(now + 8_000_000_000L, decoderReady = true, surfaceVisible = true))
        w.onHardReset(now + 8_000_000_000L)
        // 重置后没收到帧不重置；第二次窗口是 20s
        assertFalse(w.shouldHardReset(now + 30_000_000_000L, decoderReady = true, surfaceVisible = true))
        w.onFrameArrived()
        assertFalse(w.shouldHardReset(now + 27_999_999_999L, decoderReady = true, surfaceVisible = true))
        assertTrue(w.shouldHardReset(now + 28_000_000_000L, decoderReady = true, surfaceVisible = true))
        w.onHardReset(now + 28_000_000_000L)
        w.onFrameArrived()
        assertTrue(w.shouldHardReset(now + 48_000_000_000L, decoderReady = true, surfaceVisible = true))
        w.onHardReset(now + 48_000_000_000L)
        w.onFrameArrived()
        // 3 次用完：不再硬重置，但催帧仍然继续
        assertFalse(w.shouldHardReset(now + 70_000_000_000L, decoderReady = true, surfaceVisible = true))
        assertTrue(w.budgetExhausted)
        assertTrue(w.shouldRequestKeyFrame())
    }

    @Test
    fun firstFrameResetsBudgetAndStopsPeriodicKeyFrameRequests() {
        val w = FirstFrameWatchdog()
        w.onNewSession(0L)
        w.onFrameArrived()
        w.onFirstFrameRendered()
        assertFalse(w.shouldRequestKeyFrame())
        assertFalse(w.shouldHardReset(30_000_000_000L, decoderReady = true, surfaceVisible = true))
    }
}