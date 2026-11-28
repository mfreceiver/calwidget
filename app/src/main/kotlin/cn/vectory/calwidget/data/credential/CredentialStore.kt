package cn.vectory.calwidget.data.credential

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.MasterKey
import cn.vectory.calwidget.core.sync.CalDavCredentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun safeServerUrl(url: String): String? =
    url.trim().toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()

/** 设备本地保存的 CalDAV 账号凭据。密码仅存在于加密存储中。 */
data class StoredCredentials(
    val serverUrl: String,
    val username: String,
    val password: String,
) {
    fun toCalDav(): CalDavCredentials = CalDavCredentials(serverUrl = serverUrl.trim(), username = username, password = password)
}

/**
 * CalDAV 凭据存储：`EncryptedSharedPreferences`（Android Keystore 主密钥，AES256-GCM）。
 * 密码绝不写入 SQLite / DataStore / 日志 / 备份（manifest 已 `allowBackup=false`，并排除该文件）。
 */
interface CredentialStore {
    fun get(): StoredCredentials?
    fun save(credentials: StoredCredentials)
    fun clear()
    val isAvailable: Boolean get() = get() != null
}

class EncryptedCredentialStore(context: Context) : CredentialStore {
    // 仅持有 applicationContext（Keystore / 加密偏好文件均与应用生命周期一致）
    private val context: Context = context.applicationContext
    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun get(): StoredCredentials? {
        val p = prefs
        val url = p.getString(KEY_URL, null)?.let(::safeServerUrl) ?: return null
        val user = p.getString(KEY_USER, null) ?: return null
        val pass = p.getString(KEY_PASS, null) ?: return null
        return StoredCredentials(serverUrl = url, username = user, password = pass)
    }

    override fun save(credentials: StoredCredentials) {
        prefs.edit {
            putString(KEY_URL, requireNotNull(safeServerUrl(credentials.serverUrl)))
            putString(KEY_USER, credentials.username.trim())
            putString(KEY_PASS, credentials.password)
        }
    }

    override fun clear() {
        prefs.edit { clear() }
    }

    private companion object {
        const val FILE_NAME = "calwidget_credentials"
        const val KEY_URL = "server_url"
        const val KEY_USER = "username"
        const val KEY_PASS = "password"
    }
}
