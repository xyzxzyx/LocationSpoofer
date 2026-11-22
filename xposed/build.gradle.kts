import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.vincenthzr.locationspoofer.xposed"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        // keep 规则随模块传递给消费方（当前唯一消费方 :app，app/build.gradle.kts 的
        // implementation(project(":xposed"))），不再寄生于 :app/proguard-rules.pro
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core-geo"))
    compileOnly(libs.xposed.api)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    // compileOnly 的 api 不进单测 classpath；HookSwapTest 需要真接口签名做替身实现
    // （B46-F1）。api 无 Android 依赖（纯 Java 接口），可安全用于本地 JVM 单测。
    testImplementation(libs.xposed.api)
}
