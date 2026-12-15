package cn.vectory.calwidget.core.storage

/**
 * 一次 `user_version` 迁移：[apply] 在独立事务内执行，成功后同一事务写入 `PRAGMA user_version = [to]`
 * （`PRAGMA user_version` 的写入是事务性的，崩溃时 DDL 与版本号一起回滚）。
 */
class Migration(val from: Int, val to: Int, val apply: (SqlTx) -> Unit)

/**
 * 本地 SQLite Schema（docs/DESIGN.md §4.1）。
 *
 * 生产端 `AndroidSqlDatabase` 与测试端 `JdbcSqlDatabase` 共用同一份 DDL 与迁移链，禁止在 app 模块另写 SQL 建表。
 */
object Schema {
    const val VERSION = 5

    /** v1 全部 DDL（docs/DESIGN.md §4.1 逐字拷贝；执行时按 `;` 拆成单条语句，因为 SQLite 的 exec 一次只跑一条）。 */
    val V1_DDL: String = """
        CREATE TABLE accounts (
            id TEXT PRIMARY KEY,
            server_url TEXT NOT NULL,
            username TEXT NOT NULL,
            display_name TEXT,
            principal_url TEXT,
            home_set_url TEXT,
            created_at_ms INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL
        );

        CREATE TABLE calendars (
            id TEXT PRIMARY KEY,
            account_id TEXT NOT NULL,
            remote_url TEXT NOT NULL UNIQUE,      -- 规范化远端集合 URL
            display_name TEXT NOT NULL,
            remote_color TEXT,                    -- #AARRGGBB 或 #RRGGBB
            local_color TEXT,                     -- 非空则覆盖 remote_color
            is_visible INTEGER NOT NULL DEFAULT 1,
            is_local_readonly INTEGER NOT NULL DEFAULT 0,
            remote_readonly INTEGER NOT NULL DEFAULT 0,
            supports_sync_token INTEGER NOT NULL DEFAULT 0,
            ctag TEXT,
            sync_token TEXT,
            sort_order INTEGER NOT NULL DEFAULT 0,
            updated_at_ms INTEGER NOT NULL,
            FOREIGN KEY (account_id) REFERENCES accounts(id) ON DELETE CASCADE
        );

        CREATE TABLE events (
            id TEXT PRIMARY KEY,                  -- 本地 UUID
            calendar_id TEXT NOT NULL,
            uid TEXT NOT NULL,                    -- RFC 5545 UID
            remote_href TEXT,                     -- 规范化 origin-relative 路径，新建未上传时为 NULL
            etag TEXT,                            -- 规范化 ETag
            icalendar_data TEXT NOT NULL,         -- 完整 VCALENDAR 原文（本地写时同步更新）
            summary TEXT NOT NULL DEFAULT '',
            description TEXT,
            location TEXT,
            is_all_day INTEGER NOT NULL DEFAULT 0,
            start_epoch_ms INTEGER NOT NULL,      -- 定时=精确UTC毫秒；全天=本地00:00对应毫秒（仅用于快速索引）
            end_epoch_ms INTEGER NOT NULL,        -- exclusive end
            all_day_start_date TEXT,              -- 全天事件 YYYY-MM-DD（防时区漂移权威字段）
            all_day_end_date_excl TEXT,           -- 全天事件 exclusive end YYYY-MM-DD
            timezone_id TEXT,                     -- IANA TZID，floating/all-day 可为空
            is_floating INTEGER NOT NULL DEFAULT 0,
            rrule TEXT,                           -- 主规则规范串（仅展示与预设匹配参考，原文在 icalendar_data）
            recurrence_id TEXT,                   -- 若远端独立资源是 RECURRENCE-ID 例外，存其标识
            reminder_minutes INTEGER,             -- 主 VALARM 提前分钟数，NULL=不提醒
            sync_status TEXT NOT NULL DEFAULT 'CLEAN', -- CLEAN / NEW_LOCAL / MODIFIED_LOCAL / DELETED_LOCAL / CONFLICT / ERROR
            conflict_remote_ics TEXT,             -- CONFLICT 时保存的服务器最新 ICS
            conflict_remote_etag TEXT,            -- CONFLICT 时服务器最新 ETag
            conflict_remote_deleted INTEGER NOT NULL DEFAULT 0, -- 1=远端已被删除但本地改过
            last_error TEXT,
            deleted_at_ms INTEGER,
            created_at_ms INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL,
            FOREIGN KEY (calendar_id) REFERENCES calendars(id) ON DELETE CASCADE
        );

        CREATE TABLE sync_outbox (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            event_id TEXT NOT NULL UNIQUE,        -- 每条事件最多一条合并后的待推送操作
            op_kind TEXT NOT NULL,                -- CREATE / UPDATE / MOVE / DELETE
            target_calendar_id TEXT NOT NULL,     -- MOVE 的目标日历
            target_href TEXT,                     -- 预期写入路径（CREATE 在入队时即按 <cal>/<uid>.ics 确定，保障幂等重试）
            old_calendar_id TEXT,                 -- MOVE 原日历
            old_remote_href TEXT,                 -- MOVE 原资源路径（待 DELETE）
            old_etag TEXT,                        -- MOVE 原 ETag
            attempt_count INTEGER NOT NULL DEFAULT 0,
            last_error TEXT,
            next_attempt_at_ms INTEGER,
            created_at_ms INTEGER NOT NULL,
            FOREIGN KEY (event_id) REFERENCES events(id) ON DELETE CASCADE
        );

        CREATE TABLE fired_reminders (
            reminder_key TEXT PRIMARY KEY,        -- "<eventId>|<occurrenceStartIso>|<triggerMin>"
            fired_at_ms INTEGER NOT NULL
        );

        CREATE INDEX idx_events_range ON events(calendar_id, start_epoch_ms, end_epoch_ms);
        CREATE INDEX idx_events_recurring ON events(calendar_id, start_epoch_ms) WHERE rrule IS NOT NULL;
        CREATE INDEX idx_events_href ON events(remote_href);
        CREATE INDEX idx_events_uid ON events(calendar_id, uid);
        CREATE INDEX idx_outbox_due ON sync_outbox(next_attempt_at_ms, created_at_ms);
        CREATE UNIQUE INDEX uniq_events_cal_href ON events(calendar_id, remote_href) WHERE remote_href IS NOT NULL;
    """.trimIndent()

