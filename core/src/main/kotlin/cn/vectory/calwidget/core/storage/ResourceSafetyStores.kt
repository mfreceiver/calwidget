package cn.vectory.calwidget.core.storage

/** 通用资源 Outbox 操作类型（与 `sync_outbox` / `todo_outbox` / `contact_outbox` 的 `op_kind` 对应）。 */
enum class ResourceOpKind(val storageKey: String) {
    CREATE("CREATE"),
    UPDATE("UPDATE"),
    MOVE("MOVE"),
    DELETE("DELETE"),
    ;

    companion object {
        fun fromStorageKey(key: String): ResourceOpKind =
            entries.firstOrNull { it.storageKey == key }
                ?: throw IllegalArgumentException("未知的 ResourceOpKind：$key")
    }
}

/** 通用资源同步状态（与 `todos.sync_status` / `contacts.sync_status` 对应）。 */
enum class ResourceSyncStatus(val storageKey: String) {
    CLEAN("CLEAN"),
    NEW_LOCAL("NEW_LOCAL"),
    MODIFIED_LOCAL("MODIFIED_LOCAL"),
    DELETED_LOCAL("DELETED_LOCAL"),
    CONFLICT("CONFLICT"),
    ERROR("ERROR"),
    ;

    companion object {
        fun fromStorageKey(key: String): ResourceSyncStatus =
            entries.firstOrNull { it.storageKey == key }
                ?: throw IllegalArgumentException("未知的 ResourceSyncStatus：$key")
    }
}

/** 资源级恢复表集合映射：待办（`todo_*`）与联系人（`contact_*`）共享同一套恢复原语。 */
enum class ResourceTableSet(
    val putAttemptsTable: String,
    val tagPairsTable: String,
    val recreateBaselinesTable: String,
    val sharedPathsTable: String,
    val outboxTable: String,
    val entityIdColumn: String,
    val containerIdColumn: String,
    val bodyColumn: String,
) {
    TODO(
        putAttemptsTable = "todo_put_attempts",
        tagPairsTable = "todo_tag_pairs",
        recreateBaselinesTable = "todo_recreate_baselines",
        sharedPathsTable = "todo_shared_paths",
        outboxTable = "todo_outbox",
        entityIdColumn = "todo_id",
        containerIdColumn = "calendar_id",
        bodyColumn = "icalendar_data",
    ),
    CONTACT(
        putAttemptsTable = "contact_put_attempts",
        tagPairsTable = "contact_tag_pairs",
        recreateBaselinesTable = "contact_recreate_baselines",
        sharedPathsTable = "contact_shared_paths",
        outboxTable = "contact_outbox",
        entityIdColumn = "contact_id",
        containerIdColumn = "addressbook_id",
        bodyColumn = "vcard_data",
    ),
}

/** 单次 PUT 请求的条件头类型。 */
enum class PutAttemptCond {
    IF_NONE_MATCH_ANY,
    IF_MATCH,
    NONE,
    ;

    companion object {
        fun fromStorageKey(key: String): PutAttemptCond =
            entries.firstOrNull { it.name == key } ?: NONE
    }
}

/** 单次 PUT 尝试的结果：未知（网络失败/5xx/进程退出）、明确拒绝、已获 2xx 确认。 */
enum class ResourcePutResult {
    UNKNOWN,
    REJECTED,
    CONFIRMED,
    ;

    companion object {
        fun fromStorageKey(key: String): ResourcePutResult =
            entries.firstOrNull { it.name == key } ?: UNKNOWN
    }
}

/** 恢复基线来源分类：只有 `CONFIRMED` 构成独立依据，`LEGACY` 仅作路径提示不授权。 */
enum class BaselineKind {
    CONFIRMED,
    LEGACY,
    ;

    companion object {
        fun fromStorageKey(key: String): BaselineKind =
            entries.firstOrNull { it.name == key } ?: LEGACY
    }
}

/** §13.3 授权证据判定结果。 */
enum class ResourceEvidenceDecision {
    /** 强 ETag 且配对指纹有效，允许直接授权条件覆盖/删除。 */
    ALLOW,

