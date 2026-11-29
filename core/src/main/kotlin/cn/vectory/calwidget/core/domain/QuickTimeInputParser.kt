package cn.vectory.calwidget.core.domain

import java.util.Locale
import java.time.LocalTime

/**
 * 快捷创建数字键盘输入解析器（docs/DESIGN.md §7.2，纯 `:core` 可单测）。
 *
 * 规则：
 * - 缓冲区 [digits] 最多 4 位；进入键盘态（[editing]=true）后首次按数字键即清掉预填时间开始新录入；
 * - 第 1 位为 0..2 时按位录入；首键为 3..9 视为一位数小时并自动补前导零（`9 3 0` → `09:30`）；第 1 位为 2 时第 2 位仅允许 0..3；
 *   第 3 位仅允许 0..5；第 4 位允许 0..9；无效按键忽略（返回自身）；
 * - 输满 4 位实时解析为 [currentTime]；退格逐位回退；「清空」重置为初始态（恢复预填显示）；
 * - 确认时不足 4 位（1–3 位）一律拒绝并提示补全，不做隐式补零，避免把 `930` 误判成 09:30。
 */
data class QuickTimeInputParser(
    val prefilled: LocalTime,
    private val digits: String = "",
    val editing: Boolean = false,
) {
    init {
        require(digits.length <= 4)
    }

    val buffer: String get() = digits

    /** 当前完整解析出的时间；未输满 4 位为 null。 */
    val currentTime: LocalTime? get() = parseFour(digits)

    /** 显示文本：未编辑态显示预填 `HH:mm`；编辑态按位显示，≥3 位自动插入冒号（`093` → `09:3`），空缓冲显示 `--:--`。 */
    val displayText: String
        get() = when {
            !editing -> String.format(Locale.ROOT, "%02d:%02d", prefilled.hour, prefilled.minute)
            digits.isEmpty() -> "--:--"
            digits.length >= 3 -> digits.substring(0, 2) + ":" + digits.substring(2)
            else -> digits
        }

    /**
     * 控件里的定宽文本：编辑态把缓冲右侧补「-」到 4 位再插入冒号（`1-:--`、`12:--`、`12:4-`、`12:45`），
     * 始终与 `HH:mm` 等宽，输入时逐位替换、宽度不变；未编辑态与 [displayText] 相同。
     */
    val maskText: String
        get() = if (!editing) displayText else digits.padEnd(4, '-').let { it.substring(0, 2) + ":" + it.substring(2) }

    /** 数字键（0..9）；无效按键忽略并返回自身。 */
    fun onDigit(digit: Int): QuickTimeInputParser {
        if (digit !in 0..9) return this
        val cur = if (editing) digits else ""
        if (cur.length >= 4) return this
        if (cur.isEmpty() && digit in 3..9) {
            // 一位数小时：自动补前导零，保证 4 位缓冲永远合法
            return QuickTimeInputParser(prefilled, "0$digit", editing = true)
        }
        val allowed = when (cur.length) {
            0 -> digit <= 2
            1 -> cur[0] != '2' || digit <= 3
            2 -> digit <= 5
            else -> true
        }
        if (!allowed) return this
        return QuickTimeInputParser(prefilled, cur + digit, editing = true)
    }

    /** 键盘字符便捷入口：非数字字符忽略。 */
    fun onDigitKey(key: Char): QuickTimeInputParser = if (key in '0'..'9') onDigit(key - '0') else this

    fun onBackspace(): QuickTimeInputParser {
        if (!editing) return this
        val next = digits.dropLast(1)
        return if (next.isEmpty()) QuickTimeInputParser(prefilled, "", editing = true) else QuickTimeInputParser(prefilled, next, true)
    }

    /** 「清空」：重置为初始态。 */
    fun onClear(): QuickTimeInputParser = QuickTimeInputParser(prefilled)

    sealed interface Confirm {
        data class Ok(val time: LocalTime) : Confirm
        data class Incomplete(val message: String) : Confirm
    }

    /** 「确定」/保存：返回完整时间；编辑中但不足 4 位则拒绝并提示补全。 */
    fun confirm(): Confirm {
        val t = currentTime
        if (t != null) return Confirm.Ok(t)
        if (!editing) return Confirm.Ok(prefilled)
        return Confirm.Incomplete(INCOMPLETE_MESSAGE)
    }

    companion object {
        const val INCOMPLETE_MESSAGE = "请输入 4 位时间，如 0930"
        fun parseFour(d: String): LocalTime? {
            if (d.length != 4 || d.any { it !in '0'..'9' }) return null
            val h = d.substring(0, 2).toInt()
            val m = d.substring(2).toInt()
            return if (h <= 23 && m <= 59) LocalTime.of(h, m) else null
        }
    }
}
