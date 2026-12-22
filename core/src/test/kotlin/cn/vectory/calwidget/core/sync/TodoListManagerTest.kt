package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalendarCollectionClient
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.caldav.davMultistatus
import cn.vectory.calwidget.core.caldav.davResponse
import cn.vectory.calwidget.core.caldav.mockXml
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.storage.TodoFields
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.storage.TestDb
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 按谓词路由的 Dispatcher；后注册的规则覆盖先注册的，未匹配一律 404（响应按请求时求值，便于在同一用例里切换服务端行为）。 */
private class ListRouter : Dispatcher() {
    private val rules = mutableListOf<Pair<(RecordedRequest) -> Boolean, () -> MockResponse>>()

    fun on(predicate: (RecordedRequest) -> Boolean, response: () -> MockResponse) {
        rules += Pair(predicate, response)
    }

    fun onRequest(predicate: (RecordedRequest) -> Boolean, response: (RecordedRequest) -> MockResponse) {
        on(predicate) { response(lastRequest!!) }
    }

    fun on(method: String, path: String, depth: Int? = null, bodyContains: String? = null, response: () -> MockResponse) {
        on({ r: RecordedRequest ->
            r.method == method && r.path == path &&
                (depth == null || r.getHeader("Depth") == depth.toString()) &&
                (bodyContains == null || r.body.clone().readUtf8().contains(bodyContains))
        }, response)
    }

    private var lastRequest: RecordedRequest? = null

    override fun dispatch(request: RecordedRequest): MockResponse {
        lastRequest = request
        val body = request.body.clone().readUtf8()
        val matched = rules.lastOrNull { (matches, _) -> matches(request) }
            ?: return MockResponse().setResponseCode(404).setBody("未匹配的请求：${request.method} ${request.path} Depth=${request.getHeader("Depth")} $body")
        return matched.second()
    }
}

private class FakeSettings(
    var value: AppSettings = AppSettings(todosServerSyncEnabled = true, defaultTodoCalendarId = "L2"),
) : TodoListSettings {
    var failRegistration = false
    var failClear = false
    val registrations = mutableListOf<Pair<PendingTodoListCreate?, PendingTodoListCreate?>>()

    override suspend fun current(): AppSettings = value

    override suspend fun compareAndSetPending(expected: PendingTodoListCreate?, next: PendingTodoListCreate?): Boolean {
        registrations += expected to next
        if (expected == null && next != null && failRegistration) return false
        if (next == null && failClear) return false
        if (value.pendingTodoListCreate != expected) return false
        value = value.copy(pendingTodoListCreate = next)
        return true
    }
}

class TodoListManagerTest {
    private lateinit var server: MockWebServer
    private lateinit var router: ListRouter
    private val username = "mar"
    private val password = "s3cret-pass"
    private val base get() = server.url("/").toString()
    private lateinit var h: TestDb
    private val settings = FakeSettings()
    private lateinit var coordinator: SyncCoordinator
    private lateinit var manager: DefaultTodoListManager
    private lateinit var todos: TodoRepository
    private lateinit var outbox: TodoOutboxRepository
    private lateinit var recurrences: TodoRecurrenceOpRepository
    private val effects = mutableListOf<Pair<String, Boolean>>()
    private var online = true
    private val creds get() = CalDavCredentials(base, username, password)
    /** 为 true 时传输层在 DELETE 发送瞬间抛出非 CalDav 异常（模拟底层库崩溃 / 取消），请求已被服务端收到。 */
    private var explodeDelete = false

    private val calType = "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
    private val listA get() = base + "calendars/todo-a/"
    private val listB get() = base + "calendars/todo-b/"

