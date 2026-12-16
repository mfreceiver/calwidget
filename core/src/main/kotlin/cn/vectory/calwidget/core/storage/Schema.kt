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
    const val VERSION = 6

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
            // 只保留为「步骤 1 失败残留」的标记，下轮重发同一 href + 正文时按新的一次尝试对待。
            // 升级前留下的记录没有「结果是否明确」的信息：一律按被拒对待（宁可少一次认领，不多一次授权）；
            // 之后的插入都显式写 rejected，这里的列默认值只对升级前已有的行生效
            tx.exec("ALTER TABLE sync_put_submissions ADD COLUMN rejected INTEGER NOT NULL DEFAULT 0")
            tx.exec("UPDATE sync_put_submissions SET rejected = 1")
        },
        Migration(5, 6) { tx ->
            // 每一次真实发出的 PUT 各自留痕：所属未决操作世代、字面路径、请求条件、正文与结果（未知 / 被拒 / 已确认）。
            // 「已确认」只来自可确认该次写入完成的响应（2xx）；升级前的记录没有这个信息，一律不算已确认。
            tx.exec(
                """CREATE TABLE IF NOT EXISTS sync_put_attempts (
                    attempt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_id TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                    generation INTEGER NOT NULL,
                    op_kind TEXT NOT NULL,
                    calendar_id TEXT NOT NULL,
                    href TEXT NOT NULL,
                    icalendar_data TEXT NOT NULL,
                    event_version INTEGER NOT NULL,
                    cond_kind TEXT NOT NULL,
                    cond_etag TEXT,
                    result TEXT NOT NULL,
                    direct_etag TEXT,
                    created_at_ms INTEGER NOT NULL
                )""",
            )
            tx.exec("CREATE INDEX IF NOT EXISTS idx_put_attempts_event ON sync_put_attempts(event_id, generation)")
            // sync_put_submissions 退化为「最近一次尝试」的投影；升级前的行没有尝试号，也不是已确认
            tx.addColumnIfMissing("sync_put_submissions", "attempt_no", "attempt_no INTEGER")
            tx.addColumnIfMissing("sync_put_submissions", "generation", "generation INTEGER NOT NULL DEFAULT 0")
            tx.addColumnIfMissing("sync_put_submissions", "confirmed", "confirmed INTEGER NOT NULL DEFAULT 0")
            // 没有尝试号的升级前记录（含 v5 写下的「结果未知」提交）来源无法区分：一律按被拒对待，只留作路径提示
            tx.exec("UPDATE sync_put_submissions SET rejected = 1 WHERE attempt_no IS NULL")
            // 投影上的结果标志以尝试表为准（尝试号对得上的行重新推导）
            tx.exec(
                """UPDATE sync_put_submissions SET rejected = COALESCE(
                       (SELECT CASE WHEN a.result = 'REJECTED' THEN 1 ELSE 0 END FROM sync_put_attempts a
                        WHERE a.attempt_no = sync_put_submissions.attempt_no), rejected)""",
            )
            tx.exec(
                """UPDATE sync_put_submissions SET confirmed = COALESCE(
                       (SELECT CASE WHEN a.result = 'CONFIRMED' THEN 1 ELSE 0 END FROM sync_put_attempts a
                        WHERE a.attempt_no = sync_put_submissions.attempt_no), confirmed)""",
            )
            // 未决操作世代；MOVE 步骤 1 的确认事实（遗留清理态为 NULL，门禁只能由行自身在目标路径上的绑定重建）
            tx.addColumnIfMissing("sync_outbox", "generation", "generation INTEGER NOT NULL DEFAULT 0")
            tx.addColumnIfMissing("sync_outbox", "confirmed_target_href", "confirmed_target_href TEXT")
            tx.addColumnIfMissing("sync_outbox", "confirmed_target_ics", "confirmed_target_ics TEXT")
            tx.addColumnIfMissing("sync_outbox", "confirmed_target_etag", "confirmed_target_etag TEXT")
            // 升级前混存的基线（含从未知提交转存的）来源无法区分：一律降权，不授权
            tx.addColumnIfMissing("sync_recreate_baselines", "kind", "kind TEXT NOT NULL DEFAULT 'LEGACY'")
            // v6 修订（未发布，直接并入同一条迁移）：标签配对与源删除阶段。已停留在 v6 的库由 [SchemaMigrator] 在迁移链之后
            // 调用 [ensureStructure] 补齐同样的结构（幂等）。
            ensureStructure(tx)
        },
    )

    /**
     * v6 结构中在迁移链之后追加的部分（幂等；迁移链执行完或库已是 v6 时都会调用）：
     * - `sync_tag_pairs`：本端连同正文一起读到 / 写到的 (事件, 字面路径, ETag)。只有出现在这里的强标签才是「配对过的」标签，
     *   可以直接带上它做条件写入或删除。升级前落库的 `events.etag` / `sync_outbox.old_etag` / 墓碑标签没有对应的记录，
     *   一律视为弱证据：首次写 / 删之前必须先按准确路径 GET 比对，重新配对（[EventRepository.isPairedTag]）。
     * - `sync_outbox.source_deleted`：源 `DELETE` 已获成功确认的阶段标记（MOVE 步骤 2，以及 MOVE 期间本行被删除、合并成 DELETE 的墓碑
     *   读到源已不在时）。置位后续跑只复核目标副本（墓碑只处理其余目标路径），
     *   不再对源路径发出任何 `DELETE`（他端可能在原路径重建了资源）。
     * - `sync_outbox.source_delete_etag`：源 `DELETE` 发包前落库的 `If-Match` 强标签。结果未知时保留，续跑只有在该标签仍是
     *   源副本当前标签时才重发；标签已变即视为他端删除后重建的副本，保留源、落冲突。
     * - `sync_tag_pairs.content_fp / source / generation`：每对观测登记它配到的那份**完整表示的指纹**（解析后的内容行取 SHA-256）、
     *   来源（拉取 / GET 回读 / 本端写入确认 / MOVE 目标确认 / 还原快照）与登记时的未决操作世代。只凭「路径 + 标签」的键存在
     *   不能授权：带版本核对时必须指纹相符（[EventRepository.isPairedTag]）；标签被服务器 412 否定或同一路径上观察到新标签时回收。
     *   升级前已有的记录没有指纹（空串），只当路径提示，带版本核对一律不匹配。
     * - `sync_move_cohorts`：同批共迁组（同 UID 的主事件与同事务共迁的分离例外迁往同一目标日历）各成员在目标日历上获确认的副本
     *   （字面路径、正文、标签）与结算标记。每条源 DELETE 之前的整组复核都按它进行，成员键随清理态保留到全组结算：
     *   已先完成自己清理（源已删、outbox 已清）的成员仍留在其余成员的复核集合里。不设指向 `events` 的外键——
     *   成员行被拉取对账删掉时记录必须保留，才能对其余成员触发整组冻结。
     */
    internal fun ensureStructure(tx: SqlTx) {
        tx.exec(
            """CREATE TABLE IF NOT EXISTS sync_tag_pairs (
                event_id TEXT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
                href TEXT NOT NULL,
                etag TEXT NOT NULL,
                icalendar_data TEXT NOT NULL,
                observed_at_ms INTEGER NOT NULL,
                content_fp TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT '',
                generation INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(event_id, href, etag)
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS sync_move_cohorts (
                member_event_id TEXT PRIMARY KEY,
                uid TEXT NOT NULL,
                target_calendar_id TEXT NOT NULL,
                confirmed_href TEXT NOT NULL,
                confirmed_ics TEXT NOT NULL,
                confirmed_etag TEXT,
                settled INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            )""",
        )
        tx.addColumnIfMissing("sync_outbox", "source_deleted", "source_deleted INTEGER NOT NULL DEFAULT 0")
        tx.addColumnIfMissing("sync_outbox", "source_delete_etag", "source_delete_etag TEXT")
        tx.addColumnIfMissing("sync_tag_pairs", "content_fp", "content_fp TEXT NOT NULL DEFAULT ''")
        tx.addColumnIfMissing("sync_tag_pairs", "source", "source TEXT NOT NULL DEFAULT ''")
        tx.addColumnIfMissing("sync_tag_pairs", "generation", "generation INTEGER NOT NULL DEFAULT 0")
    }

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

