package cn.vectory.calwidget.core.domain

import org.junit.Assert.*
import org.junit.Test

class TodoChecklistTest {
    @Test fun recognizesAndResetsPureLists() {
        val text = "- [x] one\n- [X] two\n- [ ] three"
        assertEquals(TodoChecklist.Progress(2, 3), TodoChecklist.progress(text))
        assertEquals("- [ ] one\n- [ ] two\n- [ ] three", TodoChecklist.reset(text))
    }

    @Test fun leavesMixedTextUntouched() {
        val text = "notes\n- [x] one"
        assertNull(TodoChecklist.progress(text))
        assertEquals(text, TodoChecklist.reset(text))
        assertFalse(TodoChecklist.isPureChecklist("\n"))
    }
    @Test fun readsAndTogglesWithoutRewritingOtherText() {
        val text = "  - [X] first\r\n\r\n- [ ] second\r\n"
        assertEquals(listOf(TodoChecklist.Item("first", true), TodoChecklist.Item("second", false)), TodoChecklist.items(text))
        assertEquals("  - [X] first\r\n\r\n- [x] second\r\n", TodoChecklist.toggle(text, 1))
        assertEquals("  - [ ] first\r\n\r\n- [ ] second\r\n", TodoChecklist.toggle(text, 0))
        assertEquals(text, TodoChecklist.toggle(text, 2))
        assertEquals(emptyList<TodoChecklist.Item>(), TodoChecklist.items("notes\n- [x] item"))
        assertEquals("notes\n- [x] item", TodoChecklist.toggle("notes\n- [x] item", 0))
    }
    @Test fun conversionAndPastedLinesPreserveTaskStates() {
        assertEquals("- [ ] note\n  - [X] done\n- [ ] open", TodoChecklist.toChecklist("note\n\n  - [X] done\n- [ ] open"))
        assertEquals("", TodoChecklist.toChecklist("\n "))
        assertEquals("- [X] one\n- [ ] two", TodoChecklist.edit("- [ ] ", 0, "- [X] one\n- [ ] two"))
    }
    @Test fun editingAndReorderingPreserveUntouchedFormatting() {
        val text = "  - [X] first\r\n\r\n\t- [ ] second\r\n"
        assertEquals(text, TodoChecklist.toChecklist(text))
        assertEquals("  - [X] - [x] literal\r\n\r\n\t- [ ] second\r\n", TodoChecklist.edit(text, 0, "- [x] literal"))
        assertEquals("  - [X] first\r\n- [X] pasted\r\n- [ ] plain\r\n\r\n\t- [ ] second\r\n", TodoChecklist.edit(text, 0, "first\n- [X] pasted\nplain"))
        assertEquals("\t- [ ] second\r\n\r\n  - [X] first\r\n", TodoChecklist.move(text, 0, 1))
        assertEquals("  - [X] first\r\n\r\n", TodoChecklist.remove(text, 1))
        assertEquals(text + "- [ ] ", TodoChecklist.add(text))
        assertEquals("- [ ] ", TodoChecklist.add(""))
    }
}