    /** 弱 ETag、无标签、未配对或缺指纹旧记录，禁止直接授权，必须先 GET 核实并重新配对。 */
    REQUIRE_REVERIFY,

    /** 存在结果 `UNKNOWN` 的尝试：仅允许在 `GET` 匹配同一尝试内容时以 `If-Match` 认领。 */
    CLAIM_ONLY_IF_MATCH,

    /** 存在结果 `UNKNOWN` 的尝试：禁止删除远端资源。 */
    DENY_DELETE,

    /** 被明确拒绝的尝试或 `LEGACY` 遗留基线：禁止授权覆盖/删除。 */
    DENY,
}

/** `*_put_attempts` 行记录。 */
data class ResourcePutAttempt(
    val attemptNo: Long,
    val entityId: String,
    val generation: Long,
    val opKind: ResourceOpKind,
    val containerId: String,
    val href: String,
    val body: String,
    val entityVersion: Int,
    val condKind: PutAttemptCond,
    val condEtag: String?,
    val result: ResourcePutResult,
    val directEtag: String?,
    val createdAtMs: Long,
) {
    val isConfirmed: Boolean get() = result == ResourcePutResult.CONFIRMED
    val isRejected: Boolean get() = result == ResourcePutResult.REJECTED
    val isUnknown: Boolean get() = result == ResourcePutResult.UNKNOWN
}

/** `*_tag_pairs` 行记录（仅保存规范表示指纹 `contentFp`，不存储全文）。 */
data class ResourceTagPair(
    val entityId: String,
    val href: String,
    val etag: String,
    val contentFp: String,
    val source: TagPairSource?,
    val generation: Long,
    val observedAtMs: Long,
)

/** `*_recreate_baselines` 行记录。 */
data class ResourceRecreateBaseline(
    val entityId: String,
    val href: String,
    val body: String,
    val kind: BaselineKind,
) {
    val isConfirmed: Boolean get() = kind == BaselineKind.CONFIRMED
}

/** 判断 [etag] 是否为非空强 ETag（排除 null、空白以及大小写不敏感 `W/` 弱标签）。 */
fun isStrongEtag(etag: String?): Boolean {
    if (etag.isNullOrBlank()) return false
    val trimmed = etag.trim()
    return !trimmed.startsWith("W/", ignoreCase = true)
}

/**
 * 纯函数实现 `docs/DESIGN.md` §13.3 授权证据矩阵（条件覆盖 `If-Match`）：
 * - 强 ETag + `tag_pairs` 指纹匹配 → [ResourceEvidenceDecision.ALLOW]
 * - `put_attempts.result = UNKNOWN` → 当 [attemptBodyMatchesRemote] 不为 `false` 时返回
 *   [ResourceEvidenceDecision.CLAIM_ONLY_IF_MATCH]（仅可在 GET 匹配同一尝试内容时认领），否则 [ResourceEvidenceDecision.DENY]
 * - `put_attempts.result = REJECTED` 或 `recreate_baselines.kind = LEGACY` → [ResourceEvidenceDecision.DENY]
 * - 弱 ETag / 无标签 / 未配对 / 缺指纹旧配对 → [ResourceEvidenceDecision.REQUIRE_REVERIFY]
 */
fun evaluateOverwritePermission(
    etag: String?,
    hasPairedStrongTag: Boolean,
    latestAttemptResult: ResourcePutResult? = null,
    attemptBodyMatchesRemote: Boolean? = null,
    baselineKind: BaselineKind? = null,
): ResourceEvidenceDecision = when {
    isStrongEtag(etag) && hasPairedStrongTag -> ResourceEvidenceDecision.ALLOW
    latestAttemptResult == ResourcePutResult.UNKNOWN ->
        if (attemptBodyMatchesRemote == false) ResourceEvidenceDecision.DENY else ResourceEvidenceDecision.CLAIM_ONLY_IF_MATCH
    latestAttemptResult == ResourcePutResult.REJECTED -> ResourceEvidenceDecision.DENY
    baselineKind == BaselineKind.LEGACY -> ResourceEvidenceDecision.DENY
    else -> ResourceEvidenceDecision.REQUIRE_REVERIFY
}

