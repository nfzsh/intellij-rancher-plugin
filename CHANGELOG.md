<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# intellij-rancher-plugin Changelog
# intellij-rancher-plugin 更新日志

## [Unreleased]

### Added
- Initial scaffold created from [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template).
- 基于 [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template) 创建初始项目脚手架。

## [1.2.0] - 2025-12-05

### Added
- Support for IntelliJ IDEA 2026.x (up to 2026.3.1). The plugin no longer sets an upper build limit.
- 支持 IntelliJ IDEA 2026.x（至 2026.3.1），不再限制最高版本。
- MCP integration: exposes Rancher namespaces, workloads and deployment YAML to AI clients (Claude Code, Junie, ...) running inside the IDE through the bundled MCP Server.
- MCP 集成：通过 IDE 内置的 MCP Server，把 Rancher 的命名空间、工作负载和 Deployment YAML 暴露给在 IDE 内运行的 AI 客户端（Claude Code、Junie 等）。
- Optional AI-triggered redeploy, disabled by default and gated behind an explicit setting.
- 可选的「AI 触发重新部署」能力，默认关闭，需在设置中显式开启。
- MCP tools to read pod logs and to upload/download files from pods (write-gated).
- MCP 工具支持读取 Pod 日志、上传/下载 Pod 文件（受写开关控制）。
- API version adaptive layer: prefers the Kubernetes proxy (`/k8s/clusters/...`) and falls back to Norman v3, so one build works across Rancher 2.7–2.16.
- API 版本自适应层：优先使用 Kubernetes 代理路径，失败自动回落到 Norman v3，同一份构建兼容 Rancher 2.7–2.16。
- API token expiry monitoring: warns in the IDE when the Rancher token is expired or about to expire.
- API Token 有效期监控：Token 过期或即将过期时在 IDE 内提醒。

### Changed
- Build toolchain upgraded to Gradle 9.9.3, IntelliJ Platform Gradle Plugin 2.20.1 and Kotlin 2.4.21, targeting platform 2026.3.1.
- 构建链升级到 Gradle 9.9.3、IntelliJ Platform Gradle Plugin 2.20.1 和 Kotlin 2.4.21，目标平台 2026.3.1。
- Produced bytecode is now Java 17, keeping `sinceBuild=231` (2023.1) loadable.
- 产物字节码为 Java 17，保证 `sinceBuild=231`（2023.1）仍可加载。
- Replaced Jackson with the platform's built-in Gson, removing an undeclared dependency.
- 用平台自带的 Gson 替代 Jackson，移除未声明的依赖。

### Fixed
- Auto refresh never ran: the scheduled refresh cancelled its own pending task. Single refresh and periodic refresh now use independent alarms.
- 修复自动刷新从未生效的问题：定时刷新会取消掉自己刚排入的任务，现在单次刷新与定时刷新使用独立的 Alarm。
- Fetching the project tree issued N×M requests; deployments and pods are now fetched once per namespace.
- 修复项目树加载的 N×M 重复请求：deployments 与 pods 现在每个命名空间只请求一次。
- Deployments of every namespace in a project were all attached to each namespace node (data misplacement).
- 修复同一项目下所有命名空间的 deployment 被重复挂到每个命名空间节点上的数据错位问题。
- Connectivity check ran a blocking network call on the EDT, freezing the IDE when Rancher was unreachable. It now runs in the background and the HTTP client has timeouts.
- 修复连通性检查在 EDT 上同步发送网络请求、Rancher 不可达时卡死 IDE 的问题；现在改为后台执行，并为 HTTP 客户端补齐超时。
- `SettingUtil` discarded the result of `replace()`, producing malformed URLs such as `https://https://host` and duplicating the `Bearer` prefix.
- 修复 `SettingUtil` 丢弃 `replace()` 返回值导致 URL 变成 `https://https://host`、以及 `Bearer` 前缀被重复拼接的问题。
- A new `OkHttpClient` (and trust manager) was created for every request; it is now a shared singleton.
- 修复每次请求都新建 `OkHttpClient`（含 TrustManager）的问题，改为共享单例。
- Removed a leftover template listener that logged a warning every time the IDE window gained focus.
- 移除模板残留监听器，它会在每次 IDE 窗口获得焦点时写一条警告日志。
- Plugin settings no longer fail to open due to a duplicated `ContentFactory.SERVICE` API usage.
- 修复 `ContentFactory.SERVICE` 用法导致的设置界面问题。

## [1.0.0] - 2025-01-15

### Added
- Implemented basic functionality for Rancher integration, including:
    - Re-deploy applications to Rancher clusters.
    - View real-time logs from Docker containers.
    - Open remote shells for debugging and troubleshooting.
- 实现了 Rancher 集成的基本功能，包括：
    - 重新部署应用程序到 Rancher 集群。
    - 查看 Docker 容器的实时日志。
    - 打开远程 Shell 进行调试和故障排除。

## [1.0.1] - 2025-01-17

### Changed
- Improved configuration validation logic to ensure Rancher server address and API key are correctly formatted and accessible.
- 改进了配置校验逻辑，确保 Rancher 服务器地址和 API 密钥格式正确且可访问。

### Fixed
- Fixed an issue where the plugin would fail to load if the Rancher server was unreachable.
- 修复了当 Rancher 服务器无法访问时插件加载失败的问题。

### Known Issues
- Remote shell connection may occasionally time out due to network latency.
- 由于网络延迟，远程 Shell 连接偶尔会超时。

## [1.1.0] - 2025-05-19

### Fixed
- Fixed shell Chinese character encoding issue.
- 修复了shell中的中文字符乱码问题。
- Resolved compatibility and duplicate registration issues.
- 解决了兼容性问题和重复注册问题。
- Fixed multi-project conflict issue.
- 修复了多project冲突问题。
- Fixed data asynchronous processing issue.
- 修复了数据异步处理的问题。

### Added
- Optimized display logic, refresh display, and speed, supports dynamic namespace update.
- 优化了展示逻辑、刷新展示和刷新速度，支持动态更新namespace。
- Added clear functionality.
- 添加了清除功能。
- Enhanced description information.
- 增强了描述信息。
- UI improvements including multiple user interface enhancements.
- UI改进，包括多项用户界面增强功能。
- Supported versions as far back as 2021.1.
- 支持最早到2021.1的版本。

### Changed
- Upgraded several dependencies including:
- 升级了多个依赖项，包括但不限于：
    - JetBrains/qodana-action to 2024.3
    - gradle/actions to 4
    - codecov/codecov-action to 5
    - org.gradle.toolchains.foojay-resolver-convention to 0.9.0
    - org.jetbrains.kotlinx.kover to 0.9.1
    - org.jetbrains.kotlin.jvm to 2.1.20
    - org.jetbrains.intellij.platform to 2.4.0
