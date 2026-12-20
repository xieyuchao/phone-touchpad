package com.workbuddy.phonetouchpad

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 网络通道: 手写 RFC6455 WebSocket 客户端 → server.py (`/ws`)。
 *
 * 适用场景 (任意电脑, 只需跑一个 python server.py):
 *  - 有线 USB 网络共享 (通常 192.42.142.x 网段, 最稳定)
 *  - 同一 WiFi 局域网
 *
 * 协议消息 (JSON):
 *  auth  {"type":"auth","pin":"1234"}
 *  move  {"type":"move","dx":1.5,"dy":-2.0}      相对位移
 *  button {"type":"button","action":"click|down|up","button":"left|right|middle"}
 *  scroll {"type":"scroll","dx":0,"dy":1.0}       格, dy 正=向上 (惯性以小数逐帧发送, 服务端累积)
 *  zoom  {"type":"zoom","steps":1}                捏合缩放: 服务端智能选择 应用内 Ctrl+滚轮 或 系统放大镜 Win+±
 *  key   {"type":"key","key":"Enter","mods":["Control"]}
 *  mods  {"type":"mods","down":true,"mods":["Control"]}
 *  text  {"type":"text","text":"你好"}            服务端 Unicode 注入, 中文完美
 *
 * 零第三方依赖: 客户端→服务端帧带掩码, 自动应答 ping, 断线自动重连。
 */
class NetLink private constructor(context: Context) : PcLink {

    companion object {
        private const val TAG = "NetLink"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val CONNECT_TIMEOUT_MS = 2500

        /** 连续失败几次后触发「换环境自动找电脑」(v1.5.18) */
        private const val SCAN_FAIL_THRESHOLD = 2

        /** 两次自动扫描的最小间隔, 避免电脑没开机时一直扫 (耗电) */
        private const val SCAN_COOLDOWN_MS = 30000L

        @Volatile
        private var instance: NetLink? = null

        fun get(context: Context): NetLink =
            instance ?: synchronized(this) {
                instance ?: NetLink(context.applicationContext).also { instance = it }
            }
    }

    override var listener: PcLink.Listener? = null

    /** 中文通道开关: 网络模式由服务端 Unicode 注入, 忽略 */
    override var unicodeHexMode: Boolean = false

    @Volatile
    private var connected = false

    override val isConnected: Boolean
        get() = connected

    /** 期望保持连接 (用于断线自动重连) */
    @Volatile
    private var wantConnected = false

    @Volatile
    private var host: String = ""

    @Volatile
    private var port: Int = 8765

    @Volatile
    private var pin: String = ""

    /** 目标地址信息改变的代号: 用户手动重新 connect / disconnect 后, 旧的自动扫描结果作废 */
    @Volatile
    private var connectGen = 0

    /** 连续连接失败次数 (连上后清零) */
    @Volatile
    private var failStreak = 0

    /** 上一次自动扫描的时间 (elapsedRealtime) */
    @Volatile
    private var lastScanAt = 0L

