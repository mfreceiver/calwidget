package cn.vectory.calwidget.core.storage

import org.junit.Assert.*
import org.junit.Test

class TodoPathIdentityTest {
    private val db = openInMemorySchema()
    private var n = 0
    private val repo = TodoRepository(db, ids = { "id-${++n}" })
    private val literal = "/cal/a@b.ics"
    private val encoded = "/cal/a%40b.ics"
    private fun body(uid: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:$uid\r\nSUMMARY:test\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
    private fun put(path: String, uid: String = "one") = repo.upsertFromRemote("cal", uid, path, "\"tag\"", body(uid), "fp").todo

    init {
        db.transaction { tx ->
            tx.exec("INSERT INTO accounts (id, server_url, username, created_at_ms, updated_at_ms) VALUES ('a', 'https://dav.example/', 'u', 0, 0)")
            tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, declared_components, todos_enabled, updated_at_ms) VALUES ('cal', 'a', 'https://dav.example/cal/', 'c', 'VTODO_ONLY', 1, 0)")
        }
    }

    @Test fun aliasesReuseIdentityAndReplacePath() {
        val first = put(literal)
        val second = put(encoded)
        assertEquals(first.id, second.id)
        assertEquals(encoded, second.remoteHref)
        assertEquals(1, repo.listByCalendar("cal").size)
        assertNull(repo.markDeletedRemote("cal", literal))
        assertTrue(repo.listByCalendar("cal").isEmpty())
    }

    @Test fun observedCoexistencePersistsAndKeepsRowsDistinct() {
        assertTrue(repo.preparePull("cal", setOf(literal, encoded), true))
        val a = put(literal)
        val b = put(encoded)
        assertNotEquals(a.id, b.id)
        assertTrue(repo.preparePull("cal", setOf(literal), true))
        assertEquals(2, repo.listByCalendar("cal").size)
    }

    @Test fun differingUidDoesNotReuseAlias() {
        val first = put(literal)
        val result = put(encoded, "different")
        assertEquals(first.id, result.id)
        assertEquals("one", repo.get(first.id)?.uid)
        assertEquals(1, repo.listByCalendar("cal").size)
    }

    @Test fun completeListingReplacesAbsentDifferentUidAndQuarantinedAliases() {
        for (quarantined in listOf(false, true)) {
            val old = if (quarantined) repo.quarantineFromRemote("cal", literal, "tag", "bad", "MISSING_UID") else put(literal)
            assertTrue(repo.preparePull("cal", setOf(encoded), true))
            val result = repo.upsertFromRemote("cal", "different", encoded, "tag", body("different"), "fp", fullLiveHrefs = setOf(encoded)).todo
            assertNotEquals(old.id, result.id)
            assertNull(repo.get(old.id))
            assertEquals("different", result.uid)
            repo.reconcileMissingGroup("cal", encoded, listOf(result))
        }
    }

    @Test fun completeListingQuarantinesNewAliasAndPreservesDirtyAndCoexistingMembers() {
        val old = put(literal)
        val replacement = repo.quarantineFromRemote("cal", encoded, "tag", "bad", "MISSING_UID", fullLiveHrefs = setOf(encoded))
        assertNull(repo.get(old.id))
        assertTrue(replacement.isQuarantined)
        repo.reconcileMissingGroup("cal", encoded, listOf(replacement))
        val dirty = put(literal)
        repo.updateLocal(dirty.id, body("one").replace("SUMMARY:test", "SUMMARY:edit"), TodoFields(summary = "edit"))
        repo.upsertFromRemote("cal", "different", encoded, "tag", body("different"), "fp", fullLiveHrefs = setOf(encoded))
        assertNotNull(repo.get(dirty.id))
        assertEquals(1, repo.listByCalendar("cal").size)
        assertTrue(repo.preparePull("cal", setOf(literal, encoded), true))
        val other = repo.upsertFromRemote("cal", "different", encoded, "tag", body("different"), "fp", fullLiveHrefs = setOf(literal, encoded)).todo
        assertNotEquals(dirty.id, other.id)
        assertEquals(2, repo.listByCalendar("cal").size)
    }

