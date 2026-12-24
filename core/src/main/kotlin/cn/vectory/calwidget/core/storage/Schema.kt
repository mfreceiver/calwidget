package cn.vectory.calwidget.core.storage

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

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
    const val VERSION = 11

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
            ensureV6Structure(tx)
        },
        Migration(6, 7) { tx ->
            // 先兜底补齐旧 v6 开发库可能缺失的附加表/列，再一次性创建全部 v7 DDL，最后做存量回填。
            ensureV6Structure(tx)
            ensureV7Structure(tx)
            backfillV6ToV7(tx)
        },
        Migration(7, 8) { tx ->
            // docs/DESIGN.md §14.3：只加 4 列（地址簿显隐 / 本地颜色、日历待办兼容位 / 远端缺席冻结位），
            // 再对「旧未核实（UNKNOWN）或旧混合（BOTH）且已启用待办或已有任务」的行回填 LEGACY。
            // 这一步只在迁移链里执行一次：之后重复打开库只会走 [ensureStructure]（幂等补列），不再重跑 UPDATE。
            ensureStructure(tx)
            tx.exec(
                """UPDATE calendars SET todo_compat = 'LEGACY'
                   WHERE declared_components IN ('UNKNOWN', 'VEVENT,VTODO')
                     AND (todos_enabled = 1 OR EXISTS (SELECT 1 FROM todos t WHERE t.calendar_id = calendars.id))""",
            )
        },
        Migration(8, 9) { tx ->
            tx.exec("""CREATE TABLE todo_list_ops (
                calendar_id TEXT PRIMARY KEY, account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE, generation INTEGER NOT NULL,
                remote_url TEXT NOT NULL, display_name TEXT NOT NULL,
                phase TEXT NOT NULL CHECK(phase IN ('VERIFY', 'CLEANUP'))
            )""")
        },
        Migration(9, 10) { tx ->
            tx.exec("ALTER TABLE todo_list_ops ADD COLUMN kind TEXT NOT NULL DEFAULT 'DELETE' CHECK(kind IN ('CREATE', 'RENAME', 'DELETE'))")
            tx.exec("ALTER TABLE todo_list_ops ADD COLUMN desired_name TEXT")
            tx.exec("ALTER TABLE todo_list_ops ADD COLUMN created_at_ms INTEGER NOT NULL DEFAULT 0")
            tx.exec("ALTER TABLE calendars ADD COLUMN external_missing INTEGER NOT NULL DEFAULT 0")
        },
        Migration(10, 11) { tx ->
            tx.exec("UPDATE calendars SET todos_initialized = 0 WHERE todos_enabled = 1")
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
    /** 幂等补齐当前版本（v6 兜底 + v7 全量 + v8 加列）追加的表、列与索引。 */
    internal fun ensureStructure(tx: SqlTx) {
        ensureV6Structure(tx)
        ensureV7Structure(tx)
        // v8（docs/DESIGN.md §14.3）：地址簿显隐与本地颜色；日历待办兼容位与远端缺席冻结位。
        tx.addColumnIfMissing("addressbooks", "is_visible", "is_visible INTEGER NOT NULL DEFAULT 1")
        tx.addColumnIfMissing("addressbooks", "local_color", "local_color TEXT")
        tx.addColumnIfMissing(
            "calendars",
            "todo_compat",
            "todo_compat TEXT NOT NULL DEFAULT 'OFF' CHECK(todo_compat IN ('OFF', 'LEGACY', 'ON'))",
        )
        tx.addColumnIfMissing("calendars", "remote_missing", "remote_missing INTEGER NOT NULL DEFAULT 0")
    }

    private fun ensureV6Structure(tx: SqlTx) {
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
     * v7 全量 DDL（docs/DESIGN.md §13.3，幂等）：覆盖账户代次、集合能力/通道开关/初始化状态、
     * 混合集合资源类型索引、待办与恢复表、`todo_recurrence_ops`（无外键级联）、通讯录与联系人及恢复表、
     * 系统联系人基线表与跨库待确认操作表。
     */
    private fun ensureV7Structure(tx: SqlTx) {
        // 0. 账户代次
        tx.addColumnIfMissing("accounts", "account_generation", "account_generation INTEGER NOT NULL DEFAULT 1")

        // 1. 集合能力、启用开关与各通道初始化状态
        tx.addColumnIfMissing("calendars", "declared_components", "declared_components TEXT NOT NULL DEFAULT 'UNKNOWN'")
        tx.addColumnIfMissing("calendars", "events_enabled", "events_enabled INTEGER NOT NULL DEFAULT 1")
        tx.addColumnIfMissing("calendars", "todos_enabled", "todos_enabled INTEGER NOT NULL DEFAULT 0")
        tx.addColumnIfMissing("calendars", "events_initialized", "events_initialized INTEGER NOT NULL DEFAULT 0")
        tx.addColumnIfMissing("calendars", "todos_initialized", "todos_initialized INTEGER NOT NULL DEFAULT 0")
        tx.addColumnIfMissing("calendars", "channel_revision", "channel_revision INTEGER NOT NULL DEFAULT 0")

        // 2. 混合集合统一资源类型索引
        tx.exec(
            """CREATE TABLE IF NOT EXISTS collection_resource_index (
                calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
                remote_href TEXT NOT NULL,
                component_kind TEXT NOT NULL,
                etag TEXT,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (calendar_id, remote_href)
            )""",
        )

        // 3. 待办表（uid 可空供缺 UID 异常资源隔离）
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todos (
                id TEXT PRIMARY KEY,
                calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
                uid TEXT,
                remote_href TEXT,
                etag TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                icalendar_data TEXT NOT NULL,
                summary TEXT NOT NULL DEFAULT '',
                description TEXT,
                status TEXT NOT NULL DEFAULT 'NEEDS-ACTION',
                percent_complete INTEGER,
                priority INTEGER NOT NULL DEFAULT 0,
                dtstart_is_all_day INTEGER NOT NULL DEFAULT 0,
                dtstart_epoch_ms INTEGER,
                dtstart_date TEXT,
                duration_spec TEXT,
                due_is_all_day INTEGER NOT NULL DEFAULT 0,
                due_epoch_ms INTEGER,
                due_date TEXT,
                effective_due_epoch_ms INTEGER,
                timezone_id TEXT,
                is_floating INTEGER NOT NULL DEFAULT 0,
                completed_at_ms INTEGER,
                parent_uid TEXT,
                rrule TEXT,
                reminder_minutes INTEGER,
                quarantine_reason TEXT,
                sync_status TEXT NOT NULL DEFAULT 'CLEAN',
                conflict_remote_ics TEXT,
                conflict_remote_etag TEXT,
                conflict_remote_href TEXT,
                conflict_remote_deleted INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                deleted_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec("CREATE UNIQUE INDEX IF NOT EXISTS uniq_todos_cal_href ON todos(calendar_id, remote_href) WHERE remote_href IS NOT NULL")
        tx.exec("CREATE INDEX IF NOT EXISTS idx_todos_cal_status_due ON todos(calendar_id, status, effective_due_epoch_ms)")
        tx.exec("CREATE INDEX IF NOT EXISTS idx_todos_parent_uid ON todos(calendar_id, parent_uid) WHERE parent_uid IS NOT NULL")

        // 4. 待办 Outbox 与等价恢复不变量表（todo_tag_pairs 只存 content_fp 指纹不存全文）
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_outbox (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                todo_id TEXT NOT NULL UNIQUE REFERENCES todos(id) ON DELETE CASCADE,
                generation INTEGER NOT NULL DEFAULT 1,
                op_kind TEXT NOT NULL,
                target_calendar_id TEXT NOT NULL,
                target_href TEXT,
                old_calendar_id TEXT,
                old_remote_href TEXT,
                old_etag TEXT,
                confirmed_target_href TEXT,
                confirmed_target_ics TEXT,
                confirmed_target_etag TEXT,
                source_deleted INTEGER NOT NULL DEFAULT 0,
                source_delete_etag TEXT,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                next_attempt_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_put_attempts (
                attempt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
                generation INTEGER NOT NULL,
                op_kind TEXT NOT NULL,
                calendar_id TEXT NOT NULL,
                href TEXT NOT NULL,
                icalendar_data TEXT NOT NULL,
                entity_version INTEGER NOT NULL,
                cond_kind TEXT NOT NULL,
                cond_etag TEXT,
                result TEXT NOT NULL,
                direct_etag TEXT,
                created_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec("CREATE INDEX IF NOT EXISTS idx_todo_put_attempts ON todo_put_attempts(todo_id, generation)")
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_tag_pairs (
                todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
                href TEXT NOT NULL,
                etag TEXT NOT NULL,
                content_fp TEXT NOT NULL,
                source TEXT NOT NULL,
                generation INTEGER NOT NULL,
                observed_at_ms INTEGER NOT NULL,
                PRIMARY KEY (todo_id, href, etag)
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_recreate_baselines (
                todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
                href TEXT NOT NULL,
                icalendar_data TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'CONFIRMED',
                PRIMARY KEY (todo_id, href, icalendar_data)
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_shared_paths (
                calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
                path_key TEXT NOT NULL,
                PRIMARY KEY (calendar_id, path_key)
            )""",
        )

        // 5. 重复待办「归档 + 推进」两步幂等操作日志（严禁加 ON DELETE CASCADE 外键）
        tx.exec(
            """CREATE TABLE IF NOT EXISTS todo_recurrence_ops (
                master_todo_id TEXT NOT NULL,
                slot_key TEXT NOT NULL,
                origin_calendar_id TEXT NOT NULL,
                master_uid TEXT NOT NULL,
                master_href TEXT,
                master_etag TEXT,
                master_generation INTEGER NOT NULL,
                origin_rrule TEXT NOT NULL,
                expected_next_due TEXT,
                expected_next_rrule TEXT,
                archive_uid TEXT NOT NULL,
                archive_href TEXT NOT NULL,
                archive_todo_id TEXT,
                archive_etag TEXT,
                archive_content_fp TEXT,
                state TEXT NOT NULL,
                last_error TEXT,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (master_todo_id, slot_key)
            )""",
        )

        // 6. 通讯录集合与联系人表（uid 可空供异常隔离）
        tx.exec(
            """CREATE TABLE IF NOT EXISTS addressbooks (
                id TEXT PRIMARY KEY,
                account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                remote_url TEXT NOT NULL UNIQUE,
                display_name TEXT NOT NULL,
                is_local_readonly INTEGER NOT NULL DEFAULT 0,
                remote_readonly INTEGER NOT NULL DEFAULT 0,
                supports_sync_token INTEGER NOT NULL DEFAULT 0,
                ctag TEXT,
                sync_token TEXT,
                initialized INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contacts (
                id TEXT PRIMARY KEY,
                addressbook_id TEXT NOT NULL REFERENCES addressbooks(id) ON DELETE CASCADE,
                uid TEXT,
                remote_href TEXT,
                etag TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                vcard_data TEXT NOT NULL,
                vcard_version TEXT NOT NULL DEFAULT '3.0',
                quarantine_reason TEXT,
                display_name TEXT NOT NULL DEFAULT '',
                structured_name TEXT,
                phones_json TEXT,
                emails_json TEXT,
                org TEXT,
                title TEXT,
                bday TEXT,
                note TEXT,
                sync_status TEXT NOT NULL DEFAULT 'CLEAN',
                conflict_remote_vcard TEXT,
                conflict_remote_etag TEXT,
                conflict_remote_href TEXT,
                conflict_remote_deleted INTEGER NOT NULL DEFAULT 0,
                system_conflict_snapshot_json TEXT,
                system_conflict_version INTEGER,
                last_error TEXT,
                deleted_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec("CREATE UNIQUE INDEX IF NOT EXISTS uniq_contacts_ab_href ON contacts(addressbook_id, remote_href) WHERE remote_href IS NOT NULL")
        tx.exec("CREATE INDEX IF NOT EXISTS idx_contacts_ab_name ON contacts(addressbook_id, display_name)")

        // 7. 联系人 Outbox 与等价恢复不变量表（contact_tag_pairs 只存 content_fp 指纹不存全文）
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_outbox (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                contact_id TEXT NOT NULL UNIQUE REFERENCES contacts(id) ON DELETE CASCADE,
                generation INTEGER NOT NULL DEFAULT 1,
                op_kind TEXT NOT NULL,
                target_addressbook_id TEXT NOT NULL,
                target_href TEXT,
                old_addressbook_id TEXT,
                old_remote_href TEXT,
                old_etag TEXT,
                confirmed_target_href TEXT,
                confirmed_target_vcard TEXT,
                confirmed_target_etag TEXT,
                source_deleted INTEGER NOT NULL DEFAULT 0,
                source_delete_etag TEXT,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                next_attempt_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_put_attempts (
                attempt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                generation INTEGER NOT NULL,
                op_kind TEXT NOT NULL,
                addressbook_id TEXT NOT NULL,
                href TEXT NOT NULL,
                vcard_data TEXT NOT NULL,
                entity_version INTEGER NOT NULL,
                cond_kind TEXT NOT NULL,
                cond_etag TEXT,
                result TEXT NOT NULL,
                direct_etag TEXT,
                created_at_ms INTEGER NOT NULL
            )""",
        )
        tx.exec("CREATE INDEX IF NOT EXISTS idx_contact_put_attempts ON contact_put_attempts(contact_id, generation)")
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_tag_pairs (
                contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                href TEXT NOT NULL,
                etag TEXT NOT NULL,
                content_fp TEXT NOT NULL,
                source TEXT NOT NULL,
                generation INTEGER NOT NULL,
                observed_at_ms INTEGER NOT NULL,
                PRIMARY KEY (contact_id, href, etag)
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_recreate_baselines (
                contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
                href TEXT NOT NULL,
                vcard_data TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'CONFIRMED',
                PRIMARY KEY (contact_id, href, vcard_data)
            )""",
        )
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_shared_paths (
                addressbook_id TEXT NOT NULL REFERENCES addressbooks(id) ON DELETE CASCADE,
                path_key TEXT NOT NULL,
                PRIMARY KEY (addressbook_id, path_key)
            )""",
        )

        // 8. 通讯录已确认系统基线表
        tx.exec(
            """CREATE TABLE IF NOT EXISTS system_contact_links (
                contact_id TEXT PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
                account_generation INTEGER NOT NULL,
                system_raw_contact_id INTEGER NOT NULL,
                system_source_id TEXT NOT NULL,
                last_system_version INTEGER,
                last_aligned_system_snapshot_json TEXT NOT NULL,
                last_aligned_vcard_data TEXT NOT NULL,
                last_aligned_etag TEXT,
                synced_at_ms INTEGER NOT NULL,
                UNIQUE (account_generation, system_raw_contact_id),
                UNIQUE (account_generation, system_source_id)
            )""",
        )

        // 9. 联系人跨库待确认操作日志
        tx.exec(
            """CREATE TABLE IF NOT EXISTS contact_pending_system_ops (
                contact_id TEXT PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
                account_generation INTEGER NOT NULL,
                op_kind TEXT NOT NULL,
                target_raw_contact_id INTEGER,
                target_source_id TEXT,
                expected_version INTEGER,
                local_generation INTEGER,
                input_system_snapshot_json TEXT,
                candidate_system_snapshot_json TEXT,
                candidate_vcard_data TEXT,
                candidate_etag TEXT,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )""",
        )
    }

    /**
     * v6 → v7 存量回填（防升级后增量拉取漏删）：
     * 1) 对现有 `events` 中符合规范 origin-relative 路径规约的 `remote_href` 幂等回填 `collection_resource_index(component_kind = 'VEVENT')`；
     * 2) 仅当某日历全部 `CLEAN` 事件均具规范 `remote_href` 且已有非空 `sync_token` 时置 `events_initialized = 1`，
     *    否则置 `0` 并清空 `ctag` / `sync_token` 强制下一轮完整重对账。
     */
    private fun backfillV6ToV7(tx: SqlTx) {
        val eventRows = tx.query(
            """SELECT calendar_id, remote_href, etag, updated_at_ms
               FROM events
               WHERE remote_href IS NOT NULL""",
        ) { arrayOf<Any?>(it.string(0), it.string(1), it.stringOrNull(2), it.long(3)) }
        for (row in eventRows) {
            val calId = row[0] as String
            val href = row[1] as String
            if (!isCanonicalOriginRelativeHref(href)) continue
            tx.exec(
                """INSERT OR IGNORE INTO collection_resource_index (calendar_id, remote_href, component_kind, etag, updated_at_ms)
                   VALUES (?, ?, 'VEVENT', ?, ?)""",
                calId, href, row[2], row[3],
            )
        }
        val calendars = tx.query("SELECT id, sync_token FROM calendars") { it.string(0) to it.stringOrNull(1) }
        for ((calId, syncToken) in calendars) {
            val cleanHrefs = tx.query(
                "SELECT remote_href FROM events WHERE calendar_id = ? AND sync_status = 'CLEAN'",
                calId,
            ) { it.stringOrNull(0) }
            val hasInvalidCleanHref = cleanHrefs.any { it == null || !isCanonicalOriginRelativeHref(it) }
            val hasSyncToken = !syncToken.isNullOrBlank()
            if (!hasInvalidCleanHref && hasSyncToken) {
                tx.exec("UPDATE calendars SET events_initialized = 1 WHERE id = ?", calId)
            } else {
                tx.exec("UPDATE calendars SET events_initialized = 0, ctag = NULL, sync_token = NULL WHERE id = ?", calId)
            }
        }
    }

    /** 校验 `remote_href` 是否为安全的已编码 ASCII origin-relative 路径（遵循 Astra P1-6 裁决；无依赖 core.caldav）。 */
    private fun isCanonicalOriginRelativeHref(href: String): Boolean {
        if (href.isEmpty() || !href.startsWith("/") || href.startsWith("//")) return false
        if (href.contains("://") || href.contains('?') || href.contains('#') || href.contains('\\')) return false
        for (ch in href) {
            // 仅允许 ASCII 0x21..0x7E，拒绝字面中文、孤立代理项、空白、控制字符及 OkHttp 需编码的字面字符
            if (ch < '\u0021' || ch > '\u007e') return false
            if (ch == '"' || ch == '<' || ch == '>' || ch == '^' || ch == '`' || ch == '{' || ch == '}') return false
        }
        // 允许内部连续斜杠与尾部斜杠（符合 encodedPath 保留行为），逐段严格解码一次后校验
        for (raw in href.split('/')) {
            val decoded = decodePercentSegment(raw) ?: return false
            if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) return false
            if (decoded.any { it <= '\u001f' || it == '\u007f' }) return false
        }
        return true
    }

    /** 严格解码单个纯 ASCII 路径段的 `%XX` UTF-8 字节序列；非法转义或非法 UTF-8 字节序列返回 null。 */
    private fun decodePercentSegment(segment: String): String? {
        if (!segment.contains('%')) return segment
        val bytes = ByteArray(segment.length)
        var out = 0
        var i = 0
        while (i < segment.length) {
            val ch = segment[i]
            if (ch == '%') {
                if (i + 2 >= segment.length) return null
                val hi = asciiHexDigit(segment[i + 1]) ?: return null
                val lo = asciiHexDigit(segment[i + 2]) ?: return null
                bytes[out++] = ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                bytes[out++] = ch.code.toByte()
                i++
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, 0, out)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun asciiHexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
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
        if (applied == Schema.VERSION) ensureCurrentOnOpen(db)
    }

    /**
     * 每次打开数据库后调用（迁移链之后、或框架因版本号未变而跳过了 onCreate / onUpgrade 时）：在一个事务里幂等补齐
     * 当前版本追加的结构（[Schema.ensureStructure]）。已按旧结构建好的同版本开发库由此补上缺表 / 缺列，版本号与既有数据不动。
     */
    fun ensureCurrentOnOpen(db: SqlDatabase) {
        db.transaction { Schema.ensureStructure(it) }
    }
}
