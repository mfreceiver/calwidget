package cn.vectory.calwidget.ui.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.core.storage.AddressBookRepository
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.vcard.VcardEditor
import cn.vectory.calwidget.core.vcard.VcardLabeledValue
import cn.vectory.calwidget.core.vcard.VcardParam
import cn.vectory.calwidget.core.vcard.VcardStructuredName
import cn.vectory.calwidget.data.credential.CredentialStore
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 可选电话类型。 */
enum class PhoneTypeOption(val code: String, val label: String) {
    CELL("CELL", "手机"),
    HOME("HOME", "住宅"),
    WORK("WORK", "工作"),
}

/** 可选邮箱类型。 */
enum class EmailTypeOption(val code: String, val label: String) {
    HOME("HOME", "个人"),
    WORK("WORK", "工作"),
}

/** 多值字段（电话/邮箱）编辑草稿，保留原属性索引与附加元数据以支持无损定点修改。 */
data class ContactMultiValueDraft(
    val id: Long,
    val originalPropIndex: Int? = null,
    val value: String = "",
    val type: String = "CELL",
    val initialType: String? = null,
    val preservedTypes: List<String> = emptyList(),
    val isPref: Boolean = false,
    val group: String? = null,
    val label: String? = null,
)

/** 联系人编辑表单草稿。 */
data class ContactEditorDraft(
    val isNew: Boolean = true,
    val contactId: String? = null,
    val addressbookId: String = "",
    val displayName: String = "",
    val familyName: String = "",
    val givenName: String = "",
    val org: String = "",
    val title: String = "",
    val bday: String = "",
    val note: String = "",
    val phones: List<ContactMultiValueDraft> = listOf(ContactMultiValueDraft(id = 1L, type = "CELL")),
    val emails: List<ContactMultiValueDraft> = listOf(ContactMultiValueDraft(id = 1001L, type = "HOME")),
    val isQuarantined: Boolean = false,
    val quarantineReason: String? = null,
    val isAddressBookReadonly: Boolean = false,
)

/** 联系人新建/编辑页 UI 状态。 */
data class ContactEditorUiState(
    val loaded: Boolean = false,
    val isNew: Boolean = true,
    val addressBooks: List<AddressBookRecord> = emptyList(),
    val draft: ContactEditorDraft = ContactEditorDraft(),
    val isSaving: Boolean = false,
    val saved: Boolean = false,
    val errorMessage: String? = null,
) {
    val writableAddressBooks: List<AddressBookRecord>
        get() = addressBooks.filter { it.isEditable }

    val selectedAddressBookName: String
        get() = addressBooks.firstOrNull { it.id == draft.addressbookId }?.displayName ?: "通讯录"

    val canSave: Boolean
        get() = loaded &&
            !isSaving &&
            !draft.isQuarantined &&
            !draft.isAddressBookReadonly &&
            draft.addressbookId.isNotBlank()
}

private val PRIMARY_PHONE_CODES = setOf("CELL", "HOME", "WORK")
private val PRIMARY_EMAIL_CODES = setOf("HOME", "WORK")
private val BDAY_VALID_PATTERN = Regex("""^\d{4}-?\d{2}-?\d{2}$""")
private val ISO_UTC_REV_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

