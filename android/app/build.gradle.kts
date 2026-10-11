plugins {
    alias(libs.plugins.android.application)
    // 自 AGP 9.0 起 Kotlin 支持内置，不再需要 org.jetbrains.kotlin.android
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.flexclash.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.flexclash.android"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        // 内部发布使用 debug 签名，便于在模拟器/真机安装验收（M4）。
        // 正式对外分发必须替换为自有 keystore，且不得入库。
        create("internal") {
            storeFile = file(System.getProperty("user.home") + "/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // 极限瘦身（M4）：代码混淆 + 资源压缩。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("internal")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // 「0 warning」硬门禁：任何 lint 警告直接升级为错误中断构建（蓝图 §7.1）。
    lint {
        warningsAsErrors = true
        abortOnError = true
        // ADR-016：haze 必须锁 1.7.3。2.0.x 是破坏性重构（移除 HazeStyle，
        // 改为 hazeEffect(factory, …) 工厂作用域模型），不存在「升级即可」的路径，
        // 故在此显式豁免版本提示并保留理由。
        disable += "NewerVersionAvailable"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // 「0 warning」硬门禁：Kotlin 编译警告同样视为错误。
        allWarningsAsErrors.set(true)
        // ADR-016 沉浸式布局需要 WindowInsets.statusBars/navigationBars，
        // 二者在当前 Compose 版本仍为实验 API。用编译级 opt-in 一次性放行，
        // 避免在每个使用点重复标注。
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
        )
    }
}

dependencies {
    // Mihomo 内核（gomobile bind 产物，见 scripts/build-core.sh）
    implementation(files("libs/libclash.aar"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    // ADR-016：真实背景模糊（Liquid Glass）
    implementation(libs.haze)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    debugImplementation(libs.androidx.ui.tooling)
}