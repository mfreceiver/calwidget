package cn.vectory.calwidget.ui.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ContactSearchScaleTest {
    @Test fun largeVisibleSnapshotSupportsRapidInputAndClearWithoutChangingOrder() {
        for (count in listOf(1_000, 10_000)) {
            val rows = List(count) { i ->
                ContactListItem("$i", "book", "通讯录", "联系人$i", "联", "研发", null, null,
                    null, null, "Note$i", false, null, false, false)
            }
            for (query in listOf("联", "联系人9", "NOTE9", "note99", "联系人99")) {
                val expected = rows.filter {
                    it.displayName.contains(query, ignoreCase = true) || it.note.orEmpty().contains(query, ignoreCase = true)
                }
                assertEquals(expected, filterContacts(rows, query))
            }
            assertSame(rows, filterContacts(rows, ""))
        }
    }
}
