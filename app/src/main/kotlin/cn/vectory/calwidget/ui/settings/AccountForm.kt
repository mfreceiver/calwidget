package cn.vectory.calwidget.ui.settings

import java.security.MessageDigest

/**
 * 账户表单的纯逻辑：去空白、完整性校验，以及「测试结果属于哪组凭据」的指纹。
 * 指纹是 SHA-256，不含明文凭据，可安全地放进 UI 状态 / 日志。
 */
data class AccountForm(val serverUrl: String = "", val username: String = "", val password: String = "") {

    /** 服务器地址与用户名去空白；密码原样保留（与 [cn.vectory.calwidget.data.credential.StoredCredentials.toCalDav] 一致）。 */
    val trimmed: AccountForm get() = AccountForm(serverUrl.trim(), username.trim(), password)

    /** 三项均非空白（密码不去空白，但纯空白视为未填写）。 */
    val isComplete: Boolean
        get() {
            val t = trimmed
            return t.serverUrl.isNotBlank() && t.username.isNotBlank() && t.password.isNotBlank()
        }

    /** 当前（去空白后）凭据的指纹。 */
    val fingerprint: String get() = fingerprint(serverUrl, username, password)

    /** 当前凭据是否就是 [verified] 指纹所代表的那组（即测试成功时的凭据）。 */
    fun isVerified(verified: String?): Boolean = verified != null && isComplete && fingerprint == verified

    companion object {
        /** 服务器地址与用户名去空白后参与摘要；密码原样。 */
        fun fingerprint(serverUrl: String, username: String, password: String): String {
            val input = "${serverUrl.trim()}\n${username.trim()}\n$password"
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        }
    }
}