    private fun comps(vararg names: String) =
        "<c:supported-calendar-component-set>${names.joinToString("") { "<c:comp name=\"$it\"/>" }}</c:supported-calendar-component-set>"

    private fun privileges(vararg names: String) =
        "<d:current-user-privilege-set><d:privilege>${names.joinToString("") { "<d:$it/>" }}</d:privilege></d:current-user-privilege-set>"

    private fun intent(href: String, name: String) =
        PendingTodoListCreate(href = href, name = name, createdAtMs = h.now, accountGeneration = 1)

    private fun evidence(href: String, name: String, etag: String? = "\"etag-1\"", components: List<String> = listOf("VTODO")) =
        davResponse(href, calType, "<d:displayname>$name</d:displayname>", comps(*components.toTypedArray()), privileges("bind", "unbind"),
            etag?.let { "<d:getetag>$it</d:getetag>" } ?: "")

    private fun listing(href: String, vararg members: String) = davMultistatus(evidence(href, "工作"), *members)

    /** 发现链：well-known 直达 principal，principal 声明唯一家目录 [/calendars/]；家目录成员由 [homeChildren] 决定。 */
    private var homeChildren: () -> String = { "" }

    private fun stubHome() {
        router.on("PROPFIND", "/.well-known/caldav", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/.well-known/caldav/", "<d:current-user-principal><d:href>/principals/mar/</d:href></d:current-user-principal>")))
        }
        router.on("PROPFIND", "/principals/mar/", depth = 0, bodyContains = "calendar-home-set") {
            mockXml(body = davMultistatus(davResponse("/principals/mar/", "<c:calendar-home-set><d:href>/calendars/</d:href></c:calendar-home-set>")))
        }
        router.on("PROPFIND", "/calendars/", depth = 1) {
            mockXml(body = davMultistatus(davResponse("/calendars/", "<d:resourcetype><d:collection/></d:resourcetype>", privileges("bind", "unbind")) + homeChildren()))
        }
    }

    private fun explodingDeleteClient(real: CalendarCollectionClient): CalendarCollectionClient =
        object : CalendarCollectionClient by real {
            override suspend fun deleteCollection(url: String, ifMatchEtag: String?): DavResponse {
                if (explodeDelete) {
                    // 先让真实请求抵达服务端（服务端已记录 DELETE），再在读取响应前失败
                    real.deleteCollection(url, ifMatchEtag)
                    throw IllegalStateException("transport exploded")
                }
                return real.deleteCollection(url, ifMatchEtag)
            }
        }

    private fun listRow(id: String, url: String, name: String): Calendar = Calendar(
        id = id, accountId = SINGLE_ACCOUNT_ID, remoteUrl = url, displayName = name, remoteColor = null, localColor = null,
        isVisible = true, isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = false, ctag = null, syncToken = null,
        sortOrder = 0, updatedAtMs = 0L, declaredComponents = DeclaredComponents.VTODO_ONLY, eventsEnabled = false, todosEnabled = true,
        eventsInitialized = true, todosInitialized = true, todoCompat = TodoCompat.OFF,
    )

    @Before
    fun setUp() {
        router = ListRouter()
        server = MockWebServer().apply { dispatcher = router }
        server.start()
        h = TestDb()
        h.accounts.upsert(Account(SINGLE_ACCOUNT_ID, base, username, "Mar", null, base + "calendars/", 0L, 0L))
        h.calendars.upsert(listRow("L1", listA, "工作"))
        h.calendars.upsert(listRow("L2", listB, "生活"))
        todos = TodoRepository(h.db, clock = { h.now })
        outbox = TodoOutboxRepository(h.db) { h.now }
        recurrences = TodoRecurrenceOpRepository(h.db) { h.now }
        coordinator = SyncCoordinator(NoopEngine, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        coordinator.listEffects = TodoListEffects { id, initial -> effects += id to initial }
        manager = DefaultTodoListManager(
            coordinator = coordinator, settings = settings, accounts = h.accounts, calendars = h.calendars,
            todos = todos, outbox = outbox, recurrences = recurrences, db = h.db,
            client = explodingDeleteClient(OkHttpCalDavClient(base, username, password)), credentials = { creds },
            isOnline = { online }, clock = { h.now },
        )
        stubHome()
        // 两个既有清单的 Depth 0 证据
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作", components = listOf("VTODO")))) }
        router.on("PROPFIND", "/calendars/todo-b/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-b/", "生活", components = listOf("VTODO")))) }
        homeChildren = { davCollection("/calendars/todo-a/", "工作") + davCollection("/calendars/todo-b/", "生活") }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recordedRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(200, TimeUnit.MILLISECONDS) }.toList()

    private fun writes(requests: List<RecordedRequest>) =
        requests.filter { it.method in setOf("MKCALENDAR", "MKCOL", "PROPPATCH", "DELETE") }

    private fun target(id: String = "L1"): ListTarget {
        val row = h.calendars.get(id)!!
        return ListTarget(SINGLE_ACCOUNT_ID, 1, row.id, row.remoteUrl, row.displayName, row.remoteReadonly)
    }

    private fun davCollection(href: String, name: String): String =
        davResponse(href, "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>", "<d:displayname>$name</d:displayname>")

    private object NoopEngine : SyncEngine {
        override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = SyncReport()
    }

    // ---- 创建 ----

    @Test
    fun `登记失败绝不发包`() = runTest {
        settings.failRegistration = true

        val result = manager.createList("工作")

        assertTrue(result is ListResult.NeedsReview)
        val (expected, next) = settings.registrations.single()
        assertNull(expected)
        assertEquals("工作", next?.name)
        assertEquals("/calendars/todo-", next?.href?.take(16))
        assertTrue(writes(recordedRequests()).isEmpty())
        assertNull(settings.value.pendingTodoListCreate)
    }

    @Test
    fun `正常创建：MKCALENDAR 后回读证实 ONLY 才注册并清待决`() = runTest {
        router.on({ r -> r.method == "MKCALENDAR" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(201) }
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { r ->
            mockXml(body = davMultistatus(evidence(r.path!!, "工作", components = listOf("VTODO"))))
        }

        val result = manager.createList("工作")

        val success = result as ListResult.Success
        val row = h.calendars.get(success.calendarId)!!
        assertEquals(DeclaredComponents.VTODO_ONLY, row.declaredComponents)
        assertTrue(row.todosEnabled)
        assertFalse(row.eventsEnabled)
        assertEquals(TodoCompat.OFF, row.todoCompat)
        assertFalse(row.eventsInitialized)
        assertFalse(row.todosInitialized)
        assertEquals("工作", row.displayName)
        assertNull(settings.value.pendingTodoListCreate)
        assertEquals(listOf(success.calendarId to true), effects)
        val mk = writes(recordedRequests()).single()
        assertEquals("MKCALENDAR", mk.method)
        assertTrue(mk.body.readUtf8().contains("<c:comp name=\"VTODO\"/>"))
    }

    @Test
    fun `响应丢失后核实缺席：保留意图并提示重试创建；重试仅原名称原路径`() = runTest {
        var created = false
        router.on({ r -> r.method == "MKCALENDAR" }) { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START) }
        // 同路径 Depth 0 核实：服务器尚未创建 → 404；重试的 MKCALENDAR 成功后 → ONLY 证据
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { r ->
            if (created) mockXml(body = davMultistatus(evidence(r.path!!, "工作"))) else MockResponse().setResponseCode(404)
        }

        val lost = manager.createList("工作")

        assertEquals(ListResult.Failure(ListFailure.RETRY_CREATE), lost)
        val pending = settings.value.pendingTodoListCreate
        assertNotNull(pending)
        val href = pending!!.href
        assertEquals("/calendars/", href.substring(0, "/calendars/".length))
        val firstHref = href
        fun journal() = h.db.query("SELECT remote_url FROM todo_list_ops WHERE kind = 'CREATE'") { it.string(0) }
        assertEquals(listOf(href), journal())
        settings.value = settings.value.copy(pendingTodoListCreate = null)
        assertTrue(manager.createList("另一份") is ListResult.NeedsReview)
        assertEquals(pending, settings.value.pendingTodoListCreate)
        settings.value = settings.value.copy(pendingTodoListCreate = pending.copy(name = ""))
        assertTrue(manager.recoverPendingCreate() is ListResult.NeedsReview)
        assertEquals(pending, settings.value.pendingTodoListCreate)
        assertEquals(ListResult.Failure(ListFailure.RETRY_CREATE), manager.recoverPendingCreate())
        assertEquals(listOf(href), journal())

        // 名称不同：不发包
        val renamed = manager.createList("其他", retry = true)
        assertEquals(ListResult.Failure(ListFailure.CHANGED), renamed)
        val firstAttempt = writes(recordedRequests())
        assertEquals(listOf("MKCALENDAR"), firstAttempt.map { it.method })
        assertEquals(firstHref, settings.value.pendingTodoListCreate?.href)

        // 原名称、原路径：MKCALENDAR 201 → 回读 ONLY → 注册（与首次尝试同一路径）
        router.on({ r -> r.method == "MKCALENDAR" }) {
            created = true
            MockResponse().setResponseCode(201)
        }
        val retry = manager.createList("工作", retry = true)

        assertTrue(retry.toString(), retry is ListResult.Success)
        val writes_all = firstAttempt + writes(recordedRequests())
        assertEquals(listOf("MKCALENDAR", "MKCALENDAR"), writes_all.map { it.method })
        assertEquals(firstHref, writes_all[0].path)
        assertEquals(writes_all[0].path, writes_all[1].path)
        assertTrue(journal().isEmpty())
        assertNull("重试成功后应清掉意图", settings.value.pendingTodoListCreate)
    }

    @Test
    fun `已有待决意图时正常创建不另建第二路径`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-x/", "工作"))

        val result = manager.createList("工作")

        assertTrue(result is ListResult.NeedsReview)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `创建 403 → DENIED 且核实未创建后清意图；423 → LOCKED`() = runTest {
        router.on({ r -> r.method == "MKCALENDAR" }) { MockResponse().setResponseCode(403) }
        router.on({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(404) }

        val denied = manager.createList("工作")

        assertEquals(ListResult.Failure(ListFailure.DENIED), denied)
        assertNull("明确拒绝且核实未创建：清掉意图", settings.value.pendingTodoListCreate)
        recordedRequests()

        router.on({ r -> r.method == "MKCALENDAR" }) { MockResponse().setResponseCode(423) }
        val locked = manager.createList("工作")
        assertEquals(ListResult.Failure(ListFailure.LOCKED), locked)
        assertNull(settings.value.pendingTodoListCreate)
    }

    @Test
    fun `MKCALENDAR 405 且未宣告 extended-mkcol → UNSUPPORTED，不发 MKCOL`() = runTest {
        router.on("OPTIONS", "/calendars/") { MockResponse().setResponseCode(200).setHeader("DAV", "1, 2, 3, calendar-access") }
        router.on({ r -> r.method == "MKCALENDAR" }) { MockResponse().setResponseCode(405) }
        router.on({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(404) }

        val result = manager.createList("工作")

        assertEquals(ListResult.Failure(ListFailure.UNSUPPORTED), result)
        val methods = writes(recordedRequests()).map { it.method }
        assertEquals(listOf("MKCALENDAR"), methods)
        assertNull(settings.value.pendingTodoListCreate)
    }

    // ---- 改名 ----

    @Test
    fun `改名返回 202 且回读旧名时持久保留意图`() = verifyUnknownRename(202)

    @Test fun `改名返回截断的 207 时不能直接清除意图`() = verifyUnknownRename(207)

    @Test fun `改名返回 507 时不能直接清除意图`() = verifyUnknownRename(507)

    @Test fun `207 属性拒绝不能因其他客户端已改名就报告本次成功`() = runTest {
        var sent = false
        router.on("PROPPATCH", "/calendars/todo-a/") {
            sent = true
            mockXml(body = davMultistatus(davResponse("/calendars/todo-a/", "<d:displayname/>")
                .replace("200 OK", "403 Forbidden")))
        }
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", if (sent) "新名称" else "工作")))
        }
        assertTrue(manager.renameList(target(), "新名称") is ListResult.NeedsReview)
        assertEquals("工作", h.calendars.get("L1")!!.displayName)
        assertTrue(manager.recoverPendingCreate() is ListResult.Success)
        assertEquals(1, writes(recordedRequests()).size)
    }

    private fun verifyUnknownRename(code: Int) = runTest {
        router.on("PROPPATCH", "/calendars/todo-a/") { MockResponse().setResponseCode(code).setBody("<multistatus>") }
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作")))
        }
        assertTrue(manager.renameList(target(), "新名称") is ListResult.NeedsReview)
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(h.db)
        assertEquals("新名称", store.pending(SINGLE_ACCOUNT_ID, 1).single().desiredName)
        assertTrue(manager.recoverPendingCreate() is ListResult.NeedsReview)
        assertEquals(1, writes(recordedRequests()).size)
    }

    @Test
    fun `恢复改名只读核对远端并结算本地意图`() = runTest {
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(h.db)
        val op = cn.vectory.calwidget.core.storage.TodoListOperation("L1", SINGLE_ACCOUNT_ID, 1, listA, "工作", "新名称", "RENAME", h.now)
        assertTrue(store.insert(op))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "新名称")))
        }

        assertEquals(ListResult.Success("L1"), manager.recoverPendingCreate())
        assertEquals("新名称", h.calendars.get("L1")!!.displayName)
        assertTrue(store.pending(SINGLE_ACCOUNT_ID, 1).isEmpty())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `恢复改名时本地旧名称变化则保留意图且不覆盖`() = runTest {
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(h.db)
        val op = cn.vectory.calwidget.core.storage.TodoListOperation("L1", SINGLE_ACCOUNT_ID, 1, listA, "旧名称", "新名称", "RENAME", h.now)
        assertTrue(store.insert(op))
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.recoverPendingCreate())
        assertEquals("工作", h.calendars.get("L1")!!.displayName)
        assertEquals(listOf(op), store.pending(SINGLE_ACCOUNT_ID, 1))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `恢复改名发现远端仍为旧名称时保留意图直到用户放弃`() = runTest {
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(h.db)
        val op = cn.vectory.calwidget.core.storage.TodoListOperation("L1", SINGLE_ACCOUNT_ID, 1, listA, "工作", "新名称", "RENAME", h.now)
        assertTrue(store.insert(op))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作")))
        }
        assertTrue(manager.recoverPendingCreate() is ListResult.NeedsReview)
        assertEquals("工作", h.calendars.get("L1")!!.displayName)
        assertEquals(listOf(op), store.pending(SINGLE_ACCOUNT_ID, 1))
        assertEquals(ListResult.Success("L1"), manager.dismissRename(target(), op))
        assertTrue(store.pending(SINGLE_ACCOUNT_ID, 1).isEmpty())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `放弃改名允许重新发现的第三名称且不覆盖本地`() = runTest {
        val store = cn.vectory.calwidget.core.storage.TodoListOperationStore(h.db)
        val op = cn.vectory.calwidget.core.storage.TodoListOperation("L1", SINGLE_ACCOUNT_ID, 1, listA, "旧名称", "新名称", "RENAME", h.now)
        assertTrue(store.insert(op))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "第三名称")))
        }
        assertEquals(ListResult.Success("L1"), manager.dismissRename(target(), op))
        assertEquals("工作", h.calendars.get("L1")!!.displayName)
        assertTrue(store.pending(SINGLE_ACCOUNT_ID, 1).isEmpty())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `改名：PROPPATCH 带 If-Match，回读一致后只更新 displayName`() = runTest {
        var patched = false
        router.on("PROPPATCH", "/calendars/todo-a/", bodyContains = "新名称") {
            patched = true
            mockXml(body = davMultistatus(davResponse("/calendars/todo-a/", "<d:displayname>新名称</d:displayname>")))
        }
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path == "/calendars/todo-a/" }) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", if (patched) "新名称" else "工作")))
        }

        val result = manager.renameList(target(), "新名称")

        assertEquals(ListResult.Success("L1"), result)
        val row = h.calendars.get("L1")!!
        assertEquals("新名称", row.displayName)
        assertEquals(listA, row.remoteUrl)
        assertEquals(DeclaredComponents.VTODO_ONLY, row.declaredComponents)
        val patch = writes(recordedRequests()).single()
        assertEquals("PROPPATCH", patch.method)
        assertEquals("\"etag-1\"", patch.getHeader("If-Match"))
        assertEquals(listOf("L1" to false), effects)
    }

    @Test
    fun `改名 412 → CHANGED，423 → LOCKED，原名变化 → RENAMED`() = runTest {
        router.on("PROPPATCH", "/calendars/todo-a/") { MockResponse().setResponseCode(412) }
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.renameList(target(), "新名称"))

        router.on("PROPPATCH", "/calendars/todo-a/") { MockResponse().setResponseCode(423) }
        assertEquals(ListResult.Failure(ListFailure.LOCKED), manager.renameList(target(), "新名称"))
        // 各发一次 PROPPATCH（明确拒绝不重发）
        assertEquals(2, writes(recordedRequests()).size)

        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "别处改名"))) }
        assertEquals(ListResult.Failure(ListFailure.RENAMED), manager.renameList(target(), "新名称"))
        assertTrue("原名已变化：零 PROPPATCH", writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `确认对象与当前行不一致 → CHANGED，零发包`() = runTest {
        val stale = target().copy(displayName = "旧名称")
        val result = manager.renameList(stale, "新名称")
        assertEquals(ListResult.Failure(ListFailure.CHANGED), result)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    // ---- 删除 ----

    private fun insertTodo(calendarId: String, uid: String) =
        todos.insertLocal(calendarId, uid, "$listA$uid.ics", "ics", id = uid)

    @Test
    fun `非空清单 → NOT_EMPTY 带正数，零 DELETE`() = runTest {
        insertTodo("L1", "u1")
        insertTodo("L1", "u2")

        val result = manager.deleteList(target())

        assertEquals(ListResult.Failure(ListFailure.NOT_EMPTY, 2), result)
        assertTrue(writes(recordedRequests()).isEmpty())
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
    }

    @Test
    fun `远端有成员 → NOT_EMPTY；成员类型不明 → UNKNOWN_MEMBER；均为零 DELETE`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) {
            mockXml(body = listing("/calendars/todo-a/", davResponse("/calendars/todo-a/r1.ics", "<d:getcontenttype>text/calendar; component=VTODO</d:getcontenttype>")))
        }
        val notEmpty = manager.deleteList(target())
        assertEquals(ListResult.Failure(ListFailure.NOT_EMPTY, 1), notEmpty)
        recordedRequests()

        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) {
            mockXml(body = listing("/calendars/todo-a/", davResponse("/calendars/todo-a/r1.ics", "<d:resourcetype/>")))
        }
        val unknown = manager.deleteList(target())
        assertEquals(ListResult.Failure(ListFailure.UNKNOWN_MEMBER), unknown)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `默认清单与最后一个独立清单受保护`() = runTest {
        settings.value = settings.value.copy(defaultTodoCalendarId = "L1")
        assertEquals(ListResult.Failure(ListFailure.PROTECTED), manager.deleteList(target("L1")))

        settings.value = settings.value.copy(defaultTodoCalendarId = null)
        h.calendars.get("L2")!!.let { h.calendars.upsert(it.copy(isVisible = false)) }
        assertEquals(ListResult.Failure(ListFailure.PROTECTED), manager.deleteList(target("L1")))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `非空且有待上传 → 判空先于依赖：NOT_EMPTY，零 DELETE`() = runTest {
        val todo = insertTodo("L1", "u1")
        outbox.enqueueCreate(todo.id, "L1", "$listA" + "u1.ics")

        val result = manager.deleteList(target())

        assertEquals(ListResult.Failure(ListFailure.NOT_EMPTY, 1), result)
        assertTrue(writes(recordedRequests()).isEmpty())
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
    }

    @Test
    fun `重复操作待决（本地无任务）→ DEPENDENCY，零 DELETE`() = runTest {
        h.db.transaction { tx ->
            tx.exec(
                """INSERT INTO todo_recurrence_ops (master_todo_id, slot_key, origin_calendar_id, master_uid, master_generation,
                       origin_rrule, archive_uid, archive_href, state, created_at_ms, updated_at_ms)
                   VALUES ('ghost', 'k1', 'L1', 'ghost', 1, 'FREQ=DAILY', 'ghost-archive', ?, 'PENDING', 1, 1)""",
                "$listA" + "ghost.ics",
            )
        }

        val result = manager.deleteList(target())

        assertEquals(ListResult.Failure(ListFailure.DEPENDENCY), result)
        assertTrue(writes(recordedRequests()).isEmpty())
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
    }

    @Test
    fun `删除成功：200 + 目标 404 + 完整 home 缺席 → 清理本地行`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") {
            homeChildren = { davCollection("/calendars/todo-b/", "生活") }
            router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
            MockResponse().setResponseCode(204)
        }

        val result = manager.deleteList(target())

        assertEquals(ListResult.Success("L1"), result)
        assertNull(h.calendars.get("L1"))
        val deletes = writes(recordedRequests()).filter { it.method == "DELETE" }
        assertEquals(1, deletes.size)
        assertEquals("\"etag-1\"", deletes.single().getHeader("If-Match"))
        assertEquals(listOf("L1" to false), effects)
    }

    @Test
    fun `DELETE 200 但目标仍在 → NeedsReview 并保持冻结，不重发`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") { MockResponse().setResponseCode(200) }

        val result = manager.deleteList(target())

        assertTrue(result is ListResult.NeedsReview)
        assertEquals("L1", (result as ListResult.NeedsReview).calendarId)
        val row = h.calendars.get("L1")!!
        assertTrue(row.remoteMissing)
        assertEquals(1, writes(recordedRequests()).count { it.method == "DELETE" })

        // 再次删除：冻结状态一律 CHANGED，零新 DELETE
        val again = manager.deleteList(target().copy(href = row.remoteUrl))
        assertEquals(ListResult.Failure(ListFailure.CHANGED), again)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `DELETE 超时：仅单发，结果不明保持冻结，再次删除被屏障拒绝且只读核实不解冻`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START) }

        val frozen = manager.deleteList(target())

        assertTrue(frozen is ListResult.NeedsReview)
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertEquals(1, writes(recordedRequests()).count { it.method == "DELETE" })

        // 冻结后再次删除：屏障拒绝（CHANGED），零 DELETE；本地写入同样被拒绝
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.deleteList(target()))
        assertTrue(writes(recordedRequests()).isEmpty())
        assertThrows(IllegalStateException::class.java) { insertTodo("L1", "u-late") }
        assertEquals(0L, todos.countByCalendar("L1"))
        assertTrue(outbox.listAll().isEmpty())

        // 只读核实时目标已 404，但完整 home 仍列出该路径：证据不明，只读恢复不得解冻
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
        manager.recoverPendingCreate()
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `DELETE 403 → 核实目标仍在：DENIED 并撤销本次冻结`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") { MockResponse().setResponseCode(403) }

        val result = manager.deleteList(target())

        assertEquals(ListResult.Failure(ListFailure.DENIED), result)
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
        assertNotNull(h.calendars.get("L1"))
    }

    @Test
    fun `清理守卫失效：deleteEmptyFrozen 回滚并保持冻结`() = runTest {
        insertTodo("L1", "u1")
        h.calendars.markRemoteMissing("L1", true)

        val cleaned = h.db.transaction { tx -> h.calendars.deleteEmptyFrozen(tx, "L1", listA) }

        assertFalse(cleaned)
        assertNotNull(h.calendars.get("L1"))
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertEquals(1, todos.countByCalendar("L1"))
    }

    @Test
    fun `清理最终删除未命中行：整笔回滚，索引与共享路径保留，管理器映射为 NeedsReview 并保持冻结`() = runTest {
        h.db.transaction { tx ->
            tx.exec("INSERT INTO collection_resource_index (calendar_id, remote_href, component_kind, etag, updated_at_ms) VALUES (?, ?, 'VTODO', '\"e\"', 1)", "L1", "/calendars/todo-a/x.ics")
            tx.exec("INSERT INTO todo_shared_paths (calendar_id, path_key) VALUES (?, ?)", "L1", listA)
            tx.exec("CREATE TRIGGER block_final_delete BEFORE DELETE ON calendars WHEN OLD.id = 'L1' BEGIN SELECT RAISE(ABORT, 'blocked'); END")
        }
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") {
            homeChildren = { davCollection("/calendars/todo-b/", "生活") }
            router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
            MockResponse().setResponseCode(204)
        }

        val result = manager.deleteList(target())

        assertTrue(result is ListResult.NeedsReview)
        val row = h.calendars.get("L1")!!
        assertTrue(row.remoteMissing)
        assertEquals(1L, h.db.transaction { tx -> tx.query("SELECT COUNT(*) FROM collection_resource_index WHERE calendar_id = 'L1'", map = { it.long(0) }).first() })
        assertEquals(1L, h.db.transaction { tx -> tx.query("SELECT COUNT(*) FROM todo_shared_paths WHERE calendar_id = 'L1'", map = { it.long(0) }).first() })
        assertEquals(1, writes(recordedRequests()).count { it.method == "DELETE" })
    }

    @Test
    fun `离线 → OFFLINE，零发包`() = runTest {
        online = false

        assertEquals(ListResult.Failure(ListFailure.OFFLINE), manager.createList("工作"))
        assertEquals(ListResult.Failure(ListFailure.OFFLINE), manager.renameList(target(), "新名称"))
        assertEquals(ListResult.Failure(ListFailure.OFFLINE), manager.deleteList(target()))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `恢复 CLEANUP 双证缺席才清理且不重发 DELETE`() = runTest {
        val row = h.calendars.get("L1")!!
        assertTrue(h.db.transaction { h.calendars.beginDeleteVerification(it, row, 1) })
        val op = h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).single()
        assertTrue(h.calendars.recordDeleteSuccess(op))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
        // 同路径重新出现在家目录时，不能清理。
        assertNull(manager.recoverPendingCreate())
        assertNotNull(h.calendars.get("L1"))
        assertEquals("CLEANUP", h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).single().phase)
        homeChildren = { davCollection("/calendars/todo-b/", "生活") }
        assertNull(manager.recoverPendingCreate())
        assertNull(h.calendars.get("L1"))
        assertTrue(h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).isEmpty())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `恢复 VERIFY 不联网不清理且继续待决创建`() = runTest {
        val row = h.calendars.get("L1")!!
        assertTrue(h.db.transaction { h.calendars.beginDeleteVerification(it, row, 1) })
        assertNull(manager.recoverPendingCreate())
        assertTrue(recordedRequests().isEmpty())
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-c/", "新清单"))) }
        assertTrue(manager.recoverPendingCreate() is ListResult.Success)
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `关闭同步时 CLEANUP 不联网，网络错误不阻碍创建恢复`() = runTest {
        val row = h.calendars.get("L1")!!
        assertTrue(h.db.transaction { h.calendars.beginDeleteVerification(it, row, 1) })
        val op = h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).single()
        assertTrue(h.calendars.recordDeleteSuccess(op))
        settings.value = settings.value.copy(todosServerSyncEnabled = false)
        assertNull(manager.recoverPendingCreate())
        assertTrue(recordedRequests().isEmpty())
        settings.value = settings.value.copy(todosServerSyncEnabled = true, pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(500) }
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-c/", "新清单"))) }
        assertTrue(manager.recoverPendingCreate() is ListResult.Success)
        assertEquals("CLEANUP", h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).single().phase)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `手动核验旧冻结存在缺席矛盾及本地状态`() = runTest {
        val snapshot = target()
        h.calendars.markRemoteMissing("L1", true)
        assertEquals(FrozenReview.PRESENT, manager.reviewFrozen(snapshot))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
        assertEquals(FrozenReview.UNAVAILABLE, manager.reviewFrozen(snapshot))
        homeChildren = { davCollection("/calendars/todo-b/", "生活") }
        assertEquals(FrozenReview.ABSENT_UNCONFIRMED, manager.reviewFrozen(snapshot))
        settings.value = settings.value.copy(todosServerSyncEnabled = false)
        assertEquals(FrozenReview.DISABLED, manager.reviewFrozen(snapshot))
        settings.value = settings.value.copy(todosServerSyncEnabled = true)
        online = false
        assertEquals(FrozenReview.OFFLINE, manager.reviewFrozen(snapshot))
        assertEquals(FrozenReview.CHANGED, manager.reviewFrozen(snapshot.copy(displayName = "旧名称")))
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `手动核验 VERIFY 不清理，CLEANUP 双证缺席后清理`() = runTest {
        val snapshot = target()
        val row = h.calendars.get("L1")!!
        assertTrue(h.db.transaction { h.calendars.beginDeleteVerification(it, row, 1) })
        val op = h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).single()
        homeChildren = { davCollection("/calendars/todo-b/", "生活") }
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
        assertEquals(FrozenReview.ABSENT_UNCONFIRMED, manager.reviewFrozen(snapshot))
        assertTrue(h.calendars.recordDeleteSuccess(op))
        assertEquals(FrozenReview.CLEANED, manager.reviewFrozen(snapshot))
        assertNull(h.calendars.get("L1"))
        assertTrue(h.calendars.pendingDeletes(SINGLE_ACCOUNT_ID, 1).isEmpty())
        assertTrue(effects.contains("L1" to false))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    // ---- 只读恢复 ----

    @Test
    fun `恢复只读：已存在同路径集合 → 合并登记并清待决，零写请求`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-c/", "新清单", components = listOf("VTODO")))) }
        homeChildren = { davCollection("/calendars/todo-a/", "工作") + davCollection("/calendars/todo-b/", "生活") + davCollection("/calendars/todo-c/", "新清单") }

        val result = manager.recoverPendingCreate()

        assertTrue(result is ListResult.Success)
        val row = h.calendars.get((result as ListResult.Success).calendarId)!!
        assertEquals("/calendars/todo-c/", row.remoteUrl)
        assertEquals(DeclaredComponents.VTODO_ONLY, row.declaredComponents)
        assertTrue(row.todosEnabled)
        assertFalse(row.eventsEnabled)
        assertNull(settings.value.pendingTodoListCreate)
        assertTrue(writes(recordedRequests()).isEmpty())
        assertEquals(listOf(row.id to true), effects)
    }

    @Test
    fun `恢复只读：核实缺席 → RETRY_CREATE；结果不明 → null；无待决 → null`() = runTest {
        assertNull(manager.recoverPendingCreate())

        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { MockResponse().setResponseCode(404) }
        assertEquals(ListResult.Failure(ListFailure.RETRY_CREATE), manager.recoverPendingCreate())
        assertEquals("缺席不改变意图", "/calendars/todo-c/", settings.value.pendingTodoListCreate?.href)
        recordedRequests()

        // 已登记同路径的行：直接结算，不联网
        h.calendars.upsert(listRow("L3", base + "calendars/todo-c/", "新清单").copy(updatedAtMs = h.now))
        val settled = manager.recoverPendingCreate()
        assertEquals(ListResult.Success("L3"), settled)
        assertNull(settings.value.pendingTodoListCreate)
        // 已登记行直接结算：只做家目录核验（冻结行核实），不再读目标路径、零写请求
        assertTrue(recordedRequests().none { it.path == "/calendars/todo-c/" })
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `恢复只读：服务器返回 5xx → 结果不明 NeedsReview 之外保持只读（null）且零写请求`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { MockResponse().setResponseCode(500) }

        val result = manager.recoverPendingCreate()

        assertNull(result)
        assertNotNull(settings.value.pendingTodoListCreate)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `锁重入：持锁时调用 recoverPendingCreateLocked 不死锁，且与 runExclusive 互斥`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { MockResponse().setResponseCode(404) }

        var locked: ListResult? = ListResult.Success("unset")
        coordinator.runExclusive { locked = manager.recoverPendingCreateLocked() }
        assertEquals(ListResult.Failure(ListFailure.RETRY_CREATE), locked)

        // 经 runExclusive 的入口拿到同一结果
        assertEquals(ListResult.Failure(ListFailure.RETRY_CREATE), manager.recoverPendingCreate())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `账户凭据与账户行不一致 → ACCOUNT，零发包`() = runTest {
        h.accounts.upsert(Account(SINGLE_ACCOUNT_ID, base, "someone-else", null, null, base + "calendars/", 0L, 0L))

        val result = manager.createList("工作")

        assertEquals(ListResult.Failure(ListFailure.ACCOUNT), result)
        assertTrue(settings.registrations.isEmpty())
        assertTrue(recordedRequests().isEmpty())
    }

    @Test
    fun `换号竞态：等待排他锁期间账户世代变化，旧创建请求返回 ACCOUNT 且零发包`() = runTest {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.runExclusive {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()

        var result: ListResult? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            result = manager.createList("工作")
        }
        // createList 已在入锁前捕获请求快照，此时仍阻塞在排他锁上；账户在等待期间换号。
        h.accounts.incrementAccountGeneration()
        release.complete(Unit)
        holder.join()
        job.join()

        assertEquals(ListResult.Failure(ListFailure.ACCOUNT), result)
        assertTrue(settings.registrations.isEmpty())
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `待办同步关闭 → DISABLED`() = runTest {
        settings.value = settings.value.copy(todosServerSyncEnabled = false)

        assertEquals(ListResult.Failure(ListFailure.DISABLED), manager.createList("工作"))
        assertEquals(ListResult.Failure(ListFailure.DISABLED), manager.renameList(target(), "新名称"))
        assertEquals(ListResult.Failure(ListFailure.DISABLED), manager.deleteList(target()))
        assertTrue(recordedRequests().isEmpty())
    }

    // ---- sol 第 2 轮审阅：P1-1 删除 / 改名前复核 ----

    @Test
    fun `P1-1 删除前复核：远端已改名、变为混合集合或被替换为普通目录 → CHANGED，零 DELETE`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "别的名字"))) }

        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.deleteList(target()))

        // 混合集合：supported-calendar-component-set 含 VEVENT
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作", components = listOf("VEVENT", "VTODO"))))
        }
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.deleteList(target()))

        // 被替换为普通目录（非日历资源类型）
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/calendars/todo-a/", "<d:resourcetype><d:collection/></d:resourcetype>", "<d:displayname>工作</d:displayname>")))
        }
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.deleteList(target()))

        assertTrue(writes(recordedRequests()).isEmpty())
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
    }

    @Test
    fun `P1-1 改名入口复核远端日历类型与 ONLY：混合或普通目录 → CHANGED，零 PROPPATCH`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作", components = listOf("VEVENT", "VTODO"))))
        }
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.renameList(target(), "新名称"))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(davResponse("/calendars/todo-a/", "<d:resourcetype><d:collection/></d:resourcetype>", "<d:displayname>工作</d:displayname>")))
        }
        assertEquals(ListResult.Failure(ListFailure.CHANGED), manager.renameList(target(), "新名称"))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `P1-1 置位事务内重读本地身份：预读期间行被改动 → 回滚不发包，CHANGED`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        // Depth 0 预读时，本地行已被其他入口改了显示名（确认对象与置位时不一致）
        router.onRequest({ r -> r.method == "PROPFIND" && r.path == "/calendars/todo-a/" && r.getHeader("Depth") == "0" }) {
            h.calendars.upsert(requireNotNull(h.calendars.get("L1")).copy(displayName = "别处"))
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作")))
        }

        val result = manager.deleteList(target())

        assertEquals(ListResult.Failure(ListFailure.CHANGED), result)
        assertTrue(writes(recordedRequests()).isEmpty())
        assertFalse(h.calendars.get("L1")!!.remoteMissing)
    }

    // ---- sol 第 2 轮审阅：P1-2 不确定的删除结果保持冻结 / 只读核实解冻 ----

    @Test
    fun `P1-2 冻结行不会被只读恢复自动解冻`() = runTest {
        h.calendars.markRemoteMissing("L1", true)
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作", components = listOf("VEVENT", "VTODO"))))
        }
        manager.recoverPendingCreate()
        assertTrue(h.calendars.get("L1")!!.remoteMissing)

        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "远端改名"))) }
        manager.recoverPendingCreate()
        assertTrue(h.calendars.get("L1")!!.remoteMissing)

        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(404) }
        manager.recoverPendingCreate()
        assertTrue(h.calendars.get("L1")!!.remoteMissing)

        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { mockXml(body = davMultistatus(evidence("/calendars/todo-a/", "工作"))) }
        manager.recoverPendingCreate()
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertTrue(recordedRequests().isEmpty())
    }

    @Test
    fun `空列表的自身证据不符时不发 DELETE`() = runTest {
        val variants = listOf(
            davResponse("/calendars/todo-a/", "<d:resourcetype><d:collection/></d:resourcetype>"),
            evidence("/calendars/todo-a/", "工作", components = listOf("VEVENT", "VTODO")),
            evidence("/calendars/todo-a/", "改名"),
        )
        for (self in variants) {
            router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = davMultistatus(self)) }
            assertTrue(manager.deleteList(target()) is ListResult.NeedsReview)
            assertTrue(writes(recordedRequests()).isEmpty())
            assertFalse(h.calendars.get("L1")!!.remoteMissing)
        }
    }

    @Test
    fun `DELETE 507 保持冻结且恢复不联网`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") { MockResponse().setResponseCode(507) }
        assertTrue(manager.deleteList(target()) is ListResult.NeedsReview)
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        recordedRequests()
        assertNull(manager.recoverPendingCreate())
        assertTrue(recordedRequests().isEmpty())
        assertTrue(h.calendars.get("L1")!!.remoteMissing)
    }

    @Test
    fun `创建 201 接受服务器异名而 202 与 412 保留异名冲突`() = runTest {
        var code = 202
        router.on({ r -> r.method == "MKCALENDAR" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(code) }
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { r ->
            mockXml(body = davMultistatus(evidence(r.path!!, "服务器名称")))
        }
        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), manager.createList("原名"))
        assertNotNull(settings.value.pendingTodoListCreate)
        settings.value.pendingTodoListCreate!!.let { pending ->
            homeChildren = { davCollection(pending.href, "服务器名称") }
            assertEquals(ListResult.CreateAbandoned, manager.abandonPendingCreate(SINGLE_ACCOUNT_ID, pending))
        }
        code = 412
        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), manager.createList("原名"))
        assertNotNull(settings.value.pendingTodoListCreate)
        settings.value.pendingTodoListCreate!!.let { pending ->
            homeChildren = { davCollection(pending.href, "服务器名称") }
            assertEquals(ListResult.CreateAbandoned, manager.abandonPendingCreate(SINGLE_ACCOUNT_ID, pending))
        }
        code = 201
        val created = manager.createList("原名") as ListResult.NeedsReview
        val calendarId = requireNotNull(created.calendarId)
        assertEquals("服务器名称", h.calendars.get(calendarId)!!.displayName)
        assertTrue(effects.contains(calendarId to true))
        assertNull(settings.value.pendingTodoListCreate)
    }

    @Test
    fun `待决创建的异名集合视为占用并可确认放弃`() = runTest {
        val pending = intent("/calendars/other/", "原名")
        settings.value = settings.value.copy(pendingTodoListCreate = pending)
        homeChildren = { davCollection("/calendars/other/", "异名") }
        router.on("PROPFIND", "/calendars/other/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/other/", "异名")))
        }
        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), manager.recoverPendingCreate())
        assertEquals(pending, settings.value.pendingTodoListCreate)
        manager.abandonPendingCreate(SINGLE_ACCOUNT_ID, pending)
        assertNull(settings.value.pendingTodoListCreate)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    // ---- sol 第 2 轮审阅：P1-3 本地待办写入越过冻结屏障 ----

    @Test
    fun `P1-3 冻结屏障：向冻结清单新建、更新、移动、删除、保留本地冲突全部拒绝，零写入零 outbox`() = runTest {
        // 已同步的远端待办 → 本地修改 → 远端删除：形成「远端已删」冲突（无待上传操作），再冻结
        val synced = todos.upsertFromRemote("L1", "u1", "$listA" + "u1.ics", "\"e1\"", "ics", "fp1").todo
        val t1 = synced.id
        todos.updateLocal(t1, "ics-local", TodoFields(summary = "本地"))
        val conflict = requireNotNull(todos.markDeletedRemote("L1", "$listA" + "u1.ics"))
        assertTrue(conflict.conflictRemoteDeleted)
        todos.insertLocal("L2", "u2", "$listB" + "u2.ics", "ics", id = "t2")
        h.db.transaction { tx -> tx.exec("DELETE FROM todo_outbox") }
        h.calendars.markRemoteMissing("L1", true)

        assertThrows(IllegalStateException::class.java) { insertTodo("L1", "u-new") }
        assertThrows(IllegalStateException::class.java) { todos.updateLocal(t1, "ics-2", TodoFields(summary = "改")) }
        assertThrows(IllegalStateException::class.java) { todos.updateLocal("t2", "ics-3", TodoFields(summary = "移动"), targetCalendarId = "L1") }
        assertThrows(IllegalStateException::class.java) { todos.markDeletedLocal(t1) }
        assertThrows(IllegalStateException::class.java) { todos.resolveConflictKeepLocal(t1) }

        assertEquals(2L, todos.countByCalendar("L1") + todos.countByCalendar("L2"))
        assertEquals("ics-local", todos.get(t1)!!.icalendarData)
        assertEquals("L2", todos.get("t2")!!.calendarId)
        assertTrue(todos.get(t1)!!.conflictRemoteDeleted)
        assertTrue(outbox.listAll().isEmpty())
    }

    // ---- sol 第 2 轮审阅：P1-4 创建恢复只登记经 ONLY 证实的资源 ----

    @Test
    fun `P1-4 创建回读未证实 ONLY（混合或非日历集合）→ NeedsReview：不登记、保留意图、零第二路径`() = runTest {
        router.on({ r -> r.method == "MKCALENDAR" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(201) }
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { req ->
            mockXml(body = davMultistatus(evidence(req.path!!, "新清单", components = listOf("VEVENT", "VTODO"))))
        }

        val result = manager.createList("新清单")

        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), result)
        val href = requireNotNull(settings.value.pendingTodoListCreate?.href)
        assertTrue(href.startsWith("/calendars/todo-"))
        assertTrue(h.calendars.list().none { it.remoteUrl == href || it.remoteUrl.endsWith(href) })
        assertEquals(1, writes(recordedRequests()).count { it.method == "MKCALENDAR" })
        // 再次创建：已有待决意图时只提示核对，不发第二个 MKCALENDAR
        assertTrue(manager.createList("新清单") is ListResult.NeedsReview)
        assertTrue(writes(recordedRequests()).none { it.method == "MKCALENDAR" })

        // 非日历集合（普通目录）同样按占用处理、不登记
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { req ->
            mockXml(body = davMultistatus(davResponse(req.path!!, "<d:resourcetype><d:collection/></d:resourcetype>", "<d:displayname>新清单</d:displayname>")))
        }
        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), manager.recoverPendingCreate())
        assertNotNull(settings.value.pendingTodoListCreate)
        assertTrue(h.calendars.list().none { it.remoteUrl.endsWith(href) })
    }

    @Test
    fun `P1-4 重试矛盾证据：目标 404 但完整 home 仍列出该路径 → NeedsReview，零 MKCALENDAR`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) { MockResponse().setResponseCode(404) }
        homeChildren = { davCollection("/calendars/todo-a/", "工作") + davCollection("/calendars/todo-b/", "生活") + davCollection("/calendars/todo-c/", "新清单") }

        val result = manager.createList("新清单", retry = true)

        assertTrue(result is ListResult.NeedsReview)
        assertEquals("/calendars/todo-c/", settings.value.pendingTodoListCreate?.href)
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `P1-4 恢复：待决路径上是混合集合 → NeedsReview 不登记、意图保留，零写请求`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        router.on("PROPFIND", "/calendars/todo-c/", depth = 0) {
            mockXml(body = davMultistatus(evidence("/calendars/todo-c/", "新清单", components = listOf("VEVENT", "VTODO"))))
        }

        assertEquals(ListResult.Failure(ListFailure.CREATE_OCCUPIED), manager.recoverPendingCreate())
        assertNotNull(settings.value.pendingTodoListCreate)
        assertTrue(h.calendars.list().none { it.remoteUrl.endsWith("/todo-c/") })
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    // ---- 编排方补充：创建意图的账户世代 ----

    @Test
    fun `世代：入锁前换号 → 创建只作用于入锁时的当前账户，意图记录该世代`() = runTest {
        // UI 确认时账户世代为 1；管理器入锁前账户已切换到世代 2
        h.accounts.upsert(Account(SINGLE_ACCOUNT_ID, base, username, "Mar", null, base + "calendars/", 0L, 0L, accountGeneration = 2))
        router.on({ r -> r.method == "MKCALENDAR" && r.path!!.startsWith("/calendars/todo-") }) { MockResponse().setResponseCode(201) }
        router.onRequest({ r -> r.method == "PROPFIND" && r.getHeader("Depth") == "0" && r.path!!.startsWith("/calendars/todo-") }) { req ->
            mockXml(body = davMultistatus(evidence(req.path!!, "新清单")))
        }

        val result = manager.createList("新清单")

        assertEquals(ListResult.Success::class.java, result.javaClass)
        val registered = settings.registrations.single { it.first == null }.second!!
        assertEquals(2, registered.accountGeneration)
        assertEquals(registered, settings.registrations.last { it.second == null }.first)
        assertNull(settings.value.pendingTodoListCreate)
    }

    @Test
    fun `世代：意图世代与当前账户不符 → 恢复或重试零联网并返回 ACCOUNT，意图作废`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        h.accounts.upsert(Account(SINGLE_ACCOUNT_ID, base, username, "Mar", null, base + "calendars/", 0L, 0L, accountGeneration = 2))

        assertEquals(ListResult.Failure(ListFailure.ACCOUNT), manager.recoverPendingCreate())
        assertNull(settings.value.pendingTodoListCreate)
        assertTrue(recordedRequests().isEmpty())

        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", "新清单"))
        assertEquals(ListResult.Failure(ListFailure.ACCOUNT), manager.createList("新清单", retry = true))
        assertNull(settings.value.pendingTodoListCreate)
        assertTrue(recordedRequests().isEmpty())
    }

    // ---- sol 第 2 轮审阅：P2-2 异常 / 取消后仍派发刷新 ----

    @Test
    fun `P2-2 置位后网络调用异常：异常上抛、冻结保持且刷新已派发`() = runTest {
        router.on("PROPFIND", "/calendars/todo-a/", depth = 1) { mockXml(body = listing("/calendars/todo-a/")) }
        router.on("DELETE", "/calendars/todo-a/") { MockResponse().setResponseCode(204) }
        explodeDelete = true

        assertThrows(IllegalStateException::class.java) { runBlocking { manager.deleteList(target()) } }

        assertTrue(h.calendars.get("L1")!!.remoteMissing)
        assertTrue(effects.contains("L1" to false))
        assertEquals(1, writes(recordedRequests()).count { it.method == "DELETE" })
    }

    // ---- sol 第 2 轮审阅：P2-3 状态映射共用 / 损坏意图 ----

    @Test
    fun `P2-3 verifyHome 401 → AUTH；改名预读 403 → DENIED、401 → AUTH、507 → SPACE；共用 §5 状态映射`() = runTest {
        router.on("PROPFIND", "/.well-known/caldav") { MockResponse().setResponseCode(401) }
        assertEquals(ListResult.Failure(ListFailure.AUTH), manager.createList("新清单"))

        // 恢复正常家目录；此后仅目标集合的预读失败
        stubHome()
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(403) }
        assertEquals(ListResult.Failure(ListFailure.DENIED), manager.renameList(target(), "新名称"))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(401) }
        assertEquals(ListResult.Failure(ListFailure.AUTH), manager.renameList(target(), "新名称"))
        router.on("PROPFIND", "/calendars/todo-a/", depth = 0) { MockResponse().setResponseCode(507) }
        assertEquals(ListResult.Failure(ListFailure.SPACE), manager.renameList(target(), "新名称"))
        assertTrue(writes(recordedRequests()).isEmpty())
    }

    @Test
    fun `P2-3 损坏的待决意图（空名称、非规范 href、跨源 href）：零联网就地作废`() = runTest {
        settings.value = settings.value.copy(pendingTodoListCreate = intent("/calendars/todo-c/", ""))
        assertTrue(manager.recoverPendingCreate() is ListResult.NeedsReview)
        assertNull(settings.value.pendingTodoListCreate)

        settings.value = settings.value.copy(pendingTodoListCreate = intent("calendars/todo-c", "新清单"))
        assertTrue(manager.createList("新清单", retry = true) is ListResult.NeedsReview)
        assertNull(settings.value.pendingTodoListCreate)

        settings.value = settings.value.copy(pendingTodoListCreate = intent("//evil.example/calendars/todo-c/", "新清单"))
        assertTrue(manager.recoverPendingCreate() is ListResult.NeedsReview)
        assertNull(settings.value.pendingTodoListCreate)
        assertTrue(recordedRequests().isEmpty())
    }
}
