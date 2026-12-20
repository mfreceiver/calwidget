package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.SQLException

class SystemContactStorageTest {

    private class Harness {
        var now: Long = 1_700_000_000_000L
        val db: SqlDatabase = openInMemorySchema()
        val links = SystemContactLinkRepository(db, clock = { now })
        val pendingOps = ContactPendingSystemOpRepository(db, clock = { now })

        init {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO accounts (id, server_url, username, display_name, created_at_ms, updated_at_ms, account_generation)
                       VALUES ('single', 'https://dav.example.com/', 'user', 'User', ?, ?, 1)""",
                    now, now,
                )
                tx.exec(
                    """INSERT INTO addressbooks (id, account_id, remote_url, display_name, updated_at_ms)
                       VALUES ('ab-1', 'single', 'https://dav.example.com/ab/1/', 'AB 1', ?)""",
                    now,
                )
            }
        }

        fun insertContact(id: String) {
            db.transaction { tx ->
                tx.exec(
                    """INSERT INTO contacts (id, addressbook_id, uid, remote_href, etag, version, vcard_data, created_at_ms, updated_at_ms)
                       VALUES (?, 'ab-1', ?, ?, '"e1"', 1, 'BEGIN:VCARD\r\nVERSION:3.0\r\nUID:u\r\nEND:VCARD\r\n', ?, ?)""",
                    id, "uid-$id", "/ab/1/$id.vcf", now, now,
                )
            }
        }

        fun linkRecord(
            contactId: String,
            accountGeneration: Int = 1,
            rawContactId: Long = 100L,
            sourceId: String = "src-$contactId",
            lastSystemVersion: Int? = 2,
            snapshotJson: String = """{"displayName":"张三"}""",
            vcardData: String = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:张三\r\nEND:VCARD\r\n",
            etag: String? = "\"etag-1\"",
            syncedAtMs: Long = now,
        ) = SystemContactLinkRecord(
            contactId = contactId,
            accountGeneration = accountGeneration,
            systemRawContactId = rawContactId,
            systemSourceId = sourceId,
            lastSystemVersion = lastSystemVersion,
            lastAlignedSystemSnapshotJson = snapshotJson,
            lastAlignedVcardData = vcardData,
            lastAlignedEtag = etag,
            syncedAtMs = syncedAtMs,
        )

        fun pendingRecord(
            contactId: String,
            accountGeneration: Int = 1,
            opKind: PendingSystemOpKind = PendingSystemOpKind.ACK_DIRTY,
            targetRawContactId: Long? = 100L,
            targetSourceId: String? = "src-$contactId",
            expectedVersion: Int? = 3,
            localGeneration: Long? = 7L,
            inputSnapshotJson: String? = """{"displayName":"输入快照"}""",
            candidateSnapshotJson: String? = """{"displayName":"候选快照"}""",
            candidateVcardData: String? = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:候选\r\nEND:VCARD\r\n",
            candidateEtag: String? = "\"etag-cand\"",
            createdAtMs: Long = now,
            updatedAtMs: Long = now,
        ) = ContactPendingSystemOpRecord(
            contactId = contactId,
            accountGeneration = accountGeneration,
            opKind = opKind,
            targetRawContactId = targetRawContactId,
            targetSourceId = targetSourceId,
            expectedVersion = expectedVersion,
            localGeneration = localGeneration,
            inputSystemSnapshotJson = inputSnapshotJson,
            candidateSystemSnapshotJson = candidateSnapshotJson,
            candidateVcardData = candidateVcardData,
            candidateEtag = candidateEtag,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
        )
    }

    // -----------------------------------------------------------------------------------------
    // system_contact_links
    // -----------------------------------------------------------------------------------------

    @Test
    fun links_crudAndLookupsRoundTrip() {
        val h = Harness()
        h.insertContact("c-1")
        h.insertContact("c-2")

        val initial = h.linkRecord(
            contactId = "c-1",
            accountGeneration = 1,
            rawContactId = 101L,
            sourceId = "src-101",
            lastSystemVersion = null,
            etag = null,
        )
        assertEquals(initial, h.links.upsert(initial))
        assertEquals(initial, h.links.getByContactId("c-1"))
        assertEquals(initial, h.links.getByRawContactId(1, 101L))
        assertEquals(initial, h.links.getBySourceId(1, "src-101"))
        assertNull(h.links.getByContactId("missing"))
        assertNull(h.links.getByRawContactId(1, 999L))
        assertNull(h.links.getBySourceId(1, "src-missing"))

        // 更新同一 contact_id 覆盖全部字段
        h.now += 500L
        val updated = initial.copy(
            systemRawContactId = 102L,
            systemSourceId = "src-102",
            lastSystemVersion = 5,
            lastAlignedSystemSnapshotJson = """{"displayName":"李四"}""",
            lastAlignedVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:李四\r\nEND:VCARD\r\n",
            lastAlignedEtag = "\"etag-2\"",
            syncedAtMs = h.now,
        )
        assertEquals(updated, h.links.upsert(updated))
        assertNull(h.links.getByRawContactId(1, 101L))
        assertNull(h.links.getBySourceId(1, "src-101"))
        assertEquals(updated, h.links.getByRawContactId(1, 102L))
        assertEquals(updated, h.links.getBySourceId(1, "src-102"))

        val second = h.linkRecord(contactId = "c-2", rawContactId = 200L, sourceId = "src-200")
        h.links.upsert(second)
        assertEquals(listOf("c-1", "c-2"), h.links.listByGeneration(1).map { it.contactId })

        assertTrue(h.links.deleteByContactId("c-1"))
        assertFalse(h.links.deleteByContactId("c-1"))
        assertNull(h.links.getByContactId("c-1"))
        assertEquals(listOf("c-2"), h.links.listByGeneration(1).map { it.contactId })
    }

    @Test
    fun links_uniqueConstraintsFailWithoutOverwritingOtherContact() {
        val h = Harness()
        h.insertContact("c-1")
        h.insertContact("c-2")

        val first = h.linkRecord(contactId = "c-1", accountGeneration = 1, rawContactId = 101L, sourceId = "src-101")
        h.links.upsert(first)

        // (account_generation, system_raw_contact_id) 冲突
        assertThrows(SQLException::class.java) {
            h.links.upsert(
                h.linkRecord(contactId = "c-2", accountGeneration = 1, rawContactId = 101L, sourceId = "src-202"),
            )
        }
        // (account_generation, system_source_id) 冲突
        assertThrows(SQLException::class.java) {
            h.links.upsert(
                h.linkRecord(contactId = "c-2", accountGeneration = 1, rawContactId = 202L, sourceId = "src-101"),
            )
        }

        // 原映射未被误删或覆盖
        assertEquals(first, h.links.getByContactId("c-1"))
        assertNull(h.links.getByContactId("c-2"))
    }

    @Test
    fun links_generationIsolationAndDeleteStaleGenerations() {
        val h = Harness()
        h.insertContact("c-1")
        h.insertContact("c-2")
        h.insertContact("c-3")

        // 不同代次允许复用同一 rawContactId 与 sourceId
        val gen1 = h.linkRecord(contactId = "c-1", accountGeneration = 1, rawContactId = 500L, sourceId = "src-same")
        val gen2 = h.linkRecord(contactId = "c-2", accountGeneration = 2, rawContactId = 500L, sourceId = "src-same")
        val gen3 = h.linkRecord(contactId = "c-3", accountGeneration = 3, rawContactId = 500L, sourceId = "src-same")
        h.links.upsert(gen1)
        h.links.upsert(gen2)
        h.links.upsert(gen3)

        assertEquals(gen1, h.links.getByRawContactId(1, 500L))
        assertEquals(gen2, h.links.getByRawContactId(2, 500L))
        assertEquals(gen1, h.links.getBySourceId(1, "src-same"))
        assertEquals(gen2, h.links.getBySourceId(2, "src-same"))
        assertEquals(listOf("c-2"), h.links.listByGeneration(2).map { it.contactId })

        assertEquals(2, h.links.deleteStaleGenerations(currentGeneration = 3))
        assertNull(h.links.getByContactId("c-1"))
        assertNull(h.links.getByContactId("c-2"))
        assertEquals(gen3, h.links.getByContactId("c-3"))
        assertEquals(0, h.links.deleteStaleGenerations(currentGeneration = 3))
    }

    // -----------------------------------------------------------------------------------------
    // contact_pending_system_ops
    // -----------------------------------------------------------------------------------------

    @Test
    fun pendingOps_crudBlockingFilterAndStaleGenerationCleanup() {
        val h = Harness()
        assertTrue(PendingSystemOpKind.ACK_DIRTY.blocksOutboxPush)
        assertTrue(PendingSystemOpKind.ACK_DELETE.blocksOutboxPush)
        assertFalse(PendingSystemOpKind.MIRROR_CREATE.blocksOutboxPush)
        assertFalse(PendingSystemOpKind.MIRROR_UPDATE.blocksOutboxPush)
        assertFalse(PendingSystemOpKind.MIRROR_DELETE.blocksOutboxPush)

        val entries = listOf(
            "c-ack-dirty" to PendingSystemOpKind.ACK_DIRTY,
            "c-ack-del" to PendingSystemOpKind.ACK_DELETE,
            "c-mir-create" to PendingSystemOpKind.MIRROR_CREATE,
            "c-mir-update" to PendingSystemOpKind.MIRROR_UPDATE,
            "c-mir-del" to PendingSystemOpKind.MIRROR_DELETE,
        )
        entries.forEachIndexed { idx, (id, kind) ->
            h.insertContact(id)
            val rec = h.pendingRecord(
                contactId = id,
                accountGeneration = if (idx < 2) 1 else 2,
                opKind = kind,
                targetRawContactId = if (kind == PendingSystemOpKind.MIRROR_CREATE) null else 100L + idx,
                targetSourceId = if (kind == PendingSystemOpKind.MIRROR_CREATE) null else "src-$id",
                expectedVersion = if (kind == PendingSystemOpKind.MIRROR_CREATE) null else idx + 1,
                localGeneration = if (kind == PendingSystemOpKind.MIRROR_DELETE) null else 10L + idx,
                createdAtMs = h.now + idx,
                updatedAtMs = h.now + idx,
            )
            assertEquals(rec, h.pendingOps.upsert(rec))
            assertEquals(rec, h.pendingOps.get(id))
        }

        // listBlockingPushContactIds 仅含 ACK_DIRTY / ACK_DELETE
        assertEquals(setOf("c-ack-dirty", "c-ack-del"), h.pendingOps.listBlockingPushContactIds())
        assertEquals(5, h.pendingOps.listAll().size)
        assertEquals(listOf("c-ack-dirty", "c-ack-del"), h.pendingOps.listByGeneration(1).map { it.contactId })
        assertEquals(
            listOf("c-mir-create", "c-mir-update", "c-mir-del"),
            h.pendingOps.listByGeneration(2).map { it.contactId },
        )

        // upsert 覆盖同一 contact_id
        val replaced = h.pendingRecord(
            contactId = "c-ack-dirty",
            accountGeneration = 1,
            opKind = PendingSystemOpKind.MIRROR_UPDATE,
            createdAtMs = h.now + 100,
            updatedAtMs = h.now + 200,
        )
        assertEquals(replaced, h.pendingOps.upsert(replaced))
        assertEquals(setOf("c-ack-del"), h.pendingOps.listBlockingPushContactIds())

        // delete
        assertTrue(h.pendingOps.delete("c-ack-del"))
        assertFalse(h.pendingOps.delete("c-ack-del"))
        assertTrue(h.pendingOps.listBlockingPushContactIds().isEmpty())

        // deleteStaleGenerations 只删旧代次
        assertEquals(1, h.pendingOps.deleteStaleGenerations(currentGeneration = 2))
        assertNull(h.pendingOps.get("c-ack-dirty"))
        assertEquals(3, h.pendingOps.listAll().size)

        assertThrows(IllegalArgumentException::class.java) {
            PendingSystemOpKind.fromStorageKey("UNKNOWN_KIND")
        }
    }

    // -----------------------------------------------------------------------------------------
    // promoteAndClear 原子跨库确认晋升
    // -----------------------------------------------------------------------------------------

    @Test
    fun promoteAndClear_promotesCandidateBaselineForNonTombstoneOps() {
        val h = Harness()
        h.insertContact("c-ack")
        h.insertContact("c-create")
        h.insertContact("c-update")

        // 1. ACK_DIRTY：原有旧基线，pending 未结算前保持不变；确认后晋升覆盖
        val oldLink = h.linkRecord(
            contactId = "c-ack",
            accountGeneration = 2,
            rawContactId = 10L,
            sourceId = "src-ack",
            lastSystemVersion = 3,
            snapshotJson = """{"displayName":"旧基线"}""",
            vcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:旧\r\nEND:VCARD\r\n",
            etag = "\"old\"",
            syncedAtMs = h.now,
        )
        h.links.upsert(oldLink)
        val ackPending = h.pendingRecord(
            contactId = "c-ack",
            accountGeneration = 2,
            opKind = PendingSystemOpKind.ACK_DIRTY,
            targetRawContactId = 10L,
            targetSourceId = "src-ack",
            expectedVersion = 4,
            candidateSnapshotJson = """{"displayName":"新基线"}""",
            candidateVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:新\r\nEND:VCARD\r\n",
            candidateEtag = "\"new\"",
        )
        h.pendingOps.upsert(ackPending)
        assertEquals(oldLink, h.links.getByContactId("c-ack"))

        h.now += 1_000L
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-ack",
                expectedOpKind = PendingSystemOpKind.ACK_DIRTY,
                accountGeneration = 2,
                confirmedRawContactId = 10L,
                confirmedSourceId = "src-ack",
                newSystemVersion = 5,
            ),
        )
        assertNull(h.pendingOps.get("c-ack"))
        assertEquals(
            SystemContactLinkRecord(
                contactId = "c-ack",
                accountGeneration = 2,
                systemRawContactId = 10L,
                systemSourceId = "src-ack",
                lastSystemVersion = 5,
                lastAlignedSystemSnapshotJson = """{"displayName":"新基线"}""",
                lastAlignedVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:新\r\nEND:VCARD\r\n",
                lastAlignedEtag = "\"new\"",
                syncedAtMs = h.now,
            ),
            h.links.getByContactId("c-ack"),
        )

        // 2. MIRROR_CREATE：pending 中 targetRawContactId/sourceId 为空，由 confirmed 参数填入
        h.pendingOps.upsert(
            h.pendingRecord(
                contactId = "c-create",
                accountGeneration = 2,
                opKind = PendingSystemOpKind.MIRROR_CREATE,
                targetRawContactId = null,
                targetSourceId = null,
                expectedVersion = null,
                candidateSnapshotJson = """{"displayName":"新建"}""",
                candidateVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:新建\r\nEND:VCARD\r\n",
                candidateEtag = "\"c-etag\"",
            ),
        )
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-create",
                expectedOpKind = PendingSystemOpKind.MIRROR_CREATE,
                accountGeneration = 2,
                confirmedRawContactId = 20L,
                confirmedSourceId = "src-create",
                newSystemVersion = 1,
                syncedAtMs = 999L,
            ),
        )
        assertNull(h.pendingOps.get("c-create"))
        assertEquals(
            SystemContactLinkRecord(
                contactId = "c-create",
                accountGeneration = 2,
                systemRawContactId = 20L,
                systemSourceId = "src-create",
                lastSystemVersion = 1,
                lastAlignedSystemSnapshotJson = """{"displayName":"新建"}""",
                lastAlignedVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:新建\r\nEND:VCARD\r\n",
                lastAlignedEtag = "\"c-etag\"",
                syncedAtMs = 999L,
            ),
            h.links.getByContactId("c-create"),
        )

        // 3. MIRROR_UPDATE：省略 confirmedRawContactId/sourceId 时回退使用 pending.target_*
        h.pendingOps.upsert(
            h.pendingRecord(
                contactId = "c-update",
                accountGeneration = 2,
                opKind = PendingSystemOpKind.MIRROR_UPDATE,
                targetRawContactId = 30L,
                targetSourceId = "src-update",
                candidateSnapshotJson = """{"displayName":"更新"}""",
                candidateVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:更新\r\nEND:VCARD\r\n",
                candidateEtag = null,
            ),
        )
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-update",
                expectedOpKind = PendingSystemOpKind.MIRROR_UPDATE,
                accountGeneration = 2,
                newSystemVersion = 9,
            ),
        )
        assertNull(h.pendingOps.get("c-update"))
        val promotedUpdate = h.links.getByContactId("c-update")
        assertNotNull(promotedUpdate)
        assertEquals(30L, promotedUpdate!!.systemRawContactId)
        assertEquals("src-update", promotedUpdate.systemSourceId)
        assertEquals(9, promotedUpdate.lastSystemVersion)
        assertNull(promotedUpdate.lastAlignedEtag)
    }

    @Test
    fun promoteAndClear_tombstoneOpsDeleteLinkAndNeverWriteEmptyBaseline() {
        val h = Harness()
        h.insertContact("c-ack-del")
        h.insertContact("c-mir-del")
        h.insertContact("c-mir-del-no-link")

        // ACK_DELETE：即使候选字段全空，也不写空基线，且删除既有基线并清 pending
        h.links.upsert(h.linkRecord(contactId = "c-ack-del", accountGeneration = 1, rawContactId = 11L))
        h.pendingOps.upsert(
            h.pendingRecord(
                contactId = "c-ack-del",
                accountGeneration = 1,
                opKind = PendingSystemOpKind.ACK_DELETE,
                targetRawContactId = 11L,
                targetSourceId = "src-c-ack-del",
                candidateSnapshotJson = null,
                candidateVcardData = null,
                candidateEtag = null,
            ),
        )
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-ack-del",
                expectedOpKind = PendingSystemOpKind.ACK_DELETE,
                accountGeneration = 1,
            ),
        )
        assertNull(h.links.getByContactId("c-ack-del"))
        assertNull(h.pendingOps.get("c-ack-del"))

        // MIRROR_DELETE：即使 pending 中误带了候选数据，也不晋升基线，而是删除基线并清 pending
        h.links.upsert(h.linkRecord(contactId = "c-mir-del", accountGeneration = 1, rawContactId = 12L))
        h.pendingOps.upsert(
            h.pendingRecord(
                contactId = "c-mir-del",
                accountGeneration = 1,
                opKind = PendingSystemOpKind.MIRROR_DELETE,
                targetRawContactId = 12L,
                targetSourceId = "src-c-mir-del",
                candidateSnapshotJson = """{"should":"not-promote"}""",
                candidateVcardData = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:ShouldNot\r\nEND:VCARD\r\n",
                candidateEtag = "\"nope\"",
            ),
        )
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-mir-del",
                expectedOpKind = PendingSystemOpKind.MIRROR_DELETE,
                accountGeneration = 1,
            ),
        )
        assertNull(h.links.getByContactId("c-mir-del"))
        assertNull(h.pendingOps.get("c-mir-del"))

        // 无现有 link 的 MIRROR_DELETE 同样成功清除 pending 且不创建空基线
        h.pendingOps.upsert(
            h.pendingRecord(
                contactId = "c-mir-del-no-link",
                accountGeneration = 1,
                opKind = PendingSystemOpKind.MIRROR_DELETE,
                targetRawContactId = null,
                targetSourceId = null,
                candidateSnapshotJson = null,
                candidateVcardData = null,
                candidateEtag = null,
            ),
        )
        assertTrue(
            h.pendingOps.promoteAndClear(
                contactId = "c-mir-del-no-link",
                expectedOpKind = PendingSystemOpKind.MIRROR_DELETE,
                accountGeneration = 1,
            ),
        )
        assertNull(h.links.getByContactId("c-mir-del-no-link"))
        assertNull(h.pendingOps.get("c-mir-del-no-link"))
    }

    @Test
    fun promoteAndClear_rejectsMismatchAndRollsBackOnInvalidCandidateOrConstraintError() {
        val h = Harness()
        h.insertContact("c-1")
        h.insertContact("c-2")

        val base = h.linkRecord(contactId = "c-1", accountGeneration = 2, rawContactId = 50L, sourceId = "src-50")
        h.links.upsert(base)
        val pending = h.pendingRecord(
            contactId = "c-1",
            accountGeneration = 2,
            opKind = PendingSystemOpKind.ACK_DIRTY,
            targetRawContactId = 50L,
            targetSourceId = "src-50",
        )
        h.pendingOps.upsert(pending)

        // 不存在
        assertFalse(h.pendingOps.promoteAndClear("missing", PendingSystemOpKind.ACK_DIRTY, 2))
        // op_kind 不匹配
        assertFalse(h.pendingOps.promoteAndClear("c-1", PendingSystemOpKind.ACK_DELETE, 2))
        // account_generation 不匹配
        assertFalse(h.pendingOps.promoteAndClear("c-1", PendingSystemOpKind.ACK_DIRTY, 1))
        assertEquals(base, h.links.getByContactId("c-1"))
        assertEquals(pending, h.pendingOps.get("c-1"))

        // 非墓碑缺少候选基线 → 抛异常并回滚，旧基线与 pending 均保持不变
        val badPending = pending.copy(candidateSystemSnapshotJson = null)
        h.pendingOps.upsert(badPending)
        assertThrows(IllegalArgumentException::class.java) {
            h.pendingOps.promoteAndClear("c-1", PendingSystemOpKind.ACK_DIRTY, 2, newSystemVersion = 8)
        }
        assertEquals(base, h.links.getByContactId("c-1"))
        assertEquals(badPending, h.pendingOps.get("c-1"))

        // 候选晋升时触发 UNIQUE 约束冲突 → 整体回滚，c-2 的 pending 保留，c-1 的基线不变
        val conflictPending = h.pendingRecord(
            contactId = "c-2",
            accountGeneration = 2,
            opKind = PendingSystemOpKind.MIRROR_CREATE,
            targetRawContactId = null,
            targetSourceId = null,
        )
        h.pendingOps.upsert(conflictPending)
        assertThrows(SQLException::class.java) {
            h.pendingOps.promoteAndClear(
                contactId = "c-2",
                expectedOpKind = PendingSystemOpKind.MIRROR_CREATE,
                accountGeneration = 2,
                confirmedRawContactId = 50L,
                confirmedSourceId = "src-other",
                newSystemVersion = 1,
            )
        }
        assertEquals(base, h.links.getByContactId("c-1"))
        assertNull(h.links.getByContactId("c-2"))
        assertEquals(conflictPending, h.pendingOps.get("c-2"))
    }

    // -----------------------------------------------------------------------------------------
    // 外键级联删除
    // -----------------------------------------------------------------------------------------

    @Test
    fun deletingContact_cascadesLinksAndPendingOpsOnlyForThatContact() {
        val h = Harness()
        h.insertContact("c-keep")
        h.insertContact("c-drop")

        h.links.upsert(h.linkRecord(contactId = "c-keep", rawContactId = 1L, sourceId = "src-keep"))
        h.links.upsert(h.linkRecord(contactId = "c-drop", rawContactId = 2L, sourceId = "src-drop"))
        h.pendingOps.upsert(h.pendingRecord(contactId = "c-keep", targetRawContactId = 1L, targetSourceId = "src-keep"))
        h.pendingOps.upsert(h.pendingRecord(contactId = "c-drop", targetRawContactId = 2L, targetSourceId = "src-drop"))

        h.db.transaction { tx -> tx.exec("DELETE FROM contacts WHERE id = ?", "c-drop") }

        assertNull(h.links.getByContactId("c-drop"))
        assertNull(h.pendingOps.get("c-drop"))
        assertNotNull(h.links.getByContactId("c-keep"))
        assertNotNull(h.pendingOps.get("c-keep"))
    }
}