    @Test fun historicalDuplicatesRequireCurrentFullEvidenceAndMatchingBodyUid() {
        val first = put(literal)
        db.transaction { tx ->
            tx.exec("""INSERT INTO todos (id, calendar_id, uid, remote_href, etag, version, icalendar_data, summary, sync_status, created_at_ms, updated_at_ms)
                VALUES ('duplicate', 'cal', 'one', ?, 'old', 1, ?, 'test', 'CLEAN', 1, 1)""", encoded, body("one"))
        }
        assertFalse(repo.preparePull("cal", setOf(literal), false))
        repo.upsertFromRemote("cal", "one", literal, "new", body("one"), "fp")
        assertEquals(2, repo.listByCalendar("cal").size)
        assertTrue(repo.preparePull("cal", setOf(literal), true))
        repo.upsertFromRemote("cal", "one", literal, "new", body("one"), "fp", fullLiveHrefs = setOf(literal))
        assertEquals(listOf(first.id), repo.listByCalendar("cal").map { it.id })
    }

    @Test fun confirmedCreateEvidenceStaysWithSurvivorAcrossAliasRepair() {
        val first = put(literal)
        db.transaction { tx ->
            tx.exec("""INSERT INTO todos (id, calendar_id, uid, remote_href, version, icalendar_data, summary, sync_status, created_at_ms, updated_at_ms)
                VALUES ('evidence', 'cal', 'one', ?, 1, ?, 'test', 'CLEAN', 1, 1)""", encoded, body("one"))
            tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                VALUES ('evidence', 1, 'CREATE', 'cal', ?, ?, 1, 'IF_NONE_MATCH', 'CONFIRMED', 1)""", encoded, body("one"))
            tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                VALUES ('evidence', 2, 'UPDATE', 'cal', ?, ?, 2, 'IF_MATCH', 'CONFIRMED', 2)""", encoded, body("one"))
        }
        assertTrue(repo.preparePull("cal", setOf(literal), true))
        repo.upsertFromRemote("cal", "one", literal, "new", body("one"), "fp", fullLiveHrefs = setOf(literal))
        assertNull(repo.get(first.id))
        assertEquals(literal, repo.get("evidence")?.remoteHref)
        assertEquals(2L, db.query("SELECT COUNT(*) FROM todo_put_attempts WHERE todo_id = 'evidence'") { it.long(0) }.single())
        assertEquals("evidence", put(literal).id)
    }

    @Test fun ambiguousFullGroupDoesNotPreventOtherMembersFromBeingStored() {
        put(literal)
        db.transaction { tx ->
            tx.exec("""INSERT INTO todos (id, calendar_id, uid, remote_href, version, icalendar_data, summary, sync_status, created_at_ms, updated_at_ms)
                VALUES ('duplicate', 'cal', 'different', ?, 1, ?, 'test', 'CLEAN', 1, 1)""", encoded, body("different"))
        }
        assertTrue(repo.preparePull("cal", setOf(literal, "/cal/other.ics"), true))
        repo.upsertFromRemote("cal", "one", literal, "new", body("one"), "fp", fullLiveHrefs = setOf(literal, "/cal/other.ics"))
        put("/cal/other.ics", "other")
        assertEquals(3, repo.listByCalendar("cal").size)
    }

    @Test fun missingQuarantinedSnapshotCleansItsRemindersAndIndex() {
        val row = repo.quarantineFromRemote("cal", literal, "tag", "bad", "MALFORMED_ICS")
        val identity = cn.vectory.calwidget.core.domain.AlarmIdentity.TodoAlarm(row.id, "slot", "alarm")
        val alarm = cn.vectory.calwidget.core.domain.AlarmIdCodec.encodeIdentity(identity)
        val fired = cn.vectory.calwidget.core.domain.FiredKeyCodec.encodeIdentity(identity, java.time.Instant.ofEpochSecond(10))
        db.transaction { tx ->
            tx.exec("INSERT INTO snoozes (alarm_key, calendar_id, expected_at_s, due_at_ms) VALUES (?, 'cal', 10, 20)", alarm)
            tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, 20)", fired)
            tx.exec("INSERT OR REPLACE INTO collection_resource_index (calendar_id, remote_href, component_kind, updated_at_ms) VALUES ('cal', ?, 'VTODO', 1)", literal)
        }
        assertEquals(1, repo.reconcileMissingGroup("cal", literal, listOf(row)))
        assertNull(repo.get(row.id))
        assertEquals(0L, db.query("SELECT COUNT(*) FROM snoozes") { it.long(0) }.single())
        assertEquals(0L, db.query("SELECT COUNT(*) FROM fired_reminders") { it.long(0) }.single())
        assertEquals(0L, db.query("SELECT COUNT(*) FROM collection_resource_index WHERE remote_href = ?", literal) { it.long(0) }.single())
    }

    @Test fun verifiedCreateCanClearOnlyMatchingPlaceholder() {
        val local = repo.insertLocal("cal", "one", literal, body("one"))
        val placeholder = put(literal)
        val op = TodoOutboxRepository(db).get(local.id)!!
        val fp = cn.vectory.calwidget.core.ical.VTodoEditor().representationFingerprint(body("one"))!!
        assertTrue(repo.settlePushSuccess(local.id, op.generation, local.version, "cal", literal, "tag", fp))
        assertNull(repo.get(placeholder.id))
        assertEquals(literal, repo.get(local.id)?.remoteHref)
    }

    @Test fun unverifiedPlaceholderIsPreserved() {
        val local = repo.insertLocal("cal", "one", literal, body("one"))
        val placeholder = put(literal, "other")
        val op = TodoOutboxRepository(db).get(local.id)!!
        val fp = cn.vectory.calwidget.core.ical.VTodoEditor().representationFingerprint(body("one"))!!
        assertFalse(repo.settlePushSuccess(local.id, op.generation, local.version, "cal", literal, "tag", fp))
        assertNotNull(repo.get(placeholder.id))
        assertNotNull(TodoOutboxRepository(db).get(local.id))
    }

    @Test fun verifiedMoveClearsEquivalentPlaceholderAndRecordsTarget() {
        val local = repo.insertLocal("cal", "one", literal, body("one"))
        val placeholder = put(encoded)
        db.transaction { it.exec("UPDATE todo_outbox SET op_kind = 'MOVE', old_calendar_id = 'cal', old_remote_href = '/cal/old.ics' WHERE todo_id = ?", local.id) }
        val op = TodoOutboxRepository(db).get(local.id)!!
        assertTrue(repo.confirmMoveTarget(local.id, op.generation, literal, body("one"), "tag"))
        assertNull(repo.get(placeholder.id))
        assertEquals(literal, TodoOutboxRepository(db).get(local.id)?.confirmedTargetHref)
        assertTrue(repo.confirmMoveTarget(local.id, op.generation, literal, body("one"), "tag"))
    }

    @Test fun moveRejectsMismatchedPlaceholderWithoutRecordingTarget() {
        val local = repo.insertLocal("cal", "one", literal, body("one"))
        val placeholder = put(encoded, "other")
        db.transaction { it.exec("UPDATE todo_outbox SET op_kind = 'MOVE', old_calendar_id = 'cal', old_remote_href = '/cal/old.ics' WHERE todo_id = ?", local.id) }
        val op = TodoOutboxRepository(db).get(local.id)!!
        assertFalse(repo.confirmMoveTarget(local.id, op.generation, literal, body("one"), "tag"))
        assertNotNull(repo.get(placeholder.id))
        assertNull(TodoOutboxRepository(db).get(local.id)?.confirmedTargetHref)
    }

    @Test fun duplicateRemindersAreReencodedAndDeduplicated() {
        val first = put(literal)
        db.transaction { tx ->
            tx.exec("""INSERT INTO todos (id, calendar_id, uid, remote_href, etag, version, icalendar_data, summary, sync_status, created_at_ms, updated_at_ms)
                VALUES ('duplicate', 'cal', 'one', ?, 'old', 1, ?, 'test', 'CLEAN', 1, 1)""", encoded, body("one"))
            for ((id, due) in listOf(first.id to 100L, "duplicate" to 200L)) {
                val identity = cn.vectory.calwidget.core.domain.AlarmIdentity.TodoAlarm(id, "slot", "alarm")
                val alarm = cn.vectory.calwidget.core.domain.AlarmIdCodec.encodeIdentity(identity)
                val fired = cn.vectory.calwidget.core.domain.FiredKeyCodec.encodeIdentity(identity, java.time.Instant.ofEpochSecond(10))
                tx.exec("INSERT INTO snoozes (alarm_key, calendar_id, expected_at_s, due_at_ms) VALUES (?, 'cal', 10, ?)", alarm, due)
                tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, ?)", fired, due)
            }
        }
        assertTrue(repo.preparePull("cal", setOf(literal), true))
        repo.upsertFromRemote("cal", "one", literal, "new", body("one"), "fp", fullLiveHrefs = setOf(literal))
        assertEquals(listOf(first.id), repo.listByCalendar("cal").map { it.id })
        db.transaction { tx ->
            val snooze = tx.query("SELECT alarm_key, due_at_ms FROM snoozes") { it.string(0) to it.long(1) }.single()
            assertEquals(first.id, (cn.vectory.calwidget.core.domain.AlarmIdCodec.decodeIdentity(snooze.first) as cn.vectory.calwidget.core.domain.AlarmIdentity.TodoAlarm).todoId)
            assertEquals(200L, snooze.second)
            val fired = tx.query("SELECT reminder_key, fired_at_ms FROM fired_reminders") { it.string(0) to it.long(1) }.single()
            assertEquals(first.id, (cn.vectory.calwidget.core.domain.FiredKeyCodec.decodeIdentity(fired.first)!!.first as cn.vectory.calwidget.core.domain.AlarmIdentity.TodoAlarm).todoId)
            assertEquals(200L, fired.second)
        }
    }

    @Test fun ambiguousIncrementalIncrementsChannelRevision() {
        put(literal)
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET todos_initialized = 1, channel_revision = 7 WHERE id = 'cal'")
            tx.exec("""INSERT INTO todos (id, calendar_id, uid, remote_href, version, icalendar_data, summary, sync_status, created_at_ms, updated_at_ms)
                VALUES ('duplicate', 'cal', 'one', ?, 1, ?, 'test', 'CLEAN', 1, 1)""", encoded, body("one"))
        }
        assertFalse(repo.preparePull("cal", setOf(literal), false))
        db.transaction { tx ->
            assertEquals(8L, tx.query("SELECT channel_revision FROM calendars WHERE id = 'cal'") { it.long(0) }.single())
            assertEquals(0L, tx.query("SELECT todos_initialized FROM calendars WHERE id = 'cal'") { it.long(0) }.single())
        }
    }

    @Test fun migrationResetsOnlyEnabledTodoChannel() {
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET todos_initialized = 1, events_initialized = 1, ctag = 'keep', sync_token = 'token' WHERE id = 'cal'")
            tx.exec("INSERT INTO calendars (id, account_id, remote_url, display_name, todos_enabled, todos_initialized, updated_at_ms) VALUES ('off', 'a', 'https://dav.example/off/', 'off', 0, 1, 0)")
            tx.exec("PRAGMA user_version = 10")
        }
        SchemaMigrator.migrate(db)
        db.transaction { tx ->
            assertEquals(listOf("0", "1", "keep", "token"), tx.query("SELECT todos_initialized, events_initialized, ctag, sync_token FROM calendars WHERE id = 'cal'") { listOf(it.string(0), it.string(1), it.string(2), it.string(3)) }.single())
            assertEquals(1L, tx.query("SELECT todos_initialized FROM calendars WHERE id = 'off'") { it.long(0) }.single())
        }
    }
}
