package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.ContactFields
import cn.vectory.calwidget.core.storage.ContactOutboxRepository
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.openInMemorySchema
import cn.vectory.calwidget.core.storage.ResourcePutResult
import cn.vectory.calwidget.core.storage.ResourceSafetyStore
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.ResourceTableSet
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.TagPairSource
import cn.vectory.calwidget.core.vcard.VcardEditor
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class ContactSyncEngineTest {

    private lateinit var server: MockWebServer
    private lateinit var db: SqlDatabase
    private lateinit var addressBooks: AddressBookRepository
    private lateinit var contacts: ContactRepository
    private lateinit var outbox: ContactOutboxRepository
    private lateinit var safety: ResourceSafetyStore
    private lateinit var creds: CalDavCredentials
    private lateinit var engine: ContactSyncEngine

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
        AccountRepository(db).upsert(
            Account(
                id = Account.SINGLE_ACCOUNT_ID,
                serverUrl = baseUrl,
                username = "u",
                displayName = "u",
                principalUrl = null,
                homeSetUrl = null,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            ),
        )
        addressBooks = AddressBookRepository(db)
        contacts = ContactRepository(db)
        outbox = ContactOutboxRepository(db)
        safety = ResourceSafetyStore(db, ResourceTableSet.CONTACT)

        val client = OkHttpCalDavClient(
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
        engine = ContactSyncEngine(
            client = client,
            db = db,
            addressBooks = addressBooks,
            contacts = contacts,
            outbox = outbox,
            safety = safety,
            multigetMaxItems = 2,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun vcard3(
        uid: String,
        fn: String,
        phone: String? = "13800138000",
        rev: String? = null,
    ): String = buildString {
        append("BEGIN:VCARD\r\n")
        append("VERSION:3.0\r\n")
        append("UID:$uid\r\n")
        append("FN:$fn\r\n")
        if (phone != null) append("TEL;TYPE=CELL:$phone\r\n")
        if (rev != null) append("REV:$rev\r\n")
        append("END:VCARD\r\n")
    }

    private fun discoveryXml(abPaths: List<Pair<String, String>>): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">""")
        for ((href, name) in abPaths) {
            append("""<d:response><d:href>$href</d:href><d:propstat><d:prop>""")
            append("""<d:displayname>$name</d:displayname>""")
            append("""<d:resourcetype><d:collection/><card:addressbook/></d:resourcetype>""")
            append("""<d:current-user-privilege-set><d:privilege><d:write/></d:privilege></d:current-user-privilege-set>""")
            append("""</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
        }
        append("""</d:multistatus>""")
    }

    private fun metaXml(href: String, ctag: String, token: String?): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:multistatus xmlns:d="DAV:" xmlns:cs="http://calendarserver.org/ns/">
          <d:response><d:href>$href</d:href><d:propstat><d:prop>
            <cs:getctag>$ctag</cs:getctag>
            ${token?.let { "<d:sync-token>$it</d:sync-token>" } ?: ""}
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        </d:multistatus>
    """.trimIndent()

    private fun reportXml(items: List<Triple<String, String?, String?>>, token: String? = null, deleted: List<String> = emptyList()): String =
        buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<d:multistatus xmlns:d="DAV:" xmlns:card="urn:ietf:params:xml:ns:carddav">""")
            for ((href, etag, body) in items) {
                append("""<d:response><d:href>$href</d:href><d:propstat><d:prop>""")
                if (etag != null) append("""<d:getetag>"$etag"</d:getetag>""")
                if (body != null) {
                    val escaped = body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    append("""<card:address-data>$escaped</card:address-data>""")
                }
                append("""</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            for (href in deleted) {
                append("""<d:response><d:href>$href</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>""")
            }
            if (token != null) append("""<d:sync-token>$token</d:sync-token>""")
            append("""</d:multistatus>""")
        }

    private fun respondDiscoveryAndMeta(abPath: String = "/dav/contacts/", name: String = "个人", ctag: String = "c1", token: String? = "t1", req: RecordedRequest): MockResponse? {
        val path = req.requestUrl?.encodedPath ?: ""
        val body = req.body.clone().readUtf8()
        if (req.method == "PROPFIND") {
            if (path.endsWith("/.well-known/carddav")) return MockResponse().setResponseCode(404)
            if (body.contains("getctag") && !body.contains("resourcetype")) {
                return MockResponse().setResponseCode(207).setBody(metaXml(abPath, ctag, token))
            }
            if (path == "/dav/" || path == abPath) {
                return MockResponse().setResponseCode(207).setBody(discoveryXml(listOf(abPath to name)))
            }
        }
        return null
    }

    @Test
    fun initialPullUsesDepth0MultigetAndSkipsWhenCtagUnchanged() = runBlocking {
        val card1 = vcard3("u1", "张三")
        val card2 = vcard3("u2", "李四")
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "tok-1", req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("sync-collection") ->
                        MockResponse().setResponseCode(405)
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(
                                listOf(
                                    Triple("/dav/contacts/u1.vcf", "e1", null),
                                    Triple("/dav/contacts/u2.vcf", "e2", null),
                                ),
                            ),
                        )
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") -> {
                        assertEquals("0", req.getHeader("Depth"))
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(
                                listOf(
                                    Triple("/dav/contacts/u1.vcf", "e1", card1),
                                    Triple("/dav/contacts/u2.vcf", "e2", card2),
                                ),
                            ),
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val r1 = engine.sync(creds)
        assertEquals(1, r1.addressBooksAdded)
        assertEquals(2, r1.pulledInserted)
        assertTrue(r1.errors.isEmpty())

        val ab = addressBooks.list().single()
        assertTrue(ab.initialized)
        assertEquals("c1", ab.ctag)
        assertEquals("tok-1", ab.syncToken)
        assertEquals(2, contacts.listByAddressBook(ab.id).size)

        // 第二轮 ctag + sync-token 未变 → 快速跳过（不发 REPORT）
        recordedRequests.clear()
        val r2 = engine.sync(creds)
        assertEquals(1, r2.skippedByCtag)
        assertTrue(recordedRequests.none { it.method == "REPORT" })
    }

    @Test
    fun syncTokenInvalidation403ClearsTokenViaCasAndFallsBackWithoutRestoringStaleToken() = runBlocking {
        val card = vcard3("u1", "王五")
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c2", token = null, req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("sync-collection") ->
                        MockResponse().setResponseCode(403)
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(listOf(Triple("/dav/contacts/u1.vcf", "e1", null)), token = null),
                        )
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(listOf(Triple("/dav/contacts/u1.vcf", "e1", card)), token = null),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // 先预置一个旧的已初始化通讯录
        addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1",
                accountId = "default",
                remoteUrl = "/dav/contacts/",
                displayName = "个人",
                isLocalReadonly = false,
                remoteReadonly = false,
                supportsSyncToken = true,
                ctag = "c1",
                syncToken = "expired-tok",
                initialized = true,
                sortOrder = 0,
                updatedAtMs = 1L,
            ),
        )

        val report = engine.sync(creds)
        assertEquals(1, report.pulledInserted)
        val ab = addressBooks.get("ab1")!!
        // 服务端未给出新 token → 绝不能把已清除的 expired-tok 写回
        assertNull(ab.syncToken)
        assertEquals("c2", ab.ctag)
        assertTrue(ab.initialized)
    }

    @Test
    fun multiget413BinarySplitsAndFallsBackToSingleGet() = runBlocking {
        val cards = (1..3).associate { i -> "/dav/contacts/u$i.vcf" to vcard3("u$i", "联系人$i") }
        var multigetCalls = 0
        var getCalls = 0
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(cards.keys.map { Triple(it, "e-${it.last()}", null) }),
                        )
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") -> {
                        multigetCalls++
                        MockResponse().setResponseCode(413)
                    }
                    req.method == "GET" -> {
                        getCalls++
                        val path = req.requestUrl!!.encodedPath
                        val body = cards[path]
                        if (body != null) MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-$getCalls\"").setBody(body)
                        else MockResponse().setResponseCode(404)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val report = engine.sync(creds)
        assertEquals(3, report.pulledInserted)
        assertTrue("应触发拆分与多次 multiget", multigetCalls >= 3)
        assertEquals(3, getCalls)
        assertTrue(addressBooks.list().single().initialized)
    }

    @Test
    fun quarantinesVcard4MissingUidAndMalformedWithoutCrashing() = runBlocking {
        val v4 = "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:v4-1\r\nFN:四版\r\nEND:VCARD\r\n"
        val noUid = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:无UID\r\nEND:VCARD\r\n"
        val broken = "NOT A VCARD"
        val good = vcard3("good-1", "正常人")
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(
                                listOf(
                                    Triple("/dav/contacts/v4.vcf", "e1", null),
                                    Triple("/dav/contacts/nouid.vcf", "e2", null),
                                    Triple("/dav/contacts/broken.vcf", "e3", null),
                                    Triple("/dav/contacts/good.vcf", "e4", null),
                                ),
                            ),
                        )
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") -> {
                        val all = listOf(
                            Triple("/dav/contacts/v4.vcf", "e1", v4),
                            Triple("/dav/contacts/nouid.vcf", "e2", noUid),
                            Triple("/dav/contacts/broken.vcf", "e3", broken),
                            Triple("/dav/contacts/good.vcf", "e4", good),
                        ).filter { reqBody.contains(it.first) }
                        MockResponse().setResponseCode(207).setBody(reportXml(all))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val report = engine.sync(creds)
        assertEquals(1, report.pulledInserted)
        assertEquals(3, report.pulledQuarantined)
        val ab = addressBooks.list().single()
        assertTrue(contacts.getByHref(ab.id, "/dav/contacts/v4.vcf")!!.isQuarantined)
        assertEquals("MISSING_UID", contacts.getByHref(ab.id, "/dav/contacts/nouid.vcf")!!.quarantineReason)
        assertTrue(contacts.getByHref(ab.id, "/dav/contacts/broken.vcf")!!.isQuarantined)
        assertFalse(contacts.getByHref(ab.id, "/dav/contacts/good.vcf")!!.isQuarantined)
    }

    @Test
    fun createMissingEtagFetchesGetAndUsesVcardContentType() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val v = vcard3("new-1", "新人")
        val created = contacts.insertLocal(ab.id, "new-1", "/dav/contacts/new-1.vcf", v, ContactFields(displayName = "新人"))

        var sawPutContentType: String? = null
        var sawIfNoneMatch: String? = null
        var getCalled = false
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> {
                    sawPutContentType = req.getHeader("Content-Type")
                    sawIfNoneMatch = req.getHeader("If-None-Match")
                    // 故意不返回 ETag
                    MockResponse().setResponseCode(201)
                }
                "GET" -> {
                    getCalled = true
                    MockResponse().setResponseCode(200).addHeader("ETag", "\"paired-1\"").setBody(v)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val report = engine.sync(creds)
        assertEquals(1, report.pushed)
        assertTrue(sawPutContentType?.startsWith("text/vcard") == true)
        assertEquals("*", sawIfNoneMatch)
        assertTrue(getCalled)
        val saved = contacts.get(created.id)!!
        assertEquals(ResourceSyncStatus.CLEAN, saved.syncStatus)
        assertEquals("paired-1", saved.etag)
        assertTrue(safety.isPairedStrongTag(created.id, "/dav/contacts/new-1.vcf", "paired-1"))
        assertNull(outbox.get(created.id))
    }

    @Test
    fun lostPutResponseRecoversViaGetOnNextSyncWithoutDuplicatePut() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val v = vcard3("lost-1", "断网")
        val created = contacts.insertLocal(ab.id, "lost-1", "/dav/contacts/lost-1.vcf", v, ContactFields(displayName = "断网"))

        // 第一轮：PUT 发包后断开连接（模拟服务端实际已落盘但响应丢失）
        var putCalls = 0
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> {
                    putCalls++
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r1 = engine.sync(creds)
        assertEquals(1, r1.pushRetrying)
        assertEquals(1, putCalls)
        assertTrue(safety.listPutAttempts(created.id).single().isUnknown)

        // 第二轮：重置退避后先 GET 发现匹配远端 → 结算 CONFIRMED & CLEAN，不重复 PUT
        db.transaction { it.exec("UPDATE contact_outbox SET next_attempt_at_ms = 0 WHERE contact_id = ?", created.id) }
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"server-e1\"").setBody(v)
                "PUT" -> {
                    putCalls++
                    MockResponse().setResponseCode(500)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r2 = engine.sync(creds)
        assertEquals(1, r2.pushed)
        assertEquals(1, putCalls)
        assertEquals(ResourcePutResult.CONFIRMED, safety.listPutAttempts(created.id).single().result)
        assertEquals(ResourceSyncStatus.CLEAN, contacts.get(created.id)!!.syncStatus)
        assertEquals("server-e1", contacts.get(created.id)!!.etag)
    }

    @Test
    fun update412SemanticSelfHealCompletesWhileRealConflictPreservesRemote() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val base = vcard3("self-1", "甲", phone = "100")
        val inserted = (contacts.upsertFromRemote(ab.id, "self-1", "/dav/contacts/self-1.vcf", "e1", base, VcardEditor.contentFingerprint(base)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        val edited = vcard3("self-1", "甲-新", phone = "200", rev = "20261220T000000Z")
        contacts.updateLocal(inserted.id, edited, ContactFields(displayName = "甲-新"))

        // 远端内容仅 REV / 行尾不同 → 语义等价自愈
        val equivalentRemote = vcard3("self-1", "甲-新", phone = "200", rev = "20261220T010101Z").replace("\r\n", "\n")
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> MockResponse().setResponseCode(412)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"e2\"").setBody(equivalentRemote)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r1 = engine.sync(creds)
        assertEquals(1, r1.pushed)
        assertEquals(0, r1.pushConflicts)
        assertEquals(ResourceSyncStatus.CLEAN, contacts.get(inserted.id)!!.syncStatus)
        assertEquals("e2", contacts.get(inserted.id)!!.etag)

        // 再次编辑遇真实冲突 → 保存远端快照，绝不覆盖本地
        val edited2 = vcard3("self-1", "甲-本地", phone = "300")
        val remoteConflict = vcard3("self-1", "甲-远端", phone = "400")
        contacts.updateLocal(inserted.id, edited2, ContactFields(displayName = "甲-本地"))
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> MockResponse().setResponseCode(412)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"e3\"").setBody(remoteConflict)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r2 = engine.sync(creds)
        assertEquals(1, r2.pushConflicts)
        val conflicted = contacts.get(inserted.id)!!
        assertEquals(ResourceSyncStatus.CONFLICT, conflicted.syncStatus)
        assertEquals("甲-本地", conflicted.displayName)
        assertEquals(remoteConflict, conflicted.conflictRemoteVcard)
        assertEquals("e3", conflicted.conflictRemoteEtag)
    }

    @Test
    fun keepLocalAfterConflictOverwritesTheRemoteVersionUserSaw() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val base = vcard3("keep-1", "乙", phone = "100")
        val inserted = (contacts.upsertFromRemote(ab.id, "keep-1", "/dav/contacts/keep-1.vcf", "e1", base, VcardEditor.contentFingerprint(base)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        val edited = vcard3("keep-1", "乙-本地", phone = "200")
        val remoteConflict = vcard3("keep-1", "乙-远端", phone = "400")
        contacts.updateLocal(inserted.id, edited, ContactFields(displayName = "乙-本地"))
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> MockResponse().setResponseCode(412)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"e3\"").setBody(remoteConflict)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r1 = engine.sync(creds)
        assertEquals(1, r1.pushConflicts)
        val conflicted = contacts.get(inserted.id)!!
        assertEquals(ResourceSyncStatus.CONFLICT, conflicted.syncStatus)

        // 用户选择「保留本地，覆盖服务器」：下一次同步必须以用户看过的远端 ETag 为条件真正发出 PUT
        contacts.resolveConflictKeepLocal(
            inserted.id,
            approvedRemoteContentFp = VcardEditor.contentFingerprint(remoteConflict),
        )
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, contacts.get(inserted.id)!!.syncStatus)
        recordedRequests.clear()
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> MockResponse().setResponseCode(204).addHeader("ETag", "\"e4\"")
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"e3\"").setBody(remoteConflict)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r2 = engine.sync(creds)
        assertEquals(1, r2.pushed)
        assertEquals(0, r2.pushConflicts)
        val kept = contacts.get(inserted.id)!!
        assertEquals(ResourceSyncStatus.CLEAN, kept.syncStatus)
        assertEquals("乙-本地", kept.displayName)
        assertEquals("e4", kept.etag)
        val put = recordedRequests.filter { it.method == "PUT" }.also { assertEquals(1, it.size) }.single()
        assertTrue(put.getHeader("If-Match")!!.contains("e3"))

        // 保护：用户裁决后、推送前远端又变了 → If-Match 失效，重新落冲突而不是盲写
        val remoteAgain = vcard3("keep-1", "乙-远端二", phone = "600")
        recordedRequests.clear()
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "PUT" -> MockResponse().setResponseCode(412)
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"e5\"").setBody(remoteAgain)
                else -> MockResponse().setResponseCode(404)
            }
        }
        contacts.updateLocal(inserted.id, vcard3("keep-1", "乙-再改", phone = "500"), ContactFields(displayName = "乙-再改"))
        val r3 = engine.sync(creds)
        assertEquals(1, r3.pushConflicts)
        val again = contacts.get(inserted.id)!!
        assertEquals(ResourceSyncStatus.CONFLICT, again.syncStatus)
        assertEquals("乙-再改", again.displayName)
        assertEquals(remoteAgain, again.conflictRemoteVcard)
        assertEquals("e5", again.conflictRemoteEtag)
    }

    @Test
    fun crossAddressBookMoveResumesSourceDeleteWithoutDuplicateTargetPut() = runBlocking {
        val abA = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "abA", accountId = "default", remoteUrl = "/dav/abA/", displayName = "A",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val abB = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "abB", accountId = "default", remoteUrl = "/dav/abB/", displayName = "B",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 1, updatedAtMs = 1L,
            ),
        )
        val v = vcard3("mv-1", "搬家")
        val inserted = (contacts.upsertFromRemote(abA.id, "mv-1", "/dav/abA/mv-1.vcf", "ea1", v, VcardEditor.contentFingerprint(v)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.updateLocal(inserted.id, v, ContactFields(displayName = "搬家"), targetAddressbookId = abB.id, targetHref = "/dav/abB/mv-1.vcf")

        var targetPutCount = 0
        var sourceDeleteCount = 0
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/carddav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(discoveryXml(listOf("/dav/abA/" to "A", "/dav/abB/" to "B")))
                req.method == "PROPFIND" && body.contains("getctag") ->
                    MockResponse().setResponseCode(207).setBody(metaXml(path, "c1", "t1"))
                req.method == "PUT" && path == "/dav/abB/mv-1.vcf" -> {
                    targetPutCount++
                    MockResponse().setResponseCode(201).addHeader("ETag", "\"eb1\"")
                }
                req.method == "DELETE" && path == "/dav/abA/mv-1.vcf" -> {
                    sourceDeleteCount++
                    assertEquals("\"ea1\"", req.getHeader("If-Match"))
                    MockResponse().setResponseCode(500)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val r1 = engine.sync(creds)
        assertEquals(1, targetPutCount)
        assertEquals(1, sourceDeleteCount)
        assertEquals(1, r1.pushRetrying)
        val pendingOp = outbox.get(inserted.id)!!
        assertTrue(pendingOp.isMoveCleanupOnly)
        assertEquals("/dav/abB/mv-1.vcf", pendingOp.confirmedTargetHref)

        // 第二轮：源 DELETE 成功 → 绝不再次 PUT 目标
        db.transaction { it.exec("UPDATE contact_outbox SET next_attempt_at_ms = 0 WHERE contact_id = ?", inserted.id) }
        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/carddav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(discoveryXml(listOf("/dav/abA/" to "A", "/dav/abB/" to "B")))
                req.method == "PROPFIND" && body.contains("getctag") ->
                    MockResponse().setResponseCode(207).setBody(metaXml(path, "c1", "t1"))
                req.method == "PUT" -> {
                    targetPutCount++
                    MockResponse().setResponseCode(500)
                }
                req.method == "DELETE" && path == "/dav/abA/mv-1.vcf" -> {
                    sourceDeleteCount++
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r2 = engine.sync(creds)
        assertEquals(1, r2.pushed)
        assertEquals(1, targetPutCount)
        assertEquals(2, sourceDeleteCount)
        val moved = contacts.get(inserted.id)!!
        assertEquals(abB.id, moved.addressbookId)
        assertEquals("/dav/abB/mv-1.vcf", moved.remoteHref)
        assertEquals("eb1", moved.etag)
        assertEquals(ResourceSyncStatus.CLEAN, moved.syncStatus)
        assertNull(outbox.get(inserted.id))
    }

    @Test
    fun deleteWithWeakEtagReverifiesStrongEtagBeforeDeleting() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val v = vcard3("del-1", "待删")
        val inserted = (contacts.upsertFromRemote(ab.id, "del-1", "/dav/contacts/del-1.vcf", "W/\"weak-1\"", v, "") as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.markDeletedLocal(inserted.id)

        var sawGet = false
        var sawDeleteIfMatch: String? = null
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "GET" -> {
                    sawGet = true
                    MockResponse().setResponseCode(200).addHeader("ETag", "\"strong-1\"").setBody(v)
                }
                "DELETE" -> {
                    sawDeleteIfMatch = req.getHeader("If-Match")
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val report = engine.sync(creds)
        assertEquals(1, report.pushed)
        assertTrue(sawGet)
        assertEquals("\"strong-1\"", sawDeleteIfMatch)
        assertNull(contacts.get(inserted.id))
        assertNull(outbox.get(inserted.id))
    }

    @Test
    fun p1_1_mismatchedTagPairFingerprintReverifiesAndUnknownDeleteIsBlocked() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        // 1) tag_pairs 指纹与基线不一致 → UPDATE 必须先 GET 复核
        val base = vcard3("fp-1", "旧版", phone = "111")
        val edited = vcard3("fp-1", "新版", phone = "222")
        val c1 = (contacts.upsertFromRemote(ab.id, "fp-1", "/dav/contacts/fp-1.vcf", "e1", base, "wrong-fp") as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.updateLocal(c1.id, edited, ContactFields(displayName = "新版"))
        var sawGetForFp = false
        var sawPutForFp = false
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when {
                req.method == "GET" && req.requestUrl?.encodedPath == "/dav/contacts/fp-1.vcf" -> {
                    sawGetForFp = true
                    MockResponse().setResponseCode(200).addHeader("ETag", "\"e1\"").setBody(base)
                }
                req.method == "PUT" && req.requestUrl?.encodedPath == "/dav/contacts/fp-1.vcf" -> {
                    sawPutForFp = true
                    MockResponse().setResponseCode(204).addHeader("ETag", "\"e2\"")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r1 = engine.sync(creds)
        assertTrue(sawGetForFp)
        assertTrue(sawPutForFp)
        assertEquals(1, r1.pushed)

        // 2) DELETE 前存在 UNKNOWN 尝试 → 严禁确认尝试或发出 DELETE
        val v2 = vcard3("unk-del", "待核")
        val c2 = (contacts.upsertFromRemote(ab.id, "unk-del", "/dav/contacts/unk-del.vcf", "ed1", v2, VcardEditor.contentFingerprint(v2)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.markDeletedLocal(c2.id)
        val delOp = outbox.get(c2.id)!!
        safety.recordPutAttempt(c2.id, delOp.generation, cn.vectory.calwidget.core.storage.ResourceOpKind.UPDATE, ab.id, "/dav/contacts/unk-del.vcf", v2, c2.version, cn.vectory.calwidget.core.storage.PutAttemptCond.IF_MATCH, "ed1")
        var deleteSent = false
        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "DELETE" -> {
                    deleteSent = true
                    MockResponse().setResponseCode(204)
                }
                "GET" -> MockResponse().setResponseCode(200).addHeader("ETag", "\"ed1\"").setBody(v2)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val r2 = engine.sync(creds)
        assertFalse(deleteSent)
        assertEquals(1, r2.pushRetrying)
        assertTrue(safety.listPutAttempts(c2.id).single().isUnknown)
        assertNotNull(contacts.get(c2.id))
    }

    @Test
    fun p1_2_moveResumePreservesLocalEditMadeDuringCleanupBackoff() = runBlocking {
        val abA = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "abA", accountId = "default", remoteUrl = "/dav/abA/", displayName = "A",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val abB = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "abB", accountId = "default", remoteUrl = "/dav/abB/", displayName = "B",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 1, updatedAtMs = 1L,
            ),
        )
        val v1 = vcard3("mv-edit", "初始")
        val inserted = (contacts.upsertFromRemote(abA.id, "mv-edit", "/dav/abA/mv-edit.vcf", "ea1", v1, VcardEditor.contentFingerprint(v1)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.updateLocal(inserted.id, v1, ContactFields(displayName = "初始"), targetAddressbookId = abB.id, targetHref = "/dav/abB/mv-edit.vcf")

        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/carddav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(discoveryXml(listOf("/dav/abA/" to "A", "/dav/abB/" to "B")))
                req.method == "PROPFIND" && body.contains("getctag") ->
                    MockResponse().setResponseCode(207).setBody(metaXml(path, "c1", "t1"))
                req.method == "PUT" && path == "/dav/abB/mv-edit.vcf" -> MockResponse().setResponseCode(201).addHeader("ETag", "\"eb1\"")
                req.method == "DELETE" && path == "/dav/abA/mv-edit.vcf" -> MockResponse().setResponseCode(500)
                else -> MockResponse().setResponseCode(404)
            }
        }
        engine.sync(creds)
        assertTrue(outbox.get(inserted.id)!!.isMoveCleanupOnly)

        // 源清理退避期间用户继续编辑
        val v2 = vcard3("mv-edit", "清理期间新修改", phone = "999")
        contacts.updateLocal(inserted.id, v2, ContactFields(displayName = "清理期间新修改"), targetAddressbookId = abB.id)
        db.transaction { it.exec("UPDATE contact_outbox SET next_attempt_at_ms = 0 WHERE contact_id = ?", inserted.id) }

        handler = { req ->
            val path = req.requestUrl?.encodedPath ?: ""
            val body = req.body.clone().readUtf8()
            when {
                req.method == "PROPFIND" && path.endsWith("/.well-known/carddav") -> MockResponse().setResponseCode(404)
                req.method == "PROPFIND" && body.contains("resourcetype") ->
                    MockResponse().setResponseCode(207).setBody(discoveryXml(listOf("/dav/abA/" to "A", "/dav/abB/" to "B")))
                req.method == "PROPFIND" && body.contains("getctag") ->
                    MockResponse().setResponseCode(207).setBody(metaXml(path, "c1", "t1"))
                req.method == "DELETE" && path == "/dav/abA/mv-edit.vcf" -> MockResponse().setResponseCode(204)
                else -> MockResponse().setResponseCode(404)
            }
        }
        engine.sync(creds)
        val after = contacts.get(inserted.id)!!
        assertEquals(ResourceSyncStatus.MODIFIED_LOCAL, after.syncStatus)
        assertEquals("清理期间新修改", after.displayName)
        assertEquals(abB.id, after.addressbookId)
        assertEquals("/dav/abB/mv-edit.vcf", after.remoteHref)
        val nextOp = outbox.get(inserted.id)!!
        assertEquals(cn.vectory.calwidget.core.storage.ResourceOpKind.UPDATE, nextOp.opKind)
        assertEquals("/dav/abB/mv-edit.vcf", nextOp.targetHref)
    }

    @Test
    fun p1_3_deleteHttp202IsTreatedAsPendingNotDeleted() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "t1", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val v = vcard3("del-202", "异步删")
        val inserted = (contacts.upsertFromRemote(ab.id, "del-202", "/dav/contacts/del-202.vcf", "e202", v, VcardEditor.contentFingerprint(v)) as cn.vectory.calwidget.core.storage.ContactUpsertResult.Inserted).contact
        contacts.markDeletedLocal(inserted.id)

        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c1", token = "t1", req = req) ?: when (req.method) {
                "DELETE" -> MockResponse().setResponseCode(202)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val report = engine.sync(creds)
        assertEquals(0, report.pushed)
        assertEquals(1, report.pushRetrying)
        assertNotNull(contacts.get(inserted.id))
        val pending = outbox.get(inserted.id)!!
        assertFalse(pending.sourceDeleted)
        assertEquals("e202", pending.sourceDeleteEtag)
    }

    @Test
    fun p1_4_invalidatedSyncTokenIsNotRestoredFromPreClearPropfind() = runBlocking {
        addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = true,
                ctag = "c1", syncToken = "expired-tok", initialized = true, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val card = vcard3("u1", "王五")
        handler = { req ->
            // PROPFIND 仍返回同一个失效 token "expired-tok"
            respondDiscoveryAndMeta(ctag = "c2", token = "expired-tok", req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("sync-collection") -> MockResponse().setResponseCode(403)
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(reportXml(listOf(Triple("/dav/contacts/u1.vcf", "e1", null))))
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") ->
                        MockResponse().setResponseCode(207).setBody(reportXml(listOf(Triple("/dav/contacts/u1.vcf", "e1", card))))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        engine.sync(creds)
        val ab = addressBooks.get("ab1")!!
        assertNull("绝不能写回已失效的 expired-tok", ab.syncToken)
        assertEquals("c2", ab.ctag)
    }

    @Test
    fun p1_5_multigetIgnoresOutOfBatchEntriesAndHoldsCursor() = runBlocking {
        val ab = addressBooks.upsert(
            cn.vectory.calwidget.core.storage.AddressBookRecord(
                id = "ab1", accountId = "default", remoteUrl = "/dav/contacts/", displayName = "个人",
                isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = false,
                ctag = "c1", syncToken = null, initialized = false, sortOrder = 0, updatedAtMs = 1L,
            ),
        )
        val keep = vcard3("keep", "保留")
        val target = vcard3("target", "目标")
        val rogue = vcard3("rogue", "越界")
        contacts.upsertFromRemote(ab.id, "keep", "/dav/contacts/keep.vcf", "ek1", keep, VcardEditor.contentFingerprint(keep))

        handler = { req ->
            respondDiscoveryAndMeta(ctag = "c2", token = null, req = req) ?: run {
                val reqBody = req.body.clone().readUtf8()
                when {
                    req.method == "REPORT" && reqBody.contains("addressbook-query") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(
                                listOf(
                                    Triple("/dav/contacts/keep.vcf", "ek1", null),
                                    Triple("/dav/contacts/target.vcf", "et1", null),
                                ),
                            ),
                        )
                    req.method == "REPORT" && reqBody.contains("addressbook-multiget") ->
                        MockResponse().setResponseCode(207).setBody(
                            reportXml(
                                listOf(
                                    Triple("/dav/contacts/target.vcf", "et1", target),
                                    Triple("/dav/contacts/rogue.vcf", "er1", rogue),
                                ),
                                deleted = listOf("/dav/contacts/keep.vcf"),
                            ),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        engine.sync(creds)
        assertNotNull("越界 404 不得删除未请求的本地联系人", contacts.getByHref(ab.id, "/dav/contacts/keep.vcf"))
        assertNull("越界正文不得写入当前通讯录", contacts.getByHref(ab.id, "/dav/contacts/rogue.vcf"))
        assertNotNull(contacts.getByHref(ab.id, "/dav/contacts/target.vcf"))
        assertFalse("存在越界响应条目时必须扣住游标", addressBooks.get("ab1")!!.initialized)
    }
}
