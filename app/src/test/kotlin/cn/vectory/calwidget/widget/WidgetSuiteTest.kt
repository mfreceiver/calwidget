package cn.vectory.calwidget.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class WidgetSuiteTest {

    @Test
    fun stableRowIds_isDeterministicAndResolvesCollisions() {
        val ids = StableRowIds()
        val keys = listOf("hdr:overdue", "ev:123", "td:123", "td:456")
        ids.ensure(keys)
        val firstPass = keys.map { ids.idFor(it) }
        // 再次查询顺序颠倒仍返回完全相同的稳定 ID
        val secondPass = keys.reversed().map { ids.idFor(it) }.reversed()
        assertEquals(firstPass, secondPass)
        assertEquals(keys.size, firstPass.toSet().size)
        assertTrue(firstPass.all { it >= 0L })

        // 强制哈希碰撞：三个键都哈希到同一槽位，仍必须分配互不相同的非负 ID
        val colliding = StableRowIds(hash = { 42L })
        val c1 = colliding.idFor("ev:same")
        val c2 = colliding.idFor("td:same")
        val c3 = colliding.idFor("hdr:same")
        assertEquals(3, setOf(c1, c2, c3).size)
        assertTrue(listOf(c1, c2, c3).all { it >= 0L })
        assertEquals(c1, colliding.idFor("ev:same"))
        assertEquals(c2, colliding.idFor("td:same"))

        colliding.clear()
        // 清空后重新从首槽位分配
        assertEquals(42L, colliding.idFor("td:same"))
    }

    @Test
    fun stableRowIds_isolatesEventTodoAndHeaderNamespaces() {
        val ids = StableRowIds()
        val evId = ids.idFor("ev:abc-1")
        val tdId = ids.idFor("td:abc-1")
        val hdrId = ids.idFor("hdr:abc-1")
        assertNotEquals(evId, tdId)
        assertNotEquals(evId, hdrId)
        assertNotEquals(tdId, hdrId)
    }

    @Test
    fun widgetAddRequestCode_isDistinctPerWidgetIdAndMode() {
        val modes = listOf("event", "todo", "switchable")
        val widgetIds = listOf(1, 2, 10, 101, 202)
        val codes = mutableSetOf<Int>()
        val uris = mutableSetOf<String>()

        for (id in widgetIds) {
            for (mode in modes) {
                val code = widgetAddRequestCode(id, mode)
                assertTrue("requestCode 应为正整数: $code", code > 0)
                // 确定性
                assertEquals(code, widgetAddRequestCode(id, mode))
                codes += code
                uris += widgetAddDataString(id, mode)
            }
        }
        val expectedCount = widgetIds.size * modes.size
        assertEquals(expectedCount, codes.size)
        assertEquals(expectedCount, uris.size)
    }

    @Test
    fun computeNextRerenderInstant_picksEarliestValidCandidate() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDate.of(2026, 4, 10).atTime(10, 0).atZone(zone).toInstant()
        val midnight = LocalDate.of(2026, 4, 11).atStartOfDay(zone).toInstant()
        val eventEndSoon = LocalDate.of(2026, 4, 10).atTime(11, 30).atZone(zone).toInstant()
        val todoOverdueSooner = LocalDate.of(2026, 4, 10).atTime(10, 45).atZone(zone).toInstant()
        val tomorrowNoon = LocalDate.of(2026, 4, 11).atTime(12, 0).atZone(zone).toInstant()
        val pastInstant = LocalDate.of(2026, 4, 10).atTime(9, 0).atZone(zone).toInstant()

        // 日程结束最早
        assertEquals(eventEndSoon, computeNextRerenderInstant(now, zone, eventEndSoon, tomorrowNoon))
        // 仅待办挂件（无日程）时，待办跨入逾期时刻最早
        assertEquals(todoOverdueSooner, computeNextRerenderInstant(now, zone, null, todoOverdueSooner))
        // 二者皆有且待办更早
        assertEquals(todoOverdueSooner, computeNextRerenderInstant(now, zone, eventEndSoon, todoOverdueSooner))
        // 都在次日午夜之后 → 取午夜
        assertEquals(midnight, computeNextRerenderInstant(now, zone, tomorrowNoon, tomorrowNoon.plusSeconds(60)))
        // 均为空 → 取午夜
        assertEquals(midnight, computeNextRerenderInstant(now, zone, null, null))
        // 忽略已经过去或等于 now 的时刻
        assertEquals(midnight, computeNextRerenderInstant(now, zone, pastInstant, now))
    }

    @Test
    fun switchableQuickCreateDraft_sharesTitleAndIsolatesModeDrafts() {
        val customDate = LocalDate.of(2026, 5, 20)
        var draft = SwitchableQuickCreateDraft(
            activeMode = QuickCreateMode.EVENT,
            isSwitchable = true,
            sharedTitle = "季度复盘",
            eventCalendarId = "cal-work",
        )
        draft = draft.updateTodoDraft {
            it.copy(
                duePreset = TodoDuePreset.CUSTOM,
                customDate = customDate,
                priority = TodoQuickPriority.HIGH,
                calendarId = "cal-tasks",
            )
        }

        // 日程 → 待办：携带编辑中的最新标题
        draft = draft.switchTo(QuickCreateMode.TODO, currentModeTitle = "季度复盘与行动项")
        assertEquals(QuickCreateMode.TODO, draft.activeMode)
        assertEquals("季度复盘与行动项", draft.sharedTitle)
        assertEquals("cal-work", draft.eventCalendarId)
        assertEquals("cal-tasks", draft.todoDraft.calendarId)
        assertEquals(TodoDuePreset.CUSTOM, draft.todoDraft.duePreset)
        assertEquals(customDate, draft.todoDraft.customDate)
        assertEquals(TodoQuickPriority.HIGH, draft.todoDraft.priority)

        // 待办 → 日程：再次同步标题，同时待办草稿完整保留
        draft = draft.switchTo(QuickCreateMode.EVENT, currentModeTitle = "季度复盘与行动项（最终）")
        assertEquals(QuickCreateMode.EVENT, draft.activeMode)
        assertEquals("季度复盘与行动项（最终）", draft.sharedTitle)
        assertEquals("cal-work", draft.eventCalendarId)
        assertEquals("cal-tasks", draft.todoDraft.calendarId)
        assertEquals(TodoDuePreset.CUSTOM, draft.todoDraft.duePreset)
        assertEquals(customDate, draft.todoDraft.customDate)
        assertEquals(TodoQuickPriority.HIGH, draft.todoDraft.priority)

        // 旋转持久化往返无损
        val restored = SwitchableQuickCreateDraft.fromPersistence(draft.snapshotForPersistence())
        assertEquals(draft, restored)

        // 预设截止日期解析
        val today = LocalDate.of(2026, 4, 10)
        assertEquals(null, TodoQuickDraft(duePreset = TodoDuePreset.NONE).resolveDueDate(today))
        assertEquals(today, TodoQuickDraft(duePreset = TodoDuePreset.TODAY).resolveDueDate(today))
        assertEquals(today.plusDays(1), TodoQuickDraft(duePreset = TodoDuePreset.TOMORROW).resolveDueDate(today))
        assertEquals(customDate, TodoQuickDraft(duePreset = TodoDuePreset.CUSTOM, customDate = customDate).resolveDueDate(today))
    }

    @Test
    fun fusionRouter_validatesEventTokenAndTodoIdContract() {
        assertEquals(
            null,
            cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.decode("not-a-valid-token"),
        )
        val sampleId = cn.vectory.calwidget.core.series.OccurrenceId.Single(
            cn.vectory.calwidget.core.series.SeriesKey("cal-1", "uid-1"),
        )
        val encoded = cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.encode(sampleId)
        assertEquals(sampleId, cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec.decode(encoded))
    }
}
