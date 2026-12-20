package com.workbuddy.phonetouchpad

import android.bluetooth.BluetoothDevice
import android.content.Context

/**
 * 电脑/电视输出通道统一接口。
 *
 * 两个实现:
 *  - [HidManager]: 蓝牙 HID (可连任意电脑 / 智能电视, 免驱动)
 *  - [NetLink]:   WebSocket → server.py (USB 网络共享有线 / WiFi 局域网, 连任意电脑)
 *
 * 页面(触摸板/语音/体感/电视遥控)只依赖本接口; [PcLinks.active] 返回动态代理,
 * 自动跟随"哪条通道实际连上了", 不需要用户理解蓝牙/网络模式。
 */
interface PcLink {

    /** 是否已与目标(电脑/电视)建立连接 */
    val isConnected: Boolean

    /** 中文输入通道: 仅蓝牙 HID 有意义 (网络模式由服务端 Unicode 注入, 忽略此值) */
    var unicodeHexMode: Boolean

    var listener: Listener?

    interface Listener {
        fun onRegisteredChanged(registered: Boolean) {}
        fun onConnectionChanged(state: Int, deviceName: String?)

        /** 状态/提示消息 (连接中、失败原因等) */
        fun onMessage(msg: String)
    }

    /** 初始化/恢复连接 (幂等) */
    fun start() {}

    // ---------- 指针 ----------
    fun move(dx: Float, dy: Float)

    /** 滚轮。dy 正值向上滚, dx 横向滚动 */
    fun scroll(dy: Float, dx: Float = 0f)

    fun setButton(button: Int, down: Boolean)

    fun click(button: Int = 0)

    fun doubleClick(button: Int = 0)

    /** Ctrl+滚轮 (捏合缩放) */
    fun ctrlScroll(steps: Float)

    /**
     * 捏合缩放 (正=放大, 负=缩小, 单位≈滚轮格).
     * 网络通道交给服务端智能判断: 前台程序支持 Ctrl+滚轮 → 应用内缩放; 否则 → Windows 系统放大镜 (Win + 加号/减号)。
     * 纯蓝牙默认退回 Ctrl+滚轮。
     */
    fun zoomSteps(steps: Float) = ctrlScroll(steps)

    fun cancelInertia()

    fun inertiaScroll(vx: Float, vy: Float)

    // ---------- 键盘 ----------
    fun tapKey(usage: Int, mods: Int = 0)

    fun tapNamedKey(name: String, mods: Int = 0)

    fun tapCombo(modName: String, keyName: String)

    fun typeText(text: String)

    fun chord(mods: Int, key: Int)

    // ---------- 快捷动作 ----------
    fun taskView()

    fun showDesktop()

    fun switchApp(reverse: Boolean = false)

    fun switchDesktop(left: Boolean)

    fun browserNav(back: Boolean)

    fun actionCenter()

    // ---------- 媒体/音量 ----------
    fun consumer(usage: Int)

    fun volumeUp()

    fun volumeDown()

    fun mute()

    fun playPause()

    fun mediaNext()

    fun mediaPrev()

    // ---------- 电视遥控 (蓝牙 Consumer Control) ----------
    fun channelUp()

    fun channelDown()

    fun tvPower()
}

/**
 * 蓝牙 HID 通道接口 (仅正常版提供实现; 旧机网络版用 [NoHid] 占位, 不加载任何蓝牙 HID 类)。
 * 方法集 = PcLink + 蓝牙设备面板用到的连接管理。
 */
interface HidLink : PcLink {
    fun reconnectLast() {}
    fun connectTo(device: BluetoothDevice): Boolean = false
}

/**
 * 占位实现: 旧机网络版 / Android 9 以下没有蓝牙 HID 接口 (BluetoothHidDevice 需 API 28),
 * 所有蓝牙操作安全空转, 只走网络通道。
 */
