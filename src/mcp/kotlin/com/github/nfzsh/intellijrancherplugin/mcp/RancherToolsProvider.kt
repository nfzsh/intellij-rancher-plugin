package com.github.nfzsh.intellijrancherplugin.mcp

import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.github.nfzsh.intellijrancherplugin.settings.GlobalSettings
import com.github.nfzsh.intellijrancherplugin.settings.ProjectSettings
import com.github.nfzsh.intellijrancherplugin.util.SettingUtil
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolCallResultContent
import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolSchema
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject as KotlinJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 通过 `mcpToolsProvider` 扩展点手动注册 Rancher 的 MCP 工具。
 *
 * ## 为什么不用注解式的 `mcpToolset`
 *
 * 注解式工具集依赖 Kotlin 反射（`KFunction.getAnnotations()`）在运行时扫描方法。
 * 实测在通过 `mcpToolset` 注册后，工具始终未出现在 `tools/list` 中，
 * 而调试验证接口、注解定义均与内置工具集一致 —— 属于难以定位的加载/扫描问题。
 *
 * 因此这里改为**手动构造 [McpTool] 列表**：不依赖任何反射，
 * 参数校验与分发都在本类内完成，行为完全可控。
 */
class RancherToolsProvider : McpToolsProvider {

    override fun getTools(): List<McpTool> = buildList {
        add(tool(
            name = "rancher_list_namespaces",
            title = "List Rancher namespaces",
            description = "Lists Rancher clusters, projects and namespaces visible to the configured API key. " +
                "Call this first to discover valid cluster/namespace values.",
            properties = emptyMap(),
            required = emptySet()
        ) { _, _ -> listNamespaces() })

        add(tool(
            name = "rancher_list_workloads",
            title = "List Rancher workloads and pods",
            description = "Lists deployments in a namespace together with their running pods.",
            properties = mapOf(
                "cluster" to prop("string", "Cluster id, e.g. c-abcde or local"),
                "namespace" to prop("string", "Namespace name")
            ),
            required = setOf("cluster", "namespace")
        ) { args, _ ->
            listWorkloads(args.str("cluster"), args.str("namespace"))
        })

        add(tool(
            name = "rancher_get_deployment_yaml",
            title = "Get Rancher deployment YAML",
            description = "Returns the full YAML definition of a deployment.",
            properties = mapOf(
                "cluster" to prop("string", "Cluster id"),
                "namespace" to prop("string", "Namespace"),
                "deploymentName" to prop("string", "Deployment name")
            ),
            required = setOf("cluster", "namespace", "deploymentName")
        ) { args, _ ->
            deploymentYaml(args.str("cluster"), args.str("namespace"), args.str("deploymentName"))
        })

        add(tool(
            name = "rancher_get_pod_logs",
            title = "Get Rancher pod logs",
            description = "Returns recent log lines from a pod. Read-only.",
            properties = mapOf(
                "cluster" to prop("string", "Cluster id"),
                "namespace" to prop("string", "Namespace"),
                "podName" to prop("string", "Pod name"),
                "tailLines" to prop("number", "Number of most recent lines (default 200)")
            ),
            required = setOf("cluster", "namespace", "podName")
        ) { args, _ ->
            podLogs(args.str("cluster"), args.str("namespace"), args.str("podName"), args.int("tailLines") ?: 200)
        })

        add(tool(
            name = "rancher_download_pod_file",
            title = "Download a file from a pod",
            description = "Downloads a file from a pod to the project directory. Requires write access to be enabled.",
            properties = mapOf(
                "cluster" to prop("string", "Cluster id"),
                "namespace" to prop("string", "Namespace"),
                "podName" to prop("string", "Pod name"),
                "remotePath" to prop("string", "Absolute file path inside the pod"),
                "localPath" to prop("string", "Project-relative path to save to")
            ),
            required = setOf("cluster", "namespace", "podName", "remotePath", "localPath")
        ) { args, project ->
            downloadFile(project, args.str("cluster"), args.str("namespace"), args.str("podName"),
                args.str("remotePath"), args.str("localPath"))
        })

        add(tool(
            name = "rancher_upload_pod_file",
            title = "Upload a file into a pod",
            description = "Uploads a project file into a pod. Requires write access to be enabled.",
            properties = mapOf(
                "cluster" to prop("string", "Cluster id"),
                "namespace" to prop("string", "Namespace"),
                "podName" to prop("string", "Pod name"),
                "remoteDir" to prop("string", "Target directory inside the pod"),
                "localPath" to prop("string", "Project-relative path of the file to upload")
            ),
            required = setOf("cluster", "namespace", "podName", "remoteDir", "localPath")
        ) { args, project ->
            uploadFile(project, args.str("cluster"), args.str("namespace"), args.str("podName"),
                args.str("remoteDir"), args.str("localPath"))
        })

        add(tool(
            name = "rancher_redeploy",
            title = "Redeploy a Rancher deployment",
            description = "Triggers a rolling restart. Write operation; disabled unless explicitly enabled in settings.",
            properties = mapOf(
                "projectId" to prop("string", "Rancher project id, e.g. c-abcde:p-xyz12"),
                "namespace" to prop("string", "Namespace"),
                "deploymentName" to prop("string", "Deployment name")
            ),
            required = setOf("projectId", "namespace", "deploymentName")
        ) { args, _ ->
            redeploy(args.str("projectId"), args.str("namespace"), args.str("deploymentName"))
        })

        add(tool(
            name = "rancher_ping",
            title = "Ping the Rancher plugin",
            description = "Health check. Returns a short status string.",
            properties = emptyMap(),
            required = emptySet()
        ) { _, _ -> "rancher-plugin-ok" })
    }

