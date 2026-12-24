package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v7 → v8（docs/DESIGN.md §14.3）迁移验收：四个新列、`todo_compat` 的 LEGACY 回填矩阵、重复打开不重复执行回填 UPDATE，
 * 以及 v8 库重开后的仓储读写（`todo_compat` / `remote_missing` 投影与 INSERT）。
 */
class SchemaV8MigrationTest {

    private fun columns(db: SqlDatabase, table: String): List<String> =
        db.query("PRAGMA table_info($table)") { it.string(1) }

    private fun seedV7(tx: SqlTx) {
        tx.exec(
            """INSERT OR IGNORE INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms)
               VALUES (?, 'https://dav.example.com/', 'mar', 'Mar', 100, 100)""",
            SINGLE_ACCOUNT_ID,
        )
    }

    /** v7 库里的 calendars 行（v7 DDL 尚无 todo_compat / remote_missing）。 */
    private fun seedV7Calendar(tx: SqlTx, id: String, declared: String, eventsEnabled: Int = 1, todosEnabled: Int = 0) {
        tx.exec(
            """INSERT INTO calendars (id, account_id, remote_url, display_name, supports_sync_token, events_enabled, todos_enabled,
                   declared_components, ctag, updated_at_ms)
               VALUES (?, ?, ?, ?, 1, ?, ?, ?, 'ctag-$id', 100)""",
            id, SINGLE_ACCOUNT_ID, "/dav/$id/", "清单 $id", eventsEnabled, todosEnabled, declared,
        )
    }

    private fun seedV7Todo(tx: SqlTx, id: String, calId: String, status: String = "CLEAN", deletedAtMs: Long? = null) {
        tx.exec(
            """INSERT INTO todos (id, calendar_id, uid, remote_href, etag, icalendar_data, summary, sync_status, deleted_at_ms,
                   created_at_ms, updated_at_ms)
               VALUES (?, ?, ?, ?, 'etag', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', '任务', ?, ?, 100, 100)""",
            id, calId, "uid-$id", "/dav/$calId/$id.ics", status, deletedAtMs,
        )
    }

    private fun compatOf(db: SqlDatabase, id: String): String =
        db.query("SELECT todo_compat FROM calendars WHERE id = ?", id) { it.string(0) }.single()