/** 联系人新建/编辑 ViewModel。 */
@HiltViewModel
class ContactEditorViewModel @Inject constructor(
    db: SqlDatabase,
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
) : ViewModel() {

    private val addressBookRepo = AddressBookRepository(db)
    private val contactRepo = ContactRepository(db)

    private val _ui = MutableStateFlow(ContactEditorUiState())
    val ui: StateFlow<ContactEditorUiState> = _ui

    private var loadedKey: String? = null
    private var existingRecord: ContactRecord? = null
    private var nextLocalRowId = 2000L

    private var baseline: ContactEditorDraft? = null
    internal fun isDirty(state: ContactEditorUiState) = baseline != null && baseline != state.draft

    fun load(contactId: String?) {
        val normalizedId = contactId?.takeIf { it.isNotBlank() && it != NEW_CONTACT_ID }
        val key = normalizedId ?: NEW_CONTACT_ID
        if (loadedKey == key && _ui.value.loaded) return
        loadedKey = key
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val allBooks = addressBookRepo.list()
                // 新建排除隐藏的通讯录（显隐只影响应用展示）；编辑已有联系人时保留其所在簿，即使该簿已被隐藏
                val books = if (normalizedId == null) allBooks.filter { it.isVisible } else allBooks
                if (normalizedId == null) {
                    val defaultAb = books.firstOrNull { it.isEditable }?.id ?: ""
                    Triple(books, null, ContactEditorDraft(isNew = true, addressbookId = defaultAb))
                } else {
                    val record = contactRepo.get(normalizedId)
                    val ab = record?.let { r -> books.firstOrNull { it.id == r.addressbookId } }
                    val draft = record?.let { buildDraftFromRecord(it, ab) }
                    Triple(books, record, draft)
                }
            }
            val (books, record, draft) = loaded
            existingRecord = record
            if (draft == null) {
                _ui.update {
                    it.copy(
                        loaded = true,
                        isNew = false,
                        addressBooks = books,
                        errorMessage = "联系人不存在或已被删除",
                    )
                }
            } else {
                baseline = draft
                val maxId = (draft.phones + draft.emails).maxOfOrNull { it.id } ?: 2000L
                nextLocalRowId = maxOf(nextLocalRowId, maxId + 1L)
                _ui.update {
                    it.copy(
                        loaded = true,
                        isNew = draft.isNew,
                        addressBooks = books,
                        draft = draft,
                        saved = false,
                        errorMessage = null,
                    )
                }
            }
        }
    }

    fun selectAddressBook(addressbookId: String) {
        updateDraft { it.copy(addressbookId = addressbookId) }
    }

    fun updateDisplayName(value: String) = updateDraft { it.copy(displayName = value) }
    fun updateFamilyName(value: String) = updateDraft { it.copy(familyName = value) }
    fun updateGivenName(value: String) = updateDraft { it.copy(givenName = value) }
    fun updateOrg(value: String) = updateDraft { it.copy(org = value) }
    fun updateTitle(value: String) = updateDraft { it.copy(title = value) }
    fun updateBday(value: String) = updateDraft { it.copy(bday = value) }
    fun updateNote(value: String) = updateDraft { it.copy(note = value) }

    fun addPhone() = updateDraft { draft ->
        draft.copy(phones = draft.phones + ContactMultiValueDraft(id = nextLocalRowId++, type = "CELL"))
    }

    fun updatePhone(id: Long, value: String? = null, type: String? = null) = updateDraft { draft ->
        draft.copy(
            phones = draft.phones.map { row ->
                if (row.id == id) {
                    row.copy(
                        value = value ?: row.value,
                        type = type ?: row.type,
                    )
                } else {
                    row
                }
            },
        )
    }

    fun removePhone(id: Long) = updateDraft { draft ->
        draft.copy(phones = draft.phones.filterNot { it.id == id })
    }

    fun addEmail() = updateDraft { draft ->
        draft.copy(emails = draft.emails + ContactMultiValueDraft(id = nextLocalRowId++, type = "HOME"))
    }

    fun updateEmail(id: Long, value: String? = null, type: String? = null) = updateDraft { draft ->
        draft.copy(
            emails = draft.emails.map { row ->
                if (row.id == id) {
                    row.copy(
                        value = value ?: row.value,
                        type = type ?: row.type,
                    )
                } else {
                    row
                }
            },
        )
    }

    fun removeEmail(id: Long) = updateDraft { draft ->
        draft.copy(emails = draft.emails.filterNot { it.id == id })
    }

    fun clearError() {
        _ui.update { it.copy(errorMessage = null) }
    }

    fun save() {
        val state = _ui.value
        if (state.isSaving) return
        val draft = state.draft
        val validationError = validateContactDraft(draft)
        if (validationError != null) {
            _ui.update { it.copy(errorMessage = validationError) }
            return
        }
        val targetBook = state.addressBooks.firstOrNull { it.id == draft.addressbookId }
        if (targetBook == null || !targetBook.isEditable) {
            _ui.update { it.copy(errorMessage = "所选通讯录不存在或为只读") }
            return
        }

        _ui.update { it.copy(isSaving = true, errorMessage = null) }
        viewModelScope.launch {
            val saveError = try {
                withContext(Dispatchers.IO) {
                    val rev = formatIsoUtcRev(System.currentTimeMillis())
                    if (draft.isNew) {
                        val uid = UUID.randomUUID().toString()
                        val vcard = createVcardFromDraft(uid, draft, rev)
                        val parsed = VcardEditor.parse(vcard)
                        val serverBase = credentialStore.get()?.serverUrl ?: targetBook.remoteUrl
                        val targetHref = HrefNormalizer.canonicalizeSegmentPath(
                            serverUrl = serverBase,
                            folderPath = targetBook.remoteUrl,
                            fileName = "$uid.vcf",
                        ) ?: "${targetBook.remoteUrl.trimEnd('/')}/$uid.vcf"
                        contactRepo.insertLocal(
                            addressbookId = targetBook.id,
                            uid = uid,
                            targetHref = targetHref,
                            vcardData = vcard,
                            fields = parsedVcardToContactFields(parsed),
                            vcardVersion = "3.0",
                        )
                    } else {
                        val existing = existingRecord ?: return@withContext "联系人已不存在"
                        if (existing.isQuarantined) {
                            return@withContext describeQuarantineReason(existing.quarantineReason)
                        }
                        val updatedVcard = applyDraftToVcard(existing.vcardData, draft, rev).getOrElse { err ->
                            return@withContext err.message ?: "保存失败"
                        }
                        val parsed = VcardEditor.parse(updatedVcard)
                        contactRepo.updateLocal(
                            id = existing.id,
                            vcardData = updatedVcard,
                            fields = parsedVcardToContactFields(parsed),
                            targetAddressbookId = existing.addressbookId,
                            vcardVersion = existing.vcardVersion,
                            expectedVersion = existing.version,
                        )
                    }
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                e.message ?: "保存失败"
            } catch (e: NoSuchElementException) {
                e.message ?: "联系人不存在"
            }

            if (saveError != null) {
                _ui.update { it.copy(isSaving = false, errorMessage = saveError) }
            } else {
                credentialStore.get()?.let { creds ->
                    syncCoordinator.requestSync(
                        credentials = creds.toCalDav(),
                        source = SyncSource.LOCAL_CHANGE,
                        categories = setOf(SyncCategory.CONTACTS),
                    )
                }
                _ui.update { it.copy(isSaving = false, saved = true) }
            }
        }
    }

    private fun updateDraft(transform: (ContactEditorDraft) -> ContactEditorDraft) {
        _ui.update { it.copy(draft = transform(it.draft), errorMessage = null) }
    }

    companion object {
        const val NEW_CONTACT_ID = "new"
    }
}

