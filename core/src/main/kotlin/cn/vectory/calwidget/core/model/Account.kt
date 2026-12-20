package cn.vectory.calwidget.core.model

/** 单账户（v1 仅允许一个账户；行主键固定为 "default"）。凭据不入库（见 CredentialStore）。 */
data class Account(
    val id: String,
    val serverUrl: String,
    val username: String,
    val displayName: String?,
    val principalUrl: String?,
    val homeSetUrl: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val accountGeneration: Int = 1,
) {
    companion object {
        const val SINGLE_ACCOUNT_ID = "default"
    }
}
