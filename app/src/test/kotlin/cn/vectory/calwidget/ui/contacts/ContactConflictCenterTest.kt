package cn.vectory.calwidget.ui.contacts

import cn.vectory.calwidget.core.domain.ContactThreeWayMerger
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.domain.SystemContactSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactConflictCenterTest {

    @Test
    fun nonConflictRecordIsNotAConflictItem() {
        val record = fakeRecord(syncStatus = ResourceSyncStatus.CLEAN)
        assertNull(record.toConflictItem(links = null))
        assertNull(record.toConflictItem(links = null))
    }

    @Test
    fun serverConflictDescribesRemoteAndLocalSides() {
        val record = fakeRecord(
            syncStatus = ResourceSyncStatus.CONFLICT,
            remoteVcard = VCARD_REMOTE,
        )
        val item = record.toConflictItem(links = null)!!
        assertTrue(item.serverConflict)
        assertTrue(item.remoteAvailable)
        assertEquals("服务器版本", item.remoteLabel)
        assertTrue(item.remoteSummary!!.contains("电话 13900139000"))
        assertTrue(item.localSummary.contains("电话 13800138000"))
        assertEquals("张三", item.displayName)
    }

    @Test
    fun serverConflictWithRemoteDeletedReportsDeleted() {
        val record = fakeRecord(
            syncStatus = ResourceSyncStatus.CONFLICT,
            remoteVcard = null,
            remoteDeleted = true,
        )
        val item = record.toConflictItem(links = null)!!
        assertTrue(item.remoteDeleted)
        assertNull(item.remoteSummary)
    }

    @Test
    fun systemConflictWithoutLinkFallsBackToServerOnlySemantics() {
        val record = fakeRecord(
            syncStatus = ResourceSyncStatus.MODIFIED_LOCAL,
            systemSnapshot = SystemContactSnapshot.fromJson(SNAPSHOT_JSON),
        )
        val item = record.toConflictItem(links = null)!!
        assertFalse(item.serverConflict)
        assertFalse(item.remoteAvailable)
        assertNull(item.remoteSummary)
        assertEquals("系统联系人版本", item.remoteLabel)
    }

    @Test
    fun brokenSystemSnapshotIsIgnored() {
        val record = fakeRecord(
            syncStatus = ResourceSyncStatus.MODIFIED_LOCAL,
            systemSnapshot = SystemContactSnapshot.fromJson("not-json"),
        )
        assertNull(record.toConflictItem(links = null))
    }

    @Test
    fun describeContactSideListsOrgTitlePhonesEmailsAndNote() {
        val parsed = cn.vectory.calwidget.core.vcard.VcardEditor.parse(VCARD_LOCAL)
        val summary = describeContactSide(parsed)
        assertEquals(listOf("vectory · 工程师", "电话 13800138000", "邮箱 zhangsan@example.com", "备注 备注内容"), summary.split("\n"))
    }

    @Test
    fun describeContactSideFallsBackToPlaceholder() {
        val parsed = cn.vectory.calwidget.core.vcard.VcardEditor.parse(
            "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:u\r\nFN:无名\r\nEND:VCARD\r\n",
        )
        assertEquals("（无电话、邮箱等信息）", describeContactSide(parsed))
    }

    @Test
    fun systemSnapshotRebuildKeepsBaselinePhoneTypes() {
        val base = VCARD_LOCAL
        val snapshot = ContactThreeWayMerger.snapshotFromVcard(base)!!.let { s ->
            s.copy(phones = s.phones.map { it.copy(value = "13900139000") })
        }
        val rebuilt = ContactThreeWayMerger.applySnapshotToVcard(base, snapshot, "20261221T010000Z")
        val parsed = cn.vectory.calwidget.core.vcard.VcardEditor.parse(rebuilt)
        assertEquals(listOf("13900139000"), parsed.phones.map { it.value })
        // 重建时保留基线电话行的类型参数
        assertTrue(rebuilt.contains("TEL;TYPE=CELL:13900139000"))
    }

    private fun fakeRecord(
        syncStatus: ResourceSyncStatus,
        remoteVcard: String? = null,
        remoteDeleted: Boolean = false,
        systemSnapshot: SystemContactSnapshot? = null,
    ): ContactRecord = ContactRecord(
        id = "c-1",
        addressbookId = "ab-1",
        uid = "uid-1",
        remoteHref = "/user/contacts/c-1.vcf",
        etag = "\"e1\"",
        version = 2,
        vcardData = VCARD_LOCAL,
        vcardVersion = "3.0",
        quarantineReason = null,
        displayName = "张三",
        structuredName = null,
        phonesJson = null,
        emailsJson = null,
        org = null,
        title = null,
        bday = null,
        note = null,
        syncStatus = syncStatus,
        conflictRemoteVcard = remoteVcard,
        conflictRemoteEtag = if (remoteVcard != null) "\"e2\"" else null,
        conflictRemoteHref = if (remoteVcard != null) "/user/contacts/c-1.vcf" else null,
        conflictRemoteDeleted = remoteDeleted,
        systemConflictSnapshotJson = systemSnapshot?.toJson(),
        systemConflictVersion = systemSnapshot?.let { 3 },
        lastError = null,
        deletedAtMs = null,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private companion object {
        const val VCARD_LOCAL =
            "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:uid-1\r\nFN:张三\r\nTEL;TYPE=CELL:13800138000\r\n" +
                "EMAIL;TYPE=HOME:zhangsan@example.com\r\nORG;TYPE=WORK:vectory\r\nTITLE:工程师\r\nNOTE:备注内容\r\nEND:VCARD\r\n"
        const val VCARD_REMOTE =
            "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:uid-1\r\nFN:张三\r\nTEL;TYPE=CELL:13900139000\r\nEND:VCARD\r\n"
        const val SNAPSHOT_JSON =
            "{\"displayName\":\"张三\",\"phones\":[{\"value\":\"13900139000\",\"types\":[\"CELL\"]}]}"
    }
}
