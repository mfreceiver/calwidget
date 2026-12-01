package cn.vectory.calwidget.ui.calendar

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.sync.SyncRunState
import cn.vectory.calwidget.data.settings.SyncDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@OptIn(ExperimentalCoroutinesApi::class)
class YearPickerTest {
    @Test
    fun allTwelveMonthsShowGregorianLengthsAndPartialBoundsDisableOnlyOutsideMonths() {
        for ((year, february) in listOf(2024 to 29, 2026 to 28, 2028 to 29)) {
            val months = yearMonths(year, pageableMonths)
            assertEquals((1..12).toList(), months.map { it.month.monthValue })
            assertEquals(february, months[1].days)
            assertEquals(30, months[3].days)
            assertEquals(31, months[11].days)
            assertTrue(months.all { it.enabled })
        }
        val bounds = YearMonth.of(2028, 3)..YearMonth.of(2029, 2)
        assertEquals((3..12).toList(), yearMonths(2028, bounds).filter { it.enabled }.map { it.month.monthValue })
        assertEquals(listOf(1, 2), yearMonths(2029, bounds).filter { it.enabled }.map { it.month.monthValue })
    }

    @Test
    fun allModesCanDismissToTheirOriginalPositionOrSelectTheFirstDayOfAMonth() {
        val originalDate = LocalDate.of(2026, 12, 31)
        for (mode in CalendarViewMode.entries) {
            val original = initialCalendarState(originalDate).anchoredOn(mode, originalDate)
            val open = original.openingYearPicker()
            val session = open.pagerGeneration
            assertFalse(open.acceptsCallbacksFrom(original.pagerIdentity()))
            assertEquals(original.copy(pagerGeneration = session), open.dismissingYearPicker(session))

            val leapFebruary = YearMonth.of(2028, 2)
            assertSame(open, open.selectingYearMonth(session, leapFebruary))
            val settled = open.settlingYear(session, leapFebruary.year)
            val selected = settled.selectingYearMonth(session, leapFebruary)
            assertNull(selected.yearPickerYear)
            assertEquals(CalendarViewMode.MONTH, selected.mode)
            assertEquals(leapFebruary.atDay(1), selected.anchorDate)
            assertEquals(leapFebruary.atDay(1), selected.selectedDate)
            assertEquals(original.positionGeneration + 1, selected.positionGeneration)
            assertSame(selected, selected.selectingYearMonth(session, leapFebruary))
        }
    }

    @Test
    fun onlyReturningFromYearPickerReusesListScrollInsteadOfRelocatingToAgendaTarget() {
        val target = LocalDate.of(2026, 12, 1)
        val readingDate = target.plusDays(21)
        val list = initialCalendarState(target).anchoredOn(CalendarViewMode.LIST, target).agendaShowing(readingDate)
        val opened = list.openingYearPicker()
        val returned = opened.dismissingYearPicker(opened.pagerGeneration)

        assertEquals(readingDate, returned.anchorDate)
        assertEquals(target, returned.agendaTarget)
        assertTrue(returned.restoresAgendaPosition(list.positionGeneration))
        assertNull(agendaEnterJump(returned.agendaTarget, returned.restoresAgendaPosition(list.positionGeneration)))
        assertEquals(target, agendaEnterJump(returned.agendaTarget, returned.restoresAgendaPosition(null))?.date)
        val switched = returned.switchedTo(CalendarViewMode.MONTH).switchedTo(CalendarViewMode.LIST)
        assertFalse(switched.restoresAgendaPosition(list.positionGeneration))
        assertEquals(readingDate, agendaEnterJump(switched.agendaTarget, switched.restoresAgendaPosition(list.positionGeneration))?.date)
    }

    @Test
    fun pagingResumeClockSettingsAndSyncIssueNoReadsUntilSelectingTheTargetMonth() = withCalendar { fixture ->
        val vm = fixture.vm
        val before = vm.state.value
        val readCount = fixture.seriesReads.size
        val outboxCount = fixture.outboxReads
        val eventCount = fixture.eventReads
        assertTrue(vm.openYearPicker())
        val session = vm.state.value.pagerGeneration

        for (year in 2030..2039) {
            vm.settleYearPicker(session, year)
            runCurrent()
        }
        val saved = fixture.savedState.get<LongArray>(CALENDAR_POSITION_KEY)
        assertEquals(2039, before.restoringCalendarPosition(saved).yearPickerYear)
        fixture.invalidate(this)
        runCurrent()
        vm.onPageSettled(before.pagerIdentity(), LocalDate.of(2031, 1, 1))
        vm.extendAgenda(before.pagerIdentity(), towardPast = true, towardFuture = true)
        assertEquals(2039, vm.state.value.yearPickerYear)
        assertEquals(readCount, fixture.seriesReads.size)
        assertEquals(outboxCount, fixture.outboxReads)
        assertEquals(eventCount, fixture.eventReads)

        val target = YearMonth.of(2039, 2)
        vm.selectYearMonth(session, target)
        vm.selectYearMonth(session, target)
        runCurrent()
        val month = vm.state.value
        val grid = monthGridRange(target.atDay(1), month.weekStartDay())
        assertNull(month.yearPickerYear)
        assertEquals(target.atDay(1), month.anchorDate)
        assertEquals(listOf(DateWindow(grid.start, grid.endInclusive)), fixture.seriesReads.drop(readCount))
        assertEquals(outboxCount + 1, fixture.outboxReads)
        assertEquals(eventCount + 1, fixture.eventReads)
    }

