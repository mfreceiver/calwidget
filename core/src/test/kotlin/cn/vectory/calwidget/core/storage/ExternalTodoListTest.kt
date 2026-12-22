package cn.vectory.calwidget.core.storage

import org.junit.Assert.*
import org.junit.Test

class ExternalTodoListTest {
    private fun seed(db: SqlDatabase) {
        db.transaction { tx ->
            tx.exec("INSERT INTO accounts (id, server_url, username, created_at_ms, updated_at_ms, account_generation) VALUES ('single', 'https://example.test/', 'u', 1, 1, 1)")
            tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms, declared_components, todos_enabled, todos_initialized) VALUES ('c', 'single', '/dav/c/', '清单', 1, 'VTODO_ONLY', 1, 1)")
            tx.exec("INSERT INTO todos (id, calendar_id, uid, remote_href, etag, icalendar_data, created_at_ms, updated_at_ms) VALUES ('t', 'c', 'u', '/dav/c/u.ics', 'tag', 'ics', 1, 1)")
            tx.exec("INSERT INTO collection_resource_index (calendar_id, remote_href, component_kind, etag, updated_at_ms) VALUES ('c', '/dav/c/u.ics', 'VTODO', 'tag', 1)")
        }
    }

    @Test fun exactRestoreAndRiskGuards() {
        openInMemorySchema().use { db ->
            seed(db)
            val repo = CalendarRepository(db)
            assertTrue(repo.markExternallyMissing(repo.get("c")!!, 1))
            val frozen = repo.get("c")!!
            assertTrue(repo.isExternallyMissing("c"))
            assertFalse(repo.restoreExternalCopy(frozen, 1, emptyMap()))
            assertFalse(repo.restoreExternalCopy(frozen, 1, mapOf("/dav/c/u.ics" to "W/\"tag\"")))
            assertFalse(repo.restoreExternalCopy(frozen, 2, mapOf("/dav/c/u.ics" to "tag")))
            db.transaction { it.exec("UPDATE todos SET sync_status = 'MODIFIED_LOCAL' WHERE id = 't'") }
            assertFalse(repo.removeExternalCopy(frozen, 1, 1))
            db.transaction { it.exec("UPDATE todos SET sync_status = 'CLEAN' WHERE id = 't'") }
            assertTrue(repo.restoreExternalCopy(frozen, 1, mapOf("/dav/c/u.ics" to "tag")))
            assertFalse(repo.isExternallyMissing("c"))
        }
    }

    @Test fun cleanExternalCopyCanBeRemovedButOldFreezeCannot() {
        openInMemorySchema().use { db ->
            seed(db)
            val repo = CalendarRepository(db)
            assertTrue(repo.markExternallyMissing(repo.get("c")!!, 1))
            assertFalse(repo.removeExternalCopy(repo.get("c")!!, 1, 0))
            assertTrue(repo.removeExternalCopy(repo.get("c")!!, 1, 1))
            assertNull(repo.get("c"))
        }
    }

    @Test fun v9UpgradePreservesOldDeleteAndFreeze() {
        val db = JdbcSqlDatabase(":memory:")
        db.use {
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(9))
            seed(db)
            db.transaction { tx ->
                tx.exec("UPDATE calendars SET remote_missing = 1 WHERE id = 'c'")
                tx.exec("INSERT INTO todo_list_ops(calendar_id, account_id, generation, remote_url, display_name, phase) VALUES ('c', 'single', 1, '/dav/c/', '清单', 'VERIFY')")
            }
            SchemaMigrator.migrate(db)
            assertEquals(listOf("DELETE"), db.query("SELECT kind FROM todo_list_ops") { it.string(0) })
            assertTrue(CalendarRepository(db).get("c")!!.remoteMissing)
            assertFalse(CalendarRepository(db).isExternallyMissing("c"))
        }
    }
}
