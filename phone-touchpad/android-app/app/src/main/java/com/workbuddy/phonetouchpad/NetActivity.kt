package com.workbuddy.phonetouchpad

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import com.workbuddy.phonetouchpad.databinding.ActivityNetBinding
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 有线 / 局域网连接页。
 *
 * 两种接入:
 *  - USB 网络共享 (最稳): 手机 USB 连电脑后开「USB 网络共享」, 电脑得到 192.42.142.x 地址,
 *    手机扫描该网段即可找到跑 server.py 的电脑。
 *  - 同一 WiFi: 扫描手机所在子网。
 *
 * 扫描策略: 枚举手机所有网络接口 → 对每个 /24 子网的 254 个地址探测 server.py 端口
 * (短超时 TCP connect + HTTP /status 识别), 找到即列出。
 */
class NetActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNetBinding
    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(32)
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNetBinding.inflate(layoutInflater)
        setContentView(binding.root)
        AppUi.enterImmersive(this, binding.root)

        prefs = Prefs(this)

        // 回填上次配置
        prefs.netHost?.let { binding.editHost.setText(it) }
        binding.editPort.setText(prefs.netPort.toString())
        prefs.netPin?.let { binding.editPin.setText(it) }

        binding.btnBack.setOnClickListener { finish() }

        binding.btnScan.setOnClickListener { startScan() }

        binding.btnConnect.setOnClickListener { doConnect() }

        binding.btnDisconnect.setOnClickListener {
            PcLinks.net(this).disconnect()
            binding.txtStatus.text = "已断开"
        }

        val net = PcLinks.net(this)
        net.listener = object : PcLink.Listener {
            override fun onConnectionChanged(state: Int, deviceName: String?) = runOnUiThread {
                if (net.isConnected) {
                    binding.txtStatus.text = "已连接 $deviceName"
                } else {
                    binding.txtStatus.text = "未连接"
                }
            }
            override fun onMessage(msg: String) = runOnUiThread {
                binding.txtStatus.text = msg
            }
        }

        binding.txtStatus.text =
            if (net.isConnected) "已连接 ${prefs.netHost}" else "未连接"
    }

    override fun onDestroy() {
        // 页面离开不影响连接; 仅取消进行中的扫描
        scanning = false
        PcLinks.net(this).listener = null
        super.onDestroy()
    }

    // ---------- 连接 ----------

    private fun doConnect() {
        val host = binding.editHost.text.toString().trim()
        val port = binding.editPort.text.toString().trim().toIntOrNull() ?: 8765
        val pin = binding.editPin.text.toString().trim()
        if (host.isEmpty()) {
            AppUi.toast(this, "请填写电脑 IP 或先扫描")
            return
        }
        prefs.netHost = host
        prefs.netPort = port
        prefs.netPin = pin
        // 实际连上后 NetLink 会自动切到网络通道; 连不上时蓝牙通道不受影响

        binding.txtStatus.text = "正在连接 $host:$port …"
        PcLinks.net(this).connect(host, port, pin)
    }

    // ---------- 扫描 ----------

    private fun startScan() {
        if (scanning) return
        scanning = true
        binding.txtScan.text = "正在扫描网段… (USB 网络共享 / 同一 WiFi)"
        binding.btnScan.isEnabled = false

        val subnets = LanScan.subnets()
        if (subnets.isEmpty()) {
            binding.txtScan.text = "未找到网络接口 · 请先开启 USB 网络共享或连接 WiFi"
            binding.btnScan.isEnabled = true
            scanning = false
            return
        }

        val port = binding.editPort.text.toString().trim().toIntOrNull() ?: 8765
        val found = mutableListOf<String>()
        val total = subnets.size * 254
        val done = AtomicInteger(0)

        for (subnet in subnets) {
            for (i in 1..254) {
                pool.execute {
                    val ip = "$subnet.$i"
                    val ok = LanScan.probe(ip, port)
                    if (ok) {
                        synchronized(found) { found.add(ip) }
                    }
                    val n = done.incrementAndGet()
                    if (n % 64 == 0) {
                        mainHandler.post {
                            binding.txtScan.text =
                                "扫描中… ${n * 100 / total}% · 已发现 ${found.size} 台"
                        }
                    }
                    if (n >= total) {
                        mainHandler.post { finishScan(found.toList()) }
                    }
                }
            }
        }
    }

    private fun finishScan(found: List<String>) {
        scanning = false
        binding.btnScan.isEnabled = true
        if (found.isEmpty()) {
            binding.txtScan.text = "未发现 server.py · 确认电脑已运行 python server.py 且在同一网络"
            return
        }
        binding.txtScan.text = "发现 ${found.size} 台: ${found.joinToString("  ")}"
        binding.editHost.setText(found.first())
        val pin = binding.editPin.text.toString().trim()
        if (pin.isNotEmpty()) {
            AppUi.toast(this, "已发现 ${found.first()}, 正在连接…")
            doConnect()
        } else {
            AppUi.toast(this, "已填入 ${found.first()}, 填电脑窗口上的配对码后点「连接」")
        }
    }

}