    @Test
    fun backReusesAValidReadOrCoalescesInvalidationsAndRejectsAnOldSession() = withCalendar { fixture ->
        val vm = fixture.vm
        val original = vm.state.value
        val readCount = fixture.seriesReads.size
        val countReads = fixture.outboxReads
        vm.openYearPicker()
        val firstSession = vm.state.value.pagerGeneration
        vm.dismissYearPicker(firstSession)
        runCurrent()
        assertEquals(readCount, fixture.seriesReads.size)
        assertEquals(countReads, fixture.outboxReads)

        vm.openYearPicker()
        val session = vm.state.value.pagerGeneration
        vm.settleYearPicker(firstSession, 2036)
        vm.dismissYearPicker(firstSession)
        vm.selectYearMonth(firstSession, YearMonth.of(original.anchorDate.year, 3))
        assertEquals(original.anchorDate.year, vm.state.value.yearPickerYear)
        fixture.invalidate(this)
        runCurrent()
        vm.refresh()
        vm.dismissYearPicker(session)
        vm.dismissYearPicker(session)
        runCurrent()

        assertEquals(readCount + 1, fixture.seriesReads.size)
        assertEquals(countReads + 1, fixture.outboxReads)
        assertNull(vm.state.value.yearPickerYear)
        assertEquals(original.anchorDate, vm.state.value.anchorDate)
        assertEquals(original.selectedDate, vm.state.value.selectedDate)
        assertFalse(vm.state.value.acceptsCallbacksFrom(original.pagerIdentity()))
    }

    @Test
    fun restoredSessionClampsYearAndDefersInitialReadsWhileRetainingListWindow() {
        val date = LocalDate.of(2033, 10, 15)
        val list = initialCalendarState(date, WeekStart.SUNDAY).anchoredOn(CalendarViewMode.LIST, date)
        val extended = checkNotNull(list.agendaExtended(towardPast = true, towardFuture = false)).agendaShowing(date.plusDays(5))
        val opened = extended.openingYearPicker()
        val saved = opened.savedCalendarPosition().also { it[it.lastIndex] = 2064 }
        withCalendar(SavedStateHandle(mapOf(CALENDAR_POSITION_KEY to saved))) { fixture ->
            val vm = fixture.vm
            val restored = vm.state.value
            assertEquals(2063, restored.yearPickerYear)
            assertEquals(CalendarViewMode.LIST, restored.mode)
            assertEquals(extended.anchorDate, restored.anchorDate)
            assertEquals(extended.selectedDate, restored.selectedDate)
            assertEquals(extended.agendaStart, restored.agendaStart)
            assertEquals(extended.agendaEnd, restored.agendaEnd)
            assertEquals(extended.agendaTarget, restored.agendaTarget)
            assertTrue(fixture.seriesReads.isEmpty())
            assertEquals(0, fixture.outboxReads)
            assertEquals(0, fixture.eventReads)
            vm.dismissYearPicker(restored.pagerGeneration)
            runCurrent()
            assertEquals(listOf(DateWindow(extended.agendaStart, extended.agendaEnd)), fixture.seriesReads)
            assertEquals(1, fixture.outboxReads)
            assertEquals(1, fixture.eventReads)
        }
    }

