package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.vcard.ParsedVcard
import cn.vectory.calwidget.core.vcard.VcardAddress
import cn.vectory.calwidget.core.vcard.VcardDocument
import cn.vectory.calwidget.core.vcard.VcardEditor
import cn.vectory.calwidget.core.vcard.VcardLabeledValue
import cn.vectory.calwidget.core.vcard.VcardParam
import cn.vectory.calwidget.core.vcard.VcardProperty
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 通讯录多值字段（电话 / 邮箱）的系统侧规范快照条目。
 *
 * - [propIndex] 关联 vCard 文档内稳定属性索引（系统新建条目为 `null`）；
 * - [group] 可选属性组前缀（如 `item1`）；
 * - [label] 关联的 `X-ABLabel` 自定义标签（若有）。
 */
@Serializable
data class SnapshotLabeledItem(
    val propIndex: Int? = null,
    val group: String? = null,
    val label: String? = null,
    val types: List<String> = emptyList(),
    val isPref: Boolean = false,
    val value: String,
)

/** 通讯录结构化地址（`ADR` 七槽位）的系统侧规范快照条目。 */
@Serializable
data class SnapshotAddressItem(
    val propIndex: Int? = null,
    val group: String? = null,
    val label: String? = null,
    val types: List<String> = emptyList(),
    val poBox: String = "",
    val extended: String = "",
    val street: String = "",
    val locality: String = "",
    val region: String = "",
    val postalCode: String = "",
    val country: String = "",
)

/**
 * 系统 `ContactsContract` 可表达字段的规范快照，用于 `system_contact_links` 已确认基线、
 * `contact_pending_system_ops` 崩溃恢复与三方字段级合并。
 */
