package cn.vectory.calwidget.ui.contacts

import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import org.junit.Assert.assertEquals
import org.junit.Test

/** 契约 §6 `contactPresentation`：列表标题、排序键与详情页标题共用的显示投影。 */
class ContactPresentationTest {

    private fun settings(order: ContactNameOrder, sort: ContactSort) =
        AppSettings.DEFAULT.copy(contactNameOrder = order, contactSort = sort)

    @Test
    fun `FN 模式用完整 FN 排序按显示名`() {
        val p = contactPresentation(settings(ContactNameOrder.FN, ContactSort.DISPLAY), fn = "张 三", family = "张", given = "三", phone = null, email = null)
        assertEquals("张 三", p.title)
        assertEquals("张 三", p.sortKey)
    }

    @Test
    fun `中文姓名 FAMILY_FIRST 与 GIVEN_FIRST 按 N 的各段拼接`() {
        val familyFirst = contactPresentation(settings(ContactNameOrder.FAMILY_FIRST, ContactSort.FAMILY), fn = "三 张", family = "张", given = "三", phone = null, email = null)
        assertEquals("张 三", familyFirst.title)
        assertEquals("张", familyFirst.sortKey)

        val givenFirst = contactPresentation(settings(ContactNameOrder.GIVEN_FIRST, ContactSort.GIVEN), fn = "张 三", family = "张", given = "三", phone = null, email = null)
        assertEquals("三 张", givenFirst.title)
        assertEquals("三", givenFirst.sortKey)
    }

    @Test
    fun `英文姓名按 N 拼接且 FN 模式优先 FN`() {
        val fn = contactPresentation(settings(ContactNameOrder.FN, ContactSort.DISPLAY), fn = "John Smith", family = "Smith", given = "John", phone = null, email = null)
        assertEquals("John Smith", fn.title)

        val familyFirst = contactPresentation(settings(ContactNameOrder.FAMILY_FIRST, ContactSort.FAMILY), fn = "John Smith", family = "Smith", given = "John", phone = null, email = null)
        assertEquals("Smith John", familyFirst.title)
        assertEquals("Smith", familyFirst.sortKey)

        val givenFirst = contactPresentation(settings(ContactNameOrder.GIVEN_FIRST, ContactSort.GIVEN), fn = "Smith, John", family = "Smith", given = "John", phone = null, email = null)
        assertEquals("John Smith", givenFirst.title)
        assertEquals("John", givenFirst.sortKey)
    }

    @Test
    fun `缺 N 时回退 FN 且排序键退回标题`() {
        val p = contactPresentation(settings(ContactNameOrder.FAMILY_FIRST, ContactSort.FAMILY), fn = "张三丰", family = null, given = "  ", phone = null, email = null)
        assertEquals("张三丰", p.title)
        assertEquals("张三丰", p.sortKey)
    }

    @Test
    fun `只有 N 的一段时直接使用该段`() {
        val p = contactPresentation(settings(ContactNameOrder.FAMILY_FIRST, ContactSort.DISPLAY), fn = null, family = null, given = "三", phone = null, email = null)
        assertEquals("三", p.title)
    }

    @Test
    fun `缺 FN 与 N 时用电话 其次邮箱 都没有时为无姓名`() {
        val byPhone = contactPresentation(settings(ContactNameOrder.FN, ContactSort.DISPLAY), fn = null, family = null, given = null, phone = "138 0013 8000", email = "a@example.com")
        assertEquals("138 0013 8000", byPhone.title)
        assertEquals("138 0013 8000", byPhone.sortKey)

        val byEmail = contactPresentation(settings(ContactNameOrder.GIVEN_FIRST, ContactSort.GIVEN), fn = "", family = null, given = null, phone = " ", email = "a@example.com")
        assertEquals("a@example.com", byEmail.title)

        val none = contactPresentation(settings(ContactNameOrder.FN, ContactSort.DISPLAY), fn = null, family = null, given = null, phone = null, email = null)
        assertEquals(EMPTY_CONTACT_NAME, none.title)
    }

    @Test
    fun `排序键 FAMILY 或 GIVEN 缺失时回退标题而不是空串`() {
        val p = contactPresentation(settings(ContactNameOrder.FN, ContactSort.GIVEN), fn = "李四", family = "李", given = null, phone = null, email = null)
        assertEquals("李四", p.title)
        assertEquals("李四", p.sortKey)
    }
}
