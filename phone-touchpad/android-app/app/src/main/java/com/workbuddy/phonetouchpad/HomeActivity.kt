package com.workbuddy.phonetouchpad

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.workbuddy.phonetouchpad.databinding.ActivityHomeBinding

/**
 * 首页 — 打开 App 自动连接上次的电脑/电视 (蓝牙), 有保存的网络地址也顺带重连。
 * 一个「一键连接」按钮: 重试 / 打开设备选择与配对指引。
 */
class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private lateinit var prefs: Prefs
    private lateinit var link: PcLink

    @Volatile
    private var lastAttemptAt = 0L

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        link = PcLinks.active(this)
        AppUi.enterImmersive(this, binding.root)
        if (Platform.LEGACY) applyLegacyUi()

        binding.btnConnect.setOnClickListener { oneClickConnect() }
        binding.btnNet.setOnClickListener {
            startActivity(Intent(this, NetActivity::class.java))
        }
        binding.cardTouchpad.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
        binding.cardVoice.setOnClickListener {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        binding.cardAir.setOnClickListener {
            startActivity(Intent(this, AirActivity::class.java))
        }
        binding.cardTv.setOnClickListener {
            startActivity(Intent(this, TvActivity::class.java))
        }
    }

    /** 旧机网络版: 隐藏电视遥控, 标题/按钮单独标注, 只留网络连接 */
    private fun applyLegacyUi() {
        binding.cardTv.visibility = android.view.View.GONE
        binding.titleText.text = "手机万能遥控 · 旧机网络版"
        binding.footerText.text = "旧机网络版 (Android 6+) · 仅网络模式: 电脑运行 server.py 后连接 · 无蓝牙直连 / 电视遥控"
        binding.btnConnect.text = "连接电脑"
    }

    override fun onStart() {
        super.onStart()
        autoConnect()
    }

    override fun onResume() {
        super.onResume()
        GestureShield.maybeReapply(this, prefs)
        link.listener = object : PcLink.Listener {
            override fun onRegisteredChanged(registered: Boolean) = runOnUiThread { refresh() }
            override fun onConnectionChanged(state: Int, deviceName: String?) = runOnUiThread {
                refresh()
                if (state == 2 && deviceName != null) {
                    AppUi.toast(this@HomeActivity, "已连接 $deviceName")
                }
            }
            override fun onMessage(msg: String) = runOnUiThread { refresh() }
        }
        autoConnect()
    }

    override fun onPause() {
        link.listener = null
        super.onPause()
    }

    // ---------- 权限 ----------

    private fun btPermissions(): Array<String> =
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBtPermission(): Boolean = btPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureBtPermission(): Boolean {
        if (hasBtPermission()) return true
        ActivityCompat.requestPermissions(this, btPermissions(), 1001)
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (Platform.LEGACY) refresh() else autoConnect()
        }
    }

    // ---------- 连接 ----------

    /** 打开 App 自动连接: 蓝牙恢复上次的电脑/电视; 有保存的网络地址也顺带重连 */
    private fun autoConnect() {
        if (Platform.LEGACY) {
            if (prefs.netHost != null && !PcLinks.net(this).isConnected) {
                PcLinks.net(this).start()
            }
            refresh()
            return
        }
        if (hasBtPermission()) {
            val a = adapter
            if (a != null && a.isEnabled) {
                PcLinks.hid(this).start()
                // 息屏/非前台时系统会拒绝 HID 注册, 回到前台(解锁/切回 App)时自动重试
                if (!link.isConnected && SystemClock.uptimeMillis() - lastAttemptAt > 1500) {
                    PcLinks.hid(this).reconnectLast()
                    lastAttemptAt = SystemClock.uptimeMillis()
                }
            }
        }
        if (prefs.netHost != null && !PcLinks.net(this).isConnected) {
            PcLinks.net(this).start()
        }
        refresh()
    }

    /**
     * 「一键连接」:
     *  - 已连接: 提示
     *  - 没权限 → 申请; 蓝牙没开 → 打开
     *  - 刚自动试过/从没配对过 → 打开设备选择 + 配对指引
     *  - 否则重试连接上次的电脑/电视
     */
    private fun oneClickConnect() {
        if (Platform.LEGACY) {
            if (link.isConnected) {
                AppUi.toast(this, "已连接 · 网络")
                return
            }
            val host = prefs.netHost
            if (host != null) {
                PcLinks.net(this).connect(host, prefs.netPort, prefs.netPin ?: "")
                AppUi.toast(this, "正在连接 $host:${prefs.netPort} …")
            } else {
                AppUi.toast(this, "先扫描或填写电脑 IP / 配对码")
            }
            startActivity(Intent(this, NetActivity::class.java))
            return
        }
        if (link.isConnected) {
            AppUi.toast(this, "已连接 · ${PcLinks.modeLabel(this)}")
            return
        }
        val a = adapter
        if (a == null) {
            AppUi.toast(this, "设备不支持蓝牙")
            return
        }
        if (!ensureBtPermission()) return
        if (!a.isEnabled) {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val hid = PcLinks.hid(this)
        hid.start()
        if (prefs.netHost != null) PcLinks.net(this).start()

        val now = SystemClock.uptimeMillis()
        val canRetry = prefs.lastDeviceAddress != null && now - lastAttemptAt > 8000
        if (canRetry) {
            hid.reconnectLast()
            AppUi.toast(this, "正在连接上次的电脑…")
        } else {
            // 刚试过还连不上(或从没配对过) → 打开设备列表 / 配对指引
            DevicePicker.show(this, hid, prefs)
        }
        lastAttemptAt = now
        refresh()
    }

    private fun refresh() {
        val connected = link.isConnected
        if (Platform.LEGACY) {
            binding.statusText.text = when {
                connected -> "已连接 · 网络"
                prefs.netHost == null -> "未连接 · 点「连接电脑」扫描或填电脑 IP"
                else -> "未连接 · 点「连接电脑」重试 (${prefs.netHost}:${prefs.netPort})"
            }
            binding.statusDot.setBackgroundResource(
                if (connected) R.drawable.dot_on else R.drawable.dot_off
            )
            binding.btnConnect.text = if (connected) "已连接" else "连接电脑"
            return
        }
        val text = when {
            connected -> "已连接 · ${PcLinks.modeLabel(this)}"
            !hasBtPermission() -> "未连接 · 点「一键连接」授权蓝牙"
            adapter?.isEnabled == false -> "蓝牙未开启 · 点「一键连接」打开"
            prefs.lastDeviceAddress == null && prefs.netHost == null ->
                "未连接 · 点「一键连接」配对电脑"
            else -> "未连接 · 点「一键连接」重试"
        }
        binding.statusText.text = text
        binding.statusDot.setBackgroundResource(
            if (connected) R.drawable.dot_on else R.drawable.dot_off
        )
        binding.btnConnect.text = if (connected) "已连接" else "⚡ 一键连接"
    }
}
