package cn.vectory.calwidget.ui.contacts

import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.vcard.VcardEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsViewModelTest {

    @Test
    fun losslessEditPreservesPhotoXAbLabelAndUnknownProperties() {
        val original = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:uid-lossless-1\r\n")
            append("FN:张三\r\n")
            append("N:张;三;小;Dr.;Jr.\r\n")
            append("item1.TEL;TYPE=CELL,VOICE:+86 138-0013-8000\r\n")
            append("item1.X-ABLabel:私人手机\r\n")
            append("TEL;TYPE=WORK;X-CUSTOM=keep:010-88886666\r\n")
            append("EMAIL;TYPE=HOME,INTERNET:zhang@example.com\r\n")
            append("PHOTO;ENCODING=BASE64;TYPE=JPEG:/9j/4AAQSkZJRgABAQAAAQABAAD/\r\n")
            append(" 2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0a\r\n")
            append("X-WECHAT-ID:wx_zhangsan\r\n")
            append("REV:2026-01-01T00:00:00Z\r\n")
            append("END:VCARD\r\n")
        }

        val record = fakeContact(id = "c1", vcardData = original)
        val draft = buildDraftFromRecord(record, fakeAddressBook(readonly = false))
            .copy(
                displayName = "张三丰",
                familyName = "张",
                givenName = "三丰",
                org = "武当派",
            )

        val edited = applyDraftToVcard(original, draft, "2026-12-20T12:00:00Z").getOrThrow()

        // 保留 PHOTO（含原始折行）、item1.X-ABLabel、未知 X-* 属性以及未修改的 TEL/EMAIL 行
        assertTrue(edited.contains("PHOTO;ENCODING=BASE64;TYPE=JPEG:/9j/4AAQSkZJRgABAQAAAQABAAD/\r\n 2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0a\r\n"))
        assertTrue(edited.contains("item1.TEL;TYPE=CELL,VOICE:+86 138-0013-8000\r\n"))
        assertTrue(edited.contains("item1.X-ABLabel:私人手机\r\n"))
        assertTrue(edited.contains("TEL;TYPE=WORK;X-CUSTOM=keep:010-88886666\r\n"))
        assertTrue(edited.contains("EMAIL;TYPE=HOME,INTERNET:zhang@example.com\r\n"))
        assertTrue(edited.contains("X-WECHAT-ID:wx_zhangsan\r\n"))

        val parsed = VcardEditor.parse(edited)
        assertEquals("张三丰", parsed.displayName)
        assertEquals("张", parsed.structuredName?.family)
        assertEquals("三丰", parsed.structuredName?.given)
        // 保留 N 的 additional / prefix / suffix 槽位
        assertEquals("小", parsed.structuredName?.additional)
        assertEquals("Dr.", parsed.structuredName?.prefix)
        assertEquals("Jr.", parsed.structuredName?.suffix)
        assertEquals("武当派", parsed.org)
        assertEquals("2026-12-20T12:00:00Z", parsed.rev)
    }

    @Test
    fun losslessEditDoesNotRewriteUntouchedPhoneWithoutPrimaryType() {
        val original = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:uid-voice-only\r\n")
            append("FN:李四\r\n")
            append("TEL;PREF;TYPE=VOICE:13900001111\r\n")
            append("END:VCARD\r\n")
        }
        val record = fakeContact(id = "c-voice", vcardData = original)
        val draft = buildDraftFromRecord(record, fakeAddressBook(readonly = false))
            .copy(note = "仅改备注")

        val edited = applyDraftToVcard(original, draft, "2026-12-20T13:00:00Z").getOrThrow()
        assertTrue(edited.contains("TEL;PREF;TYPE=VOICE:13900001111\r\n"))
        assertEquals("仅改备注", VcardEditor.parse(edited).note)
    }

    @Test
    fun multiValueEditSupportsSurgicalUpdateRemoveAndAppend() {
        val original = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:uid-multi\r\n")
            append("FN:王五\r\n")
            append("item1.TEL;TYPE=CELL:+86 13800000001\r\n")
            append("item1.X-ABLabel:旧标签\r\n")
            append("TEL;TYPE=WORK;X-KEEP=1:010-12345678\r\n")
            append("END:VCARD\r\n")
        }
        val record = fakeContact(id = "c-multi", vcardData = original)
        val initialDraft = buildDraftFromRecord(record, fakeAddressBook(readonly = false))
        assertEquals(2, initialDraft.phones.size)

        // 删除第一条（带 item1.X-ABLabel），修改第二条号码，新增第三条
        val modified = initialDraft.copy(
            phones = listOf(
                initialDraft.phones[1].copy(value = "010-87654321"),
                ContactMultiValueDraft(id = 999L, originalPropIndex = null, value = "13700009999", type = "HOME"),
            ),
        )

        val edited = applyDraftToVcard(original, modified, "2026-12-20T14:00:00Z").getOrThrow()
        assertFalse(edited.contains("13800000001"))
        assertFalse(edited.contains("旧标签"))
        assertTrue(edited.contains("TEL;TYPE=WORK;X-KEEP=1:010-87654321\r\n"))

        val parsed = VcardEditor.parse(edited)
        assertEquals(2, parsed.phones.size)
        assertEquals("010-87654321", parsed.phones[0].value)
        assertEquals("13700009999", parsed.phones[1].value)
        assertTrue(parsed.phones[1].types.contains("HOME"))
    }

    @Test
    fun createVcardFromDraftAndRoundTripContactFields() {
        val draft = ContactEditorDraft(
            isNew = true,
            addressbookId = "ab-1",
            displayName = "",
            familyName = "陈",
            givenName = "六",
            org = "测试公司",
            title = "工程师",
            bday = "1995-08-15",
            note = "第一行\n第二行",
            phones = listOf(ContactMultiValueDraft(id = 1L, value = "13800138000", type = "CELL")),
            emails = listOf(ContactMultiValueDraft(id = 2L, value = "chen@example.com", type = "WORK")),
        )
        assertNull(validateContactDraft(draft))

        val vcard = createVcardFromDraft("uid-new-1", draft, "2026-12-20T15:00:00Z")
        val parsed = VcardEditor.parse(vcard)
        assertNull(parsed.quarantineReason)
        assertEquals("3.0", parsed.version)
        assertEquals("uid-new-1", parsed.uid)
        assertEquals("陈六", parsed.displayName)
        assertEquals("1995-08-15", parsed.bday)
        assertEquals("第一行\n第二行", parsed.note)
        assertTrue(vcard.contains("BDAY;VALUE=DATE:1995-08-15"))

        val fields = parsedVcardToContactFields(parsed)
        assertEquals("陈六", fields.displayName)
        assertEquals("13800138000", decodeLabeledJson(fields.phonesJson).single().value)
        assertEquals("chen@example.com", decodeLabeledJson(fields.emailsJson).single().value)
    }

    @Test
    fun dialSmsAndMailtoUriFormatting() {
        assertEquals("tel:+8613800138000", buildDialUriString("+86 138-0013-8000"))
        assertEquals("tel:*100%23", buildDialUriString("*100#"))
        assertNull(buildDialUriString("   -()  "))

        assertEquals("smsto:+8613800138000", buildSmsUriString("+86 (138) 0013-8000"))
        assertEquals("smsto:10086%231", buildSmsUriString("10086#1"))
        assertNull(buildSmsUriString(""))

        assertEquals("mailto:user+tag@example.com".replace("+", "%2B"), buildMailtoUriString(" user+tag@example.com "))
        assertNull(buildMailtoUriString("   "))
    }

    @Test
    fun displayNameFallbackOrder() {
        assertEquals("张三", resolveContactDisplayName("张三", "13800138000", "a@b.com"))
        assertEquals("13800138000", resolveContactDisplayName("  ", "13800138000", "a@b.com"))
        assertEquals("a@b.com", resolveContactDisplayName("", null, "a@b.com"))
        assertEquals("(无姓名)", resolveContactDisplayName(null, "", "  "))
        assertEquals("?", resolveAvatarInitial("(无姓名)"))
        assertEquals("A", resolveAvatarInitial("alice"))
    }

    @Test
    fun searchFilteringMatchesNamePhoneEmailOrgTitleAndNote() {
        val items = listOf(
            ContactListItem(
                id = "1",
                addressbookId = "ab",
                addressBookName = "默认",
                displayName = "张三",
                avatarInitial = "张",
                subtitle = "星辰科技 · 产品经理 · 13800138000",
                primaryPhone = "13800138000",
                primaryEmail = "zhang@star.cn",
                org = "星辰科技",
                title = "产品经理",
                note = "华东客户",
                isQuarantined = false,
                quarantineReason = null,
                isConflict = false,
                addressBookReadonly = false,
            ),
            ContactListItem(
                id = "2",
                addressbookId = "ab",
                addressBookName = "默认",
                displayName = "Alice Wang",
                avatarInitial = "A",
                subtitle = "Acme · 13911112222",
                primaryPhone = "13911112222",
                primaryEmail = "alice@acme.org",
                org = "Acme",
                title = "Design Lead",
                note = null,
                isQuarantined = true,
                quarantineReason = "UNSUPPORTED_VCARD_VERSION:4.0",
                isConflict = false,
                addressBookReadonly = false,
            ),
        )

        assertEquals(2, filterContacts(items, "  ").size)
        assertEquals(listOf("1"), filterContacts(items, "13800").map { it.id })
        assertEquals(listOf("1"), filterContacts(items, "华东").map { it.id })
        assertEquals(listOf("1"), filterContacts(items, "星辰").map { it.id })
        assertEquals(listOf("2"), filterContacts(items, "ALICE@ACME").map { it.id })
        assertEquals(listOf("2"), filterContacts(items, "design").map { it.id })
        assertTrue(filterContacts(items, "不存在").isEmpty())
        assertEquals("隔离", items[1].badgeText)
    }

    private fun item(id: String, displayName: String, sortKey: String = displayName, rawDisplayName: String? = null) = ContactListItem(
        id = id,
        addressbookId = "ab",
        addressBookName = "默认",
        displayName = displayName,
        avatarInitial = displayName.take(1),
        subtitle = "",
        primaryPhone = null,
        primaryEmail = null,
        org = null,
        title = null,
        note = null,
        isQuarantined = false,
        quarantineReason = null,
        isConflict = false,
        addressBookReadonly = false,
        sortKey = sortKey,
        rawDisplayName = rawDisplayName,
    )

    @Test
    fun searchMatchesBothRawFnAndReorderedDisplayName() {
        // 「姓在前」显示：标题按 N 的 family/given 重排为 "Smith John"，原始 FN "John Q. Smith" 仍须可搜
        val presentation = contactPresentation(
            settings = AppSettings(contactNameOrder = ContactNameOrder.FAMILY_FIRST),
            fn = "John Q. Smith",
            family = "Smith",
            given = "John",
            phone = null,
            email = null,
        )
        assertEquals("Smith John", presentation.title)
        val row = item("1", displayName = presentation.title, sortKey = presentation.sortKey, rawDisplayName = "John Q. Smith")
        assertEquals(listOf("1"), filterContacts(listOf(row), "Q.").map { it.id })
        assertEquals(listOf("1"), filterContacts(listOf(row), "john q").map { it.id })
        assertEquals(listOf("1"), filterContacts(listOf(row), "Smith John").map { it.id })
        assertEquals(listOf("1"), filterContacts(listOf(row), "smith").map { it.id })
        assertTrue(filterContacts(listOf(row), "Bob").isEmpty())
    }

    @Test
    fun unicodeSortTiesFallBackToIdRegardlessOfInputOrder() {
        // NFC 与 NFD 的 "é" 在 lowercase 后仍不同；这里用完全相同的键制造并列，顺序只由 ID 决定
        val a = item("c-2", displayName = "Zoé", sortKey = "zoé")
        val b = item("c-10", displayName = "Zoe\u0301", sortKey = "zoé")
        val c = item("c-1", displayName = "Zoé", sortKey = "zoé")
        val forward = listOf(a, b, c).sortedWith(contactListOrder()).map { it.id }
        val backward = listOf(c, b, a).sortedWith(contactListOrder()).map { it.id }
        assertEquals(listOf("c-1", "c-10", "c-2"), forward)
        assertEquals(forward, backward)
        // 无姓名者始终垫底
        val empty = item("c-0", displayName = EMPTY_CONTACT_NAME, sortKey = "")
        assertEquals(listOf("c-1", "c-10", "c-2", "c-0"), listOf(empty, a, b, c).sortedWith(contactListOrder()).map { it.id })
    }

    @Test
    fun quarantineGuardRejectsVcard4AndMissingUid() {
        val vcard4 = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:u4\r\nFN:四版联系人\r\nEND:VCARD\r\n"
        val quarantinedRecord = fakeContact(
            id = "q1",
            vcardData = vcard4,
            vcardVersion = "4.0",
            quarantineReason = "UNSUPPORTED_VCARD_VERSION:4.0",
        )

        val detail = quarantinedRecord.toDetailData(fakeAddressBook(readonly = false))
        assertTrue(detail.isQuarantined)
        assertFalse(detail.canEdit)
        assertTrue(describeQuarantineReason(detail.quarantineReason).contains("vCard 4.0"))

        val draft = buildDraftFromRecord(quarantinedRecord, fakeAddressBook(readonly = false))
        assertTrue(draft.isQuarantined)
        assertNotNull(validateContactDraft(draft))
        assertTrue(applyDraftToVcard(vcard4, draft, "2026-12-20T16:00:00Z").isFailure)

        assertTrue(describeQuarantineReason("MISSING_UID").contains("UID"))
    }

    @Test
    fun readonlyAddressBookDisablesEditingAndValidationRejectsSave() {
        val vcard = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:u-ro\r\nFN:只读\r\nEND:VCARD\r\n"
        val record = fakeContact(id = "r1", vcardData = vcard)
        val detail = record.toDetailData(fakeAddressBook(readonly = true))
        assertFalse(detail.canEdit)

        val draft = buildDraftFromRecord(record, fakeAddressBook(readonly = true))
        assertNotNull(validateContactDraft(draft))
    }

    @Test
    fun conflictContactShowsConflictBadgeAndAllowsCheck() {
        val vcard = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:u-cf\r\nFN:冲突联系人\r\nEND:VCARD\r\n"
        val record = fakeContact(id = "cf1", vcardData = vcard, syncStatus = ResourceSyncStatus.CONFLICT)
        val item = record.toListItem(fakeAddressBook(readonly = false))
        assertTrue(item.isConflict)
        assertEquals("冲突", item.badgeText)
    }

    @Test
    fun bdayValidationRejectsMalformedDates() {
        val invalid = ContactEditorDraft(
            isNew = true,
            addressbookId = "ab-1",
            displayName = "测试",
            bday = "1995/08/15",
        )
        assertNotNull(validateContactDraft(invalid))
        assertNull(validateContactDraft(invalid.copy(bday = "1995-08-15")))
        assertNull(validateContactDraft(invalid.copy(bday = "19950815")))
        assertNull(validateContactDraft(invalid.copy(bday = "")))
    }

    private fun fakeAddressBook(readonly: Boolean): AddressBookRecord = AddressBookRecord(
        id = "ab-1",
        accountId = "acc-1",
        remoteUrl = "https://example.invalid/user/contacts/",
        displayName = "默认通讯录",
        isLocalReadonly = false,
        remoteReadonly = readonly,
        supportsSyncToken = true,
        ctag = "c1",
        syncToken = "t1",
        initialized = true,
        sortOrder = 0,
        updatedAtMs = 0L,
    )

    private fun fakeContact(
        id: String,
        vcardData: String,
        vcardVersion: String = "3.0",
        quarantineReason: String? = null,
        syncStatus: ResourceSyncStatus = ResourceSyncStatus.CLEAN,
    ): ContactRecord = ContactRecord(
        id = id,
        addressbookId = "ab-1",
        uid = "uid-$id",
        remoteHref = "/user/contacts/$id.vcf",
        etag = "\"e1\"",
        version = 1,
        vcardData = vcardData,
        vcardVersion = vcardVersion,
        quarantineReason = quarantineReason,
        displayName = "",
        structuredName = null,
        phonesJson = null,
        emailsJson = null,
        org = null,
        title = null,
        bday = null,
        note = null,
        syncStatus = syncStatus,
        conflictRemoteVcard = null,
        conflictRemoteEtag = null,
        conflictRemoteHref = null,
        conflictRemoteDeleted = false,
        systemConflictSnapshotJson = null,
        systemConflictVersion = null,
        lastError = null,
        deletedAtMs = null,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )
}
