package cn.vectory.calwidget.ui.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.vectory.calwidget.core.domain.ContactThreeWayMerger
import cn.vectory.calwidget.core.domain.SystemContactSnapshot
import cn.vectory.calwidget.core.storage.ContactRecord
import cn.vectory.calwidget.core.storage.ContactRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SystemContactLinkRepository
import cn.vectory.calwidget.core.sync.SyncCategory
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.SyncSource
import cn.vectory.calwidget.core.vcard.ParsedVcard
import cn.vectory.calwidget.core.vcard.VcardEditor
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.syncadapter.ContactConflictResolveResult
import cn.vectory.calwidget.syncadapter.ContactsConflictResolver
import cn.vectory.calwidget.syncadapter.ContactsSyncAdapterRuntime
import cn.vectory.calwidget.syncadapter.SystemContactsBridge
import cn.vectory.calwidget.syncadapter.ContactConflictChoice

/** 冲突中心中的一个联系人冲突条目：本地版本与另一侧（服务器 / 系统联系人）版本的摘要。 */
data class ContactConflictItem(
    val id: String,
    val displayName: String,
    val localSummary: String,
    val remoteLabel: String,
    /** 另一侧版本摘要；[remoteDeleted] 为 `true` 时为 `null`。 */
    val remoteSummary: String?,
    val remoteDeleted: Boolean,
    /** `sync_status` 为 CONFLICT / ERROR（服务器分叉）；否则为系统通讯录分叉。 */
    val serverConflict: Boolean,
    /** 是否存在可采用的另一侧版本（ERROR 且无服务器快照时只能重试本地）。 */
    val remoteAvailable: Boolean,
) {
    val keepLocalLabel: String
        get() = when {
            !serverConflict -> "保留 App 版本"
            remoteDeleted -> "保留本地并重新上传"
            else -> "保留本地，覆盖服务器"
        }
    val keepRemoteLabel: String
        get() = when {
            !serverConflict -> "采用系统联系人版本"
            remoteDeleted -> "删除本地联系人"
            else -> "采用服务器版本"
        }
}

/**
 * 从存储读取全部待人工消解的联系人冲突（服务器分叉 + 系统分叉）。
 *
 * 系统分叉的「系统联系人版本」= 对齐基线 vCard 应用系统端快照；缺少映射或快照损坏时退化为仅服务器语义。
 */
internal fun loadContactConflictItems(
    contacts: ContactRepository,
    links: SystemContactLinkRepository?,
): List<ContactConflictItem> {
    val result = ArrayList<ContactConflictItem>()
    for (record in contacts.listConflicted()) {
        val item = record.toConflictItem(links) ?: continue
        result += item
    }
    return result.sortedWith(compareBy({ it.displayName }, { it.id }))
}

/** 把一条冲突记录投影为冲突条目；非冲突或服务器快照损坏时返回 `null`。 */
internal fun ContactRecord.toConflictItem(links: SystemContactLinkRepository?): ContactConflictItem? {
    val serverConflict = syncStatus == ResourceSyncStatus.CONFLICT || syncStatus == ResourceSyncStatus.ERROR
    val systemConflict = systemConflictSnapshotJson?.let(SystemContactSnapshot::fromJson)
    if (!serverConflict && systemConflict == null) return null
    val remoteVcard = when {
        serverConflict -> conflictRemoteVcard
        links != null && systemConflict != null -> links.getByContactId(id)
            ?.let { ContactThreeWayMerger.applySnapshotToVcard(it.lastAlignedVcardData, systemConflict, SystemContactsBridge.formatIsoUtcRev(updatedAtMs)) }
        else -> null
    }
    val remoteAvailable = serverConflict && (conflictRemoteDeleted || !conflictRemoteVcard.isNullOrBlank())
    return ContactConflictItem(
        id = id,
        displayName = displayName.ifBlank { "（无姓名）" },
        localSummary = describeContactSide(VcardEditor.parse(vcardData)),
        remoteLabel = if (serverConflict) "服务器版本" else "系统联系人版本",
        remoteSummary = if (conflictRemoteDeleted && serverConflict) null else remoteVcard?.let { describeContactSide(VcardEditor.parse(it)) },
        remoteDeleted = serverConflict && conflictRemoteDeleted,
        serverConflict = serverConflict,
        remoteAvailable = remoteAvailable || (!serverConflict && remoteVcard != null),
    )
}

