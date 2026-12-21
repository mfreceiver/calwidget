package cn.vectory.calwidget.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.vectory.calwidget.core.domain.AllDayDurationOption
import cn.vectory.calwidget.core.domain.QuickDurationOption
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.sync.TodoListSettings
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.TodoDefaultDue
import cn.vectory.calwidget.core.model.TodoDefaultPriority
import cn.vectory.calwidget.core.model.TodoDefaultReminder
import cn.vectory.calwidget.core.model.TodoSortMode
import cn.vectory.calwidget.core.model.WeekStart
import cn.vectory.calwidget.core.sync.SyncIssue
import cn.vectory.calwidget.core.sync.SyncIssueKind
import cn.vectory.calwidget.core.sync.SyncPhase
import cn.vectory.calwidget.core.sync.SyncReport
import cn.vectory.calwidget.core.sync.SyncSeverity
import cn.vectory.calwidget.core.sync.SyncSource
import androidx.datastore.preferences.core.MutablePreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalTime

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "calwidget_settings")

/**
 * 设置持久化（Preferences DataStore）。编解码逻辑集中在 [SettingsCodec]（纯函数，JVM 可测）。
 * 最近一次同步状态（时间、是否成功）也存放于此，供顶部同步指示器冷启动展示。
 */
class SettingsRepository internal constructor(private val store: DataStore<Preferences>) : TodoListSettings {
    // 只持有 applicationContext，避免 DataStore 单例持有 Activity/Service 上下文
    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    val settings: Flow<AppSettings> = store.data.map { SettingsCodec.decode(it) }

    override suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs -> SettingsCodec.encode(prefs, transform(SettingsCodec.decode(prefs))) }
    }

    /**
     * 比对并置换待决的「新建待办清单」意图（DESIGN §14.3）：在同一次 DataStore 更新内比对完整三元组 href / name / createdAtMs，
     * 与 [expected] 一致才写入 [next]（`null` 即清空三键）并返回 true，否则不写入任何键并返回 false。
     * 「无意图」（三键全缺）与「损坏意图」（href 缺失但 name / createdAtMs 残留）是不同的当前值，调用方以 [expected] 区分，
     * 损坏意图不会被当作空而覆盖。逻辑是 [SettingsCodec] 内的纯函数（JVM 可测），此处只负责包进一次原子更新。
     */
    override suspend fun compareAndSetPending(expected: PendingTodoListCreate?, next: PendingTodoListCreate?): Boolean {
        var replaced = false
        store.edit { prefs -> replaced = SettingsCodec.compareAndSetPending(prefs, expected, next) }
        return replaced
    }

    val syncDiagnostics: Flow<SyncDiagnostics> = store.data.map(SettingsCodec::decodeSync)

    /**
     * 记录一轮实际执行的同步。[reset] 为 true 表示本轮执行了重置：游标已在此之前清空，之后任何一轮同步都会按需全量拉取，
     * 因此无论结果如何都解除待处理标记——冲突、单条推送失败等事件级问题不应让每次同步都重复重置。
     * （离线等原因被跳过的轮次不会走到这里，标记保留到联网补做。）
     */
    suspend fun recordSyncResult(atMs: Long, source: SyncSource, report: SyncReport, reset: Boolean) {
        store.edit { prefs ->
            SettingsCodec.encodeSync(prefs, atMs, source, report)
            if (reset) prefs.remove(SettingsCodec.KEY_RESET_PENDING)
        }
    }

    suspend fun beginSyncReset() {
        store.edit { prefs ->
            SettingsCodec.clearSync(prefs, keepSuccess = true)
            prefs[SettingsCodec.KEY_RESET_PENDING] = true
        }
    }

    suspend fun clearSyncDiagnostics() {
        store.edit { SettingsCodec.clearSync(it) }
    }
}

enum class SyncOutcome { SUCCESS, RETRYABLE_FAILURE, ACTION_REQUIRED }

