package com.workbuddy.phonetouchpad

/**
 * US 键盘布局字符 -> HID Usage ID 映射 (Usage Page 0x07)。
 * 只处理可在电脑上直接成字的字符; 中文等需用电脑端输入法。
 */
object KeyMap {

    // 修饰键位 (键盘报告第 1 字节)
    const val MOD_LCTRL = 0x01
    const val MOD_LSHIFT = 0x02
    const val MOD_LALT = 0x04
    const val MOD_LGUI = 0x08

    // 常用特殊键 Usage ID
    const val KEY_ENTER = 0x28
    const val KEY_ESC = 0x29
    const val KEY_BACKSPACE = 0x2A
    const val KEY_TAB = 0x2B
    const val KEY_SPACE = 0x2C
    const val KEY_CAPS = 0x39
    const val KEY_F1 = 0x3A
    const val KEY_PRINT = 0x46
    const val KEY_INSERT = 0x49
    const val KEY_HOME = 0x4A
    const val KEY_PAGE_UP = 0x4B
    const val KEY_DELETE = 0x4C
    const val KEY_END = 0x4D
    const val KEY_PAGE_DOWN = 0x4E
    const val KEY_RIGHT = 0x4F
    const val KEY_LEFT = 0x50
    const val KEY_DOWN = 0x51
    const val KEY_UP = 0x52

    /** 菜单键 (电视遥控/右键菜单) */
    const val KEY_MENU = 0x65

    // 字母键 (a=0x04 起): 供组合快捷键使用
    const val KEY_A = 0x04
    const val KEY_C = 0x06
    const val KEY_D = 0x07
    const val KEY_V = 0x19
    const val KEY_X = 0x1B
    const val KEY_Z = 0x1D

    // 小键盘 (Alt+十六进制 Unicode 输入 / GBK 字节码输入用)
    const val KEY_KP_PLUS = 0x57
    const val KEY_KP1 = 0x59
    const val KEY_KP9 = 0x61
    const val KEY_KP0 = 0x62

    /** 数字 d(0-9) -> 小键盘数字键 Usage ID */
    fun kpDigit(d: Int): Int = if (d == 0) KEY_KP0 else KEY_KP1 + (d - 1)

    /** 字母转 Usage ID */
    fun letter(ch: Char): Int = 0x04 + (ch.lowercaseChar() - 'a')

    /** 特殊键名 -> Usage ID */
    val NAMED: Map<String, Int> = mapOf(
        "Enter" to KEY_ENTER, "Escape" to KEY_ESC, "Backspace" to KEY_BACKSPACE,
        "Tab" to KEY_TAB, "Space" to KEY_SPACE, "CapsLock" to KEY_CAPS,
        "Delete" to KEY_DELETE, "Insert" to KEY_INSERT,
        "Home" to KEY_HOME, "End" to KEY_END,
        "PageUp" to KEY_PAGE_UP, "PageDown" to KEY_PAGE_DOWN,
        "ArrowRight" to KEY_RIGHT, "ArrowLeft" to KEY_LEFT,
        "ArrowDown" to KEY_DOWN, "ArrowUp" to KEY_UP,
        "Menu" to KEY_MENU,
        "F1" to KEY_F1, "F2" to (KEY_F1 + 1), "F3" to (KEY_F1 + 2),
        "F4" to (KEY_F1 + 3), "F5" to (KEY_F1 + 4), "F6" to (KEY_F1 + 5),
        "F7" to (KEY_F1 + 6), "F8" to (KEY_F1 + 7), "F9" to (KEY_F1 + 8),
        "F10" to (KEY_F1 + 9), "F11" to (KEY_F1 + 10), "F12" to (KEY_F1 + 11),
    )

    /** 修饰键名 -> 位掩码 */
    val MODS: Map<String, Int> = mapOf(
        "Control" to MOD_LCTRL, "Shift" to MOD_LSHIFT,
        "Alt" to MOD_LALT, "Meta" to MOD_LGUI,
    )

    /** 未按 Shift 的可打印字符 -> Usage ID */
    private val PLAIN: Map<Char, Int> = buildMap {
        for (c in 'a'..'z') put(c, 0x04 + (c - 'a'))
        for (c in '1'..'9') put(c, 0x1E + (c - '1'))
        put('0', 0x27)
        put('\n', KEY_ENTER); put('\t', KEY_TAB); put(' ', KEY_SPACE)
        put('-', 0x2D); put('=', 0x2E); put('[', 0x2F); put(']', 0x30)
        put('\\', 0x31); put(';', 0x33); put('\'', 0x34); put('`', 0x35)
        put(',', 0x36); put('.', 0x37); put('/', 0x38)
    }

    /** 需要 Shift 的字符 -> Usage ID */
    private val SHIFTED: Map<Char, Int> = mapOf(
        '!' to 0x1E, '@' to 0x1F, '#' to 0x20, '$' to 0x21, '%' to 0x22,
        '^' to 0x23, '&' to 0x24, '*' to 0x25, '(' to 0x26, ')' to 0x27,
        '_' to 0x2D, '+' to 0x2E, '{' to 0x2F, '}' to 0x30,
        '|' to 0x31, ':' to 0x33, '"' to 0x34, '~' to 0x35,
        '<' to 0x36, '>' to 0x37, '?' to 0x38,
    )

    data class Stroke(val usage: Int, val mods: Int)

    /**
     * 字符 -> 按键行程(usage + 修饰键)。
     * 大写字母自动加 Shift; 不支持的字符返回 null。
     */
    fun strokeOf(ch: Char): Stroke? {
        if (ch in 'A'..'Z') {
            return Stroke(0x04 + (ch - 'A'), MOD_LSHIFT)
        }
        PLAIN[ch]?.let { return Stroke(it, 0) }
        SHIFTED[ch]?.let { return Stroke(it, MOD_LSHIFT) }
        // 小写字母在 PLAIN 里; 其他小写形式(如带声调)不支持
        if (ch.isUpperCase()) {
            val lower = ch.lowercaseChar()
            PLAIN[lower]?.let { return Stroke(it, MOD_LSHIFT) }
        }
        return null
    }

    /**
     * Usage ID -> 服务端按键名 (网络通道用)。
     * 命名键直接返回 (Enter/F5/…, 与 server.py VK_MAP 同名);
     * 字母/数字返回单字符 (服务端按字符注入)。
     */
    fun nameOfUsage(usage: Int): String? {
        NAMED.entries.firstOrNull { it.value == usage }?.let { return it.key }
        if (usage in 0x04..0x1D) return ('a' + (usage - 0x04)).toString()
        if (usage in 0x1E..0x26) return ('1' + (usage - 0x1E)).toString()
        if (usage == 0x27) return "0"
        return null
    }

    /** 修饰键位掩码 -> 服务端修饰键名列表 */
    fun modNames(mods: Int): List<String> = buildList {
        if (mods and MOD_LCTRL != 0) add("Control")
        if (mods and MOD_LSHIFT != 0) add("Shift")
        if (mods and MOD_LALT != 0) add("Alt")
        if (mods and MOD_LGUI != 0) add("Meta")
    }
}
