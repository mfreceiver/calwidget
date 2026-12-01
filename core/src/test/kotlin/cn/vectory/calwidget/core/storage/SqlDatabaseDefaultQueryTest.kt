package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SqlDatabase.query] 的默认实现必须把查询转发给事务内的 [SqlTx.query]。
 *
 * 回归背景（0.7.0 真机）：默认实现曾写成 `transaction { query(...) }`，lambda 里无接收者的 `query`
 * 解析到默认方法自身；`JdbcSqlDatabase` 覆写了 `query` 所以 JVM 测试全绿，而生产的 `AndroidSqlDatabase`
 * 没有覆写，`SnoozeRepository.list()` 在启动时直接 `StackOverflowError`，挂件停在「正在加载日程」、主应用闪退。
 * 这里用一个只实现 `transaction/userVersion/close` 的最小实现（与 Android 端同样的形态）锁住转发语义。
 */
class SqlDatabaseDefaultQueryTest {

    private class Row : SqlRow {
        override fun long(i: Int): Long = 7L
        override fun string(i: Int): String = "name-$i"
        override fun isNull(i: Int): Boolean = false
        override fun double(i: Int): Double = error("not used")
    }

    /** 与 `AndroidSqlDatabase` 同形：只提供事务与版本，不覆写 `query`。 */
    private class TxOnlyDatabase : SqlDatabase {
        var txQueries = 0
        var transactions = 0
        var sqlSeen = ""
        var argsSeen: List<Any?> = emptyList()

        private val tx = object : SqlTx {
            override fun exec(sql: String, vararg args: Any?) = Unit
            override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
                txQueries++
                sqlSeen = sql
                argsSeen = args.toList()
                return listOf(map(Row()))
            }

            override fun execInsert(sql: String, vararg args: Any?): Long = 1L
            override fun changes(): Long = 0L
        }

        override fun <T> transaction(block: (SqlTx) -> T): T {
            transactions++
            return block(tx)
        }

        override fun userVersion(): Int = 2
        override fun close() = Unit
    }

    @Test
    fun `default query routes through the transaction's query instead of recursing into itself`() {
        val db = TxOnlyDatabase()

        val rows = db.query("SELECT name FROM t WHERE id = ?", 42L) { row -> "${row.string(0)} -> ${row.long(1)}" }

        assertEquals(listOf("name-0 -> 7"), rows)
        assertEquals(1, db.transactions)
        assertEquals(1, db.txQueries)
        assertEquals("SELECT name FROM t WHERE id = ?", db.sqlSeen)
        assertEquals(listOf<Any?>(42L), db.argsSeen)
    }
}
