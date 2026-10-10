// 顶层构建脚本：仅声明插件，不在此处应用（全部交给 :app 模块）。
//
// 注意：自 AGP 9.0 起 Kotlin 支持已内置，`org.jetbrains.kotlin.android` 插件
// 被移除（应用它会直接报错），故此处不再声明。见 kotl.in/gradle/agp-built-in-kotlin。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}