@Serializable
data class SystemContactSnapshot(
    val displayName: String = "",
    val familyName: String? = null,
    val givenName: String? = null,
    val additionalName: String? = null,
    val prefix: String? = null,
    val suffix: String? = null,
    val phones: List<SnapshotLabeledItem> = emptyList(),
    val emails: List<SnapshotLabeledItem> = emptyList(),
    val addresses: List<SnapshotAddressItem> = emptyList(),
    val org: String? = null,
    val title: String? = null,
    val nickname: String? = null,
    val bday: String? = null,
    val note: String? = null,
) {
    /** 序列化为 JSON 字符串。 */
    fun toJson(): String = jsonCodec.encodeToString(this)

    companion object {
        private val jsonCodec = Json {
            ignoreUnknownKeys = true
        }

        /** 从 JSON 反序列化；格式非法或字段不匹配时返回 `null`。 */
        fun fromJson(json: String): SystemContactSnapshot? = try {
            jsonCodec.decodeFromString<SystemContactSnapshot>(json)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** 联系人属性级三方合并结果。 */
sealed interface ContactMergeOutcome {
    /** 双方均无实质变化，无需重写 vCard 或推进 `REV`。 */
    data class NoChange(
        val snapshot: SystemContactSnapshot,
        val vcard: String,
    ) : ContactMergeOutcome

    /** 已成功无损合并（仅一方改或双方改动互不冲突/收敛为同值）。 */
    data class Merged(
        val mergedSnapshot: SystemContactSnapshot,
        val mergedVcard: String,
    ) : ContactMergeOutcome

    /** 存在无法自动消解的冲突或远端 vCard 被隔离。 */
    data class Conflict(
        val reason: String,
        val systemSnapshot: SystemContactSnapshot,
        val remoteSnapshot: SystemContactSnapshot,
    ) : ContactMergeOutcome
}

/**
 * 纯 Kotlin 通讯录属性级无损三方合并器（对照 `docs/DESIGN.md` §13.6）。
 *
 * 核心原则：
 * - 单值字段（`displayName`、`N` 五槽位、`org`、`title`、`nickname`、`bday`、`note`）逐字段合并；
 * - 多值字段（`phones`、`emails`、`addresses`）按 `propIndex` 与规范值三阶段对齐，
 *   支持「系统删 A + 远端加 C」定点删除 A（`VcardEditor.removePropertyByIndex`）并保留 C；
 * - 所有写入直接作用于 `remoteVcard` 原始文档模型，保留未涉及的 `PHOTO`、`X-ABLabel`、`X-*` 物理行；
 * - 远端 vCard 被隔离（vCard 4.0 / 畸形 / 缺 UID）时一律返回 `Conflict("REMOTE_QUARANTINED", ...)`；
 * - 仅当对 `remoteVcard` 产生实质改动时调用 `VcardEditor.touchRev` 更新 `REV`。
 */
object ContactThreeWayMerger {

    private val BDAY_DATE_PATTERN = Regex("""^\d{4}-?\d{2}-?\d{2}$""")

    private val KNOWN_BARE_TYPES = setOf(
        "HOME", "WORK", "CELL", "VOICE", "FAX", "MAIN", "MSG", "PAGER",
        "BBS", "MODEM", "CAR", "ISDN", "VIDEO", "PCS", "INTERNET",
        "DOM", "INTL", "POSTAL", "PARCEL", "X400",
    )

    /** 将 vCard 3.0 原文投影为 [SystemContactSnapshot]；被隔离（非 3.0 / 畸形 / 缺 UID）时返回 `null`。 */
    fun snapshotFromVcard(rawVcard: String): SystemContactSnapshot? {
        val parsed = VcardEditor.parse(rawVcard)
        if (isQuarantined(parsed)) return null
        return toSnapshot(parsed)
    }

    /**
     * 将 [targetSnapshot] 外科应用到 [baseVcard] 上，保留未涉及的 `PHOTO`、`X-ABLabel`、`X-*` 物理行。
     * 若 [baseVcard] 被隔离或无实质变更，原样返回 [baseVcard]。
     */
    fun applySnapshotToVcard(
        baseVcard: String,
        targetSnapshot: SystemContactSnapshot,
        isoUtcRev: String,
    ): String {
        val parsedBase = VcardEditor.parse(baseVcard)
        if (isQuarantined(parsedBase)) return baseVcard
        val baseSnapshot = toSnapshot(parsedBase)
        return when (
            val outcome = merge(
                baseSnapshot = baseSnapshot,
                baseVcard = baseVcard,
                systemSnapshot = targetSnapshot,
                remoteVcard = baseVcard,
                isoUtcRev = isoUtcRev,
            )
        ) {
            is ContactMergeOutcome.Merged -> outcome.mergedVcard
            is ContactMergeOutcome.NoChange -> baseVcard
            is ContactMergeOutcome.Conflict -> baseVcard
        }
    }

    /**
     * 基于共同祖先 [baseSnapshot] / [baseVcard] 执行系统快照 [systemSnapshot] 与远端 [remoteVcard] 的属性级三方合并。
     *
     * 所有外科编辑均落在 [remoteVcard] 的无损文档模型上，确保远端独有修改及未知属性原样保留。
     */
    fun merge(
        baseSnapshot: SystemContactSnapshot,
        baseVcard: String,
        systemSnapshot: SystemContactSnapshot,
        remoteVcard: String,
        isoUtcRev: String,
    ): ContactMergeOutcome {
        val parsedRemote = VcardEditor.parse(remoteVcard)
        val remoteSnapshot = toSnapshot(parsedRemote)
        if (isQuarantined(parsedRemote)) {
            return ContactMergeOutcome.Conflict(
                reason = "REMOTE_QUARANTINED",
                systemSnapshot = systemSnapshot,
                remoteSnapshot = remoteSnapshot,
            )
        }

        val conflicts = ArrayList<String>()
        var doc = parsedRemote.document
        var mutated = false
        var remoteChanged = false

        // --- 单值字段 ---
        val mergedDisplayName = mergeScalar(
            fieldName = "DISPLAY_NAME",
            baseVal = baseSnapshot.displayName,
            sysVal = systemSnapshot.displayName,
            remVal = remoteSnapshot.displayName,
            conflicts = conflicts,
        )
        if (remoteSnapshot.displayName != baseSnapshot.displayName) remoteChanged = true
        if (mergedDisplayName != remoteSnapshot.displayName) {
            doc = VcardEditor.replaceSingleProperty(doc, "FN", VcardEditor.escape(mergedDisplayName))
            mutated = true
        }

        // N 五槽位独立合并
        val baseFamily = normalizeNullable(baseSnapshot.familyName)
        val sysFamily = normalizeNullable(systemSnapshot.familyName)
        val remFamily = normalizeNullable(remoteSnapshot.familyName)
        val mergedFamily = mergeScalar("FAMILY_NAME", baseFamily, sysFamily, remFamily, conflicts)
        if (remFamily != baseFamily) remoteChanged = true

        val baseGiven = normalizeNullable(baseSnapshot.givenName)
        val sysGiven = normalizeNullable(systemSnapshot.givenName)
        val remGiven = normalizeNullable(remoteSnapshot.givenName)
        val mergedGiven = mergeScalar("GIVEN_NAME", baseGiven, sysGiven, remGiven, conflicts)
        if (remGiven != baseGiven) remoteChanged = true

        val baseAdditional = normalizeNullable(baseSnapshot.additionalName)
        val sysAdditional = normalizeNullable(systemSnapshot.additionalName)
        val remAdditional = normalizeNullable(remoteSnapshot.additionalName)
        val mergedAdditional = mergeScalar("ADDITIONAL_NAME", baseAdditional, sysAdditional, remAdditional, conflicts)
        if (remAdditional != baseAdditional) remoteChanged = true

        val basePrefix = normalizeNullable(baseSnapshot.prefix)
        val sysPrefix = normalizeNullable(systemSnapshot.prefix)
        val remPrefix = normalizeNullable(remoteSnapshot.prefix)
        val mergedPrefix = mergeScalar("NAME_PREFIX", basePrefix, sysPrefix, remPrefix, conflicts)
        if (remPrefix != basePrefix) remoteChanged = true

        val baseSuffix = normalizeNullable(baseSnapshot.suffix)
        val sysSuffix = normalizeNullable(systemSnapshot.suffix)
        val remSuffix = normalizeNullable(remoteSnapshot.suffix)
        val mergedSuffix = mergeScalar("NAME_SUFFIX", baseSuffix, sysSuffix, remSuffix, conflicts)
        if (remSuffix != baseSuffix) remoteChanged = true

        val nChangedVsRemote = mergedFamily != remFamily ||
            mergedGiven != remGiven ||
            mergedAdditional != remAdditional ||
            mergedPrefix != remPrefix ||
            mergedSuffix != remSuffix
        if (nChangedVsRemote) {
            val allEmpty = mergedFamily == null &&
                mergedGiven == null &&
                mergedAdditional == null &&
                mergedPrefix == null &&
                mergedSuffix == null
            if (allEmpty) {
                doc = VcardEditor.replaceSingleProperty(doc, "N", null)
            } else {
                val rawN = VcardEditor.joinStructured(
                    listOf(
                        mergedFamily.orEmpty(),
                        mergedGiven.orEmpty(),
                        mergedAdditional.orEmpty(),
                        mergedPrefix.orEmpty(),
                        mergedSuffix.orEmpty(),
                    ),
                    ';',
                )
                doc = VcardEditor.replaceSingleProperty(doc, "N", rawN)
            }
            mutated = true
        }

        // ORG / TITLE / NICKNAME / BDAY / NOTE
        val orgResult = mergeTextProperty(
            doc = doc,
            fieldName = "ORG",
            propName = "ORG",
            baseVal = baseSnapshot.org,
            sysVal = systemSnapshot.org,
            remVal = remoteSnapshot.org,
            conflicts = conflicts,
        )
        doc = orgResult.doc
        if (orgResult.mutated) mutated = true
        if (orgResult.remoteChanged) remoteChanged = true

        val titleResult = mergeTextProperty(
            doc = doc,
            fieldName = "TITLE",
            propName = "TITLE",
            baseVal = baseSnapshot.title,
            sysVal = systemSnapshot.title,
            remVal = remoteSnapshot.title,
            conflicts = conflicts,
        )
        doc = titleResult.doc
        if (titleResult.mutated) mutated = true
        if (titleResult.remoteChanged) remoteChanged = true

        val nicknameResult = mergeTextProperty(
            doc = doc,
            fieldName = "NICKNAME",
            propName = "NICKNAME",
            baseVal = baseSnapshot.nickname,
            sysVal = systemSnapshot.nickname,
            remVal = remoteSnapshot.nickname,
            conflicts = conflicts,
        )
        doc = nicknameResult.doc
        if (nicknameResult.mutated) mutated = true
        if (nicknameResult.remoteChanged) remoteChanged = true

        val bdayResult = mergeBdayProperty(
            doc = doc,
            baseVal = baseSnapshot.bday,
            sysVal = systemSnapshot.bday,
            remVal = remoteSnapshot.bday,
            conflicts = conflicts,
        )
        doc = bdayResult.doc
        if (bdayResult.mutated) mutated = true
        if (bdayResult.remoteChanged) remoteChanged = true

        val noteResult = mergeTextProperty(
            doc = doc,
            fieldName = "NOTE",
            propName = "NOTE",
            baseVal = baseSnapshot.note,
            sysVal = systemSnapshot.note,
            remVal = remoteSnapshot.note,
            conflicts = conflicts,
        )
        doc = noteResult.doc
        if (noteResult.mutated) mutated = true
        if (noteResult.remoteChanged) remoteChanged = true

        // --- 多值字段（共享已占用 group 集合，避免新增分组名碰撞）---
        val usedGroups = doc.properties.mapNotNull { it.group?.lowercase() }.toMutableSet()

        val phonesResult = mergeMultiValue(
            doc = doc,
            fieldName = "PHONE",
            baseList = baseSnapshot.phones,
            sysList = systemSnapshot.phones,
            remList = remoteSnapshot.phones,
            propIndexOf = { it.propIndex },
            canonicalKeyOf = { canonicalPhone(it.value) },
            semanticEqual = ::labeledItemSemanticEqual,
            applyUpdate = { currentDoc, targetProp, oldItem, newItem ->
                updateLabeledProperty(
                    doc = currentDoc,
                    targetProp = targetProp,
                    oldItem = oldItem,
                    newItem = newItem,
                    usedGroups = usedGroups,
                )
            },
            applyAppend = { currentDoc, newItem ->
                appendLabeledProperty(
                    doc = currentDoc,
                    propName = "TEL",
                    item = newItem,
                    usedGroups = usedGroups,
                )
            },
            conflicts = conflicts,
        )
        doc = phonesResult.doc
        if (phonesResult.mutated) mutated = true
        if (phonesResult.remoteChanged) remoteChanged = true

        val emailsResult = mergeMultiValue(
            doc = doc,
            fieldName = "EMAIL",
            baseList = baseSnapshot.emails,
            sysList = systemSnapshot.emails,
            remList = remoteSnapshot.emails,
            propIndexOf = { it.propIndex },
            canonicalKeyOf = { canonicalEmail(it.value) },
            semanticEqual = ::labeledItemSemanticEqual,
            applyUpdate = { currentDoc, targetProp, oldItem, newItem ->
                updateLabeledProperty(
                    doc = currentDoc,
                    targetProp = targetProp,
                    oldItem = oldItem,
                    newItem = newItem,
                    usedGroups = usedGroups,
                )
            },
            applyAppend = { currentDoc, newItem ->
                appendLabeledProperty(
                    doc = currentDoc,
                    propName = "EMAIL",
                    item = newItem,
                    usedGroups = usedGroups,
                )
            },
            conflicts = conflicts,
        )
        doc = emailsResult.doc
        if (emailsResult.mutated) mutated = true
        if (emailsResult.remoteChanged) remoteChanged = true

        val addressesResult = mergeMultiValue(
            doc = doc,
            fieldName = "ADDRESS",
            baseList = baseSnapshot.addresses,
            sysList = systemSnapshot.addresses,
            remList = remoteSnapshot.addresses,
            propIndexOf = { it.propIndex },
            canonicalKeyOf = ::canonicalAddress,
            semanticEqual = ::addressSemanticEqual,
            applyUpdate = { currentDoc, targetProp, oldItem, newItem ->
                updateAddressProperty(
                    doc = currentDoc,
                    targetProp = targetProp,
                    oldItem = oldItem,
                    newItem = newItem,
                    usedGroups = usedGroups,
                )
            },
            applyAppend = { currentDoc, newItem ->
                appendAddressProperty(
                    doc = currentDoc,
                    item = newItem,
                    usedGroups = usedGroups,
                )
            },
            conflicts = conflicts,
        )
        doc = addressesResult.doc
        if (addressesResult.mutated) mutated = true
        if (addressesResult.remoteChanged) remoteChanged = true

        if (conflicts.isNotEmpty()) {
            return ContactMergeOutcome.Conflict(
                reason = conflicts.joinToString(";"),
                systemSnapshot = systemSnapshot,
                remoteSnapshot = remoteSnapshot,
            )
        }

        if (!mutated && !remoteChanged) {
            return ContactMergeOutcome.NoChange(
                snapshot = remoteSnapshot,
                vcard = remoteVcard,
            )
        }

        if (!mutated) {
            return ContactMergeOutcome.Merged(
                mergedSnapshot = remoteSnapshot,
                mergedVcard = remoteVcard,
            )
        }

        val touchedDoc = VcardEditor.touchRev(doc, isoUtcRev)
        val mergedVcard = touchedDoc.serialize()
        val mergedSnapshot = toSnapshot(VcardEditor.parse(mergedVcard))
        return ContactMergeOutcome.Merged(
            mergedSnapshot = mergedSnapshot,
            mergedVcard = mergedVcard,
        )
    }

    private fun isQuarantined(parsed: ParsedVcard): Boolean =
        parsed.quarantineReason != null || parsed.uid.isNullOrBlank()

    private fun toSnapshot(parsed: ParsedVcard): SystemContactSnapshot {
        val sn = parsed.structuredName
        return SystemContactSnapshot(
            displayName = parsed.displayName,
            familyName = sn?.family?.let(::normalizeNullable),
            givenName = sn?.given?.let(::normalizeNullable),
            additionalName = sn?.additional?.let(::normalizeNullable),
            prefix = sn?.prefix?.let(::normalizeNullable),
            suffix = sn?.suffix?.let(::normalizeNullable),
            phones = parsed.phones.map(::toSnapshotLabeled),
            emails = parsed.emails.map(::toSnapshotLabeled),
            addresses = parsed.addresses.map(::toSnapshotAddress),
            org = normalizeNullable(parsed.org),
            title = normalizeNullable(parsed.title),
            nickname = normalizeNullable(parsed.nickname),
            bday = normalizeNullable(parsed.bday),
            note = normalizeNullable(parsed.note),
        )
    }

    private fun toSnapshotLabeled(value: VcardLabeledValue): SnapshotLabeledItem =
        SnapshotLabeledItem(
            propIndex = value.propIndex,
            group = value.group,
            label = normalizeNullable(value.label),
            types = value.types,
            isPref = value.isPref,
            value = value.value,
        )

    private fun toSnapshotAddress(addr: VcardAddress): SnapshotAddressItem =
        SnapshotAddressItem(
            propIndex = addr.propIndex,
            group = addr.group,
            label = normalizeNullable(addr.label),
            types = addr.types,
            poBox = addr.poBox,
            extended = addr.extended,
            street = addr.street,
            locality = addr.locality,
            region = addr.region,
            postalCode = addr.postalCode,
            country = addr.country,
        )

    private data class FieldEditResult(
        val doc: VcardDocument,
        val mutated: Boolean,
        val remoteChanged: Boolean,
    )

    private fun <T> mergeScalar(
        fieldName: String,
        baseVal: T,
        sysVal: T,
        remVal: T,
        conflicts: MutableList<String>,
    ): T {
        val sysChanged = sysVal != baseVal
        val remChanged = remVal != baseVal
        return when {
            !sysChanged && !remChanged -> remVal
            sysChanged && !remChanged -> sysVal
            !sysChanged && remChanged -> remVal
            sysVal == remVal -> remVal
            else -> {
                conflicts += "CONFLICT_$fieldName"
                remVal
            }
        }
    }

    private fun mergeTextProperty(
        doc: VcardDocument,
        fieldName: String,
        propName: String,
        baseVal: String?,
        sysVal: String?,
        remVal: String?,
        conflicts: MutableList<String>,
    ): FieldEditResult {
        val b = normalizeNullable(baseVal)
        val s = normalizeNullable(sysVal)
        val r = normalizeNullable(remVal)
        val merged = mergeScalar(fieldName, b, s, r, conflicts)
        val remoteChanged = r != b
        if (merged == r) {
            return FieldEditResult(doc = doc, mutated = false, remoteChanged = remoteChanged)
        }
        val updated = VcardEditor.replaceSingleProperty(
            doc = doc,
            name = propName,
            newValue = merged?.let(VcardEditor::escape),
        )
        return FieldEditResult(doc = updated, mutated = true, remoteChanged = remoteChanged)
    }

    private fun mergeBdayProperty(
        doc: VcardDocument,
        baseVal: String?,
        sysVal: String?,
        remVal: String?,
        conflicts: MutableList<String>,
    ): FieldEditResult {
        val b = normalizeNullable(baseVal?.trim())
        val s = normalizeNullable(sysVal?.trim())
        val r = normalizeNullable(remVal?.trim())
        val merged = mergeScalar("BDAY", b, s, r, conflicts)
        val remoteChanged = r != b
        if (merged == r) {
            return FieldEditResult(doc = doc, mutated = false, remoteChanged = remoteChanged)
        }
        val updated = if (merged == null) {
            VcardEditor.replaceSingleProperty(doc, "BDAY", null)
        } else {
            val params = if (BDAY_DATE_PATTERN.matches(merged)) {
                listOf(VcardParam("VALUE", listOf("DATE")))
            } else {
                emptyList()
            }
            VcardEditor.replaceSingleProperty(doc, "BDAY", merged, params)
        }
        return FieldEditResult(doc = updated, mutated = true, remoteChanged = remoteChanged)
    }

    private fun <T> mergeMultiValue(
        doc: VcardDocument,
        fieldName: String,
        baseList: List<T>,
        sysList: List<T>,
        remList: List<T>,
        propIndexOf: (T) -> Int?,
        canonicalKeyOf: (T) -> String,
        semanticEqual: (T, T) -> Boolean,
        applyUpdate: (VcardDocument, VcardProperty, T, T) -> VcardDocument,
        applyAppend: (VcardDocument, T) -> VcardDocument,
        conflicts: MutableList<String>,
    ): FieldEditResult {
        val (baseToSys, sysAddedIndices) = alignLists(baseList, sysList, propIndexOf, canonicalKeyOf)
        val (baseToRem, remAddedIndices) = alignLists(baseList, remList, propIndexOf, canonicalKeyOf)

        var currentDoc = doc
        var mutated = false
        var remoteChanged = remAddedIndices.isNotEmpty()

        for (bi in baseList.indices) {
            val baseItem = baseList[bi]
            val sysItem = baseToSys[bi]?.let { sysList[it] }
            val remItem = baseToRem[bi]?.let { remList[it] }

            val sysDeleted = sysItem == null
            val remDeleted = remItem == null
            val sysModified = sysItem != null && !semanticEqual(sysItem, baseItem)
            val remModified = remItem != null && !semanticEqual(remItem, baseItem)

            if (remDeleted || remModified) remoteChanged = true

            when {
                // 双方均未改
                !sysDeleted && !remDeleted && !sysModified && !remModified -> Unit
                // 双方均删除
                sysDeleted && remDeleted -> Unit
                // 仅远端删除（remoteVcard 已不含该属性）
                !sysModified && remDeleted -> Unit
                // 仅远端修改（remoteVcard 已是最新）
                !sysDeleted && !sysModified && remModified -> Unit
                // 双方改为语义同值，收敛
                sysModified && remModified && semanticEqual(sysItem, remItem) -> Unit
                // 仅系统删除 → 定点移除对应属性实例，绝不重建整表
                sysDeleted && !remDeleted && !remModified -> {
                    val targetPropIndex = propIndexOf(remItem)
                    if (targetPropIndex != null) {
                        currentDoc = VcardEditor.removePropertyByIndex(currentDoc, targetPropIndex)
                        mutated = true
                    }
                }
                // 仅系统修改 → 外科更新该属性实例，保留未知参数与其他行
                sysModified && !remDeleted && !remModified -> {
                    val targetPropIndex = propIndexOf(remItem)
                    val targetProp = targetPropIndex?.let(currentDoc::findByIndex)
                    if (targetProp != null) {
                        currentDoc = applyUpdate(currentDoc, targetProp, remItem, sysItem)
                        mutated = true
                    }
                }
                // 系统删 + 远端改
                sysDeleted && remModified -> {
                    conflicts += "CONFLICT_${fieldName}_DELETE_MODIFY"
                }
                // 系统改 + 远端删
                sysModified && remDeleted -> {
                    conflicts += "CONFLICT_${fieldName}_MODIFY_DELETE"
                }
                // 双方改为不同值
                sysModified && remModified -> {
                    conflicts += "CONFLICT_${fieldName}_MODIFY_MODIFY"
                }
            }
        }

        // 处理系统新增条目：若远端也独立新增了语义相同条目则去重收敛，否则追加
        val unmatchedRemAdded = remAddedIndices.map { remList[it] }.toMutableList()
        for (si in sysAddedIndices) {
            val newItem = sysList[si]
            val duplicateIdx = unmatchedRemAdded.indexOfFirst { semanticEqual(it, newItem) }
            if (duplicateIdx >= 0) {
                unmatchedRemAdded.removeAt(duplicateIdx)
            } else {
                currentDoc = applyAppend(currentDoc, newItem)
                mutated = true
            }
        }

        return FieldEditResult(doc = currentDoc, mutated = mutated, remoteChanged = remoteChanged)
    }

    /**
     * 三阶段 1 对 1 对齐：
     * 1. 同 `propIndex` 且规范值相等（最稳锚点）；
     * 2. 仅规范值相等（兼容属性增删导致 `propIndex` 整体平移，以及无索引的系统快照）；
     * 3. 仅同 `propIndex`（识别原地值修改）。
     */
    private fun <T> alignLists(
        base: List<T>,
        side: List<T>,
        propIndexOf: (T) -> Int?,
        canonicalKeyOf: (T) -> String,
    ): Pair<Map<Int, Int>, List<Int>> {
        val baseToSide = LinkedHashMap<Int, Int>()
        val usedBase = HashSet<Int>()
        val usedSide = HashSet<Int>()

        for (bi in base.indices) {
            val bIdx = propIndexOf(base[bi]) ?: continue
            val bKey = canonicalKeyOf(base[bi])
            val match = side.indices.firstOrNull { si ->
                si !in usedSide && propIndexOf(side[si]) == bIdx && canonicalKeyOf(side[si]) == bKey
            }
            if (match != null) {
                baseToSide[bi] = match
                usedBase += bi
                usedSide += match
            }
        }

        for (bi in base.indices) {
            if (bi in usedBase) continue
            val bKey = canonicalKeyOf(base[bi])
            val match = side.indices.firstOrNull { si ->
                si !in usedSide && canonicalKeyOf(side[si]) == bKey
            }
            if (match != null) {
                baseToSide[bi] = match
                usedBase += bi
                usedSide += match
            }
        }

        for (bi in base.indices) {
            if (bi in usedBase) continue
            val bIdx = propIndexOf(base[bi]) ?: continue
            val match = side.indices.firstOrNull { si ->
                si !in usedSide && propIndexOf(side[si]) == bIdx
            }
            if (match != null) {
                baseToSide[bi] = match
                usedBase += bi
                usedSide += match
            }
        }

        val unmatchedSide = side.indices.filterNot { it in usedSide }
        return baseToSide to unmatchedSide
    }

    private fun updateLabeledProperty(
        doc: VcardDocument,
        targetProp: VcardProperty,
        oldItem: SnapshotLabeledItem,
        newItem: SnapshotLabeledItem,
        usedGroups: MutableSet<String>,
    ): VcardDocument {
        val typesChanged = normalizedTypes(oldItem.types) != normalizedTypes(newItem.types) ||
            oldItem.isPref != newItem.isPref
        val oldLabel = normalizeNullable(oldItem.label)
        val newLabel = normalizeNullable(newItem.label)
        val newTypeParams = buildTypeParams(newItem.types, newItem.isPref)
        return updateGroupedProperty(
            doc = doc,
            targetProp = targetProp,
            escapedValue = VcardEditor.escape(newItem.value),
            typesChanged = typesChanged,
            newTypeParams = newTypeParams,
            oldLabel = oldLabel,
            newLabel = newLabel,
            usedGroups = usedGroups,
        )
    }

    private fun updateAddressProperty(
        doc: VcardDocument,
        targetProp: VcardProperty,
        oldItem: SnapshotAddressItem,
        newItem: SnapshotAddressItem,
        usedGroups: MutableSet<String>,
    ): VcardDocument {
        val typesChanged = normalizedTypes(oldItem.types) != normalizedTypes(newItem.types)
        val oldLabel = normalizeNullable(oldItem.label)
        val newLabel = normalizeNullable(newItem.label)
        val newTypeParams = buildTypeParams(newItem.types, isPref = false)
        val rawAdr = VcardEditor.joinStructured(
            listOf(
                newItem.poBox,
                newItem.extended,
                newItem.street,
                newItem.locality,
                newItem.region,
                newItem.postalCode,
                newItem.country,
            ),
            ';',
        )
        return updateGroupedProperty(
            doc = doc,
            targetProp = targetProp,
            escapedValue = rawAdr,
            typesChanged = typesChanged,
            newTypeParams = newTypeParams,
            oldLabel = oldLabel,
            newLabel = newLabel,
            usedGroups = usedGroups,
        )
    }

    private fun updateGroupedProperty(
        doc: VcardDocument,
        targetProp: VcardProperty,
        escapedValue: String,
        typesChanged: Boolean,
        newTypeParams: List<VcardParam>,
        oldLabel: String?,
        newLabel: String?,
        usedGroups: MutableSet<String>,
    ): VcardDocument {
        var currentDoc = doc
        var effectiveGroup = targetProp.group

        if (!typesChanged && (newLabel == null || effectiveGroup != null)) {
            // 仅值变更（或同时仅变更已有分组下的 X-ABLabel）：完整保留 rawHeader 与全部参数
            currentDoc = VcardEditor.updatePropertyByIndex(
                doc = currentDoc,
                propIndex = targetProp.index,
                newValue = escapedValue,
                newParams = null,
            )
        } else {
            val needNewGroup = newLabel != null && effectiveGroup == null
            if (needNewGroup) {
                effectiveGroup = allocateGroup(requested = null, usedGroups = usedGroups)
            }
            val overriddenNames = newTypeParams.map { it.name.uppercase() }.toSet()
            val hasStaleTypeOrPref = typesChanged && targetProp.params.any { param ->
                val pName = param.name.uppercase()
                (pName !in overriddenNames) && (
                    pName == "TYPE" ||
                        pName == "PREF" ||
                        (!param.hasEquals && pName in KNOWN_BARE_TYPES)
                    )
            }
            if (!needNewGroup && !hasStaleTypeOrPref && (!typesChanged || newTypeParams.isNotEmpty())) {
                currentDoc = VcardEditor.updatePropertyByIndex(
                    doc = currentDoc,
                    propIndex = targetProp.index,
                    newValue = escapedValue,
                    newParams = if (typesChanged) newTypeParams else null,
                )
            } else {
                // 需要赋予新 group 或彻底清除旧裸 TYPE/PREF 参数时：先移除旧实例，再附带保留的未知参数重添
                val preservedParams = if (typesChanged) {
                    targetProp.params.filterNot(::isTypeOrPrefParam)
                } else {
                    targetProp.params
                }
                val finalParams = if (typesChanged) newTypeParams + preservedParams else preservedParams
                currentDoc = VcardEditor.removePropertyByIndex(currentDoc, targetProp.index)
                currentDoc = VcardEditor.appendProperty(
                    doc = currentDoc,
                    name = targetProp.name,
                    value = escapedValue,
                    params = finalParams,
                    group = effectiveGroup,
                )
                if (newLabel != null && effectiveGroup != null) {
                    val existingLabel = currentDoc.properties.firstOrNull { prop ->
                        prop.group != null &&
                            prop.group.equals(effectiveGroup, ignoreCase = true) &&
                            prop.name.equals("X-ABLABEL", ignoreCase = true)
                    }
                    currentDoc = if (existingLabel != null) {
                        if (VcardEditor.unescape(existingLabel.rawValue) != newLabel) {
                            VcardEditor.updatePropertyByIndex(
                                doc = currentDoc,
                                propIndex = existingLabel.index,
                                newValue = VcardEditor.escape(newLabel),
                                newParams = null,
                            )
                        } else {
                            currentDoc
                        }
                    } else {
                        VcardEditor.appendProperty(
                            doc = currentDoc,
                            name = "X-ABLabel",
                            value = VcardEditor.escape(newLabel),
                            params = emptyList(),
                            group = effectiveGroup,
                        )
                    }
                }
                return currentDoc
            }
        }

        if (oldLabel != newLabel && effectiveGroup != null) {
            val existingLabelProp = currentDoc.properties.firstOrNull { prop ->
                prop.group != null &&
                    prop.group.equals(effectiveGroup, ignoreCase = true) &&
                    prop.name.equals("X-ABLABEL", ignoreCase = true)
            }
            currentDoc = when {
                newLabel == null && existingLabelProp != null ->
                    VcardEditor.removePropertyByIndex(currentDoc, existingLabelProp.index)
                newLabel != null && existingLabelProp != null ->
                    VcardEditor.updatePropertyByIndex(
                        doc = currentDoc,
                        propIndex = existingLabelProp.index,
                        newValue = VcardEditor.escape(newLabel),
                        newParams = null,
                    )
                newLabel != null ->
                    VcardEditor.appendProperty(
                        doc = currentDoc,
                        name = "X-ABLabel",
                        value = VcardEditor.escape(newLabel),
                        params = emptyList(),
                        group = effectiveGroup,
                    )
                else -> currentDoc
            }
        }

        return currentDoc
    }

    private fun appendLabeledProperty(
        doc: VcardDocument,
        propName: String,
        item: SnapshotLabeledItem,
        usedGroups: MutableSet<String>,
    ): VcardDocument {
        val label = normalizeNullable(item.label)
        val group = if (label != null) {
            allocateGroup(item.group, usedGroups)
        } else {
            item.group?.takeIf { it.isNotEmpty() && usedGroups.add(it.lowercase()) }
        }
        var currentDoc = VcardEditor.appendProperty(
            doc = doc,
            name = propName,
            value = VcardEditor.escape(item.value),
            params = buildTypeParams(item.types, item.isPref),
            group = group,
        )
        if (label != null && group != null) {
            currentDoc = VcardEditor.appendProperty(
                doc = currentDoc,
                name = "X-ABLabel",
                value = VcardEditor.escape(label),
                params = emptyList(),
                group = group,
            )
        }
        return currentDoc
    }

    private fun appendAddressProperty(
        doc: VcardDocument,
        item: SnapshotAddressItem,
        usedGroups: MutableSet<String>,
    ): VcardDocument {
        val label = normalizeNullable(item.label)
        val group = if (label != null) {
            allocateGroup(item.group, usedGroups)
        } else {
            item.group?.takeIf { it.isNotEmpty() && usedGroups.add(it.lowercase()) }
        }
        val rawAdr = VcardEditor.joinStructured(
            listOf(
                item.poBox,
                item.extended,
                item.street,
                item.locality,
                item.region,
                item.postalCode,
                item.country,
            ),
            ';',
        )
        var currentDoc = VcardEditor.appendProperty(
            doc = doc,
            name = "ADR",
            value = rawAdr,
            params = buildTypeParams(item.types, isPref = false),
            group = group,
        )
        if (label != null && group != null) {
            currentDoc = VcardEditor.appendProperty(
                doc = currentDoc,
                name = "X-ABLabel",
                value = VcardEditor.escape(label),
                params = emptyList(),
                group = group,
            )
        }
        return currentDoc
    }

    private fun allocateGroup(requested: String?, usedGroups: MutableSet<String>): String {
        if (!requested.isNullOrEmpty() && usedGroups.add(requested.lowercase())) {
            return requested
        }
        var number = 1
        while (true) {
            val candidate = "item$number"
            number++
            if (usedGroups.add(candidate.lowercase())) return candidate
        }
    }

    private fun isTypeOrPrefParam(param: VcardParam): Boolean {
        val pName = param.name.uppercase()
        return pName == "TYPE" ||
            pName == "PREF" ||
            (!param.hasEquals && pName in KNOWN_BARE_TYPES)
    }

    private fun buildTypeParams(types: List<String>, isPref: Boolean): List<VcardParam> {
        val merged = LinkedHashSet<String>()
        for (t in types) {
            val upper = t.trim().uppercase()
            if (upper.isNotEmpty() && upper != "PREF") merged += upper
        }
        if (isPref) merged += "PREF"
        return if (merged.isEmpty()) emptyList() else listOf(VcardParam("TYPE", merged.toList()))
    }

    private fun normalizedTypes(types: List<String>): Set<String> =
        types.mapNotNull { it.trim().uppercase().takeIf { t -> t.isNotEmpty() && t != "PREF" } }.toSet()

    private fun labeledItemSemanticEqual(a: SnapshotLabeledItem, b: SnapshotLabeledItem): Boolean =
        a.value.trim() == b.value.trim() &&
            a.isPref == b.isPref &&
            normalizedTypes(a.types) == normalizedTypes(b.types) &&
            normalizeNullable(a.label) == normalizeNullable(b.label)

    private fun addressSemanticEqual(a: SnapshotAddressItem, b: SnapshotAddressItem): Boolean =
        normalizedTypes(a.types) == normalizedTypes(b.types) &&
            normalizeNullable(a.label) == normalizeNullable(b.label) &&
            a.poBox.trim() == b.poBox.trim() &&
            a.extended.trim() == b.extended.trim() &&
            a.street.trim() == b.street.trim() &&
            a.locality.trim() == b.locality.trim() &&
            a.region.trim() == b.region.trim() &&
            a.postalCode.trim() == b.postalCode.trim() &&
            a.country.trim() == b.country.trim()

    private fun canonicalPhone(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            if (c != ' ' && c != '\t' && c != '-' && c != '(' && c != ')' && c != '.') {
                append(c.lowercaseChar())
            }
        }
    }

    private fun canonicalEmail(raw: String): String = raw.trim().lowercase()

    private fun canonicalAddress(addr: SnapshotAddressItem): String = listOf(
        addr.poBox.trim().lowercase(),
        addr.extended.trim().lowercase(),
        addr.street.trim().lowercase(),
        addr.locality.trim().lowercase(),
        addr.region.trim().lowercase(),
        addr.postalCode.trim().lowercase(),
        addr.country.trim().lowercase(),
    ).joinToString("\u0001")

    private fun normalizeNullable(value: String?): String? = value?.takeIf { it.isNotEmpty() }
}
