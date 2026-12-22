package cn.vectory.calwidget.core.caldav

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CollectionInventoryTest {
    @Test fun realMultistatusRequiresStrongTagsAndRecognizedMembers() {
        MockWebServer().use { server ->
            server.start()
            val self = davResponse("/tasks/", "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>", "<d:displayname>Tasks</d:displayname>", "<c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set>")
            fun member(tag: String) = davResponse("/tasks/a.ics", "<d:resourcetype/>", "<d:getcontenttype>text/calendar</d:getcontenttype>", "<d:getetag>$tag</d:getetag>")
            server.enqueue(mockXml(body = davMultistatus(self, member("&quot;v1&quot;"))))
            server.enqueue(mockXml(body = davMultistatus(self, member("W/&quot;v1&quot;"))))
            val probe = DefaultCollectionProbe(OkHttpCalDavClient(server.url("/").toString(), "u", "p"))
            val good = runBlocking { probe.members(server.url("/tasks/").toString()) }
            assertEquals(mapOf("/tasks/a.ics" to "v1"), good.inventory)
            assertEquals(1, good.memberCount)
            val weak = runBlocking { probe.members(server.url("/tasks/").toString()) }
            assertNull(weak.inventory)
        }
    }
}