    // ---------------- 工具实现 ----------------

    private fun listNamespaces(): String {
        val projects = resolveProjects()
            .filter { hasRancherConfigured(it) }
        if (projects.isEmpty()) {
            return "未找到已配置 Rancher 的项目，请先在 Settings > Rancher Plugin Setting 中填写服务器地址与 API Key。"
        }
        val lines = mutableListOf<String>()
        projects.forEach { project ->
            val infos = project.getService(RancherInfoService::class.java).basicInfo
            if (infos.isEmpty()) {
                lines += "[${project.name}] 尚未加载到集群数据。"
            } else {
                infos.forEach { (cluster, projectId, namespace) ->
                    lines += "project=${project.name} cluster=$cluster projectId=$projectId namespace=$namespace"
                }
            }
        }
        return lines.joinToString("\n")
    }

    private fun listWorkloads(cluster: String, namespace: String): String {
        val service = resolveService() ?: return "未找到已配置 Rancher 的项目。"
        val deployments = service.getDeployments(cluster, namespace)
        if (deployments.isEmpty()) return "命名空间 $namespace 下没有 deployment。"
        val pods = service.getPodsByDeployment(cluster, namespace)
        return deployments.joinToString("\n") { name ->
            val list = pods[name].orEmpty()
            "$name (pods: ${if (list.isEmpty()) "none" else list.joinToString()})"
        }
    }

    private fun deploymentYaml(cluster: String, namespace: String, deploymentName: String): String {
        val service = resolveService() ?: return "未找到已配置 Rancher 的项目。"
        return service.getDeploymentDetail(Triple(cluster, "", namespace), deploymentName)
            .ifEmpty { "返回为空，请检查名称与权限。" }
    }

    private fun podLogs(cluster: String, namespace: String, podName: String, tailLines: Int): String {
        val service = resolveService() ?: return "未找到已配置 Rancher 的项目。"
        return service.fetchPodLogs(cluster, namespace, podName, null, tailLines)
            .ifBlank { "该 Pod 没有日志输出。" }
    }

