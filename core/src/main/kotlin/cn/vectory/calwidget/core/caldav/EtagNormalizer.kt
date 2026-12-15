package cn.vectory.calwidget.core.caldav

/**
 * ETag 规范化：统一解析 `"abc"`、`W/"abc"` 与无引号 `abc`。
 */
object EtagNormalizer {
    /** 去掉引号与弱校验前缀后的令牌（仅识别符合 HTTP 语法的 `W/"..."` 弱前缀，保证严格幂等）；输入为空/空白时返回 null。 */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        var t = raw.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("W/") || t.startsWith("w/")) {
            val rest = t.substring(2).trim()
            if (rest.length >= 2 && rest.startsWith("\"") && rest.endsWith("\"")) t = rest
        }
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length - 1)
        return t.ifEmpty { null }
    }

    /** 是否为弱 ETag（仅识别 `W/"..."` 形式，避免把强不透明值 `"W/W/"` 误判为弱）。 */
    fun isWeak(raw: String?): Boolean {
        val t = raw?.trim() ?: return false
        if (!t.startsWith("W/") && !t.startsWith("w/")) return false
        val rest = t.substring(2).trim()
        return rest.length >= 2 && rest.startsWith("\"") && rest.endsWith("\"")
    }

    /**
     * 落库形式：弱校验（`W/"…"`）保留原文，其余与 [normalize] 相同（裸令牌）。
     * 弱 ETag 不能用于 `If-Match` 条件写入：行 / 快照上保留 `W/` 前缀后，依赖强 ETag 的授权与还原入口（如 [cn.vectory.calwidget.core.storage.EventRepository]）
     * 才能识别它；存成裸令牌会被当成强校验放行。
     */
    fun forStorage(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && isWeak(it) } ?: normalize(raw)

    /**
     * 可用于 `If-Match` 的强 ETag 令牌：弱校验（`W/"…"`）或空值返回 null。
     * 弱标签只声称「语义等价」，它的不透明值与某个强标签相同（如 REPORT 给的 `W/"e3"` 与服务器当前的 `"e3"`）不代表被核验的那份正文就是当前表示——
     * 校验强度必须保留到条件请求构造完成，拿不到与被核验正文同一次响应给出的强标签时不得条件写入。
     */
    fun strongToken(raw: String?): String? = if (raw == null || isWeak(raw)) null else normalize(raw)

    /** 两个 ETag 是否为同一个**强**版本：两侧都必须是强校验且令牌相同；任一侧为弱校验或空值即为 false。 */
    fun sameStrong(a: String?, b: String?): Boolean {
        val na = strongToken(a) ?: return false
        val nb = strongToken(b) ?: return false
        return na == nb
    }

    /** 生成 `If-Match` 头的值：按 HTTP 规范带引号的强 ETag；弱 ETag 返回 null，调用方不得因此退化为无条件请求。 */
    fun ifMatchHeader(etag: String?): String? {
        val token = strongToken(etag) ?: return null
        return "\"$token\""
    }

    /** 两个 ETag（任意书写形式）是否指向同一版本。 */
    fun same(a: String?, b: String?): Boolean {
        val na = normalize(a) ?: return false
        val nb = normalize(b) ?: return false
        return na == nb
    }
}
