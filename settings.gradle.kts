pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        // ★ 公式（KaTeX 的 Kotlin 移植 bettertext，MIT）只发在 JitPack ⇒ 必须加这个源
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "nephari"
include(":app")
// 移植实验分支：把 tavern/engine 的纯 Kotlin 引擎编进 Android（不影响 :app）
// ★★ 2026-12-05：tavern-engine 已删除（纯桌面不判规则；要回看历史：git log -- tavern-engine）