/** `ALTER TABLE … ADD COLUMN` 只在该列尚不存在时执行：同一结构已先行存在的库不重复加列（迁移可重复执行）。 */
private fun SqlTx.addColumnIfMissing(table: String, column: String, ddl: String) {
    val present = query("PRAGMA table_info($table)") { it.string(1) }.contains(column)
    if (!present) exec("ALTER TABLE $table ADD COLUMN $ddl")
}

/**
 * `user_version` 迁移执行器：每条迁移一个事务，事务内先执行 DDL 再写 `PRAGMA user_version = to`。
 *
 * 生产适配器（`AndroidSqlDatabase.open`）只在框架回调 `onCreate` / `onUpgrade` 时走 [migrate]，而框架只在 `user_version`
 * 变化时才回调它们：未发布期间停留在同一版本号上的旧开发库不会进入迁移链。所以每次打开数据库后都要再调用一次
 * [ensureCurrentOnOpen]，在一个事务里幂等补齐当前版本追加的结构。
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
        ensureCurrentOnOpen(db)
    }

    /**
     * 每次打开数据库后调用（迁移链之后、或框架因版本号未变而跳过了 onCreate / onUpgrade 时）：在一个事务里幂等补齐
     * 当前版本追加的结构（[Schema.ensureStructure]）。已按旧结构建好的同版本开发库由此补上缺表 / 缺列，版本号与既有数据不动。
     */
    fun ensureCurrentOnOpen(db: SqlDatabase) {
        db.transaction { Schema.ensureStructure(it) }
    }
}
