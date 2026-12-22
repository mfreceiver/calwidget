package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.CalDavFailure
import cn.vectory.calwidget.core.caldav.CalendarCollectionClient
import cn.vectory.calwidget.core.caldav.CalendarHome
import cn.vectory.calwidget.core.caldav.CollectionCapabilities
import cn.vectory.calwidget.core.caldav.CollectionEvidence
import cn.vectory.calwidget.core.caldav.CollectionHttpException
import cn.vectory.calwidget.core.caldav.CollectionProbe
import cn.vectory.calwidget.core.caldav.CollectionRead
import cn.vectory.calwidget.core.caldav.CollectionScope
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.caldav.DefaultCollectionProbe
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.caldav.MemberSummary
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Calendar.DeclaredComponents
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.TodoCompat
import cn.vectory.calwidget.core.model.TodoListPolicy
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.PendingListDelete
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TodoListContents
import cn.vectory.calwidget.core.storage.TodoListOutbox
import cn.vectory.calwidget.core.storage.TodoListRecurrences
import cn.vectory.calwidget.core.storage.TodoListOperation
import cn.vectory.calwidget.core.storage.TodoListOperationStore
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** 清单管理确认对象：绑定账户世代、本地 ID、远端路径、名称与权限；任一变化即失效（docs/DESIGN.md §14.5「确认」）。 */
data class ListTarget(
    val accountId: String,
    val accountGeneration: Int,
    val calendarId: String,
    val href: String,
    val displayName: String,
    val readonly: Boolean,
)

enum class FrozenReview { CLEANED, PRESENT, ABSENT_UNCONFIRMED, UNAVAILABLE, DISABLED, OFFLINE, CHANGED, EXTERNAL_ABSENT, RESTORED, DIFFERENT, BLOCKED, REMOVED }

enum class ListFailure(val message: String) {
    INVALID_NAME("请输入 1 至 64 个有效字符"),
    DISABLED("请先开启待办同步"),
    ACCOUNT("账户已变化，请重新发现"),
    NO_HOME("无法确认清单位置，请重新发现"),
    OFFLINE("网络未连接，请联网后重试"),
    AUTH("账户验证失败，请检查账户"),
    DENIED("没有管理此清单的权限"),
    SPACE("服务器空间不足"),
    UNSUPPORTED("服务器不支持新建独立待办清单，请在服务器创建后重新发现"),
    UNVERIFIED("服务器未确认这是独立待办清单，请重新发现"),
    CHANGED("清单已更改，请核对后重试"),
    RENAMED("名称已在其他设备更改，请确认后重试"),
    LOCKED("清单正被占用，请稍后重试"),
    UNSAFE("无法安全验证服务器，请检查账户"),
    PROTECTED("请先新建其他清单并设为默认"),
    NOT_EMPTY("清单内仍有 %d 项任务，清空后才能删除"),
    DEPENDENCY("请先完成同步并处理冲突或未完成操作"),
    UNKNOWN_MEMBER("清单内有未核实的资源，请先同步核对"),
    RETRY_CREATE("尚未发现清单，可重试创建"),
    LOCAL("无法保存清单，请重试"),
    /** 待决创建的原路径已被非独立集合（混合 / 其他 / 普通目录）占用：本次独立清单创建未完成，意图保留，可放弃此次创建。 */
    CREATE_OCCUPIED("服务器上的目标位置已被占用，可放弃此次创建"),
}

sealed interface ListResult {
    data class Success(val calendarId: String) : ListResult

    data class Failure(val reason: ListFailure, val taskCount: Long? = null) : ListResult

    data class NeedsReview(val calendarId: String? = null, val message: String = "请核对清单") : ListResult

    /** 用户确认放弃此次创建：只清除了本机的创建记录，服务器上的集合与本机已有数据均保留；没有 calendarId，不触发首拉。 */
    data object CreateAbandoned : ListResult
}

interface TodoListManager {
    suspend fun createList(name: String, retry: Boolean = false): ListResult

    suspend fun renameList(target: ListTarget, newName: String): ListResult

    suspend fun dismissRename(target: ListTarget, expected: TodoListOperation): ListResult = ListResult.Failure(ListFailure.CHANGED)

    suspend fun deleteList(confirmed: ListTarget): ListResult

    suspend fun reviewFrozen(target: ListTarget): FrozenReview = FrozenReview.UNAVAILABLE

    suspend fun removeExternalCopy(target: ListTarget, taskCount: Long): FrozenReview = FrozenReview.UNAVAILABLE

    suspend fun detectExternalRemovalsLocked() {}

    suspend fun recoverPendingCreate(): ListResult?

    suspend fun recoverPendingCreateLocked(): ListResult?

    /**
     * 用户确认「放弃此次创建」（只在核验到 [ListFailure.CREATE_OCCUPIED] 后由 UI 开放）：自行进入排他锁，
     * 锁内核对凭据、账户 ID、世代、完整意图（[expected] 全值）、同步开关与在线状态，确认时重新读取家目录与目标，
     * 仍被非独立集合占用且本轮完整家目录列出该路径才清除这一次意图。全分支零远端写。
     */
    suspend fun abandonPendingCreate(expectedAccountId: String, expected: PendingTodoListCreate): ListResult
}

interface TodoListSettings {
    suspend fun current(): AppSettings

    suspend fun compareAndSetPending(expected: PendingTodoListCreate?, next: PendingTodoListCreate?): Boolean
}

fun interface TodoListEffects {
    suspend fun onListsChanged(calendarId: String, requestInitialSync: Boolean)
}

/**
 * 清单管理（docs/DESIGN.md §14.4 / §14.5）的默认实现。
 *
 * - 账户与凭据在 [SyncCoordinator] 排他锁内解析（[credentials] 由组合根注入，读的是凭据仓库的当前值，不得使用 UI 缓存）；
 *   凭据与账户行不一致即 [ListFailure.ACCOUNT]。创建意图记录锁内读到的账户世代，恢复 / 重试时世代不符即作废并返回 [ListFailure.ACCOUNT]（零联网）。
 * - 除 [ListFailure.LOCKED] 外的公开入口都经 [SyncCoordinator.runExclusive]（现有返回 Unit，用局部变量收集结果）；
 *   `*Locked` 变体只供已持锁的同步引擎调用。
 * - 集合写请求（MKCALENDAR / MKCOL / PROPPATCH / DELETE）由 [CalendarCollectionClient] 单发，本类绝不自动重发；
 *   结果不明时只做只读核验并保留待决意图 / 冻结位。
 * - 待决创建的目标路径统一经共用只读分类（[classifyTarget]）取证：已核实日历 ONLY 可写 → 验证后登记；已核实混合 / 其他 /
 *   明确缺失组件的日历或普通 DAV 集合 → 占用（[ListFailure.CREATE_OCCUPIED]，零登记、零清空，只有用户确认放弃才清）；
 *   404 + 完整家目录缺席 → [ListFailure.RETRY_CREATE]；其余一律保留。
 * - 改名：发包前复核本地行与远端身份（同源规范路径、日历资源、ONLY、可写、远端原名称存在且等于确认名称），回读复用同一身份校验。
 * - 删除：发包前在同一轮预读里复核身份与本地身份（置位事务内重读，异常索引守卫也在该事务内），只有 DELETE 200/204 + 目标 404 +
 *   完整家目录缺席三者同时成立才清理本地行，其余一律保持冻结。
 * - 解冻只有一个入口：对冻结行重新读到 200 + 日历 + ONLY + 可写 + 账户 / 路径 / 确认名称一致后，经
 *   [CalendarRepository.clearRemoteMissingVerified] 同事务按原身份条件清除；普通发现、整行覆盖、创建登记都不会解冻。
 *   置位事务不做模式变更：冻结行自身即冻结记录（冻结期间显示名称与身份字段不可改写，行上现值就是置位时的确认名称）。
 * - 「列表已变化」通过 [SyncCoordinator.postListChange] 在锁内登记（置位成功后立即登记），由协调器在锁外发送（含异常 / 取消）；
 *   只有本次实际新插入的清单才请求首拉。
 */
