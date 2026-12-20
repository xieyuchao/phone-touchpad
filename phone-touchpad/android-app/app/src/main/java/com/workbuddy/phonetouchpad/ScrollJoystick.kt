package com.workbuddy.phonetouchpad

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * 悬浮球「非线性滚动摇杆」——参考 Chromium/Edge 中键自动滚屏 (middle-click autoscroll) 的成熟模型:
 *
 *  - 死区: 手指偏离球原位 12dp 以内不滚 (防手抖误触, 对应 Chromium 的 15px dead zone)
 *  - 越拖越快: 速度 v(px/s) = 0.008 × d^2.2  (d = 偏移 dp, 取自 Chromium AutoscrollController
 *    `velocity = -0.000008 * distance^2.2` px/ms 的指数曲线), 封顶 MAX_SPEED;
 *    小偏移精细慢滚 → 大偏移飞快, 约 330dp 到顶速
 *  - 按当前偏移持续滚 (按住偏着不动就一直滚, 不会因手指拖到屏幕边缘就滚不动)
 *  - 加减速平滑: 加速 τ=60ms; 松手后 τ=100ms 慢慢减速到停
 *  - 每帧 (Choreographer vsync) 把位移 (屏幕像素) 交给 [sink], 由调用方按 44px/格 换算滚轮格
 *    (正 dy = 屏幕往上滚, 与手指往上推同向)
 */
class ScrollJoystick(
    private val density: Float,
    private val sink: (dyPx: Float) -> Unit
) {
    companion object {
        const val DEAD_DP = 12f
        /** Chromium: 0.000008 px/ms = 0.008 px/s per (px^2.2) */
        private const val SPEED_K = 0.008f
        private const val SPEED_EXP = 2.2f
        /** 顶速 px/s (≈54 格/s), 约 330dp 偏移达到 */
        private const val MAX_SPEED = 2400f
        private const val ACCEL_TAU_MS = 60f
        /** 减速时间常数: 松手 / 往回推回死区后都慢慢收住, 不骤停 */
        private const val RELEASE_TAU_MS = 240f
        /** 低于此速度 (px/s) 视为停稳; 2px/s 已看不见移动, 再收尾不会顿 */
        private const val STOP_SPEED = 2f
        private const val MAX_FRAME_MS = 40f
    }

    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var pressed = false
    /** 手指相对按下点的纵向偏移 (px, 上为负, 下为正) */
    private var offsetPx = 0f
    /** 当前输出速度 (px/s, sink 方向: 正 = 屏幕往上滚) */
    private var speed = 0f
    private var lastFrameNs = 0L

    private val frameCallback = Choreographer.FrameCallback { onFrame(it) }

    /** 按住悬浮球: 开始摇杆 (偏移 0, 速度 0) */
    fun press() {
        offsetPx = 0f
        speed = 0f
        pressed = true
        if (!running) {
            running = true
            lastFrameNs = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    /** 按住期间手指移动: offsetDyPx = 当前 rawY - 按下 rawY (上负下正) */
    fun move(offsetDyPx: Float) {
        offsetPx = offsetDyPx
    }

    /** 松手: 按当前速度平滑衰减到停 (不再跟手指) */
    fun release() {
        pressed = false
        offsetPx = 0f
    }

    /** 立刻停下 (进入移动位置模式 / 横屏 / 销毁) */
    fun stop() {
        pressed = false
        speed = 0f
        offsetPx = 0f
        if (running) {
            running = false
            choreographer.removeFrameCallback(frameCallback)
        }
    }

    /** 当前偏移对应的目标速度 (px/s); 死区内为 0 */
    private fun targetSpeed(): Float {
        if (!pressed) return 0f
        val dp = abs(offsetPx) / density
        if (dp <= DEAD_DP) return 0f
        val v = (SPEED_K * dp.pow(SPEED_EXP)).coerceAtMost(MAX_SPEED)
        // 手指往上推 (offset 负) → 屏幕往上滚 (sink 正值)
        return if (offsetPx < 0f) v else -v
    }

    private fun onFrame(frameTimeNanos: Long) {
        if (!running) return
        if (lastFrameNs == 0L) {
            lastFrameNs = frameTimeNanos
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
        val target = targetSpeed()
        // 加速用快时间常数跟手; 减速 (松手或拖回死区) 用慢时间常数, 像惯性一样慢慢滑停
        val tau = if (pressed && target != 0f) ACCEL_TAU_MS else RELEASE_TAU_MS
        speed += (target - speed) * (1f - exp(-dtMs / tau))
        if (!pressed && abs(speed) < STOP_SPEED) {
            stop()
            return
        }
        val dy = speed * dtMs / 1000f
        if (dy != 0f) sink(dy)
        choreographer.postFrameCallback(frameCallback)
    }
}
