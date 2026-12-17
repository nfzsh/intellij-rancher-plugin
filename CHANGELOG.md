<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# intellij-rancher-plugin Changelog
# intellij-rancher-plugin 更新日志

## [Unreleased]

### Added
- Initial scaffold created from [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template).
- 基于 [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template) 创建初始项目脚手架。



## [1.2.4] - 2026-12-17

### Changed
- **按 IDE 主版本拆分两个发布构建**（由 GitHub Actions 自动构建、验证并发布，Marketplace 按 IDE 版本自动下发）：
  - `1.2.4`：`since-build=233`、`until-build=262.*`，覆盖 IntelliJ IDEA 2023.3 – 2026.2，不含 MCP。
  - `1.2.4-263`：`since-build=263`、`until-build=263.*`，覆盖 IntelliJ IDEA 2026.3+，包含 MCP 工具集。
  - 默认构建不再携带 MCP 类与扩展声明，避免在存在旧版 `com.intellij.mcpServer` 的 IDE 上加载不兼容实现。
  - `./gradlew buildPlugin -PenableMcp=true` 会自动切换平台、兼容范围与版本号。
- 工具窗口工厂改用 Java 实现，消除 Kotlin 为旧式接口默认方法生成的桥接覆写，Plugin Verifier 不再报告 `INTERNAL_API_USAGES` 问题。

### Fixed
- **修复合盖唤醒/断网瞬间弹出“加载内容失败: 请检查您的设置”模态框**：
  - 适配层新增 `lastLoadSucceeded` 标记，区分「服务端确实返回空拓扑」与「网络失败兜底返回空列表」；
    全部请求失败时 `fetchInfoSync()` 返回 null，不再把空列表写回缓存。
  - 周期刷新仅在拓扑实际变化时发布 `RancherDataLoaded` 事件，避免每 60 秒无意义重建整棵树。
  - 工具窗口加载失败改为状态栏提示，不再弹出模态错误框；网络恢复后下一次刷新自动成功。
  - 工具窗口初始化时若已有拓扑则立即渲染，避免晚于首次加载创建时一直停在加载中。

## [1.2.3] - 2025-12-07

### Changed
- **迁移到 `EditorNotificationProvider`**，替换已废弃的 `EditorNotifications.Provider`。
  新接口在 2023.3 起即可用，返回 `Function<FileEditor, JComponent>`，
  返回 null 表示不显示通知栏。旧接口在 233–263 整个区间都被标记为 deprecated。
- 移除随之失效的 `DeploymentEditorKeys.KEY` 常量。

### Notes
- 剩余 warning 绝大多数是 Kotlin 为接口默认方法自动生成的桥接方法
  （`getAnchor` / `getIcon` / `manage` 等），源码中并未实现它们，
  除非改写为 Java 类否则无法消除，不影响运行。
- `ActionToolbar.updateActionsImmediately()` 保留：替代品 `updateActionsAsync()`
  自 2024.1 才提供，改用会导致 2023.3 崩溃。

## [1.2.2] - 2025-12-07

### Fixed
- **移除 kotlinx.coroutines 依赖**，修复在 2023.3 – 2024.3 上的 `NoSuchClassError`。
  项目树曾用 `runBlocking + async` 并发拉取命名空间，编译器生成的字节码引用了
  `SpillingKt` —— 这是 coroutines 1.10.x 才有的内部类，IDE 内置版本没有。
  现改用平台的 `AppExecutorUtil`，不引入任何协程依赖。

### Changed
- 构建配置移除 `compileOnly(libs.coroutines)`，产物中不再有任何协程引用。

### Verified
- 1.2.1 兼容性验证仅剩 1 个问题（`SpillingKt`），其余版本全部为「Compatible / 无问题」
- 本版已消除该问题，理论上 2023.3 – 2026.3 全绿

## [1.2.1] - 2025-12-07

### Fixed
- **修正兼容性声明**：`since-build` 由 231 改为 233（2023.3）。
  1.2.0 在 2023.1 上会因 `NoSuchMethodError` 无法加载，原因是产物用 2026.3 平台编译，
  字节码绑定了高版本才有的接口实现。
- **改用最低支持版本编译**：编译目标由 2026.3.1 改为 2023.3.8，
  产物天然兼容 233+，不再需要在每个版本上单独适配。
- 把 9 处 `project.service<T>()` 换成 `getService(Class)`。
  前者是较新平台才有的 Kotlin 扩展，在 2023.1 上会调用不存在的
  `ServicesKt.serviceNotFoundError`。

