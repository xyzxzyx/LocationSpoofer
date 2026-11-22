@file:Suppress("DEPRECATION")

import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.compose)
}

android {
    namespace = "com.vincenthzr.locationspoofer"
    compileSdk = 37

    fun getLocalConfig(key: String): String? {
        val localYml = file("../local.yml")
        if (localYml.exists()) {
            val line = localYml.readLines().find { it.startsWith("$key:") }
            if (line != null) {
                return line.substringAfter(":").trim().removeSurrounding("\"")
                    .removeSurrounding("'")
            }
        }
        return null
    }

    val googleMapsApiKey =
        System.getenv("GOOGLE_MAPS_API_KEY") ?: getLocalConfig("GOOGLE_MAPS_API_KEY") ?: ""

    defaultConfig {
        applicationId = "com.lili679280.locationspoofer" // 与 core-geo 的 APP_PACKAGE_NAME 保持一致
        testInstrumentationRunner = "com.vincenthzr.locationspoofer.SystemFilesInstrumentation"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("APP_VERSION_CODE").get().toInt()
        versionName = providers.gradleProperty("APP_VERSION_NAME").get()

        vectorDrawables {
            useSupportLibrary = true
        }

        manifestPlaceholders["googleMapsApiKey"] = googleMapsApiKey

        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = false
            }
        }
    }


    // 签名：优先读环境变量，本地用仓库根目录的 keystore.properties（已被 gitignore）
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun signingValue(env: String, prop: String): String? =
        System.getenv(env)?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty(prop)?.takeIf { it.isNotBlank() }

    val keystorePath = signingValue("KEYSTORE_FILE_PATH", "storeFile")
    // keystore.properties 位于仓库根目录，相对路径优先按根目录解析；绝对路径与旧版
    // 相对 :app 模块的路径也继续兼容，避免构建时静默回落到 Android 默认 debug key。
    val configuredKeystore = keystorePath?.let { raw ->
        val rootCandidate = rootProject.file(raw)
        if (rootCandidate.exists()) rootCandidate else file(raw)
    }
    val hasReleaseKeystore = configuredKeystore?.exists() == true

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = configuredKeystore!!
                storePassword = signingValue("KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("KEY_PASSWORD", "keyPassword")
            }
            // v3 为以后的密钥轮换（lineage）预留；API 26–27 设备仍按 v2 校验，所以 v2 保持开启
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            // 没配置发布密钥时回退到 debug 签名，保证新克隆仓库的人也能直接编译调试
            signingConfig = signingConfigs.getByName(if (hasReleaseKeystore) "release" else "debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-Xskip-metadata-version-check"
        )
    }
}

// 双源一致性校验（B31-X2/B31-F1）：APP_PACKAGE_NAME 常量与 applicationId 必须一致，
// 任何一侧改动而另一侧未同步时构建期直接失败，不再靠注释提醒。
// applicationId 在此不再第三份硬编码：配置期直接读 android 块的 defaultConfig.applicationId
// （本模块无 productFlavors、buildTypes 无 applicationIdSuffix，该值即所有变体唯一的
// applicationId）。这样 applicationId 单独改动时本任务立即失败，不会像旧写法
// （val appid = "..." 字面量比对）那样漏检。
tasks.register("verifyAppIdentity") {
    // 配置期取值并捕获进任务，doLast 内不再触碰 Project（兼容 configuration cache）
    val applicationId = android.defaultConfig.applicationId
        ?: throw GradleException(
            "app/build.gradle.kts 的 android.defaultConfig 未设置 applicationId，无法校验 APP_PACKAGE_NAME 双源一致性"
        )
    val identityFile = rootProject.file("core-geo/src/main/kotlin/com/vincenthzr/locationspoofer/AppIdentity.kt")
    inputs.file(identityFile)
    doLast {
        val identityText = identityFile.readText()
        val match = Regex("""APP_PACKAGE_NAME\s*=\s*"([^"]+)"""").find(identityText)
        val constant = match?.groupValues?.get(1)
            ?: throw GradleException(
                "未能在 ${identityFile.path} 中解析出 APP_PACKAGE_NAME 常量（期望形如：const val APP_PACKAGE_NAME = \"...\")"
            )
        require(constant == applicationId) {
            "APP_PACKAGE_NAME($constant) != applicationId($applicationId): 修改包名时必须同时更新 " +
                "core-geo/src/main/kotlin/com/vincenthzr/locationspoofer/AppIdentity.kt 与本文件 android.defaultConfig.applicationId"
        }
    }
}
tasks.matching { it.name in setOf("preBuild") }.configureEach {
    dependsOn("verifyAppIdentity")
}

dependencies {
    implementation(project(":core-geo"))
    implementation(project(":core-data"))
    implementation(project(":service"))
    implementation(project(":app-ui"))
    // 纯打包依赖：:app 不直接调用 :xposed 的代码，只是需要把它的产物
    // （LocationHooker 及 META-INF/xposed/* 资源）一起打进最终 APK，供 LSPosed 扫描加载。
    implementation(project(":xposed"))

    implementation(libs.xposed.service)
    implementation(libs.koin.androidx.compose)
    implementation(libs.amap.map)
    implementation(libs.amap.search)
    implementation(libs.baidu.map)
    implementation(libs.google.places)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.graphics.path)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.miuix.ui)
    implementation(libs.miuix.blur)

    debugImplementation(libs.androidx.ui.tooling)
    androidTestImplementation(libs.room.runtime)
    androidTestImplementation(libs.room.ktx)
}
