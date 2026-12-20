package com.workbuddy.phonetouchpad

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** 电脑/电视设备选择/配对指引对话框 (首页与触摸板页共用) */
@SuppressLint("MissingPermission")
object DevicePicker {

    /** 纯音频设备 (音箱/耳机/车载等): 不能当电脑/电视用, 从列表里过滤掉防误选 */
    private val AUDIO_ONLY = setOf(
        BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
        BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE,
        BluetoothClass.Device.AUDIO_VIDEO_MICROPHONE,
        BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
        BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
        BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
        BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO,
        BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
    )

    fun show(activity: AppCompatActivity, hid: HidLink, prefs: Prefs) {
        val adapter =
            (activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            AppUi.toast(activity, "设备不支持蓝牙")
            return
        }
        if (!adapter.isEnabled) {
            activity.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val need = btPermissions().filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, need.toTypedArray(), 1001)
            return
        }

        val all = adapter.bondedDevices?.toList() ?: emptyList()
        val bonded = all.filter { it.bluetoothClass?.deviceClass !in AUDIO_ONLY }
        val labels = bonded.map { it.name ?: it.address }.toTypedArray()

        val builder = AlertDialog.Builder(activity)
            .setTitle("选择你的电脑 / 电视 (已配对)")
            .setNeutralButton("让电脑搜索本机…") { _, _ -> makeDiscoverable(activity) }
            .setNegativeButton("取消", null)

        if (bonded.isEmpty()) {
            builder.setMessage(
                "还没有配对过电脑/电视。\n\n" +
                    "点下面「让电脑搜索本机…」: 手机进入可发现状态(5分钟), " +
                    "然后在电脑上: 设置 → 蓝牙和其他设备 → 添加设备 → 蓝牙 → 选择「Phone Touchpad」配对。\n\n" +
                    "配对完成后回到这里, 列表里就会出现你的电脑, 点它即可连接。"
            )
        } else {
            builder.setItems(labels) { _, i ->
                prefs.lastDeviceAddress = bonded[i].address
                hid.connectTo(bonded[i])
            }
        }
        builder.show()
    }

    private fun btPermissions(): Array<String> =
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun makeDiscoverable(activity: AppCompatActivity) {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        }
        activity.startActivity(intent)
        AlertDialog.Builder(activity)
            .setTitle("在电脑上添加设备")
            .setMessage(
                "本机蓝牙已进入可发现状态 (5 分钟)。\n\n" +
                    "1. 打开「Windows 设置 → 蓝牙和其他设备 → 添加设备」\n" +
                    "2. 选择「蓝牙」, 搜索到「Phone Touchpad」后点击配对\n" +
                    "3. 配对成功后回到 App, 在设备列表里选择这台电脑\n\n" +
                    "提示: 部分电脑需要保持「蓝牙设置」窗口开着才会被发现。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }
}