    /** 迁移链：按 `from` 升序，首条必须从 0 开始且相邻首尾相接（[SchemaMigrator] 校验）。 */
    val MIGRATIONS: List<Migration> = listOf(
        Migration(0, 1) { tx -> statements(V1_DDL).forEach { tx.exec(it) } },
        Migration(1, 2) { tx ->
            tx.exec("ALTER TABLE events ADD COLUMN has_rdate INTEGER NOT NULL DEFAULT 1")
            val resources = tx.query("SELECT id, icalendar_data FROM events") { it.string(0) to it.string(1) }
            for ((id, ics) in resources) {
                if (!resourceHasRdate(ics)) tx.exec("UPDATE events SET has_rdate = 0 WHERE id = ?", id)
            }
            tx.exec("CREATE INDEX idx_events_rdate ON events(calendar_id, uid) WHERE has_rdate = 1")
            tx.exec(
                """CREATE TABLE sync_put_submissions (
                    event_id TEXT PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
                    href TEXT NOT NULL,
                    icalendar_data TEXT NOT NULL,
                    event_version INTEGER NOT NULL
                )""",
            )
            tx.exec(
                """CREATE TABLE series_removal_guards (
                    event_id TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                    occurrence_key TEXT NOT NULL,
                    master_event_id TEXT NOT NULL,
                    PRIMARY KEY (event_id, occurrence_key, master_event_id)
                )""",
            )
            tx.exec(
                """CREATE TABLE snoozes (
                    alarm_key TEXT PRIMARY KEY,
                    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
                    expected_at_s INTEGER NOT NULL,
                    due_at_ms INTEGER NOT NULL
                )""",
            )
        },
        Migration(2, 3) { tx ->
            tx.exec(
                """CREATE TABLE sync_recreate_baselines (
                    event_id TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                    href TEXT NOT NULL,
                    icalendar_data TEXT NOT NULL,
                    PRIMARY KEY (event_id, href, icalendar_data)
                )""",
            )
            // 远端快照（conflict_remote_ics）来源的 href：「还原远端版本」前核对快照属于行当前绑定的路径
            tx.exec("ALTER TABLE events ADD COLUMN conflict_remote_href TEXT")
        },
        Migration(3, 4) { tx ->
            // 服务器在同一规范路径上用多种等价写法各报一份资源的日历 + 路径：此后这些路径上的行只按字面路径匹配，互不合并
            tx.exec(
                """CREATE TABLE sync_shared_paths (
                    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
                    path_key TEXT NOT NULL,
                    PRIMARY KEY (calendar_id, path_key)
                )""",
            )
        },
        Migration(4, 5) { tx ->
            // 被服务器明确拒绝（412 / 404 / 永久 4xx）的提交不构成「本行确实把这份正文写到了这条路径」的证据：
            // 只保留为「步骤 1 失败残留」的标记，下轮重发同一 href + 正文时按新的一次尝试对待
            tx.exec("ALTER TABLE sync_put_submissions ADD COLUMN rejected INTEGER NOT NULL DEFAULT 0")
        },
    )

    /**
     * 把 DDL 文本拆成可逐条执行的语句：先剔除 `--` 行注释，再按 `;` 切分并丢弃空片段。
     * （sqlite-jdbc 与 android `execSQL` 的单次 exec 都只执行第一条语句，多语句传入会被静默截断。）
     */
    fun statements(ddl: String): List<String> =
        ddl.lineSequence()
            .map { line -> line.indexOf("--").let { if (it >= 0) line.substring(0, it) else line } }
            .joinToString("\n")
            .split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}

/**
 * `user_version` 迁移执行器：每条迁移一个事务，事务内先执行 DDL 再写 `PRAGMA user_version = to`。
 */
object SchemaMigrator {

    fun migrate(db: SqlDatabase, migrations: List<Migration> = Schema.MIGRATIONS) {
        val current = db.userVersion()
        if (current > Schema.VERSION) {
            throw IllegalStateException("数据库版本 $current 高于应用支持的 ${Schema.VERSION}")
        }
        var applied = current
        for (migration in migrations.sortedBy { it.from }) {
            if (migration.to <= applied) continue
            check(migration.from == applied) { "迁移链断裂：当前 user_version=$applied，下一条迁移为 ${migration.from}→${migration.to}" }
            db.transaction { tx ->
                migration.apply(tx)
                tx.exec("PRAGMA user_version = ${migration.to}")
            }
            applied = migration.to
        }
    }
}
