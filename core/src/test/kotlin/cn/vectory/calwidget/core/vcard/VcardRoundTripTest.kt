package cn.vectory.calwidget.core.vcard

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VcardRoundTripTest {

    @Test
    fun preservesLfCrlfAndBomByteForByte() {
        val mixed = "\uFEFF" +
            "BEGIN:VCARD\r\n" +
            "VERSION:3.0\n" +
            "UID:uid-mixed-1\r\n" +
            "FN:张三\n" +
            "END:VCARD"

        val doc = VcardDocument.parse(mixed)
        assertNull(doc.quarantineReason)
        assertTrue(doc.hasBom)
        assertEquals(mixed, doc.serialize())

        val lfOnly = "BEGIN:VCARD\nVERSION:3.0\nUID:uid-lf\nFN:李四\nEND:VCARD\n"
        val lfDoc = VcardDocument.parse(lfOnly)
        assertNull(lfDoc.quarantineReason)
        assertFalse(lfDoc.hasBom)
        assertEquals(lfOnly, lfDoc.serialize())

        val crlfOnly = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:uid-crlf\r\nFN:王五\r\nEND:VCARD\r\n"
        val crlfDoc = VcardDocument.parse(crlfOnly)
        assertNull(crlfDoc.quarantineReason)
        assertEquals(crlfOnly, crlfDoc.serialize())
    }

    @Test
    fun parsesUnfoldedLongChineseLineOver300Bytes() {
        val longChinese = "备注内容测试中文长行不折行".repeat(12)
        assertTrue(longChinese.toByteArray(StandardCharsets.UTF_8).size > 300)

        val raw = "BEGIN:VCARD\n" +
            "VERSION:3.0\n" +
            "UID:uid-long\n" +
            "FN:长行联系人\n" +
            "NOTE:$longChinese\n" +
            "END:VCARD\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertEquals(longChinese, parsed.note)
        assertEquals(raw, parsed.document.serialize())
    }

    @Test
    fun editingTitleLeavesPhotoUnknownXPropsAndCategoriesByteIdentical() {
        val photoRaw = "PHOTO;ENCODING=b;TYPE=JPEG:/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAAgGBgcGBQgHBwcJC\r\n" +
            " QgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAAL\r\n" +
            "\tCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gA\r\n" +
            " MAwEAAhEDEQA/AKp//9k=\r\n"
        val categoriesRaw = "CATEGORIES:同事,重点客户,研发部\n"
        val customXRaw = "X-CUSTOM-META;foo=\"a:b;c\":保留原文  \n"
        val raw = "BEGIN:VCARD\n" +
            "VERSION:3.0\n" +
            "UID:uid-photo\n" +
            "FN:赵六\n" +
            "TITLE:高级工程师\r\n" +
            photoRaw +
            categoriesRaw +
            customXRaw +
            "END:VCARD\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)

        val origPhotoLines = parsed.document.firstProperty("PHOTO")!!.rawLines
        val origCategoriesLines = parsed.document.firstProperty("CATEGORIES")!!.rawLines
        val origXLines = parsed.document.firstProperty("X-CUSTOM-META")!!.rawLines

        val edited = VcardEditor.replaceSingleProperty(parsed.document, "TITLE", "首席架构师")
        val withRev = VcardEditor.touchRev(edited, "2026-12-20T12:00:00Z")
        val serialized = withRev.serialize()

        val reparsed = VcardEditor.parse(serialized)
        assertNull(reparsed.quarantineReason)
        assertEquals("首席架构师", reparsed.title)
        assertEquals("2026-12-20T12:00:00Z", reparsed.rev)
        assertEquals(origPhotoLines, reparsed.document.firstProperty("PHOTO")!!.rawLines)
        assertEquals(origCategoriesLines, reparsed.document.firstProperty("CATEGORIES")!!.rawLines)
        assertEquals(origXLines, reparsed.document.firstProperty("X-CUSTOM-META")!!.rawLines)
        assertTrue(serialized.contains(photoRaw))
        assertTrue(serialized.contains(categoriesRaw))
        assertTrue(serialized.contains(customXRaw))
        assertTrue(serialized.contains("TITLE:首席架构师\r\n"))
        assertTrue(serialized.contains("REV:2026-12-20T12:00:00Z\r\n"))
    }

    @Test
    fun foldingChineseAndEmojiRespects75Utf8BytesWithoutSplittingCodePoints() {
        val noteText = "中文混合🚀测试ABC".repeat(15)
        val raw = VcardEditor.create(
            uid = "uid-fold",
            displayName = "折行测试",
            note = noteText,
        )

        val lines = raw.split("\r\n").filter { it.isNotEmpty() }
        for (line in lines) {
            val byteSize = line.toByteArray(StandardCharsets.UTF_8).size
            assertTrue("折行超出 75 字节 ($byteSize): $line", byteSize <= 75)
        }
        assertTrue("NOTE 应产生续行", lines.any { it.startsWith(" ") })
        assertFalse("不应出现替换字符 U+FFFD", raw.contains('\uFFFD'))

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertEquals(noteText, parsed.note)
    }

    @Test
    fun parsesMultiValueAndRepeatedTypeParamsCaseInsensitivelyWithPref() {
        val raw = "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-types\r\n" +
            "FN:类型测试\r\n" +
            "TEL;type=home,voice:+8613800000001\r\n" +
            "TEL;TYPE=work;Type=cell;TYPE=pref:+8613800000002\r\n" +
            "TEL;PREF;TYPE=\"home,fax\":+8613800000003\r\n" +
            "TEL;HOME;CELL:+8613800000004\r\n" +
            "END:VCARD\r\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertEquals(4, parsed.phones.size)

        assertEquals(listOf("HOME", "VOICE"), parsed.phones[0].types)
        assertFalse(parsed.phones[0].isPref)

        assertEquals(listOf("WORK", "CELL", "PREF"), parsed.phones[1].types)
        assertTrue(parsed.phones[1].isPref)

        assertEquals(listOf("HOME", "FAX"), parsed.phones[2].types)
        assertTrue(parsed.phones[2].isPref)

        assertEquals(listOf("HOME", "CELL"), parsed.phones[3].types)
        assertFalse(parsed.phones[3].isPref)
    }

    @Test
    fun preservesGroupLabelsAndRemovesExclusiveAbLabelOnTargetedDelete() {
        val raw = "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-group\r\n" +
            "FN:分组测试\r\n" +
            "item1.TEL;TYPE=CELL;X-CARRIER=CT:+8618900000001\r\n" +
            "item1.X-ABLabel:工作直线\r\n" +
            "item2.TEL;TYPE=HOME:+8618900000002\r\n" +
            "ITEM2.X-ABLabel:家庭共享\r\n" +
            "item2.URL:https://example.com\r\n" +
            "END:VCARD\r\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertEquals(2, parsed.phones.size)
        assertEquals("item1", parsed.phones[0].group)
        assertEquals("工作直线", parsed.phones[0].label)
        assertEquals("item2", parsed.phones[1].group)
        assertEquals("家庭共享", parsed.phones[1].label)

        // 更新 item1.TEL 时保留 group 与未知参数 X-CARRIER
        val updated = VcardEditor.updatePropertyByIndex(
            doc = parsed.document,
            propIndex = parsed.phones[0].propIndex,
            newValue = "+8618900009999",
            newParams = listOf(VcardParam("TYPE", listOf("WORK"))),
        )
        val updatedProp = updated.findByIndex(parsed.phones[0].propIndex)!!
        assertEquals("item1", updatedProp.group)
        assertEquals("+8618900009999", updatedProp.rawValue)
        assertEquals("CT", updatedProp.paramValue("X-CARRIER"))
        assertEquals("WORK", updatedProp.paramValue("TYPE"))

        // 删除 item1.TEL：同步移除仅关联它的 item1.X-ABLabel
        val afterDeleteItem1 = VcardEditor.removePropertyByIndex(updated, parsed.phones[0].propIndex)
        assertNull(afterDeleteItem1.findByIndex(parsed.phones[0].propIndex))
        assertTrue(afterDeleteItem1.properties.none { it.group.equals("item1", ignoreCase = true) })
        assertTrue(afterDeleteItem1.properties.any { it.name == "X-ABLABEL" && it.group.equals("ITEM2", ignoreCase = true) })

        // 删除 item2.TEL：因为 item2.URL 仍共享 item2，故保留 ITEM2.X-ABLabel
        val afterDeleteItem2 = VcardEditor.removePropertyByIndex(afterDeleteItem1, parsed.phones[1].propIndex)
        assertNull(afterDeleteItem2.findByIndex(parsed.phones[1].propIndex))
        assertTrue(afterDeleteItem2.properties.any { it.name == "X-ABLABEL" && it.group.equals("ITEM2", ignoreCase = true) })
        assertTrue(afterDeleteItem2.properties.any { it.name == "URL" && it.group.equals("item2", ignoreCase = true) })
    }

    @Test
    fun preservesDuplicatePhonesAndExactOrder() {
        val raw = "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-dup\r\n" +
            "FN:重复号码\r\n" +
            "TEL;TYPE=CELL:13800000000\r\n" +
            "TEL;TYPE=WORK:13900000000\r\n" +
            "TEL;TYPE=HOME:13800000000\r\n" +
            "END:VCARD\r\n"

        val parsed = VcardEditor.parse(raw)
        assertEquals(
            listOf("13800000000", "13900000000", "13800000000"),
            parsed.phones.map { it.value },
        )
        assertEquals(
            listOf(listOf("CELL"), listOf("WORK"), listOf("HOME")),
            parsed.phones.map { it.types },
        )

        // 只删除第一条重复号码，其余两条及顺序不变
        val removed = VcardEditor.removePropertyByIndex(parsed.document, parsed.phones[0].propIndex)
        val reparsed = VcardEditor.parse(removed.serialize())
        assertEquals(listOf("13900000000", "13800000000"), reparsed.phones.map { it.value })
        assertEquals(listOf(listOf("WORK"), listOf("HOME")), reparsed.phones.map { it.types })

        // 顺序不同应视为语义不同
        val swapped = "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-dup\r\n" +
            "FN:重复号码\r\n" +
            "TEL;TYPE=WORK:13900000000\r\n" +
            "TEL;TYPE=CELL:13800000000\r\n" +
            "TEL;TYPE=HOME:13800000000\r\n" +
            "END:VCARD\r\n"
        assertFalse(VcardEditor.semanticEqual(raw, swapped))
    }

    @Test
    fun handlesEscapedDelimitersAndEmptySlotsForNameAddressAndOrg() {
        val raw = "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-struct\r\n" +
            "FN:欧阳\\;测试\\,人\r\n" +
            "N:欧阳\\;复姓;明\\,月;;博士;\r\n" +
            "ORG:Acme\\; Corp.;;平台组\\\\研发\r\n" +
            "ADR;TYPE=WORK:;;科技园路1号\\;A座;深圳;;518000;中国\r\n" +
            "NOTE:第一行\\n第二行\\N第三行\\\\末尾\r\n" +
            "END:VCARD\r\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertEquals("欧阳;测试,人", parsed.displayName)

        val n = parsed.structuredName!!
        assertEquals("欧阳;复姓", n.family)
        assertEquals("明,月", n.given)
        assertEquals("", n.additional)
        assertEquals("博士", n.prefix)
        assertEquals("", n.suffix)

        val orgParts = VcardEditor.splitStructured(parsed.document.firstProperty("ORG")!!.rawValue)
        assertEquals(listOf("Acme; Corp.", "", "平台组\\研发"), orgParts)
        assertEquals("Acme\\; Corp.;;平台组\\\\研发", VcardEditor.joinStructured(orgParts))

        val adr = parsed.addresses.single()
        assertEquals("", adr.poBox)
        assertEquals("", adr.extended)
        assertEquals("科技园路1号;A座", adr.street)
        assertEquals("深圳", adr.locality)
        assertEquals("", adr.region)
        assertEquals("518000", adr.postalCode)
        assertEquals("中国", adr.country)

        assertEquals("第一行\n第二行\n第三行\\末尾", parsed.note)

        val created = VcardEditor.create(
            uid = "uid-created",
            displayName = "测试",
            structuredName = n,
            addresses = listOf(adr),
        )
        val roundTripped = VcardEditor.parse(created)
        assertEquals(n, roundTripped.structuredName)
        assertEquals(adr.poBox, roundTripped.addresses.single().poBox)
        assertEquals(adr.extended, roundTripped.addresses.single().extended)
        assertEquals(adr.street, roundTripped.addresses.single().street)
        assertEquals(adr.region, roundTripped.addresses.single().region)
        assertEquals(adr.country, roundTripped.addresses.single().country)
    }

    @Test
    fun missingUidParsesAsNullWithoutQuarantine() {
        val raw = "BEGIN:VCARD\n" +
            "VERSION:3.0\n" +
            "FN:无UID联系人\n" +
            "END:VCARD\n"

        val parsed = VcardEditor.parse(raw)
        assertNull(parsed.quarantineReason)
        assertNull(parsed.uid)
        assertEquals("无UID联系人", parsed.displayName)
    }

    @Test
    fun quarantinesVcard4AndCorruptedInputs() {
        val v4 = "BEGIN:VCARD\r\n" +
            "VERSION:4.0\r\n" +
            "UID:uid-v4\r\n" +
            "FN:V4联系人\r\n" +
            "END:VCARD\r\n"
        val parsedV4 = VcardEditor.parse(v4)
        assertEquals("4.0", parsedV4.version)
        assertEquals("UNSUPPORTED_VCARD_VERSION:4.0", parsedV4.quarantineReason)
        assertEquals(v4, parsedV4.document.serialize())

        assertEquals("INVALID_VCARD:EMPTY", VcardEditor.parse("").quarantineReason)
        assertEquals(
            "INVALID_VCARD:MISSING_BEGIN",
            VcardEditor.parse("VERSION:3.0\nFN:NoBegin\nEND:VCARD\n").quarantineReason,
        )
        assertEquals(
            "INVALID_VCARD:MISSING_END",
            VcardEditor.parse("BEGIN:VCARD\nVERSION:3.0\nFN:NoEnd\n").quarantineReason,
        )
        assertEquals(
            "MISSING_VCARD_VERSION",
            VcardEditor.parse("BEGIN:VCARD\nFN:NoVer\nEND:VCARD\n").quarantineReason,
        )
        assertNotNull(
            VcardEditor.parse("BEGIN:VCARD\nVERSION:3.0\nBROKEN_NO_COLON\nEND:VCARD\n").quarantineReason,
        )
        assertNotNull(
            VcardEditor.parse(" orphan continuation\nBEGIN:VCARD\nVERSION:3.0\nEND:VCARD\n").quarantineReason,
        )
        assertEquals(
            "UNSUPPORTED_MULTI_VCARD",
            VcardEditor.parse(
                "BEGIN:VCARD\nVERSION:3.0\nFN:A\nEND:VCARD\nBEGIN:VCARD\nVERSION:3.0\nFN:B\nEND:VCARD\n",
            ).quarantineReason,
        )
    }

    @Test
    fun contentFingerprintIsTransportIndependentAndSemanticEqualSupportsIgnoreRev() {
        val longNote = "跨端同步指纹一致性验证中文文本".repeat(6)
        val foldedLines = VcardFolding.fold("NOTE:$longNote")

        val cardA = "\uFEFF" +
            "BEGIN:VCARD\r\n" +
            "VERSION:3.0\r\n" +
            "UID:uid-fp\r\n" +
            "FN:孙七\r\n" +
            "TEL;TYPE=HOME,VOICE;PREF:13800001111\r\n" +
            foldedLines.joinToString("\r\n") + "\r\n" +
            "REV:2026-12-20T01:00:00Z\r\n" +
            "END:VCARD\r\n"

        val cardB = "BEGIN:VCARD\n" +
            "VERSION:3.0\n" +
            "UID:uid-fp\n" +
            "NOTE:$longNote\n" +
            "TEL;type=voice;type=home;TYPE=PREF:13800001111\n" +
            "FN:孙七\n" +
            "REV:2026-12-20T01:00:00Z\n" +
            "END:VCARD"

        val cardRevChanged = "BEGIN:VCARD\n" +
            "VERSION:3.0\n" +
            "UID:uid-fp\n" +
            "FN:孙七\n" +
            "TEL;TYPE=HOME,VOICE,PREF:13800001111\n" +
            "NOTE:$longNote\n" +
            "REV:2026-12-20T02:30:00Z\n" +
            "END:VCARD\n"

        val cardValueChanged = cardB.replace("13800001111", "13800002222")

        assertEquals(VcardEditor.contentFingerprint(cardA), VcardEditor.contentFingerprint(cardB))
        assertTrue(VcardEditor.semanticEqual(cardA, cardB))

        assertNotEquals(VcardEditor.contentFingerprint(cardA), VcardEditor.contentFingerprint(cardRevChanged))
        assertFalse(VcardEditor.semanticEqual(cardA, cardRevChanged, ignoreRev = false))
        assertTrue(VcardEditor.semanticEqual(cardA, cardRevChanged, ignoreRev = true))

        assertFalse(VcardEditor.semanticEqual(cardA, cardValueChanged, ignoreRev = true))

        // 隔离文档不做语义等价判定
        val v4 = "BEGIN:VCARD\nVERSION:4.0\nUID:uid-fp\nFN:孙七\nEND:VCARD\n"
        assertFalse(VcardEditor.semanticEqual(v4, v4))
    }

    @Test
    fun createAlwaysEmitsStructuredName() {
        // RFC 2426 §3.1.2：N 基数 1*1，未填写结构化姓名的新建 vCard 也必须带空 N，不能整行省略
        val raw = VcardEditor.create(
            uid = "uid-non",
            displayName = "Qian Qi",
            structuredName = null,
            phones = listOf(VcardLabeledValue(propIndex = 0, group = null, label = null, types = listOf("CELL"), isPref = false, value = "13600005555")),
        )
        val parsed = VcardEditor.parse(raw)
        assertNotNull(parsed.structuredName)
        assertEquals("", parsed.structuredName?.family.orEmpty())
        assertEquals("Qian Qi", parsed.displayName)
        assertTrue(raw.lineSequence().any { it.startsWith("N:") })
    }
}
