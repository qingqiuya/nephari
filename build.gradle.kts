// 根构建：插件只声明版本，不在此应用（靠「砍到最小」原则）
plugins {
    id("com.android.application") version "9.5.3" apply false
    // （原 :tavern-engine 模块已于 2026-12-05 删除 —— 纯桌面不判规则）
    id("com.android.library") version "9.5.3" apply false
    // AGP 9 起自带 Kotlin 支持 → 不再声明 org.jetbrains.kotlin.android
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.20" apply false
}
