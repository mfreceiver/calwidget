package cn.vectory.calwidget.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.calwidget.MainActivity
import cn.vectory.calwidget.core.domain.MonthGrid
import cn.vectory.calwidget.core.domain.QuickTimeInputParser
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.data.db.AndroidSqlDatabase
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.common.EventText
import cn.vectory.calwidget.ui.editor.DraftHandoff
import cn.vectory.calwidget.ui.navigation.DeepLink
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.quickcreate.QuickCreateHost
import cn.vectory.calwidget.ui.quickcreate.QuickCreateRequest
import cn.vectory.calwidget.ui.quickcreate.QuickCreateSheetContent
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import cn.vectory.calwidget.widget.WidgetQuickCreateActivity
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class QuickCreateSessionsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun calendarDeepLinkSurvivesRecreationAndNewSessionStartsBlank() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val intent = DeepLink.intent(context, Routes.quickCreate("2026-12-02", null, null))
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.assertIsDisplayed().performClick().performTextInput("First draft")
            title.assertTextContains("First draft")
            scenario.recreate()
            title.assertTextContains("First draft")

            compose.onNodeWithContentDescription("关闭").performClick()
            title.assertDoesNotExist()
            compose.onNodeWithContentDescription("新建日程").performClick()
            title.assertIsDisplayed()
            compose.onNodeWithText("First draft").assertDoesNotExist()
            // 新会话开始时间为空：此时点「完整模式」会被拦截（时间未输完），抽屉与编辑器都有「日程标题」，不能拿它判断已交接。
            compose.onNodeWithContentDescription("开始时间 待补全").assertIsDisplayed()
            compose.onNodeWithContentDescription("完整模式").performClick()
            compose.onNodeWithContentDescription("保存").assertDoesNotExist()
            for (digit in listOf("1", "4", "3", "0")) compose.onNode(hasTextExactly(digit)).performClick()
            compose.onNodeWithContentDescription("完整模式").performClick()
            // 已切到完整编辑器：顶栏有编辑器专属的「保存」，交接的是刚确认的时间；返回后两边都关闭。
            compose.onNodeWithContentDescription("保存").assertIsDisplayed()
            compose.onNodeWithContentDescription("开始时间 14:30").assertIsDisplayed()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText("继续编辑").performClick()
            compose.onNodeWithContentDescription("开始时间 14:30").assertIsDisplayed()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText("放弃修改").performClick()
            compose.onNodeWithContentDescription("保存").assertDoesNotExist()
            compose.onNodeWithText("新建日程").assertDoesNotExist()
        }
    }

    @Test
    fun widgetNewIntentWithSameArgumentsStartsAnIndependentDraft() {
        fun newIntent() = Intent(context, WidgetQuickCreateActivity::class.java)
            .putExtra(WidgetQuickCreateActivity.EXTRA_DATE, "2026-12-02")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<WidgetQuickCreateActivity>(newIntent()).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.performClick().performTextInput("First widget draft")
            val first = scenario.currentSessionId()
            scenario.onActivity { it.startActivity(newIntent()) }
            compose.waitUntil(5_000) { scenario.currentSessionId() != first }
            title.assertIsDisplayed()
            compose.onNodeWithText("First widget draft").assertDoesNotExist()
        }
    }

    @Test
    fun keypadHandoffSurvivesImmediateRecreationTwiceAndDoesNotLeak() {
        grantNotifications()
        val date = LocalDate.now().withMonth(12).withDayOfMonth(2)
        val intent = DeepLink.intent(context, Routes.quickCreate(date.toString(), null, null))
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.performClick().performTextReplacement("拨盘草稿")
            title.assertTextContains("拨盘草稿")
            // 先从标题工作区进入拨盘（点开始时间字段），再输入跨午夜时间。
            compose.onNodeWithContentDescription("开始时间", substring = true).performClick()
            for (digit in listOf("2", "3", "3", "0")) compose.onNode(hasTextExactly(digit)).performClick()
            compose.onNodeWithText("23:30").assertIsDisplayed()
            compose.onNodeWithContentDescription("结束时间 次日 00:30").assertIsDisplayed()

            compose.onNodeWithContentDescription("完整模式").performClick()
            scenario.recreate()
            fun assertEditor() {
                title.assertTextContains("拨盘草稿")
                compose.onNodeWithContentDescription("开始日期 12月2日").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束日期 12月3日").assertIsDisplayed()
                compose.onNodeWithContentDescription("开始时间 23:30").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束时间 00:30").assertIsDisplayed()
                compose.onNodeWithContentDescription("全天").assertIsOff()
            }
            assertEditor()
            scenario.recreate()
            assertEditor()
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithText("放弃修改").performClick()
            compose.onNodeWithContentDescription("完整模式").assertDoesNotExist()
            scenario.onActivity { it.startActivity(DeepLink.intent(context, Routes.editor(Routes.NEW_EVENT_ID))) }
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("日程标题").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("拨盘草稿").assertDoesNotExist()
        }
    }

    @Test
    fun unfinishedTimeBlocksExpansionUntilCorrected() {
        grantNotifications()
        ActivityScenario.launch<MainActivity>(DeepLink.intent(context, Routes.quickCreate(null, null, null))).use {
            // 没有带时间的入口：开始时间为空，由用户输入（等抽屉入场动画结束再断言）。
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("开始时间 待补全").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("开始时间 待补全").assertIsDisplayed()
            for (digit in listOf("7", "3", "0")) compose.onNode(hasTextExactly(digit)).performClick()
            // 输满 4 位后焦点跳到结束时间（已按默认时长预填 08:30）；此时退格直接清空开始时间（没有「清空」键）。
            compose.onNodeWithContentDescription("结束时间 08:30").assertIsDisplayed()
            compose.onNodeWithContentDescription("退格").performClick()
            compose.onNodeWithContentDescription("开始时间 待补全").assertIsDisplayed()
            compose.onNodeWithContentDescription("结束时间 待补全").assertIsDisplayed()
            // 重新输入但停在 3 位：未输完的开始时间
            for (digit in listOf("7", "3")) compose.onNode(hasTextExactly(digit)).performClick()
            val expand = compose.onNodeWithContentDescription("完整模式")
            repeat(2) {
                expand.performClick()
                compose.onNodeWithText("07:3-").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束时间 待补全").assertIsDisplayed()
                compose.onNodeWithText(QuickTimeInputParser.INCOMPLETE_MESSAGE).assertIsDisplayed()
            }
            compose.onNode(hasTextExactly("0")).performClick()
            compose.onNodeWithText(QuickTimeInputParser.INCOMPLETE_MESSAGE).assertDoesNotExist()
            expand.performClick()
            compose.onNodeWithContentDescription("开始时间 07:30").assertIsDisplayed()
        }
    }

    @Test
    fun titleImeAndWidgetHandoffsKeepSeparateDraftsAndSaveOnce() {
        grantNotifications()
        withTestCalendars(context, listOf("工作日历", "个人日历")) { ids ->
            val date = LocalDate.now().withMonth(12).withDayOfMonth(2)
            val quick = DeepLink.intent(context, Routes.quickCreate(date.toString(), "12:10", ids.first()))
            ActivityScenario.launch<MainActivity>(quick).use { scenario ->
                val title = compose.onNodeWithContentDescription("日程标题")
                title.performClick().performTextInput("主界面草稿")
                compose.onNodeWithContentDescription("选择日历，工作日历").assertIsDisplayed()
                compose.onNodeWithText("12:10").assertIsDisplayed()
                compose.onNodeWithContentDescription("完整模式").performClick()
                title.assertTextContains("主界面草稿")
                // 此后已切到完整编辑器：日历是选择行的取值文字。
                compose.onNodeWithText("工作日历").assertIsDisplayed()
                compose.onNodeWithContentDescription("开始时间 12:10").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束时间 13:10").assertIsDisplayed()

                val widget = Intent(context, WidgetQuickCreateActivity::class.java)
                    .putExtra(WidgetQuickCreateActivity.EXTRA_DATE, date.toString())
                    .putExtra(WidgetQuickCreateActivity.EXTRA_TIME, "08:40")
                    .putExtra(WidgetQuickCreateActivity.EXTRA_CALENDAR_ID, ids.last())
                scenario.onActivity { it.startActivity(widget) }
                compose.onNodeWithContentDescription("完整模式").assertIsDisplayed()
                // 主界面被挂件透明 Activity 覆盖时，其文本节点仍可能存在。
                compose.onNodeWithText("日程标题").performClick().performTextInput("挂件草稿")
                compose.onNodeWithContentDescription("选择日历，个人日历").assertIsDisplayed()
                compose.onNodeWithText("全天").performClick()
                compose.onNodeWithText("2天").performClick()
                compose.onNodeWithText("12月2日 – 12月3日").assertIsDisplayed()
                compose.onNodeWithContentDescription("完整模式").performClick()
                scenario.recreate()
                title.assertTextContains("挂件草稿")
                compose.onNodeWithContentDescription("全天").assertIsOn()
                compose.onNodeWithText("个人日历").assertIsDisplayed()
                compose.onNodeWithContentDescription("开始日期 12月2日").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束日期 12月3日").assertIsDisplayed()
                title.performTextReplacement("恢复后继续编辑")
                compose.onNodeWithContentDescription("备注").performScrollTo().performTextReplacement("续写备注")
                val save = compose.onNodeWithContentDescription("保存")
                save.performSemanticsAction(SemanticsActions.OnClick) { action ->
                    action()
                    action()
                }
                compose.waitUntil(5_000) { AppGraph.events.listByCalendar(ids.last()).size == 1 }
                assertEquals(listOf("恢复后继续编辑"), AppGraph.events.listByCalendar(ids.last()).map { it.summary })
                title.assertTextContains("主界面草稿")
                compose.onNodeWithContentDescription("关闭").performClick()
                compose.onNodeWithContentDescription("完整模式").assertDoesNotExist()
            }
        }
    }

    @Test
    fun coldExternalHandoffOpensOnlyOnceAndRejectsMalformedExtra() {
        grantNotifications()
        val route = Routes.editor(Routes.NEW_EVENT_ID)
        val date = LocalDate.now().withMonth(12).withDayOfMonth(2)
        val pending = DraftHandoff.Pending(
            "cold-external", "外部入口草稿", null, false,
            date, LocalTime.of(10, 15), date, LocalTime.of(11, 15),
        )
        val intent = DeepLink.intent(context, route).putExtra(DraftHandoff.EXTRA_HANDOFF, pending.toBundle())
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val title = compose.onNodeWithContentDescription("日程标题")
            title.assertTextContains(pending.title)
            scenario.recreate()
            title.assertTextContains(pending.title)
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithText("继续编辑").performClick()
            title.assertTextContains(pending.title)
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithText("放弃修改").performClick()
            title.assertDoesNotExist()
            scenario.onActivity {
                it.startActivity(DeepLink.intent(context, route).putExtra(DraftHandoff.EXTRA_HANDOFF, "invalid"))
            }
            title.assertIsDisplayed()
            compose.onNodeWithText(pending.title).assertDoesNotExist()
        }
    }

    @Test
    fun missingEventShowsMessageWithoutOpeningNewEditor() {
        grantNotifications()
        val intent = DeepLink.intent(context, Routes.editor("missing-event-test"))
            .putExtra(DraftHandoff.EXTRA_HANDOFF, DraftHandoff.Pending(
                "other-session", "另一份草稿", null, false,
                LocalDate.of(2026, 12, 2), LocalTime.of(9, 0),
                LocalDate.of(2026, 12, 2), LocalTime.of(10, 0),
            ).toBundle())
        ActivityScenario.launch<MainActivity>(intent).use {
            compose.onNodeWithText("日程不存在").assertIsDisplayed()
            compose.onNodeWithContentDescription("日程标题").assertDoesNotExist()
            compose.onNodeWithContentDescription("保存").assertDoesNotExist()
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithContentDescription("新建日程").assertIsDisplayed()
        }
    }

    @Test
    fun quickCreateCalendarCountsAndControlPositions() {
        val names = listOf("工作", "个人", "家庭", "第四本日历的完整名称")
        for (count in 0..4) {
            withTestCalendars(context, names.take(count)) { ids ->
                val intent = Intent(context, WidgetQuickCreateActivity::class.java)
                    .putExtra(WidgetQuickCreateActivity.EXTRA_CALENDAR_ID, ids.firstOrNull())
                ActivityScenario.launch<WidgetQuickCreateActivity>(intent).use {
                    // 首帧 window 尺寸未稳定时可能先按紧凑布局排一次：等「全天」落到时间预览下方（竖屏布局）再量几何。
                    compose.waitUntil(5_000) {
                        runCatching {
                            compose.onNodeWithText("全天").getUnclippedBoundsInRoot().top >
                                compose.onNodeWithTag("时间箭头").getUnclippedBoundsInRoot().bottom
                        }.getOrDefault(false)
                    }
                    compose.waitForIdle()
                    val title = compose.onNodeWithContentDescription("日程标题").assertIsDisplayed().getUnclippedBoundsInRoot()
                    val toggle = compose.onNodeWithText("全天").assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
                    val time = compose.onNodeWithContentDescription("开始时间", substring = true).assertIsDisplayed().getUnclippedBoundsInRoot()
                    val keyOne = compose.onNode(hasTextExactly("1")).getUnclippedBoundsInRoot()
                    // 竖屏拨盘态：左列依次是「开始 / 全天 / 提醒」（与拨盘同列、不与按键重叠），时间预览在上方，
                    // 日历下拉在时间行右端。
                    val start = compose.onNodeWithContentDescription("开始日期，", substring = true).getUnclippedBoundsInRoot()
                    val reminder = compose.onNodeWithContentDescription("提醒，", substring = true).getUnclippedBoundsInRoot()
                    val calendar = compose.onNodeWithContentDescription("选择日历，", substring = true).assertIsDisplayed().getUnclippedBoundsInRoot()
                    assertTrue(title.bottom <= time.top)
                    assertTrue("$time / $start", time.bottom <= start.top)
                    assertTrue("$start / $toggle", start.bottom <= toggle.top)
                    assertTrue("$toggle / $reminder", toggle.bottom <= reminder.top)
                    // 「提醒」是左列第三块：与拨盘第三行（7 / 8 / 9）同行同高，且不与按键重叠。
                    val keySeven = compose.onNode(hasTextExactly("7")).getUnclippedBoundsInRoot()
                    assertTrue("$reminder / $keySeven", reminder.right <= keyOne.left &&
                        abs((reminder.top - keySeven.top).value) <= 1f && abs((reminder.bottom - reminder.top - (keySeven.bottom - keySeven.top)).value) <= 1f)
                    // 日历下拉在时间行右端：与开始时间同一行（竖向中心落在彼此的高度范围内）。
                    val timeCenter = (time.top + time.bottom) / 2
                    val calendarCenter = (calendar.top + calendar.bottom) / 2
                    assertTrue("$time / $calendar", time.right <= calendar.left &&
                        timeCenter in calendar.top..calendar.bottom && calendarCenter in time.top..time.bottom)
                    assertEquals(1, compose.onAllNodesWithText("全天").fetchSemanticsNodes().size)
                    // 不论几本日历都是下拉，锚点显示当前日历名。
                    when (count) {
                        0 -> {
                            compose.onNodeWithText("当前没有可编辑的日历").assertIsDisplayed()
                            compose.onNodeWithText("保存日程").assertIsNotEnabled()
                            compose.onNodeWithContentDescription("完整模式").assertIsDisplayed()
                            compose.onNodeWithContentDescription("选择日历，选择日历").assertIsDisplayed()
                        }
                        4 -> {
                            compose.onNodeWithContentDescription("选择日历，工作").performClick()
                            compose.onNodeWithText(names.last()).performClick()
                            compose.onNodeWithContentDescription("选择日历，${names.last()}").assertIsDisplayed()
                        }
                        else -> {
                            compose.onNodeWithContentDescription("选择日历，工作").assertIsDisplayed().performClick()
                            names.take(count).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
                            val target = names[count - 1]
                            compose.onNodeWithText(target).performClick()
                            compose.onNodeWithContentDescription("选择日历，$target").assertIsDisplayed()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun longCalendarNamesWrapBelowTitleAt360dpAndDoubleFontScale() {
        val names = listOf("工作日历的完整中文名称", "个人日历的完整中文名称", "家庭日历的完整中文名称")
        withTestCalendars(context, names) { ids ->
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                val date = LocalDate.now().withMonth(12).withDayOfMonth(31)
                scenario.onActivity { activity ->
                    val host = ViewModelProvider(activity)[QuickCreateHost::class.java]
                    val request = QuickCreateRequest(date.toString(), null, ids.first())
                    host.open(request)
                    val vm = host.editor(request)
                    activity.setContent {
                        val density = LocalDensity.current
                        val state by vm.state.collectAsStateWithLifecycle()
                        CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                            CalWidgetTheme(darkTheme = false) {
                                Column(Modifier.width(360.dp)) {
                                    QuickCreateSheetContent(state, vm, canDismiss = true, onOpenFullEditor = {}, onCancelled = {})
                                }
                            }
                        }
                    }
                }
                val title = compose.onNodeWithContentDescription("日程标题").assertIsDisplayed().getUnclippedBoundsInRoot()
                // 日历改为下拉，锚点在时间行右端、标题下方；长名称在菜单里完整显示。
                val anchorNode = compose.onNodeWithContentDescription("选择日历，", substring = true).assertIsDisplayed()
                assertTrue("$title / $anchorNode", title.bottom <= anchorNode.getUnclippedBoundsInRoot().top)
                anchorNode.performClick()
                for (name in names) compose.onNodeWithText(name).assertIsDisplayed()
                compose.onNodeWithText(names.last()).performClick()
                compose.onNodeWithContentDescription("选择日历，${names.last()}").assertIsDisplayed()
                compose.onNodeWithText("全天").assertHeightIsAtLeast(48.dp)
                for (digit in "0123456789") {
                    compose.onNode(hasTextExactly(digit.toString())).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                }
                compose.onNodeWithContentDescription("开始日期，12月31日").assertIsDisplayed()
                for (digit in "2330") compose.onNode(hasTextExactly(digit.toString())).performClick()
                val start = compose.onNodeWithContentDescription("开始时间 23:30").fetchSemanticsNode().boundsInRoot
                val end = compose.onNodeWithContentDescription("结束时间 次日 00:30").fetchSemanticsNode().boundsInRoot
                // 「全天」移到左列后时间预览占满整行：两倍字号下开始与结束时间同行排开（放不下时才上下堆叠），两者不重叠。
                assertTrue("开始 $start，结束 $end", start.right <= end.left || start.bottom <= end.top)
                compose.onNodeWithText("全天").performClick()
                compose.onNodeWithText("12月31日 · 全天").assertIsDisplayed()
                compose.onNodeWithText("2天").performClick()
                compose.onNodeWithText("${date.year}年12月31日 – ${date.year + 1}年1月1日").assertIsDisplayed()
                compose.onNodeWithText("全天").performClick()
                compose.onNodeWithText("23:30").assertIsDisplayed()
                compose.onNodeWithContentDescription("结束时间 次日 00:30").assertIsDisplayed()
                compose.onNodeWithText("保存日程").assertIsDisplayed()
            }
        }
    }

    @Test
    fun blankDateCellOpensPresetKeypadAndBackClosesSheet() {
        grantNotifications()
        val today = LocalDate.now()
        // 取当前月页网格里紧邻今天的那一天；页标签按今天所在月取（月末时「明天」是本月页 6 行网格里的溢出格，不属于它自己的月份页）。
        val pageMonth = YearMonth.from(today)
        val grid = MonthGrid.cells(pageMonth).flatten()
        val date = grid.firstOrNull { it == today.plusDays(1) } ?: grid.first { it == today.minusDays(1) }
        ActivityScenario.launch(MainActivity::class.java).use {
            // 月视图点日期格的空白处：以该日期打开快捷创建，拨盘直接展开，输入法不弹出。
            compose.onNode(hasTestTag("日期格-$date") and hasAnyAncestor(hasTestTag("月历页-$pageMonth")))
                .assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("开始日期，${EventText.monthDay(date)}").assertIsDisplayed()
            compose.onNodeWithContentDescription("退格").assertIsDisplayed()
            compose.onNodeWithContentDescription("日程标题").assertIsNotFocused()
            assertFalse(imeShown())
            // 用抽屉自己的关闭图标（返回键在抽屉入场动画期间可能落到主界面）。
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithContentDescription("完整模式").assertDoesNotExist()
            compose.onNodeWithContentDescription("切换到周视图").assertIsDisplayed()

            // 周视图同理。
            compose.onNodeWithContentDescription("切换到周视图").performClick()
            compose.onNodeWithTag("周格-$date").assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("开始日期，${EventText.monthDay(date)}").assertIsDisplayed()
            compose.onNodeWithContentDescription("关闭").performClick()
            compose.onNodeWithContentDescription("完整模式").assertDoesNotExist()
            compose.onNodeWithContentDescription("切换到列表视图").assertIsDisplayed()
        }
    }

    @Test
    fun presetDraftRestoresWithoutOpeningIme() {
        grantNotifications()
        val date = LocalDate.of(2026, 12, 2)
        val quick = DeepLink.intent(context, Routes.quickCreate(date.toString(), "12:10", null))
        ActivityScenario.launch<MainActivity>(quick).use { scenario ->
            assertPresetKeypad(date, "12:10")
            val title = compose.onNodeWithContentDescription("日程标题")
            title.performClick().performTextInput("预填深链草稿")
            compose.waitUntil(5_000) { imeShown() }
            systemBack()
            waitForKeypadAfterIme()
            for (digit in "73") compose.onNode(hasTextExactly(digit.toString())).performClick()
            scenario.recreate()
            assertPresetKeypad(date, "07:3-")
            title.assertTextContains("预填深链草稿")
            compose.onNodeWithContentDescription("结束时间 待补全").assertIsDisplayed()
            compose.onNodeWithText("全天").performClick()
            compose.onNodeWithText("2天").performClick()
            scenario.recreate()
            compose.onNodeWithText("12月2日 – 12月3日").assertIsDisplayed()
            compose.onNodeWithContentDescription("退格").assertDoesNotExist()
            title.assertTextContains("预填深链草稿").assertIsNotFocused()
            assertFalse(imeShown())
            compose.onNodeWithText("全天").performClick()
            assertPresetKeypad(date, "07:3-")
            compose.onNode(hasTextExactly("0")).performClick()
            compose.onNodeWithContentDescription("完整模式").performClick()
            title.assertTextContains("预填深链草稿")
            compose.onNodeWithContentDescription("开始时间 07:30").assertIsDisplayed()
        }

        val widget = Intent(context, WidgetQuickCreateActivity::class.java)
            .putExtra(WidgetQuickCreateActivity.EXTRA_DATE, date.toString())
            .putExtra(WidgetQuickCreateActivity.EXTRA_TIME, "08:40")
        ActivityScenario.launch<WidgetQuickCreateActivity>(widget).use { scenario ->
            assertPresetKeypad(date, "08:40")
            val title = compose.onNodeWithContentDescription("日程标题")
            title.performClick().performTextInput("预填挂件草稿")
            compose.waitUntil(5_000) { imeShown() }
            scenario.recreate()
            compose.waitUntil(5_000) { !imeShown() }
            assertPresetKeypad(date, "08:40")
            title.assertTextContains("预填挂件草稿")
        }
    }

    private fun assertPresetKeypad(date: LocalDate, time: String) {
        // 抽屉每次打开都有入场动画（重建、输入法收起后重新展开）：等拨盘与开始日期就位再断言，避免抢在动画中途。
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithContentDescription("开始日期，${EventText.monthDay(date)}").isDisplayed() }.getOrDefault(false)
        }
        compose.onNodeWithContentDescription("开始日期，${EventText.monthDay(date)}").assertIsDisplayed()
        compose.onNodeWithText(time).assertIsDisplayed()
        compose.onNodeWithContentDescription("退格").assertIsDisplayed()
        compose.onNodeWithContentDescription("日程标题").assertIsNotFocused()
        compose.onNodeWithContentDescription("保存").assertDoesNotExist()
        assertFalse(imeShown())
    }

    private fun waitForKeypadAfterIme() {
        compose.waitUntil(5_000) { !imeShown() }
        compose.waitUntil(5_000) { compose.onNodeWithContentDescription("退格").isDisplayed() }
    }

    private fun systemBack() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    private fun imeShown(): Boolean =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys input_method"))
            .bufferedReader().useLines { lines -> lines.any { it.trim() == "mInputShown=true" } }

    private fun grantNotifications() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun ActivityScenario<WidgetQuickCreateActivity>.currentSessionId(): String? {
        var id: String? = null
        onActivity { id = ViewModelProvider(it)[QuickCreateHost::class.java].request.value?.sessionId }
        return id
    }

    @Test
    fun widgetSaveRejectsSecondSubmissionInSameSession() {
        withTestCalendars(context, listOf("测试日历")) { ids ->
            val id = ids.single()
            // 带时间的入口才有预填开始时间（不带时间的入口开始时间为空、由用户输入）；本用例考察保存期间的二次提交。
            val intent = Intent(context, WidgetQuickCreateActivity::class.java)
                .putExtra(WidgetQuickCreateActivity.EXTRA_CALENDAR_ID, id)
                .putExtra(WidgetQuickCreateActivity.EXTRA_TIME, "09:30")
            ActivityScenario.launch<WidgetQuickCreateActivity>(intent).use { scenario ->
                compose.onNodeWithContentDescription("日程标题").performClick().performTextInput("One saved event")
                scenario.onActivity { activity ->
                    val host = ViewModelProvider(activity)[QuickCreateHost::class.java]
                    val request = checkNotNull(host.request.value)
                    val vm = host.editor(request)
                    vm.save()
                    vm.save()
                    assertNull(vm.switchToFullMode())
                    assertFalse(host.close(request.sessionId))
                }
                compose.waitUntil(5_000) { AppGraph.events.listByCalendar(id).size == 1 }
                compose.waitUntil(5_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                assertEquals(listOf("One saved event"), AppGraph.events.listByCalendar(id).map { it.summary })
            }
        }
    }
}

internal fun withTestCalendars(context: Context, names: List<String>, test: (List<String>) -> Unit) {
    AndroidSqlDatabase.open(context).use { db ->
        val accounts = AccountRepository(db)
        val existing = accounts.get()
        if (existing == null) {
            accounts.upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.invalid/", "fixture", "fixture", null, null, 0, 0))
        }
        val ids = names.indices.map { "quick-session-instrumentation-$it" }
        try {
            ids.zip(names).forEachIndexed { index, (id, name) ->
                AppGraph.calendars.upsert(Calendar(
                    id, Account.SINGLE_ACCOUNT_ID, "/fixture/$index/", name, null, null,
                    true, false, false, false, null, null, index, 0,
                ))
            }
            test(ids)
        } finally {
            ids.forEach(AppGraph.calendars::delete)
            if (existing == null) accounts.delete()
        }
    }
}
