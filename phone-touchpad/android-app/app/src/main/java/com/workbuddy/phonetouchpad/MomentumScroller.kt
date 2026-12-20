package com.workbuddy.phonetouchpad

import android.view.Choreographer
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Apple 触控板式惯性滚动 (松手后继续滑行并逐渐减速停下)。
 *
 * 物理模型: 速度按指数衰减 v(t) = v0 * exp(-t / TAU) (TAU≈320ms, 接近 macOS 触控板手感),
 * 每一帧 (Choreographer vsync, 120Hz 屏约 8.3ms) 用解析积分算出该帧位移 px 交给 [sink],
 * 直到速度低于阈值自然停住。中途再次触摸 / 重新滚动 → 调用 [stop] 立刻打断。
 *
 * [sink] 收到的是屏幕像素位移 (与手指同向: dx 正=向右, dy 正=向下),
 * 由调用方换算成滚轮格和滚动方向 (naturalScroll 等)。
 */
class MomentumScroller(
    private val sink: (dxPx: Float, dyPx: Float) -> Unit
) {
    companion object {
        /** 速度衰减时间常数 (ms): 越大滑得越久; macOS 触控板约 300~350ms */
        private const val TAU_MS = 320f
        /** 低于此速度 (px/ms) 即停, 避免无限拖尾 */
        private const val STOP_SPEED = 0.035f
        /** 单次甩动最长时长 (ms), 兜底防失控 */
        private const val MAX_DURATION_MS = 2200L
        /** 单帧最大时间步 (ms): 卡顿时不跳一大段 */
        private const val MAX_FRAME_MS = 40f
        /** 松手初速度上限 (px/ms): 再快的手速也只滑约 1600px (≈36 格), 不会一甩飞出去几页 */
        private const val MAX_START_SPEED = 5f
    }

    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var vx = 0f // px/ms
    private var vy = 0f
    private var lastFrameNs = 0L
    private var startNs = 0L

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos -> onFrame(frameTimeNanos) }

    val isRunning: Boolean get() = running

    /** 开始惯性: vx/vy 为松手速度 (px/ms, 已含滚动灵敏度) */
    fun start(vx: Float, vy: Float) {
        stop()
        if (!vx.isFinite() || !vy.isFinite()) return
        val speed = hypot(vx, vy)
        if (speed < STOP_SPEED) return
        val scale = if (speed > MAX_START_SPEED) MAX_START_SPEED / speed else 1f
        this.vx = vx * scale
        this.vy = vy * scale
        startNs = 0L
        lastFrameNs = 0L
        running = true
        choreographer.postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun onFrame(frameTimeNanos: Long) {
        if (!running) return
        if (lastFrameNs == 0L) {
            // 第一帧只对齐时间基准, 不计位移
            lastFrameNs = frameTimeNanos
            startNs = frameTimeNanos
            choreographer.postFrameCallback(frameCallback)
            return
        }
        var dtMs = (frameTimeNanos - lastFrameNs) / 1_000_000f
        lastFrameNs = frameTimeNanos
        if (dtMs <= 0f) {
            choreographer.postFrameCallback(frameCallback)
            return
        }
        if (dtMs > MAX_FRAME_MS) dtMs = MAX_FRAME_MS

        // 解析积分 (ms 为单位, v 为 px/ms): ∫0..dt v0 * exp(-t/TAU) dt = v0 * TAU * (1 - exp(-dt/TAU))
        val decay = exp(-dtMs / TAU_MS)
        val k = TAU_MS * (1f - decay)
        val mdx = vx * k
        val mdy = vy * k
        vx *= decay
        vy *= decay
        if (mdx != 0f || mdy != 0f) sink(mdx, mdy)

        val elapsedMs = (frameTimeNanos - startNs) / 1_000_000L
        if (hypot(vx, vy) < STOP_SPEED || elapsedMs > MAX_DURATION_MS) {
            stop()
            return
        }
        choreographer.postFrameCallback(frameCallback)
    }
}