    @Test
    fun openingCancelsPendingQueryAndRejectsOldAgendaPrepareAndCommit() = withCalendar { fixture ->
        val vm = fixture.vm
        vm.showDate(LocalDate.of(2026, 12, 1))
        vm.setMode(CalendarViewMode.LIST)
        runCurrent()
        val initial = vm.state.value
        val jump = AgendaJumpRequest(initial.agendaEnd.plusDays(5), AgendaJumpSource.ACTIVE)
        val prepared = checkNotNull(vm.prepareAgendaJump(initial.pagerIdentity(), jump))
        vm.openYearPicker()
        assertNull(vm.commitAgendaJump(prepared))
        vm.dismissYearPicker(vm.state.value.pagerGeneration)
        val list = vm.state.value
        val oldPage = list.pagerIdentity()
        val oldRead = fixture.holdNextRead()
        val secondJump = AgendaJumpRequest(list.agendaEnd.plusDays(12), AgendaJumpSource.ACTIVE)
        val preparing = launch { vm.prepareAgendaJump(oldPage, secondJump) }
        runCurrent()
        assertFalse(preparing.isCompleted)
        val readingBefore = fixture.seriesReads.size
        vm.openYearPicker()
        val opened = vm.state.value
        assertNull(vm.prepareAgendaJump(oldPage, jump))
        oldRead().resume(Unit)
        runCurrent()
        assertTrue(preparing.isCancelled)
        assertEquals(readingBefore, fixture.seriesReads.size)
        assertEquals(list.anchorDate, vm.state.value.anchorDate)

        vm.settleYearPicker(opened.pagerGeneration, 2028)
        vm.selectYearMonth(opened.pagerGeneration, YearMonth.of(2028, 2))
        runCurrent()
        assertEquals(readingBefore + 1, fixture.seriesReads.size)
        assertEquals(LocalDate.of(2028, 2, 1), vm.state.value.anchorDate)
    }

    @Test
    fun lateReadAndCountResultsCannotReplaceTheSelectedMonthOrFreshCounts() = withCalendar { fixture ->
        val vm = fixture.vm
        val oldRead = fixture.holdNextRead()
        val oldCounts = fixture.holdNextCounts()
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.loading)

        vm.openYearPicker()
        val session = vm.state.value.pagerGeneration
        assertFalse(vm.state.value.loading)
        vm.settleYearPicker(session, 2028)
        vm.selectYearMonth(session, YearMonth.of(2028, 2))
        runCurrent()
        val month = vm.state.value
        val counts = vm.syncStatus.value
        oldRead().resume(Unit)
        oldCounts().resume(Unit)
        runCurrent()
        assertEquals(LocalDate.of(2028, 2, 1), month.anchorDate)
        assertSame(month, vm.state.value)
        assertEquals(counts, vm.syncStatus.value)
    }

    private fun CalendarUiState.pagerIdentity() = PagerIdentity(mode, weekStart, pagerGeneration)

    private fun withCalendar(
        savedState: SavedStateHandle = SavedStateHandle(),
        block: suspend TestScope.(CalendarFixture) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fixture = CalendarFixture(savedState)
        try {
            runCurrent()
            block(fixture)
        } finally {
            fixture.vm.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private class CalendarFixture(val savedState: SavedStateHandle) {
        private val settings = MutableStateFlow(AppSettings())
        private val diagnostics = MutableStateFlow(SyncDiagnostics())
        private val sync = MutableStateFlow(SyncRunState.IDLE)
        private val clock = MutableStateFlow(0L)
        private var zone = ZoneId.of("Asia/Taipei")
        val seriesReads = mutableListOf<DateWindow>()
        var outboxReads = 0
            private set
        var eventReads = 0
            private set
        private var pauseRead: (suspend () -> Unit)? = null
        private var pauseCounts: (suspend () -> Unit)? = null
        val vm = CalendarViewModel(
            settings, diagnostics, sync, clock, savedState,
            queryWindow = { window, _ ->
                seriesReads += window
                val pause = pauseRead
                pauseRead = null
                pause?.invoke()
                AgendaRead(emptyMap(), ExpansionResult(emptyList(), Completeness.Complete))
            },
            querySyncCounts = {
                val pending = ++outboxReads
                val conflicts = ++eventReads
                val pause = pauseCounts
                pauseCounts = null
                pause?.invoke()
                SyncCounts(pending, conflicts, null, false)
            },
            zoneProvider = { zone },
            manualSync = {},
        )

        fun invalidate(scope: TestScope) {
            vm.refresh()
            settings.value = settings.value.copy(weekStart = WeekStart.SUNDAY)
            zone = ZoneId.of("UTC")
            clock.value++
            diagnostics.value = SyncDiagnostics(successMs = 1)
            sync.value = SyncRunState.RESETTING
            scope.runCurrent()
            sync.value = SyncRunState.IDLE
        }

        fun holdNextRead(): () -> Continuation<Unit> {
            lateinit var continuation: Continuation<Unit>
            pauseRead = { suspendCoroutine { continuation = it } }
            return { continuation }
        }

        fun holdNextCounts(): () -> Continuation<Unit> {
            lateinit var continuation: Continuation<Unit>
            pauseCounts = { suspendCoroutine { continuation = it } }
            return { continuation }
        }
    }
}
