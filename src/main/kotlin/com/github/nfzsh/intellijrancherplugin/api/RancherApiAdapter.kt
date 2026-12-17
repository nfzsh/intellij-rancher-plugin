package com.github.nfzsh.intellijrancherplugin.api

import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.thisLogger

/**
 * Rancher API 版本自适应层。
 *
 * ## 已核实的官方事实
 *
 * - Rancher 文档：`/v3`（Norman）属于 legacy，**"不保证向后兼容"**；
 *   官方推荐 Kubernetes 风格的 `/k8s/clusters/{id}/...` 代理路径。
 * - `/v3` 在 Rancher 2.16 源码（`pkg/api/steve/proxy/proxy.go`）中仍有路由，
 *   而 2.7 / 2.8 等老部署主要依赖它。
 * - 只有 `tokens.management.cattle.io` 被明确列入淘汰计划。
 *
 * ## 迁移策略：把 K8s 资源从 v3 挪走，而不是「按版本号切换」
 *
 * 关键认识：**deployment / pod / namespace 本来就是 Kubernetes 资源，不是 Rancher 资源**。
 * 它们不该走 `/v3/project/{id}/deployments`，而应始终走
 * `/k8s/clusters/{id}/apis/apps/v1/...`——这条路径版本无关、官方受支持。
 *
 * 只有 Rancher 自有资源（projects、clusters）才需要 Rancher API，这部分保留 v3 并做回落。
 *
 * 这样迁移的结果是：
 * - 大部分调用不再依赖 legacy v3；
 * - 老集群仍能工作（v3 回落）；
 * - 不需要用户选择版本，也不需要维护两套 UI。
 */
