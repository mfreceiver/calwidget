package cn.vectory.calwidget.syncadapter

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import android.content.SyncStatusObserver
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import cn.vectory.calwidget.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 通讯录「系统接管」的 7 项状态快照（docs/DESIGN.md §13.6.2）。前两项来自应用设置，后五项是系统侧实测值。
 */
data class ContactsSystemSyncStatus(
    /** 应用设置：通讯录服务器同步（CardDAV）是否开启；系统同步依赖它。 */
    val serverSyncEnabled: Boolean,
    /** 应用设置：用户是否请求「同步到系统通讯录」。 */
    val systemSyncRequested: Boolean,
    /** 本应用账户类型（`@string/account_type`）下是否已存在系统账户。 */
    val accountExists: Boolean,
    /** 三态：`1` = 可同步，`0` = 不可同步，`-1` = 未知（账户不存在或系统尚未初始化）。 */
    val isSyncable: Int,
    /** 系统侧该账户对 `com.android.contacts` 的自动同步开关位。 */
    val systemSyncAuto: Boolean,
    /** `READ_CONTACTS` 与 `WRITE_CONTACTS` 运行时权限均已授予。 */
    val runtimePermissionGranted: Boolean,
    /** 系统全局「自动同步数据」总开关。 */
    val masterSyncAuto: Boolean,
) {
    /** 系统同步当前是否真正生效（不含总开关与自动同步位：二者关闭时手动同步仍可进行）。 */
    val isEffectivelyActive: Boolean
        get() = serverSyncEnabled && systemSyncRequested && accountExists && isSyncable == 1 && runtimePermissionGranted

    /**
     * 请求状态与系统侧账户 / 同步开关位不一致，需要再对账一次（[SyncToggleCoordinator.refresh]）：
     * 请求「开」却账户缺失、不可同步或自动同步位未置；或请求「关」却仍有系统同步未停用。
     * 运行时权限与系统总开关不在此列——它们各有独立字段，且不是对账能解决的（由 UI 按需提示）。
     */
    val needsReconcileHint: Boolean
        get() = if (serverSyncEnabled && systemSyncRequested) {
            !accountExists || isSyncable != 1 || !systemSyncAuto
        } else {
            accountExists && (isSyncable == 1 || systemSyncAuto)
        }
}

/**
 * 通讯录系统接管的「对账」协调器（docs/DESIGN.md §13.6）：把应用设置（服务器同步开关、用户请求）与系统侧的
 * 账户 / 同步开关位 / 权限 / 总开关对齐，并产出 [ContactsSystemSyncStatus] 供 UI 展示。
 *
 * 纪律：只操作 AccountManager 账户条目与 `ContentResolver` 的同步开关位，绝不读写 `ContactsContract` 数据
 * （那是 `ContactsSyncAdapterService` 的事）；绝不弹窗、绝不申请运行时权限（权限提示由 UI 按需发起）；
 * 绝不生成远端 DELETE（移除账户只删本地账户条目）。
 */
class SyncToggleCoordinator(context: Context) {

    // 只持有 applicationContext：协调器可能被 Application 级单例长期持有
    private val context: Context = context.applicationContext
    private val accountType: String = this.context.getString(R.string.account_type)
    private val accountManager: AccountManager = AccountManager.get(this.context)

    private val _status = MutableStateFlow(UNKNOWN_STATUS)

    /** 最近一次 [refresh] 的快照；未 refresh 前全为「关闭 / 未知」。 */
    val status: StateFlow<ContactsSystemSyncStatus> = _status.asStateFlow()

    /**
     * 读取系统侧五项实测值并与应用设置合成快照。
     * 联动：若服务器同步已关而账户仍在，确保系统同步被停用（清自动同步位 + 置不可同步），只改开关位、不动通讯录数据。
     * 须在 [ensureAccount] / [setContactsSystemSyncEnabled] 之后调用以拿到最新状态。
     */
    fun refresh(
        serverSyncEnabled: Boolean,
        systemSyncRequested: Boolean,
        expectedAccountName: String? = null,
    ): ContactsSystemSyncStatus {
        val account = if (expectedAccountName != null) findAccount(expectedAccountName) else primaryAccount()
        if (!serverSyncEnabled && account != null) {
            ContentResolver.setSyncAutomatically(account, AUTHORITY, false)
            ContentResolver.setIsSyncable(account, AUTHORITY, IS_SYNCABLE_NO)
        }
        val snapshot = ContactsSystemSyncStatus(
            serverSyncEnabled = serverSyncEnabled,
            systemSyncRequested = systemSyncRequested,
            accountExists = account != null,
            isSyncable = if (account != null) ContentResolver.getIsSyncable(account, AUTHORITY) else IS_SYNCABLE_UNKNOWN,
            systemSyncAuto = account != null && ContentResolver.getSyncAutomatically(account, AUTHORITY),
            runtimePermissionGranted = hasContactsRuntimePermission(),
            masterSyncAuto = ContentResolver.getMasterSyncAutomatically(),
        )
        _status.value = snapshot
        return snapshot
    }

    /**
     * 监听系统同步状态（设置位 / 进行中 / 待处理任一变化即回调 [onChanged]），回调发生在注册线程的 Looper 上，
     * 因此须在带 Looper 的线程（通常为主线程）调用。返回系统监听句柄，交由 [unregisterObserver] 注销。
     */
    fun registerObserver(onChanged: () -> Unit): Any? =
        ContentResolver.addStatusChangeListener(SYNC_OBSERVER_MASK, SyncStatusObserver { onChanged() })

