package cn.vectory.calwidget.core.caldav

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookDisplayStore
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.ResourceSafetyStore
import cn.vectory.calwidget.core.storage.ResourceTableSet
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.openInMemorySchema
import cn.vectory.calwidget.core.sync.ContactSyncEngine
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
import java.util.concurrent.TimeUnit

/**
 * 地址簿显隐与本地配色只影响应用展示（契约 §4）：隐藏的地址簿仍参与 CardDAV 同步链与系统联系人镜像链的数据来源，
 * 重新发现也不得覆盖本地值。放在 core/caldav 测试目录是因为本车道只拥有该目录；被测对象是 [ContactSyncEngine] 与 [AddressBookRepository]。
 */
class HiddenAddressBookSyncCoverageTest {

    private lateinit var server: MockWebServer
    private lateinit var db: SqlDatabase
    private lateinit var addressBooks: AddressBookRepository
    private lateinit var contacts: ContactRepository
    private lateinit var creds: CalDavCredentials
    private lateinit var engine: ContactSyncEngine
    private var ctag = "c1"
    private val recordedRequests = mutableListOf<RecordedRequest>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests += request
                return respond(request)
            }
        }
        server.start()
        val baseUrl = server.url("/dav/").toString()
        creds = CalDavCredentials(baseUrl, "u", "p")
        db = openInMemorySchema()
        AccountRepository(db).upsert(
            Account(id = Account.SINGLE_ACCOUNT_ID, serverUrl = baseUrl, username = "u", displayName = "u", principalUrl = null, homeSetUrl = null, createdAtMs = 1L, updatedAtMs = 1L),
        )
        addressBooks = AddressBookRepository(db)
        contacts = ContactRepository(db)
        engine = ContactSyncEngine(
            client = OkHttpCalDavClient(
                serverUrl = baseUrl,
                username = "u",
                password = "p",
                httpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            ),
            db = db,
            addressBooks = addressBooks,
            contacts = contacts,
            outbox = ContactOutboxRepository(db),
            safety = ResourceSafetyStore(db, ResourceTableSet.CONTACT),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun vcard(uid: String, fn: String): String = "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:$uid\r\nFN:$fn\r\nTEL;TYPE=CELL:13800138000\r\nEND:VCARD\r\n"

    private fun respond(req: RecordedRequest): MockResponse {
        val path = req.requestUrl?.encodedPath ?: ""
        val body = req.body.clone().readUtf8()
        val etag = "\"e-$ctag\""
        val xml = StringBuilder("""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav" xmlns:cs="http://calendarserver.org/ns/">""")
        when {
            req.method == "PROPFIND" && body.contains("getctag") && !body.contains("resourcetype") -> {
                xml.append("""<d:response><d:href>/dav/contacts/</d:href><d:propstat><d:prop><cs:getctag>$ctag</cs:getctag><d:sync-token>tok-$ctag</d:sync-token></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            req.method == "PROPFIND" -> {
                xml.append("""<d:response><d:href>/dav/contacts/</d:href><d:propstat><d:prop><d:displayname>个人</d:displayname><d:resourcetype><d:collection/><card:addressbook/></d:resourcetype><d:current-user-privilege-set><d:privilege><d:write/></d:privilege></d:current-user-privilege-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            req.method == "REPORT" && body.contains("sync-collection") -> return MockResponse().setResponseCode(405)
            req.method == "REPORT" && body.contains("addressbook-query") -> {
                xml.append("""<d:response><d:href>/dav/contacts/u1.vcf</d:href><d:propstat><d:prop><d:getetag>$etag</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            req.method == "REPORT" && body.contains("addressbook-multiget") -> {
                val escaped = vcard("u1", "张三").replace("&", "&amp;").replace("<", "&lt;")
                xml.append("""<d:response><d:href>/dav/contacts/u1.vcf</d:href><d:propstat><d:prop><d:getetag>$etag</d:getetag><card:address-data>$escaped</card:address-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            else -> return MockResponse().setResponseCode(404)
        }
        xml.append("</d:multistatus>")
        return MockResponse().setResponseCode(207).setBody(xml.toString())
    }

    @Test
    fun `隐藏并配色的地址簿仍参与 CardDAV 同步链且重新发现保留本地值`() = runBlocking {
        val first = engine.sync(creds)
        assertEquals(1, first.addressBooksAdded)
        assertEquals(1, first.pulledInserted)
        val book = addressBooks.list().single()
        assertTrue(book.isVisible)
        assertNull(book.localColor)

        // 仅影响展示：隐藏 + 本地配色
        addressBooks.updateVisibility(book.id, false)
        addressBooks.updateLocalColor(book.id, "#335577")
        val hidden = addressBooks.list().single()
        assertFalse(hidden.isVisible)
        assertEquals("#335577", hidden.localColor)

        // 服务器 ctag 变化：隐藏的地址簿照常走 discovery → meta → multiget
        recordedRequests.clear()
        ctag = "c2"
        val second = engine.sync(creds)
        assertTrue(second.errors.isEmpty())
        assertEquals(0, second.skippedByCtag)
        assertTrue(recordedRequests.any { it.method == "REPORT" && it.body.clone().readUtf8().contains("addressbook-multiget") })
        assertEquals(1, contacts.listByAddressBook(book.id).size)

        // 重新发现（upsert）不得覆盖本地显隐与配色
        val after = addressBooks.list().single()
        assertEquals(book.id, after.id)
        assertFalse(after.isVisible)
        assertEquals("#335577", after.localColor)
        assertEquals("c2", after.ctag)

        // 颜色 null 恢复默认
        val reset = addressBooks.updateLocalColor(book.id, null)
        assertNull(reset?.localColor)
        assertNull(addressBooks.list().single().localColor)
    }

    @Test
    fun `隐藏地址簿仍在地址簿列表中（系统联系人镜像链与 CardDAV 链共用的数据来源）`() {
        val store: AddressBookDisplayStore = addressBooks
        db.transaction { tx ->
            tx.exec(
                "INSERT INTO addressbooks (id, account_id, remote_url, display_name, is_local_readonly, remote_readonly, supports_sync_token, ctag, sync_token, initialized, sort_order, updated_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "ab-1", Account.SINGLE_ACCOUNT_ID, "https://dav.example/contacts/a/", "可见", 0, 0, 1, null, null, 1, 0, 1L,
            )
            tx.exec(
                "INSERT INTO addressbooks (id, account_id, remote_url, display_name, is_local_readonly, remote_readonly, supports_sync_token, ctag, sync_token, initialized, sort_order, updated_at_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "ab-2", Account.SINGLE_ACCOUNT_ID, "https://dav.example/contacts/b/", "隐藏", 0, 0, 1, null, null, 1, 1, 1L,
            )
        }
        assertFalse(store.updateVisibility("ab-2", false)!!.isVisible)
        assertEquals("#ABCDEF", store.updateLocalColor("ab-2", "#ABCDEF")?.localColor)

        // SystemContactsBridge（app/syncadapter）与 ContactSyncEngine 都只用 AddressBookRepository.list()：隐藏地址簿必须仍在列表里
        assertEquals(listOf("ab-1", "ab-2"), addressBooks.list().map { it.id })
        assertEquals("https://dav.example/contacts/b/", store.getByRemoteUrl("https://dav.example/contacts/b/")?.remoteUrl)
    }
}
