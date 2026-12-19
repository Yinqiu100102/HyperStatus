plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "btm.m.hyperstatus"
    compileSdkVersion("android-37.2")

    defaultConfig {
        applicationId = "btm.m.hyperstatus"
        minSdk = 35
        targetSdk = 37
                // versionCode 只是「安装序号」：Android 要求覆盖安装时递增，
        // 所以它跟对外版本号解耦，改动编译出包时按需 +1 即可。
        versionCode = 177
                // 对外版本号：预发布 0.x.x-rcxx、正式版 0.x.x，x 为数字占位。
        // 开发期间 name 不动，每次出包只 +1 versionCode；
        // 对外发布时才改 name（预发布进 rcxx，正式版进第三位）。
        versionName = "0.1.1-rc02"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // 娌跨敤 v1 鐨?debug 绛惧悕锛屼繚璇佸彲浠ヨ鐩栧崌绾с€丩SPosed 璁板綍涓嶅け鏁?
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
            // R8 娣锋穯 + 璧勬簮鍘嬬缉锛歞ex 浠?24MB 閲忕骇鍘嬪埌涓綅鏁?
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
        // miuix-nav 等依赖以 JVM target 21 编译，内联它的 bytecode 需要同为 21
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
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
    // Xposed API 鍙弬涓庣紪璇戯紝涓嶆墦杩?APK
    compileOnly(files("libs/api-82.jar"))

    // Miuix 0.9.5-rc05锛?.9.5 鏈€鏂扮殑 rc锛屽叏閮ㄦā鍧楃粺涓€浣跨敤锛?
    val miuix = "0.9.5-rc06"
    implementation("top.yukonga.miuix.kmp:miuix-ui:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-preference:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-blur:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-squircle:$miuix")
    // 澎湃4 的页面转场与手势返回（NavDisplay / NavController / nav transition）
    implementation("top.yukonga.miuix.kmp:miuix-nav:$miuix")
    // miuix-nav 要求路由标注 @Serializable（返回栈保存/恢复）
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    // 玻璃材质与弹窗视觉（GlassPopupVisuals / GlassAnchorSurface / GlassStyle）
    implementation("top.yukonga.miuix.kmp:miuix-glass:$miuix")

    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // 鍙祴绾€昏緫锛堝寘鍚嶅垪琛ㄨВ鏋愮瓑锛夛紝涓嶄緷璧?Android framework
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
