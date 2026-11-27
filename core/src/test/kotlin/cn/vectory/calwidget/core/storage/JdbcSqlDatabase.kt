package cn.vectory.calwidget.core.storage

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 基于 sqlite-jdbc 的 [SqlDatabase] 实现（仅测试类路径可见；app 模块后续按同一语义适配 `AndroidSqlDatabase`）。
 *
 * - 打开：文件库 `PRAGMA journal_mode=WAL`；`PRAGMA foreign_keys=ON`；`PRAGMA busy_timeout=5000`。
 * - 事务：最外层 `autoCommit=false` + commit/rollback；嵌套调用通过深度计数加入外层事务，并以 `SAVEPOINT` 隔离，
 *   内层异常先回滚到保存点再向上抛出（外层未捕获则整体回滚）。
 * - 参数：仅允许 null / Long / Int / Boolean(0/1) / String / ByteArray，其余类型抛 [IllegalArgumentException]。
 * - [SqlTx.changes] 只对 DML 语句（INSERT/UPDATE/DELETE/REPLACE）返回受影响行数，其它语句返回 0。
 */
class JdbcSqlDatabase(path: String) : SqlDatabase {

    private val conn: Connection
    private val lock = ReentrantLock()
    private val tx = Tx()
    private var depth = 0
    @Volatile private var lastChanges = 0L

    init {
        conn = DriverManager.getConnection(if (path == ":memory:") "jdbc:sqlite::memory:" else "jdbc:sqlite:$path")
        conn.autoCommit = true
        if (path != ":memory:") {
            primitives("PRAGMA journal_mode=WAL")
        }
        primitives("PRAGMA foreign_keys=ON")
        primitives("PRAGMA busy_timeout=5000")
    }

    private fun primitives(sql: String) {
        conn.createStatement().use { st ->
            st.execute(sql)
            st.resultSet?.close()
        }
    }

    override fun userVersion(): Int = transaction { tx -> tx.query("PRAGMA user_version") { it.long(0).toInt() }.first() }

    override fun <T> transaction(block: (SqlTx) -> T): T {
        lock.lock()
        try {
            if (depth > 0) {
                val sp = "calw_sp_$depth"
                rawExec("SAVEPOINT $sp")
                depth++
                try {
                    val result = block(tx)
                    rawExec("RELEASE SAVEPOINT $sp")
                    return result
                } catch (e: Throwable) {
                    runCatching { rawExec("ROLLBACK TO SAVEPOINT $sp") }
                    runCatching { rawExec("RELEASE SAVEPOINT $sp") }
                    throw e
                } finally {
                    depth--
                }
            }
            conn.autoCommit = false
            depth = 1
            lastChanges = 0L
            try {
                val result = block(tx)
                conn.commit()
                return result
            } catch (e: Throwable) {
                runCatching { conn.rollback() }
                throw e
            } finally {
                depth = 0
                runCatching { conn.autoCommit = true }
            }
        } finally {
            lock.unlock()
        }
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
        transaction { tx -> tx.query(sql, *args, map = map) }

    override fun close() {
        lock.lock()
        try {
            if (depth > 0) {
                runCatching { conn.rollback() }
                depth = 0
            }
            runCatching { conn.autoCommit = true }
            conn.close()
        } finally {
            lock.unlock()
        }
    }

    private fun rawExec(sql: String) {
        conn.createStatement().use { it.execute(sql) }
    }

    private fun prepare(sql: String, args: Array<out Any?>, generatedKeys: Boolean = false): PreparedStatement {
        val st = if (generatedKeys) conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS) else conn.prepareStatement(sql)
        try {
            args.forEachIndexed { i, v -> st.bind(i + 1, v) }
        } catch (e: Exception) {
            st.close()
            throw e
        }
        return st
    }

    private fun PreparedStatement.bind(index: Int, value: Any?) {
        when (value) {
            null -> setObject(index, null)
            is Long -> setLong(index, value)
            is Int -> setInt(index, value)
            is Boolean -> setInt(index, if (value) 1 else 0)
            is String -> setString(index, value)
            is ByteArray -> setBytes(index, value)
            else -> throw IllegalArgumentException("不支持的 SQL 参数类型：${value::class.qualifiedName}")
        }
    }

    private fun ResultSet.drain() {
        while (next()) { /* 步进到末尾，确保语句完整执行 */ }
    }

    private inner class Tx : SqlTx {
        override fun exec(sql: String, vararg args: Any?) {
            prepare(sql, args).use { st ->
                val hasResultSet = st.execute()
                lastChanges = if (!hasResultSet && isDml(sql)) st.updateCount.toLong() else 0L
                if (hasResultSet) st.resultSet.use { it.drain() }
            }
        }

        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
            prepare(sql, args).use { st ->
                st.executeQuery().use { rs ->
                    val out = ArrayList<T>()
                    while (rs.next()) out += map(Row(rs))
                    return out
                }
            }
        }

        override fun execInsert(sql: String, vararg args: Any?): Long {
            prepare(sql, args, generatedKeys = true).use { st ->
                st.execute()
                lastChanges = 1L
                st.generatedKeys.use { keys -> if (keys.next()) return keys.getLong(1) }
            }
            return query("SELECT last_insert_rowid()") { it.long(0) }.first()
        }

        override fun changes(): Long = lastChanges
    }

    private class Row(private val rs: ResultSet) : SqlRow {
        override fun long(i: Int): Long = rs.getLong(i + 1)
        override fun string(i: Int): String = rs.getString(i + 1)
        override fun isNull(i: Int): Boolean = rs.getObject(i + 1) == null
        override fun double(i: Int): Double = rs.getDouble(i + 1)
    }

    companion object {
        private fun isDml(sql: String): Boolean {
            var s = sql.trimStart()
            while (true) {
                when {
                    s.startsWith("--") -> s = s.substringAfter('\n', "").trimStart()
                    s.startsWith("/*") -> s = s.substringAfter("*/", "").trimStart()
                    else -> break
                }
            }
            val head = s.take(8).uppercase()
            return head.startsWith("INSERT") || head.startsWith("UPDATE") || head.startsWith("DELETE") || head.startsWith("REPLACE")
        }
    }
}

/** 打开 `:memory:` 库并执行完整迁移链，供测试直接使用。 */
fun openInMemorySchema(): SqlDatabase = JdbcSqlDatabase(":memory:").also { SchemaMigrator.migrate(it) }
