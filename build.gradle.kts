// 顶层构建文件：只声明插件版本，不在这里加依赖
plugins {
    id("com.android.application") version "8.4.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    // Room 的注解处理器走 KSP（kapt 已停止维护，且慢）
    // KSP 版本号必须和 Kotlin 版本严格对应：<kotlin>-<ksp>
    id("com.google.devtools.ksp") version "1.9.24-1.0.20" apply false
}
