package com.workbuddy.phonetouchpad

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.workbuddy.phonetouchpad.databinding.ActivityVoiceBinding

/**
 * 语音输入页 — 调手机输入法键盘自带的语音识别 (搜狗/讯飞/豆包/系统输入法 🎤)。
 *
 * 流程:
 *  1. 打开页面自动弹键盘 → 点键盘上的 🎤 说话, 识别文字上屏;
 *  2. 文字停顿约 1 秒自动发到电脑 (可关「说完自动发送」改手动点「发送到电脑」);
 *  3. 发完后输入框保留这段文字: 继续改字 → 停顿后自动同步到电脑
 *     (按公共前缀退格删旧尾巴 + 补打新内容, 电脑上刚打的那段跟着变);
 *  4. 按手机键盘的「发送/完成/回车」= 先把改动同步到电脑, 再给电脑按一下回车
 *     (聊天框里就直接发出去了), 然后手机端清空、开始下一段;
 *  5. 「新一段」= 清空手机输入框但不动电脑, 下一段接着往后输入。
 */
class VoiceActivity : AppCompatActivity() {

    companion object {
        private const val AUTO_SEND_DELAY_MS = 1100L
    }

    private lateinit var binding: ActivityVoiceBinding
    private lateinit var link: PcLink
    private var lastIme = -1
    private var suppressAuto = false
    private val autoHandler = Handler(Looper.getMainLooper())
    private var autoRunnable: Runnable? = null
    /** 远程文字同步: 记录当前这一段已发到电脑的内容, 改字后做退格+补打 */
    private val sync = RemoteTextSync()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        link = PcLinks.active(this)
        link.start()
        AppUi.enterImmersive(this, binding.root)

        binding.btnBack.setOnClickListener { finish() }
        binding.txtNet.setOnClickListener { onNetClick() }
        binding.btnSend.setOnClickListener { syncVoiceToPc(auto = false) }
        binding.btnNewSeg.setOnClickListener { startNewSegment() }
        binding.btnIme.setOnClickListener { showImePicker() }
        binding.btnTest.setOnClickListener { testSend() }

