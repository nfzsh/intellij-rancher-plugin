package com.github.nfzsh.intellijrancherplugin.mcp

import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.github.nfzsh.intellijrancherplugin.settings.GlobalSettings
import com.github.nfzsh.intellijrancherplugin.util.SettingUtil
import com.github.nfzsh.intellijrancherplugin.settings.ProjectSettings
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager

/**
 * 通过 JetBrains 内置 MCP Server 把 Rancher 信息暴露给在 IDE 内运行的 AI 客户端
 * （Claude Code、Junie 等）。
 *
 * 设计原则：
 * - 默认只暴露**只读**能力，避免 AI 误操作正在运行的集群；
 * - 写操作（重新部署）需用户在设置中显式开启 `allowMcpWrites`；
 * - 鉴权完全复用插件已有的配置，不引入新的凭据存储。
 *
 * 该工具集通过 `plugin.xml` 的 `mcpServer.mcpToolset` 扩展点注册，
 * 仅在 IDE 捆绑了 MCP Server 插件时生效（2025.3+ 默认捆绑）。
 */
class RancherMcpToolset : McpToolset {

    override fun displayName(): String = "Rancher"

    override fun displayDescription(toolName: String): String =
        "Rancher remote cluster tools: $toolName"

    /**
     * 列出当前已配置 Rancher 的项目，以及各项目可见的「集群 / 项目 / 命名空间」。
     * 这是 AI 定位目标环境的入口。
     */
    @McpTool(name = "rancher_list_namespaces", title = "List Rancher namespaces")
    @McpDescription(
        description = """
            Lists Rancher clusters, projects and namespaces visible to the configured API key.
            Call this first to discover valid cluster/project/namespace identifiers.
            Returns one line per namespace in the form: cluster=<id> project=<id> namespace=<name>
        """
    )
    suspend fun listNamespaces(
        @McpDescription(description = "Optional project base path. Omit to use every project with Rancher configured.")
        projectPath: String?
    ): List<String> {
        val projects = resolveProjects(projectPath)
        if (projects.isEmpty()) {
            return listOf("未找到已配置 Rancher 的项目，请先在 Settings > Rancher Plugin Setting 中填写服务器地址与 API Key。")
        }
        val out = mutableListOf<String>()
        projects.forEach { project ->
            val infos = project.service<RancherInfoService>().basicInfo
            if (infos.isEmpty()) {
                out += "[${project.name}] 尚未加载到集群数据，请检查 Rancher 配置或网络连通性。"
            } else {
                infos.forEach { (cluster, projectId, namespace) ->
                    out += "project=${project.name} cluster=$cluster projectId=$projectId namespace=$namespace"
                }
            }
        }
        return out
    }

    /**
     * 列出某个项目下的工作负载（deployment）及其运行中的 Pod。
     */
    @McpTool(name = "rancher_list_workloads", title = "List Rancher workloads and pods")
    @McpDescription(
        description = """
            Lists deployments in a Rancher namespace together with their running pods.
            Use rancher_list_namespaces first to get valid cluster/namespace values.
        """
    )
    suspend fun listWorkloads(
        @McpDescription(description = "Cluster id, e.g. c-abcde or local") cluster: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): List<String> {
        val service = resolveService(projectPath)
            ?: return listOf("未找到已配置 Rancher 的项目。")
        val deployments = service.getDeployments(cluster, namespace)
        if (deployments.isEmpty()) {
            return listOf("命名空间 $namespace 下没有找到 deployment。")
        }
        val pods = service.getPodsByDeployment(cluster, namespace)
        return deployments.map { name ->
            val podList = pods[name].orEmpty()
            "$name (pods: ${if (podList.isEmpty()) "none" else podList.joinToString()})"
        }
    }

