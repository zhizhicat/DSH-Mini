plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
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
        versionCode = 104
        versionName = "0.0.1-104"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("signing/debug.keystore")
            storePassword = "dshmini123"
            keyAlias = "dsh"
            keyPassword = "dshmini123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
