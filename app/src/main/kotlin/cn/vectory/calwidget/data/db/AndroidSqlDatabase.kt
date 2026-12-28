package cn.vectory.calwidget.data.db

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cn.vectory.calwidget.core.storage.Schema
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 生产端 SQLite 适配（对齐 dshdroid `AndroidLedgerSql` 模式）：`android.database.sqlite.SQLiteOpenHelper` 打开
 * 应用私有库 `calwidget.db`，WAL + `foreign_keys=ON`；DDL 与 `PRAGMA user_version` 迁移完全复用 core/storage
 * 的 [SchemaMigrator]，与 JVM 测试端的 `JdbcSqlDatabase` 共用同一份 DDL。
 *
 * 契约：[transaction] 在 BEGIN..COMMIT 内执行块，块抛出任何异常则整体回滚并向上传播；嵌套 transaction 加入外层事务；
 * 调用方可能来自不同线程（协程），内部以 [ReentrantLock] 串行化。
 */
class AndroidSqlDatabase private constructor(
    private val helper: SQLiteOpenHelper,
    private val db: SQLiteDatabase,
) : SqlDatabase {

    private val lock = ReentrantLock(true)
    private val depth = ThreadLocal.withInitial { 0 }

    override fun <T> transaction(block: (SqlTx) -> T): T = lock.withLock {
        val tx = Tx(db)
        val previousDepth = depth.get() ?: 0
        if (previousDepth > 0 || db.inTransaction()) {
            depth.set(previousDepth + 1)
            try {
                return@withLock block(tx)
            } finally {
                depth.set(previousDepth)
            }
        }
        db.beginTransaction()
        try {
            val result = block(tx)
            db.setTransactionSuccessful()
            return@withLock result
        } finally {
            db.endTransaction()
        }
    }

    override fun userVersion(): Int =
        query("PRAGMA user_version") { it.long(0).toInt() }.first()

    override fun close() {
        helper.close()
    }

    private class Tx(private val db: SQLiteDatabase) : SqlTx {
        override fun exec(sql: String, vararg args: Any?) {
            if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, Array(args.size) { norm(args[it]) })
        }

        override fun execInsert(sql: String, vararg args: Any?): Long {
            exec(sql, *args)
            return db.rawQuery("SELECT last_insert_rowid()", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        }

        override fun changes(): Long = db.rawQuery("SELECT changes()", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
            val out = ArrayList<T>()
            db.rawQuery(sql, Array(args.size) { norm(args[it])?.toString() }).use { c ->
                val row = object : SqlRow {
                    override fun long(i: Int): Long = c.getLong(i)
                    override fun string(i: Int): String = c.getString(i)
                    override fun isNull(i: Int): Boolean = c.isNull(i)
                    override fun double(i: Int): Double = c.getDouble(i)
                }
                while (c.moveToNext()) out.add(map(row))
            }
            return out
        }

        private fun norm(a: Any?): Any? = when (a) {
            null -> null
            is Boolean -> if (a) 1L else 0L
            is Int -> a.toLong()
            else -> a
        }
    }

    /** 损坏时绝不删除/重建文件：打开失败并向上抛出，由调用方提示用户（数据优先，绝不静默清库）。 */
    private object KeepFileOnCorruption : DatabaseErrorHandler {
        override fun onCorruption(dbObj: SQLiteDatabase) = Unit
    }

    private class OpenHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, Schema.VERSION, KeepFileOnCorruption) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) = migrateInFrameworkTransaction(db)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = migrateInFrameworkTransaction(db)

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw IllegalStateException("数据库版本 $oldVersion 高于应用支持的 $newVersion")
        }

        /** 框架已包在事务内：用「不再开事务」的适配视图执行 core 的迁移链（含 PRAGMA user_version）。 */
        private fun migrateInFrameworkTransaction(db: SQLiteDatabase) {
            val tx = Tx(db)
            val view = object : SqlDatabase {
                override fun <T> transaction(block: (SqlTx) -> T): T = block(tx)
                override fun userVersion(): Int = tx.query("PRAGMA user_version") { it.long(0).toInt() }.first()
                override fun close() = Unit
            }
            SchemaMigrator.migrate(view)
        }
    }

    companion object {
        const val DB_NAME = "calwidget.db"

        /**
         * 打开（首次自动建库并迁移）。失败即抛出，不做任何修复或回落。
         *
         * 框架只在 `user_version` 变化时回调 `onCreate` / `onUpgrade`：未发布期间按旧的同版本结构建好的开发库再打开时两者都跳过，
         * 缺的表 / 列（标签配对表、源删除阶段列）读 outbox 时才暴露。所以每次开库都在一个事务里再做一次幂等补齐
         * （[SchemaMigrator.ensureCurrentOnOpen]），不依赖版本号变化。
         */
        fun open(context: Context): AndroidSqlDatabase {
            val helper = OpenHelper(context.applicationContext)
            val database = AndroidSqlDatabase(helper, helper.writableDatabase)
            SchemaMigrator.ensureCurrentOnOpen(database)
            return database
        }
    }
}
