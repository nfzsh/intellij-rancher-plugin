plugins {
    // 1.0.0 修复 Gradle 9 中 JvmVendorSpec.IBM_SEMERU 被移除导致的构建失败（Qodana 等需要自动解析 JDK 工具链的环境）。
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "intellij-rancher-plugin"
