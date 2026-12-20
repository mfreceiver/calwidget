package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.vcard.ParsedVcard
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 将解析后的 vCard 投影为通讯录表的反范式检索列（显示名 / 结构化姓名 / 电话 / 邮箱等）。
 *
 * 仅服务于列表与搜索；原始 vCard 文本始终是唯一事实源，未被 [ContactFields] 覆盖的属性
 * （PHOTO、X-* 扩展、地址、备注等）仍完整保留在 vCard 文本中。
 */
fun ParsedVcard.toContactFields(): ContactFields {
    val structuredJson = structuredName?.let {
        buildJsonObject {
            put("family", it.family)
            put("given", it.given)
            put("additional", it.additional)
            put("prefix", it.prefix)
            put("suffix", it.suffix)
        }.toString()
    }
    val phonesJson = phones.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    val emailsJson = emails.takeIf { it.isNotEmpty() }?.let { list ->
        Json.encodeToString(
            list.map {
                buildJsonObject {
                    put("value", it.value)
                    put("types", it.types.joinToString(","))
                    it.label?.let { lbl -> put("label", lbl) }
                    put("pref", it.isPref)
                }
            },
        )
    }
    return ContactFields(
        displayName = displayName,
        structuredName = structuredJson,
        phonesJson = phonesJson,
        emailsJson = emailsJson,
        org = org,
        title = title,
        bday = bday,
        note = note,
    )
}
