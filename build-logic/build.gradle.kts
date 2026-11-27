plugins {
    `kotlin-dsl`
}

group = "cn.vectory.calwidget.buildlogic"

dependencies {
    // 与 libs.versions.toml 的 kotlin 版本保持一致
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    testImplementation(gradleTestKit())
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

tasks.test {
    // TestKit 用例需要知道 build-logic 的绝对路径以 includeBuild
    systemProperty("buildLogicDir", System.getProperty("buildLogicDir") ?: rootDir.absolutePath)
}
