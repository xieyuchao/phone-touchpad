package com.workbuddy.phonetouchpad

import android.content.Context
import android.content.SharedPreferences

/** 简单设置存储 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("pt_settings", Context.MODE_PRIVATE)

    var sensitivity: Float
        get() = sp.getFloat("sensitivity", 1f)
        set(v) = sp.edit().putFloat("sensitivity", v).apply()

    var scrollSensitivity: Float
        get() = sp.getFloat("scrollSensitivity", 1f)
        set(v) = sp.edit().putFloat("scrollSensitivity", v).apply()

    var naturalScroll: Boolean
        get() = sp.getBoolean("naturalScroll", true)
        set(v) = sp.edit().putBoolean("naturalScroll", v).apply()

    var tapToClick: Boolean
        get() = sp.getBoolean("tapToClick", true)
        set(v) = sp.edit().putBoolean("tapToClick", v).apply()

    var haptic: Boolean
        get() = sp.getBoolean("haptic", true)
        set(v) = sp.edit().putBoolean("haptic", v).apply()

    /** 惯性滚动 (甩动后继续滑) */
    var inertia: Boolean
        get() = sp.getBoolean("inertia", true)
        set(v) = sp.edit().putBoolean("inertia", v).apply()

    /** 双指横滑 = 前进/后退 (关闭则为水平滚动) */
    var twoFingerNav: Boolean
        get() = sp.getBoolean("twoFingerNav", false)
        set(v) = sp.edit().putBoolean("twoFingerNav", v).apply()

    /** 三指拖移 */
    var threeFingerDrag: Boolean
        get() = sp.getBoolean("threeFingerDrag", true)
        set(v) = sp.edit().putBoolean("threeFingerDrag", v).apply()

    /** 三指拖移立即触发 (false = 长按 0.25s 触发) */
    var threeFingerDragImmediate: Boolean
        get() = sp.getBoolean("threeFingerDragImmediate", false)
        set(v) = sp.edit().putBoolean("threeFingerDragImmediate", v).apply()

    /** 三指上下左右系统手势 */
    var threeFingerGestures: Boolean
        get() = sp.getBoolean("threeFingerGestures", true)
        set(v) = sp.edit().putBoolean("threeFingerGestures", v).apply()

    /** 三指左右滑动的动作: app = 切换应用, desktop = 虚拟桌面, nav = 前进后退 */
    var threeFingerLR: String
        get() = sp.getString("threeFingerLR", "app") ?: "app"
        set(v) = sp.edit().putString("threeFingerLR", v).apply()

    /** 体感指针 (陀螺仪空中鼠标) */
    var airMouseEnabled: Boolean
        get() = sp.getBoolean("airMouseEnabled", false)
        set(v) = sp.edit().putBoolean("airMouseEnabled", v).apply()

    /** 体感灵敏度 (0.3 ~ 3.0) */
    var airMouseSens: Float
        get() = sp.getFloat("airMouseSens", 1f)
        set(v) = sp.edit().putFloat("airMouseSens", v).apply()

    /** 体感水平反向 */
    var airInvertX: Boolean
        get() = sp.getBoolean("airInvertX", false)
        set(v) = sp.edit().putBoolean("airInvertX", v).apply()

    /** 体感垂直反向 */
    var airInvertY: Boolean
        get() = sp.getBoolean("airInvertY", false)
        set(v) = sp.edit().putBoolean("airInvertY", v).apply()

    /** 触摸板竖屏模式 (false = 横屏放桌面, true = 竖屏单手握持) */
    var padPortrait: Boolean
        get() = sp.getBoolean("padPortrait", false)
        set(v) = sp.edit().putBoolean("padPortrait", v).apply()

    /** 竖屏悬浮中键位置 (占可移动范围的比例 0~1; <0 = 未设置, 用默认: 贴右边靠下) */
    var floatMidX: Float
        get() = sp.getFloat("floatMidX", -1f)
        set(v) = sp.edit().putFloat("floatMidX", v).apply()

    var floatMidY: Float
        get() = sp.getFloat("floatMidY", -1f)
        set(v) = sp.edit().putFloat("floatMidY", v).apply()

    /** 体感页悬浮中键位置 (同样存 0~1 比例; <0 = 未设置) */
    var airFloatMidX: Float
        get() = sp.getFloat("airFloatMidX", -1f)
        set(v) = sp.edit().putFloat("airFloatMidX", v).apply()

    var airFloatMidY: Float
        get() = sp.getFloat("airFloatMidY", -1f)
        set(v) = sp.edit().putFloat("airFloatMidY", v).apply()

    /** 语音输入: 说完(输入法把文字上屏)停顿一下自动发送到电脑, 期间可改字 */
    var autoSend: Boolean
        get() = sp.getBoolean("autoSendVoice", true)
        set(v) = sp.edit().putBoolean("autoSendVoice", v).apply()

    /** 中文输入通道: true = HexNumpad (Alt+十六进制, 需电脑注册表), false = GBK 字节 Alt 码 (中文 Windows 免配置) */
    var unicodeHex: Boolean
        get() = sp.getBoolean("unicodeHex", false)
        set(v) = sp.edit().putBoolean("unicodeHex", v).apply()

    /** 系统手势防护 (屏蔽三指截屏/双指长按小爱) 开关状态 */
    var protectGestures: Boolean
        get() = sp.getBoolean("protectGestures", false)
        set(v) = sp.edit().putBoolean("protectGestures", v).apply()

    /** 手势键值备份 (用于恢复系统手势) */
    var backupThreeGesture: String?
        get() = sp.getString("backupThreeGesture", null)
        set(v) = sp.edit().putString("backupThreeGesture", v).apply()

    var backupTwoGesture: String?
        get() = sp.getString("backupTwoGesture", null)
        set(v) = sp.edit().putString("backupTwoGesture", v).apply()

    var lastDeviceAddress: String?
        get() = sp.getString("lastDevice", null)
        set(v) = sp.edit().putString("lastDevice", v).apply()

    // ---------- 连接方式 (蓝牙 / 有线·网络) ----------

    /** 连接方式: "bt" = 蓝牙 HID (电脑/电视), "net" = 网络 (USB 网络共享有线 / WiFi 局域网) */
    var connectionMode: String
        get() = sp.getString("connectionMode", "bt") ?: "bt"
        set(v) = sp.edit().putString("connectionMode", v).apply()

    /** server.py 所在电脑的 IP */
    var netHost: String?
        get() = sp.getString("netHost", null)
        set(v) = sp.edit().putString("netHost", v).apply()

    var netPort: Int
        get() = sp.getInt("netPort", 8765)
        set(v) = sp.edit().putInt("netPort", v).apply()

    /** 配对码 (服务端 --pin); 空 = 服务端未启用 */
    var netPin: String?
        get() = sp.getString("netPin", null)
        set(v) = sp.edit().putString("netPin", v).apply()
}
