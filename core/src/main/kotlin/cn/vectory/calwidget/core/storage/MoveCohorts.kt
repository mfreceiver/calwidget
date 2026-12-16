package cn.vectory.calwidget.core.storage

/**
 * 同批共迁组（`sync_move_cohorts`，见 [Schema.ensureStructure]）里的一个成员：它在目标日历上**获确认**的副本。
 * 每条源 DELETE 之前都要整组复核，所以成员键与确认内容随清理态持久化到全组结算——
 * 已先完成自己清理（源已删、outbox 已清）的成员仍留在其余成员的复核集合里（[settled]），不因它的 outbox 消失而退出门禁。
 */
internal data class MoveCohortMember(
    val eventId: String,
    val confirmedHref: String,
    val confirmedIcs: String,
    val confirmedEtag: String?,
    /** 本成员的源副本已删、outbox 已清：留在组里只作复核对象，不再有待保护的源副本。 */
    val settled: Boolean,
)

internal fun SqlTx.selectMoveCohort(uid: String, targetCalendarId: String): List<MoveCohortMember> = query(
    """SELECT member_event_id, confirmed_href, confirmed_ics, confirmed_etag, settled FROM sync_move_cohorts
       WHERE uid = ? AND target_calendar_id = ? ORDER BY created_at_ms, member_event_id""",
    uid, targetCalendarId,
) {
    MoveCohortMember(
        eventId = it.string(0),
        confirmedHref = it.string(1),
        confirmedIcs = it.string(2),
        confirmedEtag = if (it.isNull(3)) null else it.string(3),
        settled = it.long(4) != 0L,
    )
}

internal fun SqlTx.recordMoveCohort(
    uid: String,
    targetCalendarId: String,
    members: Collection<MoveCohortMember>,
    nowMs: Long,
) {
    for (member in members) {
        exec(
            """INSERT OR REPLACE INTO sync_move_cohorts
               (member_event_id, uid, target_calendar_id, confirmed_href, confirmed_ics, confirmed_etag, settled, created_at_ms)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            member.eventId, uid, targetCalendarId, member.confirmedHref, member.confirmedIcs, member.confirmedEtag,
            if (member.settled) 1 else 0, nowMs,
        )
    }
}

internal fun SqlTx.removeMoveCohortMember(eventId: String) {
    exec("DELETE FROM sync_move_cohorts WHERE member_event_id = ?", eventId)
}

/** 成员结算（源副本已删、outbox 已清）；组里再没有待清理的成员时整组结清，记录随之删除。 */
internal fun SqlTx.markMoveCohortMemberSettled(eventId: String) {
    exec("UPDATE sync_move_cohorts SET settled = 1 WHERE member_event_id = ?", eventId)
    exec(
        """DELETE FROM sync_move_cohorts
           WHERE uid = (SELECT uid FROM sync_move_cohorts WHERE member_event_id = ?)
             AND target_calendar_id = (SELECT target_calendar_id FROM sync_move_cohorts WHERE member_event_id = ?)
             AND NOT EXISTS (
                 SELECT 1 FROM sync_move_cohorts s
                 WHERE s.uid = sync_move_cohorts.uid AND s.target_calendar_id = sync_move_cohorts.target_calendar_id AND s.settled = 0
             )""",
        eventId, eventId,
    )
}