    private fun migrateV7Db(block: (SqlTx) -> Unit): SqlDatabase {
        val db = JdbcSqlDatabase(":memory:")
        SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(7))
        assertEquals(7, db.userVersion())
        db.transaction(block)
        return db
    }

    @Test
    fun freshInstallMigratesToV8WithNewColumnsAndDefaults() {
        JdbcSqlDatabase(":memory:").use { db ->
            SchemaMigrator.migrate(db)
            assertEquals(11, Schema.VERSION)
            assertEquals(Schema.VERSION, db.userVersion())
            val calendarColumns = columns(db, "calendars")
            assertTrue(calendarColumns.containsAll(listOf("declared_components", "channel_revision", "todo_compat", "remote_missing")))
            assertTrue(columns(db, "addressbooks").containsAll(listOf("is_visible", "local_color")))
            assertEquals(listOf("ok"), db.query("PRAGMA integrity_check") { it.string(0) })

            db.transaction { seedV7(it) }
            val repo = CalendarRepository(db)
            val cal = repo.upsert(calendar("cal-new", "/dav/new/"))
            val row = repo.get("cal-new")!!
            assertEquals(TodoCompat.OFF, row.todoCompat)
            assertFalse(row.remoteMissing)
            assertEquals(TodoCompat.ON, repo.updateTodoCompat("cal-new", TodoCompat.ON)!!.todoCompat)
            assertTrue(repo.markRemoteMissing("cal-new", true)!!.remoteMissing)
            // 只置位：清除只能经明确结论入口，markRemoteMissing(false) 零写入
            assertTrue(repo.markRemoteMissing("cal-new", false)!!.remoteMissing)
            // 重复打开（ensureCurrentOnOpen）幂等：列不重复、版本不变
            SchemaMigrator.ensureCurrentOnOpen(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(calendarColumns, columns(db, "calendars"))
        }
    }

    @Test
    fun legacyBackfillMatrixOnlyTouchesUnverifiedOrLegacyMixedRowsWithTodos() {
        migrateV7Db { tx ->
            seedV7(tx)
            seedV7Calendar(tx, "c-unknown-on", "UNKNOWN", todosEnabled = 1)
            seedV7Calendar(tx, "c-unknown-off-rows", "UNKNOWN", todosEnabled = 0)
            seedV7Todo(tx, "t1", "c-unknown-off-rows")
            seedV7Calendar(tx, "c-unknown-off-deleted", "UNKNOWN", todosEnabled = 0)
            seedV7Todo(tx, "t2", "c-unknown-off-deleted", status = "DELETED_LOCAL", deletedAtMs = 50L)
            seedV7Calendar(tx, "c-unknown-off-empty", "UNKNOWN", todosEnabled = 0)
            seedV7Calendar(tx, "c-legacy-mixed-on", "VEVENT,VTODO", todosEnabled = 1)
            seedV7Calendar(tx, "c-legacy-mixed-rows", "VEVENT,VTODO", todosEnabled = 0)
            seedV7Todo(tx, "t3", "c-legacy-mixed-rows")
            // 注意：declared_components 的列值是单一字面量 "VEVENT,VTODO"（旧 BOTH 的存储键），不是两个值；
            // "VEVENT" 行（纯日程）不在回填范围——契约 §4 的 IN ('UNKNOWN','VEVENT,VTODO') 按字面量匹配。
            seedV7Calendar(tx, "c-vevent-on", "VEVENT", todosEnabled = 1)
            seedV7Todo(tx, "t4", "c-vevent-on")
            seedV7Calendar(tx, "c-vtodo-on", "VTODO", todosEnabled = 1)
            seedV7Calendar(tx, "c-both-on", "VEVENT,VTODO", eventsEnabled = 0, todosEnabled = 1)
        }.use { db ->
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals("LEGACY", compatOf(db, "c-unknown-on"))
            assertEquals("LEGACY", compatOf(db, "c-unknown-off-rows"))
            assertEquals("LEGACY", compatOf(db, "c-unknown-off-deleted"))
            assertEquals("OFF", compatOf(db, "c-unknown-off-empty"))
            assertEquals("LEGACY", compatOf(db, "c-legacy-mixed-on"))
            assertEquals("LEGACY", compatOf(db, "c-legacy-mixed-rows"))
            assertEquals("OFF", compatOf(db, "c-vevent-on"))
            assertEquals("OFF", compatOf(db, "c-vtodo-on"))
            assertEquals("LEGACY", compatOf(db, "c-both-on"))
            // 回填不改写通道开关与游标
            val on = CalendarRepository(db).get("c-unknown-on")!!
            assertTrue(on.eventsEnabled)
            assertTrue(on.todosEnabled)
            assertEquals(TodoCompat.LEGACY, on.todoCompat)
            assertFalse(on.remoteMissing)
            assertEquals("ctag-c-unknown-on", on.ctag)
        }
    }

    @Test
    fun reopeningV8DatabaseDoesNotRerunLegacyBackfill() {
        migrateV7Db { tx ->
            seedV7(tx)
            seedV7Calendar(tx, "c-a", "UNKNOWN", todosEnabled = 1)
            seedV7Calendar(tx, "c-b", "UNKNOWN", todosEnabled = 1)
        }.use { db ->
            SchemaMigrator.migrate(db)
            assertEquals("LEGACY", compatOf(db, "c-a"))
            assertEquals("LEGACY", compatOf(db, "c-b"))
            // 用户随后关闭兼容（迁移只能写入 LEGACY，用户只能写 ON/OFF）后再次打开：不得被回填覆盖回 LEGACY
            db.transaction { tx ->
                tx.exec("UPDATE calendars SET todo_compat = 'OFF' WHERE id = 'c-a'")
                tx.exec("UPDATE calendars SET declared_components = 'UNKNOWN', todos_enabled = 1 WHERE id = 'c-b'")
            }
            SchemaMigrator.ensureCurrentOnOpen(db)
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals("OFF", compatOf(db, "c-a"))
            assertEquals("LEGACY", compatOf(db, "c-b"))
        }
    }

    @Test
    fun todoCompatUpdatesOnlyTodoChannelAndRejectsLegacyFromCaller() {
        openInMemorySchema().use { db ->
            AccountRepository(db) { 0L }.upsert(account())
            val repo = CalendarRepository(db)
            repo.upsert(calendar("cal-x", "/dav/x/"))
            try {
                repo.updateTodoCompat("cal-x", TodoCompat.LEGACY)
                throw AssertionError("LEGACY 只能由迁移写入")
            } catch (e: IllegalArgumentException) {
                // expected
            }
            val legacy = repo.upsert(
                calendar("cal-y", "/dav/y/").copy(
                    todoCompat = TodoCompat.LEGACY, todosEnabled = true, todosInitialized = true, eventsInitialized = true,
                ),
            )
            assertTrue(legacy.eventsEnabled)
            val off = repo.updateTodoCompat("cal-y", TodoCompat.OFF)!!
            assertEquals(TodoCompat.OFF, off.todoCompat)
            assertFalse(off.todosEnabled)
            assertTrue(off.eventsEnabled)
            assertEquals(1L, off.channelRevision)
            val on = repo.updateTodoCompat("cal-y", TodoCompat.ON)!!
            assertTrue(on.todosEnabled)
            assertFalse(on.todosInitialized)
            assertTrue(on.eventsInitialized)
            assertEquals(2L, on.channelRevision)
            val frozen = repo.upsert(calendar("cal-z", "/dav/z/")).let { repo.markRemoteMissing(it.id, true)!! }
            assertNull("删除中（remote_missing）的清单不得改写兼容", repo.updateTodoCompat(frozen.id, TodoCompat.ON))
            assertNull("删除中（remote_missing）的清单不得改写通道", repo.updateChannelFlags(frozen.id, false, false))
            assertTrue(repo.get(frozen.id)!!.remoteMissing)
            assertTrue(repo.get(frozen.id)!!.eventsEnabled)
        }
    }

    @Test
    fun remoteMissingAndFrozenRowsSurviveReopenAndBlockDependentWrites() {
        openInMemorySchema().use { db ->
            AccountRepository(db) { 0L }.upsert(account())
            val repo = CalendarRepository(db)
            val cal = repo.upsert(calendar("cal-f", "/dav/f/"))
            db.transaction { tx ->
                tx.exec("UPDATE calendars SET todo_compat = 'LEGACY' WHERE id = ?", cal.id)
            }
            val frozen = repo.markRemoteMissing(cal.id, true)!!
            assertTrue(frozen.remoteMissing)
            assertEquals(TodoCompat.LEGACY, frozen.todoCompat)
            // 普通发现（重新发现到同一 remote_url）只刷新远端颜色：冻结行的身份字段、兼容位与冻结位均不被改写
            val rediscovered = repo.updateDiscoveredMeta(
                id = cal.id,
                displayName = "新名字",
                remoteColor = "#112233",
                remoteReadonly = true,
                declaredComponents = DeclaredComponents.BOTH,
                todoCompat = TodoCompat.LEGACY,
            )!!
            assertTrue(rediscovered.remoteMissing)
            assertEquals("日历 cal-f", rediscovered.displayName)
            assertEquals("#112233", rediscovered.remoteColor)
            assertEquals(TodoCompat.LEGACY, rediscovered.todoCompat)
            assertFalse(rediscovered.remoteReadonly)
            // 整行 upsert 与本地标志编辑均不得覆盖冻结位或改写冻结行
            assertTrue(repo.upsert(cal.copy(displayName = "覆盖", remoteMissing = false)).remoteMissing)
            assertNull(repo.updateLocalFlags(cal.id, isVisible = false, isLocalReadonly = true, localColor = "#000000"))
            assertEquals("日历 cal-f", repo.get(cal.id)!!.displayName)
            // 专用解冻入口：身份（账户/路径/置位时确认名称）任一不符拒绝；一致时清除冻结且保留本地值
            db.transaction { tx ->
                assertFalse(repo.clearRemoteMissingVerified(tx, cal.id, SINGLE_ACCOUNT_ID, "/dav/other/", "日历 cal-f"))
                assertFalse(repo.clearRemoteMissingVerified(tx, cal.id, "other-account", "/dav/f/", "日历 cal-f"))
                assertFalse(repo.clearRemoteMissingVerified(tx, cal.id, SINGLE_ACCOUNT_ID, "/dav/f/", "新名字"))
                assertTrue(repo.get(tx, cal.id)!!.remoteMissing)
                assertTrue(repo.clearRemoteMissingVerified(tx, cal.id, SINGLE_ACCOUNT_ID, "/dav/f/", "日历 cal-f"))
            }
            val thawed = repo.get(cal.id)!!
            assertFalse(thawed.remoteMissing)
            assertEquals("日历 cal-f", thawed.displayName)
            assertEquals(TodoCompat.LEGACY, thawed.todoCompat)
            assertTrue(repo.markRemoteMissing(cal.id, true)!!.remoteMissing)
            // 事务内置位与清除
            db.transaction { tx ->
                assertTrue(repo.markRemoteMissing(tx, cal.id, true))
                assertFalse(repo.markRemoteMissing(tx, "missing-id", true))
                assertTrue(CalendarRepository(db).get(cal.id)!!.remoteMissing)
            }
            assertTrue(repo.markRemoteMissing(cal.id, false)!!.remoteMissing)
            db.transaction { tx ->
                assertFalse(repo.markRemoteMissing(tx, cal.id, false))
                assertTrue(repo.clearRemoteMissingVerified(tx, cal.id, SINGLE_ACCOUNT_ID, "/dav/f/", "日历 cal-f"))
                // 解除冻结后：不存在的行 / 未冻结的行不得清理
                assertFalse(repo.deleteEmptyFrozen(tx, "other-id", "/dav/f/"))
                assertFalse(repo.deleteEmptyFrozen(tx, cal.id, "/dav/f/"))
            }
        }
    }
}
