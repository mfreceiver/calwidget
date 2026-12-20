package cn.vectory.calwidget.syncadapter

import cn.vectory.calwidget.core.domain.ContactThreeWayMerger
import cn.vectory.calwidget.core.domain.SnapshotLabeledItem
import cn.vectory.calwidget.core.domain.SystemContactSnapshot
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.ContactFields
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactPendingSystemOpRecord
import cn.vectory.calwidget.core.storage.ContactPendingSystemOpRepository
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.PendingSystemOpKind
import cn.vectory.calwidget.core.storage.ResourceOpKind
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.SqlRow
import cn.vectory.calwidget.core.storage.SqlTx
import cn.vectory.calwidget.core.storage.SystemContactLinkRecord
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.core.vcard.VcardEditor
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.locks.ReentrantLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SystemContactsBridgeTest {

    private val accountType = "cn.vectory.calwidget.debug.account"
    private val accountName = "user"

    private lateinit var db: SqlDatabase
    private lateinit var accounts: AccountRepository
    private lateinit var addressBooks: AddressBookRepository
    private lateinit var contacts: ContactRepository
    private lateinit var outbox: ContactOutboxRepository
    private lateinit var links: SystemContactLinkRepository
    private lateinit var pendingOps: ContactPendingSystemOpRepository
    private lateinit var store: FakeSystemContactsStore
    private lateinit var bridge: SystemContactsBridge
    private lateinit var ab: AddressBookRecord

    private class FakeSystemContactsStore : SystemContactsStore {
        val rows = linkedMapOf<Long, SystemRawContact>()
        var nextId = 100L
        var forceAckDirtyFail = false
        var createCalls = 0
        var deleteCalls = 0

        override fun listRawContacts(accountType: String, accountName: String): List<SystemRawContact> =
            rows.values.toList()

        override fun getRawContactById(accountType: String, accountName: String, rawContactId: Long): SystemRawContact? =
            rows[rawContactId]

        override fun getRawContactBySourceId(accountType: String, accountName: String, sourceId: String): SystemRawContact? =
            rows.values.firstOrNull { it.sourceId == sourceId }

        override fun ackDirtyWithVersionAssert(
            accountType: String,
            accountName: String,
            rawContactId: Long,
            expectedSourceId: String?,
            sourceId: String,
            expectedVersion: Int,
        ): SystemBatchResult {
            if (forceAckDirtyFail) return SystemBatchResult.AssertionFailed("版本并发冲突")
            val row = rows[rawContactId] ?: return SystemBatchResult.AssertionFailed("缺失")
            if (row.version != expectedVersion || row.sourceId != expectedSourceId) {
                return SystemBatchResult.AssertionFailed("version 或 sourceId 不匹配")
            }
            val updated = row.copy(sourceId = sourceId, dirty = false, version = row.version + 1)
            rows[rawContactId] = updated
            return SystemBatchResult.Success(rawContactId, updated.version)
        }

        override fun ackDeleteWithVersionAssert(
            accountType: String,
            accountName: String,
            rawContactId: Long,
            sourceId: String,
            expectedVersion: Int,
        ): SystemBatchResult = mirrorDeleteWithVersionAssert(accountType, accountName, rawContactId, sourceId, expectedVersion)

        override fun mirrorCreateIfSourceIdAbsent(
            accountType: String,
            accountName: String,
            sourceId: String,
            snapshot: SystemContactSnapshot,
        ): SystemBatchResult {
            createCalls++
            if (rows.values.any { it.sourceId == sourceId }) {
                return SystemBatchResult.AssertionFailed("SOURCE_ID 已存在：$sourceId")
            }
            val id = nextId++
            rows[id] = SystemRawContact(id, sourceId, version = 1, dirty = false, deleted = false, snapshot = snapshot)
            return SystemBatchResult.Success(id, 1)
        }

        override fun mirrorUpdateWithVersionAssert(
            accountType: String,
            accountName: String,
            rawContactId: Long,
            sourceId: String,
            expectedVersion: Int,
            snapshot: SystemContactSnapshot,
        ): SystemBatchResult {
            val row = rows[rawContactId] ?: return SystemBatchResult.AssertionFailed("缺失")
            if (row.sourceId != sourceId || row.version != expectedVersion) return SystemBatchResult.AssertionFailed("断言失败")
            val updated = row.copy(snapshot = snapshot, dirty = false, version = row.version + 1)
            rows[rawContactId] = updated
            return SystemBatchResult.Success(rawContactId, updated.version)
        }

        override fun mirrorDeleteWithVersionAssert(
            accountType: String,
            accountName: String,
            rawContactId: Long,
            sourceId: String,
            expectedVersion: Int,
        ): SystemBatchResult {
            deleteCalls++
            val row = rows[rawContactId] ?: return SystemBatchResult.AssertionFailed("缺失")
            if (row.sourceId != sourceId || row.version != expectedVersion) return SystemBatchResult.AssertionFailed("断言失败")
            rows.remove(rawContactId)
            return SystemBatchResult.Success(rawContactId, expectedVersion + 1)
        }
    }

    @Before
    fun setUp() {
        db = TestJdbcSqlDatabase().also { SchemaMigrator.migrate(it) }
        accounts = AccountRepository(db)
        accounts.upsert(Account(Account.SINGLE_ACCOUNT_ID, "https://dav.example.test/", "user", "user", null, null, 1L, 1L, accountGeneration = 1))
        addressBooks = AddressBookRepository(db)
        ab = addressBooks.upsert(
            AddressBookRecord("ab1", Account.SINGLE_ACCOUNT_ID, "/dav/contacts/", "个人", false, false, true, "c1", "t1", true, 0, 1L),
        )
        outbox = ContactOutboxRepository(db)
        contacts = ContactRepository(db, outbox = outbox)
        links = SystemContactLinkRepository(db)
        pendingOps = ContactPendingSystemOpRepository(db)
        store = FakeSystemContactsStore()
        var seq = 0
        bridge = SystemContactsBridge(
            db = db,
            store = store,
            accounts = accounts,
            addressBooks = addressBooks,
            contacts = contacts,
            outbox = outbox,
            links = links,
            pendingOps = pendingOps,
            clock = { 1_700_000_000_000L },
            ids = { "uid-${++seq}" },
        )
    }

    private fun vcard(
        uid: String,
        fn: String,
        phones: List<String> = emptyList(),
        org: String? = null,
        note: String? = null,
    ): String = buildString {
        append("BEGIN:VCARD\r\nVERSION:3.0\r\nUID:$uid\r\nFN:$fn\r\n")
        phones.forEach { append("TEL;TYPE=CELL:$it\r\n") }
        if (org != null) append("ORG:$org\r\n")
        if (note != null) append("NOTE:$note\r\n")
        append("END:VCARD\r\n")
    }

    @Test
    fun systemDeletePhoneAAndRemoteAddPhoneCMergesCleanlyAndPromotesBaseline() {
        val baseV = vcard("u1", "张三", phones = listOf("111"))
        val remoteV = vcard("u1", "张三", phones = listOf("111", "333"))
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u1", "/dav/contacts/u1.vcf", "e1", remoteV, VcardEditor.contentFingerprint(remoteV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact

        links.upsert(SystemContactLinkRecord(contact.id, 1, 10L, "u1", 1, baseSnap.toJson(), baseV, "e1", 1L))
        // 系统删了 111
        val sysSnap = baseSnap.copy(phones = emptyList())
        store.rows[10L] = SystemRawContact(10L, "u1", version = 2, dirty = true, deleted = false, snapshot = sysSnap)

        val rep = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, rep.intakedUpdated)
        assertTrue(rep.deferredPushIds.isEmpty())
        assertNull(pendingOps.get(contact.id))
        val after = contacts.get(contact.id)!!
        val afterSnap = ContactThreeWayMerger.snapshotFromVcard(after.vcardData)!!
        assertEquals(listOf("333"), afterSnap.phones.map { it.value })
        val newLink = links.getByContactId(contact.id)!!
        assertEquals(3, newLink.lastSystemVersion)
    }

    @Test
    fun failedAckDirtyPreservesOldBaselineAndBlocksStaleOutboxPush() {
        val baseV = vcard("u2", "李四", phones = listOf("100"))
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u2", "/dav/contacts/u2.vcf", "e1", baseV, VcardEditor.contentFingerprint(baseV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 20L, "u2", 1, baseSnap.toJson(), baseV, "e1", 1L))

        val sysSnap = baseSnap.copy(note = "系统备注")
        store.rows[20L] = SystemRawContact(20L, "u2", version = 2, dirty = true, deleted = false, snapshot = sysSnap)
        store.forceAckDirtyFail = true

        val rep = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, rep.conflicts)
        // 旧基线未被提前覆盖
        assertEquals(baseSnap.toJson(), links.getByContactId(contact.id)!!.lastAlignedSystemSnapshotJson)
        // 挂起 ACK_DIRTY 必须阻止过期 Outbox 推送
        assertTrue(contact.id in rep.deferredPushIds)
        assertEquals(PendingSystemOpKind.ACK_DIRTY, pendingOps.get(contact.id)!!.opKind)
    }

    @Test
    fun recoverPendingTombstoneSettlesWithoutBlankBaseline() {
        val baseV = vcard("u3", "王五")
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u3", "/dav/contacts/u3.vcf", "e1", baseV, VcardEditor.contentFingerprint(baseV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 30L, "u3", 1, baseSnap.toJson(), baseV, "e1", 1L))
        pendingOps.upsert(
            ContactPendingSystemOpRecord(
                contact.id, 1, PendingSystemOpKind.ACK_DELETE, 30L, "u3", 2, null,
                baseSnap.toJson(), null, null, null, 1L, 1L,
            ),
        )
        // 系统端行已经消失（上一轮 applyBatch 实际已生效但崩溃）
        val rep = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, rep.recoveredPending)
        assertNull(pendingOps.get(contact.id))
        assertNull("墓碑结算严禁写空基线", links.getByContactId(contact.id))
    }

    @Test
    fun mirrorCreateAssertsSourceIdAbsentAndDoesNotDuplicate() {
        val v = vcard("u4", "赵六", phones = listOf("666"))
        val snap = ContactThreeWayMerger.snapshotFromVcard(v)!!
        contacts.upsertFromRemote(ab.id, "u4", "/dav/contacts/u4.vcf", "e1", v, VcardEditor.contentFingerprint(v))

        // 预置一个同 SOURCE_ID 的行，模拟导入/重复碰撞
        store.rows[40L] = SystemRawContact(40L, "u4", version = 1, dirty = false, deleted = false, snapshot = snap)
        val rep = bridge.mirrorToSystem(accountType, accountName)
        assertEquals(0, rep.mirroredCreated)
        assertEquals(1, rep.conflicts)
        assertEquals(1, store.rows.size)
    }

    @Test
    fun accountReboundIncrementsGenerationWithoutCreatingRemoteDelete() {
        val v = vcard("u5", "钱七")
        val snap = ContactThreeWayMerger.snapshotFromVcard(v)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u5", "/dav/contacts/u5.vcf", "e1", v, VcardEditor.contentFingerprint(v)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 50L, "u5", 1, snap.toJson(), v, "e1", 1L))

        val newGen = bridge.handleAccountRebound()
        assertEquals(2, newGen)
        assertEquals(2, accounts.get()!!.accountGeneration)
        assertNull(links.getByContactId(contact.id))
        assertNull("账户重绑绝不得生成远端 DELETE", outbox.get(contact.id))
        assertNotNull(contacts.get(contact.id))
    }

    @Test
    fun systemDeleteOnModifiedLocalRecordsSystemConflictInsteadOfDeleting() {
        val v = vcard("u6", "孙八")
        val snap = ContactThreeWayMerger.snapshotFromVcard(v)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u6", "/dav/contacts/u6.vcf", "e1", v, VcardEditor.contentFingerprint(v)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 60L, "u6", 1, snap.toJson(), v, "e1", 1L))
        contacts.updateLocal(contact.id, vcard("u6", "孙八-本地改"), ContactFields(displayName = "孙八-本地改"))

        store.rows[60L] = SystemRawContact(60L, "u6", version = 2, dirty = true, deleted = true, snapshot = snap)
        val rep = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, rep.conflicts)
        val after = contacts.get(contact.id)!!
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, after.syncStatus)
        assertNotNull(after.systemConflictSnapshotJson)
    }

    @Test
    fun duplicateSourceIdInAccountIsIsolated() {
        val snap = SystemContactSnapshot(displayName = "重复", phones = listOf(SnapshotLabeledItem(value = "123")))
        store.rows[70L] = SystemRawContact(70L, "dup-src", version = 1, dirty = true, deleted = false, snapshot = snap)
        store.rows[71L] = SystemRawContact(71L, "dup-src", version = 1, dirty = true, deleted = false, snapshot = snap)
        val rep = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(2, rep.conflicts)
        assertTrue(rep.errors.any { it.contains("dup-src") })
    }

    @Test
    fun p1_3_revertAfterFailedAckDirtyRollsBackUnconfirmedMergeAndDoesNotPushStaleB() {
        val baseV = vcard("u-rev", "原名", note = "A")
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-rev", "/dav/contacts/u-rev.vcf", "e1", baseV, VcardEditor.contentFingerprint(baseV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 80L, "u-rev", 1, baseSnap.toJson(), baseV, "e1", 1L))

        // 第一轮：系统把备注 A->B，但 ACK_DIRTY 断言失败
        store.rows[80L] = SystemRawContact(80L, "u-rev", version = 2, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "B"))
        store.forceAckDirtyFail = true
        val r1 = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, r1.conflicts)
        assertTrue(contact.id in r1.deferredPushIds)

        // 用户随后在系统端撤销回 A（version=3）
        store.forceAckDirtyFail = false
        store.rows[80L] = SystemRawContact(80L, "u-rev", version = 3, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "A"))

        // 第二轮：恢复发现 version 变化 → 回滚未确认 B 回 A，清除过期 Outbox，绝不推送 B！
        val r2 = bridge.recoverAndIntake(accountType, accountName)
        assertNull(pendingOps.get(contact.id))
        assertNull("撤销后不得保留推送 B 的过期 Outbox", outbox.get(contact.id))
        val after = contacts.get(contact.id)!!
        assertEquals(ResourceSyncStatus.CLEAN, after.syncStatus)
        assertEquals("A", ContactThreeWayMerger.snapshotFromVcard(after.vcardData)!!.note)
        assertTrue(r2.deferredPushIds.isEmpty())
    }

    @Test
    fun p1_4_ackDirtyPromotesActualSystemSnapshotSoPhase4MirrorsRemoteAdditionC() {
        val baseV = vcard("u-p14", "张三", phones = listOf("111"))
        val remoteV = vcard("u-p14", "张三", phones = listOf("111", "333"))
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-p14", "/dav/contacts/u-p14.vcf", "e1", remoteV, VcardEditor.contentFingerprint(remoteV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 90L, "u-p14", 1, baseSnap.toJson(), baseV, "e1", 1L))

        // 系统删 111；远端有 [111, 333]
        store.rows[90L] = SystemRawContact(90L, "u-p14", version = 2, dirty = true, deleted = false, snapshot = baseSnap.copy(phones = emptyList()))
        bridge.recoverAndIntake(accountType, accountName)

        // ACK_DIRTY 晋升的是系统端真实快照（[]，不含 333）！
        val promotedSnap = SystemContactSnapshot.fromJson(links.getByContactId(contact.id)!!.lastAlignedSystemSnapshotJson)!!
        assertTrue("ACK_DIRTY 不得提前晋升尚未写入系统的 333", promotedSnap.phones.isEmpty())

        // 模拟阶段 2 推送 [333] 成功成为 CLEAN 后，阶段 4 必须把 333 镜像回系统
        val op = outbox.get(contact.id)!!
        contacts.settlePushSuccess(contact.id, op.generation, contacts.get(contact.id)!!.version, ab.id, "/dav/contacts/u-p14.vcf", "e2", VcardEditor.contentFingerprint(contacts.get(contact.id)!!.vcardData))
        val mirrorRep = bridge.mirrorToSystem(accountType, accountName)
        assertEquals(1, mirrorRep.mirroredUpdated)
        assertEquals(listOf("333"), store.rows[90L]!!.snapshot.phones.map { it.value })
    }

    @Test
    fun p1_5_mirrorCreateAssertionFailureClearsPendingWithoutAdoptingClone() {
        val v = vcard("u-clone", "原版", phones = listOf("666"))
        val cloneSnap = ContactThreeWayMerger.snapshotFromVcard(vcard("u-clone", "克隆行", phones = listOf("999")))!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-clone", "/dav/contacts/u-clone.vcf", "e1", v, VcardEditor.contentFingerprint(v)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact

        store.rows[95L] = SystemRawContact(95L, "u-clone", version = 1, dirty = false, deleted = false, snapshot = cloneSnap)
        val mirrorRep = bridge.mirrorToSystem(accountType, accountName)
        assertEquals(1, mirrorRep.conflicts)
        assertNull("断言失败的 MIRROR_CREATE 必须清除 pending", pendingOps.get(contact.id))
        assertNull("绝不能把克隆行误绑为联系人基线", links.getByContactId(contact.id))
    }

    @Test
    fun p1_1_reconcileAccountDecisions() {
        // 1. 首次安装：无账户、无映射 → 不递增
        assertEquals(
            false,
            ContactsAccountReconciler.shouldBumpGeneration(
                hadExactAccount = false,
                removedStaleAccount = false,
                boundInstanceGeneration = null,
                currentDbGeneration = 0,
                hasExistingMappings = false,
            ),
        )
        // 2. 冷启动：账户已存在、calw_gen 与 DB 代次一致 → 绝不误清映射
        assertEquals(
            false,
            ContactsAccountReconciler.shouldBumpGeneration(
                hadExactAccount = true,
                removedStaleAccount = false,
                boundInstanceGeneration = 2,
                currentDbGeneration = 2,
                hasExistingMappings = true,
            ),
        )
        // 3. 外部删除后同用户名重建：calw_gen 为 null 且有旧映射 → 必须递增
        assertEquals(
            true,
            ContactsAccountReconciler.shouldBumpGeneration(
                hadExactAccount = true,
                removedStaleAccount = false,
                boundInstanceGeneration = null,
                currentDbGeneration = 2,
                hasExistingMappings = true,
            ),
        )
        // 4. 切换用户名移除旧账户 → 必须递增
        assertEquals(
            true,
            ContactsAccountReconciler.shouldBumpGeneration(
                hadExactAccount = false,
                removedStaleAccount = true,
                boundInstanceGeneration = null,
                currentDbGeneration = 2,
                hasExistingMappings = false,
            ),
        )
        // 5. calw_gen 与 DB 代次不匹配 → 必须递增
        assertEquals(
            true,
            ContactsAccountReconciler.shouldBumpGeneration(
                hadExactAccount = true,
                removedStaleAccount = false,
                boundInstanceGeneration = 1,
                currentDbGeneration = 2,
                hasExistingMappings = false,
            ),
        )
    }

    @Test
    fun p1_3_rollbackPreservesPreExistingRemoteAdditions() {
        val baseV = vcard("u-rem", "张三", phones = listOf("111"), note = "A")
        val remoteV = vcard("u-rem", "张三", phones = listOf("111", "333"), note = "A")
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-rem", "/dav/contacts/u-rem.vcf", "e2", remoteV, VcardEditor.contentFingerprint(remoteV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 101L, "u-rem", 1, baseSnap.toJson(), baseV, "e1", 1L))

        // 第一轮：系统把 note A->B，但 ACK_DIRTY 断言失败
        store.rows[101L] = SystemRawContact(101L, "u-rem", version = 2, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "B"))
        store.forceAckDirtyFail = true
        val r1 = bridge.recoverAndIntake(accountType, accountName)
        assertEquals(1, r1.conflicts)

        // 用户撤销回 A（version=3）
        store.forceAckDirtyFail = false
        store.rows[101L] = SystemRawContact(101L, "u-rem", version = 3, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "A"))

        bridge.recoverAndIntake(accountType, accountName)
        assertNull(pendingOps.get(contact.id))
        assertNull(outbox.get(contact.id))
        val after = contacts.get(contact.id)!!
        assertEquals(ResourceSyncStatus.CLEAN, after.syncStatus)
        assertEquals("e2", after.etag)
        val afterSnap = ContactThreeWayMerger.snapshotFromVcard(after.vcardData)!!
        assertEquals("回滚绝不得抹掉摄入前已存在的远端号码 333", listOf("111", "333"), afterSnap.phones.map { it.value })
        assertEquals("A", afterSnap.note)
    }

    @Test
    fun p1_3_rollbackPreservesPreExistingLocalDirtyEdit() {
        val baseV = vcard("u-loc", "李四", phones = listOf("111"), note = "A")
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-loc", "/dav/contacts/u-loc.vcf", "e1", baseV, VcardEditor.contentFingerprint(baseV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 102L, "u-loc", 1, baseSnap.toJson(), baseV, "e1", 1L))

        // 摄入前本地已有未推修改：org = 本地公司
        val localV = vcard("u-loc", "李四", phones = listOf("111"), org = "本地公司", note = "A")
        contacts.updateLocal(contact.id, localV, ContactFields(displayName = "李四", org = "本地公司", note = "A"))
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, contacts.get(contact.id)!!.syncStatus)

        // 系统修改 note A->B，但 ACK_DIRTY 失败
        store.rows[102L] = SystemRawContact(102L, "u-loc", version = 2, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "B"))
        store.forceAckDirtyFail = true
        bridge.recoverAndIntake(accountType, accountName)

        // 系统撤销回 A（version=3）
        store.forceAckDirtyFail = false
        store.rows[102L] = SystemRawContact(102L, "u-loc", version = 3, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "A"))
        bridge.recoverAndIntake(accountType, accountName)

        assertNull(pendingOps.get(contact.id))
        val after = contacts.get(contact.id)!!
        assertEquals("回滚必须保留摄入前已有的 MODIFIED_LOCAL 状态", ResourceSyncStatus.MODIFIED_LOCAL, after.syncStatus)
        val afterSnap = ContactThreeWayMerger.snapshotFromVcard(after.vcardData)!!
        assertEquals("本地公司", afterSnap.org)
        assertEquals("A", afterSnap.note)
        val afterOutbox = outbox.get(contact.id)
        assertNotNull("回滚必须保留摄入前已有的 UPDATE Outbox", afterOutbox)
        assertEquals(ResourceOpKind.UPDATE, afterOutbox!!.opKind)
    }

    @Test
    fun p1_3_rollbackDoesNotClobberPostIntakeLocalEdit() {
        val baseV = vcard("u-post", "王五", note = "A")
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseV)!!
        val contact = (contacts.upsertFromRemote(ab.id, "u-post", "/dav/contacts/u-post.vcf", "e1", baseV, VcardEditor.contentFingerprint(baseV)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        links.upsert(SystemContactLinkRecord(contact.id, 1, 103L, "u-post", 1, baseSnap.toJson(), baseV, "e1", 1L))

        // 系统修改 note A->B，ACK_DIRTY 失败
        store.rows[103L] = SystemRawContact(103L, "u-post", version = 2, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "B"))
        store.forceAckDirtyFail = true
        bridge.recoverAndIntake(accountType, accountName)

        // 用户随后在 App 内继续编辑 org = App新公司（version 递增）
        contacts.updateLocal(
            contact.id,
            vcard("u-post", "王五", org = "App新公司", note = "B"),
            ContactFields(displayName = "王五", org = "App新公司", note = "B"),
        )

        // 系统撤销回 A（version=3）→ 恢复不得覆盖用户在 App 内的新编辑
        store.forceAckDirtyFail = false
        store.rows[103L] = SystemRawContact(103L, "u-post", version = 3, dirty = true, deleted = false, snapshot = baseSnap.copy(note = "A"))
        bridge.recoverAndIntake(accountType, accountName)

        val finalContact = contacts.get(contact.id)!!
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, finalContact.syncStatus)
        assertEquals("App新公司", ContactThreeWayMerger.snapshotFromVcard(finalContact.vcardData)!!.org)
        assertNotNull(outbox.get(contact.id))
    }

    @Test
    fun p1_3_rollbackRestoresVcardVersion40() {
        val v4 = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:u-v4\r\nFN:四版\r\nNOTE:A\r\nEND:VCARD\r\n"
        val inserted = (
            contacts.upsertFromRemote(
                addressbookId = ab.id,
                uid = "u-v4",
                remoteHref = "/dav/contacts/u-v4.vcf",
                etag = "e1",
                vcardData = v4,
                contentFp = VcardEditor.contentFingerprint(v4),
                vcardVersion = "4.0",
            ) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted
            ).contact
        assertEquals("4.0", inserted.vcardVersion)
        // 模拟一次写入默认降为 3.0 后，回滚必须将 vcard_version 精确恢复为 4.0
        val updated = contacts.updateLocal(
            id = inserted.id,
            vcardData = vcard("u-v4", "四版", note = "B"),
            fields = ContactFields(displayName = "四版", note = "B"),
            vcardVersion = "3.0",
        )
        assertEquals("3.0", updated.vcardVersion)
        val gen = outbox.get(inserted.id)!!.generation
        val ok = contacts.rollbackUnconfirmedSystemEdit(
            id = inserted.id,
            expectedGeneration = gen,
            restoredVcard = v4,
            restoredFields = ContactFields(displayName = "四版", note = "A"),
            restoredEtag = "e1",
            restoredStatus = ResourceSyncStatus.CLEAN,
            restoredOutbox = null,
            expectedVersion = updated.version,
            restoredVcardVersion = "4.0",
        )
        assertTrue(ok)
        val after = contacts.get(inserted.id)!!
        assertEquals("回滚必须恢复原 vcard_version=4.0", "4.0", after.vcardVersion)
        assertEquals(v4, after.vcardData)
        assertEquals(ResourceSyncStatus.CLEAN, after.syncStatus)
        assertNull(outbox.get(inserted.id))
    }
}

