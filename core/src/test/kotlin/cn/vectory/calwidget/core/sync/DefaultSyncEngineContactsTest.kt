package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.openInMemorySchema
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [DefaultSyncEngine] 在无系统接管态下按 [SyncCategory.CONTACTS] 执行通讯录同步（服务器同步开关裁剪后的引擎级行为）：
 * 仅请求通讯录时不触碰日历发现与拉取；未注入 [ContactSyncEngine] 时该类别如实标为跳过；与日历同时请求时结果合并。
 */
class DefaultSyncEngineContactsTest {

    private lateinit var db: SqlDatabase
    private lateinit var server: MockWebServer
    private lateinit var client: CalDavClient
    private lateinit var calendars: CalendarRepository
    private lateinit var events: EventRepository
    private lateinit var outbox: OutboxRepository
    private lateinit var addressBooks: AddressBookRepository
    private lateinit var contacts: ContactRepository
    private lateinit var creds: CalDavCredentials
    private val recordedRequests = mutableListOf<RecordedRequest>()
    private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }

    @Before
    fun setUp() {
        recordedRequests.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests += request
                return handler(request)
            }
        }
        server.start()
        val baseUrl = server.url("/dav/").toString()
        creds = CalDavCredentials(baseUrl, "u", "p")
        db = openInMemorySchema()
        calendars = CalendarRepository(db) { 1L }
        outbox = OutboxRepository(db) { 1L }
        events = EventRepository(db, DefaultIcsEditor(), java.time.ZoneId.of("UTC"), { 1L }, { "id" }, outbox)
        addressBooks = AddressBookRepository(db)
        contacts = ContactRepository(db)
        AccountRepository(db) { 1L }.upsert(
            Account(Account.SINGLE_ACCOUNT_ID, baseUrl, "u", "u", null, null, 1L, 1L),
        )
        client = OkHttpCalDavClient(
            serverUrl = baseUrl,
            username = "u",
            password = "p",
            httpClient = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(3, TimeUnit.SECONDS)
                .build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun engine(withContacts: Boolean = true) = DefaultSyncEngine(
        client, calendars, events, outbox, DefaultIcsEditor(),
        contactSync = if (withContacts) ContactSyncEngine(client, db) else null,
    )

    private fun vcard3(uid: String, fn: String): String = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:$uid\r\nFN:$fn\r\nTEL;TYPE=CELL:13800138000\r\nEND:VCARD\r\n"

    private fun carddavHandler(req: RecordedRequest): MockResponse? {
        val path = req.requestUrl?.encodedPath ?: ""
        val body = req.body.clone().readUtf8()
        if (req.method == "PROPFIND") {
            if (path.endsWith("/.well-known/carddav")) return MockResponse().setResponseCode(404)
            if (body.contains("getctag") && !body.contains("resourcetype")) {
                return MockResponse().setResponseCode(207).setBody(
                    """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/">
                      <d:response><d:href>/dav/contacts/</d:href><d:propstat><d:prop><cs:getctag>c1</cs:getctag></d:prop>
                      <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                )
            }
            if (path == "/dav/" || path == "/dav/contacts/") {
                return MockResponse().setResponseCode(207).setBody(
                    """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">
                      <d:response><d:href>/dav/contacts/</d:href><d:propstat><d:prop><d:displayname>个人</d:displayname>
                      <d:resourcetype><d:collection/><card:addressbook/></d:resourcetype>
                      <d:current-user-privilege-set><d:privilege><d:write/></d:privilege></d:current-user-privilege-set>
                      </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
                )
            }
            return null
        }
        if (req.method == "REPORT") {
            val card1 = vcard3("u1", "张三")
            val card2 = vcard3("u2", "李四")
            fun report(items: List<Triple<String, String, String?>>): String = buildString {
                append("""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">""")
                for ((href, etag, vcard) in items) {
                    append("""<d:response><d:href>$href</d:href><d:propstat><d:prop><d:getetag>"$etag"</d:getetag>""")
                    if (vcard != null) append("""<card:address-data>${vcard.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</card:address-data>""")
                    append("""</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
                }
                append("</d:multistatus>")
            }
            return when {
                body.contains("sync-collection") -> MockResponse().setResponseCode(405)
                body.contains("addressbook-query") ->
                    MockResponse().setResponseCode(207).setBody(report(listOf(Triple("/dav/contacts/u1.vcf", "e1", ""), Triple("/dav/contacts/u2.vcf", "e2", ""))))
                body.contains("addressbook-multiget") -> {
                    assertEquals("0", req.getHeader("Depth"))
                    MockResponse().setResponseCode(207).setBody(report(listOf(Triple("/dav/contacts/u1.vcf", "e1", card1), Triple("/dav/contacts/u2.vcf", "e2", card2))))
                }
                else -> null
            }
        }
        return null
    }

    private fun useCarddavServer() {
        handler = { req -> carddavHandler(req) ?: MockResponse().setResponseCode(404) }
    }

    @Test
    fun 仅请求通讯录时执行通讯录同步且不触碰日历发现与拉取() = runBlocking {
        useCarddavServer()
        calendars.upsert(
            Calendar(
                id = "cal1", accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = "/dav/work/", displayName = "工作", remoteColor = null,
                localColor = null, isVisible = true, isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val report = engine().sync(SyncRequest(creds, categories = setOf(SyncCategory.CONTACTS)))

        val contactResult = report.categoryResults.getValue(SyncCategory.CONTACTS)
        assertTrue(contactResult.attempted)
        assertFalse(contactResult.skipped)
        assertEquals(1, contactResult.pulled)
        assertTrue(contactResult.issues.isEmpty())
        assertEquals(2, report.pulledInserted)
        assertTrue(report.errors.isEmpty())
        assertEquals(SyncCategoryResult(skipped = true), report.categoryResults[SyncCategory.EVENTS])
        assertNull(report.categoryResults[SyncCategory.TODOS])
        val ab = addressBooks.list().single()
        assertEquals(2, contacts.listByAddressBook(ab.id).size)
        // 日历未请求：既不做 CalDAV 发现，也不对已入库日历发 ctag / REPORT 请求
        val paths = recordedRequests.mapNotNull { it.requestUrl?.encodedPath }
        assertFalse(paths.any { it.contains("caldav") || it.contains("/dav/work/") })
        assertTrue(recordedRequests.none { it.method == "REPORT" && !it.body.clone().readUtf8().contains("addressbook") })
    }

    @Test
    fun 未注入通讯录引擎时通讯录类别如实标记为跳过() = runBlocking {
        val report = engine(withContacts = false).sync(SyncRequest(creds, categories = setOf(SyncCategory.CONTACTS)))
        assertEquals(SyncCategoryResult(skipped = true), report.categoryResults.getValue(SyncCategory.CONTACTS))
        assertEquals(SyncCategoryResult(skipped = true), report.categoryResults[SyncCategory.EVENTS])
        assertTrue(recordedRequests.isEmpty())
        assertTrue(addressBooks.list().isEmpty())
    }

    @Test
    fun 通讯录与日历同时请求时按类别分别汇报且合并计数() = runBlocking {
        useCarddavServer()
        val report = engine().sync(SyncRequest(creds, categories = setOf(SyncCategory.EVENTS, SyncCategory.CONTACTS)))
        assertTrue(report.categoryResults.getValue(SyncCategory.EVENTS).attempted)
        assertTrue(report.categoryResults.getValue(SyncCategory.CONTACTS).attempted)
        assertEquals(2, report.pulledInserted)
        // 日历发现路径在本服务器上不存在（404）：如实报告发现失败，但不影响通讯录结果
        assertFalse(report.issues.none { it.phase == SyncPhase.DISCOVERY })
        assertTrue(report.categoryResults.getValue(SyncCategory.CONTACTS).issues.isEmpty())
        assertEquals(1, addressBooks.list().size)
    }
}
