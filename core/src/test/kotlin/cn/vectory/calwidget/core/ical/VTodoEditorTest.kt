package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.domain.TodoChecklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class VTodoEditorTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")
    private val editor = VTodoEditor()
    private val icsEditor = DefaultIcsEditor()
    private val now = Instant.parse("2026-05-01T10:00:00Z")

    private fun wrap(body: String): String =
        "BEGIN:VCALENDAR\r\n" +
            "VERSION:2.0\r\n" +
            "PRODID:-//Test//VTodo//EN\r\n" +
            body +
            "END:VCALENDAR\r\n"

    private fun vtodo(uid: String = "todo-1", extra: String = ""): String = wrap(
        "BEGIN:VTODO\r\n" +
            "UID:$uid\r\n" +
            "DTSTAMP:20260501T000000Z\r\n" +
            "SUMMARY:测试待办\r\n" +
            extra +
            "END:VTODO\r\n",
    )

    @Test
    fun whitespaceDescriptionSurvivesParsingAndTitleEdit() {
        val original = vtodo(extra = "DESCRIPTION:  \t \r\n")
        assertEquals("  \t ", editor.parse(original, "todo-1", shanghai)!!.description)
        val edited = editor.update(original, "todo-1", VTodoDraft(summary = "新标题", description = "  \t "), now, shanghai)
        assertEquals("  \t ", editor.parse(edited, "todo-1", shanghai)!!.description)
        assertTrue(edited.contains("DESCRIPTION:  \t \r\n"))
    }

    // ---------------------------------------------------------------- 时间模型表（6 行）

    @Test
    fun updateDescriptionPreservesOtherPropertiesAndAlarms() {
        val original = vtodo(extra = "DESCRIPTION:- [ ] first\\n- [x] second\r\nX-EXTRA:value\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:提醒\r\nTRIGGER:-PT15M\r\nEND:VALARM\r\n")
        val updated = editor.updateDescription(original, "todo-1", "- [x] first\n- [x] second", now, shanghai)
        assertEquals("- [x] first\n- [x] second", editor.parse(updated, "todo-1", shanghai)?.description)
        assertTrue(updated.contains("X-EXTRA:value\r\n"))
        assertTrue(updated.contains("DESCRIPTION:提醒\r\nTRIGGER:-PT15M"))
    }

    @Test
    fun timeModel_dtStartOnly_hasNullEffectiveDueAndSuppressesValarmReminder() {
        val ics = vtodo(
            extra = "DTSTART:20260501T090000Z\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:DISPLAY\r\n" +
                "DESCRIPTION:提醒\r\n" +
                "TRIGGER:-PT15M\r\n" +
                "END:VALARM\r\n",
        )
        val idx = editor.index(ics, "todo-1", shanghai)
        assertNull(idx.quarantineReason)
        assertTrue(idx.hasDtStart)
        assertFalse(idx.hasDue)
        assertNull(idx.effectiveDueEpochMs)
        assertFalse(idx.dueIsAllDay)
        assertNull(idx.dueDate)
        assertNull(idx.earliestReminderEpochMs)
        assertNull(idx.reminderMinutes)
        assertEquals(1, idx.alarms.size)
        assertTrue(ics.contains("TRIGGER:-PT15M"))
    }

    @Test
    fun timeModel_dtStartPlusDuration_derivesEffectiveDueAndForbidsDualDueDuration() {
        // 定时 DTSTART + DURATION
        val timed = vtodo(
            extra = "DTSTART:20260501T090000Z\r\n" +
                "DURATION:PT3H\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:DISPLAY\r\n" +
                "DESCRIPTION:到期\r\n" +
                "TRIGGER;RELATED=END:-PT30M\r\n" +
                "END:VALARM\r\n",
        )
        val timedIdx = editor.index(timed, "todo-1", shanghai)
        assertNull(timedIdx.quarantineReason)
        assertFalse(timedIdx.hasDue)
        assertEquals("PT3H", timedIdx.duration)
        assertEquals(Instant.parse("2026-05-01T12:00:00Z").toEpochMilli(), timedIdx.effectiveDueEpochMs)
        assertEquals(Instant.parse("2026-05-01T11:30:00Z").toEpochMilli(), timedIdx.earliestReminderEpochMs)
        assertEquals(30, timedIdx.reminderMinutes)

        // 全天 DTSTART;VALUE=DATE + P2D
        val allDay = vtodo(extra = "DTSTART;VALUE=DATE:20260501\r\nDURATION:P2D\r\n")
        val allDayIdx = editor.index(allDay, "todo-1", shanghai)
        assertTrue(allDayIdx.dueIsAllDay)
        assertEquals("2026-05-03", allDayIdx.dueDate)
        assertEquals(LocalDate.of(2026, 5, 3).atStartOfDay(shanghai).toInstant().toEpochMilli(), allDayIdx.effectiveDueEpochMs)

        // 编辑写 DUE 必删 DURATION
        val withDue = editor.update(
            timed,
            "todo-1",
            VTodoDraft(
                summary = "改为截止",
                dtStart = VTodoTime.InstantTime(Instant.parse("2026-05-01T09:00:00Z")),
                due = VTodoTime.InstantTime(Instant.parse("2026-05-01T14:00:00Z")),
            ),
            now,
            shanghai,
        )
        assertTrue(withDue.contains("DUE:20260501T140000Z"))
        assertFalse(withDue.contains("DURATION:"))

        // 编辑写 DURATION 必删 DUE
        val backToDuration = editor.update(
            withDue,
            "todo-1",
            VTodoDraft(
                summary = "改回时长",
                dtStart = VTodoTime.InstantTime(Instant.parse("2026-05-01T09:00:00Z")),
                duration = "PT2H",
            ),
            now.plusSeconds(60),
            shanghai,
        )
        assertTrue(backToDuration.contains("DURATION:PT2H"))
        assertFalse(backToDuration.contains("DUE:"))

        // 草稿禁止同时传 DUE 与 DURATION
        val rejected = try {
            VTodoDraft(
                summary = "非法",
                due = VTodoTime.InstantTime(Instant.parse("2026-05-01T14:00:00Z")),
                duration = "PT2H",
            )
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(rejected)
    }

    @Test
    fun timeModel_dtStartPlusDue_preservesValueTypesAndRejectsReversedOrder() {
        val tzidIcs = vtodo(
            extra = "DTSTART;TZID=Asia/Shanghai:20260501T090000\r\n" +
                "DUE;TZID=Asia/Shanghai:20260501T170000\r\n",
        )
        val idx = editor.index(tzidIcs, "todo-1", shanghai)
        assertEquals("Asia/Shanghai", idx.timezoneId)
        assertFalse(idx.isFloating)
        assertEquals(
            LocalDateTime.of(2026, 5, 1, 17, 0).atZone(shanghai).toInstant().toEpochMilli(),
            idx.effectiveDueEpochMs,
        )

        val updated = editor.update(
            tzidIcs,
            "todo-1",
            VTodoDraft(
                summary = "测试待办",
                dtStart = VTodoTime.InstantTime(LocalDateTime.of(2026, 5, 2, 9, 0).atZone(shanghai).toInstant()),
                due = VTodoTime.InstantTime(LocalDateTime.of(2026, 5, 2, 18, 0).atZone(shanghai).toInstant()),
            ),
            now,
            shanghai,
        )
        assertTrue(updated.contains("DTSTART;TZID=Asia/Shanghai:20260502T090000"))
        assertTrue(updated.contains("DUE;TZID=Asia/Shanghai:20260502T180000"))

        val reversed = vtodo(
            extra = "DTSTART:20260502T100000Z\r\n" +
                "DUE:20260501T100000Z\r\n",
        )
        assertEquals(VTodoQuarantine.MALFORMED_ICS, editor.index(reversed, "todo-1", shanghai).quarantineReason)
    }

    @Test
    fun timeModel_allDayDue_usesDateAndMidnightInSystemZone() {
        val created = editor.create(
            VTodoDraft(
                summary = "交报表",
                due = VTodoTime.AllDay(LocalDate.of(2026, 5, 10)),
                reminders = listOf(VTodoReminder.AllDayAt(0, LocalTime.of(9, 0))),
            ),
            uid = "allday-1",
            now = now,
            systemZone = shanghai,
        )
        val idx = editor.index(created, "allday-1", shanghai)
        assertNull(idx.quarantineReason)
        assertTrue(idx.dueIsAllDay)
        assertEquals("2026-05-10", idx.dueDate)
        assertEquals(
            LocalDate.of(2026, 5, 10).atStartOfDay(shanghai).toInstant().toEpochMilli(),
            idx.effectiveDueEpochMs,
        )
        assertEquals(
            LocalDateTime.of(2026, 5, 10, 9, 0).atZone(shanghai).toInstant().toEpochMilli(),
            idx.earliestReminderEpochMs,
        )
    }

    @Test
    fun timeModel_exactDue_setsEffectiveDueEpochMs() {
        val dueInstant = Instant.parse("2026-05-01T15:30:00Z")
        val ics = vtodo(extra = "DUE:20260501T153000Z\r\n")
        val idx = editor.index(ics, "todo-1", shanghai)
        assertFalse(idx.dueIsAllDay)
        assertNull(idx.dueDate)
        assertEquals(dueInstant.toEpochMilli(), idx.effectiveDueEpochMs)
    }

    @Test
    fun timeModel_dueOnlyRecurring_readsCompatibleAndCreateWritesBothDtStartAndDue() {
        val legacyDueOnly = vtodo(
            extra = "DUE;VALUE=DATE:20260501\r\n" +
                "RRULE:FREQ=DAILY;COUNT=3\r\n",
        )
        val advanced = VTodoRecurrenceMath.advance(legacyDueOnly, "todo-1", now, shanghai)
        assertTrue(advanced is VTodoRecurrenceNext.Advanced)
        advanced as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260501", advanced.slotKey)
        assertEquals("DATE:20260502", advanced.expectedNextDue)
        assertEquals("FREQ=DAILY;COUNT=2", advanced.expectedNextRrule)

        val created = editor.create(
            VTodoDraft(
                summary = "每日复习",
                due = VTodoTime.AllDay(LocalDate.of(2026, 5, 1)),
                rrule = "FREQ=DAILY;COUNT=3",
            ),
            uid = "rec-new",
            now = now,
            systemZone = shanghai,
        )
        assertTrue(created.contains("DTSTART;VALUE=DATE:20260501"))
        assertTrue(created.contains("DUE;VALUE=DATE:20260501"))
    }

    // ---------------------------------------------------------------- 资源分类与隔离

    @Test
    fun classify_mixedComponents_multipleUids_missingUid_invalidCount_malformed() {
        val mixed = wrap(
            "BEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260501T090000Z\r\nDTEND:20260501T100000Z\r\nSUMMARY:会议\r\nEND:VEVENT\r\n" +
                "BEGIN:VTODO\r\nUID:t1\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:任务\r\nEND:VTODO\r\n",
        )
        assertEquals(VTodoQuarantine.MIXED_COMPONENTS, editor.classify(mixed))
        assertEquals(VTodoQuarantine.MIXED_COMPONENTS, editor.index(mixed, null, shanghai).quarantineReason)

        val multiUid = wrap(
            "BEGIN:VTODO\r\nUID:t1\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:一\r\nEND:VTODO\r\n" +
                "BEGIN:VTODO\r\nUID:t2\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:二\r\nEND:VTODO\r\n",
        )
        assertEquals(VTodoQuarantine.MULTIPLE_UIDS, editor.classify(multiUid))

        val missingUid = wrap(
            "BEGIN:VTODO\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:无ID\r\nEND:VTODO\r\n",
        )
        assertEquals(VTodoQuarantine.MISSING_UID, editor.classify(missingUid))

        val zeroCount = vtodo(extra = "DUE:20260501T090000Z\r\nRRULE:FREQ=DAILY;COUNT=0\r\n")
        assertEquals(VTodoQuarantine.INVALID_RRULE_COUNT, editor.index(zeroCount, "todo-1", shanghai).quarantineReason)

        val negativeCount = vtodo(extra = "DUE:20260501T090000Z\r\nRRULE:FREQ=DAILY;COUNT=-2\r\n")
        assertEquals(VTodoQuarantine.INVALID_RRULE_COUNT, editor.index(negativeCount, "todo-1", shanghai).quarantineReason)

        assertEquals(VTodoQuarantine.MALFORMED_ICS, editor.classify("not an ics file"))
        assertEquals(VTodoQuarantine.MALFORMED_ICS, editor.classify("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR\r\n"))
        assertEquals(VTodoQuarantine.MALFORMED_ICS, editor.classify("BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:a\r\n"))
    }

    @Test
    fun recurrenceOverrides_markedReadOnlyAndBlockDestructiveEdits() {
        val withOverride = wrap(
            "BEGIN:VTODO\r\nUID:todo-ov\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260501T090000Z\r\nDUE:20260501T100000Z\r\nRRULE:FREQ=DAILY\r\nSUMMARY:主\r\nEND:VTODO\r\n" +
                "BEGIN:VTODO\r\nUID:todo-ov\r\nRECURRENCE-ID:20260502T090000Z\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260502T110000Z\r\nDUE:20260502T120000Z\r\nSUMMARY:改期例外\r\nEND:VTODO\r\n",
        )
        val idx = editor.index(withOverride, "todo-ov", shanghai)
        assertNull(idx.quarantineReason)
        assertTrue(idx.hasRecurrenceOverrides)
        assertTrue(idx.isReadOnly)

        val updateBlocked = try {
            editor.update(withOverride, "todo-ov", VTodoDraft(summary = "覆盖"), now, shanghai)
            false
        } catch (_: IllegalStateException) {
            true
        }
        assertTrue(updateBlocked)

        val advanceResult = VTodoRecurrenceMath.advance(withOverride, "todo-ov", now, shanghai)
        assertTrue(advanceResult is VTodoRecurrenceNext.Rejected)
        assertEquals(VTodoQuarantine.HAS_RECURRENCE_OVERRIDES, (advanceResult as VTodoRecurrenceNext.Rejected).reason)
    }

    // ---------------------------------------------------------------- 无损往返编辑

    @Test
    fun losslessRoundTrip_preservesUnknownPropsNonDisplayAlarmsAndChildRelation() {
        val raw = wrap(
            "BEGIN:VTODO\r\n" +
                "UID:lossless-1\r\n" +
                "DTSTAMP:20260501T000000Z\r\n" +
                "SEQUENCE:2\r\n" +
                "SUMMARY:原始任务\r\n" +
                "STATUS:NEEDS-ACTION\r\n" +
                "PRIORITY:5\r\n" +
                "DUE:20260502T100000Z\r\n" +
                "RELATED-TO;RELTYPE=PARENT:parent-0\r\n" +
                "RELATED-TO;RELTYPE=CHILD:child-9\r\n" +
                "X-CUSTOM-RAW;PARAM=1:保留原文,不破坏\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:AUDIO\r\n" +
                "TRIGGER:-PT5M\r\n" +
                "END:VALARM\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:X-CUSTOM-ALERT\r\n" +
                "TRIGGER:-PT10M\r\n" +
                "X-NOTE:keep\r\n" +
                "END:VALARM\r\n" +
                "BEGIN:VALARM\r\n" +
                "ACTION:DISPLAY\r\n" +
                "DESCRIPTION:旧提醒\r\n" +
                "TRIGGER;RELATED=END:-PT15M\r\n" +
                "END:VALARM\r\n" +
                "END:VTODO\r\n",
        )
        val updated = editor.update(
            raw,
            "lossless-1",
            VTodoDraft(
                summary = "更新后任务",
                description = "补充说明",
                status = "IN-PROCESS",
                percentComplete = 40,
                priority = 2,
                parentUid = "parent-1",
                due = VTodoTime.InstantTime(Instant.parse("2026-05-03T10:00:00Z")),
                reminders = listOf(VTodoReminder.BeforeDue(30)),
            ),
            now,
            shanghai,
        )
        assertTrue(updated.contains("X-CUSTOM-RAW;PARAM=1:保留原文,不破坏"))
        assertTrue(updated.contains("RELATED-TO;RELTYPE=PARENT:parent-1"))
        assertTrue(updated.contains("RELATED-TO;RELTYPE=CHILD:child-9"))
        assertTrue(updated.contains("ACTION:AUDIO"))
        assertTrue(updated.contains("ACTION:X-CUSTOM-ALERT"))
        assertTrue(updated.contains("X-NOTE:keep"))
        assertTrue(updated.contains("TRIGGER;RELATED=END:-PT30M"))
        assertFalse(updated.contains("TRIGGER;RELATED=END:-PT15M"))
        assertTrue(updated.contains("SEQUENCE:3"))
        assertEquals(IcsDocument.representationFingerprint(updated), editor.representationFingerprint(updated))

        // completeNonRecurring + reopen
        val completed = editor.completeNonRecurring(updated, "lossless-1", now.plusSeconds(60), shanghai)
        val compIdx = editor.index(completed, "lossless-1", shanghai)
        assertEquals("COMPLETED", compIdx.status)
        assertEquals(100, compIdx.percentComplete)
        assertNotNull(compIdx.completedAtEpochMs)
        assertTrue(completed.contains("X-CUSTOM-RAW;PARAM=1:保留原文,不破坏"))
        assertTrue(completed.contains("ACTION:AUDIO"))

        val reopened = editor.reopen(completed, "lossless-1", now.plusSeconds(120), shanghai)
        val reopenIdx = editor.index(reopened, "lossless-1", shanghai)
        assertEquals("NEEDS-ACTION", reopenIdx.status)
        assertNull(reopenIdx.percentComplete)
        assertNull(reopenIdx.completedAtEpochMs)
        assertTrue(reopened.contains("ACTION:X-CUSTOM-ALERT"))
    }

    // ---------------------------------------------------------------- removeComponents 保护

    @Test
    fun removeComponents_preservesRemainingVTodoAndVJournal() {
        val mixedTodo = wrap(
            "BEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260501T090000Z\r\nDTEND:20260501T100000Z\r\nSUMMARY:会议\r\nEND:VEVENT\r\n" +
                "BEGIN:VTODO\r\nUID:t1\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:保留我\r\nEND:VTODO\r\n",
        )
        val afterTodo = icsEditor.removeComponents(mixedTodo, setOf(0), now, shanghai)
        assertNotNull(afterTodo)
        assertFalse(afterTodo!!.contains("BEGIN:VEVENT"))
        assertTrue(afterTodo.contains("BEGIN:VTODO"))
        assertTrue(afterTodo.contains("SUMMARY:保留我"))

        val mixedJournal = wrap(
            "BEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260501T090000Z\r\nDTEND:20260501T100000Z\r\nSUMMARY:会议\r\nEND:VEVENT\r\n" +
                "BEGIN:VJOURNAL\r\nUID:j1\r\nDTSTAMP:20260501T000000Z\r\nSUMMARY:日记\r\nEND:VJOURNAL\r\n",
        )
        val afterJournal = icsEditor.removeComponents(mixedJournal, setOf(0), now, shanghai)
        assertNotNull(afterJournal)
        assertFalse(afterJournal!!.contains("BEGIN:VEVENT"))
        assertTrue(afterJournal.contains("BEGIN:VJOURNAL"))

        val eventOnly = wrap(
            "BEGIN:VEVENT\r\nUID:e1\r\nDTSTAMP:20260501T000000Z\r\nDTSTART:20260501T090000Z\r\nDTEND:20260501T100000Z\r\nSUMMARY:唯一\r\nEND:VEVENT\r\n",
        )
        assertNull(icsEditor.removeComponents(eventOnly, setOf(0), now, shanghai))
    }

    // ---------------------------------------------------------------- VTodoSemantic

    @Test
    fun semanticEqual_ignoreVolatileForArchiveAndArchiveUidDeterministic() {
        val (archUid1, archHref1) = VTodoSemantic.archiveUidAndHref("/dav/cal/", "master-1", "DATE:20260501")
        val (archUid2, archHref2) = VTodoSemantic.archiveUidAndHref("/dav/cal", "master-1", "DATE:20260501")
        val (archUidOther, _) = VTodoSemantic.archiveUidAndHref("/dav/cal/", "master-1", "DATE:20260502")
        assertEquals(archUid1, archUid2)
        assertEquals(archHref1, archHref2)
        assertEquals("/dav/cal/$archUid1.ics", archHref1)
        assertNotEquals(archUid1, archUidOther)

        val archA = vtodo(
            uid = archUid1,
            extra = "DUE;VALUE=DATE:20260501\r\nSTATUS:COMPLETED\r\nPERCENT-COMPLETE:100\r\nCOMPLETED:20260501T100000Z\r\nSEQUENCE:0\r\n",
        )
        val archB = vtodo(
            uid = archUid1,
            extra = "DUE;VALUE=DATE:20260501\r\nSTATUS:COMPLETED\r\nPERCENT-COMPLETE:100\r\nCOMPLETED:20260501T123456Z\r\nSEQUENCE:2\r\nLAST-MODIFIED:20260501T123456Z\r\n",
        )
        assertTrue(VTodoSemantic.equal(archA, archB, archUid1, shanghai, ignoreVolatile = true))
        assertFalse(VTodoSemantic.equal(archA, archB, archUid1, shanghai, ignoreVolatile = false))

        val archEdited = vtodo(
            uid = archUid1,
            extra = "DUE;VALUE=DATE:20260501\r\nSTATUS:COMPLETED\r\nPERCENT-COMPLETE:100\r\nCOMPLETED:20260501T123456Z\r\nDESCRIPTION:他端修改\r\n",
        )
        assertFalse(VTodoSemantic.equal(archA, archEdited, archUid1, shanghai, ignoreVolatile = true))
    }

    // ---------------------------------------------------------------- VTodoRecurrenceMath

    @Test
    fun recurrence_keepsChecklistInArchiveAndResetsNextOccurrence() {
        val input = vtodo(extra = "DESCRIPTION:- [x] first\\n- [ ] second\r\n" +
            "DUE;VALUE=DATE:20260501\r\nRRULE:FREQ=DAILY;COUNT=2\r\n")
        val result = VTodoRecurrenceMath.advance(input, "todo-1", now, shanghai, TodoChecklist::reset) as VTodoRecurrenceNext.Advanced
        assertTrue(result.archiveIcs.contains("DESCRIPTION:- [x] first\\n- [ ] second"))
        assertTrue(result.masterIcs.contains("DESCRIPTION:- [ ] first\\n- [ ] second"))
    }

    @Test
    fun recurrence_countZeroOneAndGreaterThanOne() {
        // COUNT = 0 → Rejected
        val c0 = vtodo(extra = "DTSTART;VALUE=DATE:20260501\r\nDUE;VALUE=DATE:20260501\r\nRRULE:FREQ=DAILY;COUNT=0\r\n")
        val r0 = VTodoRecurrenceMath.advance(c0, "todo-1", now, shanghai)
        assertTrue(r0 is VTodoRecurrenceNext.Rejected)
        assertEquals(VTodoQuarantine.INVALID_RRULE_COUNT, (r0 as VTodoRecurrenceNext.Rejected).reason)

        // COUNT = 1 → Finalized（不生成归档副本，保留原 RRULE）
        val c1 = vtodo(extra = "DTSTART;VALUE=DATE:20260501\r\nDUE;VALUE=DATE:20260501\r\nRRULE:FREQ=DAILY;COUNT=1\r\n")
        val r1 = VTodoRecurrenceMath.advance(c1, "todo-1", now, shanghai)
        assertTrue(r1 is VTodoRecurrenceNext.Finalized)
        r1 as VTodoRecurrenceNext.Finalized
        assertEquals("FREQ=DAILY;COUNT=1", r1.rrule)
        val r1Idx = editor.index(r1.masterIcs, "todo-1", shanghai)
        assertEquals("COMPLETED", r1Idx.status)
        assertEquals(100, r1Idx.percentComplete)
        assertEquals("FREQ=DAILY;COUNT=1", r1Idx.rrule)
        // 取消完成回到活跃态且保留 RRULE
        val reopened = editor.reopen(r1.masterIcs, "todo-1", now.plusSeconds(30), shanghai)
        val reopenIdx = editor.index(reopened, "todo-1", shanghai)
        assertEquals("NEEDS-ACTION", reopenIdx.status)
        assertNull(reopenIdx.completedAtEpochMs)
        assertEquals("FREQ=DAILY;COUNT=1", reopenIdx.rrule)

        // COUNT = 3 → Advanced（归档副本无 RRULE + 主任务写入 COUNT=2）
        val c3 = vtodo(
            extra = "DTSTART;VALUE=DATE:20260501\r\n" +
                "DUE;VALUE=DATE:20260502\r\n" +
                "RRULE:FREQ=DAILY;COUNT=3\r\n" +
                "X-KEEP:yes\r\n",
        )
        val r3 = VTodoRecurrenceMath.advance(c3, "todo-1", now, shanghai)
        assertTrue(r3 is VTodoRecurrenceNext.Advanced)
        r3 as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260502", r3.slotKey)
        assertEquals("DATE:20260503", r3.expectedNextDue)
        assertEquals("FREQ=DAILY;COUNT=2", r3.expectedNextRrule)
        assertEquals(LocalDate.of(2026, 5, 3), r3.nextDueDate)
        assertTrue(r3.masterIcs.contains("DTSTART;VALUE=DATE:20260502"))
        assertTrue(r3.masterIcs.contains("DUE;VALUE=DATE:20260503"))
        assertTrue(r3.masterIcs.contains("RRULE:FREQ=DAILY;COUNT=2"))
        assertFalse(r3.masterIcs.contains("COUNT=3"))
        assertTrue(r3.masterIcs.contains("X-KEEP:yes"))

        val archIdx = editor.index(r3.archiveIcs, r3.archiveUid, shanghai)
        assertEquals(r3.archiveUid, archIdx.uid)
        assertEquals("COMPLETED", archIdx.status)
        assertEquals(100, archIdx.percentComplete)
        assertNull(archIdx.rrule)
        assertTrue(r3.archiveIcs.contains("X-KEEP:yes"))
    }

    @Test
    fun recurrence_untilBoundary() {
        val last = vtodo(
            extra = "DTSTART;VALUE=DATE:20260503\r\n" +
                "DUE;VALUE=DATE:20260503\r\n" +
                "RRULE:FREQ=DAILY;UNTIL=20260503\r\n",
        )
        val res = VTodoRecurrenceMath.advance(last, "todo-1", now, shanghai)
        assertTrue(res is VTodoRecurrenceNext.Finalized)
        val idx = editor.index((res as VTodoRecurrenceNext.Finalized).masterIcs, "todo-1", shanghai)
        assertEquals("COMPLETED", idx.status)
        assertEquals("FREQ=DAILY;UNTIL=20260503", idx.rrule)

        val beforeLast = vtodo(
            extra = "DTSTART;VALUE=DATE:20260502\r\n" +
                "DUE;VALUE=DATE:20260502\r\n" +
                "RRULE:FREQ=DAILY;UNTIL=20260503\r\n",
        )
        val adv = VTodoRecurrenceMath.advance(beforeLast, "todo-1", now, shanghai)
        assertTrue(adv is VTodoRecurrenceNext.Advanced)
        assertEquals("DATE:20260503", (adv as VTodoRecurrenceNext.Advanced).expectedNextDue)
    }

    @Test
    fun recurrence_weeklyByDay_monthEnd31_leapYearFeb29_andDurationPreserved() {
        // WEEKLY + BYDAY + INTERVAL=2
        val weekly = vtodo(
            extra = "DTSTART;VALUE=DATE:20260504\r\n" + // Monday
                "DUE;VALUE=DATE:20260504\r\n" +
                "RRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR\r\n",
        )
        val w1 = VTodoRecurrenceMath.advance(weekly, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260508", w1.expectedNextDue) // Same week Friday
        val w2 = VTodoRecurrenceMath.advance(w1.masterIcs, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260518", w2.expectedNextDue) // +2 weeks Monday

        // MONTHLY 月末 31 号夹逼（非闰年 2026-01-31 → 2026-02-28 → BYMONTHDAY=31 回到 2026-03-31）
        val monthEnd = vtodo(
            extra = "DTSTART;VALUE=DATE:20260131\r\n" +
                "DUE;VALUE=DATE:20260131\r\n" +
                "RRULE:FREQ=MONTHLY;BYMONTHDAY=31\r\n",
        )
        val m1 = VTodoRecurrenceMath.advance(monthEnd, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260228", m1.expectedNextDue)
        val m2 = VTodoRecurrenceMath.advance(m1.masterIcs, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20260331", m2.expectedNextDue)

        // MONTHLY 闰年 2024-01-31 → 2024-02-29
        val monthLeap = vtodo(
            extra = "DTSTART;VALUE=DATE:20240131\r\n" +
                "DUE;VALUE=DATE:20240131\r\n" +
                "RRULE:FREQ=MONTHLY\r\n",
        )
        val ml = VTodoRecurrenceMath.advance(monthLeap, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20240229", ml.expectedNextDue)

        // YEARLY 闰年 2024-02-29 → 2025-02-28，INTERVAL=4 → 2028-02-29
        val leap1 = vtodo(
            extra = "DTSTART;VALUE=DATE:20240229\r\n" +
                "DUE;VALUE=DATE:20240229\r\n" +
                "RRULE:FREQ=YEARLY\r\n",
        )
        val y1 = VTodoRecurrenceMath.advance(leap1, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20250228", y1.expectedNextDue)

        val leap4 = vtodo(
            extra = "DTSTART;VALUE=DATE:20240229\r\n" +
                "DUE;VALUE=DATE:20240229\r\n" +
                "RRULE:FREQ=YEARLY;INTERVAL=4\r\n",
        )
        val y4 = VTodoRecurrenceMath.advance(leap4, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertEquals("DATE:20280229", y4.expectedNextDue)

        // DTSTART + DURATION 推进保留 DURATION
        val dur = vtodo(
            extra = "DTSTART:20260501T090000Z\r\n" +
                "DURATION:PT2H\r\n" +
                "RRULE:FREQ=DAILY;COUNT=2\r\n",
        )
        val d1 = VTodoRecurrenceMath.advance(dur, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertTrue(d1.masterIcs.contains("DTSTART:20260502T090000Z"))
        assertTrue(d1.masterIcs.contains("DURATION:PT2H"))
        assertFalse(d1.masterIcs.contains("DUE:"))
        assertEquals("UTC:20260502T110000Z", d1.expectedNextDue)
    }

    @Test
    fun recurrence_dstBoundaries_preserveLocalWallClock() {
        // Spring forward: America/New_York 2026-03-08 02:00 → 03:00 (23h day)
        val spring = vtodo(
            extra = "DTSTART;TZID=America/New_York:20260307T090000\r\n" +
                "DUE;TZID=America/New_York:20260307T110000\r\n" +
                "RRULE:FREQ=DAILY\r\n",
        )
        val sAdv = VTodoRecurrenceMath.advance(spring, "todo-1", now, newYork) as VTodoRecurrenceNext.Advanced
        assertTrue(sAdv.masterIcs.contains("DTSTART;TZID=America/New_York:20260308T090000"))
        assertTrue(sAdv.masterIcs.contains("DUE;TZID=America/New_York:20260308T110000"))
        val expectedSpringDue = LocalDateTime.of(2026, 3, 8, 11, 0).atZone(newYork).toInstant()
        assertEquals(expectedSpringDue.toEpochMilli(), sAdv.nextEffectiveDueEpochMs)
        assertEquals(23L, (sAdv.nextEffectiveDueEpochMs!! - LocalDateTime.of(2026, 3, 7, 11, 0).atZone(newYork).toInstant().toEpochMilli()) / 3_600_000L)

        // Fall back: America/New_York 2026-11-01 02:00 → 01:00 (25h day)
        val fall = vtodo(
            extra = "DTSTART;TZID=America/New_York:20261031T090000\r\n" +
                "DUE;TZID=America/New_York:20261031T110000\r\n" +
                "RRULE:FREQ=DAILY\r\n",
        )
        val fAdv = VTodoRecurrenceMath.advance(fall, "todo-1", now, newYork) as VTodoRecurrenceNext.Advanced
        assertTrue(fAdv.masterIcs.contains("DTSTART;TZID=America/New_York:20261101T090000"))
        assertTrue(fAdv.masterIcs.contains("DUE;TZID=America/New_York:20261101T110000"))
        assertEquals(25L, (fAdv.nextEffectiveDueEpochMs!! - LocalDateTime.of(2026, 10, 31, 11, 0).atZone(newYork).toInstant().toEpochMilli()) / 3_600_000L)
    }

    @Test
    fun matchesExpectedNext_rejectsManualRescheduleEvenIfLaterThanSlot() {
        val original = vtodo(
            extra = "DTSTART;VALUE=DATE:20260501\r\n" +
                "DUE;VALUE=DATE:20260501\r\n" +
                "RRULE:FREQ=DAILY;COUNT=3\r\n",
        )
        val adv = VTodoRecurrenceMath.advance(original, "todo-1", now, shanghai) as VTodoRecurrenceNext.Advanced
        assertTrue(
            VTodoRecurrenceMath.matchesExpectedNext(
                adv.masterIcs, "todo-1", adv.expectedNextDue, adv.expectedNextRrule, shanghai,
            ),
        )

        // 他端手工改期到更晚日期但未递减 COUNT → 必须返回 false
        val manualLaterSameCount = vtodo(
            extra = "DTSTART;VALUE=DATE:20260505\r\n" +
                "DUE;VALUE=DATE:20260505\r\n" +
                "RRULE:FREQ=DAILY;COUNT=3\r\n",
        )
        assertFalse(
            VTodoRecurrenceMath.matchesExpectedNext(
                manualLaterSameCount, "todo-1", adv.expectedNextDue, adv.expectedNextRrule, shanghai,
            ),
        )

        // 他端手工改期到不同日期且 COUNT 恰好相同 → 也必须返回 false
        val manualDifferentDate = vtodo(
            extra = "DTSTART;VALUE=DATE:20260504\r\n" +
                "DUE;VALUE=DATE:20260504\r\n" +
                "RRULE:FREQ=DAILY;COUNT=2\r\n",
        )
        assertFalse(
            VTodoRecurrenceMath.matchesExpectedNext(
                manualDifferentDate, "todo-1", adv.expectedNextDue, adv.expectedNextRrule, shanghai,
            ),
        )

        // 日期匹配但 COUNT 未递减 → 同样返回 false
        val sameDateOldCount = vtodo(
            extra = "DTSTART;VALUE=DATE:20260502\r\n" +
                "DUE;VALUE=DATE:20260502\r\n" +
                "RRULE:FREQ=DAILY;COUNT=3\r\n",
        )
        assertFalse(
            VTodoRecurrenceMath.matchesExpectedNext(
                sameDateOldCount, "todo-1", adv.expectedNextDue, adv.expectedNextRrule, shanghai,
            ),
        )
    }

    @Test
    fun slotKeyOf_handlesAllTimeFormsAndUndated() {
        val dateParsed = editor.parse(vtodo(extra = "DUE;VALUE=DATE:20260501\r\n"), "todo-1", shanghai)!!
        assertEquals("DATE:20260501", VTodoRecurrenceMath.slotKeyOf(dateParsed, shanghai))

        val utcParsed = editor.parse(vtodo(extra = "DUE:20260501T090000Z\r\n"), "todo-1", shanghai)!!
        assertEquals("UTC:20260501T090000Z", VTodoRecurrenceMath.slotKeyOf(utcParsed, shanghai))

        val tzidParsed = editor.parse(vtodo(extra = "DUE;TZID=Asia/Shanghai:20260501T170000\r\n"), "todo-1", shanghai)!!
        assertEquals("UTC:20260501T090000Z", VTodoRecurrenceMath.slotKeyOf(tzidParsed, shanghai))

        val floatParsed = editor.parse(vtodo(extra = "DUE:20260501T170000\r\n"), "todo-1", shanghai)!!
        assertEquals("FLOAT:20260501T170000", VTodoRecurrenceMath.slotKeyOf(floatParsed, shanghai))

        val undatedParsed = editor.parse(vtodo(), "todo-1", shanghai)!!
        assertNull(VTodoRecurrenceMath.slotKeyOf(undatedParsed, shanghai))
    }

    @Test
    fun recurrence_tzidOffsetUtcCheck() {
        val ics = vtodo(
            extra = "DTSTART;TZID=Asia/Shanghai:20260501T090000\r\n" +
                "DUE;TZID=Asia/Shanghai:20260501T100000\r\n" +
                "RRULE:FREQ=DAILY;COUNT=2\r\n",
        )
        val adv = VTodoRecurrenceMath.advance(ics, "todo-1", now, ZoneOffset.UTC) as VTodoRecurrenceNext.Advanced
        assertEquals("UTC:20260502T020000Z", adv.expectedNextDue)
        assertTrue(
            VTodoRecurrenceMath.matchesExpectedNext(
                adv.masterIcs, "todo-1", adv.expectedNextDue, adv.expectedNextRrule, ZoneOffset.UTC,
            ),
        )
    }
}
