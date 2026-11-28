package cn.vectory.calwidget.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.WeekStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalTime

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "calwidget_settings")

/**
 * 设置持久化（Preferences DataStore）。编解码逻辑集中在 [SettingsCodec]（纯函数，JVM 可测）。
 * 最近一次同步状态（时间、是否成功）也存放于此，供顶部同步指示器冷启动展示。
 */
class SettingsRepository(context: Context) {
    // 只持有 applicationContext，避免 DataStore 单例持有 Activity/Service 上下文
    private val context: Context = context.applicationContext

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { SettingsCodec.decode(it) }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.settingsDataStore.edit { prefs -> SettingsCodec.encode(prefs, transform(SettingsCodec.decode(prefs))) }
    }

    /** 最近一次同步成功时间（epoch ms），从未同步为 null。 */
    val lastSyncAtMs: Flow<Long?> = context.settingsDataStore.data.map { it[SettingsCodec.KEY_LAST_SYNC_MS] }

    /** 最近一次同步是否存在错误/冲突。 */
    val lastSyncHadProblems: Flow<Boolean> = context.settingsDataStore.data.map { it[SettingsCodec.KEY_LAST_SYNC_PROBLEMS] ?: false }

    suspend fun recordSyncResult(atMs: Long, hadProblems: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[SettingsCodec.KEY_LAST_SYNC_MS] = atMs
            prefs[SettingsCodec.KEY_LAST_SYNC_PROBLEMS] = hadProblems
        }
    }
}

/** [AppSettings] ↔ Preferences 的纯编解码。 */
object SettingsCodec {
    private val KEY_DEFAULT_CALENDAR = stringPreferencesKey("default_calendar_id")
    private val KEY_DEFAULT_DURATION = stringPreferencesKey("default_duration")
    private val KEY_DEFAULT_ALLDAY_DURATION = stringPreferencesKey("default_all_day_duration")
    private val KEY_TIMED_REMINDER = stringPreferencesKey("timed_reminder")
    private val KEY_ALLDAY_REMINDER = stringPreferencesKey("all_day_reminder")
    private val KEY_SHOW_LUNAR = booleanPreferencesKey("show_lunar")
    private val KEY_WEEK_START = stringPreferencesKey("week_start")
    private val KEY_THEME = stringPreferencesKey("theme")
    private val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
    val KEY_LAST_SYNC_MS = longPreferencesKey("last_sync_ms")
    val KEY_LAST_SYNC_PROBLEMS = booleanPreferencesKey("last_sync_problems")

    fun decode(prefs: Preferences): AppSettings {
        val calendarId = prefs[KEY_DEFAULT_CALENDAR]?.takeIf { it.isNotBlank() }
        val duration = prefs[KEY_DEFAULT_DURATION]?.let { k -> QuickDurationOption.entries.firstOrNull { it.name == k } }
            ?: QuickDurationOption.HOUR_1
        val allDayDuration = prefs[KEY_DEFAULT_ALLDAY_DURATION]?.let { k -> AllDayDurationOption.entries.firstOrNull { it.name == k } }
            ?: AllDayDurationOption.DAY_1
        // 键缺失（首次启动）→ 默认提前 15 分钟；显式 "none" → 不提醒
        val timed = if (prefs.contains(KEY_TIMED_REMINDER)) prefs[KEY_TIMED_REMINDER]?.let(::decodeTimedReminder) else ReminderOptions.DEFAULT_TIMED_MINUTES
        val allDay = prefs[KEY_ALLDAY_REMINDER]?.let(::decodeAllDayReminder)
        return AppSettings(
            defaultCalendarId = calendarId,
            defaultDuration = duration,
            defaultAllDayDuration = allDayDuration,
            timedReminderMinutes = timed,
            allDayReminder = allDay,
            showLunar = prefs[KEY_SHOW_LUNAR] ?: true,
            weekStart = WeekStart.fromStorageKey(prefs[KEY_WEEK_START]),
            themeMode = ThemeMode.fromStorageKey(prefs[KEY_THEME]),
            dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: false,
        )
    }

    fun encode(prefs: androidx.datastore.preferences.core.MutablePreferences, settings: AppSettings) {
        if (settings.defaultCalendarId.isNullOrBlank()) prefs.remove(KEY_DEFAULT_CALENDAR) else prefs[KEY_DEFAULT_CALENDAR] = settings.defaultCalendarId!!
        prefs[KEY_DEFAULT_DURATION] = settings.defaultDuration.name
        prefs[KEY_DEFAULT_ALLDAY_DURATION] = settings.defaultAllDayDuration.name
        prefs[KEY_TIMED_REMINDER] = settings.timedReminderMinutes?.let(::encodeTimedReminder) ?: "none"
        setNullable(prefs, KEY_ALLDAY_REMINDER, (settings.allDayReminder as? ReminderSpec.AllDayAt)?.let(::encodeAllDayReminder))
        prefs[KEY_SHOW_LUNAR] = settings.showLunar
        prefs[KEY_WEEK_START] = settings.weekStart.storageKey
        prefs[KEY_THEME] = settings.themeMode.storageKey
        prefs[KEY_DYNAMIC_COLOR] = settings.dynamicColor
    }

    /** 定时提醒：`none` / `on_time` / `minutes:N`。 */
    fun encodeTimedReminder(minutes: Int): String = when (minutes) {
        0 -> "on_time"
        else -> "minutes:$minutes"
    }

    fun decodeTimedReminder(text: String): Int? = when {
        text == "none" -> null
        text == "on_time" -> 0
        text.startsWith("minutes:") -> text.removePrefix("minutes:").toIntOrNull()
        else -> null
    }

    /** 全天提醒：`none` / `same_day_0900` / `previous_day_2100`。 */
    fun encodeAllDayReminder(spec: ReminderSpec.AllDayAt): String = when {
        spec.dayOffset == 0 && spec.time == LocalTime.of(9, 0) -> "same_day_0900"
        spec.dayOffset == -1 && spec.time == LocalTime.of(21, 0) -> "previous_day_2100"
        else -> "custom:${spec.dayOffset}:${spec.time}"
    }

    fun decodeAllDayReminder(text: String): ReminderSpec? = when (text) {
        "none" -> null
        "same_day_0900" -> ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))
        "previous_day_2100" -> ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0))
        else -> text.removePrefix("custom:").split(':').let { parts ->
            val offset = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val time = parts.getOrNull(1)?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: return null
            ReminderSpec.AllDayAt(offset, time)
        }
    }

    private fun setNullable(prefs: androidx.datastore.preferences.core.MutablePreferences, key: Preferences.Key<String>, value: String?) {
        if (value == null) prefs.remove(key) else prefs[key] = value
    }
}
