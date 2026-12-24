package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.caldav.HrefNormalizer

/** 在绑定账户的服务地址下解析已存储的成员地址，供提交和冲突消解核对。 */
internal fun storedMemberPath(href: String, serverUrl: String): String? =
    HrefNormalizer.canonicalize(href, serverUrl)
