package com.workbuddy.phonetouchpad

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2

/**
 * 陀螺仪空中鼠标 — 手持手机转动即可控制电脑指针。
 *
 * 原理 (参考 WearMouse 的传感器→鼠标位移方案):
 * 用旋转向量传感器求设备朝向 (世界坐标系), 只取帧间增量避免漂移累积:
 *  - 绕世界竖直轴的转角变化 (方位角)  → 水平移动
 *  - 俯仰角变化                      → 垂直移动
 * 小于死区的抖动被丢弃, 分数累积保证慢速转动不丢步。
 */
class AirMouse(
    context: Context,
    private val onMove: (dx: Float, dy: Float) -> Unit
) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)   // 无磁力计, 不受磁场干扰
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** 灵敏度: 每弧度转动映射的像素数 (经设置面板调节) */
    var gain = 900f

    var invertX = false
    var invertY = false

    private val rotMatrix = FloatArray(9)
    private val orient = FloatArray(3)
    private var prevAz = 0f
    private var prevPitch = 0f
    private var hasPrev = false

    private var accX = 0f
    private var accY = 0f

    /**
     * 非空时接管体感位移 (不移动指针、不取整): 每次传感器回调给出 (dx, dy) 屏幕像素
     * (已含灵敏度与反向; 正 dy = 屏幕向下)。体感「中键」按住滚动用它把倾斜量喂给 ScrollJoystick。
     * 置空/替换时清空指针分数累积, 避免残留位移在恢复指针控制时跳一下。
     */
    var rawSink: ((dx: Float, dy: Float) -> Unit)? = null
        set(value) {
            field = value
            accX = 0f
            accY = 0f
        }

    val available: Boolean get() = sensor != null

    fun start(): Boolean {
        val s = sensor ?: return false
        hasPrev = false
        accX = 0f; accY = 0f
        return sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) // ~20ms
    }

    fun stop() {
        sm.unregisterListener(this)
        hasPrev = false
        accX = 0f; accY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        SensorManager.getOrientation(rotMatrix, orient)
        val az = orient[0]
        val pitch = orient[1]

        if (!hasPrev) {
            prevAz = az; prevPitch = pitch; hasPrev = true
            return
        }

        var dAz = az - prevAz
        var dPitch = pitch - prevPitch
        // 角度环绕 (-π, π]
        if (dAz > Math.PI) dAz -= (2 * Math.PI).toFloat()
        if (dAz < -Math.PI) dAz += (2 * Math.PI).toFloat()
        if (dPitch > Math.PI) dPitch -= (2 * Math.PI).toFloat()
        if (dPitch < -Math.PI) dPitch += (2 * Math.PI).toFloat()
        prevAz = az; prevPitch = pitch

        // 死区: 丢弃传感器抖动
        if (abs(dAz) < 0.0012f) dAz = 0f
        if (abs(dPitch) < 0.0012f) dPitch = 0f
        if (dAz == 0f && dPitch == 0f) return

        // 指向模型 (摄像头朝向电脑屏幕): 手机往哪转, 指针往哪走
        // 方位角: 左转(逆时针)为负 → 指针左移; 俯仰: 实测低头 → 指针上移, 取正
        var dx = dAz * gain
        var dy = dPitch * gain
        if (invertX) dx = -dx
        if (invertY) dy = -dy

        // 体感中键滚动: 接管位移 (不移动指针), 交给摇杆按倾斜量算速度
        val raw = rawSink
        if (raw != null) {
            raw(dx, dy)
            return
        }

        // 分数累积: 不足 1px 的部分留到下一帧
        accX += dx; accY += dy
        val ix = accX.toInt(); val iy = accY.toInt()
        if (ix != 0 || iy != 0) {
            accX -= ix; accY -= iy
            onMove(ix.toFloat(), iy.toFloat())
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Suppress("unused")
    private fun normalize(a: Float): Float = atan2(kotlin.math.sin(a), kotlin.math.cos(a))
}