/** 单侧版本摘要：公司 · 职位 / 电话 / 邮箱，仅用于人工对比。 */
internal fun describeContactSide(parsed: ParsedVcard): String {
    val lines = ArrayList<String>()
    listOfNotNull(parsed.org?.takeIf(String::isNotBlank), parsed.title?.takeIf(String::isNotBlank))
        .takeIf { it.isNotEmpty() }
        ?.let { lines += it.joinToString(" · ") }
    parsed.phones.forEach { lines += "电话 ${it.value}" }
    parsed.emails.forEach { lines += "邮箱 ${it.value}" }
    parsed.note?.takeIf(String::isNotBlank)?.let { lines += "备注 $it" }
    return lines.joinToString("\n").ifBlank { "（无电话、邮箱等信息）" }
}

/** 联系人冲突人工消解用例：交由同步运行器在排他锁内执行，并随后请求一次通讯录同步。 */
internal class ContactConflictUseCase(
    private val credentialStore: CredentialStore,
    private val syncCoordinator: SyncCoordinator,
) {
    /** @return `null` 表示成功；否则为可直接展示的失败原因。 */
    suspend fun resolve(contactId: String, choice: ContactConflictChoice): String? {
        val resolver: ContactsConflictResolver = ContactsSyncAdapterRuntime.conflictResolver
            ?: return "同步运行器未就绪，请重启应用后重试"
        return when (val result = resolver.resolveConflict(contactId, choice)) {
            ContactConflictResolveResult.Resolved -> {
                credentialStore.get()?.let { creds ->
                    // 仅服务器同步：主引擎推送消解后的本地版本
                    syncCoordinator.requestSync(
                        credentials = creds.toCalDav(),
                        source = SyncSource.LOCAL_CHANGE,
                        categories = setOf(SyncCategory.CONTACTS),
                    )
                    // 系统接管开启时通讯录由系统 SyncAdapter 独占同步（主引擎会裁掉该类别），必须经桥接侧入口加急请求
                    ContactsSyncAdapterRuntime.syncRequester?.invoke(creds.username)
                }
                null
            }
            is ContactConflictResolveResult.Failed -> result.reason
        }
    }
}

/** 联系人冲突消解底部抽屉：逐项对比本地与另一侧版本，提供「保留本地 / 采用另一侧」二选一。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContactConflictSheet(
    items: List<ContactConflictItem>,
    busy: Boolean,
    onResolve: (ContactConflictItem, keepLocal: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = if (items.size == 1) "联系人冲突" else "联系人冲突（${items.size} 项）",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "本地修改与另一侧版本无法自动合并，请为每个联系人选择保留哪一版本。另一侧未被保留的内容将被覆盖。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider()
                ContactConflictRow(item = item, busy = busy, onResolve = onResolve)
            }
        }
    }
}

@Composable
private fun ContactConflictRow(
    item: ContactConflictItem,
    busy: Boolean,
    onResolve: (ContactConflictItem, Boolean) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = item.displayName,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        ConflictSideColumn(label = "本地版本", summary = item.localSummary, highlight = false)
        ConflictSideColumn(
            label = item.remoteLabel,
            summary = if (item.remoteDeleted) "另一侧已删除此联系人" else item.remoteSummary ?: "（无法读取该版本）",
            highlight = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                onClick = { onResolve(item, true) },
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) { Text(item.keepLocalLabel, maxLines = 2) }
            if (item.remoteAvailable) {
                TextButton(
                    onClick = { onResolve(item, false) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) { Text(item.keepRemoteLabel, maxLines = 2) }
            }
        }
    }
}

@Composable
private fun ConflictSideColumn(label: String, summary: String, highlight: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
