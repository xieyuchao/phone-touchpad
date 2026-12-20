package com.workbuddy.phonetouchpad

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 触摸板手势视图 — Apple 多指逻辑。
 *
 * 分层:
 *  单指 = 指针层 (移动 / 轻点 / 双击 / 长按拖)
 *  双指 = 内容层 (滚动 / 捏合缩放 / 右键 / 横滑导航 / 惯性)
 *  三指 = 拖移层 (三指拖移 / 中键 / 系统划动)
 *  四指 = 桌面层 (虚拟桌面切换)
 *
 * 冲突消解: 短促不动=轻点 · 快速位移=划动 · 停顿后动=拖移 · 距变=捏合
 */
class TouchPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class SwipeDir { UP, DOWN, LEFT, RIGHT }

    interface Listener {
        fun onMove(dx: Float, dy: Float)
        fun onScroll(dxPx: Float, dyPx: Float)
        fun onQuickClick(button: Int)           // 0 左 1 右 2 中
        fun onDragStart()
        fun onDragEnd()
        fun onFirstTouch()
        fun onZoom(factor: Float)               // 相对增量, >1 放大
        fun onSwipe(dir: SwipeDir, fingers: Int) // 三/四指划动
        fun onNavSwipe(back: Boolean)           // 双指横滑 = 后退/前进
        fun onInertia(vx: Float, vy: Float)     // 惯性速度 (px/ms, 已乘滚动灵敏度), 由 MomentumScroller 平滑衰减执行
        fun onSystemTap()                       // 三/四指轻点 = 通知中心 (Win+A)
    }

    var listener: Listener? = null

    // ---- 可调设置 ----
    var sensitivity = 1f
    var scrollSensitivity = 1f
    var naturalScroll = true
    var tapToClick = true
    var hapticEnabled = true
    var dragToggle = false
    var inertiaEnabled = true
    var twoFingerNav = false          // true: 双指横滑 = 前进后退 (否则水平滚动)
    var threeFingerDrag = true
    var threeFingerDragImmediate = false   // true: 一动就拖 (Apple 原味); false: 长按 250ms
    var threeFingerGestures = true         // 三指上下左右系统手势
    var pointerMoveEnabled = true          // 体感模式下关闭, 单指不移指针 (仍可轻点点击)

    // ---- 指针轨迹 ----
    private class T(
        var x: Float, var y: Float,
        val sx: Float, val sy: Float,
        val st: Long,
        var moved: Boolean = false
    ) {
        var lastX = x
        var lastY = y
        var lastT = st
    }

    private val pointers = HashMap<Int, T>()
    private val handler = Handler(Looper.getMainLooper())

    private var gestureStart = 0L
    private var maxCount = 0
    private var gestureMoved = false
    private var wasDrag = false
    private var dragging = false
    private var lastTapAt = 0L

    // 双指通道
    private enum class TwoMode { UNDECIDED, SCROLL, PINCH }
    private var twoMode = TwoMode.UNDECIDED
    private var twoLastDist = 0f
    private var twoStartDist = 0f
    private var twoStartCenter: Pair<Float, Float>? = null
    private var twoLastCenter: Pair<Float, Float>? = null
    private var twoStartTime = 0L

    // 三指/四指通道
    private enum class MultiMode { UNDECIDED, DRAG, SWIPE }
    private var multiMode = MultiMode.UNDECIDED
    private var multiStartCenter: Pair<Float, Float>? = null
    private var multiLastCenter: Pair<Float, Float>? = null
    private var multiStartTime = 0L
    private var multiLastT = 0L

    // 惯性采样 (时间, x, y)
    private val samples = ArrayDeque<Triple<Long, Float, Float>>()

    private val longPressRunnable = Runnable {
        val t = pointers.values.firstOrNull() ?: return@Runnable
        if (!t.moved && pointers.size == 1) startDrag()
    }

    companion object {
        private const val TAP_MAX_MS = 260L
        private const val TAP_SLOP = 14f
        private const val DOUBLE_TAP_MS = 320L
        private const val LONG_PRESS_MS = 350L
        private const val PX_PER_NOTCH = 58f

        // 三指判定阈值
        private const val MULTI_HOLD_MS = 250L
        private const val MULTI_DRAG_SLOP = 24f
        private const val SWIPE_SPEED = 1.15f      // px/ms
        private const val SWIPE_MIN_DISP = 36f
        private const val SWIPE_COMMIT = 55f      // 抬手时决定方向的位移

        // 双指捏合/导航阈值
        // 捏合必须"明显故意": 指距相对变化 > 14% 且绝对变化 > 34px, 并且远大于中心平移,
        // 才进入缩放 —— 稍微分开一点不会误触发 (滚动优先)
        private const val PINCH_MIN_DIST = 34f       // px 指距绝对变化下限
        private const val PINCH_MIN_REL = 0.14f      // 指距相对变化下限
        private const val PINCH_DOMINANCE = 1.5f     // 指距变化需 > 中心平移的 1.5 倍
        private const val PINCH_MIN_FACTOR = 0.004f  // 进入缩放后每帧最小缩放比例, 过滤抖动
        private const val SCROLL_MIN_DISP = 10f      // 双指中心平移超过此值且以平移为主 → 判定滚动
        private const val NAV_MIN_DX = 70f
        private const val NAV_RATIO = 1.8f
        private const val NAV_MAX_MS = 550L

        // 惯性 (松手滑行由 MainActivity 的 MomentumScroller 平滑衰减执行)
        private const val INERTIA_MIN_SPEED = 0.16f  // px/ms, 轻拂也能滑一段
        private const val INERTIA_WINDOW_MS = 110L
        private const val INERTIA_RELEASE_IDLE_MS = 85L // 松手前已停住超过此时间 → 不甩动
    }

    // ---------- 事件入口 ----------

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> onDown(ev)
            MotionEvent.ACTION_MOVE -> onMove(ev)
            MotionEvent.ACTION_POINTER_UP -> {
                // 掉指不清手势状态! 手势的判定/提交统一在 ACTION_UP 完成。
                // (v1.1~v1.2 曾在此清 multiLastCenter/twoLastCenter/两指与三指模式,
                //  导致所有多指划动/轻点/惯性在抬手提交时被跳过 — 根因修复)
                pointers.remove(ev.getPointerId(ev.actionIndex))
                handler.removeCallbacks(longPressRunnable)
                return true
            }
            MotionEvent.ACTION_UP -> onUp(ev, cancelled = false)
            // 系统手势 (截屏等) 抢走事件流: 只复位状态, 不触发任何点击
            MotionEvent.ACTION_CANCEL -> onUp(ev, cancelled = true)
        }
        return true
    }

    // ---------- 状态机 ----------

    private fun onDown(ev: MotionEvent) {
        val idx = ev.actionIndex
        val id = ev.getPointerId(idx)
        val t = T(ev.getX(idx), ev.getY(idx), ev.getX(idx), ev.getY(idx), ev.eventTime)
        pointers[id] = t

        val wasEmpty = pointers.size == 1
        if (wasEmpty) {
            gestureStart = ev.eventTime
            maxCount = 1
            gestureMoved = false
            wasDrag = false
            samples.clear()
            handler.removeCallbacks(longPressRunnable)
            if (dragToggle) startDrag() else handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
            listener?.onFirstTouch()
        } else {
            maxCount = maxOf(maxCount, pointers.size)
            handler.removeCallbacks(longPressRunnable)
            if (dragging && multiMode != MultiMode.DRAG) endDrag()

            when (pointers.size) {
                2 -> {
                    twoMode = TwoMode.UNDECIDED
                    twoStartCenter = center()
                    twoLastCenter = twoStartCenter
                    twoLastDist = pairDist()
                    twoStartDist = twoLastDist
                    twoStartTime = ev.eventTime
                }
                3 -> {
                    multiMode = MultiMode.UNDECIDED
                    multiStartCenter = center()
                    multiLastCenter = multiStartCenter
                    multiStartTime = ev.eventTime
                    multiLastT = ev.eventTime
                    // 从双指转三指: 停掉双指通道
                    twoMode = TwoMode.UNDECIDED
                }
                4 -> {
                    multiMode = MultiMode.UNDECIDED
                    multiStartCenter = center()
                    multiLastCenter = multiStartCenter
                    multiStartTime = ev.eventTime
                    multiLastT = ev.eventTime
                }
            }
        }
    }

    private fun onMove(ev: MotionEvent) {
        val now = ev.eventTime
        for (i in 0 until ev.pointerCount) {
            val t = pointers[ev.getPointerId(i)] ?: continue
            t.lastX = t.x; t.lastY = t.y; t.lastT = now
            t.x = ev.getX(i); t.y = ev.getY(i)
            if (!t.moved && abs(t.x - t.sx) + abs(t.y - t.sy) > TAP_SLOP) {
                t.moved = true
                gestureMoved = true
                handler.removeCallbacks(longPressRunnable)
            }
        }

        when {
            pointers.size >= 3 -> multiFingerMove(now, isFour = pointers.size >= 4)
            // 三/四指手势掉指后剩 2 指: 继续按多指通道跟踪 (拖移/划动手感连贯)
            pointers.size == 2 && maxCount >= 3 -> multiFingerMove(now, isFour = maxCount >= 4)
            pointers.size == 2 -> twoFingerMove(now)
            else -> {
                val t = pointers.values.firstOrNull() ?: return
                // 只有纯单指手势才移指针 (多指手势掉到 1 指时不跳变)
                if (t.moved && pointerMoveEnabled && maxCount == 1) {
                    val dx = t.x - t.lastX
                    val dy = t.y - t.lastY
                    if (dx != 0f || dy != 0f) listener?.onMove(dx * sensitivity, dy * sensitivity)
                }
            }
        }
    }

    // ---- 双指: 滚动 / 捏合 / 横滑导航 ----

    private fun twoFingerMove(now: Long) {
        val pair = pointers.values.toList()
        if (pair.size < 2) return
        val cx = (pair[0].x + pair[1].x) / 2f
        val cy = (pair[0].y + pair[1].y) / 2f
        val dist = hypot(pair[0].x - pair[1].x, pair[0].y - pair[1].y)

        val last = twoLastCenter
        val ddx = if (last != null) cx - last.first else 0f
        val ddy = if (last != null) cy - last.second else 0f
        val dDist = dist - twoLastDist

        var enteredScrollNow = false
        if (twoMode == TwoMode.UNDECIDED) {
            val startCenter = twoStartCenter
            val centerDisp = if (startCenter != null) hypot(cx - startCenter.first, cy - startCenter.second) else 0f
            val distFromStart = abs(dist - twoStartDist)
            val relDist = if (twoStartDist > 1f) distFromStart / twoStartDist else 0f
            // 判断优先级: 明显捏合(幅度大且远大于平移) > 明显平移(滚动) > 继续观察
            when {
                relDist > PINCH_MIN_REL && distFromStart > PINCH_MIN_DIST &&
                    distFromStart > centerDisp * PINCH_DOMINANCE -> {
                    twoMode = TwoMode.PINCH
                    haptic(12) // 明显捏合才激活缩放, 给一下触感确认
                }
                centerDisp > SCROLL_MIN_DISP && centerDisp >= distFromStart * 1.15f -> {
                    twoMode = TwoMode.SCROLL
                    enteredScrollNow = true
                    // 补发判定死区内已经滑过的距离, 让滚动从第一刻就跟手
                    if (startCenter != null) {
                        val hDx0 = if (twoFingerNav) 0f else cx - startCenter.first
                        val ddy0 = cy - startCenter.second
                        if (hDx0 != 0f || ddy0 != 0f) {
                            listener?.onScroll(hDx0 * scrollSensitivity, ddy0 * scrollSensitivity)
                        }
                        recordSample(twoStartTime + 1, startCenter.first, startCenter.second)
                        recordSample(now, cx, cy)
                    }
                }
            }
        }

        when (twoMode) {
            TwoMode.PINCH -> {
                val base = if (twoLastDist > 1f) twoLastDist else dist
                val factor = if (base > 1f) dist / base else 1f
                if (factor > 0.001f && abs(factor - 1f) > PINCH_MIN_FACTOR) {
                    listener?.onZoom(factor)
                }
            }
            TwoMode.SCROLL -> {
                if (!enteredScrollNow) {
                    // 横滑导航开启时吞掉水平分量 (只保留垂直滚动)
                    val hDx = if (twoFingerNav) 0f else ddx
                    if (hDx != 0f || ddy != 0f) {
                        listener?.onScroll(hDx * scrollSensitivity, ddy * scrollSensitivity)
                    }
                    recordSample(now, cx, cy)
                }
            }
            TwoMode.UNDECIDED -> Unit // 继续观察, 不乱判
        }

        twoLastCenter = Pair(cx, cy)
        twoLastDist = dist
    }

    // ---- 三/四指: 轻点 / 拖移 / 系统划动 ----

    private fun multiFingerMove(now: Long, isFour: Boolean) {
        val c = center()
        val last = multiLastCenter
        if (last == null) { multiLastCenter = c; multiLastT = now; return }

        val ddx = c.first - last.first
        val ddy = c.second - last.second
        val dt = (now - multiLastT).coerceAtLeast(1)
        val speed = hypot(ddx, ddy) / dt

        val start = multiStartCenter ?: c
        val totalDisp = hypot(c.first - start.first, c.second - start.second)
        val elapsed = now - multiStartTime

        when {
            multiMode == MultiMode.UNDECIDED && threeFingerDrag && threeFingerDragImmediate &&
                !isFour && totalDisp > 8f -> {
                multiMode = MultiMode.DRAG
                startDrag()
            }
            multiMode == MultiMode.UNDECIDED && threeFingerDrag && !threeFingerDragImmediate &&
                !isFour && elapsed > MULTI_HOLD_MS && totalDisp < MULTI_DRAG_SLOP -> {
                multiMode = MultiMode.DRAG
                startDrag()
            }
            multiMode == MultiMode.UNDECIDED && speed > SWIPE_SPEED && totalDisp > SWIPE_MIN_DISP -> {
                multiMode = MultiMode.SWIPE
                if (dragging) endDrag()
            }
        }

        when (multiMode) {
            MultiMode.DRAG -> {
                if (ddx != 0f || ddy != 0f) listener?.onMove(ddx * sensitivity, ddy * sensitivity)
            }
            MultiMode.SWIPE, MultiMode.UNDECIDED -> Unit // 累计到抬手再判定
        }

        multiLastCenter = c
        multiLastT = now
    }

    private fun onUp(ev: MotionEvent, cancelled: Boolean) {
        val now = ev.eventTime
        pointers.clear()
        handler.removeCallbacks(longPressRunnable)

        val dur = now - gestureStart

        // ---- 双指通道收尾 ----
        if (!cancelled && maxCount == 2 && twoMode == TwoMode.SCROLL && twoStartCenter != null && twoLastCenter != null) {
            val dx = twoLastCenter!!.first - twoStartCenter!!.first
            val dy = twoLastCenter!!.second - twoStartCenter!!.second
            // 横滑导航判定
            if (twoFingerNav && dur < NAV_MAX_MS && abs(dx) > NAV_MIN_DX && abs(dx) > abs(dy) * NAV_RATIO) {
                gestureMoved = true
                listener?.onNavSwipe(dx > 0)   // 右划 = 后退
            }
            // 惯性滚动 (仅在确有滚动/移动时; 松手前手指已停住则不再甩)
            if (inertiaEnabled && gestureMoved) {
                val v = velocity(now)
                if (v != null && hypot(v.first, v.second) > INERTIA_MIN_SPEED) {
                    listener?.onInertia(
                        if (twoFingerNav) 0f else v.first * scrollSensitivity,
                        v.second * scrollSensitivity
                    )
                }
            }
        }
        // 捏合结束不发惯性 (避免缩放后乱滚)

        // ---- 三/四指通道收尾 ----
        val start = multiStartCenter
        if (!cancelled && start != null && multiLastCenter != null && maxCount >= 3) {
            val dx = multiLastCenter!!.first - start.first
            val dy = multiLastCenter!!.second - start.second
            val disp = hypot(dx, dy)

            when (multiMode) {
                MultiMode.SWIPE -> {
                    if (disp > SWIPE_COMMIT) {
                        gestureMoved = true
                        val dir = if (abs(dx) > abs(dy)) {
                            if (dx > 0) SwipeDir.RIGHT else SwipeDir.LEFT
                        } else {
                            if (dy > 0) SwipeDir.DOWN else SwipeDir.UP
                        }
                        // 三/四指划动全部上报 (对齐 Windows 精确触摸板)
                        android.util.Log.d("TouchPad", "swipe dir=$dir fingers=${if (maxCount == 4) 4 else 3}")
                        if (maxCount == 4) {
                            listener?.onSwipe(dir, 4)
                        } else if (threeFingerGestures) {
                            listener?.onSwipe(dir, 3)
                        }
                    }
                }
                MultiMode.UNDECIDED -> {
                    // 轻点 (短促不动) = 通知中心 (Win+A, 与 Windows 精确触摸板一致)
                    if (!gestureMoved && !wasDrag && !dragging && disp < TAP_SLOP &&
                        dur < TAP_MAX_MS && tapToClick
                    ) {
                        android.util.Log.d("TouchPad", "systemTap fingers=$maxCount")
                        listener?.onSystemTap()
                    }
                }
                MultiMode.DRAG -> Unit
            }
        }

        // ---- 单指轻点 / 双击 / 双指轻点右键 (Apple 手感) ----
        if (!cancelled && !gestureMoved && !wasDrag && !dragging &&
            dur < TAP_MAX_MS && tapToClick
        ) {
            when {
                maxCount == 1 -> {
                    if (now - lastTapAt < DOUBLE_TAP_MS) {
                        listener?.onQuickClick(0)
                        listener?.onQuickClick(0)
                        lastTapAt = 0L
                    } else {
                        listener?.onQuickClick(0)
                        lastTapAt = now
                    }
                    haptic(8)
                }
                maxCount == 2 && twoMode != TwoMode.PINCH -> {
                    // 双指轻点 = 右键
                    listener?.onQuickClick(1)
                    haptic(8)
                    lastTapAt = 0L
                }
                else -> lastTapAt = 0L
            }
        } else {
            lastTapAt = 0L
        }

        if (dragging) endDrag()

        // 复位
        maxCount = 0
        gestureMoved = false
        twoMode = TwoMode.UNDECIDED
        multiMode = MultiMode.UNDECIDED
        twoStartCenter = null
        multiStartCenter = null
        multiLastCenter = null
        twoLastCenter = null
        samples.clear()
    }

    // ---------- 惯性采样 ----------

    private fun recordSample(t: Long, x: Float, y: Float) {
        samples.addLast(Triple(t, x, y))
        while (samples.size > 12 || (samples.isNotEmpty() && t - samples.first().first > INERTIA_WINDOW_MS)) {
            samples.removeFirst()
        }
    }

    /**
     * 松手瞬间的甩动速度 (px/ms): 取最近 ~110ms 内的样本首尾差;
     * 松手前手指已经停住 (最后样本比松手早 85ms 以上) → 视为不甩, 避免"停了松手又滑".
     */
    private fun velocity(now: Long): Pair<Float, Float>? {
        if (samples.size < 2) return null
        val last = samples.last()
        if (now - last.first > INERTIA_RELEASE_IDLE_MS) return null
        // 从后往前找: 只用距松手 110ms 内、且与最后样本间隔 >= 8ms 的最早样本
        var first = last
        for (i in samples.size - 2 downTo 0) {
            val s = samples[i]
            if (last.first - s.first > INERTIA_WINDOW_MS) break
            first = s
            if (last.first - s.first >= 25L) break // 取 ~25ms 以上窗口, 兼顾灵敏与稳定
        }
        val dt = (last.first - first.first).toFloat()
        if (dt < 8f) return null
        return Pair((last.second - first.second) / dt, (last.third - first.third) / dt)
    }

    // ---------- 拖拽 ----------

    private fun startDrag() {
        if (dragging) return
        dragging = true
        wasDrag = true
        listener?.onDragStart()
        haptic(18)
    }

    private fun endDrag() {
        if (!dragging) return
        dragging = false
        listener?.onDragEnd()
    }

    fun releaseAll() {
        handler.removeCallbacks(longPressRunnable)
        if (dragging) endDrag()
        pointers.clear()
    }

    // ---------- 几何 ----------

    private fun center(): Pair<Float, Float> {
        var sx = 0f; var sy = 0f; var n = 0
        for (t in pointers.values) { sx += t.x; sy += t.y; n++ }
        return if (n == 0) Pair(0f, 0f) else Pair(sx / n, sy / n)
    }

    private fun pairDist(): Float {
        val pair = pointers.values.toList()
        return if (pair.size < 2) 0f
        else hypot(pair[0].x - pair[1].x, pair[0].y - pair[1].y)
    }

    private fun haptic(ms: Long) {
        if (!hapticEnabled) return
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= 31) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ms)
            }
        } catch (_: Exception) {
        }
    }
}
