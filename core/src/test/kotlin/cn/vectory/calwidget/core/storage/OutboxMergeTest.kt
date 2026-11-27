package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.OutboxOpKind.CREATE
import cn.vectory.calwidget.core.model.OutboxOpKind.DELETE
import cn.vectory.calwidget.core.model.OutboxOpKind.MOVE
import cn.vectory.calwidget.core.model.OutboxOpKind.UPDATE
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** docs/DESIGN.md §4.2 合并表逐行验证（[OutboxRepository.merge] 为纯函数）。 */
class OutboxMergeTest {

    private val t = TestDb()
    private val repo = OutboxRepository(t.db) { 5_000L }
    private val now = 9_000L

    // 事件当前状态：在日历 A，远端 href/etag 已知（已上传过）
    private val uploaded = event("e1", CAL_A, "A/e1.ics", "etag-1")
    private val localOnly = event("e2", CAL_A, null, null, SyncStatus.NEW_LOCAL)

    @Test
    fun row1_none_plus_create_is_create() {
        val r = repo.merge(null, localOnly, NewOp.Create(CAL_A, "A/e2.ics"), now)!!
        assertEquals(CREATE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertEquals("A/e2.ics", r.targetHref)
        assertNull(r.oldCalendarId); assertNull(r.oldRemoteHref); assertNull(r.oldEtag)
        assertEquals(0, r.attemptCount); assertNull(r.lastError); assertEquals(now, r.nextAttemptAtMs)
    }

    @Test
    fun row2_create_plus_update_keeps_create_and_resetsBackoff() {
        val existing = entry("e2", CREATE, CAL_A, "A/old.ics", attemptCount = 3, lastError = "500", nextAttemptAtMs = 123L)
        val r = repo.merge(existing, localOnly, NewOp.Update(CAL_A, "A/e2.ics"), now)!!
        assertEquals(CREATE, r.opKind)
        assertEquals("A/e2.ics", r.targetHref)
        assertEquals(CAL_A, r.targetCalendarId)
        assertEquals(0, r.attemptCount); assertNull(r.lastError); assertEquals(now, r.nextAttemptAtMs)
        // href 为 null 时沿用既有 target_href
        assertEquals("A/e2.ics", repo.merge(r, localOnly, NewOp.Update(CAL_A, null), now)!!.targetHref)
    }

    @Test
    fun row3_create_plus_delete_purges() {
        assertNull(repo.merge(entry("e2", CREATE, CAL_A, "A/e2.ics"), localOnly, NewOp.Delete(null, null), now))
    }

    @Test
    fun row4_none_plus_update_sameCalendar_is_update_withRemoteHref() {
        val r = repo.merge(null, uploaded, NewOp.Update(CAL_A, null), now)!!
        assertEquals(UPDATE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertEquals("A/e1.ics", r.targetHref)
        assertNull(r.oldRemoteHref); assertNull(r.oldEtag)
    }

    @Test
    fun row4b_none_plus_update_crossCalendar_is_move_withOldFromEvent() {
        val r = repo.merge(null, uploaded, NewOp.Update(CAL_B, "B/e1.ics"), now)!!
        assertEquals(MOVE, r.opKind)
        assertEquals(CAL_B, r.targetCalendarId)
        assertEquals("B/e1.ics", r.targetHref)
        assertEquals(CAL_A, r.oldCalendarId)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
    }

    @Test
    fun row5_update_plus_update_sameCalendar_updatesTargetAndResetsBackoff() {
        val existing = entry("e1", UPDATE, CAL_A, "A/e1.ics", attemptCount = 2, lastError = "x", nextAttemptAtMs = 99L)
        val r = repo.merge(existing, uploaded, NewOp.Update(CAL_A, null), now)!!
        assertEquals(UPDATE, r.opKind)
        assertEquals("A/e1.ics", r.targetHref)
        assertEquals(0, r.attemptCount); assertNull(r.lastError); assertEquals(now, r.nextAttemptAtMs)
    }

    @Test
    fun row5b_update_plus_update_newCalendar_becomes_move() {
        val existing = entry("e1", UPDATE, CAL_A, "A/e1.ics", attemptCount = 2, lastError = "x", nextAttemptAtMs = 99L)
        val r = repo.merge(existing, uploaded, NewOp.Update(CAL_B, "B/e1.ics"), now)!!
        assertEquals(MOVE, r.opKind)
        assertEquals(CAL_B, r.targetCalendarId)
        assertEquals("B/e1.ics", r.targetHref)
        assertEquals(CAL_A, r.oldCalendarId)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
        assertEquals(0, r.attemptCount)
    }

    @Test
    fun row6_move_plus_update_backToOriginal_degradesToUpdateAndRestoresRemoteHref() {
        // 本地已处于 MOVE 中间态：calendar_id=B，remote_href 仍是 A 的对象
        val moving = event("e1", CAL_B, "A/e1.ics", "etag-1", SyncStatus.MODIFIED_LOCAL)
        val existing = entry("e1", MOVE, CAL_B, "B/e1.ics", oldCalendarId = CAL_A, oldRemoteHref = "A/e1.ics", oldEtag = "etag-1", attemptCount = 1, lastError = "x", nextAttemptAtMs = 99L)
        val r = repo.merge(existing, moving, NewOp.Update(CAL_A, "A/e1.ics"), now)!!
        assertEquals(UPDATE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertEquals("A/e1.ics", r.targetHref)
        assertNull(r.oldCalendarId); assertNull(r.oldRemoteHref); assertNull(r.oldEtag)
        assertEquals(0, r.attemptCount); assertNull(r.lastError)
    }

    @Test
    fun row6b_move_plus_update_toThirdCalendar_keepsMoveAndOriginalOld() {
        val moving = event("e1", CAL_B, "A/e1.ics", "etag-1")
        val existing = entry("e1", MOVE, CAL_B, "B/e1.ics", oldCalendarId = CAL_A, oldRemoteHref = "A/e1.ics", oldEtag = "etag-1")
        val r = repo.merge(existing, moving, NewOp.Update("C", "C/e1.ics"), now)!!
        assertEquals(MOVE, r.opKind)
        assertEquals("C", r.targetCalendarId)
        assertEquals("C/e1.ics", r.targetHref)
        assertEquals(CAL_A, r.oldCalendarId)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
    }

    @Test
    fun row7_update_plus_delete_is_deleteWithEventHref() {
        val existing = entry("e1", UPDATE, CAL_A, "A/e1.ics", attemptCount = 4, lastError = "x", nextAttemptAtMs = 99L)
        val r = repo.merge(existing, uploaded, NewOp.Delete(null, null), now)!!
        assertEquals(DELETE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertNull(r.targetHref)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
        assertEquals(0, r.attemptCount); assertNull(r.lastError)
    }

    @Test
    fun row8_move_plus_delete_usesMoveOldHrefAndEtag() {
        val moving = event("e1", CAL_B, "A/e1.ics", "etag-1")
        val existing = entry("e1", MOVE, CAL_B, "B/e1.ics", oldCalendarId = CAL_A, oldRemoteHref = "A/e1.ics", oldEtag = "etag-1")
        val r = repo.merge(existing, moving, NewOp.Delete(null, null), now)!!
        assertEquals(DELETE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertNull(r.targetHref)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
    }

    @Test
    fun row8b_cleanupOnlyMove_plus_delete_keepsOldHref() {
        // 步骤 1 已成功：事件 remote_href 已指向 B 的新对象，outbox 只剩对 A 的清理
        val afterStep1 = event("e1", CAL_B, "B/e1.ics", "etag-B")
        val cleanup = entry("e1", MOVE, CAL_B, null, oldCalendarId = CAL_A, oldRemoteHref = "A/e1.ics", oldEtag = "etag-A")
        val r = repo.merge(cleanup, afterStep1, NewOp.Delete(null, null), now)!!
        assertEquals(DELETE, r.opKind)
        assertEquals(CAL_A, r.targetCalendarId)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-A", r.oldEtag)
    }

    @Test
    fun row9_none_plus_delete_usesEventHref() {
        val r = repo.merge(null, uploaded, NewOp.Delete(null, null), now)!!
        assertEquals(DELETE, r.opKind)
        assertEquals("A/e1.ics", r.oldRemoteHref)
        assertEquals("etag-1", r.oldEtag)
        assertEquals(CAL_A, r.targetCalendarId)
        assertNull(r.targetHref)
    }

    @Test
    fun delete_plus_delete_isIdempotentAndInconsistentCombinationsThrow() {
        val existing = entry("e1", DELETE, CAL_A, null, oldRemoteHref = "A/e1.ics", oldEtag = "etag-1", attemptCount = 2)
        assertEquals(existing, repo.merge(existing, uploaded, NewOp.Delete(null, null), now))
        try {
            repo.merge(existing, uploaded, NewOp.Update(CAL_A, null), now)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("不一致"))
        }
        try {
            repo.merge(entry("e1", UPDATE, CAL_A, "A/e1.ics"), localOnly, NewOp.Create(CAL_A, "A/x.ics"), now)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("不一致"))
        }
    }

    @Test
    fun enqueueCreateThenDeletePurgesEventAndOutboxRows() {
        val created = t.events.create(CAL_A, timed("临时", instant("2026-01-05T02:00:00Z")))
        assertEquals(CREATE, t.opOf(created.id))
        t.events.delete(created.id)
        assertNull(t.events.get(created.id))
        assertNull(t.outboxOf(created.id))
        assertTrue(t.strings("SELECT id FROM events").isEmpty())
    }

}