private class TestJdbcSqlDatabase : SqlDatabase {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val lock = ReentrantLock()
    private val tx = Tx()
    private var depth = 0

    init {
        conn.autoCommit = true
        conn.createStatement().use { it.execute("PRAGMA foreign_keys=ON") }
    }

    override fun userVersion(): Int = transaction { t -> t.query("PRAGMA user_version") { it.long(0).toInt() }.first() }

    override fun <T> transaction(block: (SqlTx) -> T): T {
        lock.lock()
        try {
            if (depth > 0) {
                val sp = "sp_$depth"
                conn.createStatement().use { it.execute("SAVEPOINT $sp") }
                depth++
                try {
                    return block(tx).also { conn.createStatement().use { st -> st.execute("RELEASE SAVEPOINT $sp") } }
                } catch (e: Throwable) {
                    try {
                        conn.createStatement().use { it.execute("ROLLBACK TO SAVEPOINT $sp") }
                        conn.createStatement().use { it.execute("RELEASE SAVEPOINT $sp") }
                    } catch (s: SQLException) {
                        e.addSuppressed(s)
                    }
                    throw e
                } finally {
                    depth--
                }
            }
            conn.autoCommit = false
            depth = 1
            try {
                return block(tx).also { conn.commit() }
            } catch (e: Throwable) {
                try {
                    conn.rollback()
                } catch (s: SQLException) {
                    e.addSuppressed(s)
                }
                throw e
            } finally {
                depth = 0
                conn.autoCommit = true
            }
        } finally {
            lock.unlock()
        }
    }

