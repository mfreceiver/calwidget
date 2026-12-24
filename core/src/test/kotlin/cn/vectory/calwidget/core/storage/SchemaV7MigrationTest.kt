package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.sql.SQLException

class SchemaV7MigrationTest {

    private val expectedV7Tables = setOf(
        // v1–v6
        "accounts", "calendars", "events", "sync_outbox", "fired_reminders",
        "sync_put_submissions", "series_removal_guards", "snoozes",
        "sync_recreate_baselines", "sync_shared_paths", "sync_put_attempts",
        "sync_tag_pairs", "sync_move_cohorts",
        // v7
        "collection_resource_index",
        "todos", "todo_outbox", "todo_put_attempts", "todo_tag_pairs",
        "todo_recreate_baselines", "todo_shared_paths", "todo_recurrence_ops", "todo_list_ops",
        "addressbooks", "contacts", "contact_outbox", "contact_put_attempts",
        "contact_tag_pairs", "contact_recreate_baselines", "contact_shared_paths",
        "system_contact_links", "contact_pending_system_ops",
    )

    private val expectedV7Indexes = setOf(
        "idx_events_range", "idx_events_recurring", "idx_events_href", "idx_events_uid",
        "idx_outbox_due", "uniq_events_cal_href", "idx_events_rdate", "idx_put_attempts_event",
        "uniq_todos_cal_href", "idx_todos_cal_status_due", "idx_todos_parent_uid",
        "idx_todo_put_attempts",
        "uniq_contacts_ab_href", "idx_contacts_ab_name",
        "idx_contact_put_attempts",
    )

    private fun tables(db: SqlDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'") { it.string(0) }.toSet()

    private fun indexes(db: SqlDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%'") { it.string(0) }.toSet()

    private fun columns(db: SqlDatabase, table: String): List<String> =
        db.query("PRAGMA table_info($table)") { it.string(1) }

    private fun seedV6AccountAndCalendar(
        tx: SqlTx,
        calId: String,
        url: String,
        ctag: String? = "ctag-$calId",
        syncToken: String? = "tok-$calId",
    ) {
        tx.exec(
            """INSERT OR IGNORE INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms)
               VALUES (?, 'https://dav.example.com/', 'mar', 'Mar', 100, 100)""",
            SINGLE_ACCOUNT_ID,
        )
        tx.exec(
            """INSERT INTO calendars (id, account_id, remote_url, display_name, supports_sync_token, ctag, sync_token, updated_at_ms)
               VALUES (?, ?, ?, ?, 1, ?, ?, 100)""",
            calId, SINGLE_ACCOUNT_ID, url, "日历 $calId", ctag, syncToken,
        )
    }

    private fun insertV6Event(
        tx: SqlTx,
        id: String,
        calId: String,
        uid: String,
        remoteHref: String?,
        etag: String?,
        syncStatus: String = "CLEAN",
        updatedAtMs: Long = 200L,
        deletedAtMs: Long? = null,
    ) {
        tx.exec(
            """INSERT INTO events (id, calendar_id, uid, remote_href, etag, icalendar_data, start_epoch_ms, end_epoch_ms,
                    sync_status, deleted_at_ms, created_at_ms, updated_at_ms, has_rdate)
               VALUES (?, ?, ?, ?, ?, 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 0, 1, ?, ?, 100, ?, 0)""",
            id, calId, uid, remoteHref, etag, syncStatus, deletedAtMs, updatedAtMs,
        )
    }

    @Test
    fun freshInstallMigratesToCurrentVersionWithIntegrityAndConstraints() {
        JdbcSqlDatabase(":memory:").use { db ->
            assertEquals(0, db.userVersion())
            SchemaMigrator.migrate(db)
            assertEquals(11, Schema.VERSION)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedV7Tables, tables(db))
            assertEquals(expectedV7Indexes, indexes(db))
            assertEquals(listOf("ok"), db.query("PRAGMA integrity_check") { it.string(0) })
            assertEquals(listOf(1L), db.query("PRAGMA foreign_keys") { it.long(0) })

            // tag_pairs 只存 content_fp 指纹，不冗余存全文
            assertFalse("icalendar_data" in columns(db, "todo_tag_pairs"))
            assertTrue("content_fp" in columns(db, "todo_tag_pairs"))
            assertFalse("vcard_data" in columns(db, "contact_tag_pairs"))
            assertTrue("content_fp" in columns(db, "contact_tag_pairs"))

            // todo_recurrence_ops 严禁加外键级联
            assertTrue(db.query("PRAGMA foreign_key_list(todo_recurrence_ops)") { it.string(2) }.isEmpty())

            // todos.uid 与 contacts.uid 必须可空
            val todoUidNotNull = db.query("PRAGMA table_info(todos)") { it.string(1) to it.long(3) }.toMap().getValue("uid")
            val contactUidNotNull = db.query("PRAGMA table_info(contacts)") { it.string(1) to it.long(3) }.toMap().getValue("uid")
            assertEquals(0L, todoUidNotNull)
            assertEquals(0L, contactUidNotNull)

            // 重复运行 migrate 幂等
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedV7Tables, tables(db))
        }
    }