/**
 * 纯函数实现 `docs/DESIGN.md` §13.3 授权证据矩阵（删除）：
 * - `put_attempts.result = UNKNOWN` → [ResourceEvidenceDecision.DENY_DELETE]
 * - `put_attempts.result = REJECTED` 或 `recreate_baselines.kind = LEGACY` → [ResourceEvidenceDecision.DENY]
 * - 强 ETag + `tag_pairs` 指纹匹配 → [ResourceEvidenceDecision.ALLOW]
 * - 弱 ETag / 无标签 / 未配对 / 缺指纹旧配对 → [ResourceEvidenceDecision.REQUIRE_REVERIFY]
 */
fun evaluateDeletePermission(
    etag: String?,
    hasPairedStrongTag: Boolean,
    latestAttemptResult: ResourcePutResult? = null,
    baselineKind: BaselineKind? = null,
): ResourceEvidenceDecision = when {
    latestAttemptResult == ResourcePutResult.UNKNOWN -> ResourceEvidenceDecision.DENY_DELETE
    latestAttemptResult == ResourcePutResult.REJECTED -> ResourceEvidenceDecision.DENY
    baselineKind == BaselineKind.LEGACY -> ResourceEvidenceDecision.DENY
    isStrongEtag(etag) && hasPairedStrongTag -> ResourceEvidenceDecision.ALLOW
    else -> ResourceEvidenceDecision.REQUIRE_REVERIFY
}

/**
 * 资源级安全恢复存储原语：封装 `*_put_attempts`、`*_tag_pairs`（仅指纹不存全文）、
 * `*_recreate_baselines`、`*_shared_paths` 的事务读写。
 *
 * 与 `EventRepository` / `OutboxRepository` 遵循完全等价的证据纪律。
 */
