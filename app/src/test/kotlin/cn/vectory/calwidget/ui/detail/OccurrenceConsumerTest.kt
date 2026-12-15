package cn.vectory.calwidget.ui.detail

import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.WidgetAgendaProjector
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.agenda
import cn.vectory.calwidget.fixtures.calendar
import cn.vectory.calwidget.fixtures.vevent
import cn.vectory.calwidget.ui.calendar.AgendaItem
import cn.vectory.calwidget.ui.calendar.CalendarUiState
import cn.vectory.calwidget.ui.calendar.CalendarViewMode
import cn.vectory.calwidget.ui.calendar.key
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.widget.AgendaRow
import cn.vectory.calwidget.widget.AgendaRowIds
import cn.vectory.calwidget.widget.AgendaVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class OccurrenceConsumerTest {
    private val utc = ZoneOffset.UTC
    private val day = LocalDate.parse("2026-03-02")

    @Test
    fun dayRowsAndBothWidgetsUseTheSameSingleRouteAndDeletionChoices() = OccurrenceStore().use { store ->
        val uid = "会议|é@本机"
        val row = store.insert(uid, vevent(uid, ":20260302T230000Z", "DTEND:20260304T000000Z", "SUMMARY:同一会议"))
        val dates = DateRange(day, day.plusDays(3))
        val read = store.series.query(QueryWindow.forDates(dates, utc), utc, OCCURRENCE_READ_BUDGET)
        val rows = CalendarProjection.dayEntries(read, dates, utc)
        assertEquals(listOf(day, day.plusDays(1)), rows.map { it.day })
        val id = rows.first().occurrence.id
        assertTrue(id is OccurrenceId.Single)
        assertEquals(setOf(id), rows.map { it.occurrence.id }.toSet())
        assertEquals(2, rows.map { AgendaItem.Row(it).key() }.toSet().size)
        assertEquals(id, CalendarProjection.weekBlocks(rows, day, utc).single().entry.occurrence.id)

        val now = day.atStartOfDay(utc).toInstant()
        val widgetRows = WidgetAgendaProjector.projectAll(now, utc, read).rows.map { AgendaRow.from(it, now, day, utc) }
        val routeToken = Routes.detail(id).removePrefix("detail-v1/")
        assertEquals(id, DefaultOccurrenceIdCodec.decode(routeToken))
        for (variant in AgendaVariant.entries) {
            assertEquals(routeToken, AgendaRowIds().snapshot(widgetRows, variant).single().token)
        }
        val latest = readOccurrenceDetail(store.series, DetailTarget.Token(routeToken), utc) as LegacyResolveResult.Found
        val old = readOccurrenceDetail(store.series, legacyDetailTarget(row.id, false, null, null, null, null), utc)
        assertEquals(latest, old)
        val found = (latest.detail.result as ResolveResult.Found).occurrence
        val detail = EventDetailUiState(false, found.ownerEvent, latest.detail.calendar, found, latest.detail)
        assertTrue(detail.canDelete)
        assertFalse(detail.recurring)
        assertEquals(row.id, detail.editId)
    }

    @Test
    fun forcedHashCollisionAndIdenticalSpansStillOpenDistinctCalendars() = OccurrenceStore().use { store ->
        store.calendars.upsert(calendar("other"))
        val vevent = vevent("同 UID", ";VALUE=DATE:20260302", "RRULE:FREQ=DAILY;COUNT=1")
        store.insert("同 UID", vevent)
        store.insert("同 UID", vevent, calendarId = "other")
        val dates = DateRange(day, day.plusDays(7))
        val read = store.series.query(QueryWindow.forDates(dates, utc), utc, OCCURRENCE_READ_BUDGET)
        val now = day.atStartOfDay(utc).toInstant()
        val widget = WidgetAgendaProjector.projectAll(now, utc, read).rows.map { AgendaRow.from(it, now, day, utc) }
        val ids = AgendaRowIds { 0L }
        val reversed = ids.snapshot(widget.reversed(), AgendaVariant.WIDE)
        assertEquals(listOf(1L, 0L), reversed.map { it.itemId })
        assertEquals(reversed.last().itemId, ids.snapshot(widget.take(1), AgendaVariant.SMALL).single().itemId)
        assertEquals(reversed.reversed(), ids.snapshot(widget, AgendaVariant.WIDE))
        val results = reversed.map {
            val result = readOccurrenceDetail(store.series, DetailTarget.Token(it.token), utc) as LegacyResolveResult.Found
            result.detail
        }
        assertEquals(listOf("other", "cal"), results.map { it.calendar?.id })
        val first = results.first()
        val occurrence = (first.result as ResolveResult.Found).occurrence
        assertEquals(cn.vectory.calwidget.core.storage.MutationResult.Applied,
            store.series.deleteThis(occurrence.id as OccurrenceId.Recurring, first.expectedRows, utc, now))
        assertTrue((readOccurrenceDetail(store.series, DetailTarget.Token(reversed[1].token), utc) as LegacyResolveResult.Found)
            .detail.result is ResolveResult.Found)
    }

    @Test
    fun legacySummarySkipsFirstOccurrenceAndAmbiguousMidnightExpires() = OccurrenceStore().use { store ->
        val row = store.insert("apia", vevent("apia", ";VALUE=DATE:20111230", "RRULE:FREQ=DAILY;COUNT=2"))
        val apia = ZoneId.of("Pacific/Apia")
        fun read(start: String?, date: String? = null) =
            readOccurrenceDetail(store.series, legacyDetailTarget(row.id, false, start, date, null, null), apia)
        val midnight = Instant.parse("2011-12-30T10:00:00Z").toEpochMilli().toString()
        assertTrue(read(null) is LegacyResolveResult.SeriesSummary)
        assertEquals(LegacyResolveResult.Expired, read(midnight))
        assertTrue(read(midnight, LocalDate.parse("2011-12-30").toEpochDay().toString()) is LegacyResolveResult.Found)
        assertEquals(LegacyResolveResult.Expired, readOccurrenceDetail(store.series, DetailTarget.Token("o1.Yx.dQ.s"), utc))
        assertEquals(DetailTarget.Resource(row.id), legacyDetailTarget(row.id, true, null, null, null, null))
    }

    @Test
    fun partialReadKeepsBothAgendaDirectionsReachable() {
        val state = CalendarUiState().anchoredOn(CalendarViewMode.LIST, day)
            .copy(read = agenda(completeness = Completeness.Partial(setOf(StopReason.STEPS))),
                agendaStartReached = true, agendaEndReached = true)
            .agendaProbed()
        assertFalse(state.agendaStartReached)
        assertFalse(state.agendaEndReached)
        assertNotNull(state.agendaExtended(towardPast = true, towardFuture = true))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedExceptionSyncErrorOffersRetryActionAndClearsError() {
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        val db = object : SqlDatabase, SqlTx {
            private var changesCount = 0L
            init { exec("PRAGMA foreign_keys=ON") }
            override fun userVersion() = synchronized(this) { query("PRAGMA user_version") { it.long(0).toInt() }.single() }
            override fun close() = synchronized(this) { conn.close() }
            override fun exec(sql: String, vararg args: Any?) = synchronized(this) {
                conn.prepareStatement(sql).use { st ->
                    for ((i, arg) in args.withIndex()) st.setObject(i + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                    st.execute()
                    changesCount = st.updateCount.toLong().coerceAtLeast(0L)
                }
            }
            override fun execInsert(sql: String, vararg args: Any?): Long = synchronized(this) {
                exec(sql, *args)
                return query("SELECT last_insert_rowid()") { it.long(0) }.single()
            }
            override fun changes() = changesCount
            override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> = synchronized(this) {
                conn.prepareStatement(sql).use { st ->
                    for ((i, arg) in args.withIndex()) st.setObject(i + 1, if (arg is Boolean) if (arg) 1 else 0 else arg)
                    st.executeQuery().use { rs ->
                        val row = object : SqlRow {
                            override fun long(i: Int) = rs.getLong(i + 1)
                            override fun string(i: Int): String = rs.getString(i + 1)
                            override fun isNull(i: Int) = rs.getObject(i + 1) == null
                            override fun double(i: Int) = rs.getDouble(i + 1)
                        }
                        buildList { while (rs.next()) add(map(row)) }
                    }
                }
            }
            override fun <T> transaction(block: (SqlTx) -> T): T = synchronized(this) {
                check(conn.autoCommit)
                conn.autoCommit = false
                return try {
                    block(this).also { conn.commit() }
                } catch (e: Throwable) {
                    conn.rollback()
                    throw e
                } finally {
                    conn.autoCommit = true
                }
            }
        }
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            SchemaMigrator.migrate(db)
            AccountRepository(db).upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://example.test", "user", null, null, null, 0L, 0L))
            val calendars = CalendarRepository(db)
            val work = calendar("work")
            val personal = calendar("personal")
            calendars.upsert(work)
            calendars.upsert(personal)
            val editor = DefaultIcsEditor()
            val outbox = OutboxRepository(db)
            val events = EventRepository(db, editor, utc, outbox = outbox)
            val series = DefaultSeriesRepository(db)
            val master = events.upsertFromRemote(
                work.id, "s1", "/work/s1.ics", "m1",
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n${vevent("s1", ":20260302T090000Z", "DTEND:20260302T100000Z", "RRULE:FREQ=DAILY;COUNT=2", "SUMMARY:主")}\r\nEND:VCALENDAR\r\n",
            ).event
            val exception = events.upsertFromRemote(
                work.id, "s1", "/work/s1-ex.ics", "e1",
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n${vevent("s1", ":20260303T150000Z", "RECURRENCE-ID:20260303T090000Z", "DTEND:20260303T160000Z", "SUMMARY:改期")}\r\nEND:VCALENDAR\r\n",
            ).event
            events.move(master.id, personal.id)
            db.exec(
                "INSERT INTO sync_put_submissions (event_id, href, icalendar_data, event_version) VALUES (?, ?, ?, ?)",
                exception.id, "/personal/s1-ex.ics", exception.icalendarData, exception.updatedAtMs + 1,
            )
            events.markError(exception.id, "远端同路径资源 UID 不一致/不可读")
            outbox.delete(exception.id)

            val vm = EventDetailViewModel(events, calendars, editor, series, DetailTarget.Resource(exception.id))
            runBlocking {
                val loaded = withTimeout(5_000) { vm.state.first { !it.loading } }
                assertTrue(loaded.isError)
                assertFalse(loaded.editableWithError)
                assertFalse(loaded.canRestoreRemote)
                assertTrue(loaded.canRetryError)

                vm.retryError()
                withTimeout(5_000) { vm.changed.first { it } }
            }
            val retried = events.get(exception.id)!!
            assertEquals(SyncStatus.MODIFIED_LOCAL, retried.syncStatus)
            assertNull(retried.lastError)
            val moveOp = outbox.get(exception.id)!!
            assertEquals(OutboxOpKind.MOVE, moveOp.opKind)
            assertEquals(personal.id, moveOp.targetCalendarId)
            assertEquals("/personal/s1-ex.ics", moveOp.targetHref)
            assertEquals(work.id, moveOp.oldCalendarId)
            assertEquals("/work/s1-ex.ics", moveOp.oldRemoteHref)

            // 验证 ERROR 墓碑：虽然已被实例投影过滤、listConflicts() 为空，但 listRecoveryItems() 可导航到它并经详情页「强制删除远端」恢复
            val copy = events.upsertFromRemote(
                personal.id, "tomb-1", "/personal/tomb-1.ics", "t1",
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n${vevent("tomb-1", ":20260304T090000Z", "DTEND:20260304T100000Z", "SUMMARY:副本")}\r\nEND:VCALENDAR\r\n",
            ).event
            events.delete(copy.id)
            events.markError(copy.id, "远端已被修改，请选择强制删除或恢复", copy.icalendarData.replace("副本", "改"), "t2")
            outbox.delete(copy.id)
            assertTrue(events.listConflicts().isEmpty())
            val recoveryIds = events.listRecoveryItems().map { it.id }
            assertEquals(listOf(copy.id), recoveryIds)

            val tombVm = EventDetailViewModel(events, calendars, editor, series, DetailTarget.Resource(copy.id))
            runBlocking {
                val tombState = withTimeout(5_000) { tombVm.state.first { !it.loading } }
                assertTrue(tombState.isError)
                assertTrue(tombState.isDeletedPending)
                assertTrue(tombState.canRestoreRemote)
                tombVm.resolveConflict(ConflictChoice.KEEP_LOCAL)
                withTimeout(5_000) { tombVm.changed.first { it } }
            }
            val clearedTomb = events.get(copy.id)!!
            assertEquals(SyncStatus.DELETED_LOCAL, clearedTomb.syncStatus)
            assertEquals(OutboxOpKind.DELETE, outbox.get(copy.id)!!.opKind)

            // 403 删除墓碑（无远端快照）：canRetryDeleteError 为 true，调用 retryError 也可回到 DELETED_LOCAL 重试
            val tomb403 = events.upsertFromRemote(
                personal.id, "tomb-403", "/personal/tomb-403.ics", "t403",
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n${vevent("tomb-403", ":20260305T090000Z", "DTEND:20260305T100000Z", "SUMMARY:禁删")}\r\nEND:VCALENDAR\r\n",
            ).event
            events.delete(tomb403.id)
            events.markError(tomb403.id, "403")
            outbox.delete(tomb403.id)
            val vm403 = EventDetailViewModel(events, calendars, editor, series, DetailTarget.Resource(tomb403.id))
            runBlocking {
                val state403 = withTimeout(5_000) { vm403.state.first { !it.loading } }
                assertTrue(state403.isDeletedPending)
                assertFalse(state403.canRestoreRemote)
                assertTrue(state403.canRetryDeleteError)
                vm403.retryError()
                withTimeout(5_000) { vm403.changed.first { it } }
            }
            assertEquals(SyncStatus.DELETED_LOCAL, events.get(tomb403.id)!!.syncStatus)
            assertEquals(OutboxOpKind.DELETE, outbox.get(tomb403.id)!!.opKind)
        } finally {
            Dispatchers.resetMain()
            conn.close()
        }
    }
}
