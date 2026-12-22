package cn.vectory.calwidget.syncadapter

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.OperationApplicationException
import android.net.Uri
import android.os.RemoteException
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.Settings
import cn.vectory.calwidget.core.domain.SnapshotAddressItem
import cn.vectory.calwidget.core.domain.SnapshotLabeledItem
import cn.vectory.calwidget.core.domain.SystemContactSnapshot

/** Android `ContactsContract` 生产实现：所有写操作均为带 `CALLER_IS_SYNCADAPTER=true` 的无 yield 条件 `applyBatch`。 */
class AndroidContactsProviderStore(
    private val resolver: ContentResolver,
) : SystemContactsStore {

    private fun syncAdapterUri(base: Uri, accountType: String, accountName: String): Uri =
        base.buildUpon()
            .appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(RawContacts.ACCOUNT_TYPE, accountType)
            .appendQueryParameter(RawContacts.ACCOUNT_NAME, accountName)
            .build()

    /**
     * 写入系统通讯录 `Settings.UNGROUPED_VISIBLE = 1`（幂等）。
     *
     * 仅能由账户自己的同步适配器写入；`Settings` 以 (account_name, account_type) 为键，不存在则插入，
     * 存在但未开启则更新。任何失败都不应中断同步（仅影响系统端可见性），返回 false 交由调用方忽略。
     */
    override fun ensureUngroupedVisible(accountType: String, accountName: String): Boolean {
        val settingsUri = syncAdapterUri(Settings.CONTENT_URI, accountType, accountName)
        val selection = "${Settings.ACCOUNT_NAME} = ? AND ${Settings.ACCOUNT_TYPE} = ?"
        val selectionArgs = arrayOf(accountName, accountType)
        return try {
            val visible = resolver.query(settingsUri, arrayOf(Settings.UNGROUPED_VISIBLE), selection, selectionArgs, null)?.use { c ->
                c.moveToFirst() && !c.isNull(0) && c.getInt(0) == 1
            } ?: false
            if (visible) return true
            val values = ContentValues().apply {
                put(Settings.UNGROUPED_VISIBLE, 1)
                put(Settings.SHOULD_SYNC, 1)
            }
            // Settings 以 (account_name, account_type) 为键且该 URI 不暴露 _id：先按账户条件更新，无行则插入。
            if (resolver.update(settingsUri, values, selection, selectionArgs) > 0) {
                true
            } else {
                values.put(Settings.ACCOUNT_NAME, accountName)
                values.put(Settings.ACCOUNT_TYPE, accountType)
                resolver.insert(settingsUri, values) != null
            }
        } catch (e: RemoteException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    override fun listRawContacts(accountType: String, accountName: String): List<SystemRawContact> {
        val out = mutableListOf<SystemRawContact>()
        val uri = RawContacts.CONTENT_URI
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        resolver.query(
            uri,
            projection,
            "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(accountType, accountName),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val sourceId = cursor.getString(1)
                val version = cursor.getInt(2)
                val dirty = cursor.getInt(3) != 0
                val deleted = cursor.getInt(4) != 0
                out += SystemRawContact(id, sourceId, version, dirty, deleted, loadSnapshot(id))
            }
        }
        return out
    }

    override fun getRawContactById(accountType: String, accountName: String, rawContactId: Long): SystemRawContact? {
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        return resolver.query(
            RawContacts.CONTENT_URI,
            projection,
            "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(rawContactId.toString(), accountType, accountName),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else SystemRawContact(
                rawContactId = cursor.getLong(0),
                sourceId = cursor.getString(1),
                version = cursor.getInt(2),
                dirty = cursor.getInt(3) != 0,
                deleted = cursor.getInt(4) != 0,
                snapshot = loadSnapshot(cursor.getLong(0)),
            )
        }
    }

    override fun getRawContactBySourceId(accountType: String, accountName: String, sourceId: String): SystemRawContact? {
        val projection = arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.VERSION, RawContacts.DIRTY, RawContacts.DELETED)
        return resolver.query(
            RawContacts.CONTENT_URI,
            projection,
            "${RawContacts.SOURCE_ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ?",
            arrayOf(sourceId, accountType, accountName),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else SystemRawContact(
                rawContactId = cursor.getLong(0),
                sourceId = cursor.getString(1),
                version = cursor.getInt(2),
                dirty = cursor.getInt(3) != 0,
                deleted = cursor.getInt(4) != 0,
                snapshot = loadSnapshot(cursor.getLong(0)),
            )
        }
    }

    override fun ackDirtyWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        expectedSourceId: String?,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        // P2：断言同时校验摄入时观测到的旧 SOURCE_ID（区分原值为 NULL 与已绑定值）
        val (sourcePred, sourceArgs) = if (expectedSourceId == null) {
            "${RawContacts.SOURCE_ID} IS NULL" to emptyArray()
        } else {
            "${RawContacts.SOURCE_ID} = ?" to arrayOf(expectedSourceId)
        }
        val ops = arrayListOf(
            ContentProviderOperation.newAssertQuery(rawUri)
                .withSelection(
                    "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.VERSION} = ? AND $sourcePred",
                    arrayOf(rawContactId.toString(), accountType, accountName, expectedVersion.toString(), *sourceArgs),
                )
                .withExpectedCount(1)
                .build(),
            ContentProviderOperation.newUpdate(rawUri)
                .withSelection("${RawContacts._ID} = ?", arrayOf(rawContactId.toString()))
                .withValue(RawContacts.SOURCE_ID, sourceId)
                .withValue(RawContacts.DIRTY, 0)
                .build(),
        )
        return executeAssertBatch(ops, accountType, accountName, rawContactId, expectedVersion)
    }

    override fun ackDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult = mirrorDeleteWithVersionAssert(accountType, accountName, rawContactId, sourceId, expectedVersion)

    override fun mirrorCreateIfSourceIdAbsent(
        accountType: String,
        accountName: String,
        sourceId: String,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val dataUri = syncAdapterUri(Data.CONTENT_URI, accountType, accountName)
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newAssertQuery(rawUri)
            .withSelection(
                "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ?",
                arrayOf(accountType, accountName, sourceId),
            )
            .withExpectedCount(0)
            .build()
        val rawInsertIndex = ops.size
        ops += ContentProviderOperation.newInsert(rawUri)
            .withValue(RawContacts.ACCOUNT_TYPE, accountType)
            .withValue(RawContacts.ACCOUNT_NAME, accountName)
            .withValue(RawContacts.SOURCE_ID, sourceId)
            .withValue(RawContacts.DIRTY, 0)
            .build()
        appendSnapshotDataInserts(ops, dataUri, rawInsertIndex, rawContactId = null, snapshot = snapshot)
        return try {
            val results = resolver.applyBatch(ContactsContract.AUTHORITY, ops)
            val insertedUri = results.getOrNull(rawInsertIndex)?.uri ?: return SystemBatchResult.UnknownFailure("缺少插入 URI")
            val newId = ContentUris.parseId(insertedUri)
            val newVer = getRawContactById(accountType, accountName, newId)?.version ?: 1
            SystemBatchResult.Success(newId, newVer)
        } catch (e: OperationApplicationException) {
            SystemBatchResult.AssertionFailed(e.message ?: "SOURCE_ID 已存在")
        } catch (e: RemoteException) {
            SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
        }
    }

    override fun mirrorUpdateWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
        snapshot: SystemContactSnapshot,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val dataUri = syncAdapterUri(Data.CONTENT_URI, accountType, accountName)
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newAssertQuery(rawUri)
            .withSelection(
                "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ? AND ${RawContacts.VERSION} = ?",
                arrayOf(rawContactId.toString(), accountType, accountName, sourceId, expectedVersion.toString()),
            )
            .withExpectedCount(1)
            .build()
        ops += ContentProviderOperation.newDelete(dataUri)
            .withSelection(
                "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} IN (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    rawContactId.toString(),
                    StructuredName.CONTENT_ITEM_TYPE,
                    Phone.CONTENT_ITEM_TYPE,
                    Email.CONTENT_ITEM_TYPE,
                    Organization.CONTENT_ITEM_TYPE,
                    StructuredPostal.CONTENT_ITEM_TYPE,
                    Note.CONTENT_ITEM_TYPE,
                ),
            )
            .build()
        appendSnapshotDataInserts(ops, dataUri, rawInsertIndex = null, rawContactId = rawContactId, snapshot = snapshot)
        return executeAssertBatch(ops, accountType, accountName, rawContactId, expectedVersion)
    }

    override fun mirrorDeleteWithVersionAssert(
        accountType: String,
        accountName: String,
        rawContactId: Long,
        sourceId: String,
        expectedVersion: Int,
    ): SystemBatchResult {
        val rawUri = syncAdapterUri(RawContacts.CONTENT_URI, accountType, accountName)
        val ops = arrayListOf(
            ContentProviderOperation.newAssertQuery(rawUri)
                .withSelection(
                    "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.SOURCE_ID} = ? AND ${RawContacts.VERSION} = ?",
                    arrayOf(rawContactId.toString(), accountType, accountName, sourceId, expectedVersion.toString()),
                )
                .withExpectedCount(1)
                .build(),
            ContentProviderOperation.newDelete(rawUri)
                .withSelection("${RawContacts._ID} = ?", arrayOf(rawContactId.toString()))
                .build(),
        )
        return try {
            resolver.applyBatch(ContactsContract.AUTHORITY, ops)
            SystemBatchResult.Success(rawContactId, expectedVersion + 1)
        } catch (e: OperationApplicationException) {
            SystemBatchResult.AssertionFailed(e.message ?: "删除版本断言失败")
        } catch (e: RemoteException) {
            SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
        }
    }

    private fun executeAssertBatch(
        ops: ArrayList<ContentProviderOperation>,
        accountType: String,
        accountName: String,
        rawContactId: Long,
        expectedVersion: Int,
    ): SystemBatchResult = try {
        resolver.applyBatch(ContactsContract.AUTHORITY, ops)
        val newVer = getRawContactById(accountType, accountName, rawContactId)?.version ?: (expectedVersion + 1)
        SystemBatchResult.Success(rawContactId, newVer)
    } catch (e: OperationApplicationException) {
        SystemBatchResult.AssertionFailed(e.message ?: "VERSION 断言失败")
    } catch (e: RemoteException) {
        SystemBatchResult.UnknownFailure(e.message ?: "ContactsProvider 异常")
    }

    private fun appendSnapshotDataInserts(
        ops: ArrayList<ContentProviderOperation>,
        dataUri: Uri,
        rawInsertIndex: Int?,
        rawContactId: Long?,
        snapshot: SystemContactSnapshot,
    ) {
        fun newDataInsert(mime: String): ContentProviderOperation.Builder {
            val builder = ContentProviderOperation.newInsert(dataUri).withValue(Data.MIMETYPE, mime)
            return if (rawInsertIndex != null) {
                builder.withValueBackReference(Data.RAW_CONTACT_ID, rawInsertIndex)
            } else {
                builder.withValue(Data.RAW_CONTACT_ID, rawContactId)
            }
        }
        ops += newDataInsert(StructuredName.CONTENT_ITEM_TYPE)
            .withValue(StructuredName.DISPLAY_NAME, snapshot.displayName)
            .withValue(StructuredName.FAMILY_NAME, snapshot.familyName)
            .withValue(StructuredName.GIVEN_NAME, snapshot.givenName)
            .withValue(StructuredName.MIDDLE_NAME, snapshot.additionalName)
            .withValue(StructuredName.PREFIX, snapshot.prefix)
            .withValue(StructuredName.SUFFIX, snapshot.suffix)
            .build()
        for (phone in snapshot.phones) {
            ops += newDataInsert(Phone.CONTENT_ITEM_TYPE)
                .withValue(Phone.NUMBER, phone.value)
                .withValue(Phone.TYPE, phoneTypeToAndroid(phone.types))
                .withValue(Phone.LABEL, phone.label)
                .build()
        }
        for (email in snapshot.emails) {
            ops += newDataInsert(Email.CONTENT_ITEM_TYPE)
                .withValue(Email.ADDRESS, email.value)
                .withValue(Email.TYPE, emailTypeToAndroid(email.types))
                .withValue(Email.LABEL, email.label)
                .build()
        }
        if (!snapshot.org.isNullOrBlank() || !snapshot.title.isNullOrBlank()) {
            ops += newDataInsert(Organization.CONTENT_ITEM_TYPE)
                .withValue(Organization.COMPANY, snapshot.org)
                .withValue(Organization.TITLE, snapshot.title)
                .build()
        }
        for (addr in snapshot.addresses) {
            ops += newDataInsert(StructuredPostal.CONTENT_ITEM_TYPE)
                .withValue(StructuredPostal.POBOX, addr.poBox)
                .withValue(StructuredPostal.STREET, addr.street)
                .withValue(StructuredPostal.CITY, addr.locality)
                .withValue(StructuredPostal.REGION, addr.region)
                .withValue(StructuredPostal.POSTCODE, addr.postalCode)
                .withValue(StructuredPostal.COUNTRY, addr.country)
                .build()
        }
        if (!snapshot.note.isNullOrBlank()) {
            ops += newDataInsert(Note.CONTENT_ITEM_TYPE)
                .withValue(Note.NOTE, snapshot.note)
                .build()
        }
    }

    private fun loadSnapshot(rawContactId: Long): SystemContactSnapshot {
        var displayName = ""
        var family: String? = null
        var given: String? = null
        var additional: String? = null
        var prefix: String? = null
        var suffix: String? = null
        val phones = mutableListOf<SnapshotLabeledItem>()
        val emails = mutableListOf<SnapshotLabeledItem>()
        val addresses = mutableListOf<SnapshotAddressItem>()
        var org: String? = null
        var title: String? = null
        var note: String? = null

        resolver.query(
            Data.CONTENT_URI,
            arrayOf(Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4, Data.DATA5, Data.DATA6, Data.DATA7, Data.DATA8, Data.DATA9, Data.DATA10),
            "${Data.RAW_CONTACT_ID} = ?",
            arrayOf(rawContactId.toString()),
            Data._ID,
        )?.use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    StructuredName.CONTENT_ITEM_TYPE -> {
                        displayName = c.getString(1).orEmpty()
                        given = c.getString(2)
                        family = c.getString(3)
                        prefix = c.getString(4)
                        additional = c.getString(5)
                        suffix = c.getString(6)
                    }
                    Phone.CONTENT_ITEM_TYPE -> {
                        val number = c.getString(1).orEmpty()
                        if (number.isNotBlank()) {
                            phones += SnapshotLabeledItem(
                                types = androidPhoneTypeToVcard(c.getInt(2)),
                                label = c.getString(3),
                                value = number,
                            )
                        }
                    }
                    Email.CONTENT_ITEM_TYPE -> {
                        val addr = c.getString(1).orEmpty()
                        if (addr.isNotBlank()) {
                            emails += SnapshotLabeledItem(
                                types = androidEmailTypeToVcard(c.getInt(2)),
                                label = c.getString(3),
                                value = addr,
                            )
                        }
                    }
                    Organization.CONTENT_ITEM_TYPE -> {
                        org = c.getString(1)
                        title = c.getString(4)
                    }
                    StructuredPostal.CONTENT_ITEM_TYPE -> {
                        addresses += SnapshotAddressItem(
                            street = c.getString(4).orEmpty(),
                            poBox = c.getString(5).orEmpty(),
                            locality = c.getString(7).orEmpty(),
                            region = c.getString(8).orEmpty(),
                            postalCode = c.getString(9).orEmpty(),
                            country = c.getString(10).orEmpty(),
                        )
                    }
                    Note.CONTENT_ITEM_TYPE -> note = c.getString(1)
                }
            }
        }
        return SystemContactSnapshot(
            displayName = displayName,
            familyName = family,
            givenName = given,
            additionalName = additional,
            prefix = prefix,
            suffix = suffix,
            phones = phones,
            emails = emails,
            addresses = addresses,
            org = org,
            title = title,
            note = note,
        )
    }

    private fun phoneTypeToAndroid(types: List<String>): Int {
        val upper = types.map { it.uppercase() }.toSet()
        return when {
            "CELL" in upper -> Phone.TYPE_MOBILE
            "WORK" in upper -> Phone.TYPE_WORK
            "HOME" in upper -> Phone.TYPE_HOME
            "FAX" in upper -> Phone.TYPE_FAX_WORK
            else -> Phone.TYPE_OTHER
        }
    }

    private fun androidPhoneTypeToVcard(type: Int): List<String> = when (type) {
        Phone.TYPE_MOBILE -> listOf("CELL")
        Phone.TYPE_WORK -> listOf("WORK")
        Phone.TYPE_HOME -> listOf("HOME")
        Phone.TYPE_FAX_WORK -> listOf("WORK", "FAX")
        else -> emptyList()
    }

    private fun emailTypeToAndroid(types: List<String>): Int {
        val upper = types.map { it.uppercase() }.toSet()
        return when {
            "WORK" in upper -> Email.TYPE_WORK
            "HOME" in upper -> Email.TYPE_HOME
            else -> Email.TYPE_OTHER
        }
    }

    private fun androidEmailTypeToVcard(type: Int): List<String> = when (type) {
        Email.TYPE_WORK -> listOf("WORK")
        Email.TYPE_HOME -> listOf("HOME")
        else -> emptyList()
    }
}
