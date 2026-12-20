package com.workbuddy.phonetouchpad

/**
 * 远程文字同步: 把手机输入框里的"这一段文字"同步到电脑当前光标处。
 *  - 新的一段 (lastSent == null): 直接打字到电脑, 并记住这段内容
 *  - 发过之后再在手机上改字: 找到与已发送内容的公共前缀,
 *    先把旧内容多出来的尾巴按退格删掉, 再补打新内容
 *    → 手机上改字, 电脑上刚打的那段会跟着变成一样 (像在编辑同一段文字)
 *  - 输入框被清空 → reset(): 视为开始新的一段, 电脑上已打好的字保留不动
 */
class RemoteTextSync {
    /** 当前这一段已经同步到电脑上的文字; null = 还没发过 / 已开始新的一段 */
    var lastSent: String? = null
        private set
    val inSession: Boolean get() = lastSent != null

    fun reset() {
        lastSent = null
    }

    /**
     * 对比当前输入框文字与已同步文字:
     * @return (电脑上需要按退格的字符数, 之后需要补打的文字); null = 没变化, 不用动电脑
     */
    fun diff(cur: String): Pair<Int, String>? {
        val old = lastSent ?: return Pair(0, cur)
        if (cur == old) return null
        var p = 0
        val m = minOf(old.length, cur.length)
        while (p < m && old[p] == cur[p]) p++
        // 不要从 emoji 等代理对中间切开
        if (p > 0 && old[p - 1].isHighSurrogate()) p--
        val dels = old.codePointCount(p, old.length)
        return Pair(dels, cur.substring(p))
    }

    fun commit(cur: String) {
        lastSent = cur
    }
}
