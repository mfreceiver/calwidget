package cn.vectory.calwidget.data.settings

import androidx.datastore.preferences.core.mutablePreferencesOf
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncSeverity
import cn.vectory.calwidget.core.sync.SyncSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun `诊断编码合并和限制条数且忽略敏感错误文本`() {
        val prefs = mutablePreferencesOf()
        val secret = "password=private Authorization: Basic test https://user:pass@host.invalid/?token=abc SUMMARY:事件"
        val repeated = SyncIssue(SyncPhase.PULL, SyncIssueKind.SERVER, httpStatus = 503)
        val report = SyncReport(
            errors = listOf(secret),
            issues = listOf(repeated, repeated.copy(count = 3)) +
                SyncIssueKind.entries.map { SyncIssue(SyncPhase.PUSH, it) },
        )
        SettingsCodec.encodeSync(prefs, 1000, SyncSource.HOURLY, report)
        val diag = SettingsCodec.decodeSync(prefs)
        assertEquals(1000L, diag.attemptMs)
        assertNull(diag.successMs)
        assertEquals(SyncSource.HOURLY, diag.source)
        assertEquals(5, diag.issues.size)
        assertTrue(diag.requiresCredentials)
        assertEquals(repeated.copy(count = 4), diag.issues.first { it.kind == SyncIssueKind.SERVER && it.phase == SyncPhase.PULL })
        assertFalse(prefs.asMap().values.joinToString().contains("token="))
        assertTrue(prefs[SettingsCodec.KEY_LAST_SYNC_PROBLEMS] == true)
    }

    @Test
    fun `旧结果兼容与成功覆盖失败`() {
        val prefs = mutablePreferencesOf(SettingsCodec.KEY_LAST_SYNC_MS to 100L, SettingsCodec.KEY_LAST_SYNC_PROBLEMS to true)
        assertTrue(SettingsCodec.decodeSync(prefs).legacyFailure)
        assertNull(SettingsCodec.decodeSync(prefs).successMs)
        val notice = SyncIssue(SyncPhase.DISCOVERY, SyncIssueKind.DISCOVERY_PATH, SyncSeverity.NOTICE)
        SettingsCodec.encodeSync(prefs, 200L, SyncSource.FOREGROUND, SyncReport(issues = listOf(notice)))
        val success = SettingsCodec.decodeSync(prefs)
        assertEquals(200L, success.successMs)
        assertEquals(listOf(notice), success.issues)
        assertFalse(success.hasProblems)
        assertFalse(success.legacyFailure)
        SettingsCodec.clearSync(prefs, keepSuccess = true)
        assertEquals(200L, SettingsCodec.decodeSync(prefs).successMs)
        assertNull(SettingsCodec.decodeSync(prefs).attemptMs)
        assertTrue(SettingsCodec.decodeSync(prefs).issues.isEmpty())
        SettingsCodec.clearSync(prefs)
        assertEquals(SyncDiagnostics(), SettingsCodec.decodeSync(prefs))
    }
}
