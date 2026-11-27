package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.OutboxOpKind

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class JdbcSqlDatabaseTest {

    private fun db(): TestDb = TestDb()

    @Test
    fun exceptionInsideTransactionRollsBackEverything() {
        val t = db()
        try {
            t.tx { tx ->
                tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('a', 1)")
                tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('b', 2)")
                throw IllegalStateException("boom")
            }
            fail("expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        assertTrue(t.strings("SELECT reminder_key FROM fired_reminders").isEmpty())
        // 事务失败后连接仍可用
        t.tx { it.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('c', 3)") }
        assertEquals(listOf("c"), t.strings("SELECT reminder_key FROM fired_reminders"))
    }

    @Test
    fun nestedTransactionJoinsOuterAndInnerFailureRollsBackOuterWhenNotCaught() {
        val t = db()
        try {
            t.tx { outer ->
                outer.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('outer', 1)")
                t.tx { inner ->
                    inner.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('inner', 2)")
                    throw IllegalStateException("inner boom")
                }
                fail("inner exception must propagate")
            }
            fail("expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("inner boom", e.message)
        }
        assertTrue(t.strings("SELECT reminder_key FROM fired_reminders").isEmpty())
    }

    @Test
    fun nestedTransactionCaughtInsideOuterOnlyRollsBackInner() {
        val t = db()
        val result = t.tx { outer ->
            outer.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('outer', 1)")
            val inner = runCatching {
                t.tx { inner ->
                    inner.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('inner', 2)")
                    throw IllegalArgumentException("x")
                }
            }
            assertTrue(inner.isFailure)
            outer.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('after', 3)")
            outer.changes()
        }
        assertEquals(1L, result)
        assertEquals(listOf("after", "outer"), t.strings("SELECT reminder_key FROM fired_reminders ORDER BY reminder_key"))
    }

    @Test
    fun deleteCascadesFromCalendarToEventsAndOutbox() {
        val t = db()
        val e1 = t.events.create(CAL_A, timed("e1", instant("2026-01-05T02:00:00Z")))
        val e2 = t.remoteEvent()
        assertEquals(2, t.strings("SELECT id FROM events").size)
        assertEquals(OutboxOpKind.CREATE, t.opOf(e1.id))
        t.calendars.delete(CAL_A)
        assertTrue(t.strings("SELECT id FROM events").isEmpty())
        assertTrue(t.strings("SELECT event_id FROM sync_outbox").isEmpty())
        assertNull(t.events.get(e1.id))
        assertNull(t.events.get(e2.id))
    }

    @Test
    fun foreignKeyViolationThrowsSqliteException() {
        val t = db()
        try {
            t.tx { it.exec("INSERT INTO events (id, calendar_id, uid, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms) VALUES ('x', 'nope', 'u', 'i', 0, 1, 0, 0)") }
            fail("expected SQLiteException")
        } catch (e: java.sql.SQLException) {
            assertTrue(e.message!!.contains("foreign key", ignoreCase = true))
        }
    }

    @Test
    fun uniqueIndexRejectsDuplicateHrefInsideSameCalendar() {
        val t = db()
        t.tx {
            it.exec("INSERT INTO events (id, calendar_id, uid, remote_href, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms) VALUES ('a', ?, 'u1', 'cal/x.ics', 'i', 0, 1, 0, 0)", CAL_A)
        }
        try {
            t.tx {
                it.exec("INSERT INTO events (id, calendar_id, uid, remote_href, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms) VALUES ('b', ?, 'u2', 'cal/x.ics', 'i', 0, 1, 0, 0)", CAL_A)
            }
            fail("expected SQLiteException")
        } catch (e: java.sql.SQLException) {
            assertTrue("unexpected: ${e.message}", e.message!!.contains("UNIQUE constraint failed: events.calendar_id, events.remote_href"))
        }
        // 同 href 在另一日历允许
        t.tx {
            it.exec("INSERT INTO events (id, calendar_id, uid, remote_href, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms) VALUES ('c', ?, 'u3', 'cal/x.ics', 'i', 0, 1, 0, 0)", CAL_B)
        }
        assertEquals(2, t.strings("SELECT id FROM events").size)
    }

    @Test
    fun changesAndExecInsertWork() {
        val t = db()
        val (changes, rowId) = t.tx { tx ->
            tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('a', 1)")
            assertEquals(1L, tx.changes())
            tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('b', 1)")
            tx.exec("UPDATE fired_reminders SET fired_at_ms = 5")
            val c = tx.changes()
            val id = tx.execInsert("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('c', 1)")
            c to id
        }
        assertEquals(2L, changes)
        assertTrue(rowId > 0)
        assertEquals(rowId.toString(), t.strings("SELECT rowid FROM fired_reminders WHERE reminder_key = 'c'").single())
        // 非法参数类型
        try {
            t.tx { it.query("SELECT ?", 1.5) { r -> r.double(0) } }
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Double"))
        }
        // Boolean/Long/Int/String/ByteArray/Null 绑定
        val row = t.tx { tx ->
            tx.query("SELECT ?, ?, ?, ?, ?, ?", null, 7L, 3, true, "s", byteArrayOf(1, 2)) { r ->
                listOf(r.isNull(0), r.long(1), r.long(2), r.long(3), r.string(4), r.string(5))
            }
        }.single()
        assertEquals(listOf(true, 7L, 3L, 1L, "s", ""), row)
    }

    @Test
    fun pragmasAppliedOnOpen() {
        val t = db()
        assertEquals(listOf("1"), t.strings("PRAGMA foreign_keys"))
        assertEquals(listOf("5000"), t.strings("PRAGMA busy_timeout"))
        val folder = java.nio.file.Files.createTempDirectory("calw").toFile()
        try {
            JdbcSqlDatabase(File(folder, "x.db").absolutePath).use { fileDb ->
                assertEquals(listOf("wal"), fileDb.query("PRAGMA journal_mode") { it.string(0) })
            }
        } finally {
            folder.deleteRecursively()
        }
    }
}
