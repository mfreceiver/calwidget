package cn.vectory.calwidget.ui.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.ContactNameOrder
import cn.vectory.calwidget.core.model.ContactSort
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.core.storage.ContactFields
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.vcard.ParsedVcard
import cn.vectory.calwidget.core.vcard.VcardAddress
import cn.vectory.calwidget.core.vcard.VcardEditor
import cn.vectory.calwidget.core.vcard.VcardLabeledValue
import cn.vectory.calwidget.core.vcard.VcardStructuredName
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.syncadapter.ContactConflictChoice
import dagger.hilt.android.lifecycle.HiltViewModel
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 联系人列表行展示模型。 */
data class ContactListItem(
    val id: String,
    val addressbookId: String,
    val addressBookName: String,
    /** 列表标题：按「姓名显示」设置投影后的显示值（[contactPresentation]）。 */
    val displayName: String,
    val avatarInitial: String,
    val subtitle: String,
    val primaryPhone: String?,
    val primaryEmail: String?,
    val org: String?,
    val title: String?,
    val note: String?,
    val isQuarantined: Boolean,
    val quarantineReason: String?,
    val isConflict: Boolean,
    val addressBookReadonly: Boolean,
    /** 排序键：由「排序方式」决定（显示名 / 姓 / 名），只用于列表排序。 */
    val sortKey: String = displayName,
    /** 未经显示投影的原始 FN；搜索时与显示值一并匹配。 */
    val rawDisplayName: String? = null,
) {
    internal val searchFields = listOfNotNull(displayName, rawDisplayName, subtitle, primaryPhone, primaryEmail, org, title, note)
        .map { it.lowercase() }

    val badgeText: String?
        get() = when {
            isQuarantined -> "隔离"
            isConflict -> "冲突"
            else -> null
        }
}

/** 联系人只读详情弹窗模型。 */
data class ContactDetailData(
    val id: String,
    val addressbookId: String,
    val addressBookName: String,
    val addressBookReadonly: Boolean,
    val displayName: String,
    val avatarInitial: String,
    val structuredName: VcardStructuredName?,
    val org: String?,
    val title: String?,
    val phones: List<VcardLabeledValue>,
    val emails: List<VcardLabeledValue>,
    val addresses: List<VcardAddress>,
    val bday: String?,
    val note: String?,
    val syncStatus: ResourceSyncStatus,
    val isQuarantined: Boolean,
    val quarantineReason: String?,
    val isConflict: Boolean,
) {
    val canEdit: Boolean get() = !isQuarantined && !addressBookReadonly
}

/** 通讯录列表页 UI 状态。 */
data class ContactsUiState(
    val loaded: Boolean = false,
    val addressBooks: List<AddressBookRecord> = emptyList(),
    val contacts: List<ContactListItem> = emptyList(),
    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val selectedContact: ContactDetailData? = null,
    val isLoadingDetail: Boolean = false,
    val message: String? = null,
    /** 当前详情联系人的待消解冲突（服务器分叉 / 系统分叉），无冲突为 null。 */
    val conflictItem: ContactConflictItem? = null,
    val showConflictSheet: Boolean = false,
    val isResolvingConflict: Boolean = false,
) {
    val hasAnyAddressBook: Boolean get() = addressBooks.isNotEmpty()
    val hasWritableAddressBook: Boolean get() = addressBooks.any { it.isEditable }
    val isEmpty: Boolean get() = loaded && contacts.isEmpty()
}

