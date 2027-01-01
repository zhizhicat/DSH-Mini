import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.dsh.mini"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.dsh.mini"
        minSdk = 26
        // targetSdk 锁 28：Android 10 起平台禁止 targetSdk>=29 的应用
        // exec() 应用数据目录内的二进制（node/bash 必须可执行）；侧载分发不受
        // Play targetSdk 政策约束，Termux 同款路线
        targetSdk = 28
        versionCode = 130
        versionName = "0.0.1-v127"
    }

    // 签名信息不进仓库：从仓库同级的 DSH-Mini-signing/signing.properties 读取（见 PROJECT-RULES.md 第 3 节）
    // debug 与 release 用两把不同的钥，两种包不能互相覆盖安装
    val signingProps = Properties()
    rootProject.file("../DSH-Mini-signing/signing.properties").let { f ->
        check(f.isFile) { "签名配置缺失：${f.path}（见 PROJECT-RULES.md 第 3 节）" }
        f.inputStream().use { signingProps.load(it) }
    }
    val signingDir = rootProject.file("../DSH-Mini-signing")

    signingConfigs {
        listOf("debug", "release").forEach { name ->
            // debug 是 Gradle 预建的同名配置，只能改不能新建
            maybeCreate(name).apply {
                storeFile = File(signingDir, signingProps.getProperty("${name}StoreFile"))
                storePassword = signingProps.getProperty("${name}StorePassword")
                keyAlias = signingProps.getProperty("${name}KeyAlias")
                keyPassword = signingProps.getProperty("${name}KeyPassword")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    // targetSdk 28 是有意为之（见上），不上 Google Play，关掉这条 Play 政策检查即可，其余检查照常
    lint {
        disable += listOf("ExpiredTargetSdkVersion")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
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
    implementation("org.apache.commons:commons-compress:1.26.2")
    // 界面改用安卓系统自带的 View/XML（去掉 Compose 后安装包体积从约 10MB 降到 6~7MB 量级）。
    // 只保留三样小基础库：Activity 结果回调与返回键分发、协程作用域、通知栏兼容
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core:1.13.1")
    // 仅本机自检用（不进安装包）：在电脑上模拟安卓启动一遍界面，交付前先跑，防止闪退包发出去
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.jetbrains.kotlin:kotlin-reflect:2.4.21")
}
