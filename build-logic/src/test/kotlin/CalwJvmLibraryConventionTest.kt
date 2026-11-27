import org.gradle.testkit.runner.GradleRunner
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.test.fail

/**
 * `calw-jvm-library` 约定插件的 TestKit 用例（build-logic included build）。
 *
 * 运行方式（不纳入每里程碑门禁，仅在改动 build-logic 时跑一次）：
 *   ./gradlew -p build-logic test -DbuildLogicDir=<仓库绝对路径>/build-logic
 *
 * TestKit 默认给探针工程一个空的隔离 Gradle 用户目录，探针构建会把
 * kotlin-dsl / kotlin-gradle-plugin / kotlin-compiler-embeddable 整条依赖链重新从
 * plugins.gradle.org 与 Maven Central 下载一遍；本机直连这两处会长时间停滞。
 * 因此这里把隔离目录中的 `caches/modules-2` 以符号链接指向本机真实的模块缓存
 * （与外层构建已经解析到的产物完全一致），让探针离线复用；无法建符号链接时
 * 依赖编译的用例按 JUnit Assume 跳过，而不是挂死或失败。
 */
class CalwJvmLibraryConventionTest {

    @get:Rule val tmp = TemporaryFolder()

    /** 隔离 TestKit 目录是否已共享本机模块缓存；false 时需要编译的用例跳过。 */
    private var moduleCacheShared: Boolean = false

    @Before
    fun shareLocalModuleCache() {
        val kitDir = tmp.newFolder("gradle-test-kit")
        System.setProperty("org.gradle.testkit.dir", kitDir.absolutePath)
        moduleCacheShared = runCatching {
            val cachesDir = kitDir.resolve("caches").apply { mkdirs() }
            Files.createSymbolicLink(
                cachesDir.resolve("modules-2").toPath(),
                localGradleUserHome().resolve("caches/modules-2").toPath(),
            )
        }.isSuccess
    }

    private fun buildLogicDir(): String =
        System.getProperty("buildLogicDir")
            ?: fail("pass -DbuildLogicDir=<repo>/build-logic")

    /** 与 Gradle 自身规则一致：优先 GRADLE_USER_HOME 环境变量，否则 ~/.gradle。 */
    private fun localGradleUserHome(): File =
        System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(System.getProperty("user.home"), ".gradle")

    private fun runner(project: File, vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(project)
            .withArguments(*args)

    /**
     * 负向用例：未 includeBuild 时应用该插件 id 必须在插件解析阶段立刻失败，
     * 证明 id 是本项目独有的，不会回落到插件门户上的同名插件。
     */
    @Test
    fun `plugin id unresolved without included build fails the build`() {
        val project = tmp.newFolder("no-include")
        project.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories { gradlePluginPortal(); mavenCentral() }
            }
            rootProject.name = "kit-probe"
            """.trimIndent()
        )
        project.resolve("build.gradle.kts").writeText("""plugins { id("calw-jvm-library") }""")
        val result = runner(project, "help").buildAndFail()
        if (!result.output.contains("Plugin [id: 'calw-jvm-library'] was not found")) {
            fail("expected plugin-not-found failure, got:\n${result.output}")
        }
    }

    /**
     * 负向用例：模块不得悄悄把字节码目标降到约定值以下（Java compat 固定为 17，
     * 因此 JVM_16 覆盖必须表现为不一致错误，而不是静默编译出 16 字节码）。
     */
    @Test
    fun `module cannot override convention jvmTarget below 17`() {
        assumeTrue(
            "TestKit 隔离目录无法共享本机模块缓存，探针编译需要联网下载 Kotlin 工具链",
            moduleCacheShared,
        )
        val project = tmp.newFolder("override")
        project.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement { includeBuild("${buildLogicDir()}") }
            rootProject.name = "kit-probe"
            """.trimIndent()
        )
        project.resolve("build.gradle.kts").writeText(
            """
            plugins { id("calw-jvm-library") }
            repositories { mavenCentral() }
            tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
                compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_16) }
            }
            """.trimIndent()
        )
        project.resolve("src/main/kotlin/Probe.kt").apply { parentFile.mkdirs() }
            .writeText("fun probe() {}\n")
        val result = runner(project, "compileKotlin").buildAndFail()
        if (!result.output.contains("JVM-target")) {
            fail("expected JVM-target inconsistency failure, got:\n${result.output}")
        }
    }
}

private fun File.resolve(child: String): File = File(this, child)
