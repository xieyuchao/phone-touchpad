package com.workbuddy.phonetouchpad

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import com.workbuddy.phonetouchpad.databinding.ActivityMainBinding

@SuppressLint("MissingPermission", "ClickableViewAccessibility")
class MainActivity : AppCompatActivity() {

    companion object {
        /** 语音文字上屏后停顿多久自动发送 (留给用户改字的时间) */
        const val AUTO_SEND_DELAY_MS = 1100L
    }

    private lateinit var binding: ActivityMainBinding
    /** 当前输出通道 (蓝牙 HID 或 网络), 手势/按键/打字都走它 */
    private lateinit var link: PcLink

    /** 蓝牙专用 (配对/连接管理) */
    private val hid: HidLink get() = PcLinks.hid(this)
    private lateinit var prefs: Prefs
    private lateinit var airMouse: AirMouse
    /** Apple 触控板式惯性滚动: 松手后按速度指数衰减继续滑, 直到慢慢停住 */
    private lateinit var momentum: MomentumScroller

    /** 软键盘(手机输入法)是否正在显示: 显示时让出高度并收起顶栏/底栏 */
    private var imeShown = false
    private var lastImeBottom = -1

    /** 语音模式(点「按住 说话」进入): 输入法把识别文字上屏后停顿一下自动发送, 期间可改字 */
    private var voiceAutoMode = false
    private var suppressAuto = false
    private val autoHandler = Handler(Looper.getMainLooper())
    private var autoRunnable: Runnable? = null
    /** 语音模式下的远程文字同步: 发完后保留文字, 改字 → 退格+补打同步到电脑; 回车 → 同步+电脑回车 */
    private val voiceSync = RemoteTextSync()

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

    // ---------- 生命周期 ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        applyPadOrientation()
        link = PcLinks.active(this)
        link.listener = hidListener
        link.unicodeHexMode = prefs.unicodeHex
        momentum = MomentumScroller { dxPx, dyPx -> scrollPx(dxPx, dyPx) }
        // 悬浮中键：非线性滚动摇杆（越拖越快，松手平滑减速）
        ballJoystick = ScrollJoystick(resources.displayMetrics.density) { dyPx ->
            scrollPx(0f, dyPx * prefs.scrollSensitivity)
        }

