package cn.vectory.calwidget.core.caldav

/**
 * ETag 规范化：统一解析 `"abc"`、`W/"abc"` 与无引号 `abc`。
 */
object EtagNormalizer {
    /** 去掉引号与弱校验前缀后的令牌；输入为空/空白时返回 null。 */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        var t = raw.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("W/") || t.startsWith("w/")) t = t.substring(2).trim()
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length - 1)
        return t.ifEmpty { null }
    }

    /** 是否为弱 ETag（`W/"abc"` 形式）。 */
    fun isWeak(raw: String?): Boolean {
        val t = raw?.trim() ?: return false
        return t.startsWith("W/") || t.startsWith("w/")
    }

    /** 生成 `If-Match` 头的值：按 HTTP 规范带引号的强 ETag。 */
    fun ifMatchHeader(etag: String?): String? {
        val token = normalize(etag) ?: return null
        return "\"$token\""
    }

    /** 两个 ETag（任意书写形式）是否指向同一版本。 */
    fun same(a: String?, b: String?): Boolean {
        val na = normalize(a) ?: return false
        val nb = normalize(b) ?: return false
        return na == nb
    }
}
