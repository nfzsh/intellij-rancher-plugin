package com.github.nfzsh.intellijrancherplugin.services

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.github.nfzsh.intellijrancherplugin.api.K8sResourceParser
import com.github.nfzsh.intellijrancherplugin.api.RancherApiAdapter
import com.github.nfzsh.intellijrancherplugin.api.RancherHttpResponse
import com.github.nfzsh.intellijrancherplugin.listeners.ConfigChangeListener
import com.github.nfzsh.intellijrancherplugin.listeners.ConfigChangeNotifier
import com.github.nfzsh.intellijrancherplugin.listeners.RancherDataLoadedNotifier
import com.github.nfzsh.intellijrancherplugin.settings.Settings
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.terminal.JBTerminalWidget
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.intellij.util.Alarm
import com.jediterm.terminal.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.yaml.snakeyaml.Yaml
import java.awt.Dimension
import java.io.*
import java.security.cert.X509Certificate
import java.time.*
import java.util.*
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

@Service(Service.Level.PROJECT)
class RancherInfoService(private val project: Project) : Disposable {

    // 集群信息缓存
    @Volatile
    var basicInfo: MutableList<Triple<String, String, String>> = mutableListOf()

    /** 单次刷新用的 Alarm：用户在设置中改配置时用它立即刷新一次 */
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    /** 定时轮询用的独立 Alarm，与单次刷新互不取消 */
    private val autoRefreshAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    /** 防止自动刷新与手动刷新并发拉取，避免重复请求把 UI 冲掉 */
    private val refreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        // 仅注册配置变更监听器，不立即加载
        val connection = project.messageBus.connect(this)
        connection.subscribe(ConfigChangeNotifier.topic, object : ConfigChangeListener {
            override fun onConfigChanged() {
                refreshAsync()
            }
        })
    }

    /** 懒加载入口：首次调用时触发异步加载 */
    fun ensureLoaded() {
        if (basicInfo.isEmpty()) refreshAsync()
    }

    /** 对外暴露刷新接口 */
    fun refreshAsync() {
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({ doRefresh() }, 0)
    }

    /**
     * 执行一次真正的刷新。
     *
     * 说明：原实现里 `startAutoRefresh` 先调用 `refreshAsync()`（其内部会排一个 0 延迟任务），
     * 紧接着又调用 `cancelAllRequests()`，会把刚排进去的任务取消掉，
     * 导致定时刷新实际上从未生效。现在拆成独立 Alarm + 独立方法，两者不再互相取消。
     */
    private fun doRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val info = fetchInfoSync()
                if (info == null) {
                    // 网络抖动 / 休眠唤醒瞬间拉取失败：保留旧数据，也不发布加载完成事件。
                    // 否则空拓扑会被 UI 当成「设置错误」，唤醒时弹模态框。
                    return@executeOnPooledThread
                }
                ApplicationManager.getApplication().invokeLater {
                    val previous = basicInfo
                    basicInfo = info
                    // 仅在拓扑真正变化时通知 UI，避免每 60 秒无意义地重建整棵树。
                    if (info != previous) {
                        project.messageBus.syncPublisher(RancherDataLoadedNotifier.TOPIC).onDataLoaded()
                    }
                }
            } catch (e: Exception) {
                thisLogger().warn("Failed to refresh Rancher info", e)
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    /** 启动定时刷新（默认 60s） */
    fun startAutoRefresh(intervalMillis: Long = 60_000L) {
        autoRefreshAlarm.cancelAllRequests()
        scheduleAutoRefresh(intervalMillis)
    }

    private fun scheduleAutoRefresh(intervalMillis: Long) {
        autoRefreshAlarm.addRequest({
            try {
                doRefresh()
            } finally {
                // 重新排下一次，保证即使本次刷新抛异常轮询也不会中断
                scheduleAutoRefresh(intervalMillis)
            }
        }, intervalMillis)
    }

    /**
     * 加载集群/项目/命名空间拓扑。
     *
     * 通过 [RancherApiAdapter] 自适应：优先 K8s 代理，探测失败自动回落 v3，
     * 让同一份代码同时兼容新老 Rancher（v3 在官方已属 legacy，不保证向后兼容）。
     *
     * @return 成功时返回拓扑（可能为空）；所有请求都失败时返回 null，调用方据此保留旧数据。
     */
    private fun fetchInfoSync(): MutableList<Triple<String, String, String>>? {
        val adapter = RancherApiAdapter { path -> getJsonResponse(path) ?: RancherHttpResponse(0, "") }
        return try {
            val namespaces = adapter.loadTopology()
            if (!adapter.lastLoadSucceeded) {
                thisLogger().warn("Failed to load Rancher topology via ${adapter.flavor}: no successful response")
                return null
            }
            val result = namespaces.mapTo(mutableListOf()) { ns ->
                Triple(ns.cluster, ns.projectId, ns.namespace)
            }
            thisLogger().info("Rancher topology loaded via ${adapter.flavor}: ${result.size} namespaces")
            result
        } catch (e: Exception) {
            thisLogger().warn("Failed to load Rancher topology", e)
            null
        }
    }

    /* ------------------ 以下为原逻辑，仅改为同步版本 ------------------ */

    /**
     * 一次性取出某个命名空间下的全部 deployment 名称走 Kubernetes API。
     *
     * 注意两个问题：
     * 1. 原实现走 `/v3/project/{id}/deployments`（legacy，官方不保证兼容），
     *    且返回的是**整个项目**的 deployment，被上层挂到了项目下每个命名空间上，属于数据错位；
     * 2. 现在是按命名空间取数，既修正错位，又迁移到版本无关的 K8s 路径。
     */
    fun getDeployments(cluster: String, namespace: String): MutableList<String> {
        val resp = try {
            getJsonResponse("/k8s/clusters/$cluster/apis/apps/v1/namespaces/$namespace/deployments")
        } catch (e: Exception) {
            thisLogger().debug("List deployments of $namespace failed", e)
            return mutableListOf()
        }
        return K8sResourceParser.parseDeploymentNames(resp?.body).toMutableList()
    }

    /**
     * 一次性取出某个命名空间下「deployment 名称 → 运行中的 Pod 列表」。
     *
     * 同样迁移到 Kubernetes API。Pod 的归属需要 Pod → ReplicaSet → Deployment 两跳，
     * 这里对 ReplicaSet 查询做去重缓存，避免每个 Pod 各查一次。
     *
     * 解析细节见 [K8sResourceParser]（纯函数，有真实数据回归测试）。
     */
    fun getPodsByDeployment(cluster: String, namespace: String): Map<String, List<String>> {
        val resp = try {
            getJsonResponse("/k8s/clusters/$cluster/api/v1/namespaces/$namespace/pods")
        } catch (e: Exception) {
            thisLogger().debug("List pods of $namespace failed", e)
            return emptyMap()
        }

        // ReplicaSet 名 → Deployment 名，同一命名空间内复用
        val replicaSetCache = mutableMapOf<String, String?>()
        val result = LinkedHashMap<String, MutableList<String>>()
        K8sResourceParser.parseRunningPodsByOwner(resp?.body).forEach { (owner, pods) ->
            // owner 是 ReplicaSet 名时，需要再查一次拿到真正的 Deployment 名。
            // 不能简单截掉末尾 hash：`sds-ai-center-6684d9cbfb` 去掉最后一段会得到错误名字。
            val deploymentName = replicaSetCache.getOrPut(owner) {
                resolveDeploymentOfReplicaSet(cluster, namespace, owner)
            } ?: owner
            result.getOrPut(deploymentName) { mutableListOf() }.addAll(pods)
        }
        return result
    }

    /**
     * 通过 ReplicaSet 的 ownerReferences 找到其所属 Deployment。
     *
     * ReplicaSet 上带有 `ownerReferences[0].name`，直接就是 Deployment 名，无需从名字里猜 hash。
     */
    private fun resolveDeploymentOfReplicaSet(
        cluster: String,
        namespace: String,
        replicaSetName: String
    ): String? {
        val resp = try {
            getJsonResponse(
                "/k8s/clusters/$cluster/apis/apps/v1/namespaces/$namespace/replicasets/$replicaSetName"
            )
        } catch (_: Exception) {
            null
        } ?: return null
        return K8sResourceParser.parseDeploymentOfReplicaSet(resp.body)
    }

    fun getDeploymentDetail(
        basicInfo: Triple<String, String, String>,
        deploymentName: String
    ): String = getYamlDataSync(
        "/k8s/clusters/${basicInfo.first}/apis/apps/v1/namespaces/${basicInfo.third}/deployments/$deploymentName"
    ).orEmpty()

    data class DeploymentUpdateResult(
        val success: Boolean,
        val content: String,
        val statusCode: Int
    )

    fun updateDeployment(
        basicInfo: Triple<String, String, String>,
        deploymentName: String,
        deploymentData: String
    ): DeploymentUpdateResult {
        val (host, key) = getSetting()
        val client = okHttpClient
        val url = "https://${host.trimEnd('/')}/k8s/clusters/${basicInfo.first.trimEnd('/')}/apis/apps/v1/namespaces/${basicInfo.third}/deployments/$deploymentName"
        val body = deploymentData.toRequestBody("application/yaml; charset=utf-8".toMediaTypeOrNull())
        val req = Request.Builder().url(url).header("Authorization", key)
            .header("Content-Type", "application/yaml")
            .header("Accept", "application/yaml")
            .put(body).build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            return if (resp.code == 200) DeploymentUpdateResult(true, bodyStr, 200)
            else DeploymentUpdateResult(false, extractYamlErrorMessage(bodyStr), resp.code)
        }
    }

    fun redeploy(deploymentName: String, basicInfo: Triple<String, String, String>): Boolean {
        val (host, key) = getSetting()
        val client = okHttpClient
        val url = "https://${host.trimEnd('/')}/v3/project/${basicInfo.second}/workloads/deployment:${basicInfo.third}:$deploymentName?action=redeploy"
        val req = Request.Builder().url(url).header("Authorization", key).post("".toRequestBody(null)).build()
        return client.newCall(req).execute().code == 200
    }

    fun getPodNames(basicInfo: Triple<String, String, String>, name: String): MutableList<String> {
        val list: Any? = getDataSync("/v3/project/${basicInfo.second}/pods")
        val pods = mutableListOf<String>()
        if (list is List<*>) list.forEach { item ->
            if (item is Map<*, *>) {
                val workload = item["workloadId"]
                if (workload == "deployment:${basicInfo.third}:$name" &&
                    item["type"] == "pod" && item["state"] == "running"
                ) {
                    pods.add(item["name"].toString())
                }
            }
        }
        return pods
    }
    /**
     * 拉取 Pod 日志（非流式，供 MCP / 一次性读取使用）。
     *
     * 与 [getLogs]（WebSocket 流式）互补：这里用普通 HTTP GET，
     * 限制条数后可一次性返回，避免 AI 调用时挂住连接。
     *
     * @param tailLines 最多返回的行数，默认 200
     */
    fun fetchPodLogs(
        cluster: String,
        namespace: String,
        podName: String,
        container: String? = null,
        tailLines: Int = 200
    ): String {
        val (host, key) = getSetting()
        if (host.isBlank() || key.isBlank()) return ""
        val containerParam = container?.takeIf { it.isNotBlank() }
            ?.let { "&container=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val url = "https://$host" +
            "k8s/clusters/$cluster/api/v1/namespaces/$namespace/pods/$podName/log" +
            "?timestamps=true&tailLines=$tailLines$containerParam"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", key)
            .get()
            .build()
        return try {
            okHttpClient.newCall(req).execute().use { resp ->
                if (resp.code == 200) resp.body?.string().orEmpty()
                else "读取日志失败：HTTP ${resp.code} ${resp.body?.string().orEmpty()}"
            }
        } catch (e: Exception) {
            thisLogger().warn("Failed to fetch pod logs", e)
            "读取日志失败：${e.message}"
        }
    }

    /**
     * 打包下载：把 Pod 内的文件或整个目录压成 tar.gz 传输。
     *
     * 与 [downloadFileFromPod] 的区别：
     * - 支持目录（递归打包）
     * - 压缩后传输，日志这类文本文件体积能压到 1/10 以下
     * - 保留相对路径结构，解压后目录层级不丢
     *
     * @param remotePath 文件或目录的绝对路径
     * @return gzip 压缩后的 tar 字节流；失败返回 null
     */
    fun downloadAsArchive(
        cluster: String,
        namespace: String,
        podName: String,
        remotePath: String,
        container: String? = null
    ): ByteArray? {
        val normalized = PodFileListing.normalize(remotePath)
        val parent = PodFileListing.parent(normalized)
        val name = normalized.substringAfterLast('/')
        if (name.isEmpty()) return null

        // 优先压缩（体积小很多），容器没有 gzip 时退回不压缩 tar
        val zipped = execAndCollect(
            cluster, namespace, podName, container,
            listOf("tar", "czf", "-", "-C", parent, name)
        )
        if (zipped != null && zipped.isNotEmpty()) return zipped

        // 无 gzip 的镜像：退回普通 tar
        return execAndCollect(
            cluster, namespace, podName, container,
            listOf("tar", "cf", "-", "-C", parent, name)
        )
    }

    /**
     * 列出 Pod 内某个目录的内容，供下载对话框做目录导航。
     *
     * 用 `find -printf` 而不是 `ls -l`：结构化输出不受文件名空格、
     * 日期列宽、符号链接显示格式的影响。
     *
     * @return 目录项列表；目录不存在或无权限时返回空列表
     */
    fun listPodDirectory(
        cluster: String,
        namespace: String,
        podName: String,
        path: String,
        container: String? = null
    ): List<PodFileEntry> {
        val normalized = PodFileListing.normalize(path)
        val output = execAndCollect(
            cluster, namespace, podName, container,
            PodFileListing.buildListCommand(normalized)
        ) ?: return emptyList()
        return PodFileListing.parse(String(output, Charsets.UTF_8))
    }

    /**
     * 探测 Pod 内适合作为起始目录的路径。
     *
     * Rancher 容器的工作目录通常是应用目录（如 `/app`），
     * 直接打开它比让用户从 `/` 一层层点更顺手。
     */
    fun guessPodStartDirectory(
        cluster: String,
        namespace: String,
        podName: String,
        container: String? = null
    ): String {
        val out = execAndCollect(
            cluster, namespace, podName, container,
            listOf("sh", "-c", "pwd 2>/dev/null || echo /")
        )?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
        return if (out.startsWith("/") && out.length > 1) PodFileListing.normalize(out) else "/"
    }

    /**
     * 从 Pod 下载文件。
     *
     * 优先用 `cat` 直接读取（绝大多数镜像都有），失败再退回 `tar` 方式
     * （`tar` 能保留元数据，但最小化镜像常常没有）。
     */
    fun downloadFileFromPod(
        cluster: String,
        namespace: String,
        podName: String,
        remotePath: String,
        container: String? = null
    ): ByteArray? {
        // 方式一：cat，最简单也最通用
        execAndCollect(cluster, namespace, podName, container, listOf("cat", remotePath))
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        // 方式二：tar，兼容把 cat 替换掉或缺少 cat 的镜像
        val dir = remotePath.substringBeforeLast('/', ".")
        val fileName = remotePath.substringAfterLast('/')
        val tarBytes = execAndCollect(
            cluster, namespace, podName, container,
            listOf("tar", "cf", "-", "-C", dir, fileName)
        ) ?: return null
        return TarExtractor.extractFirstFile(tarBytes)
    }

    /**
     * 上传文件到 Pod（等价 `kubectl cp /local pod:/remote`）。
     */
    fun uploadFileToPod(
        cluster: String,
        namespace: String,
        podName: String,
        remoteDir: String,
        fileName: String,
        content: ByteArray,
        container: String? = null
    ): Boolean {
        val tar = TarExtractor.buildSingleFileTar(fileName, content)
        val result = execAndCollect(
            cluster, namespace, podName, container,
            listOf("tar", "xf", "-", "-C", remoteDir),
            stdin = tar
        )
        return result != null
    }

    /**
     * 在 Pod 内执行命令并收集 stdout（非交互）。
     *
     * 使用 exec 子资源的 `v4.channel.k8s.io` 协议：
     * 每帧首字节是通道号（0=stdin 1=stdout 2=stderr 3=error），其余为 base64 数据。
     * 该通道在 Rancher 2.6+ 均支持；2.16 源码中 exec 另受服务端 `pod-shell` 特性开关控制（默认开启）。
     */
    fun execAndCollect(
        cluster: String,
        namespace: String,
        podName: String,
        container: String?,
        command: List<String>,
        stdin: ByteArray? = null,
        timeoutSeconds: Long = 60
    ): ByteArray? {
        val (host, key) = getSetting()
        if (host.isBlank() || key.isBlank()) return null
        val cmdParams = command.joinToString("") {
            "&command=${java.net.URLEncoder.encode(it, "UTF-8")}"
        }
        val containerParam = container?.takeIf { it.isNotBlank() }
            ?.let { "&container=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val url = "wss://${host}k8s/clusters/$cluster/api/v1/namespaces/$namespace/pods/$podName/exec" +
            "?stdout=1&stderr=1&stdin=1&tty=0$containerParam$cmdParams"

        val request = Request.Builder()
            .url(url)
            .header("Authorization", key)
            // 优先 v5（支持 stdin 半关闭），不支持时服务端会协商回退到 v4
            .header("Sec-WebSocket-Protocol", "v5.channel.k8s.io, v4.channel.k8s.io")
            .build()

        val stdout = java.io.ByteArrayOutputStream()
        val stderr = java.io.ByteArrayOutputStream()
        val latch = java.util.concurrent.CountDownLatch(1)
        val opened = java.util.concurrent.CountDownLatch(1)
        // 用原子标记代替 @Volatile 局部变量：回调在 OkHttp 线程，读取在调用方线程
        val remoteFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        // 记录服务端协商到的子协议，决定如何关闭 stdin
        val negotiatedProto = java.util.concurrent.atomic.AtomicReference<String?>(null)

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                negotiatedProto.set(response.header("Sec-WebSocket-Protocol"))
                opened.countDown()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleFrame(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleFrame(text.toByteArray(Charsets.UTF_8))
            }

            private fun handleFrame(raw: ByteArray) {
                if (raw.isEmpty()) return
                // v4/v5 帧：首字节是通道号，其余为原始数据（非 base64）
                val channel = raw[0].toInt() and 0xFF
                val payload = raw.copyOfRange(1, raw.size)
                when (channel) {
                    1 -> stdout.write(payload)
                    2 -> stderr.write(payload)
                    3 -> {
                        // 通道 3 是 metav1.Status 的 JSON。
                        // 实测：命令成功时也会发一帧 {"metadata":{},"status":"Success"}，
                        // 因此不能「见到 channel 3 就判定失败」，必须看 status 字段。
                        val text = String(payload, Charsets.UTF_8)
                        thisLogger().debug("exec status: $text")
                        if (!text.contains("\"status\":\"Success\"")) {
                            remoteFailed.set(true)
                        }
                    }
                    255 -> Unit // v5 的关流信号
                    else -> Unit
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                thisLogger().debug("Pod exec failed: ${t.message}", t)
                remoteFailed.set(true)
                latch.countDown()
            }
        })

        // 等连接真正建立后再发 stdin，避免数据在排队期间丢失
        opened.await(10, java.util.concurrent.TimeUnit.SECONDS)

        // stdin 写入通道 0（原始字节，非 base64）
        stdin?.let { data ->
            // 大文件分块发送，单帧过大会被服务端拒绝
            val chunkSize = 32 * 1024
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + chunkSize, data.size)
                val chunk = data.copyOfRange(offset, end)
                val frame = ByteArray(chunk.size + 1)
                frame[0] = 0
                System.arraycopy(chunk, 0, frame, 1, chunk.size)
                ws.send(ByteString.of(*frame))
                offset = end
            }
        }

        // 关键：v4 协议下 tar 读取 stdin 直到 EOF 才结束。
        // v4 没有独立的半关闭帧，必须等待数据发完后关闭整个 WebSocket；
        // v5 则用 channel 255 显式关闭 stdin。
        val proto = negotiatedProto.get().orEmpty()
        val isV5 = proto.contains("v5")
        if (isV5) {
            // 关闭 stdin 通道（255 + 通道号 0），让远端读到 EOF，但仍可回传输出
            ws.send(ByteString.of(255.toByte(), 0.toByte()))
            val completed = latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { ws.close(1000, null) }
            if (!completed) {
                thisLogger().warn("Pod exec timed out after ${timeoutSeconds}s")
                return null
            }
        } else {
            // v4：关闭 socket 触发 EOF，随后等待残留输出
            runCatching { ws.close(1000, null) }
            latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        }
        if (remoteFailed.get()) {
            // 命令非零退出（通道 3 有状态帧）时仍可能带回部分输出，交由调用方判断
            thisLogger().warn(
                "Pod exec reported non-zero exit. proto=$proto stdout=${stdout.size()}B " +
                    "stderr=${String(stderr.toByteArray()).take(300)}"
            )
            return null
        }
        thisLogger().debug("Pod exec ok. proto=$proto stdout=${stdout.size()}B stdin=${stdin?.size ?: 0}B")
        return stdout.toByteArray()
    }

    fun getLogs(
        basicInfo: Triple<String, String, String>,
        deploymentName: String,
        podName: String,
        consoleView: ConsoleView
    ): WebSocket {
        val client = okHttpClient
        val setting = getSetting()
        val request = Request.Builder()
            .url("wss://${setting.first}k8s/clusters/${basicInfo.first}/api/v1/namespaces/${basicInfo.third}/pods/${podName}/log?previous=false&follow=true&timestamps=false&pretty=true&container=${deploymentName}&sinceSeconds=100&sockId=5")
            .header("Authorization", setting.second)
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
//                println("WebSocket opened")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
//                println("Received message: $text")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
//                project.getService(LogService::class.java).log(bytes.utf8())
                consoleView.print(bytes.utf8(), ConsoleViewContentType.NORMAL_OUTPUT)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
//                println("Closing WebSocket: $reason")
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                consoleView.print("Error: ${t.message}", ConsoleViewContentType.NORMAL_OUTPUT)

            }
        }
        val webSocket = client.newWebSocket(request, listener)
        return webSocket
    }
    fun createWebSocketTtyConnector(
        terminalWidget: JBTerminalWidget?,
        contentManager: ContentManager,
        content: Content?,
        basicInfo: Triple<String, String, String>,
        deploymentName: String,
        podName: String
    ): TtyConnector {
        var isConnected = false
        val setting = getSetting()
        val webSocketUrl =
            "wss://${setting.first}k8s/clusters/${basicInfo.first}/api/v1/namespaces/${basicInfo.third}/pods/${podName}/exec?container=${deploymentName}&stdout=1&stdin=1&stderr=1&tty=1&command=%2Fbin%2Fsh&command=-c&command=TERM%3Dxterm-256color%3B%20export%20TERM%3B%20%5B%20-x%20%2Fbin%2Fbash%20%5D%20%26%26%20(%5B%20-x%20%2Fusr%2Fbin%2Fscript%20%5D%20%26%26%20%2Fusr%2Fbin%2Fscript%20-q%20-c%20%22%2Fbin%2Fbash%22%20%2Fdev%2Fnull%20%7C%7C%20exec%20%2Fbin%2Fbash)%20%7C%7C%20exec%20%2Fbin%2Fsh"
        val client = okHttpClient
        val request = Request.Builder()
            .url(webSocketUrl)
            .header("Authorization", setting.second)
            .header("sec-websocket-protocol", "base64.channel.k8s.io")
            .build()
        // 使用管道流模拟终端输入输出
        val inputPipe = PipedInputStream()
        val outputPipe = PipedOutputStream(inputPipe)
        val webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.isNotEmpty()) {
                    val channel = text[0]
                    val base64Data = text.substring(1)
                    val decodedBytes = Base64.getDecoder().decode(base64Data)

                    when (channel) {
                        '1' -> outputPipe.write(decodedBytes) // stdout
                        '2' -> outputPipe.write(("Error: $decodedBytes\n").toByteArray()) // stderr
                        '3' -> outputPipe.write(("Error message: $decodedBytes\n").toByteArray()) // error messages
                        else -> outputPipe.write(("Unknown channel $channel: $decodedBytes\n").toByteArray())
                    }
                    outputPipe.flush()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                t.message?.toByteArray()?.let { outputPipe.write(it) }
                outputPipe.flush()
                thisLogger().warn("Error: ${t.message}")
                Thread.sleep(2000)
                isConnected = false
                ApplicationManager.getApplication().invokeLater {
                    terminalWidget?.close()
                    content?.let { contentManager.removeContent(it, true) } // true 表示销毁资源
                }
            }
        })

        return object : TtyConnector {
            val reader = InputStreamReader(inputPipe, Charsets.UTF_8)
            val bufferedReader = BufferedReader(reader)
            override fun read(buf: CharArray, offset: Int, length: Int): Int {
                return bufferedReader.read(buf, offset, length)
            }

//            override fun resize(terminalSize: TermSize) {
//                // 远程服务器需要调整终端大小，可以在这里发送相关命令
//                // {"Width":163,"Height":25}
//                val resizeMessage = "{\"Width\":${terminalSize.columns},\"Height\":${terminalSize.rows}}"
//                val base64Data = Base64.getEncoder().encodeToString(resizeMessage.toByteArray())
//                val message = "4$base64Data" // '4' 表示 resize 事件通道
//                webSocket.send(message)
//            }

            override fun resize(terminalSize: Dimension) {
                // 远程服务器需要调整终端大小，可以在这里发送相关命令
                // {"Width":163,"Height":25}
                val resizeMessage = "{\"Width\":${terminalSize.width},\"Height\":${terminalSize.height}}"
                val base64Data = Base64.getEncoder().encodeToString(resizeMessage.toByteArray())
                val message = "4$base64Data" // '4' 表示 resize 事件通道
                webSocket.send(message)
            }

            override fun write(bytes: ByteArray?) {
                val base64Data = Base64.getEncoder().encodeToString(bytes)
                val message = "0$base64Data" // '0' 表示 stdin 通道
                webSocket.send(message)
            }

            override fun write(string: String) {
                val base64Data = Base64.getEncoder().encodeToString(string.toByteArray())
                val message = "0$base64Data" // '0' 表示 stdin 通道
                webSocket.send(message)
            }

            @Suppress("removal")
            override fun init(p0: Questioner?): Boolean {
                return true
            }

            override fun close() {
                webSocket.close(1000, "Client closed")
            }

            override fun isConnected(): Boolean = isConnected

            override fun waitFor(): Int {
                // 如果不需要等待，直接返回 0 表示正常退出
                return 0
            }

            override fun ready(): Boolean {
                return isConnected && inputPipe.available() > 0 // 判断输入流中是否有数据
            }

            override fun getName(): String {
                // 返回连接的名称，例如 "WebSocket Shell"
                return "WebSocket Shell"
            }
        }
    }
    fun checkReady(): Boolean {
        try {
            val (host, key) = getSetting()
            Companion.getData("/v3/token", host, key)
        } catch (e: Exception) {
            return false
        }
        return true
    }

    /**
     * AI 客户端通过 MCP 触发写操作（如重新部署）是否被允许。
     * 由用户在全局设置中显式开启，默认关闭。
     */
    fun isMcpWriteAllowed(): Boolean = com.github.nfzsh.intellijrancherplugin.settings.GlobalSettings.instance.allowMcpWrites
    /* ------------------ 工具方法 ------------------ */

    private fun getSetting(): Pair<String, String> {
        val settings = Settings(project)
        val host = settings.rancherHost.takeIf { it.isNotBlank() } ?: ""
        val key = settings.rancherApiKey.takeIf { it.isNotBlank() } ?: ""
        return host to key
    }

    private fun getDataSync(url: String): Any? {
        val (host, key) = getSetting()
        return Companion.getData(url, host, key)
    }

    /**
     * 发起 GET 并返回可解析的响应对象。
     *
     * 与 [getDataSync] 的区别：返回状态码而非直接抛异常，
     * 便于探测类调用区分「资源不存在」和「网络失败」。
     */
    private fun getJsonResponse(path: String): RancherHttpResponse? {
        val (host, key) = getSetting()
        if (host.isBlank() || key.isBlank()) return null
        val req = Request.Builder()
            .url("https://$host${path.removePrefix("/")}")
            .header("Authorization", key)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            okHttpClient.newCall(req).execute().use { resp ->
                RancherHttpResponse(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            thisLogger().debug("GET $path failed", e)
            null
        }
    }

    private fun getYamlDataSync(url: String): String? {
        val (host, key) = getSetting()
        return Companion.getYamlData(url, host, key)
    }

    private fun extractYamlErrorMessage(yamlText: String): String {
        val yaml = Yaml()
        val data = yaml.load<Map<String, Any>>(StringReader(yamlText))
        val code = data["code"]?.toString() ?: "Unknown"
        val message = data["message"]?.toString()?.trimIndent() ?: "Unknown error"
        return "Error $code: $message"
    }

    override fun dispose() {
        refreshAlarm.cancelAllRequests()
        autoRefreshAlarm.cancelAllRequests()
    }

    /* ------------------ 静态工具 ------------------ */

    companion object {
        /** JSON 解析使用，线程安全，可复用 */
        private val GSON = Gson()
        @JvmStatic
        fun getTokenExpiredTime(host: String, apiKey: String): LocalDateTime? {
            if (host.isBlank() || apiKey.isBlank()) return null
            val list: Any? = try {
                getData("/v3/token", host, apiKey)
            } catch (e: Exception) {
                return null
            }
            val key = apiKey.replace("Bearer ", "").split(":")[0]
            if (list is List<*>) {
                list.forEach {
                    if (it is Map<*, *> && it["id"] == key) {
                        val exp = it["expiresAt"] as? String ?: return null
                        return LocalDateTime.ofInstant(Instant.parse(exp), ZoneId.systemDefault())
                    }
                }
            }
            return null
        }

        private fun getData(url: String, host: String, apiKey: String): Any? {
            if (host.isBlank() || apiKey.isBlank()) return null
            val client = okHttpClient
            val req = Request.Builder()
                .url("https://$host$url")
                .header("Authorization", apiKey)
                .get()
                .build()
            return client.newCall(req).execute().use { resp ->
                if (resp.code != 200) throw IllegalArgumentException("HTTP ${resp.code}")
                val json = resp.body?.string() ?: throw IllegalArgumentException("Empty body")
                // 用平台自带的 Gson 替代 Jackson，避免额外依赖与类加载器冲突
                val root = JsonParser.parseString(json).asJsonObject
                val data = root.get("data") ?: return null
                // 交由调用方按 Map/List 处理
                GSON.fromJson(data, Any::class.java)
            }
        }

        private fun getYamlData(url: String, host: String, apiKey: String): String? {
            if (host.isBlank() || apiKey.isBlank()) return null
            val client = okHttpClient
            val req = Request.Builder()
                .url("https://$host$url")
                .header("Authorization", apiKey)
                .header("Accept", "application/yaml")
                .get()
                .build()
            return client.newCall(req).execute().use { resp ->
                if (resp.code != 200) throw IllegalArgumentException("HTTP ${resp.code}")
                resp.body?.string()
            }
        }

    /**
     * 复用的 OkHttpClient 单例。
     *
     * 原实现每次请求都新建一个 client（连同新的 SSLContext/TrustManager 和连接池），
     * 会造成大量短命线程与连接池泄漏；这里改为懒加载的全局单例。
     */
        internal val okHttpClient: OkHttpClient by lazy { createUnsafeOkHttpClient() }

        private fun createUnsafeOkHttpClient(): OkHttpClient {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>?, t: String?) {}
            override fun checkServerTrusted(c: Array<X509Certificate>?, t: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), java.security.SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            // 补齐超时，避免 Rancher 不可达时后台线程被无限期占用
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        }
    }
}
