package com.workbuddy.phonetouchpad

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import com.workbuddy.phonetouchpad.databinding.ActivityAirBinding
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 体感指针页 — 手持手机当空中鼠标 + 全功能遥控器。
 *
 * 指向模型: 摄像头朝向电脑屏幕, 手机往哪转指针往哪走。
 * 按键布局借鉴市面空中鼠标/演示遥控 (WiFi Mouse / PC Remote 类):
 * 鼠标区 · 导航区 · 媒体区 · 演示区, 覆盖讲解/遥控/演示全场景。
 *
 * 滚动 (与触摸板页同一套 ScrollJoystick 手感):
 *  - 底部「中键」: 按住 + 手机上下倾 = 非线性摇杆滚动 (倾斜越多越快, 松手慢慢滑停); 不倾斜轻点 = 中键单击
 *  - 右侧悬浮「中键」: 触摸板页同款复刻, 按住上下拖 = 滚, 双击 = 移动位置, 轻点 = 中键单击
 */
@SuppressLint("ClickableViewAccessibility")
class AirActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAirBinding
    private lateinit var link: PcLink
    private lateinit var prefs: Prefs
    private lateinit var airMouse: AirMouse
    /** 悬浮中键的滚动摇杆 */
    private lateinit var ballJoystick: ScrollJoystick
    /** 体感「中键」按住倾斜时的滚动摇杆 (同一曲线/参数) */
    private lateinit var midJoystick: ScrollJoystick

    /** 悬浮球: 移动位置模式 / 双击判定 */
    private var floatMoveMode = false
    private var floatPendingClick: Runnable? = null
    private var floatLastTapAt = 0L
    private val floatHandler = Handler(Looper.getMainLooper())
    /** 体感中键: 本次按住是否已进入滚动 / 按住后累计的指针偏移 */
    private var midScrollMode = false
    private var midOffsetY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAirBinding.inflate(layoutInflater)
        setContentView(binding.root)

        link = PcLinks.active(this)
        link.start()
        prefs = Prefs(this)
        AppUi.enterImmersive(this, binding.root)

        airMouse = AirMouse(this) { dx, dy -> link.move(dx, dy) }
        val density = resources.displayMetrics.density
        ballJoystick = ScrollJoystick(density) { dyPx ->
            scrollByPx(dyPx * prefs.scrollSensitivity)
        }
        midJoystick = ScrollJoystick(density) { dyPx ->
            scrollByPx(dyPx * prefs.scrollSensitivity)
        }

        // ---------- 顶部 ----------
        binding.btnHome.setOnClickListener { finish() }
        // 语音/打字输入: 调起手机输入法(键盘自带语音) → 发送到当前设备
        binding.btnVoice.setOnClickListener {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        binding.btnVoiceBig.setOnClickListener {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        binding.btnTouchpad.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        binding.btnAirToggle.setOnClickListener {
            if (!airMouse.available) {
                AppUi.toast(this, "本机没有陀螺仪/旋转向量传感器")
                return@setOnClickListener
            }
            if (binding.btnAirToggle.isSelected) {
                airMouse.stop()
                binding.btnAirToggle.isSelected = false
                binding.btnAirToggle.text = "体感: 关"
                binding.txtStatus.text = "体感已暂停"
            } else {
                airMouse.start()
                binding.btnAirToggle.isSelected = true
                binding.btnAirToggle.text = "体感: 开"
                binding.txtStatus.text = "体感运行中 · 摄像头朝电脑, 转动手机移动指针"
            }
        }

        // 灵敏度
        binding.seekSens.max = 27
        binding.seekSens.progress = ((prefs.airMouseSens - 0.3f) * 10).toInt()
        binding.txtSensVal.text = String.format("%.1f", prefs.airMouseSens)
        binding.seekSens.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                prefs.airMouseSens = 0.3f + p * 0.1f
                binding.txtSensVal.text = String.format("%.1f", prefs.airMouseSens)
                applySens()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnInvX.isSelected = prefs.airInvertX
        binding.btnInvY.isSelected = prefs.airInvertY
        binding.btnInvX.setOnClickListener {
            prefs.airInvertX = !prefs.airInvertX
            binding.btnInvX.isSelected = prefs.airInvertX
            applySens()
        }
        binding.btnInvY.setOnClickListener {
            prefs.airInvertY = !prefs.airInvertY
            binding.btnInvY.isSelected = prefs.airInvertY
            applySens()
        }

        // ---------- 鼠标区 ----------
        bindHoldButton(binding.btnLeft, 0)
        bindHoldButton(binding.btnRight, 1)
        setupMiddleTiltScroll()
        setupFloatingMiddle()
        binding.btnDbl.setOnClickListener { link.doubleClick(0) }
        binding.btnDesktop.setOnClickListener { link.showDesktop() }        // Win+D 返回桌面
        binding.btnTaskView.setOnClickListener { link.taskView() }          // Win+Tab 任务视图

        // ---------- 导航区 ----------
        binding.btnNavBack.setOnClickListener { link.browserNav(back = true) }   // Alt+←
        binding.btnNavFwd.setOnClickListener { link.browserNav(back = false) }   // Alt+→
        binding.btnSwitch.setOnClickListener { link.switchApp() }               // Alt+Tab
        binding.btnCloseWin.setOnClickListener {
            link.chord(KeyMap.MOD_LALT, KeyMap.KEY_F1 + 3)                       // Alt+F4
        }
        binding.btnPgUp.setOnClickListener { link.tapNamedKey("PageUp") }
        binding.btnPgDn.setOnClickListener { link.tapNamedKey("PageDown") }

        // ---------- 媒体区 (Consumer Control) ----------
        binding.btnPlay.setOnClickListener { link.playPause() }
        binding.btnPrev.setOnClickListener { link.mediaPrev() }
        binding.btnNext.setOnClickListener { link.mediaNext() }
        binding.btnVolUp.setOnClickListener { link.volumeUp() }
        binding.btnVolDown.setOnClickListener { link.volumeDown() }
        binding.btnMute.setOnClickListener { link.mute() }

        // ---------- 演示区 (PPT/Keynote 通用) ----------
        binding.btnF5.setOnClickListener { link.tapNamedKey("F5") }          // 开始放映
        binding.btnEsc.setOnClickListener { link.tapNamedKey("Escape") }     // 结束放映
        binding.btnBlack.setOnClickListener { link.tapKey(KeyMap.letter('b')) }  // 黑屏
        binding.btnWhite.setOnClickListener { link.tapKey(KeyMap.letter('w')) }  // 白屏
        binding.btnScrollUp.setOnClickListener { link.scroll(3f) }
        binding.btnScrollDown.setOnClickListener { link.scroll(-3f) }

        applySens()
    }

    override fun onResume() {
        super.onResume()
        link.start() // 回到前台: 系统收回的 HID 注册在这里自动重做
        GestureShield.maybeReapply(this, prefs)
        if (airMouse.available && !binding.btnAirToggle.isSelected) {
            airMouse.start()
            binding.btnAirToggle.isSelected = true
            binding.btnAirToggle.text = "体感: 开"
            binding.txtStatus.text = "体感运行中 · 摄像头朝电脑, 转动手机移动指针"
        } else if (!airMouse.available) {
            binding.txtStatus.text = "本机没有陀螺仪/旋转向量传感器"
        }
    }

    override fun onPause() {
        airMouse.stop()
        airMouse.rawSink = null
        if (::midJoystick.isInitialized) midJoystick.stop()
        if (::ballJoystick.isInitialized) ballJoystick.stop()
        if (floatMoveMode) setFloatMoveMode(false)
        binding.btnFloatMid.translationY = 0f
        floatPendingClick?.let { floatHandler.removeCallbacks(it) }
        floatPendingClick = null
        midScrollMode = false
        binding.btnAirToggle.isSelected = false
        binding.btnAirToggle.text = "体感: 关"
        super.onPause()
    }

    override fun onDestroy() {
        floatHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun applySens() {
        airMouse.gain = 900f * prefs.airMouseSens
        airMouse.invertX = prefs.airInvertX
        airMouse.invertY = prefs.airInvertY
    }

    /** 屏幕像素位移 → 滚轮格 (与触摸板页同一换算: 44px/格, 跟随自然滚动方向与「滚动速度」) */
    private fun scrollByPx(dyPx: Float) {
        val sign = if (prefs.naturalScroll) 1f else -1f
        link.scroll(sign * dyPx / 44f, 0f)
    }

    /** 按住即按下鼠标键, 松开即抬起 (支持按住拖动) */
    private fun bindHoldButton(btn: Button, code: Int) {
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    link.setButton(code, true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    link.setButton(code, false)
                    true
                }
                else -> false
            }
        }
    }

    // ---------- 体感「中键」: 按住 + 上下倾 = 同款非线性摇杆滚动 ----------

    /**
     * 按住底部「中键」不动, 手机往上/下倾 (指针随之向上/下挪) → 摇杆按倾斜偏移量控制速度:
     * 死区 12dp; 之后 v = 0.008 × dp^2.2 px/s (越倾越快, 约 330dp 封顶 ≈54 格/s);
     * 保持倾斜就一直滚 (不会卡住); 松手 / 倾回原位 → 240ms 慢时间常数平滑滑停。
     * 期间不真的移动指针、不按下中键 (避开系统/浏览器自带那种一格一跳的自动滚屏)。
     * 没怎么倾斜就松手 → 普通中键单击。
     */
    private fun setupMiddleTiltScroll() {
        val btn = binding.btnMiddle
        val deadPx = ScrollJoystick.DEAD_DP * resources.displayMetrics.density
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    midScrollMode = false
                    midOffsetY = 0f
                    ballJoystick.stop() // 先停掉悬浮球可能还在滑行的尾巴
                    midJoystick.press()
                    airMouse.rawSink = { _dx, dy ->
                        midOffsetY += dy
                        if (!midScrollMode && abs(midOffsetY) > deadPx) midScrollMode = true
                        midJoystick.move(midOffsetY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    airMouse.rawSink = null
                    if (midScrollMode) {
                        midJoystick.release() // 松手: 同款慢慢滑停
                    } else {
                        midJoystick.stop()
                        if (ev.actionMasked == MotionEvent.ACTION_UP) link.click(2) // 没倾斜 = 中键单击
                    }
                    midScrollMode = false
                    true
                }
                else -> false
            }
        }
    }

    // ---------- 悬浮中键 (从触摸板页复刻) ----------

    /**
     * 悬浮球 (与触摸板页同款):
     *  - 按住悬浮球, 手指上下拖 = 非线性摇杆滚动 (越拖越快, 松手慢慢滑停); 球跟手走到屏幕边缘做杠杆反馈
     *  - 双击 → 「移动位置」模式 (变绿显示「移动」), 拖到想要的位置松手记住; 轻点一下取消
     *  - 轻点 → 中键单击
     */
    private fun setupFloatingMiddle() {
        val btn = binding.btnFloatMid
        binding.airRoot.doOnLayout { placeFloatingMiddle() }
        val density = resources.displayMetrics.density
        val tapSlop = 8f * density
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var secondTap = false
        btn.setOnTouchListener { v, ev ->
            val lp = v.layoutParams as FrameLayout.LayoutParams
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    midJoystick.stop() // 停掉体感中键可能还在滑行的尾巴
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.leftMargin
                    startY = lp.topMargin
                    dragging = false
                    secondTap = false
                    val pending = floatPendingClick
                    if (pending != null) {
                        floatHandler.removeCallbacks(pending)
                        floatPendingClick = null
                        secondTap = true
                    } else if (!floatMoveMode &&
                        SystemClock.uptimeMillis() - floatLastTapAt <= 280L
                    ) {
                        secondTap = true
                    }
                    v.isPressed = true
                    v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(70).start()
                    if (!floatMoveMode) ballJoystick.press()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > tapSlop) dragging = true
                    if (floatMoveMode) {
                        if (dragging) {
                            val p = v.parent as ViewGroup
                            lp.leftMargin = (startX + dx).toInt().coerceIn(0, (p.width - v.width).coerceAtLeast(0))
                            lp.topMargin = (startY + dy).toInt().coerceIn(0, (p.height - v.height).coerceAtLeast(0))
                            v.layoutParams = lp
                        }
                    } else if (dragging) {
                        ballJoystick.move(dy)
                        val p = v.parent as ViewGroup
                        val minTy = -startY.toFloat()
                        val maxTy = (p.height - v.height - startY).coerceAtLeast(0).toFloat()
                        v.translationY = dy.coerceIn(minTy, maxTy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                    v.isPressed = false
                    v.animate().scaleX(1f).scaleY(1f).translationY(0f).setDuration(160).start()
                    if (floatMoveMode) {
                        if (dragging) {
                            saveFloatingMiddle()
                            setFloatMoveMode(false)
                            AppUi.toast(this, "位置已记住 · 平时按住它上下推 = 滚动")
                        } else if (!cancelled) {
                            setFloatMoveMode(false)
                        }
                    } else if (dragging) {
                        ballJoystick.release()
                        floatLastTapAt = 0L
                        secondTap = false
                    } else {
                        ballJoystick.release()
                        if (!cancelled) {
                            if (secondTap) {
                                secondTap = false
                                floatLastTapAt = 0L
                                setFloatMoveMode(true)
                            } else {
                                floatLastTapAt = SystemClock.uptimeMillis()
                                val r = Runnable {
                                    floatPendingClick = null
                                    link.click(2)
                                }
                                floatPendingClick = r
                                floatHandler.postDelayed(r, 280L)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 切换悬浮球「移动位置」模式外观/文案 */
    private fun setFloatMoveMode(on: Boolean) {
        floatMoveMode = on
        val btn = binding.btnFloatMid
        btn.text = if (on) "移动" else "中键"
        btn.setTextColor(ContextCompat.getColor(this, if (on) R.color.ok else R.color.accent))
        btn.alpha = if (on) 0.95f else 1f
        if (on) {
            ballJoystick.stop()
            btn.translationY = 0f
            AppUi.toast(this, "移动模式：拖到想要的位置，松手记住；轻点一下取消")
        }
    }

    /** 按记住的比例放悬浮中键; 没记录过 → 默认贴右边、偏下 */
    private fun placeFloatingMiddle() {
        val btn = binding.btnFloatMid
        val p = binding.airRoot
        if (p.width <= 0 || p.height <= 0) return
        val density = resources.displayMetrics.density
        val size = (58 * density).toInt()
        val maxX = (p.width - size).coerceAtLeast(0)
        val maxY = (p.height - size).coerceAtLeast(0)
        val fx = prefs.airFloatMidX
        val fy = prefs.airFloatMidY
        val lp = btn.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = if (fx >= 0f) {
            (fx * maxX).toInt().coerceIn(0, maxX)
        } else {
            (maxX - (2 * density).toInt()).coerceAtLeast(0)
        }
        lp.topMargin = if (fy >= 0f) {
            (fy * maxY).toInt().coerceIn(0, maxY)
        } else {
            (maxY * 0.58f).toInt().coerceIn(0, maxY)
        }
        btn.layoutParams = lp
    }

    /** 记住悬浮中键位置 (存 0~1 比例) */
    private fun saveFloatingMiddle() {
        val btn = binding.btnFloatMid
        val p = binding.airRoot
        val size = (58 * resources.displayMetrics.density).toInt()
        val maxX = (p.width - size).coerceAtLeast(1)
        val maxY = (p.height - size).coerceAtLeast(1)
        val lp = btn.layoutParams as FrameLayout.LayoutParams
        prefs.airFloatMidX = (lp.leftMargin.toFloat() / maxX).coerceIn(0f, 1f)
        prefs.airFloatMidY = (lp.topMargin.toFloat() / maxY).coerceIn(0f, 1f)
    }
}
