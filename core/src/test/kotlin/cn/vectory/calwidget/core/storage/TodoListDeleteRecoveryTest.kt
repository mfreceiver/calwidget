package cn.vectory.calwidget.core.storage

import org.junit.Assert.*
import org.junit.Test

class TodoListDeleteRecoveryTest {
    @Test
    fun verifyAndCleanupRejectStaleGeneration() = openInMemorySchema().use { db ->
        db.transaction { tx ->
            tx.exec("INSERT INTO accounts (id, server_url, username, created_at_ms, updated_at_ms, account_generation) VALUES ('single', 'https://example.test/', 'u', 1, 1, 1)")
            tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms, declared_components, todos_enabled, todos_initialized) VALUES ('c', 'single', '/dav/c/', '清单', 1, 'VTODO_ONLY', 1, 1)")
        }
        val repo = CalendarRepository(db)
        val row = repo.get("c")!!
        assertTrue(db.transaction { repo.beginDeleteVerification(it, row, 1) })
        assertTrue(repo.get("c")!!.remoteMissing)
        val verify = CalendarRepository(db).pendingDeletes("single", 1).single()
        assertFalse(repo.finishDelete(verify))
        assertTrue(repo.recordDeleteSuccess(verify))
        assertFalse(repo.cancelRejectedDelete(verify))
        val cleanup = CalendarRepository(db).pendingDeletes("single", 1).single()
        assertEquals("CLEANUP", cleanup.phase)
        db.transaction { it.exec("UPDATE accounts SET account_generation = 2 WHERE id = 'single'") }
        assertFalse(repo.finishDelete(cleanup))
        db.transaction { it.exec("UPDATE accounts SET account_generation = 1 WHERE id = 'single'") }
        assertTrue(repo.finishDelete(cleanup))
        assertNull(repo.get("c"))
        assertTrue(repo.pendingDeletes("single", 1).isEmpty())
    }

    @Test
    fun v8UpgradeAndFileReopenPreservePhasesAndAccountCascade() {
        val file = java.io.File.createTempFile("todo-list-recovery", ".db")
        try {
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db, Schema.MIGRATIONS.filter { it.to <= 8 })
                assertEquals(8, db.userVersion())
                db.transaction { tx ->
                    tx.exec("INSERT INTO accounts (id, server_url, username, created_at_ms, updated_at_ms, account_generation) VALUES ('single', 'https://example.test/', 'u', 1, 1, 1)")
                    tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms, declared_components, todos_enabled, todos_initialized, remote_missing) VALUES ('old', 'single', '/dav/old/', '旧冻结', 1, 'VTODO_ONLY', 1, 1, 1)")
                    tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms, declared_components, todos_enabled, todos_initialized) VALUES ('c', 'single', '/dav/c/', '清单', 1, 'VTODO_ONLY', 1, 1)")
                }
                SchemaMigrator.migrate(db)
                val repo = CalendarRepository(db)
                assertTrue(repo.pendingDeletes("single", 1).isEmpty())
                assertTrue(repo.get("old")!!.remoteMissing)
                // v11 要求先完成一次待办全量核对，再允许发起清单删除。
                val pending = repo.get("c")!!
                assertFalse(pending.todosInitialized)
                assertFalse(db.transaction { repo.beginDeleteVerification(it, pending, 1) })
                db.transaction { it.exec("UPDATE calendars SET todos_initialized = 1 WHERE id = 'c'") }
                val row = repo.get("c")!!
                assertTrue(db.transaction { repo.beginDeleteVerification(it, row, 1) })
                assertFalse(db.transaction { repo.deleteEmptyFrozen(it, "c", "/dav/c/") })
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                val repo = CalendarRepository(db)
                val verify = repo.pendingDeletes("single", 1).single()
                assertTrue(repo.recordDeleteSuccess(verify))
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                val repo = CalendarRepository(db)
                assertEquals("CLEANUP", repo.pendingDeletes("single", 1).single().phase)
                db.transaction { it.exec("DELETE FROM accounts WHERE id = 'single'") }
                assertTrue(db.query("SELECT calendar_id FROM todo_list_ops") { it.string(0) }.isEmpty())
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun contactsMirrorGenerationRetainsOnlyConfirmedCleanup() {
        openInMemorySchema().use { db ->
            db.transaction { tx ->
                tx.exec("INSERT INTO accounts (id, server_url, username, created_at_ms, updated_at_ms, account_generation) VALUES ('default', 'https://example.test/', 'u', 1, 1, 1)")
                tx.exec("INSERT INTO todo_list_ops(calendar_id, account_id, generation, remote_url, display_name, phase) VALUES ('a', 'default', 1, '/a/', 'A', 'CLEANUP')")
                tx.exec("INSERT INTO todo_list_ops(calendar_id, account_id, generation, remote_url, display_name, phase) VALUES ('b', 'default', 1, '/b/', 'B', 'VERIFY')")
            }
            val ops = TodoListOperationStore(db)
            assertTrue(ops.insert(TodoListOperation("c", "default", 1, "/c/", "C", "New", "RENAME", 1)))
            assertTrue(ops.insert(TodoListOperation("create:/d/", "default", 1, "/d/", "D", "D", "CREATE", 1)))
            assertEquals(2, AccountRepository(db).incrementAccountGeneration(contactsMirrorOnly = true))
            val rows = db.query("SELECT calendar_id, generation FROM todo_list_ops ORDER BY calendar_id") { it.string(0) to it.long(1) }
            assertEquals(listOf("a" to 2L, "b" to 1L, "c" to 2L, "create:/d/" to 2L), rows)
            assertEquals(3, AccountRepository(db).incrementAccountGeneration())
            assertTrue(CalendarRepository(db).pendingDeletes("default", 3).isEmpty())
        }
    }
}
