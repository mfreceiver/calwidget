import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * 纯 JVM 模块（:core 等）约定插件，对齐 dshdroid 的 dsh-jvm-library：
 * - JDK 21 工具链编译（与 Android 模块一致），字节码目标 17（与 AGP compileOptions 17 保持一致）
 * - 统一 JVM 目标，禁止模块私自下调（build-logic 的 TestKit 用例固定了这一点）
 *
 * :core 中不得出现任何 android.* 引用，所有核心逻辑必须能在纯 JVM 单测中运行。
 */
plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    useJUnit()
    // 测试 JVM 使用较小堆，降低与并行会话/模拟器的内存竞争
    maxHeapSize = "768m"
}