        airMouse = AirMouse(this) { dx, dy -> link.move(dx, dy) }
        enterImmersiveLandscape()
        setupPad()
        setupFloatingMiddle()
        setupToolbar()
        setupSettings()
        setupKeyboard()
        applySettingsToPad()
        applyAirMouseFromPrefs()
        setupGestureExclusion()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        ensurePermissions()
    }

    override fun onStart() {
        super.onStart()
        // 动态通道: 自动启动蓝牙(有权限且蓝牙开着)+ 已保存的网络地址重连
        link.start()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        link.listener = hidListener
        refreshStatus()
        // 从"修改系统设置"页返回后同步开关
        binding.swProtect.isChecked = gestureShieldActive()
        // MIUI 会偷恢复系统手势, 前台时静默重写
        GestureShield.maybeReapply(this, prefs)
        enterImmersiveLandscape() // 回到前台重新隐藏系统状态栏/导航栏
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 弹过对话框/切回前台后系统可能把状态栏放出来 → 重新藏好, 触摸板铺满全屏
        if (hasFocus) enterImmersiveLandscape()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 横竖屏切换后重新隐藏系统栏, 保持全屏沉浸
        enterImmersiveLandscape()
        if (binding.btnFloatMid.visibility == View.VISIBLE) binding.padArea.post { placeFloatingMiddle() }
    }

    override fun onDestroy() {
        momentum.stop()
        if (::ballJoystick.isInitialized) ballJoystick.stop()
        floatPendingClick?.let { floatHandler.removeCallbacks(it) }
        floatPendingClick = null
        floatHandler.removeCallbacksAndMessages(null)
        airMouse.stop()
        // hid 为进程级单例, 不随 Activity 销毁 (跨页面保持连接)
        super.onDestroy()
    }

    // ---------- 横竖屏切换 ----------

    /** 横屏底栏是否展开 (默认收起: 整屏都是触摸板, 防误触; 点右下角小箭头展开/收起) */
    private var landToolsOpen = false

    /**
     * 触摸板横/竖屏: 竖屏单手握持用, 横屏放桌面用; 右上角按钮一键切换并记住选择。
     * 布局是竖向 LinearLayout (顶栏 + 触摸区 weight=1 + 底栏), 两种方向都自适应。
     * 横屏 (v1.5.15): 顶栏整条隐藏, 触摸区占满全屏; 底栏默认收起, 右下角小箭头 ▲ 展开/▼ 收起。
     */
    private fun applyPadOrientation() {
        val portrait = prefs.padPortrait
        requestedOrientation = if (portrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        binding.btnRotate.text = if (portrait) "横屏" else "竖屏"
        // 竖屏底栏宽度有限: 次要按钮(中键/拖拽/体感)收起
        val secondary = listOf(binding.btnMiddle, binding.btnDrag, binding.btnAir)
        secondary.forEach { it.visibility = if (portrait) View.GONE else View.VISIBLE }
        // 横屏专用底栏按钮 (设备/设置/竖屏): 竖屏顶栏已有 → 隐藏
        val landOnly = listOf(binding.btnLandDevice, binding.btnLandSettings, binding.btnLandRotate)
        landOnly.forEach { it.visibility = if (portrait) View.GONE else View.VISIBLE }
        reorderToolbar(portrait)
        // 竖屏悬浮中键: 横屏时底栏已有中键 → 隐藏; 竖屏显示并放回上次拖到的位置
        if (portrait) {
            binding.btnFloatMid.visibility = View.VISIBLE
            binding.padArea.post { placeFloatingMiddle() }
        } else {
            if (floatMoveMode) setFloatMoveMode(false)
            if (::ballJoystick.isInitialized) ballJoystick.stop()
            binding.btnFloatMid.translationY = 0f
            binding.btnFloatMid.visibility = View.GONE
            landToolsOpen = false // 进横屏默认收起底栏
        }
        applyChrome()
    }

    // ---------- 竖屏悬浮中键 (按住上下拖 = 非线性滚动摇杆; 双击 = 移动位置) ----------

    /** 悬浮球当前是否处于「移动位置」模式 (双击进入, 拖完或轻点退出) */
    private var floatMoveMode = false
    /** 单次轻点 = 中键单击, 延迟一下再发, 留出双击(移动球)的判定窗口 */
    private var floatPendingClick: Runnable? = null
    private var floatLastTapAt = 0L
    /** 非线性滚动摇杆: 偏移越大滚得越快, 与 Chromium 中键自动滚屏同款 2.2 次幂曲线 */
    private lateinit var ballJoystick: ScrollJoystick
    private val floatHandler = Handler(Looper.getMainLooper())

    /**
     * 悬浮中键 (竖屏):
     *  - 按住悬浮球, 用手指偏移量控制滚动速度 (摇杆式非线性):
     *      偏移 ≤12dp 不滚; 之后 v = 0.008 × dp^2.2 px/s (越往上/下拖越快, 约 330dp 封顶 2400px/s ≈ 54 格/s),
     *      按住偏着不动就一直滚 (不受屏幕边缘限制); 松手速度平滑衰减到停。
     *    方向: 手指往上推 = 屏幕往上滚, 往下推 = 往下滚。
     *    球跟着手指走到边缘做杠杆反馈, 松手弹回停靠位置。
     *  - 双击 → 进入「移动位置」模式 (球变绿显示「移动」), 拖到想要的位置松手即记住
     *  - 轻点一下 → 中键单击
     */
    private fun setupFloatingMiddle() {
        val btn = binding.btnFloatMid
        binding.padArea.doOnLayout { placeFloatingMiddle() }
        val density = resources.displayMetrics.density
        val tapSlop = 8f * density // 超过才算拖动摇杆, 否则算轻点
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
                    momentum.stop() // 先停下触摸板松手后的惯性滑行
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.leftMargin
                    startY = lp.topMargin
                    dragging = false
                    secondTap = false
                    // 双击判定: 上一次轻点还没发出中键(280ms 内) 或 280ms 内再次按下 → 双击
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
                    if (!dragging && kotlin.math.hypot(dx, dy) > tapSlop) dragging = true
                    if (floatMoveMode) {
                        // 移动位置模式: 拖到哪停哪
                        if (dragging) {
                            val p = v.parent as ViewGroup
                            lp.leftMargin = (startX + dx).toInt().coerceIn(0, (p.width - v.width).coerceAtLeast(0))
                            lp.topMargin = (startY + dy).toInt().coerceIn(0, (p.height - v.height).coerceAtLeast(0))
                            v.layoutParams = lp
                        }
                    } else if (dragging) {
                        // 摇杆: 手指偏移量 → 目标速度 (越远越快); 球跟手走到触摸区边缘做杠杆反馈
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
                            toast("位置已记住 · 平时按住它上下推 = 滚动")
                        } else if (!cancelled) {
                            setFloatMoveMode(false) // 轻点一下退出移动模式
                        }
                    } else if (dragging) {
                        // 松手: 摇杆速度平滑衰减到停 (ScrollJoystick 内部处理)
                        ballJoystick.release()
                        floatLastTapAt = 0L
                        secondTap = false
                    } else {
                        ballJoystick.release() // 位移为 0 → 直接停
                        if (!cancelled) {
                            if (secondTap) {
                                secondTap = false
                                floatLastTapAt = 0L
                                setFloatMoveMode(true)
                            } else {
                                // 轻点 = 中键单击 (延迟 280ms 发出, 留出双击窗口)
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
            toast("移动模式：拖到想要的位置，松手记住；轻点一下取消")
        }
    }

    /** 按记住的比例放悬浮中键; 没记录过 → 默认贴右边、偏下 (右手拇指位置) */
    private fun placeFloatingMiddle() {
        val btn = binding.btnFloatMid
        val p = binding.padArea
        if (p.width <= 0 || p.height <= 0) return
        val density = resources.displayMetrics.density
        val size = (58 * density).toInt()
        val maxX = (p.width - size).coerceAtLeast(0)
        val maxY = (p.height - size).coerceAtLeast(0)
        val fx = prefs.floatMidX
        val fy = prefs.floatMidY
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

    /** 记住悬浮中键位置 (存 0~1 比例, 换分辨率/横竖屏都不跑丢) */
    private fun saveFloatingMiddle() {
        val btn = binding.btnFloatMid
        val p = binding.padArea
        val size = (58 * resources.displayMetrics.density).toInt()
        val maxX = (p.width - size).coerceAtLeast(1)
        val maxY = (p.height - size).coerceAtLeast(1)
        val lp = btn.layoutParams as FrameLayout.LayoutParams
        prefs.floatMidX = (lp.leftMargin.toFloat() / maxX).coerceIn(0f, 1f)
        prefs.floatMidY = (lp.topMargin.toFloat() / maxY).coerceIn(0f, 1f)
    }

    /**
     * 底栏按钮顺序:
     *  - 竖屏(单手握): 键盘 | 🏠首页 | 按住说话(正中间) | 左键 | 右键
     *    → 首页第 2 个, 语音仍在中间, 左/右键靠最右边(右手拇指好按)
     *  - 横屏(放桌面): 左键 中键 右键 拖拽 体感 按住说话 键盘 首页 设备 设置 竖屏 (全部收在可展开的底栏里)
     */
    private fun reorderToolbar(portrait: Boolean) {
        val tb = binding.toolbar
        val order = if (portrait) listOf(
            binding.btnKbd, binding.btnHomeBottom, binding.btnMic,
            binding.btnLeft, binding.btnRight,
        ) else listOf(
            binding.btnLeft, binding.btnMiddle, binding.btnRight, binding.btnDrag,
            binding.btnAir, binding.btnMic, binding.btnKbd, binding.btnHomeBottom,
            binding.btnLandDevice, binding.btnLandSettings, binding.btnLandRotate,
        )
        if (tb.childCount == order.size && tb.getChildAt(0) === order[0] && tb.getChildAt(1) === order[1]) {
            return // 已经是目标顺序
        }
        val saved = order.associateWith { it.layoutParams }
        tb.removeAllViews()
        val gap = (8 * resources.displayMetrics.density).toInt()
        order.forEachIndexed { i, btn ->
            val lp = (saved[btn] as? android.widget.LinearLayout.LayoutParams)
                ?: android.widget.LinearLayout.LayoutParams(0, btn.layoutParams.height, 1f)
            lp.width = 0
            lp.weight = 1f
            lp.marginStart = if (i == 0) 0 else gap
            lp.topMargin = 0
            btn.layoutParams = lp
            if (btn.parent != null) (btn.parent as android.view.ViewGroup).removeView(btn)
            tb.addView(btn, lp)
        }
    }

    // ---------- 沉浸式横屏 ----------

    /**
     * 全屏沉浸: 隐藏系统状态栏(时间/电量/WiFi等)与导航栏。
     * 横屏时再允许内容画进摄像头挖孔区 (SHORT_EDGES), 让触摸板真正铺满整块屏幕。
     */
    private fun enterImmersiveLandscape() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            val target = if (prefs.padPortrait) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (attrs.layoutInDisplayCutoutMode != target) {
                attrs.layoutInDisplayCutoutMode = target
                window.attributes = attrs
            }
        }
        val controller = WindowCompat.getInsetsController(window, binding.root)
        // 状态栏只在从屏幕边缘上滑/下滑时临时呼出，松手自动收回，不再常驻占一条
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /** 边缘系统手势排除区 (全面屏返回手势不再干扰触摸板边缘) */
    private fun setupGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return
        binding.root.doOnLayout { v ->
            val band = (200 * resources.displayMetrics.density).toInt() // 系统上限 200dp/边
            val w = v.width; val h = v.height
            if (w == 0 || h == 0) return@doOnLayout
            val edge = (24 * resources.displayMetrics.density).toInt()
            v.systemGestureExclusionRects = listOf(
                Rect(0, (h - band) / 2, edge, (h + band) / 2),          // 左缘
                Rect(w - edge, (h - band) / 2, w, (h + band) / 2),      // 右缘
                Rect((w - band) / 2, h - edge, (w + band) / 2, h)       // 下缘
            )
        }
    }

    // ---------- 权限 ----------

    private fun btPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBtPermission(): Boolean =
        btPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun ensurePermissions() {
        // 旧机网络版没有蓝牙功能, 不申请蓝牙/定位权限
        val missing = (if (Platform.LEGACY) emptyList<String>() else btPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }).toMutableList()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1001) return
        if (Platform.LEGACY) {
            link.start()
            refreshStatus()
            return
        }
        if (hasBtPermission()) {
            link.start()
            refreshStatus()
        } else {
            toast("未授予蓝牙权限, 无法使用")
        }
    }

    // ---------- HID 状态 ----------

    /** 蓝牙是否曾真正连上 (只在 连上→断开 时提示一次, 不因反复尝试而刷屏) */
    private var btWasConnected = false

    private val hidListener = object : PcLink.Listener {
        override fun onRegisteredChanged(registered: Boolean) = runOnUiThread {
            refreshStatus()
            // 自动连回上次的电脑/电视由 HidManager 内部在注册完成时完成
        }

        override fun onConnectionChanged(state: Int, deviceName: String?) = runOnUiThread {
            refreshStatus()
            if (state == BluetoothProfile.STATE_CONNECTED) {
                if (deviceName != null && deviceName == prefs.netHost) {
                    toast("网络已连接 $deviceName · 中文通道就绪")
                } else {
                    btWasConnected = true
                    if (deviceName != null) toast("已连接到 $deviceName")
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED && btWasConnected) {
                btWasConnected = false
                if (!link.isConnected) toast("连接已断开")
            }
        }

        override fun onMessage(msg: String) = runOnUiThread {
            refreshStatus()
            // 已经连上(任一通道)时, 不显示另一条通道的重连/失败提示, 避免状态文字反复弹跳
            if (!link.isConnected) {
                binding.statusText.text = msg
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun refreshStatus() {
        val netOk = PcLinks.net(this).isConnected
        if (Platform.LEGACY) {
            // 旧机网络版: 只有网络通道
            binding.statusText.text = when {
                netOk -> "已连接 · 网络 (中文OK)"
                prefs.netHost == null -> "未连接 · 点右上「网络✗」设置电脑"
                else -> "网络未连接 · 点右上「网络✗」重连"
            }
            binding.statusDot.setBackgroundResource(if (netOk) R.drawable.dot_on else R.drawable.dot_off)
            binding.btnNet.text = if (netOk) "网络✓" else "网络✗"
            binding.btnNet.setTextColor(ContextCompat.getColor(this, if (netOk) R.color.ok else R.color.accent))
            return
        }
        val btOk = PcLinks.hid(this).isConnected
        val a = adapter
        val name = when {
            netOk && btOk -> "已连接 · 蓝牙+网络 (中文OK)"
            netOk -> "已连接 · 网络 (中文OK)"
            btOk -> "已连接 · 蓝牙 (仅英文数字, 中文需网络)"
            else -> when {
                a == null -> "设备不支持蓝牙"
                !a.isEnabled && prefs.netHost == null -> "蓝牙未开启"
                else -> {
                    val mode = PcLinks.modeLabel(this)
                    if (mode == "网络") "网络未连接 · 点右上「网络✗」重连"
                    else "未连接 · 等待电脑连接"
                }
            }
        }
        binding.statusText.text = name
        binding.statusDot.setBackgroundResource(if (netOk || btOk) R.drawable.dot_on else R.drawable.dot_off)
        // 网络徽标 (中文通道): 一眼看出通没通
        binding.btnNet.text = if (netOk) "网络✓" else "网络✗"
        binding.btnNet.setTextColor(
            ContextCompat.getColor(this, if (netOk) R.color.ok else R.color.accent)
        )
    }

    // ---------- 网络通道徽标 ----------

    private fun onNetBadgeClick() {
        val net = PcLinks.net(this)
        if (net.isConnected) {
            toast("网络通道已连接 ($prefs.netHost) · 中文/打字正常")
            return
        }
        val host = prefs.netHost
        if (host == null) {
            toast("还没配置电脑: 电脑运行 server.py 后到这里扫描/填 IP")
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        toast("正在连接电脑 $host:${prefs.netPort} …")
        net.connect(host, prefs.netPort, prefs.netPin ?: "")
        waitNet(0) { ok ->
            refreshStatus()
            if (ok) toast("网络已连接 · 中文可以发送了")
            else toast("连不上 $host: 确认电脑已运行 server.py 且同一 WiFi")
        }
    }

    private fun waitNet(attempt: Int, onDone: (Boolean) -> Unit) {
        binding.root.postDelayed({
            if (isDestroyed) return@postDelayed
            if (PcLinks.net(this).isConnected) {
                onDone(true)
            } else if (attempt < 14) {
                waitNet(attempt + 1, onDone)
            } else {
                onDone(false)
            }
        }, 500)
    }

    // ---------- 设备选择 ----------

    private fun showDeviceDialog() {
        if (Platform.LEGACY) {
            // 旧机网络版: 没有蓝牙 HID, 「设备」按钮直接进网络连接页
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        DevicePicker.show(this, PcLinks.hid(this), prefs)
    }

    // ---------- 触摸板 ----------

    /**
     * 屏幕像素位移 → 滚轮格 (44px/格, Apple 自然滚动方向)。
     * 双指拖动 (onScroll) 和松手惯性 (MomentumScroller) 共用同一换算, 方向/灵敏度一致。
     */
    private fun scrollPx(dxPx: Float, dyPx: Float) {
        // 手指上滑 = 页面往下 (自然滚动): 滚轮为负; 44px/格, 细腻跟手
        val sign = if (binding.pad.naturalScroll) 1f else -1f
        val notchY = sign * dyPx / 44f
        val notchX = -sign * dxPx / 44f
        link.scroll(notchY, notchX)
    }

    private fun setupPad() {
        binding.pad.listener = object : TouchPadView.Listener {
            override fun onMove(dx: Float, dy: Float) = link.move(dx, dy)

            override fun onScroll(dxPx: Float, dyPx: Float) {
                momentum.stop() // 新的拖动打断上一次松手后的滑行
                scrollPx(dxPx, dyPx)
            }

            override fun onQuickClick(button: Int) {
                momentum.stop()
                link.click(button)
            }

            override fun onDragStart() {
                momentum.stop()
                link.setButton(0, true)
            }

            override fun onDragEnd() = link.setButton(0, false)

            override fun onFirstTouch() {
                momentum.stop()
                link.cancelInertia()
                binding.padHint.visibility = View.GONE
            }

            override fun onZoom(factor: Float) {
                // 捏合 → 智能缩放: 网络已连由服务端判断 (应用内 Ctrl+滚轮 / 不支持时系统放大镜 Win+±); 纯蓝牙 Ctrl+滚轮
                momentum.stop()
                link.zoomSteps((factor - 1f) * 10f)
            }

            override fun onSwipe(dir: TouchPadView.SwipeDir, fingers: Int) {
                if (fingers == 4) {
                    // 四指 (Windows 精确触摸板): 左右=虚拟桌面, 上下=任务视图/桌面
                    when (dir) {
                        TouchPadView.SwipeDir.LEFT -> link.switchDesktop(left = true)
                        TouchPadView.SwipeDir.RIGHT -> link.switchDesktop(left = false)
                        TouchPadView.SwipeDir.UP -> link.taskView()
                        TouchPadView.SwipeDir.DOWN -> link.showDesktop()
                    }
                    return
                }
                when (dir) {
                    TouchPadView.SwipeDir.UP -> link.taskView()      // 三指上 = 任务视图
                    TouchPadView.SwipeDir.DOWN -> link.showDesktop() // 三指下 = 显示桌面
                    TouchPadView.SwipeDir.LEFT, TouchPadView.SwipeDir.RIGHT -> {
                        val left = dir == TouchPadView.SwipeDir.LEFT
                        when (prefs.threeFingerLR) {
                            "desktop" -> link.switchDesktop(left)
                            "nav" -> link.browserNav(back = !left)   // 右划 = 后退
                            else -> link.switchApp(reverse = left)
                        }
                    }
                }
            }

            override fun onNavSwipe(back: Boolean) = link.browserNav(back)

            override fun onInertia(vx: Float, vy: Float) {
                // 松手速度 px/ms → Choreographer 每帧指数衰减滑行 (Apple 触控板手感)
                momentum.start(vx, vy)
            }

            override fun onSystemTap() = link.actionCenter() // 三/四指轻点 = 通知中心
        }
    }

    // ---------- 底部工具栏 ----------

    private fun setupToolbar() {
        if (Platform.LEGACY) {
            binding.btnDevice.text = "网络"
            binding.btnLandDevice.text = "网络"
        }
        binding.btnHome.setOnClickListener { finish() }
        binding.btnHomeBottom.setOnClickListener { finish() }
        binding.btnNet.setOnClickListener { onNetBadgeClick() }

        // 左/中/右键: 按住即按下, 松开即抬起 (支持按键拖动)
        bindHoldButton(binding.btnLeft, 0)
        bindHoldButton(binding.btnMiddle, 2)
        bindHoldButton(binding.btnRight, 1)

        binding.btnDrag.setOnClickListener {
            binding.pad.dragToggle = !binding.pad.dragToggle
            binding.btnDrag.isSelected = binding.pad.dragToggle
            toast(if (binding.pad.dragToggle) "拖拽模式: 按住即拖动" else "拖拽模式已关闭")
        }

        binding.btnKbd.setOnClickListener {
            if (binding.keyboardPanel.visibility == View.VISIBLE) closeKeyboardPanel()
            else openKeyboardPanel(voiceHint = false)
            collapseLandTools()
        }

        binding.btnDevice.setOnClickListener { showDeviceDialog() }
        binding.btnRotate.setOnClickListener {
            prefs.padPortrait = !prefs.padPortrait
            applyPadOrientation()
        }
        binding.btnSettings.setOnClickListener {
            val show = binding.settingsPanel.visibility != View.VISIBLE
            binding.settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
            if (show) closeKeyboardPanel()
            applyChrome()
        }

        // 横屏底栏收起时右下角的小箭头: ▲ 展开底栏 / ▼ 收起
        binding.btnToolbarToggle.setOnClickListener {
            landToolsOpen = !landToolsOpen
            applyChrome()
        }
        // 横屏底栏专用按钮 (顶栏在横屏已隐藏, 功能挪到这里)
        binding.btnLandDevice.setOnClickListener { showDeviceDialog() }
        binding.btnLandSettings.setOnClickListener {
            if (binding.settingsPanel.visibility != View.VISIBLE) {
                closeKeyboardPanel()
                binding.settingsPanel.visibility = View.VISIBLE
            }
            collapseLandTools()
        }
        binding.btnLandRotate.setOnClickListener {
            prefs.padPortrait = true
            applyPadOrientation()
        }

        // 体感指针开关
        binding.btnAir.setOnClickListener {
            if (!airMouse.available) {
                toast("本机缺少陀螺仪/旋转向量传感器")
                return@setOnClickListener
            }
            val on = !binding.btnAir.isSelected
            if (on) {
                airMouse.start()
                binding.pad.pointerMoveEnabled = false // 单指不移指针, 只留点击/滚动/手势
                toast("体感指针已开启: 手持转动手机即可移动指针")
            } else {
                airMouse.stop()
                binding.pad.pointerMoveEnabled = true
                toast("体感指针已关闭")
            }
            binding.btnAir.isSelected = on
            prefs.airMouseEnabled = on
            collapseLandTools() // 横屏: 选完收起底栏, 整屏触摸板
        }

        // 语音输入: 不再自研识别, 直接调用手机输入法键盘(自带语音识别: 搜狗/讯飞/豆包/系统输入法)
        // 点「按住 说话」→ 弹出输入法 → 点键盘上的 🎤 说话 → 识别文字进输入框 → 点「发送」
        binding.btnMic.setOnClickListener {
            openKeyboardPanel(voiceHint = true)
            collapseLandTools()
            toast("已弹出手机键盘: 点键盘上的 🎤 说话, 说完点「发送」")
        }
    }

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

    // ---------- 设置面板 ----------

    private fun setupSettings() {
        binding.seekSens.max = 27 // 0.3 ~ 3.0, 步长 0.1
        binding.seekSens.progress = ((prefs.sensitivity - 0.3f) * 10).toInt()
        binding.txtSensVal.text = String.format("%.1f", prefs.sensitivity)

        binding.seekScroll.max = 27
        binding.seekScroll.progress = ((prefs.scrollSensitivity - 0.3f) * 10).toInt()
        binding.txtScrollVal.text = String.format("%.1f", prefs.scrollSensitivity)

        binding.seekSens.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.sensitivity = 0.3f + p * 0.1f
            binding.txtSensVal.text = String.format("%.1f", prefs.sensitivity)
            applySettingsToPad()
        })
        binding.seekScroll.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.scrollSensitivity = 0.3f + p * 0.1f
            binding.txtScrollVal.text = String.format("%.1f", prefs.scrollSensitivity)
            applySettingsToPad()
        })

        binding.swNatural.isChecked = prefs.naturalScroll
        binding.swTap.isChecked = prefs.tapToClick
        binding.swHaptic.isChecked = prefs.haptic

        binding.swNatural.setOnCheckedChangeListener { _, checked ->
            prefs.naturalScroll = checked; applySettingsToPad()
        }
        binding.swTap.setOnCheckedChangeListener { _, checked ->
            prefs.tapToClick = checked; applySettingsToPad()
        }
        binding.swHaptic.setOnCheckedChangeListener { _, checked ->
            prefs.haptic = checked; applySettingsToPad()
        }

        // ---- Apple 手势 ----
        binding.swInertia.isChecked = prefs.inertia
        binding.swTwoNav.isChecked = prefs.twoFingerNav
        binding.swThreeDrag.isChecked = prefs.threeFingerDrag
        binding.swThreeImm.isChecked = prefs.threeFingerDragImmediate
        binding.swThreeGest.isChecked = prefs.threeFingerGestures
        updateThreeLRLabel()

        binding.swInertia.setOnCheckedChangeListener { _, c ->
            prefs.inertia = c; applySettingsToPad()
        }
        binding.swTwoNav.setOnCheckedChangeListener { _, c ->
            prefs.twoFingerNav = c; applySettingsToPad()
        }
        binding.swThreeDrag.setOnCheckedChangeListener { _, c ->
            prefs.threeFingerDrag = c; applySettingsToPad()
        }
        binding.swThreeImm.setOnCheckedChangeListener { _, c ->
            prefs.threeFingerDragImmediate = c; applySettingsToPad()
        }
        binding.swThreeGest.setOnCheckedChangeListener { _, c ->
            prefs.threeFingerGestures = c; applySettingsToPad()
        }
        binding.btnThreeLR.setOnClickListener {
            prefs.threeFingerLR = when (prefs.threeFingerLR) {
                "app" -> "desktop"; "desktop" -> "nav"; else -> "app"
            }
            updateThreeLRLabel()
        }

        // ---- 体感指针 ----
        binding.seekAir.max = 27
        binding.seekAir.progress = ((prefs.airMouseSens - 0.3f) * 10).toInt()
        binding.txtAirVal.text = String.format("%.1f", prefs.airMouseSens)
        binding.seekAir.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.airMouseSens = 0.3f + p * 0.1f
            binding.txtAirVal.text = String.format("%.1f", prefs.airMouseSens)
            applyAirMouseFromPrefs()
        })
        binding.swAirInvX.isChecked = prefs.airInvertX
        binding.swAirInvY.isChecked = prefs.airInvertY
        binding.swAirInvX.setOnCheckedChangeListener { _, c ->
            prefs.airInvertX = c; applyAirMouseFromPrefs()
        }
        binding.swAirInvY.setOnCheckedChangeListener { _, c ->
            prefs.airInvertY = c; applyAirMouseFromPrefs()
        }

        // ---- 中文输入通道 ----
        if (Platform.LEGACY) {
            // 旧机网络版只有网络通道 (服务端 Unicode 注入), 无蓝牙 HexNumpad 选项
            (binding.swUniHex.parent as? View)?.visibility = View.GONE
        }
        binding.swUniHex.isChecked = prefs.unicodeHex
        binding.swUniHex.setOnCheckedChangeListener { _, c ->
            prefs.unicodeHex = c
            link.unicodeHexMode = c
            toast(if (c) "中文输入: HexNumpad (Alt+十六进制, 电脑需开启 EnableHexNumpad)" else "中文输入: GBK 字节码 (中文 Windows 免配置)")
        }

        // ---- 系统手势防护 ----
        binding.swProtect.isChecked = gestureShieldActive()
        binding.swProtect.setOnCheckedChangeListener { _, c ->
            if (c) enableGestureShield() else disableGestureShield()
        }

        binding.btnCloseSettings.setOnClickListener { binding.settingsPanel.visibility = View.GONE; applyChrome() }
    }

    private fun updateThreeLRLabel() {
        binding.btnThreeLR.text = when (prefs.threeFingerLR) {
            "desktop" -> "三指左右: 虚拟桌面"
            "nav" -> "三指左右: 前进/后退"
            else -> "三指左右: 切换应用"
        }
    }

    private fun applySettingsToPad() {
        binding.pad.sensitivity = prefs.sensitivity
        binding.pad.scrollSensitivity = prefs.scrollSensitivity
        binding.pad.naturalScroll = prefs.naturalScroll
        binding.pad.tapToClick = prefs.tapToClick
        binding.pad.hapticEnabled = prefs.haptic
        binding.pad.inertiaEnabled = prefs.inertia
        binding.pad.twoFingerNav = prefs.twoFingerNav
        binding.pad.threeFingerDrag = prefs.threeFingerDrag
        binding.pad.threeFingerDragImmediate = prefs.threeFingerDragImmediate
        binding.pad.threeFingerGestures = prefs.threeFingerGestures
    }

    private fun applyAirMouseFromPrefs() {
        airMouse.gain = 900f * prefs.airMouseSens
        airMouse.invertX = prefs.airInvertX
        airMouse.invertY = prefs.airInvertY
    }

    // ---------- 系统手势防护 (屏蔽三指截屏 / 双指长按小爱) ----------

    private val KEY_THREE = "enable_three_gesture"
    private val KEY_TWO = "two_gesture_long_press"

    private fun gestureShieldActive(): Boolean =
        Settings.System.getString(contentResolver, KEY_THREE) == "0"

    private fun enableGestureShield() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(this)) {
            toast("需要「修改系统设置」权限, 请在接下来的页面中允许")
            binding.swProtect.isChecked = false
            startActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
            )
            return
        }
        // 备份旧值以便恢复
        if (prefs.backupThreeGesture == null) {
            prefs.backupThreeGesture = Settings.System.getString(contentResolver, KEY_THREE) ?: "1"
        }
        if (prefs.backupTwoGesture == null) {
            prefs.backupTwoGesture = Settings.System.getString(contentResolver, KEY_TWO)
                ?: "launch_xiaoai_screen_identification"
        }
        Settings.System.putString(contentResolver, KEY_THREE, "0")
        Settings.System.putString(contentResolver, KEY_TWO, "null")
        val ok = gestureShieldActive()
        if (ok) {
            prefs.protectGestures = true
            toast("系统手势已屏蔽: 三指截屏/小爱不会再被触发")
        } else {
            binding.swProtect.isChecked = false
            toast("写入失败, 请到 设置→更多设置→快捷手势 手动关闭三指截屏")
        }
    }

    private fun disableGestureShield() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(this)) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
            )
            return
        }
        Settings.System.putString(
            contentResolver, KEY_THREE, prefs.backupThreeGesture ?: "1"
        )
        Settings.System.putString(
            contentResolver, KEY_TWO, prefs.backupTwoGesture ?: "launch_xiaoai_screen_identification"
        )
        prefs.protectGestures = false
        toast("系统手势已恢复")
    }

    // ---------- 键盘面板 (手机输入法: 九宫格/26键/拼音/手写/键盘自带语音) ----------

    private fun setupKeyboard() {
        binding.btnCloseKbd.setOnClickListener { closeKeyboardPanel() }

        // 点「发送」: 打字模式 = 发送并清空; 语音模式 = 同步改动到电脑(不重复打)
        binding.btnSendText.setOnClickListener { sendTypedText() }
        // 「新一段」(仅语音模式显示): 清空手机输入框但不动电脑
        binding.btnNewSeg.setOnClickListener { startNewSegPanel() }

        // 「说完自动发」开关 (只在语音模式显示, 记住选择)
        binding.swKbdAuto.isChecked = prefs.autoSend
        binding.swKbdAuto.setOnCheckedChangeListener { _, c ->
            prefs.autoSend = c
            if (c) scheduleAutoSend() else cancelAutoSend()
        }
        // 输入框文字变化: 语音识别/输入法上屏后停顿约 1 秒自动发送; 期间继续改字会重新计时
        binding.kbdInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressAuto) return
                if (s.isNullOrEmpty()) {
                    // 手动删空 = 另起一段, 电脑上已打好的字不动
                    cancelAutoSend()
                    voiceSync.reset()
                } else {
                    scheduleAutoSend()
                }
            }
        })
        binding.kbdInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO || enter
            ) {
                if (voiceAutoMode) onKbdEnter() else sendTypedText()
                true
            } else false
        }

        // 切换输入法 (选 搜狗 / 讯飞 / 豆包 / 系统输入法等带语音的键盘)
        binding.btnImePicker.setOnClickListener {
            try {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showInputMethodPicker()
            } catch (e: Exception) {
                toast("请到 系统设置→更多设置→语言与输入法 里切换")
            }
        }

        // 软键盘弹出/收起: 根布局底部让出键盘高度(沉浸式下系统不会自动缩), 面板正好贴在键盘上方;
        // 同时收起顶栏/底栏和提示文字, 保证面板放得下(横屏键盘较高)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (imeBottom != lastImeBottom) {
                lastImeBottom = imeBottom
                v.setPadding(0, 0, 0, imeBottom)
                applyImeChrome(imeBottom > 0)
            }
            insets
        }
        binding.root.doOnLayout { v ->
            // 触发一次初始 insets 分发
            ViewCompat.requestApplyInsets(v)
        }
    }

    /** 软键盘显示时隐藏顶栏/底栏/提示, 只留输入行 + 键盘 */
    private fun applyImeChrome(ime: Boolean) {
        if (imeShown == ime) return
        imeShown = ime
        applyChrome()
    }

    /**
     * 顶栏 / 底栏 / 小箭头 统一刷新:
     *  - 竖屏: 顶栏 + 底栏照旧 (软键盘弹出时临时隐藏)
     *  - 横屏: 顶栏整条不要 (时间/状态/信息都不占地方), 整块屏幕都是触摸板;
     *          底栏默认收起, 右下角小箭头 ▲ 展开 / ▼ 收起; 键盘弹出或设置面板打开时小箭头也隐藏
     */
    private fun applyChrome() {
        val portrait = prefs.padPortrait
        val panelOpen = binding.keyboardPanel.visibility == View.VISIBLE
        val hideByIme = imeShown && panelOpen
        binding.kbdHint.visibility = if (hideByIme) View.GONE else View.VISIBLE
        if (portrait) {
            binding.topBar.visibility = if (hideByIme) View.GONE else View.VISIBLE
            binding.toolbar.visibility = if (hideByIme) View.GONE else View.VISIBLE
            binding.btnToolbarToggle.visibility = View.GONE
        } else {
            val settingsOpen = binding.settingsPanel.visibility == View.VISIBLE
            binding.topBar.visibility = View.GONE
            binding.toolbar.visibility =
                if (landToolsOpen && !hideByIme && !settingsOpen) View.VISIBLE else View.GONE
            binding.btnToolbarToggle.visibility =
                if (hideByIme || settingsOpen) View.GONE else View.VISIBLE
            binding.btnToolbarToggle.text = if (landToolsOpen) "▼" else "▲"
        }
    }

    /** 横屏时从底栏选了功能 → 收起底栏, 恢复整屏触摸板 */
    private fun collapseLandTools() {
        if (!prefs.padPortrait) landToolsOpen = false
        applyChrome()
    }

    /** 语音模式: 文字停止变化 AUTO_SEND_DELAY_MS 后自动发送 (正在组字/识别中会继续等) */
    private fun scheduleAutoSend() {
        cancelAutoSend()
        if (!voiceAutoMode || !prefs.autoSend) return
        if (binding.keyboardPanel.visibility != View.VISIBLE) return
        val txt = binding.kbdInput.text?.toString().orEmpty()
        if (txt.isEmpty()) return
        val r = Runnable {
            autoRunnable = null
            if (isDestroyed || !voiceAutoMode || !prefs.autoSend) return@Runnable
            if (binding.keyboardPanel.visibility != View.VISIBLE) return@Runnable
            val ed = binding.kbdInput.text
            // 输入法还在组字/识别中(带下划线的 composing 文本) → 不急着发, 等它定稿
            if (ed != null && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(ed) >= 0) {
                scheduleAutoSend()
                return@Runnable
            }
            if (ed.isNullOrEmpty()) return@Runnable
            syncVoiceToPc(auto = true)
        }
        autoRunnable = r
        autoHandler.postDelayed(r, AUTO_SEND_DELAY_MS)
    }

    private fun cancelAutoSend() {
        autoRunnable?.let { autoHandler.removeCallbacks(it) }
        autoRunnable = null
    }

    private fun openKeyboardPanel(voiceHint: Boolean) {
        cancelAutoSend()
        voiceSync.reset()
        voiceAutoMode = voiceHint
        binding.settingsPanel.visibility = View.GONE
        binding.keyboardPanel.visibility = View.VISIBLE
        if (!prefs.padPortrait) landToolsOpen = false
        applyChrome()
        binding.btnKbd.isSelected = true
        binding.swKbdAuto.visibility = if (voiceHint) View.VISIBLE else View.GONE
        binding.btnNewSeg.visibility = if (voiceHint) View.VISIBLE else View.GONE
        binding.swKbdAuto.isChecked = prefs.autoSend
        binding.kbdHint.text = if (voiceHint) {
            "点 🎤 说完约1秒自动发; 发完还能改框里字→电脑那段跟着改; 按键盘回车=同步+电脑回车发出\n键盘没有🎤? 点「输入法」换 搜狗/讯飞/豆包 等"
        } else {
            "手机输入法键盘(九宫格/26键/拼音/手写/🎤语音)打字 → 点「发送」打到电脑\n中文要稳: 电脑开着 PhoneTouchpadServer / server.py"
        }
        binding.kbdInput.requestFocus()
        binding.kbdInput.postDelayed({
            if (binding.keyboardPanel.visibility != View.VISIBLE) return@postDelayed
            binding.kbdInput.requestFocus()
            try {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(binding.kbdInput, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }, 80)
    }

    private fun closeKeyboardPanel() {
        cancelAutoSend()
        voiceSync.reset()
        voiceAutoMode = false
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(binding.kbdInput.windowToken, 0)
        } catch (_: Exception) {
        }
        binding.kbdInput.clearFocus()
        binding.keyboardPanel.visibility = View.GONE
        binding.btnKbd.isSelected = false
        applyImeChrome(false)
        applyChrome()
    }

    /** 把输入框里的文字发到电脑 (auto=true 表示语音上屏后的自动同步) */
    private fun sendTypedText(auto: Boolean = false) {
        if (voiceAutoMode) {
            syncVoiceToPc(auto)
            return
        }
        cancelAutoSend()
        val text = binding.kbdInput.text?.toString().orEmpty()
        if (text.isEmpty()) {
            toast("输入框是空的: 先打字或点键盘上的 🎤 说话")
            return
        }
        if (!link.isConnected) {
            toast("还没连接电脑, 请先回首页连接")
            return
        }
        // 中文不能走纯蓝牙 (HID 键盘只能发英文数字, Alt 码在电脑上会变乱码/快捷键)
        if (text.any { it.code > 127 } && !PcLinks.net(this).isConnected) {
            showNeedNetDialog(text)
            return
        }
        doSendTypedText(text)
    }

    /**
     * 语音模式: 把输入框当前内容同步到电脑。
     * 新的一段直接打; 已发过再改字 → 按公共前缀退格删旧尾巴 + 补打新内容; 电脑上那段跟着变。
     * @return true = 已同步/无需同步; false = 未连电脑或中文通道未通(已提示)
     */
    private fun syncVoiceToPc(auto: Boolean): Boolean {
        cancelAutoSend()
        val text = binding.kbdInput.text?.toString().orEmpty()
        if (text.isEmpty()) {
            voiceSync.reset()
            if (!auto) toast("输入框是空的: 先点键盘上的 🎤 说话")
            return true
        }
        if (!link.isConnected) {
            if (!auto) toast("还没连接电脑, 请先回首页连接")
            return false
        }
        // 中文不能走纯蓝牙 (HID 键盘只能发英文数字, Alt 码会变乱码/快捷键)
        if (text.any { it.code > 127 } && !PcLinks.net(this).isConnected) {
            showNeedNetDialog(text)
            return false
        }
        val d = voiceSync.diff(text)
        if (d == null) {
            if (!auto) toast("内容和电脑上一致, 不用重复发送")
            return true
        }
        val wasEditing = voiceSync.inSession
        val viaNet = PcLinks.net(this).isConnected
        repeat(d.first) { link.tapNamedKey("Backspace") }
        if (d.second.isNotEmpty()) link.typeText(d.second)
        voiceSync.commit(text)
        if (!wasEditing) {
            toast(
                if (viaNet) "已发送(网络): ${text.take(20)}${if (text.length > 20) "…" else ""}"
                else "已发送(蓝牙·英文数字): ${text.take(20)}"
            )
        } else {
            val extra = if (d.second.isNotEmpty()) " + 补打 ${d.second.length} 字" else ""
            toast("已同步修改到电脑 (退格 ${d.first} 字$extra)")
        }
        return true
    }

    /** 语音模式下手机键盘的回车/发送: 同步改动 → 给电脑按回车 → 清空另起一段 */
    private fun onKbdEnter() {
        val text = binding.kbdInput.text?.toString().orEmpty()
        if (text.isNotEmpty()) {
            if (!syncVoiceToPc(auto = false)) return
        }
        if (!link.isConnected) {
            toast("还没连接电脑, 请先回首页连接")
            return
        }
        link.tapNamedKey("Enter")
        clearPanelInputAndReset()
        toast("已同步并回车发送 · 手机已另起一段")
    }

    /** 新一段: 清空手机输入框, 电脑上的字保留不动 */
    private fun startNewSegPanel() {
        clearPanelInputAndReset()
        toast("已清空手机输入框(电脑上的字不动), 下一段会接在后面输入")
    }

    private fun clearPanelInputAndReset() {
        cancelAutoSend()
        voiceSync.reset()
        suppressAuto = true
        try {
            binding.kbdInput.text?.clear()
        } finally {
            suppressAuto = false
        }
    }

    private fun doSendTypedText(text: String) {
        val viaNet = PcLinks.net(this).isConnected
        if (Platform.LEGACY && !viaNet) {
            toast("未连接电脑, 请先点右上「网络✗」连接")
            return
        }
        link.typeText(text)
        if (binding.kbdInput.text?.toString() == text) {
            suppressAuto = true
            try {
                binding.kbdInput.text?.clear()
            } finally {
                suppressAuto = false
            }
        }
        cancelAutoSend()
        toast(
            if (viaNet) "已发送(网络): ${text.take(20)}${if (text.length > 20) "…" else ""}"
            else "已发送(蓝牙·英文数字): ${text.take(20)}"
        )
    }

    /** 含中文但网络通道没连上: 说明原因并一键重连 (不再把汉字丢给蓝牙变乱码) */
    private fun showNeedNetDialog(text: String) {
        val host = prefs.netHost
        val where = if (host != null) "（连不上 $host:${prefs.netPort}，电脑端 server.py 没开？）" else "（还没配置电脑地址）"
        val msg = if (Platform.LEGACY) {
            "旧机网络版只能通过电脑端 server.py 发文字，现在网络通道没连上$where\n\n" +
                "① 电脑上运行 python server.py（Mac 见使用说明）\n" +
                "② 点「重试连接并发送」或先去「打开网络设置」填电脑 IP / 配对码。"
        } else {
            "手机输入框里字是对的，但蓝牙 HID 键盘只能打英文/数字；中文必须走电脑端 server.py 的网络通道。\n\n" +
                "现在网络通道没连上$where\n\n" +
                "① 电脑上双击 phone-touchpad 文件夹里的 run.bat（或运行 python server.py）\n" +
                "② 回到这里点「重试连接并发送」，连上后中文就能正常打到电脑。\n\n" +
                "英文/数字可以直接走蓝牙发送。"
        }
        AlertDialog.Builder(this)
            .setTitle(if (Platform.LEGACY) "需要连接电脑" else "中文要走网络通道")
            .setMessage(msg)
            .setPositiveButton("重试连接并发送") { _, _ -> retryNetAndSend(text) }
            .setNeutralButton("打开网络设置") { _, _ ->
                startActivity(Intent(this, NetActivity::class.java))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun retryNetAndSend(text: String) {
        val net = PcLinks.net(this)
        if (net.isConnected) {
            if (voiceAutoMode) syncVoiceToPc(auto = false) else doSendTypedText(text)
            return
        }
        val host = prefs.netHost
        if (host == null) {
            toast("先配置电脑 IP 和配对码")
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        net.connect(host, prefs.netPort, prefs.netPin ?: "")
        toast("正在连接电脑…")
        waitNetThenSend(text, 0)
    }

    private fun waitNetThenSend(text: String, attempt: Int) {
        binding.root.postDelayed({
            if (isDestroyed) return@postDelayed
            if (PcLinks.net(this).isConnected) {
                if (voiceAutoMode) syncVoiceToPc(auto = false) else doSendTypedText(text)
            } else if (attempt < 14) {
                waitNetThenSend(text, attempt + 1)
            } else {
                toast("还是连不上: 确认电脑已运行 server.py 且手机和电脑在同一 WiFi")
            }
        }, 500)
    }

    // ---------- 工具 ----------

    private fun simpleSeek(onChange: (Int) -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