internal fun formatIsoUtcRev(epochMs: Long): String =
    ISO_UTC_REV_FORMATTER.format(Instant.ofEpochMilli(epochMs))

internal fun buildDraftFromRecord(
    record: ContactRecord,
    addressBook: AddressBookRecord?,
): ContactEditorDraft {
    val parsed = VcardEditor.parse(record.vcardData)
    val effectiveQuarantine = record.quarantineReason ?: parsed.quarantineReason
    var nextId = 1L
    val phones = parsed.phones.map { p ->
        val primaryType = p.types.firstOrNull { it.uppercase() in PRIMARY_PHONE_CODES }?.uppercase() ?: "CELL"
        val preserved = p.types.filterNot { it.uppercase() in PRIMARY_PHONE_CODES || it.equals("PREF", ignoreCase = true) }
        ContactMultiValueDraft(
            id = nextId++,
            originalPropIndex = p.propIndex,
            value = p.value,
            type = primaryType,
            initialType = primaryType,
            preservedTypes = preserved,
            isPref = p.isPref,
            group = p.group,
            label = p.label,
        )
    }
    var emailId = 1001L
    val emails = parsed.emails.map { e ->
        val primaryType = e.types.firstOrNull { it.uppercase() in PRIMARY_EMAIL_CODES }?.uppercase() ?: "HOME"
        val preserved = e.types.filterNot { it.uppercase() in PRIMARY_EMAIL_CODES || it.equals("PREF", ignoreCase = true) }
        ContactMultiValueDraft(
            id = emailId++,
            originalPropIndex = e.propIndex,
            value = e.value,
            type = primaryType,
            initialType = primaryType,
            preservedTypes = preserved,
            isPref = e.isPref,
            group = e.group,
            label = e.label,
        )
    }
    return ContactEditorDraft(
        isNew = false,
        contactId = record.id,
        addressbookId = record.addressbookId,
        displayName = parsed.displayName,
        familyName = parsed.structuredName?.family.orEmpty(),
        givenName = parsed.structuredName?.given.orEmpty(),
        org = parsed.org.orEmpty(),
        title = parsed.title.orEmpty(),
        bday = parsed.bday.orEmpty(),
        note = parsed.note.orEmpty(),
        phones = phones,
        emails = emails,
        isQuarantined = !effectiveQuarantine.isNullOrBlank(),
        quarantineReason = effectiveQuarantine,
        isAddressBookReadonly = addressBook?.isReadonly ?: false,
    )
}

