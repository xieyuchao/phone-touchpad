package com.workbuddy.phonetouchpad

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * 蓝牙 HID 设备封装: 注册组合键鼠、连接电脑主机、发送鼠标/键盘报告。
 *
 * 关键约定 (与 Android 官方 API 一致):
 *  - [BluetoothHidDevice.sendReport] 的 data 参数不含 Report ID 字节
 *  - registerApp 的 QoS 参数可传 null
 *  - 鼠标单报告位移范围 ±127, 大位移自动拆分
 *
 * 所有报告在专用发送线程里串行发出, 点击/按键的按下-松开
 * 用 sleep 间隔保证连击、连打不会粘连。
 */
@SuppressLint("MissingPermission")
class HidManager private constructor(context: Context) : HidLink {

    companion object {
        private const val TAG = "HidManager"
        private const val CLICK_HOLD_MS = 28L
        private const val KEY_HOLD_MS = 22L
        private const val KEY_GAP_MS = 12L
        private const val INERTIA_FRAME_MS = 16L
        private const val INERTIA_DECAY = 0.88f
        private const val RECONNECT_DELAY_MS = 1800L
        private const val RECONNECT_MAX = 4

        /** 进程级单例: 跨 Activity 保持 HID 注册与连接 */
        @Volatile
        private var instance: HidManager? = null

        fun get(context: Context): HidManager =
            instance ?: synchronized(this) {
                instance ?: HidManager(context.applicationContext).also {
                    instance = it
                    it.start()
                }
            }
    }

    override var listener: PcLink.Listener? = null

    private val appContext = context.applicationContext
    private var hidDevice: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null

    /** 断线自动重连的目标 (电脑/电视) */
    @Volatile
    private var lastHostDevice: BluetoothDevice? = null

    private var reconnectAttempts = 0

    /** 上次收到的连接状态: 过滤系统重复发的 DISCONNECTED 回调 (否则重连计数被瞬间打满) */
    @Volatile
    private var lastBtState = BluetoothProfile.STATE_DISCONNECTED

    /** 待执行的重连任务 (同一时刻只保留一个, 只在 sendHandler 线程/同步调用里改) */
    private var reconnectTask: Runnable? = null

    @Volatile
    private var connected = false

    override val isConnected: Boolean
        get() = connected

    @Volatile
    private var registered = false

    /** 当前按住的鼠标键位掩码 (bit0 左, bit1 右, bit2 中) */
    @Volatile
    private var buttons = 0

    private val sendThread = HandlerThread("hid-send").apply { start() }
    private val sendHandler = Handler(sendThread.looper)

    // ---------- 生命周期 ----------

    /**
     * 幂等且可重试:
     *  - 已启动/正在启动: 直接返回 (重复 getProfileProxy 会打断已建立的连接)
     *  - 无权限 / 蓝牙关闭 / 代理断开: 不残留 started, 等下次授权或开蓝牙后再 start 就能恢复
     */
    @Volatile
    private var started = false

    override fun start() {
        if (started) {
            // 已取到代理, 但注册被系统撤销了 (切后台/息屏/锁屏时系统会收回 HID 注册):
            // 回到前台时自动重新注册, 否则会一直"连不上"直到杀进程重开
            val d = hidDevice
            if (d != null && !registered && !registerPending &&
                SystemClock.uptimeMillis() - lastRegisterAt > 500
            ) {
                registerAttempts = 0
                tryRegister(d)
            }
            return
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return // 等用户授权后再启动
        }
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            listener?.onMessage("设备不支持蓝牙")
            return
        }
        if (!adapter.isEnabled) {
            listener?.onMessage("蓝牙未开启")
            return
        }
        started = true
        try {
            adapter.getProfileProxy(appContext, serviceListener, BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) {
            started = false
            Log.w(TAG, "start: ${e.message}")
        }
    }

