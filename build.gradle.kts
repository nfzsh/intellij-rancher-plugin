import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java") // Java support
    alias(libs.plugins.kotlin) // Kotlin support
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform Gradle Plugin
    alias(libs.plugins.changelog) // Gradle Changelog Plugin
    alias(libs.plugins.qodana) // Gradle Qodana Plugin
    alias(libs.plugins.kover) // Gradle Kover Plugin
}

group = providers.gradleProperty("pluginGroup").get()

/**
 * 发布变体：
 * - 默认构建（enableMcp=false）：2023.3 平台编译主代码，支持 233–262，不含 MCP。
 * - MCP 构建（enableMcp=true）：2026.3.1 平台编译，含 MCP，仅支持 263+。
 *
 * 两个变体的兼容范围互斥，由 GitHub Actions 分别构建、验证并发布；
 * Marketplace 会按用户 IDE 版本自动下发对应构建。
 */
val baseVersion = providers.gradleProperty("pluginVersion").get()
val enableMcp = providers.gradleProperty("enableMcp")
    .map(String::toBoolean)
    .orElse(false)
    .get()
val effectiveVersion = if (enableMcp) {
    "$baseVersion-${providers.gradleProperty("mcpVersionSuffix").get()}"
} else {
    baseVersion
}
val effectivePlatformVersion = if (enableMcp) {
    providers.gradleProperty("mcpPlatformVersion").get()
} else {
    providers.gradleProperty("platformVersion").get()
}
val effectiveSinceBuild = if (enableMcp) {
    providers.gradleProperty("mcpSinceBuild").get()
} else {
    providers.gradleProperty("pluginSinceBuild").get()
}
val effectiveUntilBuild = if (enableMcp) {
    providers.gradleProperty("mcpUntilBuild").get()
} else {
    providers.gradleProperty("pluginUntilBuild").get()
}
version = effectiveVersion

// Set the JVM language level used to build the project.
// 2026.x 平台自身以 Java 25 字节码发布（class file major 69），
// 编译器的运行时必须是 JDK 25 才能读取这些类；
// 但产物字节码目标保持 17，这样 2023.1+（JBR 17）的 IDE 都能正常加载。
kotlin {
    jvmToolchain(25)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// MCP 源码与真实扩展描述文件仅在 MCP 变体中参与编译/打包；
// 默认变体放入空 rancher-mcp.xml，避免在 2025.3–2026.2 等存在旧版
// com.intellij.mcpServer 的 IDE 上加载不存在的 RancherToolsProvider。
if (enableMcp) {
    kotlin.sourceSets.named("main") {
        kotlin.srcDir("src/mcp/kotlin")
    }
    sourceSets.named("main") {
        resources.srcDir("src/mcp/resources")
    }
} else {
    sourceSets.named("main") {
        resources.srcDir("src/base/resources")
    }
}

// Configure project's dependencies
repositories {
    mavenCentral()

    // IntelliJ Platform Gradle Plugin Repositories Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-repositories-extension.html
    intellijPlatform {
        defaultRepositories()
    }
}

// Dependencies are managed with Gradle version catalog - read more: https://docs.gradle.org/current/userguide/platforms.html#sub:version-catalog
dependencies {
    testImplementation(libs.junit)
    // okhttp 及其传递依赖需要随插件打包
    implementation(libs.okhttp)
    implementation(libs.snakeyaml)
    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        create(providers.gradleProperty("platformType").get(), effectivePlatformVersion)
        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
        if (enableMcp) {
            // MCP API 只在 2026.3+ 的平台里才有
            bundledPlugin("com.intellij.mcpServer")
        }
    }
}

/**
 * kotlinx-coroutines 与 kotlin-stdlib 都由 IDE 自身提供。
 * 若把它们一起打进插件，会与 IDE 内置版本冲突（NoSuchMethodError / LinkageError 的常见来源），
 * 因此这里只保留编译期依赖，打包时排除。
 */
configurations.named("runtimeClasspath") {
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    // okio 会传递带入旧版 kotlin-stdlib-common，IDE 已内置更高版本，打进去容易引发链接错误
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-common")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
}
// Configure IntelliJ Platform Gradle Plugin - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
intellijPlatform {
    pluginConfiguration {
        version = effectiveVersion

        // Extract the <!-- Plugin description --> section from README.md and provide for the plugin's manifest
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"

            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        // MCP 变体版本号带 -263 后缀，更新日志仍按基础版本查找。
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = effectiveSinceBuild
            untilBuild = effectiveUntilBuild
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // The pluginVersion is based on the SemVer (https://semver.org) and supports pre-release labels, like 2.1.7-alpha.3
        // Specify pre-release label to publish the plugin in a custom Release Channel automatically. Read more:
        // https://plugins.jetbrains.com/docs/intellij/deployment.html#specifying-a-release-channel
        // MCP 变体的 -263 是平台目标后缀，不是发布渠道；渠道仍按基础版本号判断，默认发布到 Stable。
        channels = providers.gradleProperty("pluginVersion")
            .map { listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }
    // 校验覆盖最新 LTS 与当前版本；RustRover 在 2026.x 已不再随模板提供，改用 IDEA Ultimate/Community 组合
    pluginVerification {
        ides {
            recommended()
        }
    }
}

// Configure Gradle Changelog Plugin - read more: https://github.com/JetBrains/gradle-changelog-plugin
changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
    // project.version 对 MCP 变体会是 1.2.4-263，但 CHANGELOG 条目标题仍是 1.2.4。
    version.set(baseVersion)
}

// Configure Gradle Kover Plugin - read more: https://github.com/Kotlin/kotlinx-kover#configuration
kover {
    reports {
        total {
            xml {
                onCheck = true
            }
        }
    }
}

tasks {
    wrapper {
        gradleVersion = providers.gradleProperty("gradleVersion").get()
    }

    publishPlugin {
        dependsOn(patchChangelog)
    }
}

intellijPlatformTesting {
    runIde {
        register("runIdeForUiTests") {
            task {
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Drobot-server.port=8082",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
            }

            plugins {
                robotServerPlugin()
            }
        }
    }
}
