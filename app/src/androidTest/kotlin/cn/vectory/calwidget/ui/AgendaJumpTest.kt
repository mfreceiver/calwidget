package cn.vectory.calwidget.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.ui.calendar.AgendaCallbacks
import cn.vectory.calwidget.ui.calendar.AgendaJumpRequest
import cn.vectory.calwidget.ui.calendar.AgendaList
import cn.vectory.calwidget.ui.calendar.CalendarUiState
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.PreparedAgendaJump
import cn.vectory.calwidget.ui.calendar.AgendaDataRevision
import cn.vectory.calwidget.ui.calendar.PagerIdentity
import cn.vectory.calwidget.ui.calendar.agendaItems
import cn.vectory.calwidget.ui.calendar.targetIndex
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AgendaJumpTest {
    private val durationScale = object : MotionDurationScale {
        @Volatile override var scaleFactor = 1f
    }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = durationScale)

    @Test fun nearJumpTowardFuture() = checkMotion(distance = 1, direction = 1)
    @Test fun nearJumpTowardPast() = checkMotion(distance = 1, direction = -1)
    @Test fun sameWindowFarJumpTowardFuture() = checkMotion(distance = 7, direction = 1)
    @Test fun sameWindowFarJumpTowardPastAcrossYear() = checkMotion(distance = 7, direction = -1, today = LocalDate.of(2026, 12, 31))
    @Test fun rebuiltWindowTowardFuture() = checkMotion(distance = 100, direction = 1)
    @Test fun rebuiltWindowTowardPastToHint() = checkMotion(distance = 100, direction = -1)

    @Test fun dragWhilePreparingKeepsOriginalReadingPosition() = checkInterruption(InterruptAt.WAITING)
    @Test fun dragDuringExitKeepsOriginalReadingPosition() = checkInterruption(InterruptAt.EXIT)
    @Test fun dragDuringEntranceKeepsDestinationReadingPosition() = checkInterruption(InterruptAt.ENTER)

    @Test
    fun disabledAnimationsPlaceTheTargetOnTheFirstDrawAfterCommit() {
        durationScale.scaleFactor = 0f
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = -1)
        mount(host)
        val before = viewportImage()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            assertTrue(before.contentEquals(viewportImage()))
            host.gate.complete(Unit)
            advanceUntil("提交") { host.commits == 1 }
            val committed = viewportImage()
            assertTrue("关闭动画时交接帧仍有列表内容", committed.any { it != committed.first() })
            advanceUntil("定位完成") { host.finished == 1 }
            assertEquals(markerY("固定视口"), markerY(host.targetTag), 1f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(host.targetTag).assertIsDisplayed()
        compose.onNodeWithText("今").assertDoesNotExist()
    }

    @Test
    fun repeatedTodayClickWhilePreparingSharesOneRequest() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = 1)
        mount(host)
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            val original = host.request
            compose.onNodeWithText("今").performClick()
            advanceUntil("再次点击已消费") { host.jump == null }
            assertTrue(host.request === original)
            assertEquals(0, host.finished)
            host.gate.complete(Unit)
            advanceUntil("一次跳转结束") { host.finished == 1 }
            assertEquals(1, host.commits)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(host.targetTag).assertIsDisplayed()
    }

    @Test
    fun interruptedExitRestoresLayerFromCurrentOffset() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = -1)
        mount(host)
        val origin = markerY("列表")
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            host.gate.complete(Unit)
            advanceUntil("列表移出") { markerY("列表") > origin + 8f }
            val before = markerY("列表")
            // 只注入越过触摸阈值的一步，长 swipe 会推进测试时钟，错过接管帧。
            compose.onNodeWithTag("固定视口").performTouchInput {
                down(center)
                moveTo(center.copy(y = height * 0.25f), delayMillis = 1)
                up()
            }
            compose.mainClock.advanceTimeByFrame()
            val after = markerY("列表")
            assertTrue("接管时应保留当前位移，接管前 $before，接管后 $after", after > origin && after <= before + 1f)
            compose.mainClock.advanceTimeBy(160)
            assertEquals(origin, markerY("列表"), 1f)
            assertEquals(0, host.commits)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun dragOnCommitFrameHandsOffToDestinationOnce() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = -1)
        mount(host)
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            host.gate.complete(Unit)
            advanceUntil("透明交接") { host.commits == 1 }
            drag()
            advanceUntil("完成交接") { host.finished == 1 }
            assertEquals(host.destination.window(), compose.runOnUiThread { host.state.window() })

            val firstReading = compose.runOnUiThread { host.state.selectedDate }
            drag()
            advanceUntil("目标窗口继续回报阅读日期") { host.state.selectedDate > firstReading }
            compose.mainClock.advanceTimeBy(400)
            assertTrue(compose.runOnUiThread { host.state.selectedDate } > firstReading)
            assertEquals(1, host.commits)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun shortDestinationSettlesWhenTodayIsVisibleBelowTheTop() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = 1, shortDestination = true)
        mount(host)
        compose.onNodeWithText("今").performClick()
        host.gate.complete(Unit)
        compose.onNodeWithTag(host.targetTag).assertIsDisplayed()
        compose.onNodeWithText("今").assertDoesNotExist()
        assertTrue(markerY(host.targetTag) > markerY("固定视口") + 1f)
        assertTrue(compose.runOnIdle { host.state.selectedDate } < host.today)
    }

    @Test
    fun prependingEarlierDatesKeepsTheMeasuredReadingKey() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 7, direction = -1)
        mount(host)
        val marker = markerY(host.departureTag)
        compose.runOnIdle {
            val earlier = host.state.windowStart.minusDays(4)
            host.state = host.state.copy(
                windowStart = earlier,
                agendaStart = earlier,
                read = testAgenda((0L..3L).map { scheduled(earlier.plusDays(it), 9) } + host.state.read.occurrences.items),
            )
        }
        assertEquals(marker, markerY(host.departureTag), 1f)
        assertEquals(host.departure, compose.runOnIdle { host.state.selectedDate })
    }

    @Test
    fun leavingListCancelsPreparationBeforeLateDataArrives() {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = 1)
        mount(host)
        val initial = compose.runOnIdle { host.state }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            compose.runOnUiThread { host.showList = false }
            advanceUntil("销毁列表请求") { host.finished == 1 }
            host.gate.complete(Unit)
            compose.mainClock.advanceTimeBy(400)
            assertEquals(0, host.commits)
            assertEquals(initial, compose.runOnUiThread { host.state })
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText("周视图").assertIsDisplayed()
    }

    private enum class InterruptAt { WAITING, EXIT, ENTER }

    private fun checkMotion(distance: Int, direction: Int, today: LocalDate = LocalDate.of(2026, 11, 30)) {
        val host = Host(today, distance, direction)
        mount(host)
        val start = markerY(host.departureTag)
        val fab = markerY("固定新建按钮")
        val viewport = markerY("固定视口")
        val departure = compose.runOnIdle { host.state }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            val request = checkNotNull(host.request)
            assertEquals(direction, request.direction)
            assertEquals(departure.window(), request.departureWindow)
            val range = checkNotNull(request.visible)
            assertTrue(host.departure in range)
            assertFalse(today in range)
            assertEquals(distance < 100, today in departure.window())
            if (distance < 100) {
                // 同一窗口内用真实投影计数，包含空日提示插入后可能变化的索引。
                val projected = host.projected(departure, today)
                val gap = abs(targetIndex(projected, today) - targetIndex(projected, host.departure))
                assertTrue("日期组间隔 $gap 项", if (distance == 1) gap in 1..8 else gap > 8)
            } else {
                val originalPixels = viewportImage()
                repeat(4) { compose.mainClock.advanceTimeByFrame() }
                assertEquals(start, markerY(host.departureTag), 1f)
                assertEquals(departure, compose.runOnUiThread { host.state })
                val waitingPixels = viewportImage()
                assertTrue("准备期间保留原清单像素", originalPixels.contentEquals(waitingPixels))
                host.gate.complete(Unit)
            }

            val exitFirst = advanceUntil("出发组头开始移出") {
                yOrNull(host.departureTag)?.let { (it - start) * -direction > 1f } == true
            }.let { markerY(host.departureTag) }
            compose.mainClock.advanceTimeByFrame()
            val exitSecond = markerY(host.departureTag)
            assertTravel(exitFirst, exitSecond, direction)

            advanceUntil("完全透明时提交") { host.commits == 1 }
            val pixels = viewportImage()
            assertTrue("透明交接应只露出视口底色", pixels.all { it == pixels.first() })

            advanceUntil("目标日进入视口") { yOrNull(host.targetTag) != null }
            val enterFirst = markerY(host.targetTag)
            val enterSecond = advanceUntil("目标日继续移入") {
                yOrNull(host.targetTag)?.let { (it - enterFirst) * -direction > 1f } == true
            }.let { markerY(host.targetTag) }
            assertTravel(enterFirst, enterSecond, direction)
            advanceUntil("回今落稳") { host.finished == 1 }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(host.targetTag).assertIsDisplayed()
        if (host.hint) compose.onNodeWithText("当日暂无日程", substring = true).assertIsDisplayed()
        compose.onNodeWithText("今").assertDoesNotExist()
        assertEquals(viewport, markerY("固定视口"), 1f)
        assertEquals(fab, markerY("固定新建按钮"), 1f)
        assertEquals(today, compose.runOnIdle { host.state.selectedDate })
    }

    private fun checkInterruption(at: InterruptAt) {
        val host = Host(LocalDate.of(2026, 11, 30), distance = 100, direction = -1)
        mount(host)
        val departureY = markerY(host.departureTag)
        val original = compose.runOnIdle { host.state }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("今").performClick()
            advanceUntil("准备请求") { host.request != null }
            if (at != InterruptAt.WAITING) host.gate.complete(Unit)
            when (at) {
                InterruptAt.WAITING -> assertEquals(0, host.commits)
                InterruptAt.EXIT -> advanceUntil("出口发生实际位移") { (yOrNull(host.departureTag) ?: departureY) > departureY + 1f }
                InterruptAt.ENTER -> {
                    advanceUntil("目标日已布局") { yOrNull(host.targetTag) != null }
                    val targetY = markerY(host.targetTag)
                    advanceUntil("入口发生实际位移") { (yOrNull(host.targetTag) ?: targetY) > targetY + 1f }
                }
            }

            drag()
            advanceUntil("手势接管后恢复日期回报") {
                host.finished >= 1 && host.state.selectedDate > (if (at == InterruptAt.ENTER) host.today else host.departure)
            }
            val firstReading = compose.runOnUiThread { host.state.selectedDate }
            drag()
            advanceUntil("继续阅读时选中日随视口移动") { host.state.selectedDate > firstReading }
            host.gate.complete(Unit)
            // 推完两个动画段，验证晚到的数据不会改变当前阅读窗口或自动跳回。
            compose.mainClock.advanceTimeBy(400)
            val after = compose.runOnUiThread { host.state }
            assertTrue(after.selectedDate > firstReading)
            assertEquals(if (at == InterruptAt.ENTER) 1 else 0, host.commits)
            assertEquals(if (at == InterruptAt.ENTER) host.today else host.departure, after.agendaTarget)
            assertEquals(if (at == InterruptAt.ENTER) host.destination.window() else original.window(), after.window())

            compose.onNodeWithText("今").assertIsDisplayed().performClick()
            advanceUntil("可再次点击并落位") { host.commits == (if (at == InterruptAt.ENTER) 2 else 1) && host.finished >= 2 }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(host.targetTag).assertIsDisplayed()
        compose.onNodeWithText("今").assertDoesNotExist()
    }

    private fun mount(host: Host) {
        compose.setContent {
            val density = LocalDensity.current
            val fontScale = if (host.hint) 1.4f else 1f
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                CalWidgetTheme(darkTheme = host.hint) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(host.viewportHeight).testTag("固定视口")) {
                            if (host.showList) {
                                AgendaList(host.state, zone, host.today, host.jump, { host.jump = null }, host.callbacks)
                            } else {
                                Text("周视图")
                            }
                        }
                        Row {
                            Box(Modifier.testTag("固定新建按钮")) { Text("新建日程") }
                            if (host.today !in host.visible) Button({ host.jump = host.today }) { Text("今") }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag(host.departureTag).assertIsDisplayed()
        compose.onNodeWithText("今").assertIsDisplayed()
    }

    private fun drag() {
        compose.onNodeWithTag("固定视口").performTouchInput {
            // 从内容图层内部起手，避开平移时最多露出 12% 的视口底色。
            swipeUp(startY = bottom - height * 0.20f, endY = top + height * 0.04f, durationMillis = 320)
        }
    }

    private fun markerY(tag: String) = checkNotNull(yOrNull(tag)) { "未测量到 $tag" }

    private fun yOrNull(tag: String): Float? = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .singleOrNull()?.positionInRoot?.y

    private fun assertTravel(first: Float, second: Float, direction: Int) {
        assertTrue("Y 从 $first 到 $second，预期方向 ${-direction}", (second - first) * -direction > 1f)
    }

    private fun advanceUntil(description: String, condition: () -> Boolean) {
        repeat(40) {
            compose.mainClock.advanceTimeByFrame()
            if (condition()) return
        }
        throw AssertionError("逐帧等待超时：$description")
    }

    private fun viewportImage(): IntArray {
        val pixels = compose.onNodeWithTag("固定视口").captureToImage().toPixelMap()
        return IntArray(pixels.width * pixels.height) { index ->
            val color = pixels[index % pixels.width, index / pixels.width]
            color.hashCode()
        }
    }

    private class Host(val today: LocalDate, distance: Int, direction: Int, shortDestination: Boolean = false) {
        val viewportHeight = if (shortDestination) 320.dp else 224.dp
        val departure = today.minusDays(distance.toLong() * direction)
        val departureTag = "列表日期-$departure"
        val hint = distance == 100 && direction == -1
        val targetTag = if (hint) "列表提示-$today" else "列表日期-$today"
        private val crossWindow = distance == 100

        var showList by mutableStateOf(true)
        var state by mutableStateOf(loaded(departure, includeHint = false, dense = distance == 1))
        val destination = when {
            shortDestination -> loaded(today, includeHint = false).copy(read = testAgenda((-3L..0L).map { scheduled(today.plusDays(it), 9) }))
            crossWindow -> loaded(today, includeHint = hint)
            else -> state.jumpToDate(today)
        }
        var visible by mutableStateOf<ClosedRange<LocalDate>>(departure..departure)
        var jump by mutableStateOf<LocalDate?>(null)
        var request by mutableStateOf<AgendaJumpRequest?>(null)
        var commits by mutableStateOf(0)
        var finished by mutableStateOf(0)
        val gate = CompletableDeferred<Unit>()

        val callbacks = AgendaCallbacks(
            onOpenDetail = { },
            onVisibleRange = { first, last ->
                visible = first..last
                state = state.agendaShowing(first)
            },
            onReachEdge = { _, _ -> error("测试固定窗口") },
            prepareJump = { request ->
                this.request = request
                if (crossWindow) gate.await()
                PreparedAgendaJump(
                    request, PagerIdentity(CalendarViewMode.LIST, state.weekStart, 0),
                    AgendaDataRevision(0, 0), destination.window(), destination.read, zone,
                )
            },
            commitJump = {
                commits++
                state = destination.copy(agendaPlacementRevision = commits.toLong())
                commits.toLong()
            },
            finishJump = { finished++ },
        )

        fun projected(state: CalendarUiState, target: LocalDate) = agendaItems(
            agendaGroups(CalendarProjection.dayEntries(state.read, DateRange(state.windowStart, state.windowEnd.plusDays(1)), zone)),
            target, state.agendaStartReached, state.agendaEndReached, state.window(),
        )
    }

    private companion object {
        val zone: ZoneId = ZoneId.of("Asia/Shanghai")

        fun CalendarUiState.window() = DateWindow(windowStart, windowEnd)

        fun loaded(date: LocalDate, includeHint: Boolean, dense: Boolean = false): CalendarUiState {
            val state = CalendarUiState(showLunar = false).anchoredOn(CalendarViewMode.LIST, date)
            val daily = (-10L..14L).filterNot { includeHint && it == 0L }.map { scheduled(date.plusDays(it), 9) }
            val busy = if (dense) (10..13).map { scheduled(date, it) } else emptyList()
            return state.copy(
                read = testAgenda(daily + busy),
                zone = zone,
                windowStart = state.agendaStart,
                windowEnd = state.agendaEnd,
                agendaStartReached = true,
                agendaEndReached = true,
            )
        }

        fun scheduled(date: LocalDate, hour: Int): ResolvedOccurrence {
            val id = "$date-$hour"
            val start = date.atTime(hour, 0).atZone(zone).toInstant()
            val end = start.plusSeconds(3600)
            val event = Event(
                id = id, calendarId = "cal", uid = id, remoteHref = null, etag = null, icalendarData = "", summary = id,
                description = null, location = null, isAllDay = false, startEpochMs = start.toEpochMilli(),
                endEpochMs = end.toEpochMilli(), allDayStartDate = null, allDayEndDateExcl = null, timezoneId = null,
                isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
                conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
                deletedAtMs = null, createdAtMs = 0, updatedAtMs = 0,
            )
            return timedOccurrence(event, start, end)
        }
    }
}
