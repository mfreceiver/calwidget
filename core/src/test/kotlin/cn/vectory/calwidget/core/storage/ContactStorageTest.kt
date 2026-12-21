package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactStorageTest {

    private class Harness {
        var now: Long = 1_700_000_000_000L
        private var seq = 0
        val db: SqlDatabase = openInMemorySchema()
        val todoSafety = ResourceSafetyStore(db, ResourceTableSet.TODO, clock = { now })
        val contactSafety = ResourceSafetyStore(db, ResourceTableSet.CONTACT, clock = { now })
        val outbox = ContactOutboxRepository(db, clock = { now })
        val contacts = ContactRepository(db, clock = { now }, ids = { "c-${++seq}" }, safety = contactSafety, outbox = outbox)

        init {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                       VALUES ('single', 'https://dav.example.com/', 'user', 'User', ?, ?, 1)""",
                    now, now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('cal-1', 'single', 'https://dav.example.com/cal/1/', 'Cal 1', ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('cal-2', 'single', 'https://dav.example.com/cal/2/', 'Cal 2', ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO addressbooks (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('ab-1', 'single', 'https://dav.example.com/ab/1/', 'AB 1', ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO addressbooks (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('ab-2', 'single', 'https://dav.example.com/ab/2/', 'AB 2', ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO addressbooks (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('ab-3', 'single', 'https://dav.example.com/ab/3/', 'AB 3', ?)""",
                    now,
                )
                tx.exec(
                    """INSERT INTO todos (id, calendar_id, uid, remote_href, icalendar_data, created_at_ms, updated_at_ms)
                       VALUES ('t-1', 'cal-1', 'todo-1', '/cal/1/todo-1.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', ?, ?)""",
                    now, now,
                )
                tx.exec(
                    """INSERT INTO todos (id, calendar_id, uid, remote_href, icalendar_data, created_at_ms, updated_at_ms)
                       VALUES ('t-2', 'cal-1', 'todo-2', '/cal/1/todo-2.ics', 'BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n', ?, ?)""",
                    now, now,
                )
            }
        }

        fun insertRawContact(id: String, abId: String = "ab-1", href: String? = "/ab/1/$id.vcf", etag: String? = "\"e1\""): ContactRecord {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO contacts (id, addressbook_id, uid, remote_href, etag, version, vcard_data, created_at_ms, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?, 1, 'BEGIN:VCARD\r\nVERSION:3.0\r\nUID:u\r\nEND:VCARD\r\n', ?, ?)""",
                    id, abId, "uid-$id", href, etag, now, now,
                )
            }
            return checkNotNull(contacts.get(id))
        }
    }

    @Test
    fun hiddenAddressBookConflictResolutionRetainsWriteProtection() {
        val h = Harness()
        val contact = h.insertRawContact("conflict")
        h.db.transaction {
            it.exec("UPDATE contacts SET sync_status = 'CONFLICT', conflict_remote_vcard = 'remote', conflict_remote_etag = 'e2' WHERE id = ?", contact.id)
            it.exec("UPDATE addressbooks SET is_visible = 0 WHERE id = 'ab-1'")
        }
        assertThrows(IllegalStateException::class.java) { h.contacts.insertLocal("ab-1", "new", "/new.vcf", "vcard") }
        assertThrows(IllegalArgumentException::class.java) { h.contacts.insertLocal("ab-1", "new", "/new.vcf", "vcard", source = ContactWriteSource.CONFLICT) }
        h.db.transaction { it.exec("UPDATE addressbooks SET remote_readonly = 1 WHERE id = 'ab-1'") }
        assertThrows(IllegalStateException::class.java) { h.contacts.resolveConflictKeepLocal(contact.id) }
        h.db.transaction { it.exec("UPDATE addressbooks SET remote_readonly = 0 WHERE id = 'ab-1'") }
        h.contacts.resolveConflictKeepLocal(contact.id)
        assertNotNull(h.outbox.get(contact.id))
    }

    @Test
    fun localWritesRecheckAddressBookPermissions() {
        for (column in listOf("is_visible", "is_local_readonly", "remote_readonly")) {
            val h = Harness()
            val contact = h.insertRawContact("stale")
            h.db.transaction { it.exec("UPDATE addressbooks SET $column = ? WHERE id = 'ab-1'", if (column == "is_visible") 0 else 1) }
            assertThrows(IllegalStateException::class.java) { h.contacts.insertLocal("ab-1", "new", "/new.vcf", "vcard") }
            assertThrows(IllegalStateException::class.java) { h.contacts.updateLocal(contact.id, "edited", ContactFields()) }
            assertThrows(IllegalStateException::class.java) { h.contacts.markDeletedLocal(contact.id) }
            assertEquals(contact, h.contacts.get(contact.id))
            assertNull(h.outbox.get(contact.id))
        }
        val h = Harness()
        val contact = h.insertRawContact("move")
        h.db.transaction { it.exec("UPDATE addressbooks SET is_visible = 0 WHERE id = 'ab-2'") }
        assertThrows(IllegalStateException::class.java) {
            h.contacts.updateLocal(contact.id, "edited", ContactFields(), targetAddressbookId = "ab-2", targetHref = "/ab/2/move.vcf")
        }
        assertEquals(contact, h.contacts.get(contact.id))
        assertNull(h.outbox.get(contact.id))
    }

    // -----------------------------------------------------------------------------------------
    // ResourceSafetyStore（TODO + CONTACT 双表集合）
    // -----------------------------------------------------------------------------------------

    @Test
    fun safetyStore_worksForBothTodoAndContactTableSets() {
        val h = Harness()
        val cases = listOf(
            Triple(h.todoSafety, "cal-1", Pair("t-1", "t-2")),
            Triple(h.contactSafety, "ab-1", Pair(h.insertRawContact("raw-1").id, h.insertRawContact("raw-2").id)),
        )

        for ((store, containerId, ids) in cases) {
            val (e1, e2) = ids
            val href = "/path/$e1"

            // 1. 记录 UNKNOWN 尝试，授权矩阵：不可删，仅可按内容认领
            val a1 = store.recordPutAttempt(
                entityId = e1,
                generation = 1L,
                opKind = ResourceOpKind.CREATE,
                containerId = containerId,
                href = href,
                body = "body-v1",
                entityVersion = 1,
                condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
            )
            assertEquals(
                ResourceEvidenceDecision.CLAIM_ONLY_IF_MATCH,
                evaluateOverwritePermission(
                    etag = "\"s1\"",
                    hasPairedStrongTag = false,
                    latestAttemptResult = ResourcePutResult.UNKNOWN,
                ),
            )
            assertEquals(
                ResourceEvidenceDecision.DENY,
                evaluateOverwritePermission(
                    etag = "\"s1\"",
                    hasPairedStrongTag = false,
                    latestAttemptResult = ResourcePutResult.UNKNOWN,
                    attemptBodyMatchesRemote = false,
                ),
            )
            assertEquals(
                ResourceEvidenceDecision.DENY_DELETE,
                evaluateDeletePermission(
                    etag = "\"s1\"",
                    hasPairedStrongTag = false,
                    latestAttemptResult = ResourcePutResult.UNKNOWN,
                ),
            )

            // 2. 首次结算生效，迟到响应不可覆盖已结算结果
            assertTrue(store.settlePutAttempt(a1, ResourcePutResult.CONFIRMED, directEtag = "\"s1\""))
            assertFalse(store.settlePutAttempt(a1, ResourcePutResult.REJECTED, directEtag = "\"s2\""))
            val settled = store.listPutAttempts(e1, href).single()
            assertEquals(ResourcePutResult.CONFIRMED, settled.result)
            assertEquals("\"s1\"", settled.directEtag)

            // 3. 被拒尝试：不可覆盖、不可删，也不随墓碑转移
            val a2 = store.recordPutAttempt(
                entityId = e1,
                generation = 2L,
                opKind = ResourceOpKind.UPDATE,
                containerId = containerId,
                href = href,
                body = "body-v2",
                entityVersion = 2,
                condKind = PutAttemptCond.IF_MATCH,
                condEtag = "\"s1\"",
            )
            assertTrue(store.settlePutAttempt(a2, ResourcePutResult.REJECTED))
            assertEquals(
                ResourceEvidenceDecision.DENY,
                evaluateOverwritePermission(etag = "\"s1\"", hasPairedStrongTag = false, latestAttemptResult = ResourcePutResult.REJECTED),
            )
            assertEquals(
                ResourceEvidenceDecision.DENY,
                evaluateDeletePermission(etag = "\"s1\"", hasPairedStrongTag = false, latestAttemptResult = ResourcePutResult.REJECTED),
            )

            // 4. 再记一条 UNKNOWN 尝试，验证墓碑仅转移 CONFIRMED
            val a3 = store.recordPutAttempt(
                entityId = e1,
                generation = 3L,
                opKind = ResourceOpKind.UPDATE,
                containerId = containerId,
                href = href,
                body = "body-v3",
                entityVersion = 3,
                condKind = PutAttemptCond.IF_MATCH,
                condEtag = "\"s1\"",
            )
            val moved = store.transferConfirmedAttempts(e1, e2, href)
            assertEquals(1, moved)
            assertEquals(listOf(a1), store.listPutAttempts(e2).map { it.attemptNo })
            assertEquals(listOf(a2, a3), store.listPutAttempts(e1).map { it.attemptNo })

            // 5. TagPair：弱 ETag 与空指纹一律拒绝授权；强 ETag + 指纹匹配放行
            assertTrue(store.recordTagPair(e1, href, "W/\"weak\"", "fp-1", TagPairSource.GET, generation = 1L))
            assertFalse(store.isPairedStrongTag(e1, href, "W/\"weak\"", "fp-1"))
            assertFalse(store.isPairedStrongTag(e1, href, "w/\"weak\""))
            assertEquals(
                ResourceEvidenceDecision.REQUIRE_REVERIFY,
                evaluateOverwritePermission(etag = "W/\"weak\"", hasPairedStrongTag = store.isPairedStrongTag(e1, href, "W/\"weak\"", "fp-1")),
            )
            assertEquals(
                ResourceEvidenceDecision.REQUIRE_REVERIFY,
                evaluateDeletePermission(etag = "W/\"weak\"", hasPairedStrongTag = store.isPairedStrongTag(e1, href, "W/\"weak\"", "fp-1")),
            )

            // 空指纹旧记录仅作路径提示
            assertTrue(store.recordTagPair(e1, href, "\"empty-fp\"", "", TagPairSource.PULL, generation = 1L))
            assertFalse(store.isPairedStrongTag(e1, href, "\"empty-fp\""))
            assertFalse(store.isPairedStrongTag(e1, href, "\"empty-fp\"", ""))
            assertFalse(store.isPairedStrongTag(e1, href, "\"empty-fp\"", "fp-1"))

            // 强 ETag + 匹配指纹放行
            assertTrue(store.recordTagPair(e1, href, "\"strong-1\"", "sha256:abc", TagPairSource.PUT, generation = 2L))
            assertTrue(store.isPairedStrongTag(e1, href, "\"strong-1\""))
            assertTrue(store.isPairedStrongTag(e1, href, "\"strong-1\"", "sha256:abc"))
            assertFalse(store.isPairedStrongTag(e1, href, "\"strong-1\"", "sha256:other"))
            assertFalse(store.isPairedStrongTag(e1, href, "\"strong-1\"", "   "))
            assertEquals(
                ResourceEvidenceDecision.ALLOW,
                evaluateOverwritePermission(etag = "\"strong-1\"", hasPairedStrongTag = store.isPairedStrongTag(e1, href, "\"strong-1\"", "sha256:abc")),
            )
            assertEquals(
                ResourceEvidenceDecision.ALLOW,
                evaluateDeletePermission(etag = "\"strong-1\"", hasPairedStrongTag = store.isPairedStrongTag(e1, href, "\"strong-1\"", "sha256:abc")),
            )

            // 作废被拒标签
            assertEquals(1, store.invalidateTagPairsAt(e1, href, "\"strong-1\""))
            assertFalse(store.isPairedStrongTag(e1, href, "\"strong-1\"", "sha256:abc"))

            // 6. RecreateBaselines：LEGACY 拒授权，CONFIRMED 可区分
            store.recordRecreateBaseline(e1, href, "old-legacy-body", BaselineKind.LEGACY)
            store.recordRecreateBaseline(e1, href, "confirmed-body", BaselineKind.CONFIRMED)
            val baselines = store.listRecreateBaselines(e1)
            assertEquals(2, baselines.size)
            assertFalse(baselines[0].isConfirmed)
            assertTrue(baselines[1].isConfirmed)
            assertEquals(
                ResourceEvidenceDecision.DENY,
                evaluateOverwritePermission(etag = "\"s1\"", hasPairedStrongTag = false, baselineKind = BaselineKind.LEGACY),
            )
            assertEquals(
                ResourceEvidenceDecision.DENY,
                evaluateDeletePermission(etag = "\"s1\"", hasPairedStrongTag = false, baselineKind = BaselineKind.LEGACY),
            )
            store.clearRecreateBaselines(e1)
            assertTrue(store.listRecreateBaselines(e1).isEmpty())

            // 7. SharedPaths 幂等
            val s1 = store.markSharedPaths(containerId, listOf("p/a", "p/b", "p/a", "  "))
            assertEquals(setOf("p/a", "p/b"), s1)
            val s2 = store.markSharedPaths(containerId, listOf("p/b", "p/c"))
            assertEquals(setOf("p/a", "p/b", "p/c"), s2)
            assertEquals(setOf("p/a", "p/b", "p/c"), store.listSharedPaths(containerId))
            assertTrue(store.isSharedPath(containerId, "p/a"))

            // 8. 清除尝试
            store.clearPutAttempts(e1)
            assertTrue(store.listPutAttempts(e1).isEmpty())
        }
    }

    // -----------------------------------------------------------------------------------------
    // ContactRepository
    // -----------------------------------------------------------------------------------------

    @Test
    fun contactRepository_quarantinesMissingUidAndVcard4WithoutOverwritingDirty() {
        val h = Harness()

        val noUid = h.contacts.quarantineFromRemote(
            addressbookId = "ab-1",
            remoteHref = "/ab/1/no-uid.vcf",
            etag = "\"q1\"",
            vcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:无UID\r\nEND:VCARD\r\n",
            reason = "MISSING_UID",
            uid = null,
            vcardVersion = "3.0",
            displayName = "无UID",
        )
        assertNull(noUid.uid)
        assertTrue(noUid.isQuarantined)
        assertEquals("MISSING_UID", noUid.quarantineReason)

        val v4 = h.contacts.quarantineFromRemote(
            addressbookId = "ab-1",
            remoteHref = "/ab/1/v4.vcf",
            etag = "\"q2\"",
            vcardData = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:u4\r\nFN:V4\r\nEND:VCARD\r\n",
            reason = "UNSUPPORTED_VCARD_VERSION",
            uid = "u4",
            vcardVersion = "4.0",
            displayName = "V4",
        )
        assertEquals("4.0", v4.vcardVersion)
        assertEquals("UNSUPPORTED_VCARD_VERSION", v4.quarantineReason)

        // 隔离联系人禁止本地修改
        assertThrows(IllegalStateException::class.java) {
            h.contacts.updateLocal(v4.id, "modified", ContactFields(displayName = "改名"))
        }

        // 已有脏本地行不会被 quarantineFromRemote 覆盖
        val clean = (h.contacts.upsertFromRemote(
            addressbookId = "ab-1",
            uid = "u-dirty",
            remoteHref = "/ab/1/dirty.vcf",
            etag = "\"e1\"",
            vcardData = "v1",
            contentFp = "fp1",
            fields = ContactFields(displayName = "张三"),
        ) as ContactUpsertResult.Inserted).contact
        val dirty = h.contacts.updateLocal(clean.id, "local-v2", ContactFields(displayName = "张三-本地"))
        assertEquals(2, dirty.version)

        val afterQuarantine = h.contacts.quarantineFromRemote(
            addressbookId = "ab-1",
            remoteHref = "/ab/1/dirty.vcf",
            etag = "\"e2\"",
            vcardData = "corrupt-v4",
            reason = "PARSE_ERROR",
        )
        assertEquals("local-v2", afterQuarantine.vcardData)
        assertNull(afterQuarantine.quarantineReason)
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, afterQuarantine.syncStatus)
    }

    @Test
    fun contactRepository_versionIncrementRemoteForkAndIndependentSystemConflict() {
        val h = Harness()

        val inserted = h.contacts.upsertFromRemote(
            addressbookId = "ab-1",
            uid = "u-1",
            remoteHref = "/ab/1/u1.vcf",
            etag = "\"e1\"",
            vcardData = "remote-v1",
            contentFp = "fp-1",
            fields = ContactFields(displayName = "李四", phonesJson = "[\"13800001111\"]"),
        )
        assertTrue(inserted is ContactUpsertResult.Inserted)
        val c1 = inserted.contact
        assertEquals(1, c1.version)
        assertTrue(h.contactSafety.isPairedStrongTag(c1.id, "/ab/1/u1.vcf", "\"e1\"", "fp-1"))

        // 相同内容 → Unchanged
        assertTrue(
            h.contacts.upsertFromRemote(
                "ab-1", "u-1", "/ab/1/u1.vcf", "\"e1\"", "remote-v1", "fp-1",
                ContactFields(displayName = "李四", phonesJson = "[\"13800001111\"]"),
            ) is ContactUpsertResult.Unchanged,
        )

        // CLEAN 更新 → UpdatedClean，并回收旧标签配对
        val updatedClean = h.contacts.upsertFromRemote(
            "ab-1", "u-1", "/ab/1/u1.vcf", "\"e2\"", "remote-v2", "fp-2",
            ContactFields(displayName = "李四-远端", phonesJson = "[\"13800002222\"]"),
        )
        assertTrue(updatedClean is ContactUpsertResult.UpdatedClean)
        assertEquals(2, updatedClean.contact.version)
        assertFalse(h.contactSafety.isPairedStrongTag(c1.id, "/ab/1/u1.vcf", "\"e1\""))
        assertTrue(h.contactSafety.isPairedStrongTag(c1.id, "/ab/1/u1.vcf", "\"e2\"", "fp-2"))

        // 搜索
        assertEquals(listOf(c1.id), h.contacts.search("ab-1", "13800002222").map { it.id })
        assertEquals(listOf(c1.id), h.contacts.search("ab-1", "李四").map { it.id })
        assertTrue(h.contacts.search("ab-1", "不存在").isEmpty())

        // 本地编辑 → version 递增，写入 CONFIRMED 基线
        val edited = h.contacts.updateLocal(c1.id, "local-v3", ContactFields(displayName = "李四-本地"))
        assertEquals(3, edited.version)
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, edited.syncStatus)
        assertEquals(1, h.contactSafety.listRecreateBaselines(c1.id).count { it.isConfirmed })

        // 远端更新不覆盖脏行：markConflictWhenDirty = false 时 SkippedDirty
        val skipped = h.contacts.upsertFromRemote(
            "ab-1", "u-1", "/ab/1/u1.vcf", "\"e3\"", "remote-v3", "fp-3",
            markConflictWhenDirty = false,
        )
        assertTrue(skipped is ContactUpsertResult.SkippedDirty)
        assertEquals("local-v3", h.contacts.get(c1.id)!!.vcardData)

        // 远端分叉 → MarkedConflict，保留独立 remote 快照
        val conflict = h.contacts.upsertFromRemote(
            "ab-1", "u-1", "/ab/1/u1.vcf", "\"e3\"", "remote-v3", "fp-3",
            markConflictWhenDirty = true,
        )
        assertTrue(conflict is ContactUpsertResult.MarkedConflict)
        val cConflict = conflict.contact
        assertEquals(ResourceSyncStatus.CONFLICT, cConflict.syncStatus)
        assertEquals("local-v3", cConflict.vcardData)
        assertEquals("remote-v3", cConflict.conflictRemoteVcard)
        assertEquals("\"e3\"", cConflict.conflictRemoteEtag)

        // 独立记录 system_conflict_snapshot_json 不覆盖 conflict_remote_vcard
        val withSys = h.contacts.recordSystemConflict(c1.id, "{\"fn\":\"系统版\"}", systemVersion = 7)
        assertEquals("{\"fn\":\"系统版\"}", withSys.systemConflictSnapshotJson)
        assertEquals(7, withSys.systemConflictVersion)
        assertEquals("remote-v3", withSys.conflictRemoteVcard)
        assertEquals("\"e3\"", withSys.conflictRemoteEtag)

        // 远端再次更新也不覆盖 system_conflict_snapshot_json
        h.contacts.upsertFromRemote("ab-1", "u-1", "/ab/1/u1.vcf", "\"e4\"", "remote-v4", "fp-4")
        val afterRemote4 = h.contacts.get(c1.id)!!
        assertEquals("remote-v4", afterRemote4.conflictRemoteVcard)
        assertEquals("{\"fn\":\"系统版\"}", afterRemote4.systemConflictSnapshotJson)
        assertEquals(7, afterRemote4.systemConflictVersion)

        // KeepRemote 不影响 system_conflict_*
        val resolved = h.contacts.resolveConflictKeepRemote(c1.id, ContactFields(displayName = "李四-v4"), contentFp = "fp-4")!!
        assertEquals(ResourceSyncStatus.CLEAN, resolved.syncStatus)
        assertEquals("remote-v4", resolved.vcardData)
        assertEquals("{\"fn\":\"系统版\"}", resolved.systemConflictSnapshotJson)
        assertEquals(7, resolved.systemConflictVersion)

        // clearSystemConflict 清除系统快照
        val cleared = h.contacts.clearSystemConflict(c1.id)!!
        assertNull(cleared.systemConflictSnapshotJson)
        assertNull(cleared.systemConflictVersion)
    }

    @Test
    fun contactRepository_saveAsCopyKeepLocalAndDeleteHard() {
        val h = Harness()
        val c1 = (h.contacts.upsertFromRemote(
            "ab-1", "u-1", "/ab/1/u1.vcf", "\"e1\"", "remote-v1", "fp-1",
            ContactFields(displayName = "王五"),
        ) as ContactUpsertResult.Inserted).contact
        h.contacts.updateLocal(c1.id, "local-v2", ContactFields(displayName = "王五-本地"))
        h.contacts.upsertFromRemote("ab-1", "u-1", "/ab/1/u1.vcf", "\"e2\"", "remote-v2", "fp-2")

        val copyRes = h.contacts.resolveConflictSaveAsCopy(
            id = c1.id,
            newUid = "u-1-copy",
            newTargetHref = "/ab/1/u1-copy.vcf",
            copyVcardData = "local-v2",
            copyFields = ContactFields(displayName = "王五-副本"),
            remoteFields = ContactFields(displayName = "王五-远端"),
            remoteContentFp = "fp-2",
        )
        assertEquals(ResourceSyncStatus.CLEAN, copyRes.resolvedOriginal.syncStatus)
        assertEquals("remote-v2", copyRes.resolvedOriginal.vcardData)
        assertEquals(ResourceSyncStatus.NEW_LOCAL, copyRes.copy.syncStatus)
        assertEquals(ResourceOpKind.CREATE, h.outbox.get(copyRes.copy.id)?.opKind)

        // 远端已删冲突 → KeepLocal 转 NEW_LOCAL 重建
        h.contacts.updateLocal(c1.id, "local-v3", ContactFields(displayName = "王五-本地3"))
        val delConflict = h.contacts.markDeletedRemote("ab-1", "/ab/1/u1.vcf")!!
        assertTrue(delConflict.conflictRemoteDeleted)
        val recreated = h.contacts.resolveConflictKeepLocal(c1.id, newTargetHrefForRecreate = "/ab/1/u1-re.vcf")
        assertEquals(ResourceSyncStatus.NEW_LOCAL, recreated.syncStatus)
        assertNull(recreated.remoteHref)
        assertEquals(ResourceOpKind.CREATE, h.outbox.get(c1.id)?.opKind)
        assertEquals("/ab/1/u1-re.vcf", h.outbox.get(c1.id)?.targetHref)

        assertTrue(h.contacts.deleteHard(c1.id))
        assertNull(h.contacts.get(c1.id))
        assertNull(h.outbox.get(c1.id))
    }

    @Test
    fun resolveConflictKeepLocalRecordsUserOverridePairOnlyWhenUserApprovedRemoteVersion() {
        val h = Harness()
        val c1 = (h.contacts.upsertFromRemote(
            "ab-1", "u-1", "/ab/1/u1.vcf", "\"e1\"", "remote-v1", "fp-1",
            ContactFields(displayName = "赵六"),
        ) as ContactUpsertResult.Inserted).contact
        h.contacts.updateLocal(c1.id, "local-v2", ContactFields(displayName = "赵六-本地"))
        h.contacts.upsertFromRemote("ab-1", "u-1", "/ab/1/u1.vcf", "\"e2\"", "remote-v2", "fp-2")
        assertEquals(ResourceSyncStatus.CONFLICT, h.contacts.get(c1.id)!!.syncStatus)

        // 未提供用户看过的远端正文指纹（旧调用方式）→ 不登记任何覆盖授权
        h.contacts.resolveConflictKeepLocal(c1.id)
        assertTrue(
            h.contactSafety.listTagPairs(c1.id, "/ab/1/u1.vcf").none { it.source == TagPairSource.USER_OVERRIDE },
        )
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, h.contacts.get(c1.id)!!.syncStatus)

        // 再次冲突后由用户明确选择覆盖 → 以冲突快照的强 ETag + 该远端正文的指纹登记授权配对，世代与 outbox 操作一致
        h.contacts.upsertFromRemote("ab-1", "u-1", "/ab/1/u1.vcf", "\"e3\"", "remote-v3", "fp-3")
        assertEquals(ResourceSyncStatus.CONFLICT, h.contacts.get(c1.id)!!.syncStatus)
        val kept = h.contacts.resolveConflictKeepLocal(c1.id, approvedRemoteContentFp = "fp-remote-v3")
        assertEquals("\"e3\"", kept.etag)
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, kept.syncStatus)
        val op = h.outbox.get(c1.id)!!
        assertEquals(ResourceOpKind.UPDATE, op.opKind)
        val pair = h.contactSafety.listTagPairs(c1.id, "/ab/1/u1.vcf").single { it.source == TagPairSource.USER_OVERRIDE }
        assertEquals("\"e3\"", pair.etag)
        assertEquals("fp-remote-v3", pair.contentFp)
        assertEquals(op.generation, pair.generation)
        assertTrue(
            h.contactSafety.isPairedStrongTag(c1.id, "/ab/1/u1.vcf", "\"e3\"", maxGeneration = op.generation),
        )
    }

    // -----------------------------------------------------------------------------------------
    // ContactOutboxRepository 完整合并状态机与世代护栏
    // -----------------------------------------------------------------------------------------

    @Test
    fun contactOutbox_createUpdateAndDeleteCancellation() {
        val h = Harness()

        // CREATE + UPDATE(含换通讯录) → 保持 CREATE
        val created = h.contacts.insertLocal("ab-1", "u-new", "/ab/1/u-new.vcf", "v1", ContactFields(displayName = "新"))
        val g1 = h.outbox.get(created.id)!!.generation
        assertTrue(h.outbox.recordBackoff(created.id, g1, h.now + 60_000L, "网络错误"))

        val updated = h.outbox.enqueueUpdate(created.id, "ab-2", "/ab/2/u-new.vcf")
        assertEquals(ResourceOpKind.CREATE, updated.opKind)
        assertEquals("ab-2", updated.targetAddressbookId)
        assertEquals("/ab/2/u-new.vcf", updated.targetHref)
        assertEquals(0, updated.attemptCount)
        assertNull(updated.lastError)
        assertTrue(updated.generation > g1)

        // CREATE + DELETE（无未拒 PUT 尝试）→ 物理删 outbox 与 contacts 行
        assertNull(h.contacts.markDeletedLocal(created.id))
        assertNull(h.outbox.get(created.id))
        assertNull(h.contacts.get(created.id))

        // CREATE + DELETE（存在 UNKNOWN PUT 尝试）→ 保留为 DELETE 清理墓碑
        val c2 = h.contacts.insertLocal("ab-1", "u-land", "/ab/1/u-land.vcf", "v1")
        val o2 = h.outbox.get(c2.id)!!
        h.contactSafety.recordPutAttempt(
            entityId = c2.id,
            generation = o2.generation,
            opKind = ResourceOpKind.CREATE,
            containerId = "ab-1",
            href = "/ab/1/u-land.vcf",
            body = "v1",
            entityVersion = 1,
            condKind = PutAttemptCond.IF_NONE_MATCH_ANY,
        )
        val tombstone = h.contacts.markDeletedLocal(c2.id)
        assertNotNull(tombstone)
        assertEquals(ResourceSyncStatus.DELETED_LOCAL, tombstone!!.syncStatus)
        val delOp = h.outbox.get(c2.id)!!
        assertEquals(ResourceOpKind.DELETE, delOp.opKind)
        assertEquals("/ab/1/u-land.vcf", delOp.oldRemoteHref)
        assertNull(delOp.oldEtag)
    }

    @Test
    fun contactOutbox_updateToMoveRoundTripAndMovePlusDeleteGuards() {
        val h = Harness()
        val c = h.insertRawContact("m1", abId = "ab-1", href = "/ab/1/m1.vcf", etag = "\"e1\"")

        // UPDATE -> MOVE(保留最初 old_*)
        val u1 = h.outbox.enqueueUpdate(c.id, "ab-1", "/ab/1/m1.vcf")
        assertEquals(ResourceOpKind.UPDATE, u1.opKind)
        val m1 = h.outbox.enqueueMove(c.id, "ab-2", "/ab/2/m1.vcf")
        assertEquals(ResourceOpKind.MOVE, m1.opKind)
        assertEquals("ab-1", m1.oldAddressbookId)
        assertEquals("/ab/1/m1.vcf", m1.oldRemoteHref)
        assertEquals("\"e1\"", m1.oldEtag)

        // MOVE -> 再换到 ab-3，仍保留原始 ab-1 old_*
        val m2 = h.outbox.enqueueUpdate(c.id, "ab-3", "/ab/3/m1.vcf")
        assertEquals(ResourceOpKind.MOVE, m2.opKind)
        assertEquals("ab-3", m2.targetAddressbookId)
        assertEquals("ab-1", m2.oldAddressbookId)
        assertEquals("/ab/1/m1.vcf", m2.oldRemoteHref)
        assertEquals("\"e1\"", m2.oldEtag)

        // MOVE + UPDATE 换回原通讯录 → 退化回 UPDATE 并恢复 old_remote_href
        val back = h.outbox.enqueueUpdate(c.id, "ab-1", "/ab/1/other.vcf")
        assertEquals(ResourceOpKind.UPDATE, back.opKind)
        assertEquals("ab-1", back.targetAddressbookId)
        assertEquals("/ab/1/m1.vcf", back.targetHref)
        assertNull(back.oldAddressbookId)
        assertNull(back.oldRemoteHref)
        assertNull(back.oldEtag)

        // 重新进入 MOVE，测试 confirmedTarget + sourceDeleteRequest + sourceDeleted 世代护栏
        val m3 = h.outbox.enqueueMove(c.id, "ab-2", "/ab/2/m1.vcf")
        val oldGen = m3.generation - 1L
        assertFalse(h.outbox.markConfirmedTarget(c.id, oldGen, "/ab/2/m1.vcf", "v-new", "\"e-new\""))
        assertTrue(h.outbox.markConfirmedTarget(c.id, m3.generation, "/ab/2/m1.vcf", "v-new", "\"e-new\""))
        val cleanup = h.outbox.get(c.id)!!
        assertTrue(cleanup.isMoveCleanupOnly)
        assertNull(cleanup.targetHref)
        assertEquals("\"e-new\"", cleanup.confirmedTargetEtag)

        // 清理态换到另一个通讯录必须拒绝
        assertThrows(IllegalStateException::class.java) {
            h.outbox.enqueueUpdate(c.id, "ab-3", "/ab/3/m1.vcf")
        }

        // 源删除请求世代护栏
        assertFalse(h.outbox.recordSourceDeleteRequest(c.id, oldGen, "\"e1\""))
        assertTrue(h.outbox.recordSourceDeleteRequest(c.id, m3.generation, "\"e1\""))
        assertEquals("\"e1\"", h.outbox.get(c.id)!!.sourceDeleteEtag)

        // MOVE + DELETE → 保留 old_* 和 source_delete_etag，并推进世代
        val delAfterMove = h.outbox.enqueueDelete(c.id)!!
        assertEquals(ResourceOpKind.DELETE, delAfterMove.opKind)
        assertEquals("ab-1", delAfterMove.oldAddressbookId)
        assertEquals("/ab/1/m1.vcf", delAfterMove.oldRemoteHref)
        assertEquals("\"e1\"", delAfterMove.oldEtag)
        assertEquals("\"e1\"", delAfterMove.sourceDeleteEtag)
        assertFalse(delAfterMove.sourceDeleted)
        assertTrue(delAfterMove.generation > m3.generation)

        // 旧世代 markSourceDeleted 被拒；当前世代成功并清空 source_delete_etag
        assertFalse(h.outbox.markSourceDeleted(c.id, m3.generation))
        assertTrue(h.outbox.markSourceDeleted(c.id, delAfterMove.generation))
        val afterSrcDel = h.outbox.get(c.id)!!
        assertTrue(afterSrcDel.sourceDeleted)
        assertNull(afterSrcDel.sourceDeleteEtag)

        // 已标记 source_deleted 后拒绝再写 source_delete_etag
        assertFalse(h.outbox.recordSourceDeleteRequest(c.id, delAfterMove.generation, "\"e1\""))

        // complete 同样受世代护栏保护
        assertFalse(h.outbox.complete(c.id, m3.generation))
        assertTrue(h.outbox.complete(c.id, delAfterMove.generation))
        assertNull(h.outbox.get(c.id))
    }

    @Test
    fun contactOutbox_listDueOrdersWritesBeforeDeletesAndRespectsNextAttempt() {
        val h = Harness()
        val c1 = h.insertRawContact("d1")
        val c2 = h.insertRawContact("d2")
        val c3 = h.insertRawContact("d3")

        h.outbox.enqueueDelete(c1.id)
        h.now += 10
        h.outbox.enqueueUpdate(c2.id, "ab-1", "/ab/1/d2.vcf")
        h.now += 10
        val u3 = h.outbox.enqueueUpdate(c3.id, "ab-1", "/ab/1/d3.vcf")
        h.outbox.recordBackoff(c3.id, u3.generation, h.now + 5_000L, "暂时失败")

        val dueNow = h.outbox.listDue(h.now)
        assertEquals(listOf(c2.id, c1.id), dueNow.map { it.contactId })

        val dueLater = h.outbox.listDue(h.now + 5_000L)
        assertEquals(listOf(c2.id, c3.id, c1.id), dueLater.map { it.contactId })
    }

    @Test
    fun contactRepository_updateLocalRejectsStaleExpectedVersion() {
        val h = Harness()
        val inserted = (h.contacts.upsertFromRemote(
            "ab-1", "u-ver", "/ab/1/u-ver.vcf", "\"e1\"", "FN:旧\r\nPHOTO:old", "fp-1",
            ContactFields(displayName = "旧"),
        ) as ContactUpsertResult.Inserted).contact
        assertEquals(1, inserted.version)

        // 模拟编辑期间同步写入新版本（version 递增为 2）
        val synced = h.contacts.upsertFromRemote(
            "ab-1", "u-ver", "/ab/1/u-ver.vcf", "\"e2\"", "FN:新\r\nPHOTO:new", "fp-2",
            ContactFields(displayName = "新"),
        ) as ContactUpsertResult.UpdatedClean
        assertEquals(2, synced.contact.version)

        var thrown: IllegalStateException? = null
        try {
            h.contacts.updateLocal(
                id = inserted.id,
                vcardData = "FN:用户改\r\nPHOTO:old",
                fields = ContactFields(displayName = "用户改"),
                expectedVersion = inserted.version,
            )
        } catch (e: IllegalStateException) {
            thrown = e
        }
        assertNotNull("过期 expectedVersion 必须被拒绝，防止覆盖并发同步的 PHOTO/X-*", thrown)
        assertEquals("FN:新\r\nPHOTO:new", h.contacts.get(inserted.id)!!.vcardData)
    }
}
