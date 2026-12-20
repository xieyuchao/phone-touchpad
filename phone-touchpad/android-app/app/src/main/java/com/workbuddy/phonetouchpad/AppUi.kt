package com.workbuddy.phonetouchpad

import android.app.Activity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat

/** 各页面共用的小工具 */
object AppUi {

    /**
     * 沉浸式 (隐藏系统栏) + 保持亮屏。
     * 安卓/HyperOS 的 HID 设备注册只在 App 处于前台(可见)时有效:
     * 一旦息屏/锁屏, 系统会立刻收回注册 → 蓝牙通道断掉。所以用到的页面都常亮。
     */
    fun enterImmersive(activity: Activity, root: android.view.View) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val controller = WindowCompat.getInsetsController(activity.window, root)
        // 旧系统 (Android 6~10) 需要沉浸式粘性标志, 触摸屏幕后系统栏也不会再冒出来
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    fun toast(activity: Activity, msg: String) =
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
}