/** 通讯录列表与只读详情 ViewModel（仅在未开启系统通讯录接管时使用）。 */
@HiltViewModel
class ContactsViewModel @Inject constructor(
    db: SqlDatabase,
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    private val addressBookRepo = AddressBookRepository(db)
    private val contactRepo = ContactRepository(db)
    private val linkRepo = SystemContactLinkRepository(db)
    private val conflictUseCase = ContactConflictUseCase(credentialStore, syncCoordinator)

    private val _ui = MutableStateFlow(ContactsUiState())
    val ui: StateFlow<ContactsUiState> = _ui

    /** 最近一次读到的显示设置（姓名显示 / 排序方式）；设置一变就重算列表标题与排序。 */
    @Volatile
    private var currentSettings: AppSettings = AppSettings.DEFAULT

    private var snapshot = emptyList<ContactListItem>()
    private var searchJob: Job? = null
    private var refreshJob: Job? = null
    private var detailJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepository.settings.collectLatest { settings ->
                currentSettings = settings
                refresh()
            }
        }
    }

    fun refresh() {
        searchJob?.cancel()
        val settings = currentSettings
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                loadContactsSnapshot(addressBookRepo, contactRepo, settings)
            }
            searchJob?.cancel()
            snapshot = result.second
            _ui.update { state ->
                state.copy(
                    loaded = true,
                    addressBooks = result.first,
                    contacts = filterContacts(snapshot, state.searchQuery),
                )
            }
        }
    }

    fun toggleSearch(active: Boolean) {
        if (!active) {
            searchJob?.cancel()
            _ui.update { it.copy(isSearchActive = false, searchQuery = "", contacts = snapshot) }
        } else {
            _ui.update { it.copy(isSearchActive = true) }
        }
    }

    fun onSearchQueryChange(query: String) {
        _ui.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        val items = snapshot
        searchJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { filterContacts(items, query) }
            if (items === snapshot && query == _ui.value.searchQuery) _ui.update { it.copy(contacts = result) }
        }
    }

    fun openDetail(contactId: String) {
        detailJob?.cancel()
        _ui.update { it.copy(isLoadingDetail = true) }
        detailJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val record = contactRepo.get(contactId) ?: return@withContext null
                val ab = addressBookRepo.get(record.addressbookId)
                record.toDetailData(ab, currentSettings) to record.toConflictItem(linkRepo)
            }
            val detail = loaded?.first
            val conflictItem = loaded?.second
            if (detail == null) {
                _ui.update { it.copy(isLoadingDetail = false, selectedContact = null, conflictItem = null, message = "联系人已不存在") }
            } else {
                _ui.update { it.copy(isLoadingDetail = false, selectedContact = detail, conflictItem = conflictItem) }
            }
        }
    }

    /**
     * 对当前详情联系人执行冲突消解并关闭详情，随后由 [ContactConflictUseCase] 触发一次通讯录同步落地选择结果。
     *
     * @param keepLocal `true` 保留本地版本（覆盖服务器 / 系统），`false` 采用服务器或系统联系人版本
     */
    fun showConflictResolution() {
        detailJob?.cancel()
        _ui.update { it.copy(selectedContact = null, isLoadingDetail = false, showConflictSheet = it.conflictItem != null) }
    }

    fun dismissConflictSheet() {
        _ui.update { it.copy(showConflictSheet = false, conflictItem = null) }
    }

    fun resolveConflict(keepLocal: Boolean) {
        val item = _ui.value.conflictItem ?: return
        if (_ui.value.isResolvingConflict) return
        _ui.update { it.copy(isResolvingConflict = true) }
        viewModelScope.launch {
            val failure = conflictUseCase.resolve(
                item.id,
                if (keepLocal) ContactConflictChoice.KEEP_LOCAL else ContactConflictChoice.KEEP_REMOTE,
            )
            _ui.update {
                it.copy(
                    isResolvingConflict = false,
                    showConflictSheet = false,
                    conflictItem = null,
                    message = failure ?: "已按所选版本消解冲突，将在下次同步时生效",
                )
            }
            if (failure == null) refresh()
        }
    }

    fun dismissDetail() {
        detailJob?.cancel()
        _ui.update { it.copy(selectedContact = null, isLoadingDetail = false, conflictItem = null) }
    }

    fun deleteContact(contactId: String) {
        viewModelScope.launch {
            val deleted = try {
                withContext(Dispatchers.IO) {
                    contactRepo.markDeletedLocal(contactId)
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                _ui.update { it.copy(message = e.message ?: "删除失败") }
                false
            }
            if (deleted) {
                _ui.update { it.copy(selectedContact = null, message = "已删除联系人") }
                refresh()
                credentialStore.get()?.let { creds ->
                    syncCoordinator.requestSync(
                        credentials = creds.toCalDav(),
                        source = SyncSource.LOCAL_CHANGE,
                        categories = setOf(SyncCategory.CONTACTS),
                    )
                }
            }
        }
    }

    fun consumeMessage() {
        _ui.update { it.copy(message = null) }
    }
}

