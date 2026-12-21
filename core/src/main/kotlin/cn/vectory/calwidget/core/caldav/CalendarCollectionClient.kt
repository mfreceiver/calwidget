package cn.vectory.calwidget.core.caldav

/**
 * 清单管理（docs/DESIGN.md §14.4）所需的集合协议原语：在 [CalDavClient] 之上补 4 个集合写方法。
 *
 * - [mkcalendar] / [mkcol] 创建新集合（请求体为 XML，`If-None-Match: *`，不得覆盖已有资源）；[mkcol] 仅在服务器
 *   `DAV:` 头声明 `extended-mkcol` 时使用（RFC 5689）；
 * - [proppatch] 修改集合属性（如 displayname），可带 `If-Match`；
 * - [deleteCollection] 删除集合：无请求体、无 `Depth` 头。
 *
 * 实现约定（[OkHttpCalDavClient]）：集合写请求只发一次——不跟随重定向、不重试、不重放认证；HTTP 状态码原样放进 [DavResponse]，
 * 网络 / 重定向 / 协议错误分别抛 `CalDavException(kind = NETWORK / REDIRECT / PROTOCOL)`，协程取消上抛。
 */
interface CalendarCollectionClient : CalDavClient {
    suspend fun mkcalendar(url: String, body: String): DavResponse
    suspend fun mkcol(url: String, body: String): DavResponse
    suspend fun proppatch(url: String, body: String, ifMatchEtag: String? = null): DavResponse
    suspend fun deleteCollection(url: String, ifMatchEtag: String? = null): DavResponse
}

/**
 * [CollectionProbe] 对辅助探测（OPTIONS / Depth 1 列表）收到非成功状态时抛出，状态与响应头由 [response] 保留给上层决定回退；
 * 消息只有状态码，不含服务器原文。
 */
class CollectionHttpException(val response: DavResponse) : Exception("HTTP ${response.code}")