    private fun downloadFile(
        project: Project?, cluster: String, namespace: String,
        podName: String, remotePath: String, localPath: String
    ): String {
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：文件下载属于写操作，请在 Settings 中开启「允许 AI 客户端执行写操作」。"
        }
        val target = project ?: resolveProjects().firstOrNull() ?: return "未找到 Rancher 项目。"
        val service = target.getService(RancherInfoService::class.java)
        val bytes = service.downloadFileFromPod(cluster, namespace, podName, remotePath)
            ?: return "下载失败，请检查路径与容器内是否有 cat/tar。"
        val file = resolveLocalPath(target, localPath) ?: return "本地路径非法：$localPath"
        return try {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            "已保存到 ${file.absolutePath}（${bytes.size} 字节）"
        } catch (e: Exception) {
            "写入失败：${e.message}"
        }
    }

    private fun uploadFile(
        project: Project?, cluster: String, namespace: String,
        podName: String, remoteDir: String, localPath: String
    ): String {
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：文件上传属于写操作，请在 Settings 中开启「允许 AI 客户端执行写操作」。"
        }
        val target = project ?: resolveProjects().firstOrNull() ?: return "未找到 Rancher 项目。"
        val source = resolveLocalPath(target, localPath) ?: return "本地路径非法：$localPath"
        if (!source.isFile) return "本地文件不存在：$localPath"
        val service = target.getService(RancherInfoService::class.java)
        val ok = service.uploadFileToPod(cluster, namespace, podName, remoteDir, source.name, source.readBytes())
        return if (ok) "已上传 ${source.name} 到 $remoteDir" else "上传失败，请检查目录权限与容器内是否有 tar。"
    }

    private fun redeploy(projectId: String, namespace: String, deploymentName: String): String {
        if (!GlobalSettings.instance.allowMcpWrites) {
            return "已拒绝：重新部署属于写操作，请在 Settings 中开启「允许 AI 客户端执行写操作」。"
        }
        val service = resolveService() ?: return "未找到已配置 Rancher 的项目。"
        val cluster = projectId.substringBefore(':')
        return if (service.redeploy(deploymentName, Triple(cluster, projectId, namespace))) {
            "已触发 $namespace/$deploymentName 的重新部署。"
        } else {
            "重新部署失败，请检查权限与工作负载是否存在。"
        }
    }

    // ---------------- 工具构造 ----------------

    /** 单个工具的参数定义 */
    private data class Prop(val type: String, val description: String)

    private fun prop(type: String, description: String) = Prop(type, description)

    private fun tool(
        name: String,
        title: String,
        description: String,
        properties: Map<String, Prop>,
        required: Set<String>,
        handler: suspend (Args, Project?) -> String
    ): McpTool {
        val schemaProps = buildJsonObject {
            properties.forEach { (key, p) ->
                put(key, buildJsonObject {
                    put("type", JsonPrimitive(p.type))
                    put("description", JsonPrimitive(p.description))
                })
            }
        }
        // 位置传参：避免依赖 IDE 版本间的参数名差异
        // (name, title, description, fullyQualifiedName, category, definitionsPath,
        //  inputSchema, outputSchema, annotations)
        val descriptor = McpToolDescriptor(
            name,
            title,
            description,
            "rancher.$name",
            McpToolCategory("Rancher", "rancher", false, false, null, null),
            "",
            McpToolSchema.ofPropertiesSchema(
                schemaProps,
                required,
                emptyMap<String, JsonElement>(),
                ""
            ),
            McpToolSchema.ofPropertiesSchema(
                buildJsonObject {},
                emptySet(),
                emptyMap<String, JsonElement>(),
                ""
            ),
            null
        )
        return object : McpTool {
            override val descriptor: McpToolDescriptor get() = descriptor

            override suspend fun call(args: KotlinJsonObject): McpToolCallResult {
                val parsed = Args(args)
                val project = currentProject()
                return try {
                    val text = handler(parsed, project)
                    McpToolCallResult(
                        content = arrayOf(McpToolCallResultContent.Text(text)),
                        structuredContent = null,
                        isError = false
                    )
                } catch (e: Exception) {
                    thisLogger().warn("Rancher MCP tool $name failed", e)
                    McpToolCallResult(
                        content = arrayOf(McpToolCallResultContent.Text("执行失败：${e.message}")),
                        structuredContent = null,
                        isError = true
                    )
                }
            }
        }
    }

    /** 参数读取包装，处理缺失与类型转换 */
    private class Args(private val obj: KotlinJsonObject) {
        fun str(key: String): String =
            (obj[key] as? JsonPrimitive)?.content ?: ""

        fun int(key: String): Int? =
            (obj[key] as? JsonPrimitive)?.content?.toIntOrNull()
    }

    // ---------------- 上下文解析 ----------------

    /**
     * 取当前应该使用的项目。
     *
     * MCP 调用发生在项目上下文里，但拿不到调用方的 Project 时退回第一个已配置的项目。
     */
    private fun currentProject(): Project? =
        resolveProjects().firstOrNull { hasRancherConfigured(it) }
            ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }

    private fun resolveService(): RancherInfoService? =
        currentProject()?.let { it.getService(RancherInfoService::class.java) }

    private fun resolveProjects(): List<Project> =
        ProjectManager.getInstance().openProjects.filter { !it.isDisposed }

    private fun hasRancherConfigured(project: Project): Boolean {
        val ps = ProjectSettings.getInstance(project)
        val host = SettingUtil.getHost(GlobalSettings.instance.rancherHost, ps.rancherHost)
        val key = SettingUtil.getApiKey(GlobalSettings.instance.rancherApiKey, ps.rancherApiKey)
        return host.isNotBlank() && key.isNotBlank()
    }

    private fun resolveLocalPath(project: Project, relativePath: String): java.io.File? {
        val base = project.basePath ?: return null
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) return null
        val baseDir = java.io.File(base).canonicalFile
        val target = java.io.File(baseDir, normalized).canonicalFile
        if (!target.path.startsWith(baseDir.path + java.io.File.separator)) return null
        return target
    }
}
