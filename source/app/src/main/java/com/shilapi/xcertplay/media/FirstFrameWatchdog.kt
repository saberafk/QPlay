package com.shilapi.xcertplay.media

/**
 * 首帧链路看门狗（从 DiPlay「四死角修复版」基线移植）。
 *
 * <p>两个动作严格分开：
 * - **请求关键帧（无损，可无限重复）**：只要还停在「等首帧」，每 1.5 秒无条件重发一次。
 *   不看帧流、不看重建预算、不看解码器是否存在——静止画面下手机本来就不发新帧，正是最需要催帧的时候。
 * - **硬重置（有风险，重建解码器）**：必须同时满足「本会话收到过帧 + 解码器就绪 + 目标 Surface 可见 +
 *   距上次武装/重置满窗口 + 重建次数未超预算」。禁止因为当前没帧、或解码器建得慢就提前重建。
 *
 * <p>时间用调用方传入的纳秒（单调时钟），是否已武装/发过请求用显式布尔量，不用
 * {@code armedAt > 0} / {@code lastRequest != 0} 这类哨兵——{@code nanoTime()} 取到 0 是合法值。
 */
internal class FirstFrameWatchdog {
    /** 首次硬重置窗口：恩智浦 i.MX8 硬解首帧约 4 秒，至少给到 8 秒。 */
    private val fastWindowNs: Long = FAST_WINDOW_NS
    /** 第一次重建之后再等 20 秒才允许下一次，避免 8 秒一次来回震荡。 */
    private val slowWindowNs: Long = SLOW_WINDOW_NS
    private val hardResetLimit: Int = HARD_RESET_LIMIT

    var armed = false
        private set

    var firstFrameRendered = false
        private set

    /** 本会话/本窗口内是否收到过帧（不要求「此刻正在收帧」）。 */
    var framesArrived = false
        private set

    var hardResetAttempts = 0
        private set

    private var armedAtNs = 0L
    private var slowWindow = false

    /** 新配置/新会话：清零预算并重新武装。 */
    fun onNewSession(nowNs: Long) {
        armed = true
        firstFrameRendered = false
        framesArrived = false
        hardResetAttempts = 0
        armedAtNs = nowNs
        slowWindow = false
    }

    /** 真正新建了一个解码器（保留已有硬重置预算）：重新等这个解码器的首帧。 */
    fun onDecoderRecreated(nowNs: Long) {
        if (!armed) return
        firstFrameRendered = false
        framesArrived = false
        armedAtNs = nowNs
    }

    fun onFrameArrived() {
        if (armed && !firstFrameRendered) framesArrived = true
    }

    fun onFirstFrameRendered() {
        if (!firstFrameRendered) {
            firstFrameRendered = true
            framesArrived = false
            hardResetAttempts = 0
        }
    }

    /** 执行一次硬重置：保留重建次数，拉长下一次窗口，并要求重置后重新收到帧才算「有帧」。 */
    fun onHardReset(nowNs: Long) {
        hardResetAttempts++
        framesArrived = false
        armedAtNs = nowNs
        slowWindow = true
    }

    /** Surface 暂时销毁：不算「有帧」，回来时重新起算窗口（保留重建预算）。 */
    fun onSurfaceLost() {
        framesArrived = false
    }

    fun onSurfaceAvailable(nowNs: Long) {
        if (armed && !firstFrameRendered) {
            armedAtNs = nowNs
            framesArrived = false
            slowWindow = false
        }
    }

    /** 是否应周期性催关键帧：只看「已武装且首帧未到」，不看帧流/预算/解码器。 */
    fun shouldRequestKeyFrame(): Boolean = armed && !firstFrameRendered

    fun shouldHardReset(nowNs: Long, decoderReady: Boolean, surfaceVisible: Boolean): Boolean {
        if (!armed || firstFrameRendered || !framesArrived || !decoderReady || !surfaceVisible) return false
        if (hardResetAttempts >= hardResetLimit) return false
        val window = if (slowWindow) slowWindowNs else fastWindowNs
        return nowNs - armedAtNs >= window
    }

    val budgetExhausted: Boolean
        get() = armed && !firstFrameRendered && hardResetAttempts >= hardResetLimit

    companion object {
        const val FAST_WINDOW_NS = 8_000_000_000L
        const val SLOW_WINDOW_NS = 20_000_000_000L
        const val HARD_RESET_LIMIT = 3
    }
}

/**
 * 关键帧请求节流器：显式布尔量记「发过没有」，不用 0 当哨兵。
 * 只要调用方给出 wanted=true，就按 [intervalNs] 周期性放行；可无限重复。
 */
internal class KeyFrameRequester(
    private val intervalNs: Long = KEYFRAME_REQUEST_INTERVAL_NS,
) {
    private var sent = false
    private var lastSentNs = 0L

    fun reset() {
        sent = false
    }

    fun shouldRequest(nowNs: Long, wanted: Boolean): Boolean {
        if (!wanted) return false
        if (!sent || nowNs - lastSentNs >= intervalNs) {
            sent = true
            lastSentNs = nowNs
            return true
        }
        return false
    }

    companion object {
        const val KEYFRAME_REQUEST_INTERVAL_NS = 1_500_000_000L
    }
}