package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.ReminderSpec
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalTime

class ReminderChoicesTest {

    @Test
    fun `定时提醒档位与 docs REQUIREMENTS §7 一致`() {
        assertEquals(listOf(null, 0, 5, 10, 15, 30, 60), ReminderChoices.TIMED.map { it.minutes })
        assertEquals("不提醒", ReminderChoices.timedLabel(null))
        assertEquals("准时", ReminderChoices.timedLabel(0))
        assertEquals("提前 15 分钟", ReminderChoices.timedLabel(15))
    }

    @Test
    fun `全天提醒档位与 docs REQUIREMENTS §7 一致`() {
        assertEquals(
            listOf(null, ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0))),
            ReminderChoices.ALL_DAY.map { it.spec },
        )
        assertEquals("不提醒", ReminderChoices.allDayLabel(null))
        assertEquals("当天 09:00", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))))
        assertEquals("前一天 21:00", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0))))
    }

    @Test
    fun `预设之外的值也能生成文案`() {
        assertEquals("提前 20 分钟", ReminderChoices.timedLabel(20))
        assertEquals("前一天 20:30", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(-1, LocalTime.of(20, 30))))
        assertEquals("当天 08:00", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(0, LocalTime.of(8, 0))))
        assertEquals("后2 天 09:00", ReminderChoices.allDayLabel(ReminderSpec.AllDayAt(2, LocalTime.of(9, 0))))
        assertEquals("提前 30 分钟", ReminderChoices.allDayLabel(ReminderSpec.BeforeStart(30)))
    }
}
