package cn.vectory.calwidget.data.sync

import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalendarCollectionClient
import cn.vectory.calwidget.core.caldav.DavResponse
import cn.vectory.calwidget.core.sync.CalDavCredentials
import cn.vectory.calwidget.data.credential.CredentialStore

/**
 * 按当前保存的账户凭据路由的 [CalDavClient]：每次调用都读取最新凭据（用户修改服务器/密码后无需重建依赖图），
 * 凭据未变化时复用底层客户端实例。未配置账户时抛出 [IllegalStateException]。
 *
 * 同时实现 [CalendarCollectionClient]：集合写请求原样转发到账户绑定实例（生产环境为 OkHttpCalDavClient）；
 * 若工厂给出的客户端不支持集合协议，4 个集合方法抛出 [IllegalStateException] 而不是静默退化。
 */
class RoutingCalDavClient(
    private val store: CredentialStore,
    private val factory: (CalDavCredentials) -> CalDavClient,
) : CalendarCollectionClient {
    @Volatile private var cached: Pair<CalDavCredentials, CalDavClient>? = null

    override val serverUrl: String get() = credentials().serverUrl

    fun credentials(): CalDavCredentials =
        store.get()?.toCalDav() ?: throw IllegalStateException("尚未配置 CalDAV 账户")

    private fun delegate(): CalDavClient {
        val creds = credentials()
        cached?.let { (c, client) -> if (c == creds) return client }
        return factory(creds).also { cached = creds to it }
    }

    private fun collectionDelegate(): CalendarCollectionClient {
        val client = delegate()
        return client as? CalendarCollectionClient
            ?: throw IllegalStateException("当前 CalDAV 客户端不支持集合协议：${client::class.qualifiedName}")
    }

    override suspend fun options(url: String): DavResponse = delegate().options(url)
    override suspend fun propfind(url: String, depth: Int, body: String?): DavResponse = delegate().propfind(url, depth, body)
    override suspend fun report(url: String, body: String, depth: Int): DavResponse = delegate().report(url, body, depth)
    override suspend fun get(url: String): DavResponse = delegate().get(url)
    override suspend fun put(url: String, body: String, contentType: String, ifMatchEtag: String?, ifNoneMatchAny: Boolean): DavResponse =
        delegate().put(url, body, contentType, ifMatchEtag, ifNoneMatchAny)
    override suspend fun delete(url: String, ifMatchEtag: String?): DavResponse = delegate().delete(url, ifMatchEtag)

    override suspend fun mkcalendar(url: String, body: String): DavResponse = collectionDelegate().mkcalendar(url, body)
    override suspend fun mkcol(url: String, body: String): DavResponse = collectionDelegate().mkcol(url, body)
    override suspend fun proppatch(url: String, body: String, ifMatchEtag: String?): DavResponse =
        collectionDelegate().proppatch(url, body, ifMatchEtag)
    override suspend fun deleteCollection(url: String, ifMatchEtag: String?): DavResponse = collectionDelegate().deleteCollection(url, ifMatchEtag)
}