data class SyncDiagnostics(
    val attemptMs: Long? = null,
    val successMs: Long? = null,
    val outcome: SyncOutcome? = null,
    val source: SyncSource? = null,
    val issues: List<SyncIssue> = emptyList(),
    val legacyFailure: Boolean = false,
    val resetPending: Boolean = false,
) {
    val hasProblems: Boolean get() = legacyFailure || (outcome != null && outcome != SyncOutcome.SUCCESS)
    val requiresCredentials: Boolean get() = issues.any { it.kind == SyncIssueKind.AUTH || it.kind == SyncIssueKind.CERTIFICATE }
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
    private val KEY_CALENDAR_SERVER_SYNC_ENABLED = booleanPreferencesKey("calendar_server_sync_enabled")
    private val KEY_CONTACTS_SERVER_SYNC_ENABLED = booleanPreferencesKey("contacts_server_sync_enabled")
    private val KEY_CONTACTS_SYSTEM_SYNC_ENABLED = booleanPreferencesKey("contacts_system_sync_enabled")
    private val KEY_TODOS_SERVER_SYNC_ENABLED = booleanPreferencesKey("todos_server_sync_enabled")
    private val todoIdKey = stringPreferencesKey("default_todo_calendar_id")
    private val expandedKey = booleanPreferencesKey("todo_completed_expanded")
    private val hrefKey = stringPreferencesKey("pending_todo_list_create_href")
    private val nameKey = stringPreferencesKey("pending_todo_list_create_name")
    private val atKey = longPreferencesKey("pending_todo_list_create_created_at_ms")
    private val generationKey = intPreferencesKey("pending_todo_list_create_account_generation")
    private val todoDefaultDueKey = stringPreferencesKey("todo_default_due")
    private val todoDefaultReminderKey = stringPreferencesKey("todo_default_reminder")
    private val todoDefaultPriorityKey = stringPreferencesKey("todo_default_priority")
    private val todoSortKey = stringPreferencesKey("todo_sort")
    private val contactNameOrderKey = stringPreferencesKey("contact_name_order")
    private val contactSortKey = stringPreferencesKey("contact_sort")
    val KEY_LAST_SYNC_MS = longPreferencesKey("last_sync_ms")
    val KEY_LAST_SYNC_PROBLEMS = booleanPreferencesKey("last_sync_problems")

    internal val KEY_RESET_PENDING = booleanPreferencesKey("reset_pending")
    private val KEY_LAST_ATTEMPT = longPreferencesKey("last_attempt_ms")
    private val KEY_LAST_SUCCESS = longPreferencesKey("last_success_ms")
    private val KEY_LAST_OUTCOME = stringPreferencesKey("last_outcome")
    private val KEY_LAST_SOURCE = stringPreferencesKey("last_source")
    private val KEY_LAST_ISSUES = stringPreferencesKey("last_issues_v1")

    fun decodeSync(prefs: Preferences): SyncDiagnostics {
        val outcome = enumValue<SyncOutcome>(prefs[KEY_LAST_OUTCOME])
        val legacyFailure = outcome == null && prefs[KEY_LAST_SYNC_PROBLEMS] == true
        return SyncDiagnostics(
            attemptMs = prefs[KEY_LAST_ATTEMPT] ?: prefs[KEY_LAST_SYNC_MS],
            successMs = prefs[KEY_LAST_SUCCESS] ?: prefs[KEY_LAST_SYNC_MS]?.takeIf { outcome == null && !legacyFailure },
            outcome = outcome,
            source = enumValue<SyncSource>(prefs[KEY_LAST_SOURCE]),
            issues = prefs[KEY_LAST_ISSUES].orEmpty().split('|').mapNotNull(::decodeIssue).take(5),
            legacyFailure = legacyFailure,
            resetPending = prefs[KEY_RESET_PENDING] == true,
        )
    }

    fun encodeSync(prefs: MutablePreferences, atMs: Long, source: SyncSource, report: SyncReport) {
        val outcome = when {
            !report.hasProblems -> SyncOutcome.SUCCESS
            report.issues.any { it.kind == SyncIssueKind.AUTH || it.kind == SyncIssueKind.CERTIFICATE } -> SyncOutcome.ACTION_REQUIRED
            report.hasRetryableFailures -> SyncOutcome.RETRYABLE_FAILURE
            else -> SyncOutcome.ACTION_REQUIRED
        }
        if (outcome == SyncOutcome.SUCCESS) prefs[KEY_LAST_SUCCESS] = report.finishedAtMs.takeIf { it >= atMs } ?: atMs
        else decodeSync(prefs).successMs?.let { prefs[KEY_LAST_SUCCESS] = it }
        prefs[KEY_LAST_ATTEMPT] = atMs
        prefs[KEY_LAST_OUTCOME] = outcome.name
        prefs[KEY_LAST_SOURCE] = source.name
        val issueGroups = report.issues.groupBy { it.copy(count = 1, httpStatus = it.httpStatus?.takeIf { status -> status in 100..599 }) }
        prefs[KEY_LAST_ISSUES] = issueGroups.entries
            .sortedWith(compareByDescending<Map.Entry<SyncIssue, List<SyncIssue>>> { it.key.severity }
                .thenByDescending { it.key.kind == SyncIssueKind.AUTH || it.key.kind == SyncIssueKind.CERTIFICATE })
            .take(5)
            .joinToString("|") { (issue, group) ->
                val count = group.sumOf { it.count.coerceAtLeast(1).toLong() }.coerceAtMost(Int.MAX_VALUE.toLong())
                "${issue.phase.name},${issue.kind.name},${issue.severity.name},${if (issue.retryable) 1 else 0},${issue.httpStatus ?: ""},$count"
            }
        prefs[KEY_LAST_SYNC_MS] = atMs
        prefs[KEY_LAST_SYNC_PROBLEMS] = report.hasProblems
    }

    fun clearSync(prefs: MutablePreferences, keepSuccess: Boolean = false) {
        val success = decodeSync(prefs).successMs
        listOf(KEY_LAST_ATTEMPT, KEY_LAST_SUCCESS, KEY_LAST_OUTCOME, KEY_LAST_SOURCE, KEY_LAST_ISSUES,
            KEY_LAST_SYNC_MS, KEY_LAST_SYNC_PROBLEMS, KEY_RESET_PENDING).forEach { prefs.remove(it) }
        if (keepSuccess && success != null) prefs[KEY_LAST_SUCCESS] = success
    }

    private fun decodeIssue(encoded: String): SyncIssue? {
        val parts = encoded.split(',')
        if (parts.size != 6) return null
        return SyncIssue(
            enumValue<SyncPhase>(parts[0]) ?: return null,
            enumValue<SyncIssueKind>(parts[1]) ?: return null,
            enumValue<SyncSeverity>(parts[2]) ?: return null,
            when (parts[3]) { "1" -> true; "0" -> false; else -> return null },
            parts[4].toIntOrNull()?.takeIf { it in 100..599 },
            parts[5].toIntOrNull()?.takeIf { it > 0 } ?: return null,
        )
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String?): T? = enumValues<T>().firstOrNull { it.name == value }

    fun decode(prefs: Preferences): AppSettings {
        val calendarId = prefs[KEY_DEFAULT_CALENDAR]?.takeIf { it.isNotBlank() }
        val duration = prefs[KEY_DEFAULT_DURATION]?.let { k -> QuickDurationOption.entries.firstOrNull { it.name == k } }
            ?: QuickDurationOption.HOUR_1
        val allDayDuration = prefs[KEY_DEFAULT_ALLDAY_DURATION]?.let { k -> AllDayDurationOption.entries.firstOrNull { it.name == k } }
            ?: AllDayDurationOption.DAY_1
        // 键缺失（首次启动）→ 默认提前 15 分钟；显式 "none" → 不提醒
        val timed = if (prefs.contains(KEY_TIMED_REMINDER)) prefs[KEY_TIMED_REMINDER]?.let(::decodeTimedReminder) else ReminderOptions.DEFAULT_TIMED_MINUTES
        val allDay = prefs[KEY_ALLDAY_REMINDER]?.let(::decodeAllDayReminder)
        // 键缺失（升级自 0.7.2）→ 日历服务器同步保持开启，通讯录 / 待办服务器同步与通讯录系统同步保持关闭。
        // 通讯录系统同步依赖服务器同步：服务器同步已关闭时，无论存储值如何都视为关闭。
        val contactsServerSync = prefs[KEY_CONTACTS_SERVER_SYNC_ENABLED] ?: false
        val contactsSystemSync = contactsServerSync && (prefs[KEY_CONTACTS_SYSTEM_SYNC_ENABLED] ?: false)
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
            calendarServerSyncEnabled = prefs[KEY_CALENDAR_SERVER_SYNC_ENABLED] ?: true,
            contactsServerSyncEnabled = contactsServerSync,
            contactsSystemSyncEnabled = contactsSystemSync,
            todosServerSyncEnabled = prefs[KEY_TODOS_SERVER_SYNC_ENABLED] ?: false,
            defaultTodoCalendarId = prefs[todoIdKey]?.takeIf { it.isNotBlank() },
            todoCompletedExpanded = prefs[expandedKey] ?: false,
            pendingTodoListCreate = decodePending(prefs),
            todoDefaultDue = TodoDefaultDue.fromStorageKey(prefs[todoDefaultDueKey]),
            todoDefaultReminder = TodoDefaultReminder.fromStorageKey(prefs[todoDefaultReminderKey]),
            todoDefaultPriority = TodoDefaultPriority.fromStorageKey(prefs[todoDefaultPriorityKey]),
            todoSort = TodoSortMode.fromStorageKey(prefs[todoSortKey]),
            contactNameOrder = ContactNameOrder.fromStorageKey(prefs[contactNameOrderKey]),
            contactSort = ContactSort.fromStorageKey(prefs[contactSortKey]),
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
        prefs[KEY_CALENDAR_SERVER_SYNC_ENABLED] = settings.calendarServerSyncEnabled
        prefs[KEY_CONTACTS_SERVER_SYNC_ENABLED] = settings.contactsServerSyncEnabled
        // 联动：服务器同步关闭时系统同步无从生效，一并落盘为 false，避免日后重新开启服务器同步时悄悄恢复系统同步。
        prefs[KEY_CONTACTS_SYSTEM_SYNC_ENABLED] = settings.contactsServerSyncEnabled && settings.contactsSystemSyncEnabled
        prefs[KEY_TODOS_SERVER_SYNC_ENABLED] = settings.todosServerSyncEnabled
        setNullable(prefs, todoIdKey, settings.defaultTodoCalendarId)
        prefs[expandedKey] = settings.todoCompletedExpanded
        encodePending(prefs, settings.pendingTodoListCreate)
        prefs[todoDefaultDueKey] = settings.todoDefaultDue.storageKey
        prefs[todoDefaultReminderKey] = settings.todoDefaultReminder.storageKey
        prefs[todoDefaultPriorityKey] = settings.todoDefaultPriority.storageKey
        prefs[todoSortKey] = settings.todoSort.storageKey
        prefs[contactNameOrderKey] = settings.contactNameOrder.storageKey
        prefs[contactSortKey] = settings.contactSort.storageKey
    }

    /**
     * 待决创建意图的读取：href 存在 → 完整三元组（name 缺省空串、createdAtMs 缺省 0）；
     * href 缺失但 name / createdAtMs 残留 → 损坏意图（href 为空串的非空对象，调用方只提示核对，禁止联网或另建）；
     * 三键全缺 → null（无意图）；账户世代键缺失按 0（未记录）解码。
     */
    private fun decodePending(prefs: Preferences): PendingTodoListCreate? =
        prefs[hrefKey]?.let { href ->
            PendingTodoListCreate(href, prefs[nameKey].orEmpty(), prefs[atKey] ?: 0L, prefs[generationKey] ?: 0)
        } ?: if (prefs[nameKey] != null || prefs[atKey] != null) PendingTodoListCreate("", "", 0L) else null

    /** 待决创建意图的写入：`null` 即清空全部意图键。 */
    private fun encodePending(prefs: androidx.datastore.preferences.core.MutablePreferences, pending: PendingTodoListCreate?) {
        setNullable(prefs, hrefKey, pending?.href)
        setNullable(prefs, nameKey, pending?.name)
        if (pending == null) prefs.remove(atKey) else prefs[atKey] = pending.createdAtMs
        if (pending == null || pending.accountGeneration == 0) prefs.remove(generationKey) else prefs[generationKey] = pending.accountGeneration
    }

    /**
     * 比对并置换待决创建意图（CAS，DESIGN §14.3「回读注册后比对原意图再清空」）：
     * 仅当当前存储的完整三元组与 [expected] 一致时写入 [next]（`null` 即清空三键）并返回 true；不一致时不触碰任何键并返回 false。
     * 只读写三个意图键，不重编码其他设置；[SettingsRepository.compareAndSetPending] 把它放进同一次 DataStore 更新内调用。
     */
    fun compareAndSetPending(prefs: androidx.datastore.preferences.core.MutablePreferences,
                             expected: PendingTodoListCreate?, next: PendingTodoListCreate?): Boolean {
        if (decodePending(prefs) != expected) return false
        encodePending(prefs, next)
        return true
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
