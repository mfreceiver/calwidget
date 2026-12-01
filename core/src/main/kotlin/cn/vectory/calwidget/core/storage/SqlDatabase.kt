package cn.vectory.calwidget.core.storage

/**
 * 最窄 SQL 面（对齐 dshdroid `LedgerSql` 模式）：生产端 `AndroidSqlDatabase`（app 模块，WAL + foreign_keys=ON）与
 * 测试端 `JdbcSqlDatabase`（core 测试源集，sqlite-jdbc）共用 core/storage 的 DDL、迁移与全部仓储逻辑。
 *
 * 契约：[transaction] 在 BEGIN..COMMIT 内执行块；块抛出任何异常（含 `Error`，模拟崩溃）则整体回滚并向上传播。
 * 嵌套 transaction 由实现保证（SQLite 不支持嵌套，内层加入外层事务即可，savepoint 可选）。
 * 参数类型仅允许 `null`、`Long`/`Int`/`Boolean`(0/1)、`String`、`ByteArray`。
 */
interface SqlDatabase : AutoCloseable {
    fun <T> transaction(block: (SqlTx) -> T): T

    /** 当前 `PRAGMA user_version`。 */
    fun userVersion(): Int

    /**
     * 便捷：只读查询（实现内自行开启事务）。必须经 `tx.query` 转发——若写成 `transaction { query(...) }`，
     * lambda 里无接收者的 `query` 解析到本接口的默认方法自身，而 `AndroidSqlDatabase` 未覆写它，
     * 启动即 `StackOverflowError`（0.7.0 真机：`SnoozeRepository.list()` 触发）。
     */
    fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> = transaction { it.query(sql, *args, map = map) }
}

interface SqlTx {
    fun exec(sql: String, vararg args: Any?)
    fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T>

    /** 最近一次 execInsert 的 rowid（SQLite `last_insert_rowid()`），供 AUTOINCREMENT 主键使用。 */
    fun execInsert(sql: String, vararg args: Any?): Long

    /** 最近一次 exec 影响的行数。 */
    fun changes(): Long
}

interface SqlRow {
    fun long(i: Int): Long
    fun string(i: Int): String
    fun isNull(i: Int): Boolean
    fun double(i: Int): Double
}