    override fun close() = conn.close()

    private fun bind(st: PreparedStatement, args: Array<out Any?>) {
        args.forEachIndexed { i, arg ->
            when (arg) {
                null -> st.setObject(i + 1, null)
                is Long -> st.setLong(i + 1, arg)
                is Int -> st.setInt(i + 1, arg)
                is Boolean -> st.setInt(i + 1, if (arg) 1 else 0)
                is String -> st.setString(i + 1, arg)
                is ByteArray -> st.setBytes(i + 1, arg)
                else -> st.setObject(i + 1, arg)
            }
        }
    }

    private inner class Tx : SqlTx {
        private var lastChanges = 0L

        override fun exec(sql: String, vararg args: Any?) {
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                if (st.execute()) st.resultSet?.close() else lastChanges = st.updateCount.toLong()
            }
        }

        override fun execInsert(sql: String, vararg args: Any?): Long {
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                st.executeUpdate()
                lastChanges = st.updateCount.toLong()
            }
            conn.createStatement().use { st ->
                st.executeQuery("SELECT last_insert_rowid()").use { rs -> if (rs.next()) return rs.getLong(1) }
            }
            return 0L
        }

        override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
            conn.prepareStatement(sql).use { st ->
                bind(st, args)
                val out = ArrayList<T>()
                st.executeQuery().use { rs ->
                    val row = Row(rs)
                    while (rs.next()) out += map(row)
                }
                out
            }

        override fun changes(): Long = lastChanges
    }

    private class Row(private val rs: ResultSet) : SqlRow {
        override fun long(i: Int): Long = rs.getLong(i + 1)
        override fun string(i: Int): String = rs.getString(i + 1)
        override fun isNull(i: Int): Boolean = rs.getObject(i + 1) == null
        override fun double(i: Int): Double = rs.getDouble(i + 1)
    }
}