    @Test
    fun standardV6MigrationBackfillsIndexAndMarksInitializedCalendar() {
        JdbcSqlDatabase(":memory:").use { db ->
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(6))
            assertEquals(6, db.userVersion())
            db.transaction { tx ->
                seedV6AccountAndCalendar(tx, CAL_A, URL_A, ctag = "ctag-a", syncToken = "tok-a")
                insertV6Event(tx, "e1", CAL_A, "u1", "/cal/a/u1.ics", "etag-1", syncStatus = "CLEAN", updatedAtMs = 300L)
                // 本地新建未上传事件（NEW_LOCAL + NULL href）不阻塞初始化保留
                insertV6Event(tx, "e2", CAL_A, "u2", null, null, syncStatus = "NEW_LOCAL", updatedAtMs = 310L)
                // 仍有 remote_href 的本地删除墓碑回填为 VEVENT 索引
                insertV6Event(tx, "e3", CAL_A, "u3", "/cal/a/u3.ics", "etag-3", syncStatus = "DELETED_LOCAL", updatedAtMs = 320L, deletedAtMs = 320L)
                // 空日历但已有非空 sync_token → 同样保持已初始化
                seedV6AccountAndCalendar(tx, CAL_B, URL_B, ctag = "ctag-b", syncToken = "tok-b")
            }

            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(1, AccountRepository(db).get()!!.accountGeneration)

            val calA = CalendarRepository(db).get(CAL_A)!!
            assertEquals(DeclaredComponents.UNKNOWN, calA.declaredComponents)
            assertTrue(calA.eventsEnabled)
            assertFalse(calA.todosEnabled)
            assertTrue(calA.eventsInitialized)
            assertFalse(calA.todosInitialized)
            assertEquals("ctag-a", calA.ctag)
            assertEquals("tok-a", calA.syncToken)

            val calB = CalendarRepository(db).get(CAL_B)!!
            assertTrue(calB.eventsInitialized)
            assertEquals("tok-b", calB.syncToken)

            val indexRepo = CollectionResourceIndexRepository(db)
            assertEquals(
                listOf(
                    CollectionResourceEntry(CAL_A, "/cal/a/u1.ics", ResourceComponentKind.VEVENT, "etag-1", 300L),
                    CollectionResourceEntry(CAL_A, "/cal/a/u3.ics", ResourceComponentKind.VEVENT, "etag-3", 320L),
                ),
                indexRepo.listByCalendar(CAL_A),
            )
            assertTrue(indexRepo.listByCalendar(CAL_B).isEmpty())
        }
    }

    @Test
    fun v6MigrationResetsCursorWhenCleanEventLacksHrefOrSyncTokenMissing() {
        JdbcSqlDatabase(":memory:").use { db ->
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(6))
            db.transaction { tx ->
                // 日历 A：存在 remote_href = NULL 的 CLEAN 事件
                seedV6AccountAndCalendar(tx, CAL_A, URL_A, ctag = "ctag-a", syncToken = "tok-a")
                insertV6Event(tx, "e-null", CAL_A, "u1", null, null, syncStatus = "CLEAN")
                // 日历 B：存在 remote_href = '   ' 的 CLEAN 事件
                seedV6AccountAndCalendar(tx, CAL_B, URL_B, ctag = "ctag-b", syncToken = "tok-b")
                insertV6Event(tx, "e-blank", CAL_B, "u2", "   ", null, syncStatus = "CLEAN")
                // 日历 R：缺少 sync_token
                seedV6AccountAndCalendar(tx, CAL_R, URL_R, ctag = "ctag-r", syncToken = "  ")
                insertV6Event(tx, "e-ok", CAL_R, "u3", "/cal/r/u3.ics", "etag-3", syncStatus = "CLEAN")
            }

            SchemaMigrator.migrate(db)
            val calendars = CalendarRepository(db)
            for (id in listOf(CAL_A, CAL_B, CAL_R)) {
                val cal = calendars.get(id)!!
                assertFalse("expected eventsInitialized=false for $id", cal.eventsInitialized)
                assertNull("expected ctag cleared for $id", cal.ctag)
                assertNull("expected syncToken cleared for $id", cal.syncToken)
            }
            // 日历 R 的正常 href 仍然回填索引，供下一轮重建完整基线时使用
            assertEquals(
                ResourceComponentKind.VEVENT,
                CollectionResourceIndexRepository(db).get(CAL_R, "/cal/r/u3.ics")?.componentKind,
            )
        }
    }

    @Test
    fun oldV6DevDatabaseMissingExtraV6ObjectsUpgradesIdempotentlyWithoutDataLoss() {
        JdbcSqlDatabase(":memory:").use { db ->
            // 构造停在 v6 但缺少 sync_tag_pairs / sync_move_cohorts / source_deleted / source_delete_etag 的旧开发库
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(5))
            db.transaction { tx ->
                seedV6AccountAndCalendar(tx, CAL_A, URL_A, ctag = "ctag-a", syncToken = "tok-a")
                insertV6Event(tx, "e1", CAL_A, "u1", "/cal/a/u1.ics", "etag-1", syncStatus = "CLEAN")
                tx.exec(
                    """CREATE TABLE sync_put_attempts (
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
                tx.exec("CREATE INDEX idx_put_attempts_event ON sync_put_attempts(event_id, generation)")
                tx.exec("ALTER TABLE sync_put_submissions ADD COLUMN attempt_no INTEGER")
                tx.exec("ALTER TABLE sync_put_submissions ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
                tx.exec("ALTER TABLE sync_put_submissions ADD COLUMN confirmed INTEGER NOT NULL DEFAULT 0")
                tx.exec("ALTER TABLE sync_outbox ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
                tx.exec("ALTER TABLE sync_outbox ADD COLUMN confirmed_target_href TEXT")
                tx.exec("ALTER TABLE sync_outbox ADD COLUMN confirmed_target_ics TEXT")
                tx.exec("ALTER TABLE sync_outbox ADD COLUMN confirmed_target_etag TEXT")
                tx.exec("ALTER TABLE sync_recreate_baselines ADD COLUMN kind TEXT NOT NULL DEFAULT 'LEGACY'")
                tx.exec("INSERT INTO sync_outbox(event_id, op_kind, target_calendar_id, created_at_ms) VALUES ('e1', 'UPDATE', ?, 10)", CAL_A)
                tx.exec("PRAGMA user_version = 6")
            }

            assertFalse("sync_tag_pairs" in tables(db))
            assertFalse("sync_move_cohorts" in tables(db))
            assertFalse("source_deleted" in columns(db, "sync_outbox"))

            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedV7Tables, tables(db))
            assertTrue("source_deleted" in columns(db, "sync_outbox"))
            assertTrue("source_delete_etag" in columns(db, "sync_outbox"))
            assertTrue("content_fp" in columns(db, "sync_tag_pairs"))
            // 既有数据完整保留
            assertEquals(listOf("e1"), db.query("SELECT id FROM events") { it.string(0) })
            assertEquals(listOf("e1"), db.query("SELECT event_id FROM sync_outbox") { it.string(0) })
            assertTrue(CalendarRepository(db).get(CAL_A)!!.eventsInitialized)
            assertEquals(
                ResourceComponentKind.VEVENT,
                CollectionResourceIndexRepository(db).get(CAL_A, "/cal/a/u1.ics")?.componentKind,
            )

            // 再次 ensureCurrentOnOpen / migrate 保持幂等
            SchemaMigrator.ensureCurrentOnOpen(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedV7Tables, tables(db))
        }
    }

    @Test
    fun accountGenerationAndCalendarChannelFlagsAndCursorCasWorkAtomically() {
        openInMemorySchema().use { db ->
            var now = 1_000L
            val accounts = AccountRepository(db) { now }
            val calendars = CalendarRepository(db) { now }

            accounts.upsert(account())
            assertEquals(1, accounts.get()!!.accountGeneration)
            assertEquals(2, accounts.incrementAccountGeneration())
            assertEquals(3, accounts.incrementAccountGeneration())
            assertEquals(3, accounts.get()!!.accountGeneration)

            calendars.upsert(
                calendar(CAL_A, URL_A).copy(
                    ctag = "c1",
                    syncToken = "t1",
                    declaredComponents = DeclaredComponents.UNKNOWN,
                    eventsEnabled = true,
                    todosEnabled = false,
                    eventsInitialized = true,
                    todosInitialized = true,
                ),
            )

            // updateDiscoveredMeta 可选更新 declaredComponents，不触碰游标与初始化状态
            now = 2_000L
            val discovered = calendars.updateDiscoveredMeta(
                CAL_A, "混合日历", "#ABCDEF", remoteReadonly = false, declaredComponents = DeclaredComponents.BOTH,
            )!!
            assertEquals(DeclaredComponents.BOTH, discovered.declaredComponents)
            assertEquals("c1", discovered.ctag)
            assertEquals("t1", discovered.syncToken)
            assertTrue(discovered.eventsInitialized)
            // 不传 declaredComponents 时保留原值
            val discoveredKeep = calendars.updateDiscoveredMeta(CAL_A, "混合日历2", "#ABCDEF", remoteReadonly = false)!!
            assertEquals(DeclaredComponents.BOTH, discoveredKeep.declaredComponents)

            // todosEnabled 0 → 1：todosInitialized 原子重置为 false，eventsInitialized 不变
            now = 3_000L
            val enabledTodos = calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = true)!!
            assertTrue(enabledTodos.eventsEnabled)
            assertTrue(enabledTodos.todosEnabled)
            assertTrue(enabledTodos.eventsInitialized)
            assertFalse(enabledTodos.todosInitialized)

            // CAS 全部匹配 → 提交成功
            now = 4_000L
            val committed = calendars.commitPullCursorCas(
                id = CAL_A,
                expectedSyncToken = "t1",
                expectedCtag = "c1",
                expectedEventsEnabled = true,
                expectedTodosEnabled = true,
                expectedEventsInitialized = true,
                expectedTodosInitialized = false,
                newSupportsSyncToken = true,
                newCtag = "c2",
                newSyncToken = "t2",
                newEventsInitialized = true,
                newTodosInitialized = true,
                expectedChannelRevision = enabledTodos.channelRevision,
            )
            assertTrue(committed)
            val afterCommit = calendars.get(CAL_A)!!
            assertEquals("c2", afterCommit.ctag)
            assertEquals("t2", afterCommit.syncToken)
            assertTrue(afterCommit.todosInitialized)

            // 模拟拉取期间从 todosInitialized=false 出发的完整 ABA 切换（true -> false -> true，6 个布尔/串完全相同，仅 channelRevision 递增）
            val seededUnsub = calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = false)!!
            val beforeAba = calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = true)!!
            assertFalse(beforeAba.todosInitialized)
            assertEquals(seededUnsub.channelRevision + 1L, beforeAba.channelRevision)
            calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = false)
            val afterAba = calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = true)!!
            assertFalse(afterAba.todosInitialized)
            assertEquals(beforeAba.channelRevision + 2L, afterAba.channelRevision)

            val fullAbaRejected = calendars.commitPullCursorCas(
                id = CAL_A,
                expectedSyncToken = beforeAba.syncToken,
                expectedCtag = beforeAba.ctag,
                expectedEventsEnabled = beforeAba.eventsEnabled,
                expectedTodosEnabled = beforeAba.todosEnabled,
                expectedEventsInitialized = beforeAba.eventsInitialized,
                expectedTodosInitialized = beforeAba.todosInitialized,
                newSupportsSyncToken = true,
                newCtag = "c3",
                newSyncToken = "t3",
                newEventsInitialized = true,
                newTodosInitialized = true,
                expectedChannelRevision = beforeAba.channelRevision,
            )
            assertFalse(fullAbaRejected)
            assertEquals("t2", calendars.get(CAL_A)!!.syncToken)
            assertEquals("c2", calendars.get(CAL_A)!!.ctag)

            // keepCursorResetIf 命中且 CAS 匹配 → 同事务清空游标（恢复原语义）
            val resetByCallback = calendars.commitPullCursorCas(
                id = CAL_A,
                expectedSyncToken = afterAba.syncToken,
                expectedCtag = afterAba.ctag,
                expectedEventsEnabled = afterAba.eventsEnabled,
                expectedTodosEnabled = afterAba.todosEnabled,
                expectedEventsInitialized = afterAba.eventsInitialized,
                expectedTodosInitialized = afterAba.todosInitialized,
                newSupportsSyncToken = true,
                newCtag = "c3",
                newSyncToken = "t3",
                newEventsInitialized = true,
                newTodosInitialized = true,
                expectedChannelRevision = afterAba.channelRevision,
                keepCursorResetIf = { true },
            )
            assertFalse(resetByCallback)
            assertNull(calendars.get(CAL_A)!!.ctag)
            assertNull(calendars.get(CAL_A)!!.syncToken)

            // 恢复游标供后续 tokenMismatch 检查
            calendars.upsert(afterAba)

            // Astra P1-6 裁决：8 组必测路径（已编码 ASCII + 严格 UTF-8 解码）通过真实 SQLite v6→v7 迁移逐项断言
            val validHrefs = listOf(
                "/cal/%E6%97%A5%61.ics",
                "/cal/a%20b%23%3f%25.ics",
                "/cal//a/",
            )
            for (okHref in validHrefs) {
                JdbcSqlDatabase(":memory:").use { okDb ->
                    SchemaMigrator.migrate(okDb, Schema.MIGRATIONS.take(6))
                    okDb.transaction { tx ->
                        seedV6AccountAndCalendar(tx, CAL_A, URL_A, ctag = "ctag-ok", syncToken = "tok-ok")
                        insertV6Event(tx, "e-ok", CAL_A, "u-ok", okHref, "etag-ok", syncStatus = "CLEAN")
                    }
                    SchemaMigrator.migrate(okDb)
                    val migrated = CalendarRepository(okDb).get(CAL_A)!!
                    assertTrue("okHref=$okHref", migrated.eventsInitialized)
                    assertEquals("okHref=$okHref", "ctag-ok", migrated.ctag)
                    assertEquals("okHref=$okHref", "tok-ok", migrated.syncToken)
                    assertEquals(
                        "okHref=$okHref",
                        ResourceComponentKind.VEVENT,
                        CollectionResourceIndexRepository(okDb).get(CAL_A, okHref)?.componentKind,
                    )
                }
            }

            val rejectedHrefs = listOf(
                "../escape.ics",
                "/dav/%2e%2e/escape.ics",
                "/dav/./a.ics",
                "/cal/日%61.ics",
                "/cal/日日%61.ics",
                "/cal/\uD800a.ics",
                "/cal/%FF",
                "/cal/%C0%AF",
                "/cal/%E6%97",
                "/cal/%ED%A0%80",
                "/cal/%",
                "/cal/%2",
                "/cal/%GG",
                "/cal/%00",
                "/cal/%1F",
                "/cal/%7F",
                "/cal/%2f",
                "/cal/%5C",
                "/cal/.%2e",
                "/cal/%2E",
                "//cal/a",
                "/cal/a\"b.ics",
            )
            for (badHref in rejectedHrefs) {
                JdbcSqlDatabase(":memory:").use { badDb ->
                    SchemaMigrator.migrate(badDb, Schema.MIGRATIONS.take(6))
                    badDb.transaction { tx ->
                        seedV6AccountAndCalendar(tx, CAL_A, URL_A, ctag = "ctag-bad", syncToken = "tok-bad")
                        insertV6Event(tx, "e-bad", CAL_A, "u-bad", badHref, "etag-bad", syncStatus = "CLEAN")
                    }
                    SchemaMigrator.migrate(badDb)
                    val migrated = CalendarRepository(badDb).get(CAL_A)!!
                    assertFalse("badHref=$badHref", migrated.eventsInitialized)
                    assertNull("badHref=$badHref", migrated.ctag)
                    assertNull("badHref=$badHref", migrated.syncToken)
                    assertNull("badHref=$badHref", CollectionResourceIndexRepository(badDb).get(CAL_A, badHref))
                }
            }

            // token 变更或 keepCursorResetIf 触发均拒绝提交
            val tokenMismatch = calendars.commitPullCursorCas(
                id = CAL_A,
                expectedSyncToken = "stale-token",
                expectedCtag = "c2",
                expectedEventsEnabled = true,
                expectedTodosEnabled = true,
                expectedEventsInitialized = true,
                expectedTodosInitialized = false,
                newSupportsSyncToken = true,
                newCtag = "c4",
                newSyncToken = "t4",
                newEventsInitialized = true,
                newTodosInitialized = true,
                expectedChannelRevision = afterAba.channelRevision,
            )
            assertFalse(tokenMismatch)
            assertEquals("t2", calendars.get(CAL_A)!!.syncToken)

            val callbackRejected = calendars.commitPullCursorCas(
                id = CAL_A,
                expectedSyncToken = "t2",
                expectedCtag = "c2",
                expectedEventsEnabled = true,
                expectedTodosEnabled = true,
                expectedEventsInitialized = true,
                expectedTodosInitialized = false,
                newSupportsSyncToken = true,
                newCtag = "c4",
                newSyncToken = "t4",
                newEventsInitialized = true,
                newTodosInitialized = true,
                expectedChannelRevision = afterAba.channelRevision,
                keepCursorResetIf = { true },
            )
            assertFalse(callbackRejected)
            assertNull(calendars.get(CAL_A)!!.syncToken)
            assertNull(calendars.get(CAL_A)!!.ctag)

            // eventsEnabled 0 → 1 重置 eventsInitialized
            calendars.updateChannelFlags(CAL_A, eventsEnabled = false, todosEnabled = true)
            val reenabledEvents = calendars.updateChannelFlags(CAL_A, eventsEnabled = true, todosEnabled = true)!!
            assertFalse(reenabledEvents.eventsInitialized)
        }
    }

    @Test
    fun collectionResourceIndexCrudRoundTrip() {
        openInMemorySchema().use { db ->
            AccountRepository(db).upsert(account())
            CalendarRepository(db).upsert(calendar(CAL_A, URL_A))
            CalendarRepository(db).upsert(calendar(CAL_B, URL_B))
            val repo = CollectionResourceIndexRepository(db) { 500L }

            assertNull(repo.get(CAL_A, "/cal/a/1.ics"))
            repo.upsert(CAL_A, "/cal/a/1.ics", ResourceComponentKind.VEVENT, "e1")
            repo.upsert(CAL_A, "/cal/a/2.ics", ResourceComponentKind.VTODO, "e2", updatedAtMs = 600L)
            repo.upsert(CAL_A, "/cal/a/1.ics", ResourceComponentKind.MIXED_UNSUPPORTED, "e1-new", updatedAtMs = 700L)
            repo.upsert(CAL_B, "/cal/b/1.ics", ResourceComponentKind.UNKNOWN, null)

            assertEquals(
                CollectionResourceEntry(CAL_A, "/cal/a/1.ics", ResourceComponentKind.MIXED_UNSUPPORTED, "e1-new", 700L),
                repo.get(CAL_A, "/cal/a/1.ics"),
            )
            assertEquals(2, repo.listByCalendar(CAL_A).size)

            repo.delete(CAL_A, "/cal/a/2.ics")
            assertNull(repo.get(CAL_A, "/cal/a/2.ics"))
            assertEquals(1, repo.listByCalendar(CAL_A).size)

            val replaced = listOf(
                CollectionResourceEntry(CAL_A, "/cal/a/3.ics", ResourceComponentKind.VTODO, "e3", 800L),
                CollectionResourceEntry(CAL_A, "/cal/a/4.ics", ResourceComponentKind.VEVENT, "e4", 900L),
            )
            repo.replaceAllForCalendar(CAL_A, replaced)
            assertEquals(replaced, repo.listByCalendar(CAL_A))
            assertEquals(1, repo.listByCalendar(CAL_B).size)

            // 跨集合条目必须拒绝
            try {
                repo.replaceAllForCalendar(
                    CAL_A,
                    listOf(CollectionResourceEntry(CAL_B, "/cal/b/wrong.ics", ResourceComponentKind.VEVENT, null, 1L)),
                )
                fail("expected IllegalArgumentException")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains(CAL_A))
            }

            repo.deleteByCalendar(CAL_A)
            assertTrue(repo.listByCalendar(CAL_A).isEmpty())
            assertEquals(1, repo.listByCalendar(CAL_B).size)
        }
    }

    @Test
    fun recurrenceOpsSurviveTodoDeletionAndSystemLinksEnforcePerGenerationUniqueness() {
        openInMemorySchema().use { db ->
            AccountRepository(db).upsert(account())
            CalendarRepository(db).upsert(calendar(CAL_A, URL_A))

            // 1. todos.uid 可空，且删除 todos 行时 todo_recurrence_ops 不得级联删除
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO todos (id, calendar_id, uid, icalendar_data, created_at_ms, updated_at_ms)
                       VALUES ('t-no-uid', ?, NULL, 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 1, 1)""",
                    CAL_A,
                )
                tx.exec(
                    """INSERT INTO todos (id, calendar_id, uid, icalendar_data, created_at_ms, updated_at_ms)
                       VALUES ('t-master', ?, 'master-uid', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 1, 1)""",
                    CAL_A,
                )
                tx.exec(
                    """INSERT INTO todo_recurrence_ops (
                            master_todo_id, slot_key, origin_calendar_id, master_uid, master_generation,
                            origin_rrule, archive_uid, archive_href, state, created_at_ms, updated_at_ms
                       ) VALUES (
                            't-master', 'D:2026-12-20', ?, 'master-uid', 1,
                            'FREQ=DAILY', 'arch-uid', '/cal/a/arch-uid.ics', 'PENDING', 1, 1
                       )""",
                    CAL_A,
                )
                tx.exec("DELETE FROM todos WHERE id = 't-master'")
            }
            assertEquals(
                listOf("t-master|D:2026-12-20"),
                db.query("SELECT master_todo_id || '|' || slot_key FROM todo_recurrence_ops") { it.string(0) },
            )

            // 2. contacts.uid 可空，system_contact_links 在同 account_generation 下强制唯一、跨代次可共存
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO addressbooks (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('ab1', ?, 'https://dav.example.com/ab/1/', '通讯录', 1)""",
                    SINGLE_ACCOUNT_ID,
                )
                for (id in listOf("c1", "c2", "c3")) {
                    tx.exec(
                        """INSERT INTO contacts (id, addressbook_id, uid, vcard_data, created_at_ms, updated_at_ms)
                           VALUES (?, 'ab1', NULL, 'BEGIN:VCARD\r\nVERSION:3.0\r\nEND:VCARD\r\n', 1, 1)""",
                        id,
                    )
                }
                tx.exec(
                    """INSERT INTO system_contact_links (
                            contact_id, account_generation, system_raw_contact_id, system_source_id,
                            last_aligned_system_snapshot_json, last_aligned_vcard_data, synced_at_ms
                       ) VALUES ('c1', 1, 1001, 'src-1001', '{}', 'BEGIN:VCARD\r\nEND:VCARD\r\n', 1)""",
                )
                // 跨代次复用相同的 system_raw_contact_id 与 system_source_id 允许共存
                tx.exec(
                    """INSERT INTO system_contact_links (
                            contact_id, account_generation, system_raw_contact_id, system_source_id,
                            last_aligned_system_snapshot_json, last_aligned_vcard_data, synced_at_ms
                       ) VALUES ('c2', 2, 1001, 'src-1001', '{}', 'BEGIN:VCARD\r\nEND:VCARD\r\n', 2)""",
                )
            }

            // 同代次重复 system_raw_contact_id 冲突
            try {
                db.transaction { tx ->
                    tx.exec(
                        """INSERT INTO system_contact_links (
                                contact_id, account_generation, system_raw_contact_id, system_source_id,
                                last_aligned_system_snapshot_json, last_aligned_vcard_data, synced_at_ms
                           ) VALUES ('c3', 1, 1001, 'src-unique', '{}', 'BEGIN:VCARD\r\nEND:VCARD\r\n', 3)""",
                    )
                }
                fail("expected SQLException for duplicate (account_generation, system_raw_contact_id)")
            } catch (e: SQLException) {
                assertTrue(e.message!!.contains("UNIQUE"))
            }

            // 同代次重复 system_source_id 冲突
            try {
                db.transaction { tx ->
                    tx.exec(
                        """INSERT INTO system_contact_links (
                                contact_id, account_generation, system_raw_contact_id, system_source_id,
                                last_aligned_system_snapshot_json, last_aligned_vcard_data, synced_at_ms
                           ) VALUES ('c3', 1, 9999, 'src-1001', '{}', 'BEGIN:VCARD\r\nEND:VCARD\r\n', 3)""",
                    )
                }
                fail("expected SQLException for duplicate (account_generation, system_source_id)")
            } catch (e: SQLException) {
                assertTrue(e.message!!.contains("UNIQUE"))
            }
        }
    }
}
