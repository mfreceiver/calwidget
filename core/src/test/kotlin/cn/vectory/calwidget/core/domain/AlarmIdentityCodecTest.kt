package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.SeriesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * S2-GLM-1：`AlarmIdentity` 统一身份编解码（`a1.` / `f1.` 向后兼容 + `ta1.` / `tf1.` 待办）与 `ReminderPlanner.planTodos` 门禁
 * （docs/DESIGN.md §13.2 / §13.3）。
 */
class AlarmIdentityCodecTest {
    private val now: Instant = Instant.parse("2026-12-20T09:00:00Z")
    private val eventAlarm = AlarmId(
        OccurrenceId.Single(SeriesKey("cal-1", "uid-1")),
        2,
        AlarmSpec.Relative(Duration.ofMinutes(-15)),
    )
    private val eventIdentity = AlarmIdentity.EventAlarm(eventAlarm)
    private val todoIdentity = AlarmIdentity.TodoAlarm("todo-1", "2026-12-20", "valarm-0")

    private fun b64(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun candidate(
        todoId: String = "todo-1",
        calendarId: String = "cal-1",
        slotKey: String = "2026-12-20",
        alarmKey: String = "valarm-0",
        triggerAt: Instant = now.plus(Duration.ofHours(1)),
        effectiveDueEpochMs: Long? = triggerAt.toEpochMilli() + 900_000,
        status: String = "NEEDS-ACTION",
        isQuarantined: Boolean = false,
        isDeleted: Boolean = false,
    ) = TodoReminderCandidate(todoId, calendarId, slotKey, alarmKey, triggerAt, effectiveDueEpochMs, status, isQuarantined, isDeleted)

    // ------------------------------------------------------------------ a1. / f1. 向后兼容

    @Test
    fun `事件身份 a1 与 f1 保持原格式且可经统一入口往返`() {
        // 黄金令牌：与 0.7.2 既有磁盘格式逐字节一致（o1 嵌套 a1，f1 再嵌套 a1）
        val goldenA1 = "a1.${b64("o1.${b64("cal-1")}.${b64("uid-1")}.s")}.2.r.-900"
        val goldenF1 = "f1.${b64(goldenA1)}.${now.epochSecond}"
        assertEquals(goldenA1, AlarmIdCodec.encode(eventAlarm))
        assertEquals(goldenF1, FiredKeyCodec.encode(eventAlarm, now))

        assertTrue(AlarmIdCodec.encodeIdentity(eventIdentity).startsWith("a1."))
        assertEquals(goldenA1, AlarmIdCodec.encodeIdentity(eventIdentity))
        assertEquals(eventAlarm, AlarmIdCodec.decode(goldenA1))
        assertEquals(eventIdentity, AlarmIdCodec.decodeIdentity(goldenA1))

        assertTrue(FiredKeyCodec.encodeIdentity(eventIdentity, now).startsWith("f1."))
        assertEquals(goldenF1, FiredKeyCodec.encodeIdentity(eventIdentity, now))
        assertEquals(eventAlarm to now, FiredKeyCodec.decode(goldenF1))
        assertEquals(eventIdentity to now, FiredKeyCodec.decodeIdentity(goldenF1))

        // 同一事件两个绝对时刻提醒各自保留身份
        val absolute = AlarmId(eventAlarm.occurrenceId, 0, AlarmSpec.Absolute(now.plusSeconds(60)))
        val absoluteIdentity = AlarmIdentity.EventAlarm(absolute)
        assertEquals(absoluteIdentity, AlarmIdCodec.decodeIdentity(AlarmIdCodec.encodeIdentity(absoluteIdentity)))
        assertEquals(absoluteIdentity to now, FiredKeyCodec.decodeIdentity(FiredKeyCodec.encodeIdentity(absoluteIdentity, now)))
        assertNotEqualsTokens(
            FiredKeyCodec.encodeIdentity(eventIdentity, now),
            FiredKeyCodec.encodeIdentity(AlarmIdentity.EventAlarm(absolute.copy(index = 1)), now),
        )
        assertThrows(IllegalArgumentException::class.java) { FiredKeyCodec.encodeIdentity(eventIdentity, now.plusNanos(1)) }
    }

    @Test
    fun `旧解码器不认新前缀 统一解码器跨前缀一律拒绝`() {
        val a1 = AlarmIdCodec.encodeIdentity(eventIdentity)
        val f1 = FiredKeyCodec.encodeIdentity(eventIdentity, now)
        val ta1 = AlarmIdCodec.encodeIdentity(todoIdentity)
        val tf1 = FiredKeyCodec.encodeIdentity(todoIdentity, now)

        // 旧入口保持原语义：只认 a1. / f1.
        assertNull(AlarmIdCodec.decode(ta1))
        assertNull(AlarmIdCodec.decode(tf1))
        assertNull(FiredKeyCodec.decode(tf1))
        assertNull(FiredKeyCodec.decode(ta1))

        // 统一入口：身份编解码器不收投递键，投递键编解码器不收身份键，未知前缀返回 null
        assertNull(AlarmIdCodec.decodeIdentity(f1))
        assertNull(AlarmIdCodec.decodeIdentity(tf1))
        assertNull(FiredKeyCodec.decodeIdentity(a1))
        assertNull(FiredKeyCodec.decodeIdentity(ta1))
        for (bogus in listOf("", " ", "a", "f", "x1.a.b.c", "A1.a.b.c", " a1.x", "a1", "f1", "a10.a.b.c", "f10.a.1", "ta1", "tf1")) {
            assertNull("AlarmIdCodec 应拒绝: '$bogus'", AlarmIdCodec.decodeIdentity(bogus))
            assertNull("FiredKeyCodec 应拒绝: '$bogus'", FiredKeyCodec.decodeIdentity(bogus))
        }
        // 既有 a1. / f1. 的拒绝规则不变
        assertNull(AlarmIdCodec.decodeIdentity(a1.replace(".2.r.", ".-1.r.")))
        assertNull(AlarmIdCodec.decodeIdentity(a1.plus(".extra")))
        assertNull(FiredKeyCodec.decodeIdentity(f1.replace(".${now.epochSecond}", ".${now.epochSecond}x")))
    }

    // ------------------------------------------------------------------ ta1. / tf1. 往返

    @Test
    fun `待办身份 ta1 与 tf1 规范往返`() {
        val ta1 = AlarmIdCodec.encodeIdentity(todoIdentity)
        assertEquals("ta1.${b64("todo-1")}.${b64("2026-12-20")}.${b64("valarm-0")}", ta1)
        assertEquals(4, ta1.split('.').size)
        assertEquals(todoIdentity, AlarmIdCodec.decodeIdentity(ta1))

        val tf1 = FiredKeyCodec.encodeIdentity(todoIdentity, now)
        assertEquals("tf1.${b64(ta1)}.${now.epochSecond}", tf1)
        assertEquals(3, tf1.split('.').size)
        assertEquals(todoIdentity to now, FiredKeyCodec.decodeIdentity(tf1))
        val (decoded, expected) = FiredKeyCodec.decodeIdentity(tf1)!!
        assertEquals(tf1, FiredKeyCodec.encodeIdentity(decoded, expected))
        assertThrows(IllegalArgumentException::class.java) { FiredKeyCodec.encodeIdentity(todoIdentity, now.plusNanos(1)) }

        // 同一待办不同槽位 / 不同提醒键 / 不同原到期时刻各自保留身份
        val variants = listOf(
            todoIdentity.copy(slotKey = "2026-12-21"),
            todoIdentity.copy(alarmKey = "valarm-1"),
            todoIdentity.copy(todoId = "todo-2"),
        )
        val keys = (variants + todoIdentity).map { FiredKeyCodec.encodeIdentity(it, now) } +
            (variants + todoIdentity).map { FiredKeyCodec.encodeIdentity(it, now.plusSeconds(60)) }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(todoIdentity.copy(slotKey = "2026-12-21"), FiredKeyCodec.decodeIdentity(FiredKeyCodec.encodeIdentity(variants[0], now))!!.first)
    }

    @Test
    fun `待办身份支持非 ASCII 与含点 斜杠 空白的标识`() {
        val identities = listOf(
            AlarmIdentity.TodoAlarm("a.b/c d", "2026-12-20T09:00:00+08:00", "TRIGGER:-PT15M"),
            AlarmIdentity.TodoAlarm("待办/日历.ics", "明天 上午", "提醒.①"),
            AlarmIdentity.TodoAlarm("x".repeat(300), "日本語", "emoji 🔔"),
            AlarmIdentity.TodoAlarm("todo", "slot.with.dots", "key.with.dots"),
            AlarmIdentity.TodoAlarm("todo", "..", "..."),
            AlarmIdentity.TodoAlarm("todo", " t ", " k "),
            AlarmIdentity.TodoAlarm("é", "ü", "ß"),
            AlarmIdentity.TodoAlarm("a", "\uD83D\uDD14", "z"),
        )
        val instants = listOf(now, Instant.EPOCH, Instant.ofEpochSecond(-1), Instant.ofEpochSecond(Instant.MAX.epochSecond), Instant.ofEpochSecond(Instant.MIN.epochSecond))
        for (identity in identities) {
            val ta1 = AlarmIdCodec.encodeIdentity(identity)
            assertTrue(ta1.startsWith("ta1."))
            assertEquals("点号被 base64 吞掉，不会成为分隔符: $ta1", 4, ta1.split('.').size)
            assertEquals(identity, AlarmIdCodec.decodeIdentity(ta1))
            for (at in instants) {
                val tf1 = FiredKeyCodec.encodeIdentity(identity, at)
                assertEquals(3, tf1.split('.').size)
                assertEquals(identity to at, FiredKeyCodec.decodeIdentity(tf1))
            }
        }
        // 未配对代理项不是合法 Unicode 标量，编码时 fail-loud
        assertThrows(IllegalArgumentException::class.java) { AlarmIdCodec.encodeIdentity(AlarmIdentity.TodoAlarm("\uD800", "s", "k")) }
        assertThrows(IllegalArgumentException::class.java) { AlarmIdCodec.encodeIdentity(AlarmIdentity.TodoAlarm("t", "\uDC00", "k")) }
        assertThrows(IllegalArgumentException::class.java) { FiredKeyCodec.encodeIdentity(AlarmIdentity.TodoAlarm("t", "s", "\uD800"), now) }
    }

    @Test
    fun `待办身份构造拒绝空白字段`() {
        assertThrows(IllegalArgumentException::class.java) { AlarmIdentity.TodoAlarm("", "s", "k") }
        assertThrows(IllegalArgumentException::class.java) { AlarmIdentity.TodoAlarm(" ", "s", "k") }
        assertThrows(IllegalArgumentException::class.java) { AlarmIdentity.TodoAlarm("t", "\t\n", "k") }
        assertThrows(IllegalArgumentException::class.java) { AlarmIdentity.TodoAlarm("t", "s", "") }
        assertEquals(" t ", AlarmIdentity.TodoAlarm(" t ", "s", "k").todoId)
    }

    // ------------------------------------------------------------------ 非法 / 非规范 / 截断令牌

    @Test
    fun `待办身份 ta1 拒绝非法 非规范 截断的令牌`() {
        val ta1 = AlarmIdCodec.encodeIdentity(todoIdentity)
        val (todo, slot, alarm) = ta1.split('.').drop(1)
        val malformed = listOf(
            // 截断 / 段数不符
            "", "ta1", "ta1.", "ta1..", "ta1...", "ta1.a.b", "ta1.$todo.$slot", "ta1.$todo.$slot.$alarm.extra", "ta1.$todo.$slot.$alarm.",
            "ta1.$todo.$slot.$alarm..", "ta1.${todo}extra.$slot.$alarm" /* 段尾粘住额外字符：无论 base64 是否合法，往返校验一律拒绝 */,
            // 空白字段
            "ta1..$slot.$alarm", "ta1.$todo..$alarm", "ta1.$todo.$slot.", "ta1.${b64("   ")}.$slot.$alarm", "ta1.$todo.${b64("\t\n")}.$alarm",
            // 填充 / 非规范尾随位 / 非 URL-safe 字母表
            "ta1.$todo=.$slot.$alarm", "ta1.$todo.$slot.$alarm==", "ta1.$todo=.$slot=.$alarm=",
            // "a" 的规范编码是 YQ；YR 解码出同样的字节但尾随位非零
            "ta1.YR.$slot.$alarm",
            "ta1.${b64("???").replace('_', '/')}.$slot.$alarm", "ta1.${b64(">>>").replace('-', '+')}.$slot.$alarm",
            // 非法 UTF-8 字节（0xFF、被截断的双字节序列、UTF-8 编码的代理项）
            "ta1.${b64(byteArrayOf(0xFF.toByte()))}.$slot.$alarm",
            "ta1.${b64(byteArrayOf(0xC3.toByte()))}.$slot.$alarm",
            "ta1.$todo.${b64(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))}.$alarm",
            "ta1.$todo.$slot.${b64(byteArrayOf(0xC0.toByte(), 0x80.toByte()))}",
            // 前缀 / 大小写 / 首尾空白 / 换行
            "TA1.$todo.$slot.$alarm", "a1.$todo.$slot.$alarm", " ta1.$todo.$slot.$alarm", "ta1.$todo.$slot.$alarm ", "ta1.\n$todo.$slot.$alarm",
            "ta1.${todo}\n.$slot.$alarm",
        )
        for (token in malformed) assertNull("应拒绝: '$token'", AlarmIdCodec.decodeIdentity(token))
        // 对照：同一段拼回去即合法
        assertEquals(todoIdentity, AlarmIdCodec.decodeIdentity("ta1.$todo.$slot.$alarm"))
    }

    @Test
    fun `待办投递键 tf1 拒绝非法 非规范 截断与跨前缀的令牌`() {
        val ta1 = AlarmIdCodec.encodeIdentity(todoIdentity)
        val a1 = AlarmIdCodec.encodeIdentity(eventIdentity)
        val f1 = FiredKeyCodec.encodeIdentity(eventIdentity, now)
        val tf1 = FiredKeyCodec.encodeIdentity(todoIdentity, now)
        val (inner, seconds) = tf1.split('.').drop(1)
        val malformed = listOf(
            // 截断 / 段数不符
            "", "tf1", "tf1.", "tf1..", "tf1.a", "tf1.a.b", "tf1.$inner", "tf1.$inner.$seconds.extra", "tf1.$inner.$seconds.", "tf1.$inner..$seconds",
            // 秒数非规范
            "tf1.$inner.", "tf1.$inner.x", "tf1.$inner.1x", "tf1.$inner. ", "tf1.$inner.+0", "tf1.$inner.0$seconds",
            "tf1.$inner.${seconds.toLong().toString(16)}", "tf1.$inner.99999999999999999999",
            // 填充 / 空身份
            "tf1.$inner=.$seconds", "tf1..$seconds",
            // 跨前缀：tf1 只能包裹 ta1 待办身份
            "tf1.${b64(a1)}.$seconds", "tf1.${b64(f1)}.$seconds", "tf1.${b64(ta1.dropLast(1))}.$seconds",
            "tf1.${b64(ta1 + ".x")}.$seconds", "tf1.${b64("x1.a.b.c")}.$seconds", "tf1.${b64("")}.$seconds", "tf1.${b64(byteArrayOf(0xFF.toByte()))}.$seconds",
            // 前缀 / 大小写 / 首尾空白
            "TF1.$inner.$seconds", "f1.$inner.$seconds", " tf1.$inner.$seconds", "tf1.$inner.$seconds ", "tf1.${inner}.\n$seconds",
        )
        for (token in malformed) assertNull("应拒绝: '$token'", FiredKeyCodec.decodeIdentity(token))
        // 对照：同段拼回去即合法
        assertEquals(todoIdentity to now, FiredKeyCodec.decodeIdentity("tf1.$inner.$seconds"))
    }

    // ------------------------------------------------------------------ ReminderPlanner.planTodos

    @Test
    fun `planTodos 无有效截止即跳过 即使带 VALARM 触发时刻`() {
        val noDue = listOf(
            candidate(todoId = "null-due", effectiveDueEpochMs = null),
            candidate(todoId = "null-due-completed", effectiveDueEpochMs = null, status = "COMPLETED"),
            candidate(todoId = "null-due-hidden", effectiveDueEpochMs = null, calendarId = "cal-x"),
        )
        val consulted = mutableListOf<String>()
        assertTrue(ReminderPlanner.planTodos(now, noDue, { consulted += it; true }, { consulted += it; false }).isEmpty())
        assertTrue("无有效截止的候选不应查询日历可见性或已触发状态", consulted.isEmpty())
    }

    @Test
    fun `planTodos 对 DTSTART 加 DURATION 与 DUE 两种口径均生成提醒`() {
        val start = Instant.parse("2026-12-21T01:00:00Z")
        val due = start.plus(Duration.ofHours(2))
        // DTSTART + DURATION：有效截止 = DTSTART + PT2H；VALARM TRIGGER:-PT15M 相对有效截止
        val byDuration = candidate(todoId = "dur", calendarId = "cal-7", slotKey = "2026-12-21", alarmKey = "-PT15M", triggerAt = due.minusSeconds(900), effectiveDueEpochMs = due.toEpochMilli())
        // DUE 直接给出截止；VALARM TRIGGER:-PT1H
        val byDue = candidate(todoId = "due", slotKey = "2026-12-22", alarmKey = "-PT1H", triggerAt = due.minusSeconds(3600), effectiveDueEpochMs = due.toEpochMilli())
        val planned = ReminderPlanner.planTodos(now, listOf(byDuration, byDue), { true }, { false })
        assertEquals(listOf("due", "dur"), planned.map { it.todoId })
        for ((alarm, source) in planned.zip(listOf(byDue, byDuration))) {
            val identity = AlarmIdentity.TodoAlarm(source.todoId, source.slotKey, source.alarmKey)
            assertEquals(identity, alarm.identity)
            assertEquals(source.calendarId, alarm.calendarId)
            assertEquals(source.triggerAt, alarm.triggerAt)
            assertTrue(alarm.firedKey.startsWith("tf1."))
            assertEquals(FiredKeyCodec.encodeIdentity(identity, source.triggerAt), alarm.firedKey)
            assertEquals(identity to source.triggerAt, FiredKeyCodec.decodeIdentity(alarm.firedKey))
            // 投递键是 tf1，不是事件侧的 f1
            assertNull(FiredKeyCodec.decode(alarm.firedKey))
        }
    }

    @Test
    fun `planTodos 跳过已完成 已取消 隔离 已删除 与不可见日历的候选`() {
        val skipped = listOf(
            candidate(todoId = "completed", status = "COMPLETED"),
            candidate(todoId = "completed-lower", status = "completed"),
            candidate(todoId = "completed-mixed", status = "Completed"),
            candidate(todoId = "cancelled", status = "CANCELLED"),
            candidate(todoId = "cancelled-lower", status = "cancelled"),
            candidate(todoId = "quarantined", isQuarantined = true),
            candidate(todoId = "deleted", isDeleted = true),
            candidate(todoId = "both-flags", isQuarantined = true, isDeleted = true),
            candidate(todoId = "hidden", calendarId = "cal-hidden"),
            candidate(todoId = "unknown-cal", calendarId = "cal-missing"),
        )
        val kept = listOf(
            candidate(todoId = "needs-action", status = "NEEDS-ACTION"),
            candidate(todoId = "in-process", status = "IN-PROCESS"),
            candidate(todoId = "blank-status", status = ""),
        )
        val visible = setOf("cal-1")
        val planned = ReminderPlanner.planTodos(now, skipped + kept, { it in visible }, { false })
        // 同一触发时刻：按身份编码（base64url，大写在小写前）排序
        assertEquals(listOf("blank-status", "in-process", "needs-action"), planned.map { it.todoId })
    }

    @Test
    fun `planTodos 跳过已触发的 tf1 键`() {
        val fired = candidate(todoId = "fired")
        val pending = candidate(todoId = "pending")
        val firedKey = FiredKeyCodec.encodeIdentity(AlarmIdentity.TodoAlarm("fired", "2026-12-20", "valarm-0"), fired.triggerAt)
        assertTrue(firedKey.startsWith("tf1."))
        val consulted = mutableListOf<String>()
        val planned = ReminderPlanner.planTodos(now, listOf(fired, pending), { true }, { consulted += it; it == firedKey })
        assertEquals(listOf("pending"), planned.map { it.todoId })
        assertEquals(setOf("fired", "pending"), consulted.mapNotNull { (FiredKeyCodec.decodeIdentity(it)?.first as? AlarmIdentity.TodoAlarm)?.todoId }.toSet())
        // 事件侧 f1 键不影响待办
        val f1 = FiredKeyCodec.encodeIdentity(eventIdentity, now)
        assertEquals(2, ReminderPlanner.planTodos(now, listOf(fired, pending), { true }, { it == f1 }).size)
    }

    @Test
    fun `planTodos 严格遵守迟到宽限与窗口边界`() {
        val graceStart = now.minus(ReminderPlanner.LATE_GRACE)
        val windowEnd = now.plus(Duration.ofDays(ReminderPlanner.WINDOW_DAYS))
        val inside = listOf(
            candidate(todoId = "grace-edge", triggerAt = graceStart, effectiveDueEpochMs = graceStart.toEpochMilli()),
            candidate(todoId = "just-now", triggerAt = now.minusSeconds(59 * 60), effectiveDueEpochMs = now.minusSeconds(59 * 60).toEpochMilli()),
            candidate(todoId = "now", triggerAt = now, effectiveDueEpochMs = now.toEpochMilli()),
            candidate(todoId = "window-edge", triggerAt = windowEnd.minusSeconds(1), effectiveDueEpochMs = windowEnd.minusSeconds(1).toEpochMilli()),
        )
        val outside = listOf(
            candidate(todoId = "too-late", triggerAt = graceStart.minusSeconds(1), effectiveDueEpochMs = 1L),
            candidate(todoId = "at-window-end", triggerAt = windowEnd, effectiveDueEpochMs = windowEnd.toEpochMilli()),
            candidate(todoId = "beyond-window", triggerAt = windowEnd.plusSeconds(1), effectiveDueEpochMs = windowEnd.plusSeconds(1).toEpochMilli()),
            candidate(todoId = "nano", triggerAt = now.plusNanos(1), effectiveDueEpochMs = now.toEpochMilli()),
            candidate(todoId = "nano-past", triggerAt = now.minusSeconds(60).plusNanos(999_999_999), effectiveDueEpochMs = now.toEpochMilli()),
        )
        val planned = ReminderPlanner.planTodos(now, inside + outside, { true }, { false })
        assertEquals(listOf("grace-edge", "just-now", "now", "window-edge"), planned.map { it.todoId })

        val oneDay = ReminderPlanner.planTodos(now, inside + outside, { true }, { false }, windowDays = 1)
        assertEquals(listOf("grace-edge", "just-now", "now"), oneDay.map { it.todoId })
        // 窗口为 0：恰在 now 的触发时刻满足 at >= windowEnd 被排除，只剩宽限期内的两条
        assertEquals(listOf("grace-edge", "just-now"), ReminderPlanner.planTodos(now, inside + outside, { true }, { false }, windowDays = 0).map { it.todoId })
    }

    @Test
    fun `planTodos 输出按触发时刻与身份编码确定性排序`() {
        val ids = listOf("b", "a", "c", "aa", "ab")
        val sameInstant = ids.map { id -> candidate(todoId = id, slotKey = "2026-12-20", triggerAt = now.plus(Duration.ofHours(1))) } +
            listOf(candidate(todoId = "a", slotKey = "2026-12-21", alarmKey = "valarm-0", triggerAt = now.plus(Duration.ofHours(1))))
        val later = ids.mapIndexed { i, id -> candidate(todoId = id, slotKey = "2026-12-21", triggerAt = now.plus(Duration.ofHours(2L + i))) }
        val expectedSameInstant = sameInstant.map { AlarmIdCodec.encodeIdentity(AlarmIdentity.TodoAlarm(it.todoId, it.slotKey, it.alarmKey)) to it }.sortedBy { it.first }.map { it.second }
        val expected = expectedSameInstant + later
        val input = sameInstant + later
        repeat(6) { round ->
            val shuffled = input.shuffled(kotlin.random.Random(42L + round))
            val planned = ReminderPlanner.planTodos(now, shuffled, { true }, { false })
            assertEquals(expected.map { it.todoId to it.slotKey }, planned.map { it.todoId to it.identity.slotKey })
            assertEquals(expected.map { it.triggerAt }, planned.map { it.triggerAt })
            assertEquals(planned.map { it.triggerAt }, planned.map { it.triggerAt }.sorted())
            assertEquals(input.map { it.todoId to it.slotKey }.toSet(), planned.map { it.todoId to it.identity.slotKey }.toSet())
            assertEquals(input.map { FiredKeyCodec.encodeIdentity(AlarmIdentity.TodoAlarm(it.todoId, it.slotKey, it.alarmKey), it.triggerAt) }.toSet(), planned.map { it.firedKey }.toSet())
        }
        // 同一 todoId 不同 slotKey 共存且各自保留身份（"a" 在 sameInstant 占两个槽位，在 later 还有一个更晚的触发时刻）
        val plannedA = ReminderPlanner.planTodos(now, input, { true }, { false }).filter { it.todoId == "a" }
        assertEquals(3, plannedA.size)
        assertEquals(setOf("2026-12-20", "2026-12-21"), plannedA.map { it.identity.slotKey }.toSet())
        assertEquals(3, plannedA.map { it.firedKey }.toSet().size)
    }

    @Test
    fun `planTodos S2 不产生待办 snooze`() {
        val input = listOf(candidate(todoId = "a"), candidate(todoId = "b"))
        val planned = ReminderPlanner.planTodos(now, input, { true }, { false })
        assertEquals(listOf("a", "b"), planned.map { it.todoId })
        assertEquals(planned, ReminderPlanner.planTodos(now, input, { true }, { false }, emitSnoozes = false))
        assertTrue(planned.all { it.firedKey.startsWith("tf1.") })
        // 缺省路径不抛异常；S4 放行前请求生成 snooze 直接拒绝，绝不静默产生
        assertThrows(IllegalArgumentException::class.java) {
            ReminderPlanner.planTodos(now, input, { true }, { false }, emitSnoozes = true)
        }
    }

    private fun assertNotEqualsTokens(a: String, b: String) {
        assertTrue("期望不同令牌: $a vs $b", a != b)
    }
}
