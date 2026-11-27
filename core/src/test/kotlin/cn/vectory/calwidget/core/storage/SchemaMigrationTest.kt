package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SchemaMigrationTest {

    private val expectedObjects = setOf(
        "accounts", "calendars", "events", "sync_outbox", "fired_reminders",
        "idx_events_range", "idx_events_recurring", "idx_events_href", "idx_events_uid", "idx_outbox_due", "uniq_events_cal_href",
    )

    private fun objects(db: SqlDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'") { it.string(0) }.toSet()

    @Test
    fun freshDatabaseMigratesFrom0To1AndCreatesEveryDdlObject() {
        JdbcSqlDatabase(":memory:").use { db ->
            assertEquals(0, db.userVersion())
            SchemaMigrator.migrate(db)
            assertEquals(1, db.userVersion())
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
            // 逐表列定义存在（抽样校验关键列）
            val eventCols = db.query("PRAGMA table_info(events)") { it.string(1) }
            assertTrue(eventCols.containsAll(listOf("conflict_remote_ics", "conflict_remote_deleted", "deleted_at_ms", "recurrence_id")))
            assertEquals(27, eventCols.size)
            val outboxCols = db.query("PRAGMA table_info(sync_outbox)") { it.string(1) }
            assertEquals(listOf("id", "event_id", "op_kind", "target_calendar_id", "target_href", "old_calendar_id", "old_remote_href", "old_etag", "attempt_count", "last_error", "next_attempt_at_ms", "created_at_ms"), outboxCols)
            val fk = db.query("PRAGMA foreign_key_list(events)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) }
            assertEquals(listOf("calendars->id/CASCADE"), fk)
        }
    }

    @Test
    fun reopeningMigratedDatabaseIsNoOp() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val file: File = folder.newFile("cal.db")
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                db.transaction { tx -> tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('k', 1)") }
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(1, db.userVersion())
                SchemaMigrator.migrate(db)
                assertEquals(1, db.userVersion())
                assertEquals(expectedObjects, objects(db))
                assertEquals(listOf("k"), db.query("SELECT reminder_key FROM fired_reminders") { it.string(0) })
            }
        } finally {
            folder.delete()
        }
    }

    @Test
    fun userVersionAboveSupportedThrows() {
        JdbcSqlDatabase(":memory:").use { db ->
            db.transaction { tx -> tx.exec("PRAGMA user_version = 2") }
            try {
                SchemaMigrator.migrate(db)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("数据库版本 2 高于应用支持的 1", e.message)
            }
        }
    }

    @Test
    fun failingMigrationRollsBackDdlAndVersion() {
        JdbcSqlDatabase(":memory:").use { db ->
            val boom = listOf(
                Migration(0, 1) { tx -> tx.exec("CREATE TABLE t (x INTEGER)") },
                Migration(1, 2) { tx -> tx.exec("CREATE TABLE u (x INTEGER)"); throw IllegalStateException("boom") },
            )
            try {
                SchemaMigrator.migrate(db, boom)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("boom", e.message)
            }
            // 第一条已提交，第二条整体回滚
            assertEquals(1, db.userVersion())
            assertTrue(objects(db).contains("t"))
            assertFalse(objects(db).contains("u"))
        }
    }

    @Test
    fun ddlTextIsSplitIntoIndividualStatements() {
        val statements = Schema.statements(Schema.V1_DDL)
        assertEquals(11, statements.size)
        assertTrue(statements.all { !it.contains("--") && it.isNotEmpty() })
        assertTrue(statements.first().startsWith("CREATE TABLE accounts"))
        assertTrue(statements.last().startsWith("CREATE UNIQUE INDEX uniq_events_cal_href"))
    }

    @Test
    fun openInMemorySchemaHelperAppliesMigrations() {
        openInMemorySchema().use { db ->
            assertEquals(1, db.userVersion())
            assertEquals(expectedObjects, objects(db))
        }
    }
}