    fun destroy() {
        try {
            hidDevice?.let {
                if (registered) it.unregisterApp()
                val adapter =
                    (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            }
        } catch (e: Exception) {
            Log.w(TAG, "destroy: ${e.message}")
        }
        hidDevice = null
        sendThread.quitSafely()
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            Log.i(TAG, "HID_DEVICE proxy connected")
            val device = proxy as BluetoothHidDevice
            hidDevice = device
            registerAttempts = 0
            tryRegister(device)
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                registered = false
                connected = false
                hidDevice = null
                started = false // 允许下次 start() 重新取代理并注册 (蓝牙重启/系统回收后自动恢复)
            }
        }
    }

    private var registerAttempts = 0

    /** registerApp 正在调用/等待系统回收结果中, 防止并发重复注册 */
    @Volatile
    private var registerPending = false

    /** 上次发起注册的时间戳 (节流, 避免生命周期回调里连续猛调 registerApp) */
    @Volatile
    private var lastRegisterAt = 0L

    /**
     * 注册 HID 设备 App。失败自动重试 (最多 8 次 × 0.7s):
     * 进程刚被杀/刚重启时旧注册可能还没释放, registerApp 会短暂返回 false。
     */
    private fun tryRegister(device: BluetoothHidDevice) {
        if (registerPending) return
        registerPending = true
        lastRegisterAt = SystemClock.uptimeMillis()
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Phone Touchpad",
            "Phone Touchpad Mouse & Keyboard",
            "WorkBuddy",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            HidDescriptor.BYTES
        )
        val ok = try {
            device.registerApp(
                sdp, null, null,
                Executors.newCachedThreadPool(),
                hidCallback
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "registerApp: ${e.message}")
            false
        }
        Log.i(TAG, "registerApp returned $ok (attempt ${registerAttempts + 1})")
        registerPending = false
        if (ok) {
            registerAttempts = 0
            listener?.onMessage("HID 已注册, 等待电脑连接")
        } else {
            registerAttempts++
            if (registerAttempts <= 8) {
                sendHandler.postDelayed({
                    if (!registered && hidDevice === device) tryRegister(device)
                }, 700)
            } else {
                registerAttempts = 0
                // 保留代理, 不置 started=false: 下次回到前台 start() 直接用同一个代理重试
                listener?.onMessage("HID 注册失败 · 请保持 App 在前台/亮屏")
            }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registeredNow: Boolean) {
            registered = registeredNow
            if (registeredNow) {
                registerPending = false
                registerAttempts = 0
            }
            Log.i(TAG, "onAppStatusChanged registered=$registeredNow plugged=$pluggedDevice")
            listener?.onRegisteredChanged(registeredNow)
            if (registeredNow) {
                // 稍等片刻再发起连接: 等系统注册流程落地, 避免在回调线程里重入 Binder
                sendHandler.postDelayed({
                    if (!registered || connected) return@postDelayed
                    if (pluggedDevice != null) {
                        connectTo(pluggedDevice) // 虚拟线缆尚在, 直接重连
                    } else {
                        autoConnectSaved()      // 没插线缆: 自动连回上次的电脑/电视
                    }
                }, 150)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            Log.i(TAG, "onConnectionStateChanged: $state")
            val prev = lastBtState
            lastBtState = state
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connected = true
                    host = device
                    lastHostDevice = device
                    reconnectAttempts = 0
                    cancelReconnect()
                    device?.address?.let { Prefs(appContext).lastDeviceAddress = it }
                    Prefs(appContext).connectionMode = "bt"
                    listener?.onConnectionChanged(state, device?.name ?: device?.address)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    if (host == device) host = null
                    buttons = 0
                    // 系统经常把 DISCONNECTED 重复发两遍 (A2DP/HFP 等 profile 连带通知):
                    // 同状态重复回调直接忽略, 避免重连计数一次加 2、多个重连任务同时发出
                    if (prev == BluetoothProfile.STATE_DISCONNECTED) return
                    listener?.onConnectionChanged(state, null)
                    scheduleReconnect(device)
                }
                else -> { // STATE_CONNECTING
                    if (prev != state) listener?.onConnectionChanged(state, device?.name)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            device?.let {
                hidDevice?.replyReport(it, type, id, ByteArray(bufferSize.coerceAtLeast(1)))
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            // 键盘 LED 输出报告: data[0] bit0=NumLock bit1=CapsLock bit2=ScrollLock
            if (data != null && data.isNotEmpty() && type.toInt() == 2 && id.toInt() == HidDescriptor.KEYBOARD_REPORT_ID) {
                numLockOn = (data[0].toInt() and 0x01) != 0
                numLockKnown = true
                Log.i(TAG, "keyboard LEDs=0x${data[0].toInt() and 0xFF} numLock=$numLockOn")
            }
        }

        override fun onSetProtocol(device: BluetoothDevice?, protocol: Byte) {
            Log.i(TAG, "onSetProtocol: $protocol")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice?) {
            if (!connected) return
            connected = false
            lastBtState = BluetoothProfile.STATE_DISCONNECTED
            listener?.onConnectionChanged(BluetoothProfile.STATE_DISCONNECTED, null)
            scheduleReconnect(device)
        }
    }

    private fun cancelReconnect() {
        reconnectTask?.let { sendHandler.removeCallbacks(it) }
        reconnectTask = null
    }

    /**
     * 断线自动重连 (蓝牙稳定性): 1.8s 起指数退避, 最多 4 次。
     * 电视/电脑休眠唤醒后无需手动重连。
     */
    private fun scheduleReconnect(device: BluetoothDevice?) {
        val target = device ?: lastHostDevice ?: return
        if (reconnectAttempts >= RECONNECT_MAX) {
            // 试满 4 次还连不上: 大概率电脑端配对记录失效, 提示用户重新配对
            listener?.onMessage("蓝牙连接失败 · 请在电脑上删除本机后重新配对")
            return
        }
        reconnectAttempts++
        val delay = RECONNECT_DELAY_MS * reconnectAttempts
        Log.i(TAG, "auto reconnect #$reconnectAttempts in ${delay}ms -> ${target.address}")
        cancelReconnect()
        val task = Runnable {
            reconnectTask = null
            if (connected || !registered || hidDevice == null) return@Runnable
            listener?.onMessage("正在重连 ${target.name ?: target.address}…")
            val ok = hidDevice?.connect(target) ?: false
            if (!ok) Log.w(TAG, "reconnect connect() returned false")
        }
        reconnectTask = task
        sendHandler.postDelayed(task, delay)
    }

    // ---------- 连接管理 ----------

    /** 注册完成后自动连回上次成功的电脑/电视 */
    private fun autoConnectSaved() {
        if (connected) return
        val addr = Prefs(appContext).lastDeviceAddress ?: return
        val adapter =
            (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                ?: return
        val dev = adapter.bondedDevices?.firstOrNull { it.address == addr } ?: return
        reconnectAttempts = 0
        connectTo(dev)
    }

    /**
     * 供首页/页面调用: 立即重试连接上次的电脑/电视 (复位重连计数)。
     * 若 HID 尚未注册完成, 注册回调里会自动补一次连接。
     */
    override fun reconnectLast() {
        if (connected) return
        reconnectAttempts = 0
        if (registered) {
            autoConnectSaved()
        } else {
            // 注册被系统收回 (切过后台/息屏): 先重新注册, 注册成功的回调里会自动连回
            val d = hidDevice
            if (d != null && !registerPending) {
                registerAttempts = 0
                tryRegister(d)
            }
        }
    }

    override fun connectTo(device: BluetoothDevice): Boolean {
        val ok = hidDevice?.connect(device) ?: false
        Log.i(TAG, "connectTo(${device.address}) = $ok")
        listener?.onMessage(
            if (ok) "正在连接 ${device.name ?: device.address}…请在电脑上确认"
            else "发起连接失败"
        )
        return ok
    }

    fun disconnect() {
        host?.let { hidDevice?.disconnect(it) }
    }

    // ---------- 报告发送 (仅在发送线程调用) ----------

    private fun sendMouse(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val dev = host ?: return
        val data = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        val ok = hidDevice?.sendReport(dev, HidDescriptor.MOUSE_REPORT_ID, data) ?: false
        if (!ok) Log.w(TAG, "sendMouse failed")
    }

    private fun sendKeyboard(mods: Int, usages: IntArray) {
        val dev = host ?: return
        val data = ByteArray(HidDescriptor.KEYBOARD_REPORT_SIZE)
        data[0] = mods.toByte()
        for (i in 0 until 6) {
            data[2 + i] = usages.getOrElse(i) { 0 }.toByte()
        }
        val ok = hidDevice?.sendReport(dev, HidDescriptor.KEYBOARD_REPORT_ID, data) ?: false
        if (!ok) Log.w(TAG, "sendKeyboard failed")
    }

    // ---------- 对外 API ----------

    /** 相对移动 (HID 单位, 约等于像素), 大位移自动拆帧 */
    override fun move(dx: Float, dy: Float) {
        if (!isConnected) return
        val ix = Math.round(dx)
        val iy = Math.round(dy)
        if (ix == 0 && iy == 0) return
        sendHandler.post {
            var x = ix
            var y = iy
            while (x != 0 || y != 0) {
                val sx = x.coerceIn(-127, 127)
                val sy = y.coerceIn(-127, 127)
                sendMouse(buttons, sx, sy, 0)
                x -= sx
                y -= sy
            }
        }
    }

    /**
     * 滚轮。dy 正值向上滚; dx 用 Shift+滚轮模拟横向滚动
     * (无倾斜滚轮的标准 HID 鼠标在 Windows 下的通用做法)。
     * 分数累积跨帧保留, 慢速滑动不丢步、不卡顿。
     */
    private var wheelAccY = 0f
    private var wheelAccX = 0f

    override fun scroll(dy: Float, dx: Float) {
        if (!isConnected) return
        sendHandler.post {
            wheelAccY += dy
            var wy = Math.round(wheelAccY)
            wheelAccY -= wy
            while (wy != 0) {
                val sy = wy.coerceIn(-127, 127)
                sendMouse(buttons, 0, 0, sy)
                wy -= sy
            }
            wheelAccX += dx
            var wx = Math.round(wheelAccX)
            wheelAccX -= wx
            if (wx != 0) {
                sendKeyboard(KeyMap.MOD_LSHIFT, intArrayOf())
                while (wx != 0) {
                    val sx = wx.coerceIn(-127, 127)
                    sendMouse(buttons, 0, 0, sx)
                    wx -= sx
                }
                sendKeyboard(0, intArrayOf())
            }
        }
    }

    /** 按住/松开鼠标键。button: 0=左 1=右 2=中。用于拖拽 */
    override fun setButton(button: Int, down: Boolean) {
        if (!isConnected) return
        val bit = 1 shl button
        buttons = if (down) buttons or bit else buttons and bit.inv()
        sendHandler.post { sendMouse(buttons, 0, 0, 0) }
    }

    /** 单击: 发送线程内 按下-停顿-松开, 保证双击/连击时序正确 */
    override fun click(button: Int) {
        if (!isConnected) return
        val bit = 1 shl button
        sendHandler.post {
            buttons = buttons or bit
            sendMouse(buttons, 0, 0, 0)
            SystemClock.sleep(CLICK_HOLD_MS)
            buttons = buttons and bit.inv()
            sendMouse(buttons, 0, 0, 0)
        }
    }

    /** 双击 (体感/遥控页按钮) */
    override fun doubleClick(button: Int) {
        if (!isConnected) return
        val bit = 1 shl button
        sendHandler.post {
            repeat(2) {
                buttons = buttons or bit
                sendMouse(buttons, 0, 0, 0)
                SystemClock.sleep(CLICK_HOLD_MS)
                buttons = buttons and bit.inv()
                sendMouse(buttons, 0, 0, 0)
                SystemClock.sleep(55)
            }
        }
    }

    /** 按一次键: 按下-停顿-松开-键间隔, 逐个串行 */
    override fun tapKey(usage: Int, mods: Int) {
        if (!isConnected) return
        sendHandler.post {
            sendKeyboard(mods, intArrayOf(usage))
            SystemClock.sleep(KEY_HOLD_MS)
            sendKeyboard(0, intArrayOf())
            SystemClock.sleep(KEY_GAP_MS)
        }
    }

    /** 按命名键 (见 [KeyMap.NAMED]) */
    override fun tapNamedKey(name: String, mods: Int) {
        val usage = KeyMap.NAMED[name] ?: return
        tapKey(usage, mods)
    }

    /** 组合键: 如 mods=Control, name="c" */
    override fun tapCombo(modName: String, keyName: String) {
        val mod = KeyMap.MODS[modName] ?: return
        val usage = if (keyName.length == 1) {
            KeyMap.strokeOf(keyName[0])?.usage ?: return
        } else {
            KeyMap.NAMED[keyName] ?: return
        }
        tapKey(usage, mod)
    }

    /** 输入文本: ASCII 走常规键位; 中文等走 Unicode 通道 (见 [unicodeHexMode]) */
    override fun typeText(text: String) {
        if (!isConnected) return
        for (ch in text) {
            val stroke = KeyMap.strokeOf(ch)
            if (stroke != null) {
                tapKey(stroke.usage, stroke.mods)
            } else {
                typeUnicodeChar(ch)
            }
        }
    }

    /**
     * 非 ASCII 字符输入通道:
     *  true  = HexNumpad (Alt + 小键盘+ + 十六进制码), 需在电脑上启用
     *          注册表 HKCU\Control Panel\Input Method\EnableHexNumpad = "1"
     *  false = GBK 双字节 Alt 码 (Alt+0+十进制字节), 需电脑为中文代码页
     */
    override var unicodeHexMode = true

    private fun typeUnicodeChar(ch: Char) {
        if (unicodeHexMode) typeHexChar(ch) else typeGbkChar(ch)
    }

    /** Alt + 小键盘Plus + 十六进制 Unicode 码 + 松 Alt */
    private fun typeHexChar(ch: Char) {
        val hex = Integer.toHexString(ch.code)
        sendHandler.post {
            sendKeyboard(KeyMap.MOD_LALT, intArrayOf()) // Alt 按住
            sendKeyboard(KeyMap.MOD_LALT, intArrayOf(KeyMap.KEY_KP_PLUS))
            SystemClock.sleep(KEY_HOLD_MS)
            sendKeyboard(KeyMap.MOD_LALT, intArrayOf()) // KP+ 松开, Alt 仍按住
            SystemClock.sleep(KEY_GAP_MS)
            for (c in hex) {
                val d = c.digitToInt(16)
                // 0-9 用数字小键盘; A-F 没有小键盘键, 用字母键 A-F (usage 0x04..0x09, 无需 Shift)
                val usage = if (d < 10) KeyMap.kpDigit(d) else 0x04 + (d - 10)
                sendKeyboard(KeyMap.MOD_LALT, intArrayOf(usage))
                SystemClock.sleep(KEY_HOLD_MS)
                sendKeyboard(KeyMap.MOD_LALT, intArrayOf())
                SystemClock.sleep(KEY_GAP_MS)
            }
            sendKeyboard(0, intArrayOf()) // 松 Alt → 提交字符
            SystemClock.sleep(KEY_GAP_MS)
        }
    }

    /**
     * 电脑键盘 LED 状态 (来自主机发来的键盘输出报告): NumLock 关了的话
     * 小键盘数字键会变成 Home/End/方向键, Alt+数字 码就会输成乱码 → 现开现关。
     */
    @Volatile
    private var numLockOn = true

    @Volatile
    private var numLockKnown = false

    /** GBK 双字节: 每字节 Alt+0+十进制 (ANSI 码页), 两个字节合并成一个汉字 */
    private fun typeGbkChar(ch: Char) {
        val bytes = ch.toString().toByteArray(java.nio.charset.Charset.forName("GBK"))
        if (bytes.isEmpty()) return
        sendHandler.post {
            val needFixNumLock = numLockKnown && !numLockOn
            if (needFixNumLock) {
                sendKeyboard(0, intArrayOf(0x53)) // NumLock 开
                SystemClock.sleep(40)
            }
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                val seq = listOf(0) + v.toString().map { it - '0' } // 前导 0 = ANSI
                sendKeyboard(KeyMap.MOD_LALT, intArrayOf())
                for (d in seq) {
                    sendKeyboard(KeyMap.MOD_LALT, intArrayOf(KeyMap.kpDigit(d)))
                    SystemClock.sleep(KEY_HOLD_MS)
                    sendKeyboard(KeyMap.MOD_LALT, intArrayOf())
                    SystemClock.sleep(KEY_GAP_MS)
                }
                sendKeyboard(0, intArrayOf()) // 松 Alt 提交该字节
                SystemClock.sleep(KEY_GAP_MS)
            }
            if (needFixNumLock) {
                sendKeyboard(0, intArrayOf(0x53)) // NumLock 复原
                SystemClock.sleep(40)
            }
        }
    }

    // ---------- 组合键 / 手势快捷动作 ----------

    /** 组合键: 按住修饰键 + 主键 + 全松开 (串行, 保证 Alt+Tab 类快捷键时序正确) */
    override fun chord(mods: Int, key: Int) {
        if (!isConnected) return
        sendHandler.post {
            sendKeyboard(mods, intArrayOf(key))
            SystemClock.sleep(KEY_HOLD_MS)
            sendKeyboard(0, intArrayOf())
            SystemClock.sleep(KEY_GAP_MS)
        }
    }

    /** 任务视图 (Win+Tab) */
    override fun taskView() = chord(KeyMap.MOD_LGUI, KeyMap.KEY_TAB)

    /** 显示桌面 (Win+D) */
    override fun showDesktop() = chord(KeyMap.MOD_LGUI, KeyMap.KEY_D)

    /** 切换应用 (Alt+Tab / Alt+Shift+Tab) */
    override fun switchApp(reverse: Boolean) {
        val mods = if (reverse) KeyMap.MOD_LALT or KeyMap.MOD_LSHIFT else KeyMap.MOD_LALT
        chord(mods, KeyMap.KEY_TAB)
    }

    /** 切换虚拟桌面 (Win+Ctrl+← / →) */
    override fun switchDesktop(left: Boolean) {
        val mods = KeyMap.MOD_LGUI or KeyMap.MOD_LCTRL
        chord(mods, if (left) KeyMap.KEY_LEFT else KeyMap.KEY_RIGHT)
    }

    /** 浏览器后退/前进 (Alt+← / Alt+→) */
    override fun browserNav(back: Boolean) {
        chord(KeyMap.MOD_LALT, if (back) KeyMap.KEY_LEFT else KeyMap.KEY_RIGHT)
    }

    /** 操作中心/通知中心 (Win+A) — Windows 精确触摸板 3/4 指轻点默认动作 */
    override fun actionCenter() = chord(KeyMap.MOD_LGUI, KeyMap.KEY_A)

    // ---------- Consumer Control (媒体/音量, Report ID 3) ----------

    /** 按一次 Consumer 键 (按下-松开) */
    override fun consumer(usage: Int) {
        if (!isConnected) return
        sendHandler.post {
            val dev = host ?: return@post
            val data = byteArrayOf((usage and 0xFF).toByte(), (usage shr 8).toByte())
            hidDevice?.sendReport(dev, HidDescriptor.CONSUMER_REPORT_ID, data)
            SystemClock.sleep(KEY_HOLD_MS)
            hidDevice?.sendReport(dev, HidDescriptor.CONSUMER_REPORT_ID, byteArrayOf(0, 0))
            SystemClock.sleep(KEY_GAP_MS)
        }
    }

    override fun volumeUp() = consumer(0x00E9)
    override fun volumeDown() = consumer(0x00EA)
    override fun mute() = consumer(0x00E2)
    override fun playPause() = consumer(0x00CD)
    override fun mediaNext() = consumer(0x00B5)
    override fun mediaPrev() = consumer(0x00B6)

    // ---------- 电视遥控 (Consumer Control, 连智能电视用) ----------

    /** 换台 + (Channel Increment) */
    override fun channelUp() = consumer(0x009C)

    /** 换台 - (Channel Decrement) */
    override fun channelDown() = consumer(0x009D)

    /** 电源 (Power) — 大部分电视响应此键开/待机 */
    override fun tvPower() = consumer(0x0030)

    /**
     * Ctrl + 滚轮 (捏合缩放的标准 Windows 映射)。
     * steps 正值 = 放大 (Ctrl+滚轮向上)。分数累积跨帧保留。
     */
    private var zoomAcc = 0f

    override fun ctrlScroll(steps: Float) {
        if (!isConnected) return
        sendHandler.post {
            zoomAcc += steps
            var remaining = Math.round(zoomAcc)
            zoomAcc -= remaining
            if (remaining == 0) return@post
            sendKeyboard(KeyMap.MOD_LCTRL, intArrayOf())
            while (remaining != 0) {
                val chunk = remaining.coerceIn(-127, 127)
                sendMouse(buttons, 0, 0, chunk)
                remaining -= chunk
                if (remaining != 0) SystemClock.sleep(INERTIA_FRAME_MS)
            }
            sendKeyboard(0, intArrayOf())
        }
    }

    /** 惯性滚动 token: 新的手势会取消正在进行的惯性 */
    @Volatile
    private var inertiaToken = 0

    override fun cancelInertia() {
        inertiaToken++
    }

    /**
     * 惯性滚动: 松手后按速度衰减继续滚 (Apple 触摸板手感的关键)。
     * vx/vy 为 HID 单位/帧; 约 16 帧衰减。
     */
    override fun inertiaScroll(vx: Float, vy: Float) {
        if (!isConnected) return
        val speed = kotlin.math.hypot(vx, vy)
        if (speed < 0.35f) return
        val token = ++inertiaToken
        sendHandler.post {
            var y = vy * 0.6f
            repeat(16) {
                if (token != inertiaToken) return@repeat
                val iy = Math.round(y).coerceIn(-127, 127)
                if (iy != 0) sendMouse(buttons, 0, 0, iy)
                y *= INERTIA_DECAY
                SystemClock.sleep(INERTIA_FRAME_MS)
            }
        }
    }
}
