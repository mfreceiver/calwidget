package cn.vectory.calwidget.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 挂件侧通过 `PendingIntent` 启动的组件全部是显式 Intent，运行期只会抛 `ActivityNotFoundException`
 * 而没有任何编译期信号；这里把清单声明钉死，防止回归（曾漏声明 [WidgetTodoDetailActivity]）。
 */
class WidgetManifestDeclarationTest {

    @Test
    fun `挂件侧显式启动的 Activity 全部在清单中声明`() {
        val activities = manifestComponentNames("activity")

        listOf(
            "cn.vectory.calwidget.MainActivity",
            "cn.vectory.calwidget.widget.WidgetQuickCreateActivity",
            "cn.vectory.calwidget.widget.WidgetEventDetailActivity",
            "cn.vectory.calwidget.widget.WidgetTodoDetailActivity",
            "cn.vectory.calwidget.widget.WidgetItemRouterActivity",
        ).forEach { name ->
            assertTrue("清单缺少 Activity 声明: $name", name in activities)
        }
    }

    @Test
    fun `挂件列表服务与更新接收器全部在清单中声明`() {
        val services = manifestComponentNames("service")
        val receivers = manifestComponentNames("receiver")

        listOf(
            "cn.vectory.calwidget.widget.AgendaListService",
            "cn.vectory.calwidget.widget.TodoListService",
            "cn.vectory.calwidget.widget.FusionListService",
        ).forEach { name ->
            assertTrue("清单缺少 Service 声明: $name", name in services)
        }
        listOf(
            "cn.vectory.calwidget.widget.Widget2x2Receiver",
            "cn.vectory.calwidget.widget.Widget4x2Receiver",
            "cn.vectory.calwidget.widget.TodoWidget2x2Receiver",
            "cn.vectory.calwidget.widget.TodoWidget4x2Receiver",
            "cn.vectory.calwidget.widget.FusionWidget4x2Receiver",
            "cn.vectory.calwidget.widget.WidgetRerenderReceiver",
        ).forEach { name ->
            assertTrue("清单缺少 Receiver 声明: $name", name in receivers)
        }
    }

    @Test
    fun `只读浮层 Activity 不可被外部应用直接启动`() {
        val exported = manifestRoot().elements("activity")
            .map { it.androidName().expandRelativeName() to it.getAttributeNS(ANDROID_NS, "exported") }
            .filter { it.first in READ_ONLY_FLOATING_ACTIVITIES }
            .toMap()

        assertEquals(READ_ONLY_FLOATING_ACTIVITIES.size, exported.size)
        exported.forEach { (name, flag) ->
            assertEquals("只读浮层不应 exported: $name", "false", flag)
        }
    }

    private fun manifestComponentNames(tag: String): Set<String> =
        manifestRoot().elements(tag)
            .map { it.androidName().expandRelativeName() }
            .toSet()

    private fun Element.elements(tag: String): Sequence<Element> =
        getElementsByTagName(tag).let { list -> (0 until list.length).asSequence().map { list.item(it) as Element } }

    private fun Element.androidName(): String = getAttributeNS(ANDROID_NS, "name")

    private fun manifestRoot(): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(manifestFile())
        return doc.documentElement
    }

    private fun manifestFile(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/AndroidManifest.xml")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("未找到 app/src/main/AndroidManifest.xml（user.dir=${System.getProperty("user.dir")}）")
    }

    private fun String.expandRelativeName(): String =
        if (startsWith(".")) "cn.vectory.calwidget$this" else this

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

        val READ_ONLY_FLOATING_ACTIVITIES = setOf(
            "cn.vectory.calwidget.widget.WidgetQuickCreateActivity",
            "cn.vectory.calwidget.widget.WidgetEventDetailActivity",
            "cn.vectory.calwidget.widget.WidgetTodoDetailActivity",
        )
    }
}
