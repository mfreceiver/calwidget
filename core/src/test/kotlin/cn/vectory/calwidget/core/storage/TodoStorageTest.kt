package cn.vectory.calwidget.core.storage


import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoStorageTest {

    private fun repairBody(uid: String, revision: String = "20260101T000000Z", extra: String = ""): String =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:$uid\r\nDTSTAMP:$revision\r\nSUMMARY:测试\r\n${extra}END:VTODO\r\nEND:VCALENDAR\r\n"

    @Test
    fun emptyUpdateRepairIsAtomicAndIdempotent() {
        val h = Harness()
        val row = h.insertRawTodo("repair")
        val base = repairBody(row.uid!!)
        h.db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", base, row.id) }
        h.todos.updateLocal(row.id, repairBody(row.uid!!, "20260202T000000Z"), TodoFields(summary = row.summary))
        assertEquals(0, h.todos.repairEmptyUpdates(setOf(row.calendarId)))
        assertNotNull(h.outbox.get(row.id))
        assertEquals(1, h.todos.repairEmptyUpdates())
        assertEquals(base, h.todos.get(row.id)!!.icalendarData)
        assertNull(h.outbox.get(row.id))
        assertEquals(0, h.todos.repairEmptyUpdates())
        assertEquals(0L, h.db.query("SELECT todos_initialized FROM calendars WHERE id = ?", "cal-1") { it.long(0) }.single())
    }

    @Test
    fun repairPreservesRealChangesAndUncertainOrFrozenOperations() {
        val h = Harness()
        val row = h.insertRawTodo("keep")
        val base = repairBody(row.uid!!)
        h.db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", base, row.id) }
        val changed = repairBody(row.uid!!, "20260202T000000Z", "X-PRIVATE:changed\r\n")
        h.todos.updateLocal(row.id, changed, TodoFields(summary = row.summary))
        assertEquals(0, h.todos.repairEmptyUpdates())
        assertEquals(changed, h.todos.get(row.id)!!.icalendarData)
        h.db.transaction { tx ->
            tx.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", repairBody(row.uid!!, "20260202T000000Z"), row.id)
            tx.exec("UPDATE calendars SET remote_missing = 1 WHERE id = ?", row.calendarId)
        }
        assertEquals(0, h.todos.repairEmptyUpdates())
        assertNotNull(h.outbox.get(row.id))
        h.db.transaction { tx ->
            tx.exec("UPDATE calendars SET remote_missing = 0 WHERE id = ?", row.calendarId)
            tx.exec("DELETE FROM todo_recreate_baselines WHERE todo_id = ?", row.id)
        }
        assertEquals(0, h.todos.repairEmptyUpdates())
        assertNotNull(h.outbox.get(row.id))
    }

    @Test
    fun deletionConflictOfProvenEmptyUpdateIsRemoved() {
        val h = Harness()
        val row = h.insertRawTodo("deleted")
        val base = repairBody(row.uid!!)
        h.db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", base, row.id) }
        h.todos.updateLocal(row.id, repairBody(row.uid!!, "20260202T000000Z"), TodoFields(summary = row.summary))
        h.todos.markDeletedRemote(row.calendarId, row.remoteHref!!)
        assertEquals(1, h.todos.repairEmptyUpdates())
        assertNull(h.todos.get(row.id))
        assertNull(h.outbox.get(row.id))
        assertEquals(0, h.todos.repairEmptyUpdates())
    }

    @Test
    fun deletionConflictAllowsRejectedAttemptButProtectsUnknownAttempt() {
        for ((result, expected) in listOf("REJECTED" to 1, "UNKNOWN" to 0)) {
            val h = Harness()
            val row = h.insertRawTodo("attempt")
            val base = repairBody(row.uid!!)
            h.db.transaction { it.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", base, row.id) }
            h.todos.updateLocal(row.id, repairBody(row.uid!!, "20260202T000000Z"), TodoFields(summary = row.summary))
            h.todos.markDeletedRemote(row.calendarId, row.remoteHref!!)
            h.db.transaction { tx ->
                tx.exec("UPDATE todo_outbox SET attempt_count = 2 WHERE todo_id = ?", row.id)
                tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                    VALUES (?, 1, 'UPDATE', ?, ?, ?, 1, 'IF_MATCH', ?, 1)""", row.id, row.calendarId, row.remoteHref, base, result)
                tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                    VALUES (?, 2, 'UPDATE', ?, ?, ?, 1, 'IF_MATCH', 'REJECTED', 2)""", row.id, row.calendarId, row.remoteHref, base)
            }
            assertEquals(expected, h.todos.repairEmptyUpdates())
            assertEquals(result == "UNKNOWN", h.todos.get(row.id) != null)
        }
    }

    @Test
    fun emptyUpdateRepairAcceptsOnlyEarlierConfirmedHistoryAlongsideRejectedUpdate() {
        for (scenario in listOf("earlier", "current-generation", "current-version", "unknown", "changed")) {
            val h = Harness()
            val row = h.insertRawTodo("history")
            val base = repairBody(row.uid!!)
            h.db.transaction { tx ->
                tx.exec("UPDATE todos SET icalendar_data = ? WHERE id = ?", base, row.id)
                tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                    VALUES (?, 1, 'CREATE', ?, ?, ?, 1, 'IF_NONE_MATCH', 'CONFIRMED', 1)""", row.id, row.calendarId, row.remoteHref, base)
            }
            val edit = repairBody(row.uid!!, "20260202T000000Z", if (scenario == "changed") "X-PRIVATE:changed\r\n" else "")
            h.todos.updateLocal(row.id, edit, TodoFields(summary = row.summary))
            val pending = h.outbox.get(row.id)!!
            h.db.transaction { tx ->
                tx.exec("UPDATE todo_outbox SET attempt_count = 1, next_attempt_at_ms = 9999999999999 WHERE todo_id = ?", row.id)
                tx.exec("""INSERT INTO todo_put_attempts (todo_id, generation, op_kind, calendar_id, href, icalendar_data, entity_version, cond_kind, result, created_at_ms)
                    VALUES (?, ?, 'UPDATE', ?, ?, ?, 2, 'IF_MATCH', 'REJECTED', 2)""", row.id, pending.generation, row.calendarId, row.remoteHref, edit)
                when (scenario) {
                    "current-generation" -> tx.exec("UPDATE todo_put_attempts SET generation = ? WHERE todo_id = ? AND op_kind = 'CREATE'", pending.generation, row.id)
                    "current-version" -> tx.exec("UPDATE todo_put_attempts SET entity_version = 2 WHERE todo_id = ? AND op_kind = 'CREATE'", row.id)
                    "unknown" -> tx.exec("UPDATE todo_put_attempts SET result = 'UNKNOWN' WHERE todo_id = ? AND op_kind = 'UPDATE'", row.id)
                }
            }
            assertEquals(scenario, if (scenario == "earlier") 1 else 0, h.todos.repairEmptyUpdates())
            if (scenario == "earlier") {
                assertNull(h.outbox.get(row.id))
                assertEquals(base, h.todos.get(row.id)!!.icalendarData)
                assertEquals(2L, h.db.query("SELECT COUNT(*) FROM todo_put_attempts WHERE todo_id = ?", row.id) { it.long(0) }.single())
            } else {
                assertNotNull(h.outbox.get(row.id))
                assertEquals(edit, h.todos.get(row.id)!!.icalendarData)
            }
        }
    }

    @Test
    fun revisionComparisonRetainsNestedAndUnknownContent() {
        val base = repairBody("uid", extra = "BEGIN:VALARM\r\nTRIGGER:-PT5M\r\nEND:VALARM\r\n")
        assertTrue(sameTodoExceptRevision(base, base.replace("20260101", "20260202").replace("\r\n", "\n"), "uid"))
        assertFalse(sameTodoExceptRevision(base, base.replace("-PT5M", "-PT10M"), "uid"))
        assertFalse(sameTodoExceptRevision(base, base.replace("SUMMARY:测试", "SUMMARY:测试\r\nX-EXTRA:yes"), "uid"))
        assertFalse(sameTodoExceptRevision(base, base, "different"))
    }

    @Test
    fun unchangedLocalUpdateKeepsVersionAndExistingOutbox() {
        val h = Harness()
        val clean = h.insertRawTodo("same")
        val fields = TodoFields(summary = clean.summary)
        assertEquals(clean, h.todos.updateLocal(clean.id, clean.icalendarData, fields))
        assertNull(h.outbox.get(clean.id))

        val modified = h.todos.updateLocal(clean.id, "changed", fields)
        val pending = h.outbox.get(clean.id)
        assertNotNull(pending)
        assertEquals(modified, h.todos.updateLocal(clean.id, "changed", fields))
        assertEquals(pending, h.outbox.get(clean.id))
    }

    private class Harness {
        var now: Long = 1_700_000_000_000L
        private var seq = 0
        val db: SqlDatabase = openInMemorySchema()
        val safety = ResourceSafetyStore(db, ResourceTableSet.TODO, clock = { now })
        val outbox = TodoOutboxRepository(db, clock = { now })
        val recurrenceOps = TodoRecurrenceOpRepository(db, clock = { now })
        val todos = TodoRepository(
            db = db,
            clock = { now },
            ids = { "t-${++seq}" },
            safety = safety,
            outbox = outbox,
            recurrenceOps = recurrenceOps,
        )

        init {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                       VALUES ('single', 'https://dav.example.com/', 'user', 'User', ?, ?, 1)""",
                    now, now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, is_visible, todos_enabled, updated_at_ms)
                       VALUES ('cal-1', 'single', 'https://dav.example.com/cal/1/', '清单 1', 1, 1, ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, is_visible, todos_enabled, updated_at_ms)
                       VALUES ('cal-2', 'single', 'https://dav.example.com/cal/2/', '清单 2', 1, 1, ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, is_visible, todos_enabled, updated_at_ms)
                       VALUES ('cal-3', 'single', 'https://dav.example.com/cal/3/', '清单 3', 1, 1, ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, is_visible, todos_enabled, updated_at_ms)
                       VALUES ('cal-hidden', 'single', 'https://dav.example.com/cal/hidden/', '隐藏清单', 0, 1, ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, is_visible, todos_enabled, updated_at_ms)
                       VALUES ('cal-disabled', 'single', 'https://dav.example.com/cal/disabled/', '停用待办', 1, 0, ?)""",
                    now,
                )
                tx.exec("UPDATE calendars SET declared_components = 'VTODO_ONLY'")
            }
        }

        fun insertRawTodo(
            id: String,
            calendarId: String = "cal-1",
            uid: String? = "uid-$id",
            href: String? = "/cal/1/$id.ics",
            etag: String? = "\"e1\"",
            parentUid: String? = null,
            rrule: String? = null,
            effectiveDueEpochMs: Long? = null,
            status: String = "NEEDS-ACTION",
        ): TodoRecord {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO todos (id, calendar_id, uid, remote_href, etag, version, icalendar_data,
                           summary, status, parent_uid, rrule, effective_due_epoch_ms, created_at_ms, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?, 1, 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n',
                           ?, ?, ?, ?, ?, ?, ?)""",
                    id, calendarId, uid, href, etag,
                    "任务-$id", status, parentUid, rrule, effectiveDueEpochMs, now, now,
                )
            }
            return checkNotNull(todos.get(id))
        }
    }

    @Test
    fun conflictDecisionRequiresTheExactLocalAndRemoteSnapshots() {
        val h = Harness()
        val row = h.insertRawTodo("review")
        h.db.transaction { it.exec("UPDATE todos SET sync_status = 'CONFLICT', conflict_remote_deleted = 1 WHERE id = ?", row.id) }
        val shown = checkNotNull(h.todos.get(row.id))
        h.db.transaction { it.exec("UPDATE todos SET conflict_remote_deleted = 0, conflict_remote_ics = 'changed' WHERE id = ?", row.id) }
        val latest = h.todos.get(row.id)
        assertThrows(IllegalStateException::class.java) { h.todos.resolveConflictKeepLocal(row.id, expected = shown) }
        assertThrows(IllegalStateException::class.java) { h.todos.resolveConflictKeepRemote(row.id, expected = shown) }
        assertThrows(IllegalStateException::class.java) {
            h.todos.resolveConflictSaveAsCopy(row.id, "copy", "/cal/1/copy.ics", "copy", expected = shown)
        }
        assertEquals(latest, h.todos.get(row.id))
        assertTrue(h.outbox.listAll().isEmpty())
    }

    @Test
    fun staleWidgetCannotReopenCompletedTodoOrDeleteMovedTask() {
        val h = Harness()
        val shown = h.insertRawTodo("review")
        val actions = cn.vectory.calwidget.core.sync.TodoActions(h.todos, cn.vectory.calwidget.core.ical.VTodoEditor(),
            cn.vectory.calwidget.core.sync.VTodoRecurrenceAdvancer(h.db, CalendarRepository(h.db), h.todos, h.outbox, h.recurrenceOps))
        h.db.transaction { it.exec("UPDATE todos SET status = 'COMPLETED', icalendar_data = 'updated' WHERE id = ?", shown.id) }
        actions.setCompleted(shown, true)
        assertEquals("COMPLETED", h.todos.get(shown.id)?.status)
        h.db.transaction { it.exec("UPDATE todos SET calendar_id = 'cal-2' WHERE id = ?", shown.id) }
        assertThrows(IllegalStateException::class.java) { actions.setCompleted(shown, true) }
        assertThrows(IllegalStateException::class.java) { h.todos.markDeletedLocal(shown.id, shown) }
        assertTrue(h.outbox.listAll().isEmpty())
    }

    @Test
    fun userWritesRecheckListPermissionsAndLeaveSyncAvailable() {
        for (column in listOf("is_visible", "is_local_readonly", "remote_readonly", "todos_enabled", "remote_missing")) {
            val h = Harness()
            val todo = h.insertRawTodo("stale")
            val value = if (column == "is_visible" || column == "todos_enabled") 0 else 1
            h.db.transaction { it.exec("UPDATE calendars SET $column = ? WHERE id = 'cal-1'", value) }
            assertThrows(IllegalStateException::class.java) {
                h.todos.updateLocal(todo.id, "changed", TodoFields(summary = "changed"))
            }
            assertThrows(IllegalStateException::class.java) { h.todos.markDeletedLocal(todo.id) }
            assertThrows(IllegalStateException::class.java) {
                h.todos.insertLocal("cal-1", "new", "/new.ics", "ics")
            }
            assertEquals(todo, h.todos.get(todo.id))
            assertNull(h.outbox.get(todo.id))
            if (column != "remote_missing") {
                h.todos.upsertFromRemote("cal-1", "remote", "/remote.ics", "e", "ics", "fp")
                assertNotNull(h.todos.get(todo.id))
            }
        }
    }

    @Test
    fun legacyAllowsExistingEditsButRejectsCreationAndMoveTarget() {
        val h = Harness()
        val todo = h.insertRawTodo("legacy")
        h.db.transaction { it.exec("UPDATE calendars SET declared_components = 'VEVENT,VTODO', todo_compat = 'LEGACY' WHERE id IN ('cal-1', 'cal-2')") }
        h.todos.updateLocal(todo.id, "edited", TodoFields(summary = "edited"))
        assertThrows(IllegalStateException::class.java) { h.todos.insertLocal("cal-1", "new", "/new.ics", "ics") }
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(todo.id, "moved", TodoFields(), targetCalendarId = "cal-2", targetHref = "/moved.ics")
        }
        assertEquals("cal-1", h.todos.get(todo.id)!!.calendarId)
    }

    // -----------------------------------------------------------------------------------------
    // TodoOutboxRepository 全部状态机合并与世代护栏
    // -----------------------------------------------------------------------------------------

    @Test
    fun todoOutbox_createUpdateAndDeleteCancellation() {
        val h = Harness()

        // CREATE + UPDATE(含换集合) → 保持 CREATE，清零退避，推进世代
        val created = h.todos.insertLocal("cal-1", "u-new", "/cal/1/u-new.ics", "ics-v1", TodoFields(summary = "新待办"))
        val g1 = h.outbox.get(created.id)!!.generation
        assertTrue(h.outbox.recordBackoff(created.id, g1, h.now + 60_000L, "网络超时"))

        val updated = h.outbox.enqueueUpdate(created.id, "cal-2", "/cal/2/u-new.ics")
        assertEquals(ResourceOpKind.CREATE, updated.opKind)
        assertEquals("cal-2", updated.targetCalendarId)
        assertEquals("/cal/2/u-new.ics", updated.targetHref)
        assertEquals(0, updated.attemptCount)
        assertNull(updated.lastError)
        assertTrue(updated.generation > g1)

        // CREATE + DELETE（无未拒 PUT 尝试）→ 物理删除 outbox 与 todos 行
        assertNull(h.todos.markDeletedLocal(created.id))
        assertNull(h.outbox.get(created.id))
        assertNull(h.todos.get(created.id))

        // CREATE + DELETE（存在 UNKNOWN PUT 尝试）→ 保留为 DELETE 清理墓碑
        val t2 = h.todos.insertLocal("cal-1", "u-land", "/cal/1/u-land.ics", "ics-v1")
        val o2 = h.outbox.get(t2.id)!!
        h.safety.recordPutAttempt(
            entityId = t2.id,
            generation = o2.generation,
            opKind = ResourceOpKind.CREATE,
            containerId = "cal-1",
            href = "/cal/1/u-land.ics",
            body = "ics-v1",
            entityVersion = 1,
            condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
        )
        val tombstone = h.todos.markDeletedLocal(t2.id)
        assertNotNull(tombstone)
        assertEquals(ResourceSyncStatus.DELETED_LOCAL, tombstone!!.syncStatus)
        val delOp = h.outbox.get(t2.id)!!
        assertEquals(ResourceOpKind.DELETE, delOp.opKind)
        assertEquals("/cal/1/u-land.ics", delOp.oldRemoteHref)
        assertNull(delOp.oldEtag)
    }

    @Test
    fun todoOutbox_updateToMoveRoundTripAndMovePlusDeleteGuards() {
        val h = Harness()
        val t = h.insertRawTodo("m1", calendarId = "cal-1", href = "/cal/1/m1.ics", etag = "\"e1\"")

        // UPDATE -> MOVE(保留最初 old_*)
        val u1 = h.outbox.enqueueUpdate(t.id, "cal-1", "/cal/1/m1.ics")
        assertEquals(ResourceOpKind.UPDATE, u1.opKind)
        val m1 = h.outbox.enqueueMove(t.id, "cal-2", "/cal/2/m1.ics")
        assertEquals(ResourceOpKind.MOVE, m1.opKind)
        assertEquals("cal-1", m1.oldCalendarId)
        assertEquals("/cal/1/m1.ics", m1.oldRemoteHref)
        assertEquals("\"e1\"", m1.oldEtag)

        // MOVE -> 再换到 cal-3，仍保留原始 cal-1 old_*
        val m2 = h.outbox.enqueueUpdate(t.id, "cal-3", "/cal/3/m1.ics")
        assertEquals(ResourceOpKind.MOVE, m2.opKind)
        assertEquals("cal-3", m2.targetCalendarId)
        assertEquals("cal-1", m2.oldCalendarId)
        assertEquals("/cal/1/m1.ics", m2.oldRemoteHref)
        assertEquals("\"e1\"", m2.oldEtag)

        // MOVE + UPDATE 换回原集合 → 退化回 UPDATE 并恢复 old_remote_href
        val back = h.outbox.enqueueUpdate(t.id, "cal-1", "/cal/1/other.ics")
        assertEquals(ResourceOpKind.UPDATE, back.opKind)
        assertEquals("cal-1", back.targetCalendarId)
        assertEquals("/cal/1/m1.ics", back.targetHref)
        assertNull(back.oldCalendarId)
        assertNull(back.oldRemoteHref)
        assertNull(back.oldEtag)

        // 重新进入 MOVE，测试 confirmedTarget + sourceDeleteRequest + sourceDeleted 世代护栏
        val m3 = h.outbox.enqueueMove(t.id, "cal-2", "/cal/2/m1.ics")
        val oldGen = m3.generation - 1L
        assertFalse(h.outbox.markConfirmedTarget(t.id, oldGen, "/cal/2/m1.ics", "ics-new", "\"e-new\""))
        assertTrue(h.outbox.markConfirmedTarget(t.id, m3.generation, "/cal/2/m1.ics", "ics-new", "\"e-new\""))
        val cleanup = h.outbox.get(t.id)!!
        assertTrue(cleanup.isMoveCleanupOnly)
        assertNull(cleanup.targetHref)
        assertEquals("ics-new", cleanup.confirmedTargetIcs)
        assertEquals("\"e-new\"", cleanup.confirmedTargetEtag)

        // 清理态换到另一个集合必须拒绝
        assertThrows(IllegalStateException::class.java) {
            h.outbox.enqueueUpdate(t.id, "cal-3", "/cal/3/m1.ics")
        }

        // 弱 ETag 拒绝；旧世代拒绝；当前世代成功
        assertThrows(IllegalArgumentException::class.java) {
            h.outbox.recordSourceDeleteRequest(t.id, m3.generation, "W/\"e1\"")
        }
        assertFalse(h.outbox.recordSourceDeleteRequest(t.id, oldGen, "\"e1\""))
        assertTrue(h.outbox.recordSourceDeleteRequest(t.id, m3.generation, "\"e1\""))
        assertEquals("\"e1\"", h.outbox.get(t.id)!!.sourceDeleteEtag)

        // MOVE + DELETE → 保留 old_* 和 source_delete_etag，并推进世代
        val delAfterMove = h.outbox.enqueueDelete(t.id)!!
        assertEquals(ResourceOpKind.DELETE, delAfterMove.opKind)
        assertEquals("cal-1", delAfterMove.oldCalendarId)
        assertEquals("/cal/1/m1.ics", delAfterMove.oldRemoteHref)
        assertEquals("\"e1\"", delAfterMove.oldEtag)
        assertEquals("\"e1\"", delAfterMove.sourceDeleteEtag)
        assertFalse(delAfterMove.sourceDeleted)
        assertTrue(delAfterMove.generation > m3.generation)

        // 旧世代 markSourceDeleted 被拒；当前世代成功并清空 source_delete_etag
        assertFalse(h.outbox.markSourceDeleted(t.id, m3.generation))
        assertTrue(h.outbox.markSourceDeleted(t.id, delAfterMove.generation))
        val afterSrcDel = h.outbox.get(t.id)!!
        assertTrue(afterSrcDel.sourceDeleted)
        assertNull(afterSrcDel.sourceDeleteEtag)

        // 已标记 source_deleted 后拒绝再写 source_delete_etag
        assertFalse(h.outbox.recordSourceDeleteRequest(t.id, delAfterMove.generation, "\"e1\""))

        // complete 同样受世代护栏保护
        assertFalse(h.outbox.complete(t.id, m3.generation))
        assertTrue(h.outbox.complete(t.id, delAfterMove.generation))
        assertNull(h.outbox.get(t.id))
    }

    @Test
    fun todoOutbox_listDueOrdersWritesBeforeDeletesAndRespectsNextAttempt() {
        val h = Harness()
        val t1 = h.insertRawTodo("d1")
        val t2 = h.insertRawTodo("d2")
        val t3 = h.insertRawTodo("d3")

        h.outbox.enqueueDelete(t1.id)
        h.now += 10
        h.outbox.enqueueUpdate(t2.id, "cal-1", "/cal/1/d2.ics")
        h.now += 10
        val u3 = h.outbox.enqueueUpdate(t3.id, "cal-1", "/cal/1/d3.ics")
        h.outbox.recordBackoff(t3.id, u3.generation, h.now + 5_000L, "暂时失败")

        val dueNow = h.outbox.listDue(h.now)
        assertEquals(listOf(t2.id, t1.id), dueNow.map { it.todoId })

        val dueLater = h.outbox.listDue(h.now + 5_000L)
        assertEquals(listOf(t2.id, t3.id, t1.id), dueLater.map { it.todoId })
    }

    // -----------------------------------------------------------------------------------------
    // TodoRepository 子任务环检测、活跃父子禁跨集合 MOVE、孤儿父 UID 查询与可见到期查询
    // -----------------------------------------------------------------------------------------

    @Test
    fun todoRepository_parentCycleDetectionSelfTwoHopAndThreeHop() {
        val h = Harness()
        val a = h.insertRawTodo("a", uid = "uid-a", parentUid = null)
        val b = h.insertRawTodo("b", uid = "uid-b", parentUid = "uid-a")
        val c = h.insertRawTodo("c", uid = "uid-c", parentUid = "uid-b")
        h.insertRawTodo("d", uid = "uid-d", parentUid = null)

        // 自环: a -> a
        assertTrue(h.todos.wouldCreateParentCycle("cal-1", "uid-a", "uid-a"))
        // 2 跳: a -> b -> a
        assertTrue(h.todos.wouldCreateParentCycle("cal-1", "uid-a", "uid-b"))
        // 3 跳: a -> c -> b -> a
        assertTrue(h.todos.wouldCreateParentCycle("cal-1", "uid-a", "uid-c"))
        // 无环: d -> c -> b -> a
        assertFalse(h.todos.wouldCreateParentCycle("cal-1", "uid-d", "uid-c"))
        // 跨集合隔离：cal-2 上不存在该链
        assertFalse(h.todos.wouldCreateParentCycle("cal-2", "uid-a", "uid-c"))

        // updateLocal 阻止引入成环
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(a.id, "ics", TodoFields(summary = "A", parentUid = "uid-c"))
        }
        // insertLocal 阻止自环
        assertThrows(IllegalStateException::class.java) {
            h.todos.insertLocal("cal-1", "uid-self", "/cal/1/self.ics", "ics", TodoFields(parentUid = "uid-self"))
        }

        // 预存断环（x <-> y）：查询不会死循环
        h.insertRawTodo("x", uid = "uid-x", parentUid = "uid-y")
        h.insertRawTodo("y", uid = "uid-y", parentUid = "uid-x")
        assertFalse(h.todos.wouldCreateParentCycle("cal-1", "uid-d", "uid-x"))
        assertTrue(h.todos.wouldCreateParentCycle("cal-1", "uid-x", "uid-y"))
        assertNotNull(b)
        assertNotNull(c)
    }

    @Test
    fun todoRepository_forbidsCrossCalendarMoveWithActiveParentOrChildAndListsOrphans() {
        val h = Harness()
        val parent = h.insertRawTodo("p", uid = "uid-p", parentUid = null)
        val child = h.insertRawTodo("ch", uid = "uid-ch", parentUid = "uid-p")
        val orphan = h.insertRawTodo("or", uid = "uid-or", parentUid = "uid-missing-parent")
        val solo = h.insertRawTodo("solo", uid = "uid-solo", parentUid = null)

        assertTrue(h.todos.hasActiveParentOrChild("cal-1", parent.uid, parent.parentUid))
        assertTrue(h.todos.hasActiveParentOrChild("cal-1", child.uid, child.parentUid))
        assertFalse(h.todos.hasActiveParentOrChild("cal-1", orphan.uid, orphan.parentUid))
        assertFalse(h.todos.hasActiveParentOrChild("cal-1", solo.uid, solo.parentUid))

        // 孤儿查询只返回指向不存在/已删除父任务的待办
        assertEquals(listOf(orphan.id), h.todos.listOrphanTodos("cal-1").map { it.id })

        // 有活跃子任务的父任务禁止跨集合 MOVE
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(parent.id, "ics-p2", TodoFields(summary = "P"), targetCalendarId = "cal-2", targetHref = "/cal/2/p.ics")
        }
        // 有活跃父任务的子任务禁止跨集合 MOVE
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(child.id, "ics-ch2", TodoFields(summary = "CH", parentUid = "uid-p"), targetCalendarId = "cal-2", targetHref = "/cal/2/ch.ics")
        }

        // 孤儿任务与独立任务允许跨集合 MOVE
        val movedOrphan = h.todos.updateLocal(orphan.id, "ics-or2", TodoFields(summary = "OR", parentUid = "uid-missing-parent"), targetCalendarId = "cal-2", targetHref = "/cal/2/or.ics")
        assertEquals("cal-2", movedOrphan.calendarId)
        assertEquals(ResourceOpKind.MOVE, h.outbox.get(orphan.id)?.opKind)

        // 父任务被本地标记删除后，子任务成为孤儿，且不再受活跃父约束
        h.todos.markDeletedLocal(parent.id)
        assertEquals(listOf(child.id), h.todos.listOrphanTodos("cal-1").map { it.id })
        assertFalse(h.todos.hasActiveParentOrChild("cal-1", child.uid, child.parentUid))
        val movedChild = h.todos.updateLocal(child.id, "ics-ch3", TodoFields(summary = "CH", parentUid = "uid-p"), targetCalendarId = "cal-2", targetHref = "/cal/2/ch.ics")
        assertEquals("cal-2", movedChild.calendarId)
    }

    @Test
    fun todoRepository_listVisibleDueTodosFiltersAndSorts() {
        val h = Harness()
        val tLate = h.insertRawTodo("late", calendarId = "cal-1", effectiveDueEpochMs = 2000L)
        val tEarlyLowPrio = h.insertRawTodo("early-low", calendarId = "cal-1", effectiveDueEpochMs = 1000L)
        h.insertRawTodo("no-due", calendarId = "cal-1", effectiveDueEpochMs = null)
        h.insertRawTodo("done", calendarId = "cal-1", effectiveDueEpochMs = 500L, status = "COMPLETED")
        h.insertRawTodo("cancelled", calendarId = "cal-1", effectiveDueEpochMs = 600L, status = "CANCELLED")
        h.insertRawTodo("hidden-cal", calendarId = "cal-hidden", effectiveDueEpochMs = 100L)
        h.insertRawTodo("disabled-cal", calendarId = "cal-disabled", effectiveDueEpochMs = 100L)
        h.todos.quarantineFromRemote("cal-1", "/cal/1/q.ics", "\"q\"", "bad", "PARSE_ERROR")

        val visible = h.todos.listVisibleDueTodos()
        assertEquals(listOf(tEarlyLowPrio.id, tLate.id), visible.map { it.id })
    }

    // -----------------------------------------------------------------------------------------
    // TodoRecurrenceOpRepository 状态流转、无外键保留与活跃操作互斥
    // -----------------------------------------------------------------------------------------

    @Test
    fun recurrenceOps_stateTransitionsAndNoCascadeRetention() {
        val h = Harness()
        val master = h.insertRawTodo("rec-1", uid = "uid-rec-1", rrule = "FREQ=DAILY;COUNT=3")

        val pending = h.recurrenceOps.createPending(
            masterTodoId = master.id,
            slotKey = "D:2026-12-20",
            originCalendarId = "cal-1",
            masterUid = "uid-rec-1",
            masterHref = "/cal/1/rec-1.ics",
            masterEtag = "\"e1\"",
            masterGeneration = 1L,
            originRrule = "FREQ=DAILY;COUNT=3",
            expectedNextDue = "2026-12-21",
            expectedNextRrule = "FREQ=DAILY;COUNT=2",
            archiveUid = "uid-rec-1-arch-20261220",
            archiveHref = "/cal/1/uid-rec-1-arch-20261220.ics",
        )
        assertEquals(TodoRecurrenceOpState.PENDING, pending.state)
        assertTrue(pending.isActive)
        assertTrue(h.recurrenceOps.hasActiveOp(master.id))
        assertEquals(1, h.recurrenceOps.listActive().size)

        // PENDING 不能直接跳到 MASTER_CONFIRMED
        assertFalse(h.recurrenceOps.markMasterConfirmed(master.id, "D:2026-12-20"))

        // PENDING → ARCHIVE_CONFIRMED → MASTER_CONFIRMED → DONE
        assertTrue(
            h.recurrenceOps.markArchiveConfirmed(
                masterTodoId = master.id,
                slotKey = "D:2026-12-20",
                archiveTodoId = "arch-id-1",
                archiveEtag = "\"arch-e1\"",
                archiveContentFp = "fp-arch",
            ),
        )
        val archConfirmed = h.recurrenceOps.get(master.id, "D:2026-12-20")!!
        assertEquals(TodoRecurrenceOpState.ARCHIVE_CONFIRMED, archConfirmed.state)
        assertEquals("arch-id-1", archConfirmed.archiveTodoId)
        assertEquals("\"arch-e1\"", archConfirmed.archiveEtag)
        assertEquals("fp-arch", archConfirmed.archiveContentFp)

        assertTrue(h.recurrenceOps.markMasterConfirmed(master.id, "D:2026-12-20"))
        assertEquals(TodoRecurrenceOpState.MASTER_CONFIRMED, h.recurrenceOps.get(master.id, "D:2026-12-20")!!.state)
        // 不可从 MASTER_CONFIRMED 回退到 ARCHIVE_CONFIRMED
        assertFalse(h.recurrenceOps.markArchiveConfirmed(master.id, "D:2026-12-20", "x", "y", "z"))

        assertTrue(h.recurrenceOps.markDone(master.id, "D:2026-12-20"))
        val done = h.recurrenceOps.get(master.id, "D:2026-12-20")!!
        assertEquals(TodoRecurrenceOpState.DONE, done.state)
        assertFalse(done.isActive)
        assertFalse(h.recurrenceOps.hasActiveOp(master.id))
        assertTrue(h.recurrenceOps.listActiveForMaster(master.id).isEmpty())

        // 已 DONE 不能再 markDone / markConflict
        assertFalse(h.recurrenceOps.markDone(master.id, "D:2026-12-20"))
        assertFalse(h.recurrenceOps.markConflict(master.id, "D:2026-12-20", "late error"))

        // 新槽位测试 markConflict 与无外键级联保留
        h.recurrenceOps.createPending(
            masterTodoId = master.id,
            slotKey = "D:2026-12-21",
            originCalendarId = "cal-1",
            masterUid = "uid-rec-1",
            masterHref = "/cal/1/rec-1.ics",
            masterEtag = "\"e2\"",
            masterGeneration = 2L,
            originRrule = "FREQ=DAILY;COUNT=2",
            expectedNextDue = "2026-12-22",
            expectedNextRrule = "FREQ=DAILY;COUNT=1",
            archiveUid = "uid-rec-1-arch-20261221",
            archiveHref = "/cal/1/uid-rec-1-arch-20261221.ics",
        )
        // 远端删除 CLEAN 主任务时：主任务行移除，但 todo_recurrence_ops 保留并被标记为 CONFLICT（旧 DONE 记录保持 DONE）
        assertNull(h.todos.markDeletedRemote("cal-1", "/cal/1/rec-1.ics"))
        assertNull(h.todos.get(master.id))
        val retainedActive = h.recurrenceOps.get(master.id, "D:2026-12-21")!!
        assertEquals(TodoRecurrenceOpState.CONFLICT, retainedActive.state)
        assertNotNull(retainedActive.lastError)
        assertEquals(TodoRecurrenceOpState.DONE, h.recurrenceOps.get(master.id, "D:2026-12-20")!!.state)
    }

    @Test
    fun todoRepository_activeRecurrenceOpMutualExclusionAndFrozenGeneration() {
        val h = Harness()
        val master = h.insertRawTodo("rec-m", uid = "uid-rec-m", rrule = "FREQ=WEEKLY;COUNT=5")
        h.recurrenceOps.createPending(
            masterTodoId = master.id,
            slotKey = "D:2026-12-20",
            originCalendarId = "cal-1",
            masterUid = "uid-rec-m",
            masterHref = "/cal/1/rec-m.ics",
            masterEtag = "\"e1\"",
            masterGeneration = 1L,
            originRrule = "FREQ=WEEKLY;COUNT=5",
            expectedNextDue = "2026-12-27",
            expectedNextRrule = "FREQ=WEEKLY;COUNT=4",
            archiveUid = "uid-rec-m-arch",
            archiveHref = "/cal/1/uid-rec-m-arch.ics",
        )

        // 活跃重复操作期间：禁止硬删、本地删除、跨集合 MOVE、显式 rruleChanged 与修改 fields.rrule
        assertThrows(IllegalStateException::class.java) { h.todos.deleteHard(master.id) }
        assertThrows(IllegalStateException::class.java) { h.todos.markDeletedLocal(master.id) }
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(
                master.id, "ics",
                TodoFields(summary = "移动", rrule = "FREQ=WEEKLY;COUNT=5"),
                targetCalendarId = "cal-2",
                targetHref = "/cal/2/rec-m.ics",
            )
        }
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(
                master.id, "ics",
                TodoFields(summary = "改规则", rrule = "FREQ=WEEKLY;COUNT=5"),
                rruleChanged = true,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(
                master.id, "ics",
                TodoFields(summary = "改规则", rrule = "FREQ=DAILY;COUNT=5"),
            )
        }

        // 普通字段编辑允许执行并递增 todos.version，但不篡改冻结的 master_generation
        val edited = h.todos.updateLocal(
            master.id,
            "ics-edited-summary",
            TodoFields(summary = "新标题", description = "新备注", rrule = "FREQ=WEEKLY;COUNT=5"),
        )
        assertEquals(2, edited.version)
        assertEquals("新标题", edited.summary)
        assertEquals(1L, h.recurrenceOps.get(master.id, "D:2026-12-20")!!.masterGeneration)

        // cancelByMasterDeleted 直接调用同样只标 CONFLICT 不删除
        assertEquals(1, h.recurrenceOps.cancelByMasterDeleted(master.id))
        assertEquals(TodoRecurrenceOpState.CONFLICT, h.recurrenceOps.get(master.id, "D:2026-12-20")!!.state)

        // 收敛 DONE 后解除互斥，允许硬删
        assertTrue(h.recurrenceOps.markDone(master.id, "D:2026-12-20"))
        assertTrue(h.todos.deleteHard(master.id))
        assertNull(h.todos.get(master.id))
    }

    // -----------------------------------------------------------------------------------------
    // 双护栏 (generation, version) 推送结算、隔离只读保护与冲突三分支消解
    // -----------------------------------------------------------------------------------------

    @Test
    fun todoRepository_dualGuardPushSettlement() {
        val h = Harness()

        // 1. 世代与版本双匹配 → CLEAN + 记录标签配对 + 清 outbox
        val t1 = h.todos.insertLocal("cal-1", "u-1", "/cal/1/u-1.ics", "ics-1", TodoFields(summary = "S1"))
        val o1 = h.outbox.get(t1.id)!!
        assertFalse(
            h.todos.settlePushSuccess(
                t1.id, o1.generation + 99L, t1.version, "cal-1", "/cal/1/u-1.ics", "\"e1\"", "fp-1",
            ),
        )
        assertTrue(
            h.todos.settlePushSuccess(
                t1.id, o1.generation, t1.version, "cal-1", "/cal/1/u-1.ics", "\"e1\"", "fp-1",
            ),
        )
        val settled1 = h.todos.get(t1.id)!!
        assertEquals(ResourceSyncStatus.CLEAN, settled1.syncStatus)
        assertEquals("/cal/1/u-1.ics", settled1.remoteHref)
        assertEquals("\"e1\"", settled1.etag)
        assertNull(h.outbox.get(t1.id))
        assertTrue(h.safety.isPairedStrongTag(t1.id, "/cal/1/u-1.ics", "\"e1\"", "fp-1"))

        // 2. 飞行期间本地编辑（version 已变，generation 未变）→ 推进 remoteHref/etag，保持 MODIFIED_LOCAL 并转 UPDATE
        val t2 = h.todos.insertLocal("cal-1", "u-2", "/cal/1/u-2.ics", "ics-v1", TodoFields(summary = "S2"))
        val o2 = h.outbox.get(t2.id)!!
        val edited = h.todos.updateLocal(t2.id, "ics-v2", TodoFields(summary = "S2-本地编辑"))
        assertEquals(2, edited.version)
        assertTrue(
            h.todos.settlePushSuccess(
                t2.id, o2.generation, 1, "cal-1", "/cal/1/u-2.ics", "\"e-srv\"", "fp-v1",
            ),
        )
        val afterRace = h.todos.get(t2.id)!!
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, afterRace.syncStatus)
        assertEquals("/cal/1/u-2.ics", afterRace.remoteHref)
        assertEquals("\"e-srv\"", afterRace.etag)
        assertEquals(ResourceOpKind.UPDATE, h.outbox.get(t2.id)?.opKind)

        // 3. settlePushConflict & settlePushError 世代护栏
        val o2Now = h.outbox.get(t2.id)!!
        assertFalse(h.todos.settlePushError(t2.id, o2Now.generation + 1L, "错世代"))
        assertTrue(h.todos.settlePushError(t2.id, o2Now.generation, "400 Bad Request"))
        assertEquals(ResourceSyncStatus.ERROR, h.todos.get(t2.id)!!.syncStatus)

        assertFalse(
            h.todos.settlePushConflict(
                t2.id, o2Now.generation + 1L, "/cal/1/u-2.ics", "\"e2\"", "ics-r", false, "fp-r", "错世代",
            ),
        )
        assertTrue(
            h.todos.settlePushConflict(
                t2.id, o2Now.generation, "/cal/1/u-2.ics", "\"e2\"", "ics-r", false, "fp-r", "412 Conflict",
            ),
        )
        assertEquals(ResourceSyncStatus.CONFLICT, h.todos.get(t2.id)!!.syncStatus)
        assertEquals("ics-r", h.todos.get(t2.id)!!.conflictRemoteIcs)

        // 4. refreshVerifiedEtag 替换标签配对
        h.todos.refreshVerifiedEtag(t1.id, "/cal/1/u-1.ics", "\"e1-new\"", "fp-1-new")
        assertEquals("\"e1-new\"", h.todos.get(t1.id)!!.etag)
        assertFalse(h.safety.isPairedStrongTag(t1.id, "/cal/1/u-1.ics", "\"e1\""))
        assertTrue(h.safety.isPairedStrongTag(t1.id, "/cal/1/u-1.ics", "\"e1-new\"", "fp-1-new"))

        // 5. settlePushDeleteSuccess 校验 generation 与 opKind == DELETE
        val tombstone = h.todos.markDeletedLocal(t1.id)!!
        val delOp = h.outbox.get(tombstone.id)!!
        assertFalse(h.todos.settlePushDeleteSuccess(tombstone.id, delOp.generation + 1L))
        assertTrue(h.todos.settlePushDeleteSuccess(tombstone.id, delOp.generation))
        assertNull(h.todos.get(tombstone.id))
        assertNull(h.outbox.get(tombstone.id))
    }

    @Test
    fun todoRepository_quarantineReadOnlyAndThreeBranchConflictResolution() {
        val h = Harness()

        // 隔离缺 UID 与 COUNT=0
        val noUid = h.todos.quarantineFromRemote("cal-1", "/cal/1/no-uid.ics", "\"q1\"", "bad-ics", "MISSING_UID", uid = null)
        assertTrue(noUid.isQuarantined)
        assertNull(noUid.uid)
        assertThrows(IllegalStateException::class.java) {
            h.todos.updateLocal(noUid.id, "mod", TodoFields(summary = "改写隔离"))
        }

        // 脏行不被 quarantineFromRemote 覆盖
        val base = (h.todos.upsertFromRemote(
            "cal-1", "u-c", "/cal/1/u-c.ics", "\"e1\"", "ics-r1", "fp-r1", TodoFields(summary = "原始"),
        ) as TodoUpsertResult.Inserted).todo
        assertTrue(
            h.todos.upsertFromRemote(
                "cal-1", "u-c", "/cal/1/u-c.ics", "\"e1\"", "ics-r1", "fp-r1", TodoFields(summary = "原始"),
            ) is TodoUpsertResult.Unchanged,
        )
        assertTrue(
            h.todos.upsertFromRemote(
                "cal-1", "u-c", "/cal/1/u-c.ics", "\"e2\"", "ics-r2", "fp-r2", TodoFields(summary = "远端v2"),
            ) is TodoUpsertResult.UpdatedClean,
        )
        h.todos.updateLocal(base.id, "ics-local", TodoFields(summary = "本地v3"))
        val protected = h.todos.quarantineFromRemote("cal-1", "/cal/1/u-c.ics", "\"e3\"", "corrupt", "INVALID_COUNT_ZERO")
        assertEquals("ics-local", protected.icalendarData)
        assertNull(protected.quarantineReason)

        // 脏行跳过 & 冲突分叉
        assertTrue(
            h.todos.upsertFromRemote("cal-1", "u-c", "/cal/1/u-c.ics", "\"e3\"", "ics-r3", "fp-r3", markConflictWhenDirty = false)
                is TodoUpsertResult.SkippedDirty,
        )
        val forked = h.todos.upsertFromRemote("cal-1", "u-c", "/cal/1/u-c.ics", "\"e3\"", "ics-r3", "fp-r3")
        assertTrue(forked is TodoUpsertResult.MarkedConflict)

        // 分支 1：SaveAsCopy
        val copyRes = h.todos.resolveConflictSaveAsCopy(
            id = base.id,
            newUid = "u-c-copy",
            newTargetHref = "/cal/1/u-c-copy.ics",
            copyIcalendarData = "ics-local",
            copyFields = TodoFields(summary = "本地副本"),
            remoteFields = TodoFields(summary = "远端v3"),
            remoteContentFp = "fp-r3",
        )
        assertEquals(ResourceSyncStatus.CLEAN, copyRes.resolvedOriginal.syncStatus)
        assertEquals("ics-r3", copyRes.resolvedOriginal.icalendarData)
        assertEquals(ResourceSyncStatus.NEW_LOCAL, copyRes.copy.syncStatus)
        assertEquals(ResourceOpKind.CREATE, h.outbox.get(copyRes.copy.id)?.opKind)

        // 分支 2：KeepRemote
        h.todos.updateLocal(base.id, "ics-local-2", TodoFields(summary = "本地2"))
        h.todos.upsertFromRemote("cal-1", "u-c", "/cal/1/u-c.ics", "\"e4\"", "ics-r4", "fp-r4")
        val keptRemote = h.todos.resolveConflictKeepRemote(base.id, TodoFields(summary = "远端v4"), contentFp = "fp-r4")!!
        assertEquals(ResourceSyncStatus.CLEAN, keptRemote.syncStatus)
        assertEquals("ics-r4", keptRemote.icalendarData)

        // 分支 3：KeepLocal（远端已删 → 转 NEW_LOCAL 重建）
        h.todos.updateLocal(base.id, "ics-local-3", TodoFields(summary = "本地3"))
        val delConflict = h.todos.markDeletedRemote("cal-1", "/cal/1/u-c.ics")!!
        assertTrue(delConflict.conflictRemoteDeleted)
        val recreated = h.todos.resolveConflictKeepLocal(base.id, newTargetHrefForRecreate = "/cal/1/u-c-re.ics")
        assertEquals(ResourceSyncStatus.NEW_LOCAL, recreated.syncStatus)
        assertNull(recreated.remoteHref)
        assertEquals(ResourceOpKind.CREATE, h.outbox.get(base.id)?.opKind)
        assertEquals("/cal/1/u-c-re.ics", h.outbox.get(base.id)?.targetHref)
    }
}
