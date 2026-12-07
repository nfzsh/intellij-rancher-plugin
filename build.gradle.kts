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
version = providers.gradleProperty("pluginVersion").get()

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
    // coroutines 由 IDE 自身提供，只需编译期可见，不应打进插件
    compileOnly(libs.coroutines)
    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        create(providers.gradleProperty("platformType"), providers.gradleProperty("platformVersion"))
        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
    }
}

/**
 * MCP 功能的编译期开关。
 *
 * ## 为什么需要它
 *
 * MCP Server 的 API 在 2026.2 → 2026.3 之间被整体重写：
 * 262 中不存在 McpToolCategory / McpToolsProvider，McpToolDescriptor 的构造参数也不同。
 * 若把 MCP 代码与主代码一起编译，产物会绑定 263 的签名，
 * 在 262 及更早版本加载时抛 NoSuchMethodError。
 *
 * ## 处理方式
 *
 * 1. MCP 源码放在 `src/mcp/kotlin`，不进主源集；
 * 2. 仅当 `enableMcp=true` 且目标平台为 2026.3+ 时，才把它加入编译与打包；
 * 3. 运行期由 `optional` 依赖 + `rancher-mcp.xml` 决定是否注册扩展点，
 *    老版本 IDE 缺少 mcpServer 时自动跳过，主功能不受影响。
 */
val enableMcp = providers.gradleProperty("enableMcp")
    .map(String::toBoolean)
    .orElse(false)   // 默认关闭，保证在低版本平台上也能构建

val platformVersionStr = providers.gradleProperty("platformVersion")
val platformSupportsMcp = platformVersionStr.map { v ->
    val parts = v.split('.')
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    major > 2026 || (major == 2026 && minor >= 3)
}

val mcpActive = enableMcp.zip(platformSupportsMcp) { enabled, supported -> enabled && supported }

if (mcpActive.get()) {
    kotlin.sourceSets.named("main") { kotlin.srcDir("src/mcp/kotlin") }
}

dependencies {
    if (mcpActive.get()) {
        intellijPlatform {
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
        version = providers.gradleProperty("pluginVersion")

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
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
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
