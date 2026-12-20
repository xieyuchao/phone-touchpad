package com.workbuddy.phonetouchpad

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * 系统手势防护 — 屏蔽 MIUI 三指截屏/三指上滑 AI/双指长按小爱。
 *
 * 实测 HyperOS 会在重启/系统更新后把 enable_three_gesture 恢复为 1,
 * 所以每次页面回到前台都静默重写一次 (幂等)。
 * 旧值备份在 Prefs 里用于恢复。
 */
object GestureShield {

    private const val KEY_THREE = "enable_three_gesture"
    private const val KEY_TWO = "two_gesture_long_press"

    fun canWrite(context: Context): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(context)

    /** 当前是否处于屏蔽状态 */
    fun isActive(context: Context): Boolean =
        Settings.System.getString(context.contentResolver, KEY_THREE) == "0"

    /**
     * 应用屏蔽 (幂等)。返回 true = 当前处于屏蔽状态。
     * 需要 WRITE_SETTINGS 授权 (App 设置里的开关引导用户授权)。
     */
    fun apply(context: Context, prefs: Prefs): Boolean {
        if (!canWrite(context)) return isActive(context)
        // 首次写入前备份旧值
        if (prefs.backupThreeGesture == null) {
            prefs.backupThreeGesture =
                Settings.System.getString(context.contentResolver, KEY_THREE) ?: "1"
        }
        if (prefs.backupTwoGesture == null) {
            prefs.backupTwoGesture =
                Settings.System.getString(context.contentResolver, KEY_TWO)
                    ?: "launch_xiaoai_screen_identification"
        }
        Settings.System.putString(context.contentResolver, KEY_THREE, "0")
        Settings.System.putString(context.contentResolver, KEY_TWO, "null")
        return isActive(context)
    }

    /** 恢复系统手势 */
    fun restore(context: Context, prefs: Prefs) {
        if (!canWrite(context)) return
        Settings.System.putString(
            context.contentResolver, KEY_THREE, prefs.backupThreeGesture ?: "1"
        )
        Settings.System.putString(
            context.contentResolver,
            KEY_TWO,
            prefs.backupTwoGesture ?: "launch_xiaoai_screen_identification"
        )
    }

    /**
     * 页面回前台时调用: 若用户开启了防护 且 系统把键值改了回去, 静默重写。
     */
    fun maybeReapply(context: Context, prefs: Prefs) {
        if (!prefs.protectGestures) return
        if (!canWrite(context)) return
        if (!isActive(context)) {
            apply(context, prefs)
        }
    }
}