    /** 注销 [registerObserver] 返回的句柄；传 null 无事发生。 */
    fun unregisterObserver(handle: Any?) {
        if (handle != null) ContentResolver.removeStatusChangeListener(handle)
    }

    /** 本应用账户类型下是否已存在名为 [accountName] 的账户。 */
    fun hasAccount(accountName: String): Boolean = findAccount(accountName) != null

    /** 列出本应用账户类型下所有系统账户名（用于清理切换用户名后的旧账户）。 */
    fun listAccountNames(): List<String> = accountManager.getAccountsByType(accountType).map { it.name }

    /** 读取写入在账户 `UserData` 中的实例代次（非秘密整数）；账户不存在或未写入时返回 `null`。 */
    fun getAccountInstanceGeneration(accountName: String): Int? {
        val account = findAccount(accountName) ?: return null
        return accountManager.getUserData(account, USER_DATA_GEN_KEY)?.toIntOrNull()
    }

    /** 将非秘密实例代次写入账户 `UserData`，用于在冷启动与外部删除重建后精确判别账户身份。 */
    fun setAccountInstanceGeneration(accountName: String, generation: Int): Boolean {
        val account = findAccount(accountName) ?: return false
        accountManager.setUserData(account, USER_DATA_GEN_KEY, generation.toString())
        return true
    }

    /**
     * 确保本应用账户类型下存在名为 [accountName] 的本地账户（幂等）。密码固定为 null、userdata 初始为空：
     * 凭据只在 EncryptedSharedPreferences。不申请任何权限。
     * @return 账户已存在或创建成功。
     */
    fun ensureAccount(accountName: String): Boolean {
        if (accountName.isBlank()) return false
        if (findAccount(accountName) != null) return true
        return accountManager.addAccountExplicitly(Account(accountName, accountType), null, null)
    }

    /**
     * 仅移除本应用账户类型（`@string/account_type`）下名为 [accountName] 的本地账户；账户不存在返回 false。
     * 只删 AccountManager 条目（系统随之清掉该账户的同步状态与本地镜像行），绝不生成远端 DELETE。
     */
    fun removeAccountIfPresent(accountName: String): Boolean {
        val account = findAccount(accountName) ?: return false
        return accountManager.removeAccountExplicitly(account)
    }

    /**
     * 置位 / 清除系统侧「可同步」与「自动同步」两个开关；账户不存在返回 false 且不做任何事。不触碰通讯录数据。
     * 开关位变化会触发 [registerObserver] 的回调，调用方应随后 [refresh]。
     */
    fun setContactsSystemSyncEnabled(accountName: String, enabled: Boolean): Boolean {
        val account = findAccount(accountName) ?: return false
        ContentResolver.setIsSyncable(account, AUTHORITY, if (enabled) IS_SYNCABLE_YES else IS_SYNCABLE_NO)
        ContentResolver.setSyncAutomatically(account, AUTHORITY, enabled)
        return true
    }

    /** 请求一次手动（加急）通讯录同步；账户不存在时静默忽略。不弹窗、不申请权限。 */
    fun requestManualContactsSync(accountName: String) {
        val account = findAccount(accountName) ?: return
        val extras = Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
        }
        ContentResolver.requestSync(account, AUTHORITY, extras)
    }

    /** 单账户设计：本应用账户类型下的唯一账户；不存在时为 null。 */
    private fun primaryAccount(): Account? = accountManager.getAccountsByType(accountType).firstOrNull()

    private fun findAccount(accountName: String): Account? =
        accountManager.getAccountsByType(accountType).firstOrNull { it.name == accountName }

    private fun hasContactsRuntimePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** 与 `syncadapter_contacts.xml` 的 `contentAuthority` 一致。 */
        const val AUTHORITY: String = ContactsContract.AUTHORITY

        /** 持久化在 `AccountManager` `UserData` 中的账户实例代次键（仅存整数，不含任何凭据）。 */
        const val USER_DATA_GEN_KEY: String = "calw_gen"

        private const val IS_SYNCABLE_YES = 1
        private const val IS_SYNCABLE_NO = 0
        private const val IS_SYNCABLE_UNKNOWN = -1

        private val SYNC_OBSERVER_MASK =
            ContentResolver.SYNC_OBSERVER_TYPE_SETTINGS or ContentResolver.SYNC_OBSERVER_TYPE_ACTIVE or ContentResolver.SYNC_OBSERVER_TYPE_PENDING

        private val UNKNOWN_STATUS = ContactsSystemSyncStatus(
            serverSyncEnabled = false,
            systemSyncRequested = false,
            accountExists = false,
            isSyncable = IS_SYNCABLE_UNKNOWN,
            systemSyncAuto = false,
            runtimePermissionGranted = false,
            masterSyncAuto = false,
        )
    }
}

/**
 * 纯决策辅助：根据持久化在 `AccountManager` 中的实例代次（`calw_gen`）判定是否需要递增 `account_generation`
 * 并清理旧代次本地映射。完全不依赖内存缓存，避免冷启动误清映射或外部删除重建漏增代次。
 */
internal object ContactsAccountReconciler {
    fun shouldBumpGeneration(
        hadExactAccount: Boolean,
        removedStaleAccount: Boolean,
        boundInstanceGeneration: Int?,
        currentDbGeneration: Int,
        hasExistingMappings: Boolean,
    ): Boolean = removedStaleAccount || when {
        !hadExactAccount -> hasExistingMappings
        boundInstanceGeneration == null -> hasExistingMappings
        boundInstanceGeneration != currentDbGeneration -> true
        else -> false
    }
}
