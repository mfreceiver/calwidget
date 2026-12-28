import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// ───────────────────────── 版本（与 dshdroid 同一套规则：版本名来自发版脚本，code 由名字推导） ─────────────────────────
// CALW_VERSION_NAME = 去掉前导 v 的 git tag（严格 X.Y.Z）。发版唯一入口 scripts/release_build.sh <X.Y.Z> 负责传入；
// 不带它的本地 assembleRelease 产物是 fallback 版本 0.1.0 / versionCode 100，**不可发出**。
// versionCode 公式唯一来源就在这里：major×10000 + minor×100 + patch；发版脚本不镜像公式，一律从产物 manifest 读取。
val appVersionName: String = providers.environmentVariable("CALW_VERSION_NAME")
    .orElse(providers.gradleProperty("CALW_VERSION_NAME"))
    .orElse("0.1.0")
    .get()

/**
 * 严格语义化版本：必须恰为 major.minor.patch（^\d+\.\d+\.\d+$），minor/patch 各在 0..99，保证公式在一个 major 内单射。
 * 预发布后缀、缺段、越界、非数字一律在配置期抛 [GradleException]，绝不静默回落默认值——
 * 畸形版本绝不能发出一个 versionCode 含糊或回退的 APK。公式溢出安全（Math.*Exact），结果校验在 1..Int.MAX_VALUE。
 */
val appVersionCode: Int = appVersionName.let { name ->
    val match = Regex("""(\d+)\.(\d+)\.(\d+)""").matchEntire(name)
        ?: throw GradleException(
            "CALW_VERSION_NAME '$name' is not a strict X.Y.Z semantic version (expected ^\\d+\\.\\d+\\.\\d+$)",
        )
    val (majorText, minorText, patchText) = match.destructured
    if (minorText.length > 2 || patchText.length > 2) {
        throw GradleException(
            "CALW_VERSION_NAME '$name': minor and patch must each be 0..99 (got minor='$minorText', patch='$patchText')",
        )
    }
    val minor = minorText.toInt()
    val patch = patchText.toInt()
    if (minor !in 0..99 || patch !in 0..99) {
        throw GradleException(
            "CALW_VERSION_NAME '$name': minor and patch must each be 0..99 (got minor=$minor, patch=$patch)",
        )
    }
    val code = try {
        Math.addExact(
            Math.addExact(Math.multiplyExact(majorText.toLong(), 10_000L), minor * 100L),
            patch.toLong(),
        )
    } catch (e: NumberFormatException) {
        throw GradleException("CALW_VERSION_NAME '$name': major is too large to parse (got '$majorText')", e)
    } catch (e: ArithmeticException) {
        throw GradleException("CALW_VERSION_NAME '$name': major is too large for the versionCode formula (got '$majorText')", e)
    }
    if (code < 1L || code > Int.MAX_VALUE.toLong()) {
        throw GradleException(
            "CALW_VERSION_NAME '$name': derived versionCode $code is outside 1..${Int.MAX_VALUE}",
        )
    }
    code.toInt()
}

// ───────────────────────── Release 签名门禁（fail-loud，严禁回落 debug key） ─────────────────────────
// 沿用本机跨应用统一签名密钥 ~/.android/app-release-shared.keystore（alias release）。
// 凭据只经环境变量传入（`pass android/release-shared/*`），绝不写入仓库、日志或 local.properties。
fun secret(name: String) = providers.environmentVariable(name).orElse(providers.gradleProperty(name))
fun present(value: Provider<String>) = value.map { it.isNotBlank() }.getOrElse(false)

val releaseKeystore = secret("CALW_KEYSTORE")
val releaseStorePassword = secret("CALW_KEYSTORE_PASSWORD")
val releaseKeyAlias = secret("CALW_KEY_ALIAS")
val releaseKeyPassword = secret("CALW_KEY_PASSWORD")
val releaseSigningReady = present(releaseKeystore) &&
    present(releaseStorePassword) &&
    present(releaseKeyAlias) &&
    present(releaseKeyPassword) &&
    releaseKeystore.map { file(it).isFile }.getOrElse(false)