class RancherApiAdapter(
    /** 发起 GET，由调用方注入，便于测试和复用连接池 */
    private val get: (path: String) -> RancherHttpResponse
) {

    @Volatile
    var flavor: RancherApiFlavor? = null
        private set

    /** 探测结果缓存：true 表示 K8s 代理能读到命名空间，false 表示必须走 v3 */
    @Volatile
    private var proxyAvailable: Boolean? = null

    /**
     * 最近一次 [loadTopology] 是否真正拿到了服务端响应。
     *
     * 网络中断/认证失败时适配层会兜底返回空列表，调用方无法只从空列表区分
     * 「确实没有命名空间」与「根本没连上」。周期刷新依赖该标记决定是否更新缓存并通知 UI，
     * 避免把休眠唤醒瞬间的断网误判为拓扑清空。
     */
    @Volatile
    var lastLoadSucceeded: Boolean = false
        private set

    fun invalidate() {
        proxyAvailable = null
        flavor = null
        lastLoadSucceeded = false
    }

    /**
     * 读取集群 / 项目 / 命名空间拓扑。
     *
     * 优先走 K8s 代理（`clusters` + `namespaces`，均带 `field.cattle.io/projectId` 注解），
     * 代理不可用时回落到 v3。
     *
     * 注意：**不能用 `/version` 判断代理是否可用**。实测中 `/version` 返回 200，
     * 但受限 token 读取 `namespaces` 仍会是 403（RBAC 只授予了部分资源）。
     * 因此这里以真正的拓扑接口是否成功为判据。
     */
    fun loadTopology(): List<RancherNamespace> {
        lastLoadSucceeded = false
        val viaProxy = loadViaK8sProxy()
        if (viaProxy != null) {
            flavor = RancherApiFlavor.K8S_PROXY
            lastLoadSucceeded = true
            return viaProxy
        }
        flavor = RancherApiFlavor.V3_NORMAN
        val (namespaces, succeeded) = loadViaV3()
        lastLoadSucceeded = succeeded
        return namespaces
    }

    /**
     * K8s 代理实现。
     *
     * 1. `clusters.management.cattle.io` 列出所有集群（含 local）
     * 2. 每个集群的 `api/v1/namespaces`，其 `field.cattle.io/projectId` 注解即所属项目
     *
     * 关键请求全部失败时返回 null，交由上层回落 v3。
     */
    private fun loadViaK8sProxy(): List<RancherNamespace>? {
        // Rancher 自身所在集群固定为 local；其余集群通过 management.cattle.io 枚举
        val clusterIds = mutableListOf("local")
        try {
            val resp = get("/k8s/clusters/local/apis/management.cattle.io/v3/clusters")
            if (resp.code == 200) {
                resp.asJsonObject()?.arrayOrNull("items")?.forEach { el ->
                    val name = el.takeIf { it.isJsonObject }?.asJsonObject
                        ?.objectOrNull("metadata")
                        ?.get("name")?.takeIf { !it.isJsonNull }?.asString
                    if (!name.isNullOrBlank() && name !in clusterIds) clusterIds += name
                }
            }
        } catch (e: Exception) {
            thisLogger().debug("Enumerate clusters via K8s proxy failed", e)
        }

        val result = mutableListOf<RancherNamespace>()
        var anySuccess = false
        clusterIds.forEach { cluster ->
            val resp = try {
                get("/k8s/clusters/$cluster/api/v1/namespaces")
            } catch (e: Exception) {
                thisLogger().debug("List namespaces of $cluster failed", e)
                return@forEach
            }
            if (resp.code != 200) return@forEach
            val items = resp.asJsonObject()?.arrayOrNull("items") ?: return@forEach
            anySuccess = true
            items.forEach { el ->
                val metadata = el.takeIf { it.isJsonObject }?.asJsonObject
                    ?.objectOrNull("metadata") ?: return@forEach
                val name = metadata.get("name")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
                val projectId = metadata.objectOrNull("annotations")
                    ?.get("field.cattle.io/projectId")
                    ?.takeIf { !it.isJsonNull }
                    ?.asString
                    ?: "$cluster:$name"
                result += RancherNamespace(cluster, projectId, name)
            }
        }
        return if (anySuccess) result else null
    }

    /**
     * Norman v3 实现，作为老部署的回退路径。
     *
     * @return 解析出的命名空间，以及是否拿到了有效响应。
     *   `/v3/projects` 返回空列表属于合法空拓扑；有项目但所有命名空间请求都失败则不算成功。
     */
    private fun loadViaV3(): Pair<List<RancherNamespace>, Boolean> {
        val result = mutableListOf<RancherNamespace>()
        val projects = try {
            get("/v3/projects").asJsonObject()?.arrayOrNull("data")
        } catch (e: Exception) {
            thisLogger().debug("Load projects via v3 failed", e)
            null
        } ?: return result to false

        var namespacesLoaded = false
        projects.forEach { el ->
            val project = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val projectId = project.get("id")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
            val cluster = projectId.substringBefore(':')
            val nsArray = try {
                get("/v3/clusters/$cluster/namespaces").asJsonObject()?.arrayOrNull("data")
            } catch (e: Exception) {
                null
            } ?: return@forEach
            namespacesLoaded = true

            nsArray.forEach { nsEl ->
                val ns = nsEl.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                if (ns.get("projectId")?.takeIf { !it.isJsonNull }?.asString != projectId) return@forEach
                val nsId = ns.get("id")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
                result += RancherNamespace(cluster, projectId, nsId)
            }
        }
        val succeeded = projects.isEmpty() || namespacesLoaded
        return result to succeeded
    }
}

/** 已发现的命名空间及其归属 */
data class RancherNamespace(
    val cluster: String,
    val projectId: String,
    val namespace: String
)

/** Rancher API 的两种风格 */
enum class RancherApiFlavor {
    /** Kubernetes 代理：`/k8s/clusters/{cluster}/...`，官方受支持 */
    K8S_PROXY,

    /** Norman v3：`/v3/...`，老部署可用，新版本官方不保证兼容 */
    V3_NORMAN
}

/** 轻量 HTTP 响应，避免适配层直接依赖 OkHttp */
data class RancherHttpResponse(val code: Int, val body: String) {
    /** 仅在 200 且 body 为 JSON 对象时返回，否则 null（探测场景大量使用） */
    fun asJsonObject(): com.google.gson.JsonObject? = try {
        if (code == 200) JsonParser.parseString(body) as? com.google.gson.JsonObject else null
    } catch (_: Exception) {
        null
    }
}