internal fun validateContactDraft(draft: ContactEditorDraft): String? {
    if (draft.isQuarantined) {
        return describeQuarantineReason(draft.quarantineReason)
    }
    if (draft.isAddressBookReadonly) {
        return "所属通讯录为只读，无法保存修改"
    }
    if (draft.addressbookId.isBlank()) {
        return "请选择所属通讯录"
    }
    val bday = draft.bday.trim()
    if (bday.isNotEmpty() && !BDAY_VALID_PATTERN.matches(bday)) {
        return "生日格式请使用 YYYY-MM-DD（例如 1990-05-20）"
    }
    val hasIdentity = draft.displayName.isNotBlank() ||
        draft.familyName.isNotBlank() ||
        draft.givenName.isNotBlank() ||
        draft.phones.any { it.value.isNotBlank() } ||
        draft.emails.any { it.value.isNotBlank() }
    if (!hasIdentity) {
        return "请至少填写姓名、电话或邮箱"
    }
    return null
}

internal fun createVcardFromDraft(
    uid: String,
    draft: ContactEditorDraft,
    isoUtcRev: String,
): String {
    val family = draft.familyName.trim()
    val given = draft.givenName.trim()
    val fn = draft.displayName.trim().ifEmpty {
        "$family$given".trim().ifEmpty {
            draft.phones.firstOrNull { it.value.isNotBlank() }?.value?.trim()
                ?: draft.emails.firstOrNull { it.value.isNotBlank() }?.value?.trim()
                ?: ""
        }
    }
    val structuredName = if (family.isNotEmpty() || given.isNotEmpty()) {
        VcardStructuredName(family = family, given = given, additional = "", prefix = "", suffix = "")
    } else {
        null
    }
    val phones = draft.phones.mapNotNull { row ->
        val value = row.value.trim()
        if (value.isEmpty()) return@mapNotNull null
        VcardLabeledValue(
            propIndex = 0,
            group = row.group,
            label = row.label,
            types = listOf(row.type.uppercase()),
            isPref = row.isPref,
            value = value,
        )
    }
    val emails = draft.emails.mapNotNull { row ->
        val value = row.value.trim()
        if (value.isEmpty()) return@mapNotNull null
        VcardLabeledValue(
            propIndex = 0,
            group = row.group,
            label = row.label,
            types = listOf(row.type.uppercase()),
            isPref = row.isPref,
            value = value,
        )
    }
    return VcardEditor.create(
        uid = uid,
        displayName = fn,
        structuredName = structuredName,
        phones = phones,
        emails = emails,
        org = draft.org.trim().takeIf { it.isNotEmpty() },
        title = draft.title.trim().takeIf { it.isNotEmpty() },
        bday = draft.bday.trim().takeIf { it.isNotEmpty() },
        note = draft.note.takeIf { it.isNotBlank() },
        rev = isoUtcRev,
    )
}

/**
 * 无损外科编辑现有 vCard 3.0 文本：
 * - 隔离资源直接拒绝；
 * - 未改动属性保持原始物理行逐字不变（保留 `PHOTO`、`X-ABLabel`、未知 `X-*`）；
 * - 对多值 `TEL` / `EMAIL` 按 `propIndex` 定点更新、删除与追加；
 * - 最后更新 `REV` 时间戳。
 */
