plugins {
    alias(libs.plugins.android.application)
    // 自 AGP 9.0 起 Kotlin 支持内置，不再需要 org.jetbrains.kotlin.android
    alias(libs.plugins.kotlin.compose)
}

// ── 版本号 ──────────────────────────────────────────────────
// CI 由 tag 推导后经 -PversionCode / -PversionName 注入；本地构建沿用默认值。
// 之所以走 -P 而不是写死：versionCode 必须单调递增，写死会让每个发行版都撞同一个值，
// 导致已安装用户无法升级。
val appVersionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: 1
val appVersionName = providers.gradleProperty("versionName").orNull ?: "0.1.0"

// ABI 拆分仅在显式传 -PsplitAbi=true 时启用（CI 发行构建用）。
// 本地默认关闭：否则 app-debug.apk 会变成 3 个分 ABI 的包，
// 影响模拟器/真机的日常安装验收流程。
val splitAbi = providers.gradleProperty("splitAbi").orNull?.toBoolean() ?: false

android {
    namespace = "com.flexclash.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.flexclash.android"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        // ① 正式发布签名：CI 从 GitHub Secrets 还原 keystore 后经环境变量注入。
        //    keystore 本体不入库（见 .gitignore 的 *.jks / *.keystore）。
        //    仅当四个变量齐备且文件真实存在时才注册，避免本地误判。
        val ciKeystorePath = System.getenv("FLEXCLASH_KEYSTORE")
        val ciKeystoreReady = !ciKeystorePath.isNullOrBlank() &&
            file(ciKeystorePath).exists() &&
            !System.getenv("FLEXCLASH_KEYSTORE_PASSWORD").isNullOrBlank()
        if (ciKeystoreReady) {
            create("release") {
                storeFile = file(ciKeystorePath!!)
                storePassword = System.getenv("FLEXCLASH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FLEXCLASH_KEY_ALIAS")
                keyPassword = System.getenv("FLEXCLASH_KEY_PASSWORD")
            }
        }

        // ② 本地兜底：内部验收用 debug 签名，便于在模拟器/真机安装（M4）。
        //    正式对外分发走上面的 release 签名，二者不可混用（签名不同无法覆盖升级）。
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
            // 有正式签名用正式签名，否则本机回退 debug（CI 流水线始终注入正式签名）
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("internal")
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

    // ── ABI 拆分（仅发行构建）──────────────────────────────────
    // 体积动因：三套 gomobile 内核 so 分别约 73 / 68 / 78 MB，通用包 211 MB，
    // 对用户下载极不友好。按 ABI 拆分后单包约 67–76 MB。
    //
    // 关于 versionCode：AGP 7.0 起不再为 ABI split 自动叠加偏移（旧版的 +1000 步进
    // 已移除），实测三个包的 versionCode 与 base 完全一致。因此各包之间可以互相
    // 覆盖安装，不存在"装了某 ABI 包后无法升级"的死锁。
    //
    // 仍不产出 universalApk：它对任何设备都只是白带两套无用内核（体积回到 211 MB），
    // 而 per-ABI 包已覆盖全部目标设备。
    splits {
        abi {
            isEnable = splitAbi
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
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