object NoHid : HidLink {
    override val isConnected: Boolean = false
    override var unicodeHexMode: Boolean = false
    override var listener: PcLink.Listener? = null
    override fun move(dx: Float, dy: Float) {}
    override fun scroll(dy: Float, dx: Float) {}
    override fun setButton(button: Int, down: Boolean) {}
    override fun click(button: Int) {}
    override fun doubleClick(button: Int) {}
    override fun ctrlScroll(steps: Float) {}
    override fun cancelInertia() {}
    override fun inertiaScroll(vx: Float, vy: Float) {}
    override fun tapKey(usage: Int, mods: Int) {}
    override fun tapNamedKey(name: String, mods: Int) {}
    override fun tapCombo(modName: String, keyName: String) {}
    override fun typeText(text: String) {}
    override fun chord(mods: Int, key: Int) {}
    override fun taskView() {}
    override fun showDesktop() {}
    override fun switchApp(reverse: Boolean) {}
    override fun switchDesktop(left: Boolean) {}
    override fun browserNav(back: Boolean) {}
    override fun actionCenter() {}
    override fun consumer(usage: Int) {}
    override fun volumeUp() {}
    override fun volumeDown() {}
    override fun mute() {}
    override fun playPause() {}
    override fun mediaNext() {}
    override fun mediaPrev() {}
    override fun channelUp() {}
    override fun channelDown() {}
    override fun tvPower() {}
}

/**
 * 通道管理器: 蓝牙与网络两个单例并存。
 */
object PcLinks {

    private var hid: HidLink? = null
    private var net: NetLink? = null
    private var auto: AutoLink? = null

    fun hid(context: Context): HidLink =
        hid ?: synchronized(this) {
            hid ?: (if (Platform.LEGACY || android.os.Build.VERSION.SDK_INT < 28) {
                NoHid
            } else {
                HidManager.get(context)
            }).also { hid = it }
        }

    fun net(context: Context): NetLink =
        net ?: synchronized(this) {
            net ?: NetLink.get(context).also { net = it }
        }

    /** 动态通道代理: 全 App 共用, 自动跟随"哪条通道已连上" */
    fun active(context: Context): PcLink =
        auto ?: synchronized(this) {
            auto ?: AutoLink(context.applicationContext).also { auto = it }
        }

    /** 当前实际生效的通道名 (供状态栏展示) */
    fun modeLabel(context: Context): String {
        if (Platform.LEGACY) return "网络"
        return when {
            hid(context).isConnected -> "蓝牙"
            net(context).isConnected -> "网络"
            Prefs(context).connectionMode == "net" -> "网络"
            else -> "蓝牙"
        }
    }
}

/**
 * 动态通道代理: 每次调用都路由到"当前已连接的通道"。
 *  - 蓝牙已连 → 走蓝牙 (电脑/电视)
 *  - 否则网络已连 → 走网络 (server.py)
 *  - 都没连 → 按上次成功的模式 (默认蓝牙)
 * 页面持有它即可, 蓝牙/网络谁连上走谁, 无需切换。
 */
class AutoLink(context: Context) : PcLink {

    private val appContext = context.applicationContext
    private val hid: HidLink get() = PcLinks.hid(appContext)
    private val net: NetLink get() = PcLinks.net(appContext)

    private val target: PcLink
        get() = if (Platform.LEGACY) net else when {
            hid.isConnected -> hid
            net.isConnected -> net
            Prefs(appContext).connectionMode == "net" -> net
            else -> hid
        }

    override val isConnected: Boolean
        get() = hid.isConnected || net.isConnected

    override var unicodeHexMode: Boolean
        get() = hid.unicodeHexMode
        set(v) {
            hid.unicodeHexMode = v
        }

    private var userListener: PcLink.Listener? = null
    private val forward = object : PcLink.Listener {
        override fun onRegisteredChanged(registered: Boolean) {
            userListener?.onRegisteredChanged(registered)
        }

        override fun onConnectionChanged(state: Int, deviceName: String?) {
            userListener?.onConnectionChanged(state, deviceName)
        }

        override fun onMessage(msg: String) {
            userListener?.onMessage(msg)
        }
    }

