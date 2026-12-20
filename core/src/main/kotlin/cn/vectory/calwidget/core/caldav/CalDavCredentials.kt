package cn.vectory.calwidget.core.caldav

/** 账户凭据（仅内存传递，禁止落日志）。 */
data class CalDavCredentials(
    val serverUrl: String,
    val username: String,
    val password: String,
)