/**
 * 装载列表快照：隐藏的通讯录不进入列表（显隐只影响应用展示，同步与系统镜像不筛），
 * 标题与排序按 [settings] 的「姓名显示」「排序方式」投影（[contactPresentation]），搜索同时匹配原名与显示值。
 */
private fun loadContactsSnapshot(
    addressBookRepo: AddressBookRepository,
    contactRepo: ContactRepository,
    settings: AppSettings,
): Pair<List<AddressBookRecord>, List<ContactListItem>> {
    val books = addressBookRepo.list().filter { it.isVisible }
    val items = books.flatMap { ab ->
        contactRepo.listByAddressBook(ab.id, includeDeleted = false).map { it.toListItem(ab, settings) }
    }
        .sortedWith(contactListOrder())
    return books to items
}

/**
 * 列表排序：无姓名者垫底，其后按排序键（不区分大小写）、显示名，最后按 ID——Unicode 归一化后同键的联系人顺序由 ID 固定，
 * 不随输入顺序或语言环境变化。
 */
internal fun contactListOrder(): Comparator<ContactListItem> = compareBy(
    { it.displayName == EMPTY_CONTACT_NAME },
    { java.text.Normalizer.normalize(it.sortKey, java.text.Normalizer.Form.NFC).lowercase() },
    { java.text.Normalizer.normalize(it.displayName, java.text.Normalizer.Form.NFC).lowercase() },
    { it.id },
)

internal const val EMPTY_CONTACT_NAME = "(无姓名)"

/**
 * 联系人显示投影（契约 §6）：列表标题、排序键与详情页标题共用。
 * FN 模式用完整 FN；FAMILY_FIRST / GIVEN_FIRST 按 N 的 family / given 拼接，缺 N 时回退 FN，都没有时用电话 / 邮箱。
 */
internal data class ContactPresentation(val title: String, val sortKey: String)

internal fun contactPresentation(settings: AppSettings, fn: String?, family: String?, given: String?,
                                 phone: String?, email: String?): ContactPresentation {
    val f = family?.trim()?.takeIf { it.isNotEmpty() }
    val g = given?.trim()?.takeIf { it.isNotEmpty() }
    val n = when (settings.contactNameOrder) {
        ContactNameOrder.FN -> fn?.takeIf { it.isNotBlank() } ?: listOfNotNull(f, g).joinToString(" ")
        ContactNameOrder.FAMILY_FIRST -> listOfNotNull(f, g).joinToString(" ")
        ContactNameOrder.GIVEN_FIRST -> listOfNotNull(g, f).joinToString(" ")
    }
    val title = resolveContactDisplayName(n.takeIf { it.isNotBlank() } ?: fn, phone, email)
    val key = when (settings.contactSort) {
        ContactSort.DISPLAY -> title
        ContactSort.FAMILY -> f ?: title
        ContactSort.GIVEN -> g ?: title
    }
    return ContactPresentation(title, key)
}

/** `structured_name` 列里已解析 N 的 family / given 段（JSON，缺失或损坏为 null）。 */
internal data class DecodedStructuredName(val family: String?, val given: String?)