        // 「说完自动发送」
        binding.swAuto.isChecked = Prefs(this).autoSend
        binding.swAuto.setOnCheckedChangeListener { _, c ->
            Prefs(this).autoSend = c
            if (c) scheduleAutoSend() else cancelAutoSend()
        }
        // 输入框变化: 语音上屏/改字 → 停顿后自动同步到电脑
        binding.voiceInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressAuto) return
                if (s.isNullOrEmpty()) {
                    // 手动删空 = 开始新的一段, 电脑上已打好的字保留不动
                    cancelAutoSend()
                    sync.reset()
                } else {
                    scheduleAutoSend()
                }
            }
        })
        // 键盘上的「发送 / 完成 / 回车」= 同步改动 + 给电脑按回车 + 手机清空另起一段
        binding.voiceInput.setOnEditorActionListener { _, actionId, event ->
            val enterKey = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO || enterKey
            ) {
                onEnterSend()
                true
            } else false
        }

        // 沉浸式下系统不会自动给软键盘让位: 根布局底部让出键盘高度, 输入框和按钮贴在键盘上方
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (ime != lastIme) {
                lastIme = ime
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, ime)
            }
            insets
        }

        // 进入页面直接拉起手机输入法, 点键盘上的 🎤 就能说话
        binding.voiceInput.requestFocus()
        binding.voiceInput.postDelayed({
            try {
                getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(binding.voiceInput, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }, 150)
    }

    override fun onResume() {
        super.onResume()
        link.listener = object : PcLink.Listener {
            override fun onRegisteredChanged(registered: Boolean) = refreshNet()
            override fun onConnectionChanged(state: Int, deviceName: String?) = refreshNet()
            override fun onMessage(msg: String) = refreshNet()
        }
        link.start() // 回到前台: 系统收回的 HID 注册在这里自动重做
        refreshNet()
    }

    override fun onDestroy() {
        cancelAutoSend()
        super.onDestroy()
    }

    /** 顶部网络状态条: 中文能不能发出去, 一眼看清 */
    private fun refreshNet() {
        if (isDestroyed) return
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val p = Prefs(this)
            val netOk = PcLinks.net(this).isConnected
            binding.txtNet.text = if (netOk) {
                "网络 ✓ 已连接 ${p.netHost ?: ""} · 中文可以发送"
            } else {
                "网络 ✗ 未连接 (中文发不出去) · 点这里重连${if (p.netHost == null) " / 去配置电脑" else ""}"
            }
            binding.txtNet.setTextColor(
                ContextCompat.getColor(this, if (netOk) R.color.ok else R.color.accent)
            )
        }
    }

    private fun onNetClick() {
        val net = PcLinks.net(this)
        if (net.isConnected) {
            AppUi.toast(this, "网络已连接 · 中文通道正常")
            return
        }
        val p = Prefs(this)
        val host = p.netHost
        if (host == null) {
            AppUi.toast(this, "还没配置电脑: 电脑运行 server.py 后扫描/填 IP")
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        AppUi.toast(this, "正在连接电脑 $host:${p.netPort} …")
        net.connect(host, p.netPort, p.netPin ?: "")
        waitNetThenSync(0)
    }

    private fun showImePicker() {
        try {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        } catch (_: Exception) {
            AppUi.toast(this, "请到 系统设置→更多设置→语言与输入法 切换")
        }
    }

    /** 输入法把识别文字上屏后, 停顿 1.1 秒没有新变化就自动同步到电脑; 还在组字时继续等 */
    private fun scheduleAutoSend() {
        cancelAutoSend()
        if (!Prefs(this).autoSend) return
        val txt = binding.voiceInput.text?.toString().orEmpty()
        if (txt.isEmpty()) return
        val r = Runnable {
            autoRunnable = null
            if (isDestroyed) return@Runnable
            val ed = binding.voiceInput.text
            if (ed != null && BaseInputConnection.getComposingSpanStart(ed) >= 0) {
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

    /**
     * 把输入框当前内容同步到电脑 (新段直接打; 改过字则 退格+补打).
     * @return true = 已同步或无需同步; false = 没连电脑/中文通道未通(已提示)
     */
    private fun syncVoiceToPc(auto: Boolean): Boolean {
        cancelAutoSend()
        val text = binding.voiceInput.text?.toString().orEmpty()
        if (text.isEmpty()) {
            sync.reset()
            if (!auto) AppUi.toast(this, "还没有文字: 点键盘上的 🎤 说话, 或直接打字")
            return true
        }
        if (!link.isConnected) {
            if (!auto) AppUi.toast(this, "还没连接电脑, 请先回首页连接")
            return false
        }
        // 中文不能走纯蓝牙: 会变乱码/快捷键, 必须走电脑端 server.py 网络通道
        if (text.any { it.code > 127 } && !PcLinks.net(this).isConnected) {
            showNeedNetDialog(text)
            return false
        }
        val d = sync.diff(text)
        if (d == null) {
            if (!auto) AppUi.toast(this, "内容和电脑上一致, 不用重复发送")
            return true
        }
        val wasEditing = sync.inSession
        val viaNet = PcLinks.net(this).isConnected
        // 先把已发内容多出来的尾巴退格删掉, 再补打新内容
        repeat(d.first) { link.tapNamedKey("Backspace") }
        if (d.second.isNotEmpty()) link.typeText(d.second)
        sync.commit(text)
        if (!wasEditing) {
            AppUi.toast(
                this,
                if (viaNet) "已发送(网络): ${text.take(24)}${if (text.length > 24) "…" else ""}"
                else "已发送(蓝牙·英文数字): ${text.take(24)}"
            )
        } else {
            val extra = if (d.second.isNotEmpty()) " + 补打 ${d.second.length} 字" else ""
            AppUi.toast(this, "已同步修改到电脑 (退格 ${d.first} 字$extra)")
        }
        return true
    }

    /** 手机键盘的回车/发送: 同步改动 → 给电脑按回车(把聊天消息发出去) → 手机端清空另起一段 */
    private fun onEnterSend() {
        val text = binding.voiceInput.text?.toString().orEmpty()
        if (text.isNotEmpty()) {
            if (!syncVoiceToPc(auto = false)) return
        }
        if (!link.isConnected) {
            AppUi.toast(this, "还没连接电脑, 请先回首页连接")
            return
        }
        link.tapNamedKey("Enter")
        clearInputAndReset()
        AppUi.toast(this, "已同步并回车发送 · 手机已另起一段")
    }

    /** 新一段: 清空手机输入框, 电脑上的字保留不动, 下一段接着在后面输入 */
    private fun startNewSegment() {
        cancelAutoSend()
        sync.reset()
        suppressAuto = true
        try {
            binding.voiceInput.text?.clear()
        } finally {
            suppressAuto = false
        }
        AppUi.toast(this, "已清空手机输入框(电脑上的字不动), 下一段会接在后面输入")
    }

    private fun clearInputAndReset() {
        cancelAutoSend()
        sync.reset()
        suppressAuto = true
        try {
            binding.voiceInput.text?.clear()
        } finally {
            suppressAuto = false
        }
    }

    private fun showNeedNetDialog(text: String) {
        val p = Prefs(this)
        val where = if (p.netHost != null) "（连不上 ${p.netHost}:${p.netPort}，电脑端 server.py 没开？）" else "（还没配置电脑地址）"
        val msg = "手机输入框里字是对的，但蓝牙 HID 键盘只能打英文/数字；中文必须走电脑端 server.py 的网络通道。\n\n" +
            "现在网络通道没连上$where\n\n" +
            "① 电脑上双击 phone-touchpad 文件夹里的 run.bat（或确认托盘程序 PhoneTouchpadServer 在运行）\n" +
            "② 回到这里点「重试连接并发送」，连上后中文就能正常打到电脑。\n\n" +
            "英文/数字可以直接走蓝牙发送。"
        AlertDialog.Builder(this)
            .setTitle("中文要走网络通道")
            .setMessage(msg)
            .setPositiveButton("重试连接并发送") { _, _ -> retryNetAndSync(text) }
            .setNeutralButton("打开网络设置") { _, _ ->
                startActivity(Intent(this, NetActivity::class.java))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun retryNetAndSync(text: String) {
        val net = PcLinks.net(this)
        if (net.isConnected) {
            syncVoiceToPc(auto = false)
            return
        }
        val prefs = Prefs(this)
        val host = prefs.netHost
        if (host == null) {
            AppUi.toast(this, "先配置电脑 IP 和配对码")
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        net.connect(host, prefs.netPort, prefs.netPin ?: "")
        AppUi.toast(this, "正在连接电脑…")
        waitNetThenSync(0)
    }

    private fun waitNetThenSync(attempt: Int) {
        binding.root.postDelayed({
            if (isDestroyed) return@postDelayed
            if (PcLinks.net(this).isConnected) {
                refreshNet()
                syncVoiceToPc(auto = false)
            } else if (attempt < 14) {
                waitNetThenSync(attempt + 1)
            } else {
                refreshNet()
                AppUi.toast(this, "还是连不上: 确认电脑已运行 server.py 且在同一 WiFi")
            }
        }, 500)
    }

    private fun testSend() {
        if (!link.isConnected) {
            AppUi.toast(this, "还没连接电脑, 请先回首页连接")
            return
        }
        val viaNet = PcLinks.net(this).isConnected
        val s = if (viaNet) "你好Hello123" else "Hello123"
        link.typeText(s)
        AppUi.toast(
            this,
            if (viaNet) "已发送「你好Hello123」(网络通道 Unicode)" else "已发送「Hello123」(蓝牙通道)· 中文请开 server.py 走网络"
        )
    }
}