class DefaultTodoListManager(
    private val coordinator: SyncCoordinator,
    private val settings: TodoListSettings,
    private val accounts: AccountRepository,
    private val calendars: CalendarRepository,
    private val todos: TodoListContents,
    private val outbox: TodoListOutbox,
    private val recurrences: TodoListRecurrences,
    private val db: SqlDatabase,
    private val client: CalendarCollectionClient,
    private val credentials: suspend () -> CalDavCredentials?,
    private val probe: CollectionProbe = DefaultCollectionProbe(client),
    private val isOnline: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) : TodoListManager {

    private val externalReview = ExternalListReview(coordinator, settings, accounts, calendars, credentials, probe, isOnline)
    private val listOperations = TodoListOperationStore(db)

    override suspend fun removeExternalCopy(target: ListTarget, taskCount: Long): FrozenReview = externalReview.remove(target, taskCount)

    override suspend fun detectExternalRemovalsLocked() = externalReview.detectLocked()

    private class Session(val account: Account, val serverUrl: String) {
        val generation: Int get() = account.accountGeneration
    }

    /** 点击「新建清单」时捕获的账户/凭据快照；锁内与当前值不一致说明等待期间换了账户，旧操作不得落到新身份上。 */
    private data class CreateAccountSnapshot(
        val serverUrl: String?,
        val username: String?,
        val generation: Int?,
        val homeSetUrl: String?,
    )

    private sealed interface HomeResult {
        data class Found(val home: CalendarHome) : HomeResult
        data class Failed(val reason: ListFailure) : HomeResult
    }

    private sealed interface SendResult {
        data class Done(val response: DavResponse) : SendResult
        data class Lost(val cause: Exception) : SendResult
    }

    /** 只读探测结果：[Found] 证据；[Http] 明确的非 207 状态；[Unknown] 网络 / 协议 / 参数失败（协程取消上抛）。 */
    private sealed interface ReadResult {
        data class Found(val evidence: CollectionEvidence) : ReadResult
        data class Http(val code: Int) : ReadResult
        data object Unknown : ReadResult
    }

    private sealed interface MembersResult {
        data class Found(val summary: MemberSummary) : MembersResult
        data class Http(val code: Int) : MembersResult
        data object Unknown : MembersResult
    }

    /** 待决创建目标路径的只读分类（共用分类函数，裁决「证据与状态机」）。 */
    private sealed interface TargetRead {
        /** 已核实日历、scope ONLY、可写，规范 href 与预期精确一致：唯一可登记的证据。 */
        data class Verified(val evidence: CollectionEvidence) : TargetRead

        /** 占用：已核实日历但 scope 为 MIXED / OTHER / ABSENT，或已正向核实为普通 DAV 集合。 */
        data object Occupied : TargetRead

        /** 已核实日历 ONLY 但只读：保留，无放弃资格。 */
        data object ReadonlyOnly : TargetRead

        /** 目标资源 HTTP 404（是否缺席由调用方结合完整家目录列表判定）。 */
        data object Gone : TargetRead

        /** 其他明确 HTTP 状态（401/403/507/409/412/423 按 §5 映射，意图与冻结不动）。 */
        data class Http(val code: Int) : TargetRead

        /** 错路径 / 重复目标 / 类型不明 / 文件 / UNCHECKED / 冲突 / 网络不明：保留。 */
        data object Unclear : TargetRead
    }

    private enum class Entry { RECOVERY, RETRY, AFTER_SEND }

    private sealed interface Registration {
        data class Inserted(val row: Calendar) : Registration
        data class Merged(val row: Calendar) : Registration
        /** 同路径既有行属于其他账户，或仍处于冻结：创建登记不触碰该行。 */
        data object Refused : Registration
    }

    // ---------------------------------------------------------------------------------------------
    // 创建
    // ---------------------------------------------------------------------------------------------

    override suspend fun createList(name: String, retry: Boolean): ListResult {
        val normalized = try {
            probe.normalizeName(name)
        } catch (e: IllegalArgumentException) {
            return ListResult.Failure(ListFailure.INVALID_NAME)
        }
        val snapshot = createAccountSnapshot()
        var result: ListResult = ListResult.Failure(ListFailure.LOCAL)
        coordinator.runExclusive {
            result = if (createAccountSnapshot() != snapshot) {
                ListResult.Failure(ListFailure.ACCOUNT)
            } else {
                createLocked(normalized, retry)
            }
        }
        return result
    }

    private suspend fun createAccountSnapshot(): CreateAccountSnapshot {
        val creds = credentials()
        val account = accounts.get()
        return CreateAccountSnapshot(
            serverUrl = creds?.serverUrl,
            username = creds?.username,
            generation = account?.accountGeneration,
            homeSetUrl = account?.homeSetUrl,
        )
    }


    private fun createOp(session: Session, intent: PendingTodoListCreate) = TodoListOperation(
        "create:" + intent.href, session.account.id, intent.accountGeneration.toLong(), intent.href,
        intent.name, intent.name, "CREATE", intent.createdAtMs,
    )

    // 先登记 DataStore，再补齐 SQLite。任一写入失败都不允许发包。升级前的意图也从这里补记。
    private fun journalCreate(session: Session, intent: PendingTodoListCreate): Boolean {
        val expected = createOp(session, intent)
        val existing = listOperations.pending(expected.accountId, expected.generation).filter { it.kind == "CREATE" }
        return if (existing.isEmpty()) listOperations.insert(expected) else existing.singleOrNull() == expected
    }

    // 先退日志再清 DataStore，崩溃后仍有原路径可做只读恢复，避免复活已放弃的意图。
    private suspend fun finishCreate(session: Session, intent: PendingTodoListCreate): Boolean {
        listOperations.remove(createOp(session, intent))
        return settings.compareAndSetPending(intent, null)
    }

    // 写请求发出后以同世代 SQLite 记录为准。只修复镜像，本次操作不得因此发包。
    private suspend fun reconcileCreate(session: Session, pending: PendingTodoListCreate?): Boolean {
        val records = listOperations.pending(session.account.id, session.generation.toLong()).filter { it.kind == "CREATE" }
        if (records.isEmpty()) return true
        val op = records.singleOrNull() ?: return false
        val saved = PendingTodoListCreate(op.remoteUrl, op.desiredName, op.createdAtMs, session.generation)
        if (!saved.intact(session.serverUrl) || op != createOp(session, saved)) return false
        if (pending == saved) return true
        settings.compareAndSetPending(pending, saved)
        return false
    }

    private suspend fun createLocked(name: String, retry: Boolean): ListResult {
        val session = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        val current = settings.current()
        if (!current.todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        var pending = current.pendingTodoListCreate
        if (!reconcileCreate(session, pending)) return ListResult.NeedsReview()
        if (pending != null) {
            if (!pending.intact(session.serverUrl)) return voidDamaged(pending)
            if (pending.accountGeneration != session.generation) {
                // 其他账户世代登记的意图对当前账户无效：作废，绝不对它的路径联网
                if (!settings.compareAndSetPending(pending, null)) return ListResult.NeedsReview()
                if (retry) return ListResult.Failure(ListFailure.ACCOUNT)
                pending = null
            }
        }
        if (!isOnline()) return ListResult.Failure(ListFailure.OFFLINE)
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        if (home.canBind == false) return ListResult.Failure(ListFailure.DENIED)

        val intent: PendingTodoListCreate
        if (!retry) {
            // 正常创建：已有待决意图时绝不另建（禁止第二个路径），只提示核对
            if (pending != null) return ListResult.NeedsReview()
            val href = try {
                probe.childHref(home.url, probe.newSlug())
            } catch (e: IllegalArgumentException) {
                return ListResult.Failure(ListFailure.NO_HOME)
            }
            if (home.childHrefs.any { sameCollection(it, href) }) return ListResult.NeedsReview()
            val next = PendingTodoListCreate(href = href, name = name, createdAtMs = clock(), accountGeneration = session.generation)
            // 写前持久化待决意图（记录锁内的账户世代）：登记失败绝不发包
            if (!settings.compareAndSetPending(null, next)) return ListResult.NeedsReview()
            intent = next
        } else {
            // 重试：仅原名称、原路径；入锁后再经共用分类核实双证缺席（目标 404 且完整家目录不再列出）才发包
            val existing = pending ?: return ListResult.Failure(ListFailure.CHANGED)
            if (existing.name != name) return ListResult.Failure(ListFailure.CHANGED)
            when (val target = classifyTarget(session, home, existing.href)) {
                is TargetRead.Verified -> return settleVerified(session, existing, target.evidence, false) ?: ListResult.NeedsReview()
                TargetRead.Occupied -> return ListResult.Failure(ListFailure.CREATE_OCCUPIED)
                TargetRead.Gone -> when (absentFromHome(session, existing.href, home)) {
                    true -> Unit
                    false -> return ListResult.NeedsReview(message = "服务器列表仍包含该路径，请核对清单")
                    null -> return ListResult.NeedsReview()
                }
                TargetRead.ReadonlyOnly -> return ListResult.NeedsReview(message = READONLY_MESSAGE)
                is TargetRead.Http -> return ListResult.Failure(failureFor(target.code) ?: ListFailure.CHANGED)
                TargetRead.Unclear -> return ListResult.NeedsReview()
            }
            intent = existing
        }
        if (!journalCreate(session, intent)) return ListResult.NeedsReview()
        return sendCreate(session, home, intent)
    }

    /** 发送创建请求：MKCALENDAR 优先；仅在明确不支持、核实缺席且宣告 extended-mkcol 时回退 MKCOL（同一 href 仅一次）。 */
    private suspend fun sendCreate(session: Session, home: CalendarHome, intent: PendingTodoListCreate): ListResult {
        val url = collectionUrl(home, intent.href) ?: return ListResult.NeedsReview()
        var response = when (val sent = send { client.mkcalendar(url, probe.mkcalendarBody(intent.name)) }) {
            is SendResult.Done -> sent.response
            is SendResult.Lost -> return settleAfterSend(session, intent, rejection = null)
        }
        if (response.code == 405 || response.code == 501) {
            // 回退前核实目标仍缺席（发包前的家目录列表不能作存在证据）：只有明确缺席且服务器宣告 extended-mkcol 才回退
            val absent = (read(url) as? ReadResult.Http)?.code == 404 &&
                absentFromHome(session, intent.href, home) == true
            val extended = capabilities(home)?.extendedMkcol == true
            if (!absent || !extended) return settleAfterSend(session, intent, ListFailure.UNSUPPORTED)
            response = when (val sent = send { client.mkcol(url, probe.mkcolBody(intent.name)) }) {
                is SendResult.Done -> sent.response
                is SendResult.Lost -> return settleAfterSend(session, intent, rejection = null)
            }
        }
        val rejection = failureFor(response.code)
        if (rejection != null) {
            return if (response.code == 412) {
                settleAfterSend(session, intent, rejection = null)
            } else {
                settleAfterSend(session, intent, rejection)
            }
        }
        if (response.code !in 200..299 || response.code == 202 || response.code == 207) {
            return settleAfterSend(session, intent, rejection = null)
        }
        // 2xx 后回读：[registerFound] 统一验证同一 href、日历类型、ONLY 与可写后才注册
        return settleAfterSend(session, intent, rejection = null, allowServerName = response.code == 201)
    }

    /**
     * 发包后的结算（响应丢失 / 202 / 412 / 5xx / 明确拒绝 / 2xx 回读）：重新读取家目录（禁用发包前的缓存）并对目标做共用分类。
     * 已核实 ONLY 可写 → 验证后登记并清意图；占用 → [ListFailure.CREATE_OCCUPIED] 保留；明确拒绝且双证缺席 → 清意图并返回拒绝原因；
     * 其余缺席 → [ListFailure.RETRY_CREATE] 保留；结果不明 → NeedsReview 保留。
     */
    private suspend fun settleAfterSend(session: Session, intent: PendingTodoListCreate, rejection: ListFailure?, allowServerName: Boolean = false): ListResult {
        val home = (verifyHome(session) as? HomeResult.Found)?.home
        val target = classifyTarget(session, home, intent.href)
        if (rejection != null && target is TargetRead.Gone && absentFromHome(session, intent.href, home) == true) {
            // 服务器明确拒绝且双证缺席：本次创建确未发生，清掉意图让用户可重新发起
            finishCreate(session, intent)
            return ListResult.Failure(rejection)
        }
        val settled = settleTarget(session, intent, target, home, Entry.AFTER_SEND, allowServerName) ?: ListResult.NeedsReview()
        return if (rejection != null && settled is ListResult.NeedsReview && settled.message == ListResult.NeedsReview().message) {
            settled.copy(message = rejection.message)
        } else {
            settled
        }
    }

    /**
     * 待决目标的统一结算（只读）：
     * Verified → 验证后登记；Occupied → CREATE_OCCUPIED（零登记、零清空）；Gone + 完整家目录缺席 → RETRY_CREATE（保留）；
     * 401/403/507/409/412/423 → §5 映射（意图与冻结不动）；其余按入口返回 null（恢复）或 NeedsReview。
     */
    private suspend fun settleTarget(
        session: Session,
        intent: PendingTodoListCreate,
        target: TargetRead,
        home: CalendarHome?,
        entry: Entry,
        allowServerName: Boolean = false,
    ): ListResult? {
        val unclear: ListResult? = if (entry == Entry.RECOVERY) null else ListResult.NeedsReview()
        return when (target) {
            is TargetRead.Verified -> settleVerified(session, intent, target.evidence, allowServerName) ?: unclear
            TargetRead.Occupied -> ListResult.Failure(ListFailure.CREATE_OCCUPIED)
            TargetRead.ReadonlyOnly -> ListResult.NeedsReview(message = READONLY_MESSAGE)
            TargetRead.Gone -> when (absentFromHome(session, intent.href, home)) {
                true -> ListResult.Failure(ListFailure.RETRY_CREATE)
                false -> ListResult.NeedsReview(message = "服务器列表仍包含该路径，请核对清单")
                null -> if (entry == Entry.RECOVERY) null else ListResult.NeedsReview()
            }
            is TargetRead.Http -> failureFor(target.code)?.let { ListResult.Failure(it) } ?: unclear
            TargetRead.Unclear -> unclear
        }
    }

    private suspend fun settleVerified(session: Session, intent: PendingTodoListCreate, evidence: CollectionEvidence, allowServerName: Boolean): ListResult? {
        if (!allowServerName) {
            val name = evidence.displayname ?: return null
            if (name != intent.name) return ListResult.Failure(ListFailure.CREATE_OCCUPIED)
        }
        return registerFound(session, evidence, intent)
    }

    /** 家目录完整列表是否不再包含 [href]；[home] 已核实时零联网，否则重新验证家目录；无法确认 → null。 */
    private suspend fun absentFromHome(session: Session, href: String, home: CalendarHome? = null): Boolean? {
        val verified = home ?: (verifyHome(session) as? HomeResult.Found)?.home ?: return null
        return verified.childHrefs.none { sameCollection(it, href) }
    }

    /**
     * 回读到目标存在：统一验证落地地址就是意图路径（精确、同源）、日历资源、仅 VTODO（ONLY）、可写，才按 remote_url 幂等合并登记并清待决意图；
     * 任一不满足不登记、保持意图并返回 NeedsReview（清空失败保留核验信息，下次只读恢复再结算）。
     */
    private suspend fun registerFound(
        session: Session,
        evidence: CollectionEvidence,
        intent: PendingTodoListCreate,
    ): ListResult {
        if (!evidence.matchesTarget(session, intent.href)) {
            return ListResult.NeedsReview(message = "服务器返回的清单路径与预期不一致，请核对清单")
        }
        if (!evidence.isCalendar || evidence.scope != CollectionScope.ONLY) {
            // 服务器忽略限制：不自动删集合或降级使用混合，保留意图等待用户核对
            return ListResult.NeedsReview(message = ListFailure.UNVERIFIED.message)
        }
        if (evidence.readonly) return ListResult.NeedsReview(message = READONLY_MESSAGE)
        val path = collectionPath(session, intent.href) ?: return ListResult.NeedsReview()
        val row = when (val r = register(session, evidence, path, intent.name)) {
            Registration.Refused -> {
                // 同路径既有行属于其他账户或仍冻结：创建登记不触碰该行（不解冻、不改写），意图保留
                return ListResult.NeedsReview(message = "同路径清单处于待核对状态，请先核对清单")
            }
            is Registration.Inserted -> r.row
            is Registration.Merged -> r.row
        }
        // 清空待决：失败时保留意图，下次只读恢复会发现同 remote_url 的集合并再清一次
        finishCreate(session, intent)
        val serverName = evidence.displayname
        return if (serverName != null && serverName != intent.name) {
            ListResult.NeedsReview(calendarId = row.id, message = "清单已创建，服务器名称为「$serverName」，请核对清单")
        } else {
            ListResult.Success(row.id)
        }
    }

    /** 证据必须落在预期路径上：同源规范路径精确相等（含尾斜杠）。 */
    private fun CollectionEvidence.matchesTarget(session: Session, expectedHref: String): Boolean {
        val expected = collectionPath(session, expectedHref) ?: return false
        val actual = try {
            collectionPath(session, href)
        } catch (e: IllegalArgumentException) {
            // 跨源 / 不可解析的 href：不是同一集合
            null
        }
        return actual == expected
    }

    /**
     * 按远端路径定位既有行（同账户、同源规范路径精确相等）并合并远端元数据，否则插入新行。
     * 既有冻结行与其他账户的行一律拒绝（创建登记不解冻、不改写）；既有未冻结行只刷新远端元数据，不清位。
     */
    private fun register(
        session: Session,
        evidence: CollectionEvidence,
        canonicalPath: String,
        requestedName: String,
    ): Registration {
        val existing = findByPath(session, canonicalPath)
        if (existing != null) {
            if (existing.accountId != session.account.id || existing.remoteMissing) return Registration.Refused
            // 已存在行保留 ID、本地覆盖和有效游标，仅刷新远端元数据并合并声明
            val merged = Calendar.mergeDeclared(
                existing,
                DeclaredComponents.fromStorageKey(evidence.declaredComponents.storageKey),
            )
            val updated = calendars.updateDiscoveredMeta(
                id = existing.id,
                displayName = evidence.displayname ?: existing.displayName,
                remoteColor = existing.remoteColor,
                remoteReadonly = evidence.readonly,
                declaredComponents = merged.declaredComponents,
                todoCompat = merged.todoCompat,
            ) ?: existing
            coordinator.postListChange(existing.id, false)
            return Registration.Merged(updated)
        }
        val inserted = calendars.upsert(
            Calendar(
                id = "cal-" + UUID.randomUUID(),
                accountId = session.account.id,
                remoteUrl = canonicalPath,
                displayName = evidence.displayname ?: requestedName,
                remoteColor = null,
                localColor = null,
                isVisible = true,
                isLocalReadonly = false,
                remoteReadonly = evidence.readonly,
                supportsSyncToken = evidence.supportsSyncToken,
                ctag = null,
                syncToken = null,
                sortOrder = (calendars.list().maxOfOrNull { it.sortOrder } ?: -1) + 1,
                updatedAtMs = clock(),
                declaredComponents = DeclaredComponents.VTODO_ONLY,
                eventsEnabled = false,
                todosEnabled = true,
                eventsInitialized = false,
                todosInitialized = false,
                todoCompat = TodoCompat.OFF,
            ),
        )
        // 只有本次实际新插入的清单才请求首拉
        coordinator.postListChange(inserted.id, true)
        return Registration.Inserted(inserted)
    }

    // ---------------------------------------------------------------------------------------------
    // 放弃待决创建
    // ---------------------------------------------------------------------------------------------

    override suspend fun abandonPendingCreate(expectedAccountId: String, expected: PendingTodoListCreate): ListResult {
        var result: ListResult = ListResult.Failure(ListFailure.LOCAL)
        coordinator.runExclusive { result = abandonLocked(expectedAccountId, expected) }
        return result
    }

    private suspend fun abandonLocked(expectedAccountId: String, expected: PendingTodoListCreate): ListResult {
        val session = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        if (session.account.id != expectedAccountId) return ListResult.Failure(ListFailure.ACCOUNT)
        val current = settings.current()
        val pending = current.pendingTodoListCreate ?: return ListResult.Failure(ListFailure.CHANGED)
        // 缺失、损坏、替换（href / 名称 / 时间 / 世代任一不同）均不清意图；旧世代 / 损坏记录的作废只由恢复流程处理
        if (!pending.intact(session.serverUrl) || pending != expected) return ListResult.Failure(ListFailure.CHANGED)
        if (pending.accountGeneration != session.generation) return ListResult.Failure(ListFailure.ACCOUNT)
        if (!current.todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        if (!isOnline()) return ListResult.Failure(ListFailure.OFFLINE)
        // 确认时重新 verifyHome 与 read，禁用缓存；不调用任何带登记或解冻副作用的恢复入口
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        return when (val target = classifyTarget(session, home, pending.href)) {
            TargetRead.Occupied -> {
                // 对已明确存在的目标，放弃须本轮完整家目录列出该路径
                if (home.childHrefs.none { sameCollection(it, pending.href) }) return ListResult.NeedsReview()
                abandonVerified(session, pending)
            }
            is TargetRead.Verified -> if (target.evidence.displayname != null && target.evidence.displayname != pending.name && home.childHrefs.any { sameCollection(it, pending.href) }) abandonVerified(session, pending) else ListResult.NeedsReview(message = "服务器上的清单已变化，请重新核对清单")
            TargetRead.Gone -> when (absentFromHome(session, pending.href, home)) {
                true -> ListResult.Failure(ListFailure.RETRY_CREATE)
                false -> ListResult.NeedsReview(message = "服务器列表仍包含该路径，请核对清单")
                null -> ListResult.NeedsReview()
            }
            TargetRead.ReadonlyOnly -> ListResult.NeedsReview(message = READONLY_MESSAGE)
            is TargetRead.Http -> ListResult.Failure(failureFor(target.code) ?: ListFailure.CHANGED)
            TargetRead.Unclear -> ListResult.NeedsReview()
        }
    }

    /** 占用已核实：重验账户 / 世代、开关与意图后执行一次 CAS；存储异常 → LOCAL，取消上抛，失败后不回写旧快照。 */
    private suspend fun abandonVerified(session: Session, pending: PendingTodoListCreate): ListResult {
        // 网络往返期间可能换号：以锁内重读的账户与世代为准
        val live = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        if (live.account.id != session.account.id || live.generation != session.generation) {
            return ListResult.Failure(ListFailure.ACCOUNT)
        }
        val now = try {
            settings.current()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ListResult.Failure(ListFailure.LOCAL)
        }
        if (!now.todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        if (now.pendingTodoListCreate != pending) return ListResult.Failure(ListFailure.CHANGED)
        if (!reconcileCreate(session, pending)) return ListResult.NeedsReview()
        val cleared = try {
            finishCreate(session, pending)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ListResult.Failure(ListFailure.LOCAL)
        }
        return if (cleared) ListResult.CreateAbandoned else ListResult.Failure(ListFailure.CHANGED)
    }

    // ---------------------------------------------------------------------------------------------
    // 改名
    // ---------------------------------------------------------------------------------------------

    override suspend fun renameList(target: ListTarget, newName: String): ListResult {
        val name = try {
            probe.normalizeName(newName)
        } catch (e: IllegalArgumentException) {
            return ListResult.Failure(ListFailure.INVALID_NAME)
        }
        var result: ListResult = ListResult.Failure(ListFailure.LOCAL)
        coordinator.runExclusive { result = renameLocked(target, name) }
        return result
    }

    private suspend fun renameLocked(target: ListTarget, name: String): ListResult {
        val session = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        if (session.generation != target.accountGeneration) return ListResult.Failure(ListFailure.ACCOUNT)
        if (!settings.current().todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        val row = boundRow(session, target) ?: return ListResult.Failure(ListFailure.CHANGED)
        if (!TodoListPolicy.isIndependent(row.declaredComponents)) return ListResult.Failure(ListFailure.CHANGED)
        if (row.isReadonly || target.readonly) return ListResult.Failure(ListFailure.DENIED)
        if (!isOnline()) return ListResult.Failure(ListFailure.OFFLINE)
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        val href = hrefOf(session, row.remoteUrl) ?: return ListResult.Failure(ListFailure.CHANGED)
        val url = collectionUrl(home, href) ?: return ListResult.Failure(ListFailure.CHANGED)
        // 预读复核：同一规范路径、日历资源、仅 VTODO、可写；HTTP 失败按 §5 状态映射
        val evidence = when (val read = read(url)) {
            is ReadResult.Found -> read.evidence
            is ReadResult.Http -> return ListResult.Failure(failureFor(read.code) ?: ListFailure.CHANGED)
            ReadResult.Unknown -> return ListResult.NeedsReview(calendarId = row.id)
        }
        if (!evidence.matchesTarget(session, href) || !evidence.isCalendar || evidence.scope != CollectionScope.ONLY) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        if (evidence.readonly) return ListResult.Failure(ListFailure.DENIED)
        // 远端原名称缺失即不发；原名已变化（其他设备改名）提示确认，不覆盖
        val remoteName = evidence.displayname ?: return ListResult.Failure(ListFailure.CHANGED)
        if (remoteName != target.displayName) return ListResult.Failure(ListFailure.RENAMED)
        // 发包前重读本地行：预读期间名称 / 路径 / 分类版本 / 冻结位任一变化即不发
        val live = calendars.get(row.id) ?: return ListResult.Failure(ListFailure.CHANGED)
        if (live.displayName != target.displayName || live.remoteUrl != target.href ||
            live.channelRevision != row.channelRevision || live.remoteMissing || live.isReadonly
        ) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        val operation = TodoListOperation(row.id, session.account.id, session.generation.toLong(), row.remoteUrl,
            target.displayName, name, "RENAME", clock())
        if (!listOperations.insert(operation)) return ListResult.NeedsReview(calendarId = row.id)
        coordinator.notifyListReviewChanged()
        val response = when (val sent = send { client.proppatch(url, probe.proppatchBody(name), EtagNormalizer.strongToken(evidence.etag)) }) {
            is SendResult.Done -> sent.response
            is SendResult.Lost -> return verifyRename(session, url, href, row, operation)
        }
        // 未通过属性核验的 207 不能报告本次改名成功，也不能推断未执行。保留意图供下一次只读核对。
        if (response.code == 207 && !probe.displayNamePatched(response, href)) {
            return ListResult.NeedsReview(calendarId = row.id)
        }
        // 5xx 无法排除已执行。仅明确拒绝可直接结算，其余统一回读。
        if (response.code in 400..499) {
            failureFor(response.code)?.let {
                if (listOperations.remove(operation)) coordinator.notifyListReviewChanged()
                return ListResult.Failure(it)
            }
        }
        return verifyRename(session, url, href, row, operation)
    }

    /** 回读复用身份校验（账户、规范 href、日历 ONLY、可写），确认 displayname 已由原名称变为期望名称 才更新本地（只更新 displayName）。 */
    private suspend fun verifyRename(
        session: Session,
        url: String,
        href: String,
        row: Calendar,
        operation: TodoListOperation,
    ): ListResult {
        val evidence = (read(url) as? ReadResult.Found)?.evidence
            ?: return ListResult.NeedsReview(calendarId = row.id)
        if (!evidence.matchesTarget(session, href) || !evidence.isCalendar || evidence.scope != CollectionScope.ONLY) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        if (evidence.readonly) return ListResult.NeedsReview(calendarId = row.id)
        if (evidence.displayname != operation.desiredName) return ListResult.NeedsReview(calendarId = row.id)
        val updated = db.transaction { tx ->
            tx.exec("""UPDATE calendars SET display_name = ?, updated_at_ms = ?
                WHERE id = ? AND account_id = ? AND remote_url = ? AND display_name = ?
                AND remote_missing = 0 AND remote_readonly = 0
                AND EXISTS (SELECT 1 FROM accounts WHERE id = ? AND account_generation = ?)""",
                operation.desiredName, clock(), row.id, operation.accountId, operation.remoteUrl, operation.displayName,
                operation.accountId, operation.generation)
            tx.changes() == 1L
        }
        // A crash after the local update but before removing the intent is also safe to settle.
        if (!updated) {
            val live = calendars.get(row.id)
            if (accounts.get()?.accountGeneration?.toLong() != operation.generation ||
                live == null || live.accountId != operation.accountId || live.remoteUrl != operation.remoteUrl ||
                live.displayName != operation.desiredName || live.remoteMissing || live.remoteReadonly
            ) return ListResult.Failure(ListFailure.CHANGED)
        }
        if (listOperations.remove(operation)) coordinator.notifyListReviewChanged()
        coordinator.postListChange(row.id, false)
        return ListResult.Success(row.id)
    }

    override suspend fun dismissRename(target: ListTarget, expected: TodoListOperation): ListResult {
        var result: ListResult = ListResult.Failure(ListFailure.LOCAL)
        coordinator.runExclusive { result = dismissRenameLocked(target, expected) }
        return result
    }

    private suspend fun dismissRenameLocked(target: ListTarget, expected: TodoListOperation): ListResult {
        val session = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        if (session.account.id != target.accountId || session.generation != target.accountGeneration ||
            expected.accountId != session.account.id || expected.generation != session.generation.toLong()
        ) return ListResult.Failure(ListFailure.ACCOUNT)
        if (expected.kind != "RENAME" || expected.calendarId != target.calendarId || expected.remoteUrl != target.href ||
            expected !in listOperations.pending(session.account.id, session.generation.toLong())
        ) return ListResult.Failure(ListFailure.CHANGED)
        if (!settings.current().todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        val row = boundRow(session, target) ?: return ListResult.Failure(ListFailure.CHANGED)
        if (!TodoListPolicy.isIndependent(row.declaredComponents)) return ListResult.Failure(ListFailure.CHANGED)
        if (!isOnline()) return ListResult.Failure(ListFailure.OFFLINE)
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        val href = hrefOf(session, expected.remoteUrl) ?: return ListResult.Failure(ListFailure.CHANGED)
        if (!isDirectChild(session, home, href)) return ListResult.Failure(ListFailure.CHANGED)
        val url = collectionUrl(home, href) ?: return ListResult.Failure(ListFailure.CHANGED)
        when (val found = read(url)) {
            is ReadResult.Found -> {
                val evidence = found.evidence
                if (!evidence.matchesTarget(session, href) || !evidence.isCalendar || evidence.scope != CollectionScope.ONLY ||
                    evidence.displayname.isNullOrBlank()
                ) return ListResult.NeedsReview(calendarId = row.id)
                if (evidence.displayname == expected.desiredName) return verifyRename(session, url, href, row, expected)
            }
            is ReadResult.Http -> if (found.code != 404 || absentFromHome(session, href, home) != true) {
                return ListResult.NeedsReview(calendarId = row.id)
            }
            ReadResult.Unknown -> return ListResult.NeedsReview(calendarId = row.id)
        }
        if (session() == null || accounts.get()?.accountGeneration != target.accountGeneration || boundRow(session, target) != row) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        if (!listOperations.remove(expected)) return ListResult.Failure(ListFailure.CHANGED)
        coordinator.notifyListReviewChanged()
        return ListResult.Success(row.id)
    }

    private suspend fun recoverRenames(session: Session): ListResult? {
        val operations = listOperations.pending(session.account.id, session.generation.toLong()).filter { it.kind == "RENAME" }
        if (operations.isEmpty() || !isOnline()) return null
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        var result: ListResult? = null
        for (operation in operations) {
            val row = calendars.get(operation.calendarId)
            if (row == null || row.accountId != session.account.id || row.remoteUrl != operation.remoteUrl ||
                row.remoteMissing || row.remoteReadonly || !TodoListPolicy.isIndependent(row.declaredComponents) ||
                (row.displayName != operation.displayName && row.displayName != operation.desiredName)
            ) {
                result = ListResult.Failure(ListFailure.CHANGED)
                continue
            }
            val href = hrefOf(session, operation.remoteUrl)
            val url = href?.takeIf { isDirectChild(session, home, it) }?.let { collectionUrl(home, it) }
            if (href == null || url == null) {
                result = ListResult.Failure(ListFailure.CHANGED)
                continue
            }
            result = verifyRename(session, url, href, row, operation)
        }
        return result
    }

    // ---------------------------------------------------------------------------------------------
    // 删除
    // ---------------------------------------------------------------------------------------------

    override suspend fun reviewFrozen(target: ListTarget): FrozenReview {
        var result = FrozenReview.UNAVAILABLE
        coordinator.runExclusive { result = reviewFrozenLocked(target) }
        return result
    }

    private suspend fun reviewFrozenLocked(target: ListTarget): FrozenReview {
        if (calendars.isExternallyMissing(target.calendarId)) return externalReview.reviewLocked(target)
        val session = session() ?: return FrozenReview.CHANGED
        if (session.account.id != target.accountId || session.generation != target.accountGeneration) return FrozenReview.CHANGED
        val row = calendars.get(target.calendarId) ?: return FrozenReview.CHANGED
        if (row.accountId != target.accountId || row.remoteUrl != target.href || row.displayName != target.displayName ||
            row.isReadonly != target.readonly || !row.remoteMissing) return FrozenReview.CHANGED
        if (!settings.current().todosServerSyncEnabled) return FrozenReview.DISABLED
        if (!isOnline()) return FrozenReview.OFFLINE
        val home = (verifyHome(session) as? HomeResult.Found)?.home ?: return FrozenReview.UNAVAILABLE
        val href = hrefOf(session, row.remoteUrl) ?: return FrozenReview.CHANGED
        if (!isDirectChild(session, home, href)) return FrozenReview.UNAVAILABLE
        val url = collectionUrl(home, href) ?: return FrozenReview.UNAVAILABLE
        val listed = home.childHrefs.any { sameCollection(it, href) }
        return when (val targetRead = read(url)) {
            is ReadResult.Found -> {
                val evidence = targetRead.evidence
                if (listed && evidence.isCalendar && evidence.matchesTarget(session, href)) FrozenReview.PRESENT
                else FrozenReview.UNAVAILABLE
            }
            is ReadResult.Http -> {
                if (targetRead.code != 404 || listed) return FrozenReview.UNAVAILABLE
                val op = calendars.pendingDeletes(session.account.id, session.generation).singleOrNull {
                    it.calendarId == row.id && it.remoteUrl == row.remoteUrl &&
                        it.displayName == row.displayName && it.phase == "CLEANUP"
                } ?: return FrozenReview.ABSENT_UNCONFIRMED
                if (finishVerifiedDelete(op) is ListResult.Success) FrozenReview.CLEANED else FrozenReview.UNAVAILABLE
            }
            ReadResult.Unknown -> FrozenReview.UNAVAILABLE
        }
    }

    override suspend fun deleteList(confirmed: ListTarget): ListResult {
        var result: ListResult = ListResult.Failure(ListFailure.LOCAL)
        coordinator.runExclusive { result = deleteLocked(confirmed) }
        return result
    }

    private suspend fun deleteLocked(confirmed: ListTarget): ListResult {
        val session = session() ?: return ListResult.Failure(ListFailure.ACCOUNT)
        val current = settings.current()
        if (!current.todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        if (session.generation != confirmed.accountGeneration) return ListResult.Failure(ListFailure.ACCOUNT)
        val row = boundRow(session, confirmed) ?: return ListResult.Failure(ListFailure.CHANGED)
        // 资格：已初始化、可见、明确 ONLY 的独立清单；混合、未知、只读、冻结状态全部阻止
        if (!row.todosInitialized || !row.isVisible || !TodoListPolicy.isIndependent(row.declaredComponents)) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        if (row.isReadonly || confirmed.readonly) return ListResult.Failure(ListFailure.DENIED)
        // 默认清单保护：指定默认、自动选择当前生效的默认、最后一个独立清单都不可删
        val siblings = calendars.list()
        val effectiveDefault = TodoListPolicy.resolve(current, TodoListPolicy.candidates(current, row.accountId, siblings)).calendarId
        if (current.defaultTodoCalendarId == row.id || effectiveDefault == row.id) return ListResult.Failure(ListFailure.PROTECTED)
        val remaining = siblings.filter {
            it.id != row.id && it.accountId == row.accountId && it.isVisible && !it.isReadonly && !it.remoteMissing &&
                TodoListPolicy.isIndependent(it.declaredComponents)
        }
        if (remaining.isEmpty()) return ListResult.Failure(ListFailure.PROTECTED)
        // 判空与依赖（同一事务）：本地全部 todos（含已完成、取消、归档）、冲突、待上传、重复操作、事件及异常索引
        val local = db.transaction { tx ->
            LocalState(
                count = todos.countByCalendar(tx, row.id),
                conflict = todos.hasConflicts(tx, row.id),
                pending = outbox.hasPendingForCalendar(tx, row.id),
                recurrence = recurrences.hasOperationsForCalendar(tx, row.id),
                dependencies = calendars.hasDeleteDependencies(tx, row.id),
            )
        }
        if (local.count > 0) return ListResult.Failure(ListFailure.NOT_EMPTY, local.count)
        if (local.conflict || local.pending || local.recurrence || local.dependencies) {
            return ListResult.Failure(ListFailure.DEPENDENCY)
        }
        if (!isOnline()) return ListResult.Failure(ListFailure.OFFLINE)
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        val href = hrefOf(session, row.remoteUrl) ?: return ListResult.Failure(ListFailure.CHANGED)
        val url = collectionUrl(home, href) ?: return ListResult.Failure(ListFailure.CHANGED)
        // 同一轮预读复核身份（发包前）：同一规范 href、日历资源类型、ONLY、可写、已确认的名称；任一不满足不发包
        val evidence = when (val read = read(url)) {
            is ReadResult.Found -> read.evidence
            is ReadResult.Http -> return ListResult.Failure(failureFor(read.code) ?: ListFailure.CHANGED)
            ReadResult.Unknown -> return ListResult.NeedsReview(calendarId = row.id)
        }
        if (!evidence.matchesTarget(session, href) || !evidence.isCalendar || evidence.scope != CollectionScope.ONLY) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        if (evidence.readonly) return ListResult.Failure(ListFailure.DENIED)
        if (evidence.displayname == null || evidence.displayname != confirmed.displayName) {
            return ListResult.Failure(ListFailure.CHANGED)
        }
        // 远端空状态：完整 Depth 1 列表，任何成员均阻止，计数不明也阻止；HTTP 失败保留状态码（§5 映射）
        when (val members = members(url)) {
            is MembersResult.Found -> if (members.summary.memberCount > 0) {
                val remoteTasks = members.summary.taskCount
                return if (remoteTasks == null || remoteTasks == 0) {
                    ListResult.Failure(ListFailure.UNKNOWN_MEMBER)
                } else {
                    ListResult.Failure(ListFailure.NOT_EMPTY, remoteTasks.toLong())
                }
            } else {
                val self = members.summary.self
                if (self == null || !self.matchesTarget(session, href) || !self.isCalendar ||
                    self.scope != CollectionScope.ONLY || self.readonly || self.displayname != confirmed.displayName
                ) return ListResult.NeedsReview(calendarId = row.id)
            }
            is MembersResult.Http -> return ListResult.Failure(failureFor(members.code) ?: ListFailure.CHANGED)
            MembersResult.Unknown -> return ListResult.NeedsReview(calendarId = row.id)
        }
        val pendingHref = current.pendingTodoListCreate?.href
        // 置位事务：重读本地身份（账户、路径、分类版本、确认名称、权限、冻结位）与待决创建意图，复检依赖与异常索引（异路径索引行
        // 指示异常资源，任何远端 DELETE 之前拒绝），任一不一致即回滚不发包；全部通过才置位冻结（写屏障）
        val frozen = db.transaction { tx ->
            val live = calendars.get(tx, row.id) ?: return@transaction false
            val identityOk = live.accountId == session.account.id && live.remoteUrl == row.remoteUrl &&
                live.channelRevision == row.channelRevision && live.displayName == confirmed.displayName &&
                live.declaredComponents == row.declaredComponents && !live.remoteMissing && !live.isReadonly && live.isVisible
            val intentClear = pendingHref == null || !sameCollection(pendingHref, href)
            if (!identityOk || !intentClear || calendars.hasDeleteDependencies(tx, row.id) || todos.hasConflicts(tx, row.id) ||
                calendars.hasIndexRowsOutsideCollection(tx, row.id, live.remoteUrl)
            ) {
                false
            } else {
                calendars.beginDeleteVerification(tx, live, session.generation)
            }
        }
        if (!frozen) return ListResult.Failure(ListFailure.CHANGED)
        // 置位成功即登记刷新：协调器在锁外（含异常 / 取消）派发
        coordinator.postListChange(row.id, false)
        val response = when (val sent = send { client.deleteCollection(url, EtagNormalizer.strongToken(evidence.etag)) }) {
            is SendResult.Done -> sent.response
            // 响应丢失 / 取消：保留冻结与本地数据，结果不明
            is SendResult.Lost -> return ListResult.NeedsReview(calendarId = row.id)
        }
        val op = PendingListDelete(session.account.id, session.generation, row.id, row.remoteUrl, confirmed.displayName)
        if (response.code == 200 || response.code == 204) {
            if (!calendars.recordDeleteSuccess(op)) return ListResult.NeedsReview(calendarId = row.id)
            return verifyDeletion(session, op.copy(phase = "CLEANUP"), url, href)
        }
        val reason = failureFor(response.code)
        if (reason != null && response.code in 400..499) {
            // 明确拒绝：只有重新读到目标仍是可写独立清单且身份一致（账户 / 路径 / 确认名称 / 冻结位）才经唯一解冻入口撤销本次屏障；
            // 目标已不在、已成混合 / 只读或结果不明则保留冻结
            val still = unfreezeIfVerified(session, row, url, href, confirmed.displayName, op)
            return if (still) ListResult.Failure(reason) else ListResult.NeedsReview(calendarId = row.id)
        }
        // 202 / 5xx / 207 / 其他：结果不明，保持冻结（下次同步只读核验），不自动重发
        return ListResult.NeedsReview(calendarId = row.id)
    }

    /** 双核验：目标 Depth 0 PROPFIND 404 且同账户完整家目录（重新读取）缺席才允许清理；任一不明即保留冻结。 */
    private suspend fun verifyDeletion(session: Session, op: PendingListDelete, url: String, href: String): ListResult {
        val targetGone = (read(url) as? ReadResult.Http)?.code == 404
        val absent = absentFromHome(session, href) == true
        if (!targetGone || !absent) return ListResult.NeedsReview(calendarId = op.calendarId)
        return finishVerifiedDelete(op)
    }

    /** 调用前必须已确认同一目标返回 404，且完整家目录列表缺席。 */
    private fun finishVerifiedDelete(op: PendingListDelete): ListResult {
        val cleaned = try {
            calendars.finishDelete(op)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            false
        } catch (_: java.sql.SQLException) {
            false
        }
        if (cleaned) coordinator.postListChange(op.calendarId, false)
        return if (cleaned) ListResult.Success(op.calendarId) else ListResult.NeedsReview(calendarId = op.calendarId)
    }

    private data class LocalState(
        val count: Long,
        val conflict: Boolean,
        val pending: Boolean,
        val recurrence: Boolean,
        val dependencies: Boolean,
    )

    // ---------------------------------------------------------------------------------------------
    // 只读恢复待决创建 / 冻结行只读核实
    // ---------------------------------------------------------------------------------------------

    override suspend fun recoverPendingCreate(): ListResult? {
        var result: ListResult? = null
        coordinator.runExclusive { result = recoverPendingCreateLocked() }
        return result
    }

    /**
     * 只读恢复（持锁时由同步引擎在待办推送、普通发现之前调用；也可经 [recoverPendingCreate] 在锁内执行）：
     * 不发 MKCALENDAR / MKCOL / PROPPATCH / DELETE。
     * 待决意图：损坏 / 世代不符 → 零联网作废（ACCOUNT）；同账户已登记独立行（未冻结、非远端只读、登记不早于意图）→ 直接结算；
     * 否则联网共用分类：已核实 ONLY 可写 → 合并登记并清待决；占用 → CREATE_OCCUPIED；双证缺席 → [ListFailure.RETRY_CREATE]；
     * 结果不明 → null / NeedsReview。
     */
    override suspend fun recoverPendingCreateLocked(): ListResult? {
        val current = settings.current()
        val session = session() ?: return if (current.pendingTodoListCreate == null) null else ListResult.Failure(ListFailure.ACCOUNT)
        // 删除恢复不覆盖待决创建的结果。没有创建意图时，可向调用方报告本地存储故障。
        val cleanupFailure = if (current.todosServerSyncEnabled) recoverDeletes(session) else null
        val renameRecovery = if (current.todosServerSyncEnabled) recoverRenames(session) else null
        if (!reconcileCreate(session, current.pendingTodoListCreate)) return ListResult.NeedsReview()
        val pending = current.pendingTodoListCreate ?: return renameRecovery ?: cleanupFailure
        if (!pending.intact(session.serverUrl)) return voidDamaged(pending)
        if (pending.accountGeneration != session.generation) {
            settings.compareAndSetPending(pending, null)
            return ListResult.Failure(ListFailure.ACCOUNT)
        }
        if (!current.todosServerSyncEnabled) return ListResult.Failure(ListFailure.DISABLED)
        if (!journalCreate(session, pending)) return ListResult.NeedsReview()
        if (!isOnline()) return null
        val home = when (val h = verifyHome(session)) {
            is HomeResult.Found -> h.home
            is HomeResult.Failed -> return ListResult.Failure(h.reason)
        }
        // 同路径本地行：仅当同账户、独立、未冻结、非远端只读且登记时间不早于意图时才直接结算（崩溃结算）；否则继续联网取证
        val path = collectionPath(session, pending.href) ?: return ListResult.NeedsReview()
        val local = findByPath(session, path)
        if (local != null && local.accountId == session.account.id && TodoListPolicy.isIndependent(local.declaredComponents) &&
            !local.remoteMissing && !local.remoteReadonly && local.displayName == pending.name && local.updatedAtMs >= pending.createdAtMs
        ) {
            finishCreate(session, pending)
            coordinator.postListChange(local.id, false)
            return ListResult.Success(local.id)
        }
        val target = classifyTarget(session, home, pending.href)
        return settleTarget(session, pending, target, home, Entry.RECOVERY)
    }

    /** 损坏的意图：零联网并就地作废（清空），提示用户重新创建。 */
    private suspend fun voidDamaged(pending: PendingTodoListCreate): ListResult {
        settings.compareAndSetPending(pending, null)
        return ListResult.NeedsReview(message = "待决的创建记录已损坏，已作废，请重新创建")
    }

    private suspend fun recoverDeletes(session: Session): ListResult? {
        val ops = try {
            calendars.pendingDeletes(session.account.id, session.generation).filter { it.phase == "CLEANUP" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ListResult.Failure(ListFailure.LOCAL)
        }
        if (ops.isEmpty() || !isOnline()) return null
        val home = (verifyHome(session) as? HomeResult.Found)?.home ?: return null
        var failure: ListResult? = null
        for (op in ops) {
            val href = hrefOf(session, op.remoteUrl) ?: continue
            val url = collectionUrl(home, href) ?: continue
            try {
                verifyDeletion(session, op, url, href)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 保留该清单的冻结和操作记录，继续下一条。
                failure = ListResult.NeedsReview(calendarId = op.calendarId)
            }
        }
        return failure
    }

    /** 重新读取 [url]：仍是可写独立日历且账户 / 路径 / 确认名称 / 冻结位同事务一致才清除冻结位，返回是否清除。 */
    private suspend fun unfreezeIfVerified(session: Session, row: Calendar, url: String, href: String, confirmedName: String, op: PendingListDelete): Boolean {
        val evidence = (read(url) as? ReadResult.Found)?.evidence ?: return false
        if (!evidence.matchesTarget(session, href) || !evidence.isCalendar || evidence.scope != CollectionScope.ONLY || evidence.readonly) return false
        if (evidence.displayname == null || evidence.displayname != confirmedName) return false
        val cleared = calendars.cancelRejectedDelete(op)
        if (cleared) coordinator.postListChange(row.id, false)
        return cleared
    }

    // ---------------------------------------------------------------------------------------------
    // 共用只读分类
    // ---------------------------------------------------------------------------------------------

    /**
     * 待决创建目标路径的共用只读分类（裁决「证据与状态机」）：会话已验证、[home] 为本轮重新核实的同源家目录（null 时无法取证）、
     * 原路径为家目录的直接子项、Depth 0 严格 207 唯一目标（[CollectionProbe.read]）、规范 href 精确一致；任何前置不满足 → [TargetRead.Unclear]。
     * 证据表：已核实日历 scope MIXED / OTHER / ABSENT → 占用；已正向核实为普通 DAV 集合（[CollectionEvidence.isPlainCollection]）→ 占用；
     * 日历 ONLY 可写 → Verified；日历 ONLY 只读、组件 UNCHECKED、类型不明、文件、错路径、冲突 → Unclear。协程取消上抛。
     */
    private suspend fun classifyTarget(session: Session, home: CalendarHome?, href: String): TargetRead {
        if (home == null || !isDirectChild(session, home, href)) return TargetRead.Unclear
        val url = collectionUrl(home, href) ?: return TargetRead.Unclear
        return when (val read = read(url)) {
            is ReadResult.Found -> classifyEvidence(session, read.evidence, href)
            is ReadResult.Http -> if (read.code == 404) TargetRead.Gone else TargetRead.Http(read.code)
            ReadResult.Unknown -> TargetRead.Unclear
        }
    }

    private fun classifyEvidence(session: Session, evidence: CollectionEvidence, href: String): TargetRead {
        if (!evidence.matchesTarget(session, href)) return TargetRead.Unclear
        if (evidence.isCalendar) {
            return when (evidence.scope) {
                CollectionScope.ONLY -> if (evidence.readonly) TargetRead.ReadonlyOnly else TargetRead.Verified(evidence)
                CollectionScope.MIXED, CollectionScope.OTHER, CollectionScope.ABSENT -> TargetRead.Occupied
                CollectionScope.UNCHECKED -> TargetRead.Unclear
            }
        }
        return if (evidence.isPlainCollection) TargetRead.Occupied else TargetRead.Unclear
    }

    /** 原路径必须是家目录的直接子项（仅一层）。 */
    private fun isDirectChild(session: Session, home: CalendarHome, href: String): Boolean {
        val homePath = collectionPath(session, home.url) ?: return false
        return href.trimEnd('/').substringBeforeLast('/', "") + "/" == homePath
    }

    // ---------------------------------------------------------------------------------------------
    // 内部
    // ---------------------------------------------------------------------------------------------

    /** 锁内解析当前账户：凭据仓库有当前凭据且与账户行一致才有效。 */
    private suspend fun session(): Session? {
        val creds = credentials() ?: return null
        val account = accounts.get() ?: return null
        if (account.serverUrl != creds.serverUrl || account.username != creds.username) return null
        if (account.homeSetUrl.isNullOrBlank()) return null
        return Session(account, creds.serverUrl)
    }

    /** 规范集合路径（含尾斜杠）：跨源 / 非法 → null。 */
    private fun collectionPath(session: Session, url: String): String? =
        HrefNormalizer.canonicalize(url, session.serverUrl)?.let { it.trimEnd('/') + "/" }

    private fun hrefOf(session: Session, url: String): String? = collectionPath(session, url)

    /** 按同源规范路径精确定位既有行（不做尾缀匹配）。 */
    private fun findByPath(session: Session, canonicalPath: String): Calendar? =
        calendars.list().firstOrNull { row ->
            row.accountId == session.account.id && collectionPath(session, row.remoteUrl) == canonicalPath
        }

    /** 确认对象绑定校验：账户、ID、路径与名称均须与当前行一致，且行未处于删除冻结。 */
    private fun boundRow(session: Session, target: ListTarget): Calendar? {
        val row = calendars.get(target.calendarId) ?: return null
        if (row.accountId != session.account.id || row.accountId != target.accountId) return null
        if (row.remoteUrl != target.href || row.displayName != target.displayName) return null
        if (row.remoteMissing) return null
        return row
    }

    /**
     * 重新验证账户对应的家目录。网络失败 → [ListFailure.OFFLINE]；跨源重定向 → [ListFailure.UNSAFE]；
     * HTTP 失败按 §5 状态映射（401/403/507/409/412/423）；协议错误 / 参数错误 → [ListFailure.NO_HOME]。协程取消上抛。
     */
    private suspend fun verifyHome(session: Session): HomeResult = try {
        HomeResult.Found(probe.verifyHome(session.account.homeSetUrl))
    } catch (e: CancellationException) {
        throw e
    } catch (e: CalDavException) {
        HomeResult.Failed(
            when (e.kind) {
                CalDavFailure.NETWORK -> ListFailure.OFFLINE
                CalDavFailure.REDIRECT -> ListFailure.UNSAFE
                CalDavFailure.PROTOCOL -> ListFailure.NO_HOME
            },
        )
    } catch (e: CollectionHttpException) {
        HomeResult.Failed(failureFor(e.response.code) ?: ListFailure.NO_HOME)
    } catch (e: IllegalArgumentException) {
        HomeResult.Failed(ListFailure.NO_HOME)
    }

    private suspend fun capabilities(home: CalendarHome): CollectionCapabilities? = try {
        probe.capabilities(home.url)
    } catch (e: CollectionHttpException) {
        null
    } catch (e: CalDavException) {
        null
    }

    private fun collectionUrl(home: CalendarHome, href: String): String? = try {
        probe.absoluteUrl(home.url, href)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** 单发集合写请求：网络 / 协议 / 重定向异常统一归为 [SendResult.Lost]；协程取消上抛。 */
    private suspend fun send(block: suspend () -> DavResponse): SendResult = try {
        SendResult.Done(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: CalDavException) {
        SendResult.Lost(e)
    } catch (e: CollectionHttpException) {
        SendResult.Lost(e)
    }

    private suspend fun read(url: String): ReadResult = try {
        when (val read = probe.read(url)) {
            is CollectionRead.Found -> ReadResult.Found(read.evidence)
            is CollectionRead.Http -> ReadResult.Http(read.response.code)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: CollectionHttpException) {
        ReadResult.Http(e.response.code)
    } catch (e: CalDavException) {
        ReadResult.Unknown
    } catch (e: IllegalArgumentException) {
        ReadResult.Unknown
    }

    /** Depth 1 成员概览：明确的 HTTP 失败保留状态码（§5 映射），网络 / 协议失败为 Unknown；协程取消上抛。 */
    private suspend fun members(url: String): MembersResult = try {
        MembersResult.Found(probe.members(url))
    } catch (e: CancellationException) {
        throw e
    } catch (e: CollectionHttpException) {
        MembersResult.Http(e.response.code)
    } catch (e: Exception) {
        MembersResult.Unknown
    }

    /** §5 状态映射：401/403/507 → AUTH/DENIED/SPACE，409 → NO_HOME，412 → CHANGED，423 → LOCKED。 */
    private fun failureFor(code: Int): ListFailure? = when (code) {
        401 -> ListFailure.AUTH
        403 -> ListFailure.DENIED
        507 -> ListFailure.SPACE
        409 -> ListFailure.NO_HOME
        412 -> ListFailure.CHANGED
        423 -> ListFailure.LOCKED
        else -> null
    }

    /** 持久化意图的完整性（探测前验证）：名称非空、时间键可解码（非负）、href 是同源规范集合路径（含尾斜杠、可直接解析）。 */
    private fun PendingTodoListCreate.intact(serverUrl: String): Boolean =
        name.isNotBlank() && createdAtMs >= 0L && href.endsWith("/") && href.startsWith("/") && !href.startsWith("//") &&
            HrefNormalizer.canonicalize(href, serverUrl) == href

    private fun sameCollection(href: String, other: String): Boolean = href.trimEnd('/') == other.trimEnd('/')

    private companion object {
        const val READONLY_MESSAGE = "服务器将清单标记为只读，请核对清单"
    }
}
