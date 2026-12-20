package cn.vectory.calwidget.syncadapter

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder

/**
 * 通讯录系统接管的账户认证器服务（docs/DESIGN.md §13.6）：只为让 `com.android.contacts` SyncAdapter 有一个可挂接的
 * 本应用账户类型（`@string/account_type`）。CalDAV / CardDAV 凭据仅存 `EncryptedSharedPreferences`，
 * 绝不写入 `AccountManager` 明文密码；本服务不签发令牌、不弹登录界面、不触碰密码。
 */
class CalWidgetAccountService : Service() {

    private var authenticator: CalWidgetAuthenticator? = null

    override fun onCreate() {
        super.onCreate()
        authenticator = CalWidgetAuthenticator(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == AccountManager.ACTION_AUTHENTICATOR_INTENT) authenticator?.iBinder else null

    override fun onDestroy() {
        authenticator = null
        super.onDestroy()
    }
}

/**
 * 无凭据认证器：所有涉及凭据 / 令牌的操作都返回「不支持」的错误 Bundle，不抛异常、不返回令牌、不返回
 * `KEY_INTENT`（系统不会据此弹登录界面或发「需要登录」通知）。账户的创建 / 移除一律走应用内的
 * [SyncToggleCoordinator]，不经 `addAccount`。
 */
class CalWidgetAuthenticator(context: Context) : AbstractAccountAuthenticator(context) {

    /** 没有账户设置项；返回空 Bundle 即「无事可做」，不抛异常。 */
    override fun editProperties(response: AccountAuthenticatorResponse?, accountType: String?): Bundle = Bundle()

    /** 系统「添加账户」入口一律拒绝：账户只由应用内流程经 [SyncToggleCoordinator.ensureAccount] 创建。 */
    override fun addAccount(
        response: AccountAuthenticatorResponse?,
        accountType: String?,
        authTokenType: String?,
        requiredFeatures: Array<out String>?,
        options: Bundle?,
    ): Bundle = unsupported(IN_APP_ONLY)

    /** 凭据不在 AccountManager，无法「确认」；按标准 Bundle 返回 false，不抛异常。 */
    override fun confirmCredentials(response: AccountAuthenticatorResponse?, account: Account?, options: Bundle?): Bundle =
        Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }

    /** 本应用不使用系统账户令牌：同步鉴权失败后系统回调此方法只会得到「不支持」，不会触发任何交互。 */
    override fun getAuthToken(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?,
    ): Bundle = unsupported(NO_SYSTEM_TOKENS)

    /** 无令牌类型即无标签；null 是该钩子的标准「无」值。 */
    override fun getAuthTokenLabel(authTokenType: String?): String? = null

    /** 改密码只在应用内进行。 */
    override fun updateCredentials(
        response: AccountAuthenticatorResponse?,
        account: Account?,
        authTokenType: String?,
        options: Bundle?,
    ): Bundle = unsupported(IN_APP_ONLY)

    /** 本认证器不声明任何账户特性。 */
    override fun hasFeatures(response: AccountAuthenticatorResponse?, account: Account?, features: Array<out String>?): Bundle =
        Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }

    private fun unsupported(message: String): Bundle = Bundle().apply {
        putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
        putString(AccountManager.KEY_ERROR_MESSAGE, message)
    }

    private companion object {
        const val IN_APP_ONLY = "账户与密码请在 CalWidget 应用内管理"
        const val NO_SYSTEM_TOKENS = "CalWidget 不使用系统账户令牌"
    }
}