internal fun decodeStructuredName(raw: String?): DecodedStructuredName? {
    if (raw.isNullOrBlank()) return null
    val obj = try {
        LenientJson.parseToJsonElement(raw).jsonObject
    } catch (_: kotlinx.serialization.SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    fun part(key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() }
    return DecodedStructuredName(family = part("family"), given = part("given"))
}

internal fun ContactRecord.toListItem(addressBook: AddressBookRecord?, settings: AppSettings = AppSettings.DEFAULT): ContactListItem {
    val phones = decodeLabeledJson(phonesJson)
    val emails = decodeLabeledJson(emailsJson)
    val primaryPhone = phones.firstOrNull()?.value?.takeIf { it.isNotBlank() }
    val primaryEmail = emails.firstOrNull()?.value?.takeIf { it.isNotBlank() }
    val structured = decodeStructuredName(structuredName)
    val presentation = contactPresentation(settings, displayName, structured?.family, structured?.given, primaryPhone, primaryEmail)
    val resolvedName = presentation.title
    val subtitle = buildList {
        val orgTitle = listOfNotNull(
            org?.trim()?.takeIf { it.isNotEmpty() },
            title?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
        if (orgTitle.isNotEmpty()) add(orgTitle)
        if (primaryPhone != null && primaryPhone != resolvedName) {
            add(primaryPhone)
        } else if (primaryEmail != null && primaryEmail != resolvedName && orgTitle.isEmpty()) {
            add(primaryEmail)
        }
    }.joinToString("  ·  ")

    return ContactListItem(
        id = id,
        addressbookId = addressbookId,
        addressBookName = addressBook?.displayName ?: "通讯录",
        displayName = resolvedName,
        avatarInitial = resolveAvatarInitial(resolvedName),
        subtitle = subtitle,
        primaryPhone = primaryPhone,
        primaryEmail = primaryEmail,
        org = org,
        title = title,
        note = note,
        isQuarantined = isQuarantined,
        quarantineReason = quarantineReason,
        isConflict = syncStatus == ResourceSyncStatus.CONFLICT,
        addressBookReadonly = addressBook?.isReadonly ?: false,
        sortKey = presentation.sortKey,
        rawDisplayName = displayName?.takeIf { it.isNotBlank() },
    )
}

internal fun ContactRecord.toDetailData(addressBook: AddressBookRecord?, settings: AppSettings = AppSettings.DEFAULT): ContactDetailData {
    val parsed = VcardEditor.parse(vcardData)
    val phones = parsed.phones.filter { it.value.isNotBlank() }
    val emails = parsed.emails.filter { it.value.isNotBlank() }
    val resolvedName = contactPresentation(
        settings,
        fn = parsed.displayName.ifBlank { displayName },
        family = parsed.structuredName?.family,
        given = parsed.structuredName?.given,
        phone = phones.firstOrNull()?.value,
        email = emails.firstOrNull()?.value,
    ).title
    val effectiveQuarantine = quarantineReason ?: parsed.quarantineReason
    return ContactDetailData(
        id = id,
        addressbookId = addressbookId,
        addressBookName = addressBook?.displayName ?: "通讯录",
        addressBookReadonly = addressBook?.isReadonly ?: false,
        displayName = resolvedName,
        avatarInitial = resolveAvatarInitial(resolvedName),
        structuredName = parsed.structuredName,
        org = parsed.org?.takeIf { it.isNotBlank() } ?: org?.takeIf { it.isNotBlank() },
        title = parsed.title?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() },
        phones = phones,
        emails = emails,
        addresses = parsed.addresses,
        bday = parsed.bday?.takeIf { it.isNotBlank() } ?: bday?.takeIf { it.isNotBlank() },
        note = parsed.note?.takeIf { it.isNotBlank() } ?: note?.takeIf { it.isNotBlank() },
        syncStatus = syncStatus,
        isQuarantined = !effectiveQuarantine.isNullOrBlank(),
        quarantineReason = effectiveQuarantine,
        isConflict = syncStatus == ResourceSyncStatus.CONFLICT ||
            syncStatus == ResourceSyncStatus.ERROR ||
            systemConflictSnapshotJson != null,
    )
}

internal fun resolveContactDisplayName(
    rawDisplayName: String?,
    primaryPhone: String?,
    primaryEmail: String?,
): String =
    rawDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        ?: primaryPhone?.trim()?.takeIf { it.isNotEmpty() }
        ?: primaryEmail?.trim()?.takeIf { it.isNotEmpty() }
        ?: EMPTY_CONTACT_NAME

internal fun resolveAvatarInitial(displayName: String): String {
    if (displayName == EMPTY_CONTACT_NAME) return "?"
    val first = displayName.trim().firstOrNull { !it.isWhitespace() } ?: return "?"
    return first.uppercaseChar().toString()
}

internal fun filterContacts(items: List<ContactListItem>, query: String): List<ContactListItem> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return items
    val needle = trimmed.lowercase()
    return items.filter { item ->
        item.searchFields.any { it.contains(needle) }
    }
}

internal fun normalizePhoneForDial(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch.isDigit() || ch == '+' || ch == '*' || ch == '#' || ch == ',' || ch == ';') {
                append(ch)
            }
        }
    }

internal fun buildDialUriString(phone: String): String? {
    val normalized = normalizePhoneForDial(phone)
    if (normalized.isEmpty()) return null
    val encoded = normalized.replace("#", "%23")
    return "tel:$encoded"
}

internal fun buildSmsUriString(phone: String): String? {
    val normalized = normalizePhoneForDial(phone)
    if (normalized.isEmpty()) return null
    val encoded = normalized.replace("#", "%23")
    return "smsto:$encoded"
}

