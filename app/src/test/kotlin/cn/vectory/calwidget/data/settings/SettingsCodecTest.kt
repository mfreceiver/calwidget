package cn.vectory.calwidget.data.settings

import androidx.datastore.preferences.core.mutablePreferencesOf
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalTime

class SettingsCodecTest {
    @Test
    fun `空偏好解码为默认设置`() {
        assertEquals(AppSettings.DEFAULT, SettingsCodec.decode(mutablePreferencesOf()))
    }

    @Test
    fun `全部字段往返一致`() {
        val settings = AppSettings(
            defaultCalendarId = "cal-1",
            defaultDuration = QuickDurationOption.MIN_45,
            defaultAllDayDuration = AllDayDurationOption.DAY_3,
            timedReminderMinutes = 30,
            allDayReminder = ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)),
            showLunar = false,
            weekStart = WeekStart.SUNDAY,
            themeMode = ThemeMode.DARK,
            dynamicColor = true,
        )
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, settings)
        assertEquals(settings, SettingsCodec.decode(prefs))
    }

    @Test
    fun `不提醒与未选默认日历编码为缺省`() {
        val prefs = mutablePreferencesOf()
        SettingsCodec.encode(prefs, AppSettings(timedReminderMinutes = null, allDayReminder = null))
        val decoded = SettingsCodec.decode(prefs)
        assertNull(decoded.timedReminderMinutes)
        assertNull(decoded.allDayReminder)
        assertNull(decoded.defaultCalendarId)
    }

    @Test
    fun `非法取值回落默认`() {
        assertEquals(null, SettingsCodec.decodeTimedReminder("garbage"))
        assertEquals(0, SettingsCodec.decodeTimedReminder("on_time"))
        assertEquals(60, SettingsCodec.decodeTimedReminder("minutes:60"))
        assertEquals(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), SettingsCodec.decodeAllDayReminder("same_day_0900"))
        assertNull(SettingsCodec.decodeAllDayReminder("custom:x:y"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorageKey("nope"))
        assertEquals(WeekStart.MONDAY, WeekStart.fromStorageKey(null))
    }
}
