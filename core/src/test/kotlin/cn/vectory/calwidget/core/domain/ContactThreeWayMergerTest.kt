package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.vcard.VcardDocument
import cn.vectory.calwidget.core.vcard.VcardEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactThreeWayMergerTest {

    private val revOld = "2026-12-01T00:00:00Z"
    private val revNew = "2026-12-20T12:34:56Z"

    @Test
    fun snapshotJsonRoundTripAndInvalidJson() {
        val original = SystemContactSnapshot(
            displayName = "张三",
            familyName = "张",
            givenName = "三",
            additionalName = "明",
            prefix = "Dr.",
            suffix = "Jr.",
            phones = listOf(
                SnapshotLabeledItem(
                    propIndex = 4,
                    group = "item1",
                    label = "直线",
                    types = listOf("CELL", "VOICE"),
                    isPref = true,
                    value = "13800000001",
                ),
            ),
            emails = listOf(
                SnapshotLabeledItem(
                    propIndex = 6,
                    types = listOf("WORK"),
                    value = "zhang@example.com",
                ),
            ),
            addresses = listOf(
                SnapshotAddressItem(
                    propIndex = 7,
                    group = "item2",
                    label = "总部",
                    types = listOf("WORK"),
                    poBox = "",
                    extended = "3层",
                    street = "中关村大街1号",
                    locality = "北京",
                    region = "北京",
                    postalCode = "100080",
                    country = "中国",
                ),
            ),
            org = "示例公司",
            title = "工程师",
            nickname = "小张",
            bday = "1990-05-20",
            note = "第一行\n第二行",
        )

        val json = original.toJson()
        val decoded = SystemContactSnapshot.fromJson(json)
        assertEquals(original, decoded)
        assertNull(SystemContactSnapshot.fromJson("{not-valid-json"))
        assertNull(SystemContactSnapshot.fromJson("[]"))
    }

    @Test
    fun snapshotFromVcardRejectsQuarantinedAndMissingUid() {
        val vcard40 = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:u-4\r\nFN:四零\r\nEND:VCARD\r\n"
        assertNull(ContactThreeWayMerger.snapshotFromVcard(vcard40))

        val missingUid = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:无UID\r\nEND:VCARD\r\n"
        assertNull(ContactThreeWayMerger.snapshotFromVcard(missingUid))

        val malformed = "BEGIN:VCARD\r\nVERSION:3.0\r\nBROKEN_LINE\r\nEND:VCARD\r\n"
        assertNull(ContactThreeWayMerger.snapshotFromVcard(malformed))
    }

    @Test
    fun systemDeletePhoneAAndRemoteAddPhoneC() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-1\r\n")
            append("FN:张三\r\n")
            append("TEL;TYPE=HOME,VOICE:13800000001\r\n")
            append("TEL;TYPE=WORK;X-KEEP=1:13800000002\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        assertEquals(2, baseSnap.phones.size)

        // 系统删除 A（13800000001），保留 B（13800000002）
        val systemSnap = baseSnap.copy(
            phones = listOf(baseSnap.phones[1]),
        )

        // 远端新增 C（13900000003）
        val remoteVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-1\r\n")
            append("FN:张三\r\n")
            append("TEL;TYPE=HOME,VOICE:13800000001\r\n")
            append("TEL;TYPE=WORK;X-KEEP=1:13800000002\r\n")
            append("TEL;TYPE=CELL:13900000003\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }

        val outcome = ContactThreeWayMerger.merge(
            baseSnapshot = baseSnap,
            baseVcard = baseVcard,
            systemSnapshot = systemSnap,
            remoteVcard = remoteVcard,
            isoUtcRev = revNew,
        )

        assertTrue("Expected Merged but got $outcome", outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        val phoneValues = merged.mergedSnapshot.phones.map { it.value }
        assertEquals(listOf("13800000002", "13900000003"), phoneValues)
        assertFalse(merged.mergedVcard.contains("13800000001"))
        // 未编辑行原样物理保留
        assertTrue(merged.mergedVcard.contains("TEL;TYPE=WORK;X-KEEP=1:13800000002\r\n"))
        assertTrue(merged.mergedVcard.contains("TEL;TYPE=CELL:13900000003\r\n"))
        assertTrue(merged.mergedVcard.contains("REV:$revNew\r\n"))
    }

    @Test
    fun systemDeletePhoneAAndRemoteInsertBeforeShiftsIndices() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-shift\r\n")
            append("FN:李四\r\n")
            append("TEL;TYPE=HOME:1110001\r\n")
            append("TEL;TYPE=WORK:2220002\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        val systemSnap = baseSnap.copy(phones = listOf(baseSnap.phones[1]))

        // 远端在开头插入了 NICKNAME 和新电话 C，导致 A/B 的 propIndex 均发生平移
        val remoteVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-shift\r\n")
            append("FN:李四\r\n")
            append("NICKNAME:小李\r\n")
            append("TEL;TYPE=CELL:3330003\r\n")
            append("TEL;TYPE=HOME:1110001\r\n")
            append("TEL;TYPE=WORK:2220002\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }

        val outcome = ContactThreeWayMerger.merge(
            baseSnapshot = baseSnap,
            baseVcard = baseVcard,
            systemSnapshot = systemSnap,
            remoteVcard = remoteVcard,
            isoUtcRev = revNew,
        )

        assertTrue(outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals(listOf("3330003", "2220002"), merged.mergedSnapshot.phones.map { it.value })
        assertEquals("小李", merged.mergedSnapshot.nickname)
        assertFalse(merged.mergedVcard.contains("1110001"))
    }

    @Test
    fun systemEditPhoneAndRemoteEditNotePreservesPhotoLabelAndCustomProps() {
        val photoLine = "PHOTO;ENCODING=b;TYPE=JPEG:/9j/4AAQSkZJRgABAQAAAQABAAD/\r\n 2wBDAAgGBgcGBQgHBwcJCQgK\r\n"
        val labelLine = "item1.X-ABLabel:私人专线\r\n"
        val customLine = "X-CUSTOM;META=abc:keep-me-verbatim\r\n"

        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-2\r\n")
            append("FN:王五\r\n")
            append("item1.TEL;TYPE=CELL,VOICE;X-FOO=bar:13800000010\r\n")
            append(labelLine)
            append(photoLine)
            append(customLine)
            append("NOTE:旧备注\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        // 系统仅修改电话号码值
        val systemSnap = baseSnap.copy(
            phones = listOf(baseSnap.phones.first().copy(value = "13800009999")),
        )

        // 远端仅修改备注
        val remoteVcard = baseVcard.replace("NOTE:旧备注\r\n", "NOTE:远端新备注\r\n")

        val outcome = ContactThreeWayMerger.merge(
            baseSnapshot = baseSnap,
            baseVcard = baseVcard,
            systemSnapshot = systemSnap,
            remoteVcard = remoteVcard,
            isoUtcRev = revNew,
        )

        assertTrue("Expected Merged but got $outcome", outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals(listOf("13800009999"), merged.mergedSnapshot.phones.map { it.value })
        assertEquals("私人专线", merged.mergedSnapshot.phones.first().label)
        assertEquals("远端新备注", merged.mergedSnapshot.note)

        // 物理行逐字保留
        assertTrue(merged.mergedVcard.contains(photoLine))
        assertTrue(merged.mergedVcard.contains(labelLine))
        assertTrue(merged.mergedVcard.contains(customLine))
        // 原电话属性组和未知参数完整保留
        assertTrue(merged.mergedVcard.contains("item1.TEL;TYPE=CELL,VOICE;X-FOO=bar:13800009999\r\n"))
        assertTrue(merged.mergedVcard.contains("REV:$revNew\r\n"))
    }

    @Test
    fun bothSidesModifySameFieldDifferentlyReturnsConflict() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-3\r\n")
            append("FN:赵六\r\n")
            append("N:赵;六;;;\r\n")
            append("TEL;TYPE=CELL:13800000001\r\n")
            append("NOTE:base-note\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        // 单值字段冲突（NOTE）
        val sysNote = baseSnap.copy(note = "sys-note")
        val remNote = baseVcard.replace("NOTE:base-note", "NOTE:remote-note")
        val noteOutcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysNote, remNote, revNew)
        assertTrue(noteOutcome is ContactMergeOutcome.Conflict)
        val noteConflict = noteOutcome as ContactMergeOutcome.Conflict
        assertTrue(noteConflict.reason.contains("CONFLICT_NOTE"))
        assertEquals("sys-note", noteConflict.systemSnapshot.note)
        assertEquals("remote-note", noteConflict.remoteSnapshot.note)

        // 多值字段同条号码冲突
        val sysPhone = baseSnap.copy(phones = listOf(baseSnap.phones[0].copy(value = "13800001111")))
        val remPhone = baseVcard.replace("13800000001", "13800002222")
        val phoneOutcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysPhone, remPhone, revNew)
        assertTrue(phoneOutcome is ContactMergeOutcome.Conflict)
        assertTrue((phoneOutcome as ContactMergeOutcome.Conflict).reason.contains("CONFLICT_PHONE_MODIFY_MODIFY"))
    }

    @Test
    fun oneDeletesAndOtherModifiesSamePhoneReturnsConflict() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-4\r\n")
            append("FN:孙七\r\n")
            append("TEL;TYPE=CELL:13800000001\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        // 系统删 A + 远端改 A
        val sysDeleted = baseSnap.copy(phones = emptyList())
        val remModified = baseVcard.replace("13800000001", "13800009999")
        val out1 = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysDeleted, remModified, revNew)
        assertTrue(out1 is ContactMergeOutcome.Conflict)
        assertTrue((out1 as ContactMergeOutcome.Conflict).reason.contains("CONFLICT_PHONE_DELETE_MODIFY"))

        // 系统改 A + 远端删 A
        val sysModified = baseSnap.copy(phones = listOf(baseSnap.phones[0].copy(value = "13800008888")))
        val remDeleted = baseVcard.replace("TEL;TYPE=CELL:13800000001\r\n", "")
        val out2 = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysModified, remDeleted, revNew)
        assertTrue(out2 is ContactMergeOutcome.Conflict)
        assertTrue((out2 as ContactMergeOutcome.Conflict).reason.contains("CONFLICT_PHONE_MODIFY_DELETE"))
    }

    @Test
    fun neitherSideChangedReturnsNoChangeWithoutTouchingRev() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-5\r\n")
            append("FN:周八\r\n")
            append("TEL;TYPE=CELL:13800000005\r\n")
            append("PHOTO;ENCODING=b:AAAA\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        val outcome = ContactThreeWayMerger.merge(
            baseSnapshot = baseSnap,
            baseVcard = baseVcard,
            systemSnapshot = baseSnap,
            remoteVcard = baseVcard,
            isoUtcRev = revNew,
        )

        assertTrue(outcome is ContactMergeOutcome.NoChange)
        val noChange = outcome as ContactMergeOutcome.NoChange
        assertEquals(baseVcard, noChange.vcard)
        assertTrue(noChange.vcard.contains("REV:$revOld\r\n"))
        assertEquals(baseSnap, noChange.snapshot)
    }

    @Test
    fun bothSidesMakeSameEditConvergesWithoutRewritingRev() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-same\r\n")
            append("FN:吴九\r\n")
            append("NOTE:old\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        val sysSnap = baseSnap.copy(note = "new")
        val remVcard = baseVcard.replace("NOTE:old", "NOTE:new")

        val outcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysSnap, remVcard, revNew)
        assertTrue(outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals("new", merged.mergedSnapshot.note)
        assertEquals(remVcard, merged.mergedVcard)
        assertTrue(merged.mergedVcard.contains("REV:$revOld\r\n"))
    }

    @Test
    fun independentStructuredNameSlotsMergeCleanly() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-n\r\n")
            append("FN:张三\r\n")
            append("N:张;三;;;\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        val sysSnap = baseSnap.copy(familyName = "李")
        val remVcard = baseVcard.replace("N:张;三;;;", "N:张;四;;;")

        val outcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysSnap, remVcard, revNew)
        assertTrue(outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals("李", merged.mergedSnapshot.familyName)
        assertEquals("四", merged.mergedSnapshot.givenName)
        assertTrue(merged.mergedVcard.contains("N:李;四;;;\r\n"))
        assertTrue(merged.mergedVcard.contains("REV:$revNew\r\n"))
    }

    @Test
    fun quarantinedRemoteVcardReturnsRemoteQuarantinedConflict() {
        val baseVcard = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:contact-q\r\nFN:郑十\r\nREV:$revOld\r\nEND:VCARD\r\n"
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        val remoteV4 = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:contact-q\r\nFN:郑十\r\nEND:VCARD\r\n"
        val outV4 = ContactThreeWayMerger.merge(baseSnap, baseVcard, baseSnap, remoteV4, revNew)
        assertTrue(outV4 is ContactMergeOutcome.Conflict)
        assertEquals("REMOTE_QUARANTINED", (outV4 as ContactMergeOutcome.Conflict).reason)

        val remoteNoUid = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:郑十\r\nEND:VCARD\r\n"
        val outNoUid = ContactThreeWayMerger.merge(baseSnap, baseVcard, baseSnap, remoteNoUid, revNew)
        assertTrue(outNoUid is ContactMergeOutcome.Conflict)
        assertEquals("REMOTE_QUARANTINED", (outNoUid as ContactMergeOutcome.Conflict).reason)

        val remoteBroken = "NOT A VCARD AT ALL"
        val outBroken = ContactThreeWayMerger.merge(baseSnap, baseVcard, baseSnap, remoteBroken, revNew)
        assertTrue(outBroken is ContactMergeOutcome.Conflict)
        assertEquals("REMOTE_QUARANTINED", (outBroken as ContactMergeOutcome.Conflict).reason)
    }

    @Test
    fun applySnapshotToVcardUpdatesSurgicallyAndPreservesUnknownProps() {
        val photoLine = "PHOTO;ENCODING=b;TYPE=PNG:iVBORw0KGgoAAAANSUhEUg==\r\n"
        val customLine = "X-ABUID:12345-ABCDE\r\n"
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-apply\r\n")
            append("FN:钱十一\r\n")
            append("item1.TEL;CELL;PREF;X-TAG=keep:13800000001\r\n")
            append("item1.X-ABLabel:主力手机\r\n")
            append(photoLine)
            append(customLine)
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!

        // 无变更时原样返回
        assertEquals(baseVcard, ContactThreeWayMerger.applySnapshotToVcard(baseVcard, baseSnap, revNew))

        // 变更类型（去除裸 CELL/PREF，改为 WORK）并保留 X-TAG=keep 和 X-ABLabel
        val targetSnap = baseSnap.copy(
            phones = listOf(
                baseSnap.phones.first().copy(
                    types = listOf("WORK"),
                    isPref = false,
                ),
            ),
            note = "新增备注",
        )
        val updated = ContactThreeWayMerger.applySnapshotToVcard(baseVcard, targetSnap, revNew)
        val parsed = VcardEditor.parse(updated)
        assertNull(parsed.quarantineReason)
        assertEquals("新增备注", parsed.note)
        assertEquals(1, parsed.phones.size)
        assertEquals(listOf("WORK"), parsed.phones[0].types)
        assertFalse(parsed.phones[0].isPref)
        assertEquals("主力手机", parsed.phones[0].label)

        val telProp = VcardDocument.parse(updated).findProperties("TEL").single()
        assertEquals("keep", telProp.paramValue("X-TAG"))
        assertTrue(updated.contains(photoLine))
        assertTrue(updated.contains(customLine))
        assertTrue(updated.contains("REV:$revNew\r\n"))
    }

    @Test
    fun duplicatePhoneDeletesOnlyTargetedInstance() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-dup\r\n")
            append("FN:冯十二\r\n")
            append("TEL;TYPE=HOME:13800000099\r\n")
            append("TEL;TYPE=WORK:13800000099\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        assertEquals(2, baseSnap.phones.size)

        // 仅删第一条（HOME），保留第二条（WORK）
        val systemSnap = baseSnap.copy(phones = listOf(baseSnap.phones[1]))
        val outcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, systemSnap, baseVcard, revNew)
        assertTrue(outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals(1, merged.mergedSnapshot.phones.size)
        assertEquals(listOf("WORK"), merged.mergedSnapshot.phones[0].types)
        assertEquals("13800000099", merged.mergedSnapshot.phones[0].value)
    }

    @Test
    fun bothSidesAddIdenticalPhoneDeduplicates() {
        val baseVcard = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:contact-add-dup\r\nFN:陈十三\r\nREV:$revOld\r\nEND:VCARD\r\n"
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        val sysSnap = baseSnap.copy(
            phones = listOf(SnapshotLabeledItem(types = listOf("CELL"), value = "13900001234")),
        )
        val remoteVcard = baseVcard.replace(
            "END:VCARD\r\n",
            "TEL;TYPE=CELL:13900001234\r\nEND:VCARD\r\n",
        )

        val outcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysSnap, remoteVcard, revNew)
        assertTrue(outcome is ContactMergeOutcome.Merged)
        val merged = outcome as ContactMergeOutcome.Merged
        assertEquals(1, merged.mergedSnapshot.phones.size)
        assertEquals("13900001234", merged.mergedSnapshot.phones[0].value)
        assertEquals(remoteVcard, merged.mergedVcard)
    }

    @Test
    fun emailAndAddressThreeWayMergeAndConflict() {
        val baseVcard = buildString {
            append("BEGIN:VCARD\r\n")
            append("VERSION:3.0\r\n")
            append("UID:contact-ea\r\n")
            append("FN:林十四\r\n")
            append("EMAIL;TYPE=HOME:home@example.com\r\n")
            append("ADR;TYPE=HOME:;;旧街道;北京;;100000;中国\r\n")
            append("REV:$revOld\r\n")
            append("END:VCARD\r\n")
        }
        val baseSnap = ContactThreeWayMerger.snapshotFromVcard(baseVcard)!!
        assertNotNull(baseSnap.emails.singleOrNull())
        assertNotNull(baseSnap.addresses.singleOrNull())

        // 系统改地址街道 + 远端新增工作邮箱 → 合并成功
        val sysAddrEdited = baseSnap.copy(
            addresses = listOf(baseSnap.addresses[0].copy(street = "新街道")),
        )
        val remEmailAdded = baseVcard.replace(
            "END:VCARD\r\n",
            "EMAIL;TYPE=WORK:work@example.com\r\nEND:VCARD\r\n",
        )
        val mergedOutcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysAddrEdited, remEmailAdded, revNew)
        assertTrue(mergedOutcome is ContactMergeOutcome.Merged)
        val merged = mergedOutcome as ContactMergeOutcome.Merged
        assertEquals("新街道", merged.mergedSnapshot.addresses.single().street)
        assertEquals(listOf("home@example.com", "work@example.com"), merged.mergedSnapshot.emails.map { it.value })

        // 双方同改地址不同街道 → Conflict
        val remAddrEdited = baseVcard.replace("旧街道", "远端街道")
        val conflictOutcome = ContactThreeWayMerger.merge(baseSnap, baseVcard, sysAddrEdited, remAddrEdited, revNew)
        assertTrue(conflictOutcome is ContactMergeOutcome.Conflict)
        assertTrue((conflictOutcome as ContactMergeOutcome.Conflict).reason.contains("CONFLICT_ADDRESS_MODIFY_MODIFY"))
    }
}
