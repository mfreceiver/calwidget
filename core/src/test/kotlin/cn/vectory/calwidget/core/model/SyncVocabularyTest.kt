package cn.vectory.calwidget.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** 固定 DDL 词汇表：枚举字面值必须与 docs/DESIGN.md §4.1 的 CHECK 约束注释完全一致。 */
class SyncVocabularyTest {

    @Test
    fun `sync_status 字面值与 DDL 一致`() {
        assertEquals(
            listOf("CLEAN", "NEW_LOCAL", "MODIFIED_LOCAL", "DELETED_LOCAL", "CONFLICT", "ERROR"),
            SyncStatus.entries.map { it.storageKey },
        )
    }

    @Test
    fun `op_kind 字面值与 DDL 一致`() {
        assertEquals(listOf("CREATE", "UPDATE", "MOVE", "DELETE"), OutboxOpKind.entries.map { it.storageKey })
    }

    @Test
    fun `未知字面值直接抛出而非静默回落`() {
        assertThrows(IllegalArgumentException::class.java) { SyncStatus.fromStorageKey("pending") }
        assertThrows(IllegalArgumentException::class.java) { OutboxOpKind.fromStorageKey("PATCH") }
        assertEquals(SyncStatus.CONFLICT, SyncStatus.fromStorageKey("CONFLICT"))
        assertEquals(OutboxOpKind.MOVE, OutboxOpKind.fromStorageKey("MOVE"))
    }
}
