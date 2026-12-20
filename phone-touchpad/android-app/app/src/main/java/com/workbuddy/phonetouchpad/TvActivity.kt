package com.workbuddy.phonetouchpad

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Button
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.workbuddy.phonetouchpad.databinding.ActivityTvBinding

/**
 * 电视遥控页 — 蓝牙连智能电视, 当万能遥控器。
 *
 * 覆盖: 电源 / 换台± / 音量± / 静音 / 方向+OK / 数字键 / 返回 / 主页 / 菜单 /
 *       播放暂停 / 体感指针(空中鼠标) + 左右键点按按住。
 *
 * 蓝牙 HID 走 Consumer Control (电源/换台/音量) 与键盘报告 (方向/数字/返回)。
 * 大部分智能电视/盒子 (小米/华为/索尼/三星/TCL/当贝…) 均支持蓝牙 HID 键鼠。
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class TvActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTvBinding
    private lateinit var link: PcLink
    private lateinit var prefs: Prefs
    private lateinit var airMouse: AirMouse

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvBinding.inflate(layoutInflater)
        setContentView(binding.root)

        link = PcLinks.active(this)
        link.start()
        prefs = Prefs(this)
        AppUi.enterImmersive(this, binding.root)

        airMouse = AirMouse(this) { dx, dy -> link.move(dx, dy) }

        // ---------- 顶栏 ----------
        binding.btnHome.setOnClickListener { finish() }
        // 语音/打字输入: 调起手机输入法(键盘自带语音) → 发送到当前设备
        binding.btnVoice.setOnClickListener {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        binding.btnTouchpad.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        // ---------- 体感指针 ----------
        binding.btnAirToggle.setOnClickListener {
            if (!airMouse.available) {
                AppUi.toast(this, "本机没有陀螺仪/旋转向量传感器")
                return@setOnClickListener
            }
            if (binding.btnAirToggle.isSelected) {
                airMouse.stop()
                binding.btnAirToggle.isSelected = false
                binding.btnAirToggle.text = "体感指针: 关"
                binding.txtStatus.text = "体感指针已暂停"
            } else {
                airMouse.start()
                binding.btnAirToggle.isSelected = true
                binding.btnAirToggle.text = "体感指针: 开"
                binding.txtStatus.text = "体感指针运行中 · 手机摄像头朝电视, 转动手机移动指针"
            }
        }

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

        // ---------- 左栏: 电源/媒体 ----------
        binding.btnPower.setOnClickListener { link.tvPower() }
        binding.btnMute.setOnClickListener { link.mute() }
        binding.btnVolUp.setOnClickListener { link.volumeUp() }
        binding.btnVolDown.setOnClickListener { link.volumeDown() }
        binding.btnPlay.setOnClickListener { link.playPause() }
        binding.btnBack.setOnClickListener { link.tapNamedKey("Escape") } // 返回

        // ---------- 中栏: 方向 + OK + 换台 ----------
        binding.btnUp.setOnClickListener { link.tapNamedKey("ArrowUp") }
        binding.btnDown.setOnClickListener { link.tapNamedKey("ArrowDown") }
        binding.btnLeft.setOnClickListener { link.tapNamedKey("ArrowLeft") }
        binding.btnRight.setOnClickListener { link.tapNamedKey("ArrowRight") }
        binding.btnOk.setOnClickListener { link.tapNamedKey("Enter") }
        binding.btnChUp.setOnClickListener { link.channelUp() }
        binding.btnChDown.setOnClickListener { link.channelDown() }

        // ---------- 右栏: 数字键 / 菜单 / 主页 ----------
        val digits = mapOf(
            binding.btnN0 to "0", binding.btnN1 to "1", binding.btnN2 to "2",
            binding.btnN3 to "3", binding.btnN4 to "4", binding.btnN5 to "5",
            binding.btnN6 to "6", binding.btnN7 to "7", binding.btnN8 to "8",
            binding.btnN9 to "9",
        )
        digits.forEach { (btn, d) -> btn.setOnClickListener { link.typeText(d) } }
        binding.btnMenu.setOnClickListener { link.tapNamedKey("Menu") }
        binding.btnHome2.setOnClickListener { link.tapNamedKey("Home") }

        // ---------- 底部: 鼠标点按 (配合体感指针) ----------
        bindHoldButton(binding.btnLeftClick, 0)
        bindHoldButton(binding.btnRightClick, 1)
        binding.btnDblClick.setOnClickListener { link.doubleClick(0) }

        applySens()
    }

    override fun onResume() {
        super.onResume()
        link.start() // 回到前台: 系统收回的 HID 注册在这里自动重做
        GestureShield.maybeReapply(this, prefs)
        if (airMouse.available && !binding.btnAirToggle.isSelected) {
            airMouse.start()
            binding.btnAirToggle.isSelected = true
            binding.btnAirToggle.text = "体感指针: 开"
            binding.txtStatus.text = "体感指针运行中 · 手机摄像头朝电视, 转动手机移动指针"
        } else if (!airMouse.available) {
            binding.txtStatus.text = "本机没有陀螺仪 · 可用方向键/点按操作"
        }
        if (!link.isConnected) {
            binding.txtStatus.text = "未连接 · 回首页蓝牙连接电视 (电视设置→蓝牙→添加设备)"
        }
    }

    override fun onPause() {
        airMouse.stop()
        binding.btnAirToggle.isSelected = false
        binding.btnAirToggle.text = "体感指针: 关"
        super.onPause()
    }

    private fun applySens() {
        airMouse.gain = 900f * prefs.airMouseSens
        airMouse.invertX = prefs.airInvertX
        airMouse.invertY = prefs.airInvertY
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
}
