package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.credential.StoredCredentials
import java.sql.DriverManager
import java.sql.ResultSet

/** JVM 单测用真实 SQLite 内存库（与 dshdroid 对齐）。 */
internal class JdbcSqlDatabase : SqlDatabase, SqlTx {
    private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private var affected = 0L

    init {
        exec("PRAGMA foreign_keys=ON")
    }

    override fun userVersion() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
    override fun close() = connection.close()
    override fun changes() = affected

    override fun <T> transaction(block: (SqlTx) -> T): T {
        check(connection.autoCommit)
        connection.autoCommit = false
        try {
            return block(this).also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    override fun exec(sql: String, vararg args: Any?) {
        connection.prepareStatement(sql).use { stmt ->
            for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
            stmt.execute()
            affected = stmt.updateCount.toLong().coerceAtLeast(0L)
        }
    }

    override fun execInsert(sql: String, vararg args: Any?): Long {
        exec(sql, *args)
        return query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { stmt ->
            for ((index, arg) in args.withIndex()) stmt.setObject(index + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
            stmt.executeQuery().use { result -> buildList { while (result.next()) add(map(Row(result))) } }
        }

    private class Row(private val result: ResultSet) : SqlRow {
        override fun long(i: Int) = result.getLong(i + 1)
        override fun string(i: Int): String = result.getString(i + 1)
        override fun isNull(i: Int) = result.getObject(i + 1) == null
        override fun double(i: Int) = result.getDouble(i + 1)
    }
}

internal class FakeCredentialStore(var stored: StoredCredentials? = null) : CredentialStore {
    override fun get(): StoredCredentials? = stored
    override fun save(credentials: StoredCredentials) { stored = credentials }
    override fun clear() { stored = null }
}

internal class SharedFakeDiscovery(var outcome: DiscoveryOutcome? = null) : CalendarDiscovery {
    var calls = 0
    var respond: suspend () -> DiscoveryOutcome = {
        outcome ?: DiscoveryOutcome.Connected(
            cn.vectory.calwidget.core.caldav.DiscoveryResult(
                principalUrl = "https://dav.example/principals/u/",
                homeSetUrl = "https://dav.example/u/",
                calendars = emptyList(),
                route = cn.vectory.calwidget.core.caldav.DiscoveryResult.Route.WELL_KNOWN_CHAIN,
            ),
        )
    }
    override suspend fun discover(serverUrl: String, username: String, password: String): DiscoveryOutcome {
        calls++
        return respond()
    }
}

internal object NoopCollectionVisibilityEffects : cn.vectory.calwidget.di.CollectionVisibilityEffects {
    override suspend fun hideCalendar(id: String) = Unit
    override suspend fun invalidateCalendar(id: String) = Unit
    override suspend fun hideTodos(id: String) = Unit
}