android {
    namespace = "cn.vectory.calwidget"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "cn.vectory.calwidget"
        minSdk = 34
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
        // S3 通讯录系统接管：账户类型经 resValue 注入 @string/account_type，使 authenticator.xml / syncadapter_contacts.xml
        // 与代码同源（不假定普通 XML 会展开 manifest placeholder，见 DESIGN §13.6）
        resValue("string", "account_type", "cn.vectory.calwidget.account")
    }

    buildTypes {
        debug {
            // 模拟器调试包：独立包名 + x86_64 ABI，可与 release 共存
            applicationIdSuffix = ".debug"
            ndk { abiFilters += setOf("x86_64") }
            // 调试包使用独立账户类型，避免与 release 包的账户在系统账户列表里混淆
            resValue("string", "account_type", "cn.vectory.calwidget.debug.account")
        }
        release {
            vcsInfo { include = false }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 真机 HyperOS 4 仅 arm64
            ndk { abiFilters += setOf("arm64-v8a") }
            // 纯中文应用：只保留中文与 AndroidX 自带的英文资源
            androidResources { localeFilters += listOf("zh", "en") }
        }
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = file(releaseKeystore.get())
                storePassword = releaseStorePassword.get()
                keyAlias = releaseKeyAlias.get()
                keyPassword = releaseKeyPassword.get()
            }
            buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("release") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }

    lint {
        // 中文资源量词误用直接报错，不放过
        error += listOf("ImpliedQuantity")
    }
}

// 缺少签名凭据时，所有 release 打包任务必须明确失败，而不是产出 debug 签名或未签名包。
// preReleaseBuild 也在列表中：让 assembleRelease 在编译/R8 之前就快速失败，而不是跑完几分钟才报错。
if (!releaseSigningReady) {
    val missing = listOf(
        "CALW_KEYSTORE" to releaseKeystore,
        "CALW_KEYSTORE_PASSWORD" to releaseStorePassword,
        "CALW_KEY_ALIAS" to releaseKeyAlias,
        "CALW_KEY_PASSWORD" to releaseKeyPassword,
    ).filterNot { present(it.second) }.map { it.first }
    tasks.matching {
        it.name == "preReleaseBuild" ||
            it.name == "packageRelease" || it.name == "validateSigningRelease" || it.name == "assembleRelease" ||
            it.name == "packageReleaseBundle" || it.name == "bundleRelease"
    }.configureEach {
        doFirst {
            throw GradleException(
                "Release signing is not configured: calwidget release must use the shared release key " +
                    "(~/.android/app-release-shared.keystore, alias release). Missing: ${missing.joinToString()}. " +
                    "Provide CALW_KEYSTORE / CALW_KEYSTORE_PASSWORD / CALW_KEY_ALIAS / CALW_KEY_PASSWORD via " +
                    "environment variables (e.g. from `pass android/release-shared/*`). " +
                    "Never fall back to the debug key.",
            )
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // KSP2 + Hilt 必需（对齐 dshdroid）
        freeCompilerArgs.add("-Xannotation-default-target=param-property")
    }
}

dependencies {
    // Hilt 的 Java 注解处理器需要读取 Kotlin 2.5 元数据。
    constraints {
        annotationProcessor("org.jetbrains.kotlin:kotlin-metadata-jvm:${libs.versions.kotlin.get()}")
    }

    implementation(project(":core"))

    // AndroidX 基础
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Jetpack Compose（BOM 统一版本）
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // 导航 / Hilt
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // 桌面挂件：原生 AppWidgetProvider + RemoteViews + RemoteViewsService（Glance 的 LazyColumn 在 HyperOS 上不渲染，见 DESIGN §8）

    // 数据 / 后台
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.security.crypto)

    // Kotlinx / OkHttp
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // 单元测试（JVM）
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)

    // 仪器化测试
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    // Compose 工具（仅 debug）
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
