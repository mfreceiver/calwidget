package cn.vectory.calwidget.ui

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheetContent
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import java.io.File
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 横屏（高度受限）时快捷创建抽屉切换为紧凑布局：拨盘、保存按钮无需滚动即可完整看到；
 * 竖屏布局（「新建日程」标题行 + 滚动正文 + 底部固定「保存日程」）保持不变。
 */
@RunWith(AndroidJUnit4::class)
class QuickCreateCompactLayoutTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    /** 抽屉正文（标题栏位于其中的可滚动区域；横屏时「保存日程」也在其中）。 */
    private val sheetBody = hasScrollAction() and hasAnyDescendant(hasContentDescription("日程标题"))

    @Test
    fun landscapeKeypadIsFullyVisibleWithoutScrolling() {
        grantNotifications()
        // 全天用例断言独立的日期芯片：日期取今天之后第 10 天，不会与「今天」「明天」「后天」芯片重合，与设备日期无关。
        val allDayDate = LocalDate.now().plusDays(10)
        val allDayLabel = EventText.monthDay(allDayDate)
        // 开始芯片上的日期跨年时带年份（与设备日期无关），摘要里的日期不带年份。
        val allDayChipLabel = EventText.monthDayInYear(allDayDate, LocalDate.now())
        withTestCalendars(context, listOf("工作", "个人")) {
            openQuickCreate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, date = allDayDate.toString()) {
                val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                assertEquals("紧凑布局下抽屉正文不应需要滚动", 0f, scrollExtent(), 0.5f)
                compose.onNodeWithText("新建日程").assertDoesNotExist()

                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().inside(visible)
                for (icon in listOf("完整模式", "关闭")) {
                    val bounds = inSheet(hasContentDescription(icon)).assertIsDisplayed().inside(visible)
                    val centerY = bounds.top + (bounds.bottom - bounds.top) / 2
                    assertTrue("$icon 应与标题同一行：$bounds vs $title", centerY >= title.top && centerY <= title.bottom)
                }
                inSheet(hasTextExactly("全天")).assertIsDisplayed().inside(visible)
                inSheet(hasContentDescription("开始日期，", substring = true)).assertIsDisplayed().inside(visible)
                inSheet(hasContentDescription("提醒，", substring = true)).assertIsDisplayed().inside(visible)

                val keyOne = key("1").assertHeightIsAtLeast(44.dp).inside(visible)
                for (digit in listOf("2", "3", "4", "5", "6", "7", "8", "9", "0")) {
                    key(digit).assertHeightIsAtLeast(44.dp).inside(visible)
                }
                inSheet(hasContentDescription("退格")).assertIsDisplayed().inside(visible)
                inSheet(hasTextExactly("清空")).assertDoesNotExist()  // 没有「清空」键：在结束时间上退格即清空开始时间

                val save = inSheet(hasTextExactly("保存日程")).assertHeightIsAtLeast(44.dp).inside(visible)
                assertTrue("保存按钮在左列，不应与拨盘重叠：$save vs $keyOne", save.right <= keyOne.left)
                val backspace = inSheet(hasContentDescription("退格")).getUnclippedBoundsInRoot()
                assertTrue("保存按钮应与拨盘底对齐：$save vs $backspace", abs(save.bottom.value - backspace.bottom.value) <= 2f)
                snapshot("landscape-keypad")

                // 全天：拨盘收起改为「开始 / 时长」快捷芯片，摘要替代时间预览，正文仍完整可见、无需滚动。
                inSheet(hasTextExactly("全天")).performClick()
                compose.waitForIdle()
                inSheet(hasText("$allDayLabel · 全天")).assertIsDisplayed().inside(visible)
                key("1").assertDoesNotExist()
                for (chip in listOf("今天", "明天", "后天", allDayChipLabel, "1天", "2天", "3天")) {
                    inSheet(hasTextExactly(chip)).assertIsDisplayed().inside(visible)
                }
                inSheet(hasTextExactly("保存日程")).assertIsDisplayed().inside(visible)
                assertEquals("全天状态正文不应需要滚动", 0f, scrollExtent(), 0.5f)
                snapshot("landscape-all-day")
            }
        }
    }

    @Test
    fun landscapeKeepsThreeLongCalendarNamesOnTheTitleRow() {
        grantNotifications()
        val names = listOf("工作日历的完整中文名称", "个人日历的完整中文名称", "家庭日历的完整中文名称")
        withTestCalendars(context, names) {
            openQuickCreate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
                val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                assertEquals("三本长名称日历不应把拨盘挤到需要滚动", 0f, scrollExtent(), 0.5f)
                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().inside(visible)
                for (icon in listOf("完整模式", "关闭")) {
                    val bounds = inSheet(hasContentDescription(icon)).assertIsDisplayed().inside(visible)
                    val centerY = bounds.top + (bounds.bottom - bounds.top) / 2
                    assertTrue("$icon 应与标题同一行：$bounds vs $title", centerY >= title.top && centerY <= title.bottom)
                }
                // 芯片固定留在标题行：前两本完整落在芯片区的横向滚动视口内，第三本横向滚动可达并可选中，任何一本都不换到标题下方。
                val viewport = inSheet(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(hasContentDescription(names[0])),
                ).assertIsDisplayed().getUnclippedBoundsInRoot()
                for (name in names.take(2)) {
                    val chip = inSheet(hasContentDescription(name)).assertIsDisplayed().inside(viewport)
                    val centerY = chip.top + (chip.bottom - chip.top) / 2
                    assertTrue("$name 应与标题同一行：$chip vs $title", centerY >= title.top && centerY <= title.bottom)
                    assertTrue("$name 应在标题右侧：$chip vs $title", chip.left >= title.right - 1.dp)
                }
                assertTrue("芯片区应在标题右侧：$viewport vs $title", viewport.left >= title.right - 1.dp)
                inSheet(hasContentDescription(names[2])).performScrollTo().assertIsDisplayed().inside(viewport)
                inSheet(hasContentDescription(names[2])).performClick()
                compose.waitForIdle()
                inSheet(hasContentDescription(names[2])).assertIsSelected()
                inSheet(hasContentDescription(names[0])).assertIsNotSelected()
                for (digit in listOf("1", "5", "9", "0")) key(digit).assertHeightIsAtLeast(44.dp).inside(visible)
                inSheet(hasTextExactly("保存日程")).assertIsDisplayed().inside(visible)
                snapshot("landscape-three-long-calendar-names")
            }
        }
    }

    @Test
    fun landscapeTitleStaysAboveImeAndKeypadRestoresAfterwards() {
        grantNotifications()
        withTestCalendars(context, listOf("工作")) {
            openQuickCreate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
                val full = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                inSheet(hasContentDescription("日程标题")).performTouchInput { click() }
                compose.waitUntil(5_000) { imeShown() }
                compose.waitUntil(5_000) { compose.onNode(sheetBody).getUnclippedBoundsInRoot().bottom < full.bottom - 50.dp }
                compose.waitForIdle()
                val withIme = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                assertTrue("输入法弹出后抽屉应变矮：$withIme vs $full", withIme.bottom < full.bottom)
                inSheet(hasContentDescription("日程标题")).assertIsDisplayed().inside(withIme)
                inSheet(hasContentDescription("关闭")).assertIsDisplayed().inside(withIme)
                compose.onNodeWithContentDescription("退格").assertDoesNotExist()
                snapshot("landscape-title-ime")

                inSheet(hasContentDescription("日程标题")).performImeAction()
                compose.waitUntil(5_000) { !imeShown() }
                compose.waitUntil(5_000) { compose.onNodeWithContentDescription("退格").isDisplayed() }
                compose.waitUntil(5_000) { compose.onNode(sheetBody).getUnclippedBoundsInRoot().bottom >= full.bottom - 1.dp }
                compose.waitForIdle()
                assertEquals("输入法收起后拨盘应完整恢复、无需滚动", 0f, scrollExtent(), 0.5f)
                val restored = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                for (digit in listOf("1", "5", "9", "0")) key(digit).assertIsDisplayed().inside(restored)
                inSheet(hasTextExactly("保存日程")).assertIsDisplayed().inside(restored)
                snapshot("landscape-keypad-after-ime")
            }
        }
    }

    @Test
    fun portraitKeepsHeaderScrollingBodyAndBottomSaveButton() {
        grantNotifications()
        withTestCalendars(context, listOf("工作", "个人")) {
            openQuickCreate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, date = "2026-11-24", time = "13:30") {
                val header = compose.onNodeWithText("新建日程").assertIsDisplayed().getUnclippedBoundsInRoot()
                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().getUnclippedBoundsInRoot()
                val save = compose.onNodeWithText("保存日程").assertIsDisplayed().getUnclippedBoundsInRoot()
                val body = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                assertTrue("标题行应在「新建日程」下方：$title vs $header", header.bottom <= title.top)
                assertTrue("正文应在标题行下方：$body vs $header", header.bottom <= body.top)
                assertTrue("「保存日程」应固定在正文下方：$save vs $body", body.bottom <= save.top)
                assertTrue("标题应在正文内：$title vs $body", title.bottom <= body.bottom)
                for (digit in listOf("1", "5", "9", "0")) key(digit).assertHeightIsAtLeast(48.dp)
                inSheet(hasTextExactly("全天")).assertHeightIsAtLeast(48.dp)
                assertEquals(1, compose.onAllNodesWithText("全天").fetchSemanticsNodes().size)
                compose.onNodeWithText("13:30").assertIsDisplayed()
                snapshot("portrait-keypad")

                // 标题聚焦、输入法弹出：仍是竖屏常规布局（标题行、「保存日程」位置不变）。
                compose.onNodeWithContentDescription("日程标题").performTouchInput { click() }
                compose.waitUntil(10_000) { imeShown() }
                compose.waitForIdle()
                compose.onNodeWithText("新建日程").assertIsDisplayed()
                compose.onNodeWithText("保存日程").assertIsDisplayed()
                inSheet(hasContentDescription("日程标题")).assertIsDisplayed().assertIsFocused()
                key("1").assertDoesNotExist()
                compose.onNodeWithContentDescription("日程标题").performTextInput("Draft-A")
                compose.waitForIdle()
                snapshot("portrait-title-ime")
                compose.onNodeWithContentDescription("日程标题").performImeAction()
                compose.waitUntil(10_000) { !imeShown() }
                compose.waitForIdle()
                key("1").assertIsDisplayed()

                // 全天：拨盘收起、摘要替代时间预览，标题行与「保存日程」位置不变。
                inSheet(hasTextExactly("全天")).performClick()
                compose.waitForIdle()
                inSheet(hasText("11月24日 · 全天")).assertIsDisplayed()
                key("1").assertDoesNotExist()
                val saveAllDay = compose.onNodeWithText("保存日程").assertIsDisplayed().getUnclippedBoundsInRoot()
                assertEquals("切换全天不应移动「保存日程」", save.top.value, saveAllDay.top.value, 1f)
                snapshot("portrait-all-day-single")
            }
        }
    }

    @Test
    fun landscapeNarrowSheetWithDoubleFontScaleAndCalendarMenuScrollsWithoutOverlap() {
        grantNotifications()
        val names = listOf("工作日历的完整中文名称", "个人日历的完整中文名称", "家庭日历的完整中文名称", "第四本日历")
        withTestCalendars(context, names) { ids ->
            showNarrowSheet(360.dp, "2026-12-31", "15:30", ids.first()) {
                // 日历列表在 IO 线程读取：等日历下拉出现后再量几何与截图。
                compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription("选择日历，", substring = true)).fetchSemanticsNodes().isNotEmpty() }
                val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                snapshot("landscape-360dp-font-scale-2-four-calendars")
                assertTrue("字体放大后正文允许滚动", scrollExtent() > 0f)
                compose.onNodeWithText("新建日程").assertDoesNotExist()

                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().insideHorizontally(visible)
                val menu = inSheet(hasContentDescription("选择日历，", substring = true)).assertIsDisplayed().insideHorizontally(visible)
                // 两倍字号下 360dp 窄窗放不下同行滚动视口：日历下拉换到标题下方整行（右对齐）；若留在同行则须与标题保持 8dp 间距。
                val wrapped = menu.top >= title.bottom - 1.dp
                assertTrue("日历下拉不应与标题重叠：$menu vs $title", wrapped || menu.left >= title.right + 8.dp - 1.dp)
                if (!wrapped) {
                    // 同行临界宽度：芯片视口用满上限时标题仍保住 144dp 下限。
                    assertTrue("标题宽度不应低于 144dp：$title", title.right - title.left >= 144.dp - 1.dp)
                }
                // 操作图标始终与标题行对齐（芯片换行时不跟着下移），并在标题 / 芯片视口右侧 8dp 之外。
                val rowEnd = if (wrapped) title.right else menu.right
                for (icon in listOf("完整模式", "关闭")) {
                    val bounds = inSheet(hasContentDescription(icon)).assertIsDisplayed().insideHorizontally(visible)
                    assertTrue("$icon 应在标题行其余内容右侧 8dp 之外：$bounds", bounds.left >= rowEnd + 8.dp - 1.dp)
                    assertTrue("$icon 应与标题同一行：$bounds vs $title", abs((bounds.top + bounds.bottom).value / 2f - (title.top + title.bottom).value / 2f) <= 1f)
                }
                val time = inSheet(hasText("15:30")).assertIsDisplayed().insideHorizontally(visible)
                val toggle = inSheet(hasTextExactly("全天")).assertIsDisplayed().insideHorizontally(visible)
                assertTrue("$title / $time", title.bottom <= time.top)
                assertTrue("$time / $toggle", time.right <= toggle.left)
                val keyOne = key("1").insideHorizontally(visible)
                for (digit in listOf("2", "3", "4", "5", "6", "7", "8", "9", "0")) key(digit).insideHorizontally(visible)
                inSheet(hasContentDescription("退格")).insideHorizontally(visible)
                inSheet(hasContentDescription("开始日期，", substring = true)).insideHorizontally(visible)
                inSheet(hasContentDescription("提醒，", substring = true)).insideHorizontally(visible)
                val save = inSheet(hasTextExactly("保存日程")).insideHorizontally(visible)
                assertTrue("保存按钮不应与拨盘重叠：$save vs $keyOne", save.right <= keyOne.left)

                inSheet(hasTextExactly("保存日程")).performScrollTo().assertIsDisplayed()
                key("0").assertIsDisplayed()
                snapshot("landscape-360dp-font-scale-2-four-calendars-scrolled")
            }
        }
    }

    @Test
    fun landscapeVeryNarrowWindowKeepsCalendarChipsReachableBelowTheTitle() {
        grantNotifications()
        // 270dp 宽的窗口里标题行放不下标题、操作图标和哪怕一本芯片：芯片整行换到标题下方，而不是以零宽度留在标题行里点不到。
        val names = listOf("工作日历的完整中文名称", "个人日历的完整中文名称")
        withTestCalendars(context, names) { ids ->
            showNarrowSheet(270.dp, "2026-12-31", "15:30", ids.first()) {
                // 日历列表在 IO 线程读取：等目标芯片出现后再量几何与截图，避免在只有进度条的加载态上断言。
                compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription(names[1])).fetchSemanticsNodes().isNotEmpty() }
                val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                snapshot("landscape-270dp-font-scale-2-two-calendars")
                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().insideHorizontally(visible)
                for (icon in listOf("完整模式", "关闭")) {
                    val bounds = inSheet(hasContentDescription(icon)).assertIsDisplayed().insideHorizontally(visible)
                    val centerY = bounds.top + (bounds.bottom - bounds.top) / 2
                    assertTrue("$icon 应与标题同一行：$bounds vs $title", abs(centerY.value - (title.top + title.bottom).value / 2f) <= 1f)
                    assertTrue("$icon 不应压住标题：$bounds vs $title", bounds.left >= title.right - 1.dp)
                }
                val scrollingChips = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                    hasAnyDescendant(hasContentDescription(names[0]))
                assertTrue("窄窗下芯片不应以零宽度挤在标题行里", compose.onAllNodes(scrollingChips).fetchSemanticsNodes().isEmpty())
                val first = inSheet(hasContentDescription(names[0])).assertIsDisplayed().inside(visible)
                val second = inSheet(hasContentDescription(names[1])).assertIsDisplayed().inside(visible)
                assertTrue("芯片应在标题下方：$first vs $title", first.top >= title.bottom - 1.dp && second.top >= title.bottom - 1.dp)
                assertTrue("芯片不应互相重叠：$first vs $second", first.right <= second.left + 1.dp || first.bottom <= second.top + 1.dp)
                // 触摸点击（而非语义点击）验证临界宽度下芯片真的可点。
                inSheet(hasContentDescription(names[1])).performTouchInput { click() }
                compose.waitForIdle()
                inSheet(hasContentDescription(names[1])).assertIsSelected()
                inSheet(hasContentDescription(names[0])).assertIsNotSelected()
                inSheet(hasTextExactly("保存日程")).performScrollTo().assertIsDisplayed()
                snapshot("landscape-270dp-font-scale-2-two-calendars-scrolled")
            }
        }
    }

    @Test
    fun landscapeTightInlineWindowKeepsTitleWidthAndActionGap() {
        grantNotifications()
        // 460dp 宽、两倍字号：同行视口刚够放下（上限约 92dp，≥ 72dp 阈值），长名称芯片横向滚动。
        // 标题保住完整宽度，视口与第一个操作图标之间留足 8dp——验证同行宽度预算已扣除两个图标（104dp）及它们前后的间距。
        val names = listOf("工作日历的完整中文名称", "个人日历的完整中文名称")
        withTestCalendars(context, names) { ids ->
            showNarrowSheet(460.dp, "2026-12-31", "15:30", ids.first()) {
                compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription(names[1])).fetchSemanticsNodes().isNotEmpty() }
                val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                snapshot("landscape-460dp-font-scale-2-two-calendars-inline")
                val title = inSheet(hasContentDescription("日程标题")).assertIsDisplayed().insideHorizontally(visible)
                // 两本日历用并列芯片（不是下拉锚点）：芯片留在标题行而不是换到下方。
                val firstChip = inSheet(hasContentDescription(names[0])).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("此宽度下芯片应留在标题行：$firstChip vs $title", firstChip.top < title.bottom - 1.dp)
                assertTrue("标题不应被芯片视口挤压到 144dp 以下：$title", title.right - title.left >= 144.dp - 1.dp)
                val scrollingChips = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                    hasAnyDescendant(hasContentDescription(names[0]))
                val viewport = compose.onNode(scrollingChips).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("芯片视口应在标题右侧 8dp 之外：$viewport vs $title", viewport.left >= title.right + 8.dp - 1.dp)
                assertTrue("芯片视口应不小于同行阈值 72dp：$viewport", viewport.right - viewport.left >= 72.dp - 1.dp)
                for (icon in listOf("完整模式", "关闭")) {
                    val bounds = inSheet(hasContentDescription(icon)).assertIsDisplayed().insideHorizontally(visible)
                    assertTrue("$icon 应在芯片视口右侧 8dp 之外：$bounds vs $viewport", bounds.left >= viewport.right + 8.dp - 1.dp)
                    val centerY = bounds.top + (bounds.bottom - bounds.top) / 2
                    assertTrue("$icon 应与标题同一行：$bounds vs $title", abs(centerY.value - (title.top + title.bottom).value / 2f) <= 1f)
                }
                compose.onNode(scrollingChips).performScrollToNode(hasContentDescription(names[1]))
                compose.onAllNodes(hasContentDescription(names[1]))[0].assertIsDisplayed()
            }
        }
    }

    @Test
    fun widgetEntryOpensTheCompactLayoutInLandscape() {
        grantNotifications()
        // 桌面挂件的「+」入口是透明的 WidgetQuickCreateActivity：横屏时同样走紧凑布局，拨盘与「保存日程」一屏可见、无需滚动。
        withTestCalendars(context, listOf("工作")) { ids ->
            val intent = android.content.Intent(context, cn.vectory.calwidget.widget.WidgetQuickCreateActivity::class.java)
                .putExtra(cn.vectory.calwidget.widget.WidgetQuickCreateActivity.EXTRA_DATE, "2026-12-02")
                .putExtra(cn.vectory.calwidget.widget.WidgetQuickCreateActivity.EXTRA_TIME, "12:10")
                .putExtra(cn.vectory.calwidget.widget.WidgetQuickCreateActivity.EXTRA_CALENDAR_ID, ids.single())
            val initialOrientation = context.resources.configuration.orientation
            ActivityScenario.launch<android.app.Activity>(intent).use { scenario ->
                try {
                    scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                    compose.waitUntil(15_000) {
                        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        val titleCount = compose.onAllNodesWithContentDescription("日程标题").fetchSemanticsNodes().size
                        val headerCount = compose.onAllNodesWithText("新建日程").fetchSemanticsNodes().size
                        landscape && titleCount == 1 && headerCount == 0
                    }
                    compose.waitForIdle()
                    val visible = compose.onNode(sheetBody).getUnclippedBoundsInRoot()
                    assertEquals("横屏挂件入口的抽屉正文不应需要滚动", 0f, scrollExtent(), 0.5f)
                    inSheet(hasContentDescription("日程标题")).assertIsDisplayed().inside(visible)
                    for (icon in listOf("完整模式", "关闭")) inSheet(hasContentDescription(icon)).assertIsDisplayed().inside(visible)
                    inSheet(hasText("12:10")).assertIsDisplayed().inside(visible)
                    for (digit in listOf("1", "5", "9", "0")) key(digit).assertHeightIsAtLeast(44.dp).inside(visible)
                    inSheet(hasContentDescription("退格")).assertIsDisplayed().inside(visible)
                    inSheet(hasTextExactly("清空")).assertDoesNotExist()  // 没有「清空」键：在结束时间上退格即清空开始时间
                    val save = inSheet(hasTextExactly("保存日程")).assertHeightIsAtLeast(44.dp).inside(visible)
                    assertTrue("保存按钮在左列，不应与拨盘重叠", save.right <= key("1").getUnclippedBoundsInRoot().left)
                } finally {
                    restoreOrientation(scenario, initialOrientation)
                }
            }
        }
    }

    /** 把快捷创建抽屉以指定宽度（模拟窄窗）和两倍字体挂到 ComponentActivity 上，锁定横屏；结束后恢复原方向。 */
    private fun showNarrowSheet(width: Dp, date: String, time: String, calendarId: String, block: () -> Unit) {
        // 记下启动前的屏幕方向：结束后恢复到它（而不是假定竖屏或启动后的值），设备若原本锁定横屏也能还原。
        val initialOrientation = context.resources.configuration.orientation
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                compose.waitUntil(15_000) { context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                scenario.onActivity { activity ->
                    val host = ViewModelProvider(activity)[QuickCreateHost::class.java]
                    val request = QuickCreateRequest(date, time, calendarId)
                    host.open(request)
                    val vm = host.editor(request)
                    activity.setContent {
                        val density = LocalDensity.current
                        val state by vm.state.collectAsStateWithLifecycle()
                        CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                            CalWidgetTheme(darkTheme = false) {
                                Column(Modifier.width(width)) {
                                    QuickCreateSheetContent(state, vm, canDismiss = true, onOpenFullEditor = {}, onCancelled = {})
                                }
                            }
                        }
                    }
                }
                compose.waitForIdle()
                block()
            } finally {
                restoreOrientation(scenario, initialOrientation)
            }
        }
    }

    private fun key(digit: String): SemanticsNodeInteraction = inSheet(hasTextExactly(digit))

    private fun inSheet(matcher: SemanticsMatcher): SemanticsNodeInteraction = compose.onNode(matcher and hasAnyAncestor(sheetBody))

    private fun scrollExtent(): Float =
        compose.onNode(sheetBody).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    private fun SemanticsNodeInteraction.inside(area: DpRect, tolerance: Dp = 1.dp): DpRect {
        val bounds = insideHorizontally(area, tolerance)
        assertTrue("$bounds 顶部应在 $area 内", bounds.top >= area.top - tolerance)
        assertTrue("$bounds 底部应在 $area 内", bounds.bottom <= area.bottom + tolerance)
        return bounds
    }

    private fun SemanticsNodeInteraction.insideHorizontally(area: DpRect, tolerance: Dp = 1.dp): DpRect {
        val bounds = getUnclippedBoundsInRoot()
        assertTrue("$bounds 左侧应在 $area 内", bounds.left >= area.left - tolerance)
        assertTrue("$bounds 右侧应在 $area 内", bounds.right <= area.right + tolerance)
        return bounds
    }

    /** 把当前屏幕存到应用外部文件目录（/sdcard/Android/data/<pkg>/files/），供 adb pull 取证。 */
    private fun snapshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val dir = context.getExternalFilesDir(null) ?: return
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 通过深链打开快捷创建抽屉并锁定到指定方向，等待抽屉在新方向下重新出现。 */
    private fun openQuickCreate(
        orientation: Int,
        date: String = "2026-12-02",
        time: String = "12:10",
        block: () -> Unit,
    ) {
        // 记下启动前的屏幕方向：结束后恢复到它（而不是假定竖屏或启动后的值），设备若原本锁定横屏也能还原。
        val initialOrientation = context.resources.configuration.orientation
        val intent = DeepLink.intent(context, Routes.quickCreate(date, time, null))
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            try {
                scenario.onActivity { it.requestedOrientation = orientation }
                awaitSheetLayout(landscape = orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                compose.waitForIdle()
                block()
            } finally {
                restoreOrientation(scenario, initialOrientation)
            }
        }
    }

    /** 等待抽屉在目标方向下以预期布局（横屏紧凑 / 竖屏常规）出现；超时附带方向、输入法与语义树，便于定位。 */
    private fun awaitSheetLayout(landscape: Boolean) {
        fun ready(): Boolean {
            val rotated = (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape
            val titleCount = compose.onAllNodesWithContentDescription("日程标题").fetchSemanticsNodes().size
            // 紧凑布局没有「新建日程」文字标题行；竖屏布局有。
            val headerCount = compose.onAllNodesWithText("新建日程").fetchSemanticsNodes().size
            return rotated && titleCount == 1 && (headerCount == if (landscape) 0 else 1)
        }
        try {
            compose.waitUntil(15_000) { runCatching { ready() }.getOrDefault(false) }
        } catch (e: ComposeTimeoutException) {
            val tree = runCatching { compose.onRoot(useUnmergedTree = true).printToString() }.getOrNull()
            val expected = if (landscape) "横屏" else "竖屏"
            val ime = if (imeShown()) "可见" else "隐藏"
            throw AssertionError("等待抽屉布局超时：orientation=${context.resources.configuration.orientation}（期望$expected），输入法 $ime，语义树：\n$tree", e)
        }
    }

    /** 解除方向锁定、等显示转回测试前的方向、旋转动画结束、输入法收起后再把模拟器留给后续测试，避免这些残留干扰它们。 */
    private fun restoreOrientation(scenario: ActivityScenario<out Activity>, orientation: Int) {
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        compose.waitUntil(10_000) { context.resources.configuration.orientation == orientation }
        compose.waitUntil(10_000) { !rotationAnimating() }
        compose.waitUntil(10_000) { !imeShown() }
        compose.waitForIdle()
    }

    private fun imeShown(): Boolean = shellLines("dumpsys input_method").any { it.trim() == "mInputShown=true" }

    /** 窗口管理器播放旋转动画时 `dumpsys window displays` 会列出 `ScreenRotationAnimation {…}`，静止时为 `no ScreenRotationAnimation`。 */
    private fun rotationAnimating(): Boolean =
        shellLines("dumpsys window displays").any { it.trim().startsWith("ScreenRotationAnimation") }

    private fun shellLines(command: String): List<String> =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().useLines { it.toList() }

    private fun grantNotifications() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }
}
