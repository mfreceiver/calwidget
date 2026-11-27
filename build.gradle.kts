// 顶层构建脚本：只集中声明各模块共用的插件版本（apply false），具体配置在模块脚本中。
// 版本唯一来源：gradle/libs.versions.toml（对齐 AGENTS.md §2 白名单）。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}