class ResourceSafetyStore(
    private val db: SqlDatabase,
    val tables: ResourceTableSet,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** 发包前落库一条 `UNKNOWN` 尝试记录，返回唯一 `attempt_no`。 */
    fun recordPutAttempt(
        entityId: String,
        generation: Long,
        opKind: ResourceOpKind,
        containerId: String,
        href: String,
        body: String,
        entityVersion: Int,
        condKind: PutAttemptCond = PutAttemptCond.NONE,
        condEtag: String? = null,
    ): Long = db.transaction { tx ->
        recordPutAttemptInTx(
            tx = tx,
            entityId = entityId,
            generation = generation,
            opKind = opKind,
            containerId = containerId,
            href = href,
            body = body,
            entityVersion = entityVersion,
            condKind = condKind,
            condEtag = condEtag,
        )
    }

    internal fun recordPutAttemptInTx(
        tx: SqlTx,
        entityId: String,
        generation: Long,
        opKind: ResourceOpKind,
        containerId: String,
        href: String,
        body: String,
        entityVersion: Int,
        condKind: PutAttemptCond = PutAttemptCond.NONE,
        condEtag: String? = null,
    ): Long = tx.execInsert(
        """INSERT INTO ${tables.putAttemptsTable}
           (${tables.entityIdColumn}, generation, op_kind, ${tables.containerIdColumn}, href, ${tables.bodyColumn},
            entity_version, cond_kind, cond_etag, result, direct_etag, created_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)""",
        entityId, generation, opKind.storageKey, containerId, href, body,
        entityVersion, condKind.name, condEtag, ResourcePutResult.UNKNOWN.name, clock(),
    )

    /**
     * 结算一条仍处于 `UNKNOWN` 状态的尝试；已结算（`CONFIRMED`/`REJECTED`）的记录不会被迟到响应覆盖。
     * 返回是否实际发生结算。
     */
    fun settlePutAttempt(
        attemptNo: Long,
        result: ResourcePutResult,
        directEtag: String? = null,
    ): Boolean {
        require(result != ResourcePutResult.UNKNOWN) { "结算结果不能为 UNKNOWN" }
        return db.transaction { tx ->
            tx.exec(
                """UPDATE ${tables.putAttemptsTable}
                   SET result = ?, direct_etag = ?
                   WHERE attempt_no = ? AND result = ?""",
                result.name, directEtag, attemptNo, ResourcePutResult.UNKNOWN.name,
            )
            tx.changes() > 0
        }
    }

    /** 查询实体的 PUT 尝试记录（按 `attempt_no` 升序）；传 [href] 时仅返回该字面路径。 */
    fun listPutAttempts(entityId: String, href: String? = null): List<ResourcePutAttempt> = db.transaction { tx ->
        listPutAttemptsInTx(tx, entityId, href)
    }

    internal fun listPutAttemptsInTx(tx: SqlTx, entityId: String, href: String? = null): List<ResourcePutAttempt> {
        val cols = "attempt_no, ${tables.entityIdColumn}, generation, op_kind, ${tables.containerIdColumn}, " +
            "href, ${tables.bodyColumn}, entity_version, cond_kind, cond_etag, result, direct_etag, created_at_ms"
        return if (href == null) {
            tx.query(
                "SELECT $cols FROM ${tables.putAttemptsTable} WHERE ${tables.entityIdColumn} = ? ORDER BY attempt_no ASC",
                entityId,
            ) { it.toPutAttempt() }
        } else {
            tx.query(
                "SELECT $cols FROM ${tables.putAttemptsTable} WHERE ${tables.entityIdColumn} = ? AND href = ? ORDER BY attempt_no ASC",
                entityId, href,
            ) { it.toPutAttempt() }
        }
    }

    /** 清除实体全部 PUT 尝试记录。 */
    fun clearPutAttempts(entityId: String) {
        db.transaction { tx -> clearPutAttemptsInTx(tx, entityId) }
    }

    internal fun clearPutAttemptsInTx(tx: SqlTx, entityId: String) {
        tx.exec("DELETE FROM ${tables.putAttemptsTable} WHERE ${tables.entityIdColumn} = ?", entityId)
    }

    /**
     * 墓碑接手路径时仅转移 `CONFIRMED` 状态的尝试；`UNKNOWN` / `REJECTED` 尝试绝不移交作为删除授权依据。
     * 返回实际转移的记录数。
     */
    fun transferConfirmedAttempts(fromEntityId: String, toEntityId: String, href: String? = null): Int {
        if (fromEntityId == toEntityId) return 0
        return db.transaction { tx ->
            if (href == null) {
                tx.exec(
                    """UPDATE ${tables.putAttemptsTable}
                       SET ${tables.entityIdColumn} = ?
                       WHERE ${tables.entityIdColumn} = ? AND result = ?""",
                    toEntityId, fromEntityId, ResourcePutResult.CONFIRMED.name,
                )
            } else {
                tx.exec(
                    """UPDATE ${tables.putAttemptsTable}
                       SET ${tables.entityIdColumn} = ?
                       WHERE ${tables.entityIdColumn} = ? AND href = ? AND result = ?""",
                    toEntityId, fromEntityId, href, ResourcePutResult.CONFIRMED.name,
                )
            }
            tx.changes().toInt()
        }
    }

    /**
     * 登记一对「字面路径 + ETag + 规范表示指纹」（不存全文）。
     * 空/空白指纹仍允许落库作为路径提示，但在 [isPairedStrongTag] 中一律视为未配对弱证据。
     */
    fun recordTagPair(
        entityId: String,
        href: String,
        etag: String,
        contentFp: String,
        source: TagPairSource,
        generation: Long = 0L,
    ): Boolean = db.transaction { tx ->
        recordTagPairInTx(tx, entityId, href, etag, contentFp, source, generation)
    }

    internal fun recordTagPairInTx(
        tx: SqlTx,
        entityId: String,
        href: String,
        etag: String,
        contentFp: String,
        source: TagPairSource,
        generation: Long = 0L,
    ): Boolean {
        if (href.isBlank() || etag.isBlank()) return false
        val normalizedFp = contentFp.trim()
        tx.exec(
            """INSERT OR REPLACE INTO ${tables.tagPairsTable}
               (${tables.entityIdColumn}, href, etag, content_fp, source, generation, observed_at_ms)
               VALUES (?, ?, ?, ?, ?, ?, ?)""",
            entityId, href, etag, normalizedFp, source.name, generation, clock(),
        )
        return true
    }

    /**
     * 校验 [etag] 是否为在字面路径 [href] 上经过强配对的标签：
     * - 弱 ETag（`W/...`）、空/空白 ETag 一律返回 `false`；
     * - 库内记录的 `content_fp` 为空/空白一律返回 `false`；
     * - 传入 [expectedContentFp] 时若为空/空白或与库内指纹不等一律返回 `false`；
     * - 传入 [maxGeneration] 时要求记录的 `generation <= maxGeneration`，拦截错乱/未来世代记录；
     * - 传入 [exactGeneration] 时要求记录的 `generation == exactGeneration`。
     */
    fun isPairedStrongTag(
        entityId: String,
        href: String,
        etag: String?,
        expectedContentFp: String? = null,
        maxGeneration: Long? = null,
        exactGeneration: Long? = null,
    ): Boolean {
        if (href.isBlank() || !isStrongEtag(etag)) return false
        if (expectedContentFp != null && expectedContentFp.isBlank()) return false
        val targetEtag = etag ?: return false
        return db.transaction { tx ->
            val row = tx.query(
                "SELECT content_fp, generation FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? AND href = ? AND etag = ? LIMIT 1",
                entityId, href, targetEtag,
            ) { it.stringOrNull(0) to it.long(1) }.firstOrNull() ?: return@transaction false
            val (storedFp, storedGen) = row
            !storedFp.isNullOrBlank() &&
                (expectedContentFp == null || storedFp == expectedContentFp) &&
                (maxGeneration == null || storedGen <= maxGeneration) &&
                (exactGeneration == null || storedGen == exactGeneration)
        }
    }

    /** 读取实体的标签配对记录；传 [href] 时仅返回该字面路径。 */
    fun listTagPairs(entityId: String, href: String? = null): List<ResourceTagPair> = db.transaction { tx ->
        val cols = "${tables.entityIdColumn}, href, etag, content_fp, source, generation, observed_at_ms"
        if (href == null) {
            tx.query(
                "SELECT $cols FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? ORDER BY observed_at_ms ASC",
                entityId,
            ) { it.toTagPair() }
        } else {
            tx.query(
                "SELECT $cols FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? AND href = ? ORDER BY observed_at_ms ASC",
                entityId, href,
            ) { it.toTagPair() }
        }
    }

    /** 作废指定路径上被服务器否定的标签配对（`rejectedEtag == null` 时作废该路径全部配对）。 */
    fun invalidateTagPairsAt(entityId: String, href: String, rejectedEtag: String? = null): Int =
        db.transaction { tx -> invalidateTagPairsAtInTx(tx, entityId, href, rejectedEtag) }

    internal fun invalidateTagPairsAtInTx(
        tx: SqlTx,
        entityId: String,
        href: String,
        rejectedEtag: String? = null,
    ): Int {
        if (rejectedEtag == null) {
            tx.exec(
                "DELETE FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? AND href = ?",
                entityId, href,
            )
        } else {
            tx.exec(
                "DELETE FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? AND href = ? AND etag = ?",
                entityId, href, rejectedEtag,
            )
        }
        return tx.changes().toInt()
    }

    /** 回收同一路径上除了 [keepEtag] 以外的旧标签配对。 */
    internal fun reclaimOtherTagPairsInTx(tx: SqlTx, entityId: String, href: String, keepEtag: String?) {
        tx.exec(
            "DELETE FROM ${tables.tagPairsTable} WHERE ${tables.entityIdColumn} = ? AND href = ? AND etag != ?",
            entityId, href, keepEtag ?: "",
        )
    }

    /** 记录一条恢复基线（默认为 `CONFIRMED`；升级遗留记录传 [BaselineKind.LEGACY]）。 */
    fun recordRecreateBaseline(
        entityId: String,
        href: String,
        body: String,
        kind: BaselineKind = BaselineKind.CONFIRMED,
    ) {
        if (href.isBlank()) return
        db.transaction { tx -> recordRecreateBaselineInTx(tx, entityId, href, body, kind) }
    }

    internal fun recordRecreateBaselineInTx(
        tx: SqlTx,
        entityId: String,
        href: String,
        body: String,
        kind: BaselineKind = BaselineKind.CONFIRMED,
    ) {
        if (href.isBlank()) return
        tx.exec(
            """INSERT INTO ${tables.recreateBaselinesTable}
               (${tables.entityIdColumn}, href, ${tables.bodyColumn}, kind)
               VALUES (?, ?, ?, ?)
               ON CONFLICT(${tables.entityIdColumn}, href, ${tables.bodyColumn}) DO UPDATE SET kind = excluded.kind""",
            entityId, href, body, kind.name,
        )
    }

    /** 列出实体的全部恢复基线（无法识别的来源按 `LEGACY` 处理）。 */
    fun listRecreateBaselines(entityId: String): List<ResourceRecreateBaseline> = db.transaction { tx ->
        tx.query(
            "SELECT ${tables.entityIdColumn}, href, ${tables.bodyColumn}, kind " +
                "FROM ${tables.recreateBaselinesTable} WHERE ${tables.entityIdColumn} = ? ORDER BY rowid ASC",
            entityId,
        ) {
            ResourceRecreateBaseline(
                entityId = it.string(0),
                href = it.string(1),
                body = it.string(2),
                kind = BaselineKind.fromStorageKey(it.string(3)),
            )
        }
    }

    /** 清除实体全部恢复基线。 */
    fun clearRecreateBaselines(entityId: String) {
        db.transaction { tx -> clearRecreateBaselinesInTx(tx, entityId) }
    }

    internal fun clearRecreateBaselinesInTx(tx: SqlTx, entityId: String) {
        tx.exec("DELETE FROM ${tables.recreateBaselinesTable} WHERE ${tables.entityIdColumn} = ?", entityId)
    }

    /** 幂等标记服务器区分多种等价写法的路径键，返回并入后的全集。 */
    fun markSharedPaths(containerId: String, pathKeys: Collection<String>): Set<String> = db.transaction { tx ->
        for (key in pathKeys) {
            if (key.isBlank()) continue
            tx.exec(
                "INSERT OR IGNORE INTO ${tables.sharedPathsTable} (${tables.containerIdColumn}, path_key) VALUES (?, ?)",
                containerId, key,
            )
        }
        listSharedPathsInTx(tx, containerId)
    }

    /** 查询指定容器下已登记的共享路径键集合。 */
    fun listSharedPaths(containerId: String): Set<String> = db.transaction { tx ->
        listSharedPathsInTx(tx, containerId)
    }

    fun isSharedPath(containerId: String, pathKey: String): Boolean = db.transaction { tx ->
        tx.query(
            "SELECT 1 FROM ${tables.sharedPathsTable} WHERE ${tables.containerIdColumn} = ? AND path_key = ? LIMIT 1",
            containerId, pathKey,
        ) { it.long(0) }.isNotEmpty()
    }

    private fun listSharedPathsInTx(tx: SqlTx, containerId: String): Set<String> =
        tx.query(
            "SELECT path_key FROM ${tables.sharedPathsTable} WHERE ${tables.containerIdColumn} = ?",
            containerId,
        ) { it.string(0) }.toSet()

    private fun SqlRow.toPutAttempt(): ResourcePutAttempt = ResourcePutAttempt(
        attemptNo = long(0),
        entityId = string(1),
        generation = long(2),
        opKind = ResourceOpKind.fromStorageKey(string(3)),
        containerId = string(4),
        href = string(5),
        body = string(6),
        entityVersion = long(7).toInt(),
        condKind = PutAttemptCond.fromStorageKey(string(8)),
        condEtag = stringOrNull(9),
        result = ResourcePutResult.fromStorageKey(string(10)),
        directEtag = stringOrNull(11),
        createdAtMs = long(12),
    )

    private fun SqlRow.toTagPair(): ResourceTagPair = ResourceTagPair(
        entityId = string(0),
        href = string(1),
        etag = string(2),
        contentFp = string(3),
        source = TagPairSource.entries.firstOrNull { it.name == string(4) },
        generation = long(5),
        observedAtMs = long(6),
    )
}