    override var listener: PcLink.Listener?
        get() = userListener
        set(v) {
            userListener = v
            val l = if (v == null) null else forward
            hid.listener = l
            net.listener = l
        }

    /** 同时启动两条通道: 蓝牙自动重连上次电脑; 网络有保存的 IP 就自动连 */
    override fun start() {
        hid.start()
        if (Prefs(appContext).netHost != null) net.start()
    }

    override fun move(dx: Float, dy: Float) = target.move(dx, dy)

    override fun scroll(dy: Float, dx: Float) {
        // 高分辨率平滑滚动: 网络通道已连时优先走服务端 —— 服务端按前台程序发小数滚轮 (Chromium/Electron/
        // Firefox 每帧连续滚动); 蓝牙 HID 的滚轮报告只认整格 (1 格 = 1 报告), 走 HID 会一格一格地跳。
        // (与 typeText / zoomSteps 同样"网络在线就优先用网络")
        val n = net
        if (n.isConnected) n.scroll(dy, dx) else hid.scroll(dy, dx)
    }

    override fun setButton(button: Int, down: Boolean) = target.setButton(button, down)
    override fun click(button: Int) = target.click(button)
    override fun doubleClick(button: Int) = target.doubleClick(button)
    override fun ctrlScroll(steps: Float) = target.ctrlScroll(steps)
    override fun cancelInertia() = target.cancelInertia()
    override fun inertiaScroll(vx: Float, vy: Float) = target.inertiaScroll(vx, vy)
    override fun tapKey(usage: Int, mods: Int) = target.tapKey(usage, mods)
    override fun tapNamedKey(name: String, mods: Int) = target.tapNamedKey(name, mods)
    override fun tapCombo(modName: String, keyName: String) = target.tapCombo(modName, keyName)
    override fun zoomSteps(steps: Float) {
        // 网络已连 → 服务端智能缩放(应用内 Ctrl+滚轮 / 不支持时系统放大镜); 只有蓝牙 → Ctrl+滚轮
        val n = net
        if (n.isConnected) n.zoomSteps(steps) else hid.ctrlScroll(steps)
    }
    override fun typeText(text: String) {
        // 文本输入: 网络通道已连时优先走服务端 (Windows SendInput Unicode 注入, 中文/标点最稳);
        // 只有蓝牙时走 HID 的 Alt 码通道
        val n = net
        if (n.isConnected) {
            n.typeText(text)
            return
        }
        // 纯蓝牙: HID 键盘没有可靠的中文输入方案 (Alt 码会变乱码/快捷键),
        // 只发 ASCII; 中文由页面层拦住并引导走网络通道 (server.py)
        val ascii = buildString {
            for (c in text) if (c.code in 0x20..0x7E || c == '\n' || c == '\t') append(c)
        }
        if (ascii.isNotEmpty()) hid.typeText(ascii)
    }
    override fun chord(mods: Int, key: Int) = target.chord(mods, key)
    override fun taskView() = target.taskView()
    override fun showDesktop() = target.showDesktop()
    override fun switchApp(reverse: Boolean) = target.switchApp(reverse)
    override fun switchDesktop(left: Boolean) = target.switchDesktop(left)
    override fun browserNav(back: Boolean) = target.browserNav(back)
    override fun actionCenter() = target.actionCenter()
    override fun consumer(usage: Int) = target.consumer(usage)
    override fun volumeUp() = target.volumeUp()
    override fun volumeDown() = target.volumeDown()
    override fun mute() = target.mute()
    override fun playPause() = target.playPause()
    override fun mediaNext() = target.mediaNext()
    override fun mediaPrev() = target.mediaPrev()
    override fun channelUp() = target.channelUp()
    override fun channelDown() = target.channelDown()
    override fun tvPower() = target.tvPower()
}
