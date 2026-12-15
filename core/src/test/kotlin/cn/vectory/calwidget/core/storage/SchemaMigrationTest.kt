package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SchemaMigrationTest {

    private val expectedObjects = setOf(
        "accounts", "calendars", "events", "sync_outbox", "fired_reminders", "series_removal_guards", "sync_put_submissions",
        "idx_events_range", "idx_events_recurring", "idx_events_href", "idx_events_uid", "idx_outbox_due", "uniq_events_cal_href", "idx_events_rdate", "snoozes",
        "sync_recreate_baselines",
        "sync_shared_paths",
    )

    private fun objects(db: SqlDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'") { it.string(0) }.toSet()

    @Test
    fun snoozeReplaceKeepsOnlyCurrentTupleAndCapturesLegacyProof() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val repo = DefaultSnoozeRepository(db)
            val first = Snooze(CAL_A, "a1.key", 10, 610_000)
            val next = first.copy(dueAtMs = 611_000)
            assertEquals(null, repo.replace(first, legacyAction = true))
            assertTrue(FiredReminderRepository(db).isFired(legacySnoozeKey(first)))
            assertEquals(first, repo.replace(next))
            assertFalse(repo.removeIfCurrent(first))
            assertFalse(repo.removeIfCurrent(next.copy(expectedAtS = 11)))
            assertEquals(next, repo.get(next.alarmKey))
            assertEquals(listOf(next), repo.removeCalendar(CAL_A))
            assertFalse(repo.removeIfCurrent(next))
            repo.replace(first)
            assertTrue(repo.removeIfCurrent(first))
            repo.replace(next)
            CalendarRepository(db).delete(CAL_A)
            assertTrue(repo.list().isEmpty())
        }
    }

    @Test
    fun freshDatabaseMigratesFrom0To2AndCreatesEveryDdlObject() {
        JdbcSqlDatabase(":memory:").use { db ->
            assertEquals(0, db.userVersion())
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
            // 逐表列定义存在（抽样校验关键列）
            val eventCols = db.query("PRAGMA table_info(events)") { it.string(1) }
            assertTrue(eventCols.containsAll(listOf("conflict_remote_ics", "conflict_remote_deleted", "deleted_at_ms", "recurrence_id")))
            assertEquals(29, eventCols.size)
            assertTrue("has_rdate" in eventCols)
            assertEquals(listOf("alarm_key", "calendar_id", "expected_at_s", "due_at_ms"),
                db.query("PRAGMA table_info(snoozes)") { it.string(1) })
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
                assertEquals(Schema.VERSION, db.userVersion())
                SchemaMigrator.migrate(db)
                assertEquals(Schema.VERSION, db.userVersion())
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
            db.transaction { tx -> tx.exec("PRAGMA user_version = ${Schema.VERSION + 1}") }
            try {
                SchemaMigrator.migrate(db)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("数据库版本 ${Schema.VERSION + 1} 高于应用支持的 ${Schema.VERSION}", e.message)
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
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
        }
    }

    @Test
    fun v1RowsBackfillFromEveryVeventAndKeepOutboxAndFired() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db)
            assertEquals(
                mapOf("folded" to 1L, "plain" to 0L, "detached" to 0L, "malformed" to 1L, "mismatched" to 1L),
                db.query("SELECT id, has_rdate FROM events") { it.string(0) to it.long(1) }.toMap(),
            )
            assertEquals(
                "CREATE INDEX idx_events_rdate ON events(calendar_id, uid) WHERE has_rdate = 1",
                db.query("SELECT sql FROM sqlite_master WHERE name = 'idx_events_rdate'") { it.string(0) }.single(),
            )
            assertEquals(listOf("folded"), db.query("SELECT event_id FROM sync_outbox") { it.string(0) })
            assertEquals(listOf("old|2026-01-05T00:00:00Z|5" to 123L),
                db.query("SELECT reminder_key, fired_at_ms FROM fired_reminders") { it.string(0) to it.long(1) })
            assertTrue(db.query("SELECT alarm_key FROM snoozes") { it.string(0) }.isEmpty())
            db.transaction { tx ->
                tx.exec("INSERT INTO snoozes VALUES ('alarm', ?, 1, 2000)", CAL_A)
                tx.exec("DELETE FROM calendars WHERE id = ?", CAL_A)
            }
            assertTrue(db.query("SELECT alarm_key FROM snoozes") { it.string(0) }.isEmpty())
        }
    }

    @Test
    fun failedBackfillRollsBackActualV2AndCanBeRetriedAfterReopen() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val file = folder.newFile("resume.db")
            JdbcSqlDatabase(file.absolutePath).use { db ->
                seedV1(db)
                val v2 = Schema.MIGRATIONS.first { it.from == 1 }
                val failing = Migration(1, 2) { tx ->
                    v2.apply(tx)
                    tx.exec("PRAGMA user_version = 2")
                    error("模拟迁移中断")
                }
                val failure = runCatching { SchemaMigrator.migrate(db, listOf(failing)) }.exceptionOrNull()
                assertEquals("模拟迁移中断", failure?.message)
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(1, db.userVersion())
                assertFalse("has_rdate" in db.query("PRAGMA table_info(events)") { it.string(1) })
                assertFalse("snoozes" in objects(db))
                assertFalse("idx_events_rdate" in objects(db))
                assertEquals(listOf("folded"), db.query("SELECT event_id FROM sync_outbox") { it.string(0) })
                SchemaMigrator.migrate(db)
                assertEquals(Schema.VERSION, db.userVersion())
                assertEquals(listOf(0L), db.query("SELECT has_rdate FROM events WHERE id = 'plain'") { it.long(0) })
            }
        } finally {
            folder.delete()
        }
    }

    @Test
    fun migration2To3AddsRecreateBaselinesWithCascade() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(2))
            assertEquals(2, db.userVersion())
            assertFalse("sync_recreate_baselines" in objects(db))
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            // 远端快照来源 href 追加在 events 末尾（行映射按下标读取），旧版引擎写下的快照一律为 NULL
            val eventColumns = db.query("PRAGMA table_info(events)") { it.string(1) }
            assertEquals("conflict_remote_href", eventColumns.last())
            assertEquals("has_rdate", eventColumns[eventColumns.size - 2])
            assertNull(db.query("SELECT conflict_remote_href FROM events LIMIT 1") { it.stringOrNull(0) }.single())
            assertEquals(
                listOf("event_id", "href", "icalendar_data"),
                db.query("PRAGMA table_info(sync_recreate_baselines)") { it.string(1) },
            )
            assertEquals(
                listOf("events->id/CASCADE"),
                db.query("PRAGMA foreign_key_list(sync_recreate_baselines)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) },
            )
            db.transaction { tx ->
                tx.exec("INSERT INTO sync_recreate_baselines VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n')")
                // 同一行可有多份基线（按 href + 正文去重）：既往提交被更新一轮提交替换后逐份留存
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n')")
                assertEquals(1, tx.query("SELECT COUNT(*) FROM sync_recreate_baselines") { it.long(0) }.single())
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines VALUES ('plain', '/user/a/y.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n')")
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nSUMMARY:b\r\nEND:VCALENDAR\r\n')")
                assertEquals(
                    listOf("/user/a/x.ics", "/user/a/y.ics", "/user/a/x.ics"),
                    tx.query("SELECT href FROM sync_recreate_baselines ORDER BY rowid") { it.string(0) },
                )
                assertEquals(listOf("plain"), tx.query("SELECT DISTINCT event_id FROM sync_recreate_baselines") { it.string(0) })
                tx.exec("DELETE FROM events WHERE id = 'plain'")
                assertTrue(tx.query("SELECT event_id FROM sync_recreate_baselines") { it.string(0) }.isEmpty())
            }
        }
    }

    @Test
    fun migration3To4AddsSharedPathsWithCascade() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(3))
            assertEquals(3, db.userVersion())
            assertFalse("sync_shared_paths" in objects(db))
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            // 服务器在同一规范路径上用多种等价写法各报一份资源的日历 + 路径：此后这些路径上的行只按字面路径匹配
            assertEquals(
                listOf("calendar_id", "path_key"),
                db.query("PRAGMA table_info(sync_shared_paths)") { it.string(1) },
            )
            assertEquals(
                listOf("calendars->id/CASCADE"),
                db.query("PRAGMA foreign_key_list(sync_shared_paths)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) },
            )
            db.transaction { tx ->
                tx.exec("INSERT OR IGNORE INTO sync_shared_paths VALUES ('" + CAL_A + "', '/user/a/review.ics')")
                tx.exec("INSERT OR IGNORE INTO sync_shared_paths VALUES ('" + CAL_A + "', '/user/a/review.ics')")
                assertEquals(1, tx.query("SELECT COUNT(*) FROM sync_shared_paths") { it.long(0) }.single())
                tx.exec("DELETE FROM calendars WHERE id = '" + CAL_A + "'")
                assertTrue(tx.query("SELECT calendar_id FROM sync_shared_paths") { it.string(0) }.isEmpty())
            }
        }
    }

    private fun seedV1(db: SqlDatabase) {
        SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(1))
        AccountRepository(db).upsert(account())
        CalendarRepository(db).upsert(calendar(CAL_A, URL_A))
        val plain = "BEGIN:VEVENT\r\nUID:main\r\nDTSTART:20260105T090000\r\nSUMMARY:RDATE: text\r\nEND:VEVENT\r\n"
        val detached = "BEGIN:VEVENT\r\nUID:main\r\nRECURRENCE-ID:20260105T090000\r\nDTSTART:20260106T100000\r\nEND:VEVENT\r\n"
        val folded = detached.replace("END:VEVENT", "rDa\r\n\tTe;X-EXAMPLE=\"foo:bar\";VALUE=DATE:20260109\r\nEND:VEVENT")
        fun resource(body: String) = "BEGIN:VCALENDAR\r\n${body}END:VCALENDAR\r\n"
        db.transaction { tx ->
            for ((id, ics) in mapOf(
                "plain" to resource(plain), "folded" to resource(plain + folded), "detached" to resource(detached),
                "malformed" to "UID:other", "mismatched" to resource(plain.replace("END:VEVENT", "END:VTODO")),
            )) {
                tx.exec(
                    """INSERT INTO events(id, calendar_id, uid, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms)
                       VALUES (?, ?, 'main', ?, 0, 1, 0, 0)""",
                    id, CAL_A, ics,
                )
            }
            tx.exec("INSERT INTO sync_outbox(event_id, op_kind, target_calendar_id, created_at_ms) VALUES ('folded', 'UPDATE', ?, 0)", CAL_A)
            tx.exec("INSERT INTO fired_reminders VALUES ('old|2026-01-05T00:00:00Z|5', 123)")
        }
    }
}