### Changed
- **MCP 功能改为可选构建**：源码移至 `src/mcp/kotlin`，默认不参与编译打包。
  原因：MCP Server 的 API 在 2026.2 → 2026.3 之间被整体重写
  （`McpToolCategory` / `McpToolsProvider` 在 262 中不存在，
  `McpToolDescriptor` 构造参数也不同），绑定 263 签名的字节码在 262 及以下无法运行。
  需要 MCP 时用 `./gradlew buildPlugin -PenableMcp=true -PplatformVersion=2026.3.1`。

### Known Notes
- 默认构建覆盖 IntelliJ IDEA 2023.3 – 2026.3，**不含 MCP 功能**。
- MCP 版本需单独构建，仅支持 2026.3+。

## [1.2.0] - 2025-12-07

> 首个完整适配 2026.3 的版本：让插件在新 IDE 上可用，并补齐日常运维最常用的 Pod 文件操作。

### Added

**IDE 兼容**
- 支持 IntelliJ IDEA 2023.1 – 2026.3（`since-build=231`，`until-build=263.*`）。
- 构建目标 2026.3.1，产物为 Java 17 字节码，老版本 IDE 仍可加载。

**Pod 文件操作**
- Pod 文件浏览器：下载前先读取容器内真实目录结构，逐层浏览，自动定位到容器工作目录（如 `/app`）。
- 直接下载：把文件二进制原样取回。
- 压缩下载 (tar.gz)：支持文件夹递归打包，普通文件也可压缩传输（日志类通常能压到 1/10）。
- 文件上传：选本地文件后，用同一个浏览器选择 Pod 内目标目录。
- 对话框全部使用 IDE 原生组件（`FileChooser` / `FileSaverDialog` / `JBList` / `JBPanel`），跟随主题。

**MCP 集成**
- 通过 IDE 内置 MCP Server 暴露 8 个工具：命名空间、工作负载、Deployment YAML、Pod 日志、文件下载/上传、重新部署、健康检查。
- 写操作（重新部署、文件上传下载）默认关闭，需在设置中显式开启。

**其他**
- API 版本自适应：优先走 Kubernetes 代理（`/k8s/clusters/...`），失败自动回落 Norman v3，兼容 Rancher 2.7–2.16。
- API Token 有效期监控：过期或临期时在 IDE 内提醒，可直接跳转设置。

### Changed
- 构建链升级：Gradle 9.9.3、IntelliJ Platform Gradle Plugin 2.20.1、Kotlin 2.4.21，目标平台 2026.3.1。
- 产物字节码固定为 Java 17，兼容 2023.1+ 各版本 IDE 的 JBR。
- 用平台自带的 Gson 替代 Jackson，移除未声明依赖。
- deployment / pod 等 Kubernetes 原生资源改走版本无关的 `apis/apps/v1` 路径，不再依赖 legacy v3。

### Fixed
- 自动刷新从未生效：定时任务会取消自己刚排入的刷新；现在单次刷新与定时刷新使用独立 Alarm。
- 项目树加载产生 N×M 次重复请求，且 deployment 被错误挂到项目下每个命名空间。
- 连通性检查在 EDT 上同步发请求，Rancher 不可达时卡死 IDE；改为后台执行并补齐超时。
- `SettingUtil` 丢弃 `replace()` 返回值，导致 URL 变成 `https://https://host`、`Bearer` 前缀重复拼接。
- 每次请求都新建 `OkHttpClient`（含 TrustManager），改为共享单例。
- Pod→Deployment 归属解析错误：直接截断 ReplicaSet 名字会得到错误的 Deployment 名。
- `ownerReferences` 为 null 时抛 `ClassCastException`，导致项目树加载失败。
- exec 成功状态被误判为失败：Kubernetes 在命令成功时也会发送 channel 3 的 Success 状态。
- v4 exec 协议下 `tar` 读 stdin 等待 EOF，导致上传失败；现按协商到的子协议区分处理。
- 移除模板残留监听器，它会在每次 IDE 窗口获得焦点时写警告日志。
- 修复 `ContentFactory.SERVICE` 用法导致的设置界面问题。
- 下载对话框选中文件后「确定」按钮仍为禁用状态。

### Known Notes
- MCP 功能需 IDE 捆绑 MCP Server（2025.3+）；更早的 IDE 会跳过该扩展，其余功能不受影响。
- Pod 内 exec 受 Rancher 服务端 `pod-shell` 特性开关控制（默认开启）。
- 文件上传/下载依赖容器内 `tar`；下载优先尝试 `cat`，最小化镜像可能缺失这些命令。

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