    private val scanBusy = AtomicBoolean(false)
    private val scanExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "netlink-scan").apply { isDaemon = true }
    }

    /** 一条连接的全部句柄; 旧连接的事件不会影响新连接 */
    private class Conn(
        val id: Int,
        val socket: Socket,
        val out: OutputStream,
        val ins: InputStream,
    )

    @Volatile
    private var conn: Conn? = null
    private var connSeq = 0 // 只在 netlink-io 线程访问

    private val sendLock = Any()
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "netlink-io") }
    private val mainHandler = Handler(Looper.getMainLooper())

    // 按键/鼠标按钮状态
    @Volatile
    private var buttons = 0

    private val buttonName = arrayOf("left", "right", "middle")

    // ---------- 连接管理 ----------

    /** 发起连接 (后台线程)。pin 为空表示服务端未启用配对码。 */
    fun connect(host: String, port: Int, pin: String) {
        this.host = host.trim()
        this.port = port
        this.pin = pin.trim()
        wantConnected = true
        connectGen++
        failStreak = 0
        lastScanAt = 0L
        reconnectDelay = 1000L
        reconnectSeq++
        reconnectPending.set(false)
        executor.execute { connectBlocking() }
    }

    fun disconnect() {
        wantConnected = false
        connectGen++
        reconnectSeq++
        reconnectPending.set(false)
        executor.execute {
            closeConn(null)
            notifyState(null)
        }
    }

    /** 供 NetActivity 扫描结果直接连接 */
    fun connectToSaved(prefs: Prefs) {
        val h = prefs.netHost ?: return
        connect(h, prefs.netPort, prefs.netPin ?: "")
    }

    /**
     * 建立新连接。新连接握手/鉴权成功后才会替换旧连接;
     * 失败只关自己这条 socket, 不会误杀已经连上的连接 (v1.4.4 修复反复弹跳)。
     */
    private fun connectBlocking() {
        if (!wantConnected) return
        val h = host
        val p = port
        val k = pin
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(h, p), CONNECT_TIMEOUT_MS)
            s.soTimeout = 0
            val os = BufferedOutputStream(s.getOutputStream())
            val ins = BufferedInputStream(s.getInputStream())

            // ---- WebSocket 握手 ----
            val keyBytes = ByteArray(16).also { Random.nextBytes(it) }
            val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
            val req = buildString {
                append("GET /ws HTTP/1.1\r\n")
                append("Host: $h:$p\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $wsKey\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            os.write(req.toByteArray(Charsets.US_ASCII))
            os.flush()

            val header = readHttpHeader(ins)
            if (!header.contains("101")) {
                throw IllegalStateException("服务端不支持 WebSocket (响应: ${header.take(80).replace("\r\n", " ")})")
            }
            val expect = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest((wsKey + WS_GUID).toByteArray()),
                Base64.NO_WRAP
            )
            if (!header.contains(expect)) {
                throw IllegalStateException("WebSocket 握手校验失败")
            }

            // ---- 新连接就绪: 替换旧连接 ----
            val c = Conn(++connSeq, s, os, ins)
            closeConn(null)
            conn = c
            Log.i(TAG, "ws open #${c.id} -> $h:$p")

            // ---- 鉴权 ----
            sendFrame(c, 0x1, JSONObject().put("type", "auth").put("pin", k).toString().toByteArray(Charsets.UTF_8))

            Thread({ readLoop(c) }, "netlink-read-${c.id}").also {
                it.isDaemon = true
                it.start()
            }
        } catch (e: Exception) {
            try {
                s.close()
            } catch (_: Exception) {
            }
            Log.w(TAG, "connect failed: ${e.javaClass.simpleName}: ${e.message}")
            if (!wantConnected) return
            failStreak++
            // v1.5.18: 换了 WiFi/网络环境后旧 IP 连不上 → 连续失败 2 次自动扫描当前网段找电脑
            val now = SystemClock.elapsedRealtime()
            if (failStreak >= SCAN_FAIL_THRESHOLD && now - lastScanAt >= SCAN_COOLDOWN_MS &&
                scanBusy.compareAndSet(false, true)
            ) {
                lastScanAt = now
                val gen = connectGen
                listener?.onMessage("连接不上 $h:$p，正在当前网络查找电脑…")
                scanExecutor.execute { rediscover(p, k, gen) }
            } else {
                listener?.onMessage("连接失败: ${e.message ?: "无法到达 $h:$p"}")
            }
            scheduleReconnect()
        }
    }

    // ---------- 换网络环境自动重新发现电脑 (v1.5.18) ----------

    /**
     * 在后台扫描手机当前所在网段; 找到运行 server.py 的电脑就更新保存的 IP 并立刻重连。
     * gen 与 connectGen 不一致 (期间用户手动改过地址/断开) 则丢弃扫描结果。
     */
    private fun rediscover(p: Int, k: String, gen: Int) {
        try {
            if (!wantConnected || isConnected || gen != connectGen) return
            Log.i(TAG, "rediscover: scanning current subnets for server (old $host:$p)")
            val found = LanScan.find(p)
            if (!wantConnected || isConnected || gen != connectGen) return
            if (found == null) {
                Log.w(TAG, "rediscover: no server found on ${LanScan.subnets()}")
                listener?.onMessage("没在当前网络找到电脑端 · 请确认电脑已启动服务、和手机连同一 WiFi")
                return
            }
            Log.i(TAG, "rediscover: found $found:$p (old $host)")
            if (found != host) {
                host = found
                Prefs(appContext).netHost = found
                listener?.onMessage("电脑地址已变，自动切换到 $found:$p")
                reconnectNow()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "rediscover error: ${t.message}")
        } finally {
            scanBusy.set(false)
        }
    }

    private fun readLoop(c: Conn) {
        val ins = c.ins
        try {
            while (conn === c) {
                val b1 = ins.read()
                if (b1 < 0) break
                val b2 = ins.read()
                if (b2 < 0) break
                val opcode = b1 and 0x0F
                val masked = (b2 and 0x80) != 0
                var len = (b2 and 0x7F).toLong()
                if (len == 126L) {
                    len = ((ins.read() shl 8) or ins.read()).toLong()
                } else if (len == 127L) {
                    len = 0
                    repeat(8) { len = (len shl 8) or ins.read().toLong() }
                }
                if (len > 1 shl 20) break
                val maskKey = if (masked) ByteArray(4).also { ins.read(it) } else null
                val payload = ByteArray(len.toInt()).also { ins.read(it) }
                maskKey?.let {
                    for (i in payload.indices) payload[i] = (payload[i].toInt() xor it[i % 4].toInt()).toByte()
                }

                when (opcode) {
                    0x1 -> handleText(c, String(payload, Charsets.UTF_8))
                    0x9 -> sendFrame(c, 0xA, payload)   // ping → pong
                    0x8 -> break
                    else -> { /* binary/pong/cont: 忽略 */ }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "readLoop end: ${e.javaClass.simpleName}: ${e.message}")
        }
        onConnDead(c, "server")
    }

    /** 连接失效统一出口: 只处理仍是"当前连接"的那条, 旧连接的退出直接忽略 */
    private fun onConnDead(c: Conn, from: String) {
        if (conn !== c) return
        val wasConnected = connected
        closeConn(c)
        Log.i(TAG, "conn #${c.id} closed ($from), wasConnected=$wasConnected want=$wantConnected")
        if (wasConnected) notifyState(null)
        if (wantConnected) {
            if (wasConnected) listener?.onMessage("连接断开, 正在重连…")
            scheduleReconnect()
        }
    }

    private fun handleText(c: Conn, text: String) {
        try {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "auth_ok" -> {
                    if (conn !== c) return
                    connected = true
                    failStreak = 0
                    reconnectDelay = 1000L
                    Prefs(appContext).connectionMode = "net"
                    Log.i(TAG, "auth_ok #${c.id}")
                    notifyState(host)
                    listener?.onMessage("已连接 $host:$port")
                }
                "auth_fail" -> {
                    wantConnected = false
                    connected = false
                    notifyState(null)
                    listener?.onMessage("配对码错误 · 请到电脑上查看当前配对码")
                    closeConn(c)
                }
                "error" -> listener?.onMessage("服务端: ${msg.optString("message")}")
                "pong" -> { /* 心跳 */ }
            }
        } catch (e: Exception) {
            Log.w(TAG, "bad msg: $text")
        }
    }

    private fun notifyState(name: String?) {
        mainHandler.post {
            if (name != null) {
                listener?.onConnectionChanged(2, name)   // STATE_CONNECTED
            } else {
                listener?.onConnectionChanged(0, null)   // STATE_DISCONNECTED
            }
        }
    }

    private var reconnectDelay = 1000L

    /** 重连计时链代号: 新的一次调度会让旧的延时 Runnable 失效 (v1.5.4 起单链; v1.5.18 加代号防自动切换时叠加) */
    @Volatile
    private var reconnectSeq = 0

    /** 只允许一条重连计时链 (v1.4.4: 之前多个重连任务叠加互相 closeSocket 导致反复弹跳) */
    private val reconnectPending = AtomicBoolean(false)

    private fun scheduleReconnect() {
        if (!wantConnected) return
        if (!reconnectPending.compareAndSet(false, true)) return
        val delay = reconnectDelay
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(8000L)
        val seq = ++reconnectSeq
        mainHandler.postDelayed({
            reconnectPending.set(false)
            if (seq == reconnectSeq && wantConnected && !isConnected && conn == null) {
                Log.i(TAG, "reconnect after ${delay}ms")
                executor.execute { connectBlocking() }
            }
        }, delay)
    }

    /** 立刻重连 (自动发现新地址后调用, 不等退避); 作废尚未触发的旧延时重连 */
    private fun reconnectNow() {
        if (!wantConnected || isConnected) return
        reconnectSeq++
        reconnectPending.set(false)
        reconnectDelay = 1000L
        executor.execute { connectBlocking() }
    }

    /** 关闭连接: c==null 关当前连接; 否则只在 c 仍是当前连接时关 (不误杀新连接) */
    @Synchronized
    private fun closeConn(c: Conn?) {
        val cur = conn ?: return
        if (c != null && cur !== c) return
        conn = null
        connected = false
        try {
            cur.socket.close()
        } catch (_: Exception) {
        }
    }

    // ---------- 帧收发 ----------

    /** 客户端帧必须掩码。写失败不在这里直接重连, 交给 onConnDead 统一处理 */
    private fun sendFrame(c: Conn, opcode: Int, payload: ByteArray) {
        if (conn !== c) return
        var failed: Throwable? = null
        synchronized(sendLock) {
            if (conn !== c) return
            try {
                val os = c.out
                val len = payload.size
                val header = if (len < 126) {
                    byteArrayOf((0x80 or opcode).toByte(), (0x80 or len).toByte())
                } else {
                    byteArrayOf(
                        (0x80 or opcode).toByte(), (0x80 or 126).toByte(),
                        (len shr 8).toByte(), len.toByte()
                    )
                }
                val mask = ByteArray(4).also { Random.nextBytes(it) }
                os.write(header)
                os.write(mask)
                val masked = ByteArray(len)
                for (i in 0 until len) masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                os.write(masked)
                os.flush()
            } catch (e: Throwable) {
                failed = e
            }
        }
        val err = failed ?: return
        Log.w(TAG, "sendFrame failed: ${err.javaClass.simpleName}: ${err.message}")
        onConnDead(c, "send")
    }

    /**
     * 出站队列 (单线程保证帧顺序)。
     * v1.5.3 修复: 点击/发送文字等回调在 UI 主线程执行, 直接在 send() 里写 socket 会抛
     * NetworkOnMainThreadException → 连接被当成"发送失败"关掉 → 文字发不出去还反复重连。
     * 所以一律丢到 txExecutor 写; 非主线程(惯性滚动等)可以直写。
     */
    private val txExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "netlink-tx") }

    private fun send(obj: JSONObject) {
        if (!isConnected) return
        val c = conn ?: return
        val payload = obj.toString().toByteArray(Charsets.UTF_8)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                txExecutor.execute { sendFrame(c, 0x1, payload) }
            } catch (e: Exception) {
                Log.w(TAG, "tx enqueue failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        } else {
            sendFrame(c, 0x1, payload)
        }
    }

    // ---------- PcLink: 指针 ----------

    override fun move(dx: Float, dy: Float) {
        if (!isConnected) return
        if (!dx.isFinite() || !dy.isFinite()) return
        send(JSONObject().put("type", "move").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
    }

    override fun scroll(dy: Float, dx: Float) {
        if (!isConnected) return
        if (!dx.isFinite() || !dy.isFinite()) return
        send(JSONObject().put("type", "scroll").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
    }

    override fun setButton(button: Int, down: Boolean) {
        if (!isConnected) return
        val bit = 1 shl button
        buttons = if (down) buttons or bit else buttons and bit.inv()
        send(
            JSONObject().put("type", "button")
                .put("action", if (down) "down" else "up")
                .put("button", buttonName.getOrElse(button) { "left" })
        )
    }

    override fun click(button: Int) {
        if (!isConnected) return
        send(
            JSONObject().put("type", "button")
                .put("action", "click")
                .put("button", buttonName.getOrElse(button) { "left" })
        )
    }

    override fun doubleClick(button: Int) {
        if (!isConnected) return
        val b = buttonName.getOrElse(button) { "left" }
        send(JSONObject().put("type", "button").put("action", "click").put("button", b))
        mainHandler.postDelayed({
            send(JSONObject().put("type", "button").put("action", "click").put("button", b))
        }, 55)
    }

    private var zoomAcc = 0f
    private var zoomSendAcc = 0f

    /** 捏合缩放: 整格发给服务端, 由服务端决定 应用内 Ctrl+滚轮 还是 系统放大镜 (Win + 加号/减号) */
    override fun zoomSteps(steps: Float) {
        if (!isConnected) return
        zoomSendAcc += steps
        val n = Math.round(zoomSendAcc)
        if (n == 0) return
        zoomSendAcc -= n
        send(JSONObject().put("type", "zoom").put("steps", n))
    }

    override fun ctrlScroll(steps: Float) {
        if (!isConnected) return
        zoomAcc += steps
        val n = Math.round(zoomAcc)
        if (n == 0) return
        zoomAcc -= n
        send(JSONObject().put("type", "mods").put("down", true).put("mods", listOf("Control")))
        send(JSONObject().put("type", "scroll").put("dx", 0).put("dy", n))
        send(JSONObject().put("type", "mods").put("down", false).put("mods", listOf("Control")))
    }

    private val inertiaToken = AtomicBoolean(false)
    private val inertiaExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "netlink-inertia") }

    override fun cancelInertia() {
        inertiaToken.set(true)
    }

    override fun inertiaScroll(vx: Float, vy: Float) {
        if (!isConnected) return
        val speed = kotlin.math.hypot(vx, vy)
        if (speed < 0.35f) return
        inertiaToken.set(false)
        inertiaExecutor.execute {
            var y = vy * 0.6f
            repeat(16) {
                if (inertiaToken.get()) return@repeat
                val iy = Math.round(y).coerceIn(-127, 127)
                if (iy != 0 && isConnected) {
                    send(JSONObject().put("type", "scroll").put("dx", 0).put("dy", iy))
                }
                y *= 0.88f
                Thread.sleep(16)
            }
        }
    }

    // ---------- PcLink: 键盘 ----------

    override fun tapKey(usage: Int, mods: Int) {
        if (!isConnected) return
        val key = KeyMap.nameOfUsage(usage) ?: return
        val modNames = KeyMap.modNames(mods)
        val obj = JSONObject().put("type", "key").put("key", key)
        if (modNames.isNotEmpty()) obj.put("mods", JSONArray_wrap(modNames))
        send(obj)
    }

    override fun tapNamedKey(name: String, mods: Int) {
        if (!isConnected) return
        val obj = JSONObject().put("type", "key").put("key", name)
        val modNames = KeyMap.modNames(mods)
        if (modNames.isNotEmpty()) obj.put("mods", JSONArray_wrap(modNames))
        send(obj)
    }

    override fun tapCombo(modName: String, keyName: String) {
        if (!isConnected) return
        send(
            JSONObject().put("type", "key").put("key", keyName)
                .put("mods", JSONArray_wrap(listOf(modName)))
        )
    }

    override fun typeText(text: String) {
        if (!isConnected || text.isEmpty()) return
        // 服务端逐字符 Unicode 注入, 中文/emoji 都完美
        send(JSONObject().put("type", "text").put("text", text))
    }

    override fun chord(mods: Int, key: Int) {
        tapKey(key, mods)
    }

    // ---------- PcLink: 快捷动作 ----------

    override fun taskView() = tapNamedKey("Tab", KeyMap.MOD_LGUI)

    override fun showDesktop() = tapNamedKey("d", KeyMap.MOD_LGUI)

    override fun switchApp(reverse: Boolean) {
        val mods = if (reverse) KeyMap.MOD_LALT or KeyMap.MOD_LSHIFT else KeyMap.MOD_LALT
        tapNamedKey("Tab", mods)
    }

    override fun switchDesktop(left: Boolean) {
        tapNamedKey(if (left) "ArrowLeft" else "ArrowRight", KeyMap.MOD_LGUI or KeyMap.MOD_LCTRL)
    }

    override fun browserNav(back: Boolean) {
        tapNamedKey(if (back) "ArrowLeft" else "ArrowRight", KeyMap.MOD_LALT)
    }

    override fun actionCenter() = tapNamedKey("a", KeyMap.MOD_LGUI)

    // ---------- PcLink: 媒体/音量 (映射到服务端 VK 名) ----------

    override fun consumer(usage: Int) {
        if (!isConnected) return
        val key = when (usage) {
            0x00E9 -> "VolumeUp"
            0x00EA -> "VolumeDown"
            0x00E2 -> "VolumeMute"
            0x00CD -> "MediaPlayPause"
            0x00B5 -> "MediaNext"
            0x00B6 -> "MediaPrev"
            0x009C -> "PageUp"      // 换台在网络模式退化为翻页
            0x009D -> "PageDown"
            else -> return
        }
        send(JSONObject().put("type", "key").put("key", key))
    }

    override fun volumeUp() = consumer(0x00E9)
    override fun volumeDown() = consumer(0x00EA)
    override fun mute() = consumer(0x00E2)
    override fun playPause() = consumer(0x00CD)
    override fun mediaNext() = consumer(0x00B5)
    override fun mediaPrev() = consumer(0x00B6)

    override fun channelUp() = consumer(0x009C)
    override fun channelDown() = consumer(0x009D)

    override fun tvPower() {
        // 电源仅蓝牙 Consumer 通道对电视有效; 网络模式无对应键
        listener?.onMessage("电源键仅蓝牙遥控模式支持")
    }

    override fun start() {
        val prefs = Prefs(appContext)
        if (wantConnected) return
        val h = prefs.netHost ?: return
        connect(h, prefs.netPort, prefs.netPin ?: "")
    }

    private val appContext = context.applicationContext

    private fun JSONArray_wrap(list: List<String>): org.json.JSONArray {
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it) }
        return arr
    }

    private fun readHttpHeader(ins: InputStream): String {
        val sb = StringBuilder()
        var prev = 0
        while (true) {
            val b = ins.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (b == '\n'.code && prev == '\r'.code) {
                if (sb.endsWith("\r\n\r\n")) break
            }
            prev = b
            if (sb.length > 8192) break
        }
        return sb.toString()
    }
}