    /**
     * 读取 Pod 日志。只读操作，始终可用。
     *
     * 这是排查线上问题最常用的能力：AI 可以直接看到异常堆栈并定位代码。
     */
    @McpTool(name = "rancher_get_pod_logs", title = "Get Rancher pod logs")
    @McpDescription(
        description = """
            Returns recent log lines from a pod. Read-only and always available.
            Useful for diagnosing errors; logs include timestamps.
        """
    )
    suspend fun getPodLogs(
        @McpDescription(description = "Cluster id, e.g. c-abcde or local") cluster: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Pod name") podName: String,
        @McpDescription(description = "Container name; omit for single-container pods") container: String?,
        @McpDescription(description = "Number of most recent lines to return (default 200)") tailLines: Int?,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): String {
        val service = resolveService(projectPath) ?: return "未找到已配置 Rancher 的项目。"
        val logs = service.fetchPodLogs(cluster, namespace, podName, container, tailLines ?: 200)
        return logs.ifBlank { "该 Pod 没有日志输出。" }
    }

    /**
     * 从 Pod 下载文件。读写文件属于敏感操作，由 [GlobalSettings.allowMcpWrites] 控制。
     */
    @McpTool(name = "rancher_download_pod_file", title = "Download a file from a Rancher pod")
    @McpDescription(
        description = """
            Downloads a file from inside a pod and saves it into the current project.
            Requires the "allow AI writes" setting to be enabled.
            Returns the local path where the file was saved.
        """
    )
    suspend fun downloadPodFile(
        @McpDescription(description = "Cluster id, e.g. c-abcde or local") cluster: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Pod name") podName: String,
        @McpDescription(description = "Absolute path of the file inside the pod") remotePath: String,
        @McpDescription(description = "Container name; omit for single-container pods") container: String?,
        @McpDescription(description = "Project-relative path to save to, e.g. .rancher/pod.log") localPath: String,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): String {
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：文件下载属于写操作，请在 Settings > Rancher Plugin Setting 中开启后重试。"
        }
        val project = resolveProjects(projectPath).firstOrNull()
            ?: return "未找到已配置 Rancher 的项目。"
        val service = project.service<RancherInfoService>()
        val bytes = service.downloadFileFromPod(cluster, namespace, podName, remotePath, container)
            ?: return "下载失败，请检查路径是否存在、容器是否包含 tar 命令。"

