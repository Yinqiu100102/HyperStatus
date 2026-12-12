plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "btm.m.hyperstatus"
    compileSdkVersion("android-37.2")

    defaultConfig {
        applicationId = "btm.m.hyperstatus"
        minSdk = 35
        targetSdk = 37
        versionCode = 107
        versionName = "0.2.5"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // 沿用 v1 的 debug 签名，保证可以覆盖升级、LSPosed 记录不失效
        create("legacy") {
            storeFile = System.getenv("HYPERSTATUS_KEYSTORE")?.let { file(it) }
                ?: rootProject.file("keystore/debug.keystore")
            storePassword = System.getenv("HYPERSTATUS_STORE_PASSWORD") ?: "android"
            keyAlias = System.getenv("HYPERSTATUS_KEY_ALIAS") ?: "androiddebugkey"
            keyPassword = System.getenv("HYPERSTATUS_KEY_PASSWORD") ?: "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.findByName("legacy")
        }
        release {
            // R8 混淆 + 资源压缩：dex 从 24MB 量级压到个位数
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("legacy")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    // Xposed API 只参与编译，不打进 APK
    compileOnly(files("libs/api-82.jar"))

    // Miuix 0.9.5-rc05（0.9.5 最新的 rc，全部模块统一使用）
    val miuix = "0.9.5-rc05"
    implementation("top.yukonga.miuix.kmp:miuix-ui:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-preference:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-blur:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-squircle:$miuix")

    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // 只测纯逻辑（包名列表解析等），不依赖 Android framework
    testImplementation("junit:junit:4.13.2")
}
