package cn.vectory.calwidget.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 日历网格与快捷创建的**紧凑字阶**：Material 3 字阶（[CalWidgetTypography]）之外、比其最小档（11sp）更小
 * 或需要等宽数字的专用层级。集中定义、按用途命名，各视图只引用，不在文件里各写一份。
 *
 * 全部启用 `tnum`（等宽数字），日期、时间与周数变化时不左右跳动。行高与字号的搭配只有三种：
 * 9/12（辅助标注）、10/13（色块与小月历）、12/16 与 14/18（日期头与周视图色块）。
 */
object CalTypography {
    private const val TNUM = "tnum"

    // ---- 9sp：辅助标注 ----

    /** 月视图日期带与周视图日期头里的内联农历。 */
    val lunarInline = TextStyle(fontSize = 9.sp, lineHeight = 12.sp, fontFeatureSettings = TNUM)

    // ---- 10sp：月视图色块、溢出块、小月历 ----

    /** 月视图色块文字（单行、名称优先）。 */
    val chipMonth = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    /** 「+N」溢出块文字，周 / 月视图共用。 */
    val chipOverflow = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, fontFeatureSettings = TNUM)

    /** 周视图末格小月历的日号。 */
    val miniMonthDay = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, fontFeatureSettings = TNUM)

    // ---- 11sp：周数 ----

    /** 月视图左侧的 ISO 周数槽。 */
    val weekNumber = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    // ---- 12sp：周视图色块、日期头星期名、小月历标题 ----

    /** 周视图通栏色块文字。 */
    val chipWeek = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    /** 周视图日期头里的星期名。 */
    val weekHeaderName = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    /** 小月历标题（农历月份名）。 */
    val miniMonthTitle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = TNUM)

    // ---- 14sp：日号 ----

    /** 月视图日期带里的日号。 */
    val dayNumber = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    /** 周视图日期头里的日号。 */
    val weekHeaderNumber = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)

    // ---- 快捷创建 ----

    /** 时间字段（开始 / 结束）的大号等宽数字。 */
    val timeField = TextStyle(fontSize = 28.sp, fontFamily = FontFamily.Monospace, fontFeatureSettings = TNUM)

    /** 结束时间跨到次日时带「次日」前缀，字号缩小以保证同行放得下。 */
    val timeFieldSmall = TextStyle(fontSize = 18.sp, fontFamily = FontFamily.Monospace, fontFeatureSettings = TNUM)

    /** 拨盘数字键。 */
    val keypadDigit = CalWidgetTypography.titleLarge.copy(fontSize = 22.sp, fontFeatureSettings = TNUM)

    /** 抽屉标题「新建日程」与顶栏大标题。 */
    val sheetTitle = CalWidgetTypography.titleMedium.copy(fontSize = 18.sp)

    /** 顶栏动作胶囊里的文字。 */
    val topBarAction = CalWidgetTypography.labelLarge.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
}
