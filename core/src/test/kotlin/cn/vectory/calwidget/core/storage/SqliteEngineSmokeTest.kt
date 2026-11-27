package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * M0 冒烟：JVM 单测环境里的 sqlite-jdbc 引擎可用，且 M1 DDL 所依赖的能力（事务、外键、WAL、user_version）齐全。
 * 生产端使用 android.database.sqlite.SQLiteOpenHelper，二者共用同一套 DDL 与 user_version 迁移。
 */
class SqliteEngineSmokeTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun openInMemory(): Connection =
        DriverManager.getConnection("jdbc:sqlite::memory:")

    private fun openTempFile(): Connection =
        DriverManager.getConnection("jdbc:sqlite:${tmp.newFile("smoke.db").absolutePath}")

    @Test
    fun `sqlite-jdbc 提供真实 SQLite 引擎`() {
        openInMemory().use { db ->
            val version = db.createStatement().use { st ->
                st.executeQuery("SELECT sqlite_version()").use { rs -> rs.next(); rs.getString(1) }
            }
            val parts = version.split('.').map { it.toInt() }
            assertTrue("sqlite $version 应 >= 3.35", parts[0] >= 3 && (parts[1] > 35 || parts[1] == 35))
        }
    }

    @Test
    fun `支持事务回滚与外键`() {
        openInMemory().use { db ->
            db.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys = ON")
                st.execute("CREATE TABLE calendars (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                st.execute("CREATE TABLE events (id INTEGER PRIMARY KEY, calendar_id INTEGER NOT NULL REFERENCES calendars(id) ON DELETE CASCADE)")
                st.execute("INSERT INTO calendars(name) VALUES ('默认')")
            }
            db.autoCommit = false
            db.createStatement().use { st -> st.execute("INSERT INTO events(calendar_id) VALUES (1)") }
            db.rollback()
            db.autoCommit = true
            db.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM events").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
                // 外键约束生效：引用不存在的日历必须失败
                var failed = false
                try {
                    st.execute("INSERT INTO events(calendar_id) VALUES (99)")
                } catch (e: SQLException) {
                    failed = true
                }
                assertTrue("外键约束应阻止插入", failed)
                // 级联删除生效
                st.execute("INSERT INTO events(calendar_id) VALUES (1)")
                st.execute("DELETE FROM calendars WHERE id = 1")
                st.executeQuery("SELECT COUNT(*) FROM events").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
            }
        }
    }

    @Test
    fun `文件数据库可启用 WAL 且 user_version 可作迁移标记`() {
        openTempFile().use { db ->
            db.createStatement().use { st ->
                st.executeQuery("PRAGMA journal_mode = WAL").use { rs -> rs.next(); assertEquals("wal", rs.getString(1)) }
                st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
                st.execute("PRAGMA user_version = 1")
                st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
            }
        }
    }
}