        val target = resolveLocalPath(project, localPath) ?: return "本地路径非法：$localPath"
        return try {
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
            "已保存到 ${target.absolutePath}（${bytes.size} 字节）"
        } catch (e: Exception) {
            "写入本地文件失败：${e.message}"
        }
    }

    /**
     * 上传文件到 Pod。同样受写开关控制。
     */
    @McpTool(name = "rancher_upload_pod_file", title = "Upload a file into a Rancher pod")
    @McpDescription(
        description = """
            Uploads a file from the current project into a pod.
            Requires the "allow AI writes" setting to be enabled.
        """
    )
    suspend fun uploadPodFile(
        @McpDescription(description = "Cluster id, e.g. c-abcde or local") cluster: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Pod name") podName: String,
        @McpDescription(description = "Absolute target directory inside the pod, e.g. /tmp") remoteDir: String,
        @McpDescription(description = "Project-relative path of the file to upload") localPath: String,
        @McpDescription(description = "Container name; omit for single-container pods") container: String?,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): String {
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：文件上传属于写操作，请在 Settings > Rancher Plugin Setting 中开启后重试。"
        }
        val project = resolveProjects(projectPath).firstOrNull()
            ?: return "未找到已配置 Rancher 的项目。"
        val source = resolveLocalPath(project, localPath) ?: return "本地路径非法：$localPath"
        if (!source.isFile) return "本地文件不存在：$localPath"

        val service = project.service<RancherInfoService>()
        val ok = service.uploadFileToPod(
            cluster, namespace, podName, remoteDir, source.name, source.readBytes(), container
        )
        return if (ok) "已上传 ${source.name} 到 $remoteDir" else "上传失败，请检查目录权限与容器内是否包含 tar 命令。"
    }

    /**
     * 读取某个 deployment 的完整 YAML。
     */
    @McpTool(name = "rancher_get_deployment_yaml", title = "Get Rancher deployment YAML")
    @McpDescription(
        description = """
            Returns the full YAML definition of a deployment, useful for reviewing image tags,
            resource limits and environment variables before proposing changes.
        """
    )
    suspend fun getDeploymentYaml(
        @McpDescription(description = "Cluster id, e.g. c-abcde") cluster: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Deployment name") deploymentName: String,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): String {
        val service = resolveService(projectPath) ?: return "未找到已配置 Rancher 的项目。"
        return service.getDeploymentDetail(Triple(cluster, "", namespace), deploymentName)
            .ifEmpty { "返回为空，请检查集群/命名空间/工作负载名称以及 API Key 权限。" }
    }

    /**
     * 重新部署（滚动重启）。写操作，需用户在设置中显式开启。
     */
    @McpTool(name = "rancher_redeploy", title = "Redeploy a Rancher deployment")
    @McpDescription(
        description = """
            Triggers a redeploy (rolling restart) of a deployment.
            This is a WRITE operation affecting a running environment and is disabled unless the user
            enables "允许 AI 触发重新部署" in the Rancher plugin settings.
        """
    )
    suspend fun redeploy(
        @McpDescription(description = "Rancher project id, e.g. c-abcde:p-xyz12") projectId: String,
        @McpDescription(description = "Namespace name") namespace: String,
        @McpDescription(description = "Deployment name") deploymentName: String,
        @McpDescription(description = "Optional project base path") projectPath: String?
    ): String {
        val service = resolveService(projectPath) ?: return "未找到已配置 Rancher 的项目。"
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：MCP 重新部署处于关闭状态。请先在 Settings > Rancher Plugin Setting 中开启后重试。"
        }
        val cluster = projectId.substringBefore(':')
        val ok = service.redeploy(deploymentName, Triple(cluster, projectId, namespace))
        return if (ok) "已触发 $namespace/$deploymentName 的重新部署。"
        else "重新部署失败，请检查权限以及该工作负载是否仍然存在。"
    }

    /**
     * 挑选目标项目：优先按路径精确匹配，否则退回第一个已配置 Rancher 的项目。
     *
     * 这里刻意不依赖 MCP 的内部上下文 API，只用稳定的 ProjectManager，
     * 避免 IDE 版本升级时因内部 API 变动而崩溃。
     */
    private fun resolveProjects(projectPath: String?): List<Project> {
        val all = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        val candidates = if (projectPath.isNullOrBlank()) all else all.filter {
            it.basePath?.replace('\\', '/')?.endsWith(projectPath.trim().replace('\\', '/')) == true
        }
        val withRancher = candidates.filter { hasRancherConfigured(it) }
        if (withRancher.isNotEmpty()) return withRancher
        // 配置可能还没加载完，退回第一个打开的项目，让工具给出更具体的提示
        return candidates.take(1)
    }

    private fun resolveService(projectPath: String?): RancherInfoService? =
        resolveProjects(projectPath).firstOrNull()?.let { it.service<RancherInfoService>() }

    /**
     * 把「项目相对路径」解析成绝对路径，并拒绝越出项目根目录的路径。
     *
     * 上传/下载会被 AI 调用，必须防止 `../` 穿越写到项目外的位置。
     */
    private fun resolveLocalPath(project: Project, relativePath: String): java.io.File? {
        val base = project.basePath ?: return null
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) return null
        val baseDir = java.io.File(base).canonicalFile
        val target = java.io.File(baseDir, normalized).canonicalFile
        // 必须仍在项目根目录内
        if (!target.path.startsWith(baseDir.path + java.io.File.separator)) return null
        return target
    }

    private fun hasRancherConfigured(project: Project): Boolean {
        val projectSettings = ProjectSettings.getInstance(project)
        val host = SettingUtil.getHost(GlobalSettings.instance.rancherHost, projectSettings.rancherHost)
        val key = SettingUtil.getApiKey(GlobalSettings.instance.rancherApiKey, projectSettings.rancherApiKey)
        return host.isNotBlank() && key.isNotBlank()
    }
}