internal fun buildMailtoUriString(email: String): String? {
    val trimmed = email.trim()
    if (trimmed.isEmpty()) return null
    val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        .replace("+", "%20")
        .replace("%40", "@")
    return "mailto:$encoded"
}

internal fun formatPhoneTypeLabel(types: List<String>, customLabel: String? = null): String {
    customLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val upper = types.map { it.uppercase() }.toSet()
    return when {
        "CELL" in upper || "MOBILE" in upper -> "手机"
        "WORK" in upper -> "工作"
        "HOME" in upper -> "住宅"
        "FAX" in upper -> "传真"
        "MAIN" in upper -> "总机"
        "PAGER" in upper -> "寻呼"
        upper.isNotEmpty() -> upper.first()
        else -> "电话"
    }
}

internal fun formatEmailTypeLabel(types: List<String>, customLabel: String? = null): String {
    customLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val upper = types.map { it.uppercase() }.toSet()
    return when {
        "WORK" in upper -> "工作"
        "HOME" in upper -> "个人"
        upper.isNotEmpty() && upper != setOf("INTERNET") -> upper.first { it != "INTERNET" }
        else -> "邮箱"
    }
}

internal fun formatAddress(address: VcardAddress): String =
    listOf(
        address.country,
        address.region,
        address.locality,
        address.street,
        address.extended,
        address.poBox,
        address.postalCode,
    ).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

internal fun describeQuarantineReason(reason: String?): String = when {
    reason.isNullOrBlank() -> "当前联系人受只读保护，暂不可编辑"
    reason.startsWith("UNSUPPORTED_VCARD_VERSION:4") -> "该联系人使用 vCard 4.0 格式，已只读隔离以保留原文"
    reason.startsWith("UNSUPPORTED_VCARD_VERSION:") -> "该联系人使用不支持的 vCard 版本（${reason.substringAfter(':')}），已只读隔离"
    reason.contains("MISSING_UID", ignoreCase = true) || reason.contains("UID", ignoreCase = true) ->
        "该联系人缺少有效 UID，已只读隔离"
    reason.startsWith("INVALID_VCARD") -> "该联系人内容无法可靠解析，已只读隔离以保留原文"
    else -> "该联系人已只读隔离（$reason）"
}

/** 将 [ParsedVcard] 转为与 `ContactSyncEngine` 一致的 `contacts` 索引字段 JSON。 */
internal fun parsedVcardToContactFields(parsed: ParsedVcard): ContactFields {
    val structuredJson = parsed.structuredName?.let {
        buildJsonObject {
            put("family", it.family)
            put("given", it.given)
            put("additional", it.additional)
            put("prefix", it.prefix)
            put("suffix", it.suffix)
        }.toString()
    }
    val phonesJson = parsed.phones.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    val emailsJson = parsed.emails.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    return ContactFields(
        displayName = parsed.displayName,
        structuredName = structuredJson,
        phonesJson = phonesJson,
        emailsJson = emailsJson,
        org = parsed.org,
        title = parsed.title,
        bday = parsed.bday,
        note = parsed.note,
    )
}

internal data class DecodedLabeledEntry(
    val value: String,
    val types: List<String>,
    val label: String?,
    val isPref: Boolean,
)

private val LenientJson = Json { ignoreUnknownKeys = true }

internal fun decodeLabeledJson(raw: String?): List<DecodedLabeledEntry> {
    if (raw.isNullOrBlank()) return emptyList()
    val element = try {
        LenientJson.parseToJsonElement(raw)
    } catch (_: kotlinx.serialization.SerializationException) {
        return emptyList()
    } catch (_: IllegalArgumentException) {
        return emptyList()
    }
    val array = element as? JsonArray ?: return emptyList()
    return array.mapNotNull { item ->
        val obj = try {
            item.jsonObject
        } catch (_: IllegalArgumentException) {
            return@mapNotNull null
        }
        val value = obj["value"]?.jsonPrimitive?.content ?: return@mapNotNull null
        val types = obj["types"]?.jsonPrimitive?.content
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val label = obj["label"]?.jsonPrimitive?.content
        val pref = obj["pref"]?.jsonPrimitive?.booleanOrNull ?: false
        DecodedLabeledEntry(value = value, types = types, label = label, isPref = pref)
    }
}