internal fun applyDraftToVcard(
    existingVcard: String,
    draft: ContactEditorDraft,
    isoUtcRev: String,
): Result<String> {
    val parsed = VcardEditor.parse(existingVcard)
    if (parsed.quarantineReason != null) {
        return Result.failure(IllegalStateException(describeQuarantineReason(parsed.quarantineReason)))
    }
    var doc = parsed.document

    val newFn = draft.displayName.trim()
    if (newFn != parsed.displayName) {
        doc = VcardEditor.replaceSingleProperty(doc, "FN", VcardEditor.escape(newFn))
    }

    val newFamily = draft.familyName.trim()
    val newGiven = draft.givenName.trim()
    val origN = parsed.structuredName
    val nChanged = if (origN == null) {
        newFamily.isNotEmpty() || newGiven.isNotEmpty()
    } else {
        newFamily != origN.family || newGiven != origN.given
    }
    if (nChanged) {
        if (newFamily.isEmpty() && newGiven.isEmpty() &&
            origN?.additional.isNullOrEmpty() &&
            origN?.prefix.isNullOrEmpty() &&
            origN?.suffix.isNullOrEmpty()
        ) {
            doc = VcardEditor.replaceSingleProperty(doc, "N", null)
        } else {
            val rawN = VcardEditor.joinStructured(
                listOf(
                    newFamily,
                    newGiven,
                    origN?.additional.orEmpty(),
                    origN?.prefix.orEmpty(),
                    origN?.suffix.orEmpty(),
                ),
                ';',
            )
            doc = VcardEditor.replaceSingleProperty(doc, "N", rawN)
        }
    }

    val newOrg = draft.org.trim().takeIf { it.isNotEmpty() }
    if (newOrg != parsed.org?.trim()?.takeIf { it.isNotEmpty() }) {
        doc = VcardEditor.replaceSingleProperty(doc, "ORG", newOrg?.let(VcardEditor::escape))
    }

    val newTitle = draft.title.trim().takeIf { it.isNotEmpty() }
    if (newTitle != parsed.title?.trim()?.takeIf { it.isNotEmpty() }) {
        doc = VcardEditor.replaceSingleProperty(doc, "TITLE", newTitle?.let(VcardEditor::escape))
    }

    val newBday = draft.bday.trim().takeIf { it.isNotEmpty() }
    if (newBday != parsed.bday?.trim()?.takeIf { it.isNotEmpty() }) {
        val bdayParams = if (newBday != null && BDAY_VALID_PATTERN.matches(newBday)) {
            listOf(VcardParam("VALUE", listOf("DATE")))
        } else {
            emptyList()
        }
        doc = VcardEditor.replaceSingleProperty(doc, "BDAY", newBday, bdayParams)
    }

    val newNote = draft.note.takeIf { it.isNotBlank() }
    if (newNote != parsed.note?.takeIf { it.isNotBlank() }) {
        doc = VcardEditor.replaceSingleProperty(doc, "NOTE", newNote?.let(VcardEditor::escape))
    }

    doc = applyMultiValueEdits(
        doc = doc,
        propName = "TEL",
        original = parsed.phones,
        drafts = draft.phones,
        primaryCodes = PRIMARY_PHONE_CODES,
    )

    doc = applyMultiValueEdits(
        doc = doc,
        propName = "EMAIL",
        original = parsed.emails,
        drafts = draft.emails,
        primaryCodes = PRIMARY_EMAIL_CODES,
    )

    doc = VcardEditor.touchRev(doc, isoUtcRev)
    return Result.success(doc.serialize())
}

private fun applyMultiValueEdits(
    doc: cn.vectory.calwidget.core.vcard.VcardDocument,
    propName: String,
    original: List<VcardLabeledValue>,
    drafts: List<ContactMultiValueDraft>,
    primaryCodes: Set<String>,
): cn.vectory.calwidget.core.vcard.VcardDocument {
    var current = doc
    val origByIndex = original.associateBy { it.propIndex }
    val keptIndices = drafts
        .mapNotNull { row -> row.originalPropIndex?.takeIf { row.value.isNotBlank() } }
        .toSet()

    // 定点删除被移除或清空的原有属性
    for (orig in original) {
        if (orig.propIndex !in keptIndices) {
            current = VcardEditor.removePropertyByIndex(current, orig.propIndex)
        }
    }

    // 对保留的原有属性按需定点更新（未改动者跳过以逐字保留原物理行）
    for (row in drafts) {
        val propIndex = row.originalPropIndex ?: continue
        val trimmedValue = row.value.trim()
        if (trimmedValue.isEmpty()) continue
        val orig = origByIndex[propIndex] ?: continue
        val origPrimary = orig.types.firstOrNull { it.uppercase() in primaryCodes }?.uppercase()
        val valueChanged = trimmedValue != orig.value
        val typeChanged = if (row.initialType != null) {
            !row.type.equals(row.initialType, ignoreCase = true)
        } else {
            !row.type.equals(origPrimary ?: "", ignoreCase = true)
        }
        if (!valueChanged && !typeChanged) continue

        val newParams = if (typeChanged) {
            val mergedTypes = LinkedHashSet<String>()
            mergedTypes += row.type.uppercase()
            row.preservedTypes.forEach { mergedTypes += it.uppercase() }
            if (row.isPref) mergedTypes += "PREF"
            listOf(VcardParam("TYPE", mergedTypes.toList()))
        } else {
            null // 值改变但类型未变：原样保留全部参数与头格式
        }
        current = VcardEditor.updatePropertyByIndex(
            doc = current,
            propIndex = propIndex,
            newValue = VcardEditor.escape(trimmedValue),
            newParams = newParams,
        )
    }

    // 追加新增属性
    for (row in drafts) {
        if (row.originalPropIndex != null) continue
        val trimmedValue = row.value.trim()
        if (trimmedValue.isEmpty()) continue
        val params = listOf(VcardParam("TYPE", listOf(row.type.uppercase())))
        current = VcardEditor.appendProperty(
            doc = current,
            name = propName,
            value = VcardEditor.escape(trimmedValue),
            params = params,
            group = null,
        )
    }

    return current
}
