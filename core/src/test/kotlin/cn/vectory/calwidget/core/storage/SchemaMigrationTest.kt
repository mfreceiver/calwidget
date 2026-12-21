package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.OutboxOpKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SchemaMigrationTest {

    private val expectedObjects = setOf(
        "accounts", "calendars", "events", "sync_outbox", "fired_reminders", "series_removal_guards", "sync_put_submissions",
        "idx_events_range", "idx_events_recurring", "idx_events_href", "idx_events_uid", "idx_outbox_due", "uniq_events_cal_href", "idx_events_rdate", "snoozes",
        "sync_recreate_baselines",
        "sync_shared_paths",
        "sync_put_attempts",
        "idx_put_attempts_event",
        "sync_tag_pairs",
        "sync_move_cohorts",
        // v7 套件化演进对象（§13.3）
        "collection_resource_index",
        "todos", "uniq_todos_cal_href", "idx_todos_cal_status_due", "idx_todos_parent_uid",
        "todo_outbox", "todo_put_attempts", "idx_todo_put_attempts",
        "todo_tag_pairs", "todo_recreate_baselines", "todo_shared_paths", "todo_recurrence_ops", "todo_list_ops",
        "addressbooks",
        "contacts", "uniq_contacts_ab_href", "idx_contacts_ab_name",
        "contact_outbox", "contact_put_attempts", "idx_contact_put_attempts",
        "contact_tag_pairs", "contact_recreate_baselines", "contact_shared_paths",
        "system_contact_links", "contact_pending_system_ops",
    )

    private fun objects(db: SqlDatabase): Set<String> =
        db.query("SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'") { it.string(0) }.toSet()

    @Test
    fun snoozeReplaceKeepsOnlyCurrentTupleAndCapturesLegacyProof() {
        openInMemorySchema().use { db ->
            seedSnapshotCalendars(db)
            val repo = DefaultSnoozeRepository(db)
            val first = Snooze(CAL_A, "a1.key", 10, 610_000)
            val next = first.copy(dueAtMs = 611_000)
            assertEquals(null, repo.replace(first, legacyAction = true))
            assertTrue(FiredReminderRepository(db).isFired(legacySnoozeKey(first)))
            assertEquals(first, repo.replace(next))
            assertFalse(repo.removeIfCurrent(first))
            assertFalse(repo.removeIfCurrent(next.copy(expectedAtS = 11)))
            assertEquals(next, repo.get(next.alarmKey))
            assertEquals(listOf(next), repo.removeCalendar(CAL_A))
            assertFalse(repo.removeIfCurrent(next))
            repo.replace(first)
            assertTrue(repo.removeIfCurrent(first))
            repo.replace(next)
            CalendarRepository(db).delete(CAL_A)
            assertTrue(repo.list().isEmpty())
        }
    }

    @Test
    fun freshDatabaseMigratesFrom0To2AndCreatesEveryDdlObject() {
        JdbcSqlDatabase(":memory:").use { db ->
            assertEquals(0, db.userVersion())
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
            // 逐表列定义存在（抽样校验关键列）
            val eventCols = db.query("PRAGMA table_info(events)") { it.string(1) }
            assertTrue(eventCols.containsAll(listOf("conflict_remote_ics", "conflict_remote_deleted", "deleted_at_ms", "recurrence_id")))
            assertEquals(29, eventCols.size)
            assertTrue("has_rdate" in eventCols)
            assertEquals(listOf("alarm_key", "calendar_id", "expected_at_s", "due_at_ms"),
                db.query("PRAGMA table_info(snoozes)") { it.string(1) })
            val outboxCols = db.query("PRAGMA table_info(sync_outbox)") { it.string(1) }
            // v6：未决操作世代 + MOVE 步骤 1 的确认事实（目标字面路径、获确认整份正文、目标自己的标签）
            assertEquals(
                listOf("id", "event_id", "op_kind", "target_calendar_id", "target_href", "old_calendar_id", "old_remote_href", "old_etag", "attempt_count", "last_error", "next_attempt_at_ms", "created_at_ms",
                    "generation", "confirmed_target_href", "confirmed_target_ics", "confirmed_target_etag", "source_deleted", "source_delete_etag"),
                outboxCols,
            )
            val fk = db.query("PRAGMA foreign_key_list(events)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) }
            assertEquals(listOf("calendars->id/CASCADE"), fk)
        }
    }

    @Test
    fun reopeningMigratedDatabaseIsNoOp() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val file: File = folder.newFile("cal.db")
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                db.transaction { tx -> tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES ('k', 1)") }
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(Schema.VERSION, db.userVersion())
                SchemaMigrator.migrate(db)
                assertEquals(Schema.VERSION, db.userVersion())
                assertEquals(expectedObjects, objects(db))
                assertEquals(listOf("k"), db.query("SELECT reminder_key FROM fired_reminders") { it.string(0) })
            }
        } finally {
            folder.delete()
        }
    }

    @Test
    fun userVersionAboveSupportedThrows() {
        JdbcSqlDatabase(":memory:").use { db ->
            db.transaction { tx -> tx.exec("PRAGMA user_version = ${Schema.VERSION + 1}") }
            try {
                SchemaMigrator.migrate(db)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("数据库版本 ${Schema.VERSION + 1} 高于应用支持的 ${Schema.VERSION}", e.message)
            }
        }
    }

    @Test
    fun failingMigrationRollsBackDdlAndVersion() {
        JdbcSqlDatabase(":memory:").use { db ->
            val boom = listOf(
                Migration(0, 1) { tx -> tx.exec("CREATE TABLE t (x INTEGER)") },
                Migration(1, 2) { tx -> tx.exec("CREATE TABLE u (x INTEGER)"); throw IllegalStateException("boom") },
            )
            try {
                SchemaMigrator.migrate(db, boom)
                fail("expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("boom", e.message)
            }
            // 第一条已提交，第二条整体回滚
            assertEquals(1, db.userVersion())
            assertTrue(objects(db).contains("t"))
            assertFalse(objects(db).contains("u"))
        }
    }

    @Test
    fun ddlTextIsSplitIntoIndividualStatements() {
        val statements = Schema.statements(Schema.V1_DDL)
        assertEquals(11, statements.size)
        assertTrue(statements.all { !it.contains("--") && it.isNotEmpty() })
        assertTrue(statements.first().startsWith("CREATE TABLE accounts"))
        assertTrue(statements.last().startsWith("CREATE UNIQUE INDEX uniq_events_cal_href"))
    }

    @Test
    fun openInMemorySchemaHelperAppliesMigrations() {
        openInMemorySchema().use { db ->
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
        }
    }

    /**
     * 生产适配器的开库路径（`AndroidSqlDatabase.open`）在 JVM 层的模拟：框架只在 `user_version` 变化时回调
     * `onCreate` / `onUpgrade`。先前按旧 v6 结构建好的开发库再打开时版本号未变、两者都跳过，只能靠每次开库的事务内幂等补齐
     * （[SchemaMigrator.ensureCurrentOnOpen]）补上标签配对表与源删除阶段列，否则读 outbox、记标签配对都会遇到缺表 / 缺列。
     */
    @Test
    fun earlyV6DatabaseReopenedAtSameVersionGetsRevisedStructure() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val file: File = folder.newFile("cal.db")
            val revised = listOf("sync_tag_pairs")
            fun outboxColumns(db: SqlDatabase) = db.query("PRAGMA table_info(sync_outbox)") { it.string(1) }
            // 先前 Round 30 候选写下的 v6 库：版本号已是当前版本，但 v6 修订追加的表 / 列尚不存在
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                db.transaction { tx ->
                    tx.exec("DROP TABLE sync_tag_pairs")
                    tx.exec("ALTER TABLE sync_outbox DROP COLUMN source_delete_etag")
                    tx.exec("ALTER TABLE sync_outbox DROP COLUMN source_deleted")
                }
                assertEquals(Schema.VERSION, db.userVersion())
                assertFalse(revised.any { it in objects(db) })
                assertFalse(outboxColumns(db).containsAll(listOf("source_deleted", "source_delete_etag")))
                // 旧结构下留下一行事件、一条待办（旧候选的 INSERT 不认识新列）
                AccountRepository(db).upsert(account())
                CalendarRepository(db).upsert(calendar(CAL_A, URL_A))
                db.transaction { tx ->
                    tx.exec(
                        """INSERT INTO events (id, calendar_id, uid, remote_href, etag, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms)
                           VALUES ('e1', ?, 'uid-1', '/cal/a/uid-1.ics', '"old"', ?, 1, 2, 1, 1)""",
                        CAL_A,
                        "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:uid-1\r\nDTSTART:20260105T090000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n",
                    )
                    tx.exec("INSERT INTO sync_outbox (event_id, op_kind, target_calendar_id, old_calendar_id, old_remote_href, created_at_ms) VALUES ('e1', 'MOVE', ?, ?, '/cal/a/uid-1.ics', 1)", CAL_A, CAL_A)
                }
            }
            // 再打开：版本号未变 ⇒ 框架不回调 onCreate / onUpgrade ⇒ 适配器在开库事务内调用幂等补齐
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(Schema.VERSION, db.userVersion())
                SchemaMigrator.ensureCurrentOnOpen(db)
                assertEquals(Schema.VERSION, db.userVersion())
                assertEquals(expectedObjects, objects(db))
                assertTrue(outboxColumns(db).containsAll(listOf("source_deleted", "source_delete_etag")))
                val outbox = OutboxRepository(db)
                val events = EventRepository(db, DefaultIcsEditor())
                // 既有行按默认值读出、数据不动；新读写（源删除阶段、标签配对）立即可用
                val queued = outbox.listAll().single()
                assertEquals("e1", queued.eventId)
                assertEquals(OutboxOpKind.MOVE, queued.opKind)
                assertFalse(queued.sourceDeleted)
                assertNull(queued.sourceDeleteEtag)
                assertEquals("e1", events.get("e1")?.id)
                assertTrue(outbox.recordSourceDeleteRequest("e1", queued.generation, "/cal/a/uid-1.ics", "\"old\""))
                assertEquals("\"old\"", outbox.listAll().single().sourceDeleteEtag)
                assertTrue(outbox.markSourceDeleted("e1", "/cal/a/uid-1.ics", queued.generation))
                assertTrue(outbox.listAll().single().sourceDeleted)
                val pulled = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:uid-2\r\nDTSTART:20260106T090000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
                assertEquals(EventRepository.RemoteUpsertResult.Inserted::class.java, events.upsertFromRemote(CAL_A, "uid-2", "/cal/a/uid-2.ics", "\"t2\"", pulled).javaClass)
                assertTrue(events.isPairedTag(events.listByCalendar(CAL_A).single { it.uid == "uid-2" }.id, "/cal/a/uid-2.ics", "\"t2\""))
                // 再开一次仍幂等：结构不变、数据不动
                SchemaMigrator.ensureCurrentOnOpen(db)
                assertEquals(expectedObjects, objects(db))
                assertEquals(2, events.listByCalendar(CAL_A).size)
                assertTrue(outbox.listAll().single().sourceDeleted)
            }
        } finally {
            folder.delete()
        }
    }

    /**
     * 标签配对表比指纹列更早建好的 v6 开发库（表在、`content_fp / source / generation` 不在）：每次开库的事务内幂等补齐补上这三列，
     * 既有配对行保留但没有指纹（空串）——只当路径提示，带版本核对一律不匹配；补齐之后的新登记才带指纹。
     */
    @Test
    fun earlyV6TagPairTableWithoutFingerprintColumnsIsCompletedOnOpenAndLegacyRowsStayPathHints() {
        val folder = TemporaryFolder()
        folder.create()
        val body = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example Corp.//Calendar Client//ZH\r\nBEGIN:VEVENT\r\nUID:fp-legacy@example.com\r\n" +
            "DTSTAMP:20260101T000000Z\r\nDTSTART:20260105T090000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val otherBody = body.replace("DTSTART:20260105T090000Z", "DTSTART:20260106T090000Z")
        fun columns(db: SqlDatabase) = db.query("PRAGMA table_info(sync_tag_pairs)") { it.string(1) }
        fun rows(db: SqlDatabase): List<List<String>> = db.query(
            "SELECT event_id, href, etag, content_fp, source, generation FROM sync_tag_pairs ORDER BY event_id",
        ) { listOf(it.string(0), it.string(1), it.string(2), it.string(3), it.string(4), it.long(5).toString()) }
        val file: File = folder.newFile("cal.db")
        try {
            JdbcSqlDatabase(file.absolutePath).use { db ->
                SchemaMigrator.migrate(db)
                db.transaction { tx ->
                    tx.exec("ALTER TABLE sync_tag_pairs DROP COLUMN content_fp")
                    tx.exec("ALTER TABLE sync_tag_pairs DROP COLUMN source")
                    tx.exec("ALTER TABLE sync_tag_pairs DROP COLUMN generation")
                }
                assertEquals(listOf("event_id", "href", "etag", "icalendar_data", "observed_at_ms"), columns(db))
                AccountRepository(db).upsert(account())
                CalendarRepository(db).upsert(calendar(CAL_A, URL_A))
                db.transaction { tx ->
                    tx.exec(
                        """INSERT INTO events (id, calendar_id, uid, remote_href, etag, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms)
                           VALUES ('e1', ?, 'fp-legacy@example.com', '/cal/a/fp-legacy.ics', '"legacy"', ?, 1, 2, 1, 1)""",
                        CAL_A,
                        body,
                    )
                    // 升级前写下的配对记录：只有路径 + 标签 + 正文，没有指纹
                    tx.exec("INSERT INTO sync_tag_pairs (event_id, href, etag, icalendar_data, observed_at_ms) VALUES ('e1', '/cal/a/fp-legacy.ics', '\"legacy\"', ?, 1)", body)
                }
            }
            // 再打开：版本号未变 ⇒ 不走迁移链 ⇒ 只靠开库时的幂等补齐
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(Schema.VERSION, db.userVersion())
                SchemaMigrator.ensureCurrentOnOpen(db)
                assertEquals(Schema.VERSION, db.userVersion())
                assertEquals(expectedObjects, objects(db))
                assertTrue(columns(db).containsAll(listOf("content_fp", "source", "generation")))
                // 既有行保留、指纹为空
                assertEquals(listOf(listOf("e1", "/cal/a/fp-legacy.ics", "\"legacy\"", "", "", "0")), rows(db))
                val events = EventRepository(db, DefaultIcsEditor())
                // 没有指纹的旧记录只当路径提示：不带版本的查询仍认，带版本核对一律不匹配（哪怕正文就是登记的那份）
                assertTrue(events.isPairedTag("e1", "/cal/a/fp-legacy.ics", "\"legacy\""))
                assertFalse(events.isPairedTag("e1", "/cal/a/fp-legacy.ics", "\"legacy\"", body))
                assertFalse(events.isPairedTag("e1", "/cal/a/fp-legacy.ics", "\"legacy\"", otherBody))
                // 补齐之后的新登记带指纹：只对登记时的那份正文作保
                val freshBody = body.replace("fp-legacy@example.com", "fp-new@example.com")
                assertEquals(EventRepository.RemoteUpsertResult.Inserted::class.java, events.upsertFromRemote(CAL_A, "fp-new@example.com", "/cal/a/fp-new.ics", "\"t2\"", freshBody).javaClass)
                val fresh = events.listByCalendar(CAL_A).single { it.uid == "fp-new@example.com" }.id
                val recorded = rows(db).single { it[0] == fresh }
                assertEquals(fresh, recorded[0])
                assertEquals(listOf("/cal/a/fp-new.ics", "\"t2\""), recorded.drop(1).take(2))
                assertEquals("PULL", recorded[4])
                assertEquals(64, recorded[3].length)
                assertTrue(events.isPairedTag(fresh, "/cal/a/fp-new.ics", "\"t2\"", freshBody))
                assertFalse(events.isPairedTag(fresh, "/cal/a/fp-new.ics", "\"t2\"", otherBody))
                // 再开一次仍幂等：结构不变、两行记录不动
                SchemaMigrator.ensureCurrentOnOpen(db)
                assertEquals(expectedObjects, objects(db))
                assertEquals(2, rows(db).size)
                assertEquals("", rows(db).single { it[0] == "e1" }[3])
            }
        } finally {
            folder.delete()
        }
    }

    @Test
    fun v1RowsBackfillFromEveryVeventAndKeepOutboxAndFired() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db)
            assertEquals(
                mapOf("folded" to 1L, "plain" to 0L, "detached" to 0L, "malformed" to 1L, "mismatched" to 1L),
                db.query("SELECT id, has_rdate FROM events") { it.string(0) to it.long(1) }.toMap(),
            )
            assertEquals(
                "CREATE INDEX idx_events_rdate ON events(calendar_id, uid) WHERE has_rdate = 1",
                db.query("SELECT sql FROM sqlite_master WHERE name = 'idx_events_rdate'") { it.string(0) }.single(),
            )
            assertEquals(listOf("folded"), db.query("SELECT event_id FROM sync_outbox") { it.string(0) })
            assertEquals(listOf("old|2026-01-05T00:00:00Z|5" to 123L),
                db.query("SELECT reminder_key, fired_at_ms FROM fired_reminders") { it.string(0) to it.long(1) })
            assertTrue(db.query("SELECT alarm_key FROM snoozes") { it.string(0) }.isEmpty())
            db.transaction { tx ->
                tx.exec("INSERT INTO snoozes VALUES ('alarm', ?, 1, 2000)", CAL_A)
                tx.exec("DELETE FROM calendars WHERE id = ?", CAL_A)
            }
            assertTrue(db.query("SELECT alarm_key FROM snoozes") { it.string(0) }.isEmpty())
        }
    }

    @Test
    fun failedBackfillRollsBackActualV2AndCanBeRetriedAfterReopen() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val file = folder.newFile("resume.db")
            JdbcSqlDatabase(file.absolutePath).use { db ->
                seedV1(db)
                val v2 = Schema.MIGRATIONS.first { it.from == 1 }
                val failing = Migration(1, 2) { tx ->
                    v2.apply(tx)
                    tx.exec("PRAGMA user_version = 2")
                    error("模拟迁移中断")
                }
                val failure = runCatching { SchemaMigrator.migrate(db, listOf(failing)) }.exceptionOrNull()
                assertEquals("模拟迁移中断", failure?.message)
            }
            JdbcSqlDatabase(file.absolutePath).use { db ->
                assertEquals(1, db.userVersion())
                assertFalse("has_rdate" in db.query("PRAGMA table_info(events)") { it.string(1) })
                assertFalse("snoozes" in objects(db))
                assertFalse("idx_events_rdate" in objects(db))
                assertEquals(listOf("folded"), db.query("SELECT event_id FROM sync_outbox") { it.string(0) })
                SchemaMigrator.migrate(db)
                assertEquals(Schema.VERSION, db.userVersion())
                assertEquals(listOf(0L), db.query("SELECT has_rdate FROM events WHERE id = 'plain'") { it.long(0) })
            }
        } finally {
            folder.delete()
        }
    }

    @Test
    fun migration2To3AddsRecreateBaselinesWithCascade() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(2))
            assertEquals(2, db.userVersion())
            assertFalse("sync_recreate_baselines" in objects(db))
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            // 远端快照来源 href 追加在 events 末尾（行映射按下标读取），旧版引擎写下的快照一律为 NULL
            val eventColumns = db.query("PRAGMA table_info(events)") { it.string(1) }
            assertEquals("conflict_remote_href", eventColumns.last())
            assertEquals("has_rdate", eventColumns[eventColumns.size - 2])
            assertNull(db.query("SELECT conflict_remote_href FROM events LIMIT 1") { it.stringOrNull(0) }.single())
            // v6 追加基线来源：迁移前写入的基线来源不明，一律 LEGACY（不授权任何自动清理 / 覆盖）
            assertEquals(
                listOf("event_id", "href", "icalendar_data", "kind"),
                db.query("PRAGMA table_info(sync_recreate_baselines)") { it.string(1) },
            )
            assertEquals(
                listOf("events->id/CASCADE"),
                db.query("PRAGMA foreign_key_list(sync_recreate_baselines)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) },
            )
            db.transaction { tx ->
                tx.exec("INSERT INTO sync_recreate_baselines (event_id, href, icalendar_data, kind) VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 'LEGACY')")
                // 同一行可有多份基线（按 href + 正文去重）：既往提交被更新一轮提交替换后逐份留存
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines (event_id, href, icalendar_data, kind) VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 'LEGACY')")
                assertEquals(1, tx.query("SELECT COUNT(*) FROM sync_recreate_baselines") { it.long(0) }.single())
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines (event_id, href, icalendar_data, kind) VALUES ('plain', '/user/a/y.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 'LEGACY')")
                tx.exec("INSERT OR IGNORE INTO sync_recreate_baselines (event_id, href, icalendar_data, kind) VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nSUMMARY:b\r\nEND:VCALENDAR\r\n', 'LEGACY')")
                assertEquals(
                    listOf("/user/a/x.ics", "/user/a/y.ics", "/user/a/x.ics"),
                    tx.query("SELECT href FROM sync_recreate_baselines ORDER BY rowid") { it.string(0) },
                )
                assertEquals(listOf("plain"), tx.query("SELECT DISTINCT event_id FROM sync_recreate_baselines") { it.string(0) })
                tx.exec("DELETE FROM events WHERE id = 'plain'")
                assertTrue(tx.query("SELECT event_id FROM sync_recreate_baselines") { it.string(0) }.isEmpty())
            }
        }
    }

    @Test
    fun migration3To4AddsSharedPathsWithCascade() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(3))
            assertEquals(3, db.userVersion())
            assertFalse("sync_shared_paths" in objects(db))
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            // 服务器在同一规范路径上用多种等价写法各报一份资源的日历 + 路径：此后这些路径上的行只按字面路径匹配
            assertEquals(
                listOf("calendar_id", "path_key"),
                db.query("PRAGMA table_info(sync_shared_paths)") { it.string(1) },
            )
            assertEquals(
                listOf("calendars->id/CASCADE"),
                db.query("PRAGMA foreign_key_list(sync_shared_paths)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) },
            )
            db.transaction { tx ->
                tx.exec("INSERT OR IGNORE INTO sync_shared_paths VALUES ('" + CAL_A + "', '/user/a/review.ics')")
                tx.exec("INSERT OR IGNORE INTO sync_shared_paths VALUES ('" + CAL_A + "', '/user/a/review.ics')")
                assertEquals(1, tx.query("SELECT COUNT(*) FROM sync_shared_paths") { it.long(0) }.single())
                tx.exec("DELETE FROM calendars WHERE id = '" + CAL_A + "'")
                assertTrue(tx.query("SELECT calendar_id FROM sync_shared_paths") { it.string(0) }.isEmpty())
            }
        }
    }

    @Test
    fun migration5To6DowngradesLegacyEvidenceAndTracksEachAttempt() {
        JdbcSqlDatabase(":memory:").use { db ->
            seedV1(db)
            SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(5))
            assertEquals(5, db.userVersion())
            assertFalse("sync_put_attempts" in objects(db))
            db.transaction { tx ->
                // v5 写下的两条提交：结果未知的（rejected = 0）与明确被拒的，都没有「该次写入是否确认完成」的信息
                tx.exec(
                    "INSERT INTO sync_put_submissions(event_id, href, icalendar_data, event_version, rejected) VALUES ('plain', '/user/a/sub.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 0, 0)",
                )
                tx.exec(
                    "INSERT INTO sync_put_submissions(event_id, href, icalendar_data, event_version, rejected) VALUES ('folded', '/user/a/rej.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 0, 1)",
                )
                tx.exec("INSERT INTO sync_recreate_baselines(event_id, href, icalendar_data) VALUES ('plain', '/user/a/x.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n')")
            }
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))

            val outbox = OutboxRepository(db)
            val events = EventRepository(db, DefaultIcsEditor())
            // 升级前的提交：结果未知的也不算已确认，只留作路径提示
            assertNull(outbox.putSubmission("plain"))
            assertNull(outbox.pendingPutSubmission("plain", 0L))
            assertEquals("/user/a/sub.ics", outbox.putSubmissionRecord("plain")!!.href)
            assertEquals(PutResult.REJECTED, outbox.putSubmissionRecord("plain")!!.result)
            assertEquals("/user/a/rej.ics", outbox.putSubmissionRecord("folded")!!.href)
            // 升级前混存的基线来源不明：一律 LEGACY，不授权任何自动覆盖 / 清理
            assertEquals(RecreateBaselineKind.LEGACY, events.recreateBaselines("plain").single().kind)
            // 升级前留下的未决操作：世代从 0 起，没有步骤 1 的确认事实
            assertEquals(0L, outbox.get("folded")!!.generation)
            assertNull(outbox.get("folded")!!.confirmedTargetHref)
            assertEquals(
                listOf("event_id", "href", "icalendar_data", "event_version", "rejected", "attempt_no", "generation", "confirmed"),
                db.query("PRAGMA table_info(sync_put_submissions)") { it.string(1) },
            )
            assertEquals(
                listOf("event_id", "href", "icalendar_data", "kind"),
                db.query("PRAGMA table_info(sync_recreate_baselines)") { it.string(1) },
            )
            // 新写入的基线必须显式带来源
            db.transaction { tx ->
                tx.recordRecreateBaseline("plain", "/user/a/y.ics", "BEGIN:VCALENDAR\r\nSUMMARY:b\r\nEND:VCALENDAR\r\n")
            }
            assertEquals(RecreateBaselineKind.CONFIRMED, events.recreateBaselines("plain").last().kind)
            // 尝试表按事件级联删除
            db.transaction { tx ->
                tx.exec(
                    "INSERT INTO sync_put_attempts(event_id, generation, op_kind, calendar_id, href, icalendar_data, event_version, cond_kind, result, created_at_ms) " +
                        "VALUES ('plain', 1, 'CREATE', '" + CAL_A + "', '/user/a/z.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', 0, 'INM', 'UNKNOWN', 0)",
                )
            }
            assertEquals(
                listOf("events->id/CASCADE"),
                db.query("PRAGMA foreign_key_list(sync_put_attempts)") { it.string(2) + "->" + it.string(4) + "/" + it.string(6) },
            )
            db.transaction { it.exec("DELETE FROM events WHERE id = 'plain'") }
            assertEquals(0L, db.query("SELECT COUNT(*) FROM sync_put_attempts") { it.long(0) }.single())
            assertTrue(events.recreateBaselines("plain").isEmpty())
            // 迁移可重复执行（同一结构已先行存在的库不重复加列）
            SchemaMigrator.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion())
            assertEquals(expectedObjects, objects(db))
        }
    }

    private fun seedV1(db: SqlDatabase) {
        SchemaMigrator.migrate(db, Schema.MIGRATIONS.take(1))
        val acc = account()
        val cal = calendar(CAL_A, URL_A)
        val plain = "BEGIN:VEVENT\r\nUID:main\r\nDTSTART:20260105T090000\r\nSUMMARY:RDATE: text\r\nEND:VEVENT\r\n"
        val detached = "BEGIN:VEVENT\r\nUID:main\r\nRECURRENCE-ID:20260105T090000\r\nDTSTART:20260106T100000\r\nEND:VEVENT\r\n"
        val folded = detached.replace("END:VEVENT", "rDa\r\n\tTe;X-EXAMPLE=\"foo:bar\";VALUE=DATE:20260109\r\nEND:VEVENT")
        fun resource(body: String) = "BEGIN:VCALENDAR\r\n${body}END:VCALENDAR\r\n"
        db.transaction { tx ->
            // v1 库尚无 v7 列，直接按 v1 DDL 插入账户与日历
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                acc.id, acc.serverUrl, acc.username, acc.displayName, acc.principalUrl, acc.homeSetUrl, acc.createdAtMs, acc.updatedAtMs,
            )
            tx.exec(
                """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                        remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                cal.id, cal.accountId, cal.remoteUrl, cal.displayName, cal.remoteColor, cal.localColor, cal.isVisible,
                cal.isLocalReadonly, cal.remoteReadonly, cal.supportsSyncToken, cal.ctag, cal.syncToken, cal.sortOrder, cal.updatedAtMs,
            )
            for ((id, ics) in mapOf(
                "plain" to resource(plain), "folded" to resource(plain + folded), "detached" to resource(detached),
                "malformed" to "UID:other", "mismatched" to resource(plain.replace("END:VEVENT", "END:VTODO")),
            )) {
                tx.exec(
                    """INSERT INTO events(id, calendar_id, uid, icalendar_data, start_epoch_ms, end_epoch_ms, created_at_ms, updated_at_ms)
                       VALUES (?, ?, 'main', ?, 0, 1, 0, 0)""",
                    id, CAL_A, ics,
                )
            }
            tx.exec("INSERT INTO sync_outbox(event_id, op_kind, target_calendar_id, created_at_ms) VALUES ('folded', 'UPDATE', ?, 0)", CAL_A)
            tx.exec("INSERT INTO fired_reminders VALUES ('old|2026-01-05T00:00:00Z|5', 123)")
        }
    }
}
