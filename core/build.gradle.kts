plugins {
    id("calw-jvm-library")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // JVM 单测用真实 SQLite 跑 DDL / 事务（生产端为 android.database.sqlite，共用同一套 DDL）
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
}
