package com.github.nfzsh.intellijrancherplugin.api

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Kubernetes 资源响应的解析逻辑，纯函数、不依赖 IDE 与网络。
 *
 * 抽出来的目的：这部分最容易出错（字段路径、空值、owner 归属），
 * 而它又能用真实集群返回的 JSON 直接验证，不应被绑死在需要 Project 的 Service 里。
 */
object K8sResourceParser {

    /**
     * 从 `deployments` 列表响应中取出名称。
     *
     * 期望结构：`{"items":[{"metadata":{"name":"..."}}]}`
     */
    fun parseDeploymentNames(json: String?): List<String> {
        val root = parseObject(json) ?: return emptyList()
        val items = root.getAsJsonArray("items") ?: return emptyList()
        return items.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject
                ?.objectOrNull("metadata")
                ?.stringOrNull("name")
        }
    }

    /**
     * 从 Pod 列表响应中解析出「owner 名称（通常是 ReplicaSet）→ 运行中的 Pod 名」。
     *
     * 只保留 `status.phase == "Running"` 的 Pod，与界面展示口径一致。
     */
    fun parseRunningPodsByOwner(json: String?): Map<String, List<String>> {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        val root = parseObject(json) ?: return grouped
        val items = root.getAsJsonArray("items") ?: return grouped
        items.forEach { el ->
            val pod = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val phase = pod.objectOrNull("status")?.stringOrNull("phase")
            if (phase != "Running") return@forEach
            val meta = pod.objectOrNull("metadata") ?: return@forEach
            val name = meta.stringOrNull("name") ?: return@forEach
            val owner = meta.arrayOrNull("ownerReferences")
                ?.firstOrNull { it.isJsonObject }
                ?.asJsonObject?.stringOrNull("name")
                // 没有 owner 的 Pod（如裸 Pod）用它自己的名字作为分组键
                ?: name.substringBeforeLast('-')
            grouped.getOrPut(owner) { mutableListOf() }.add(name)
        }
        return grouped
    }

    /**
     * 从 ReplicaSet 对象中解析其所属 Deployment 名。
     *
     * ReplicaSet 的 `metadata.ownerReferences[].name` 就是 Deployment 名。
     */
    fun parseDeploymentOfReplicaSet(json: String?): String? {
        val root = parseObject(json) ?: return null
        val meta = root.objectOrNull("metadata") ?: return null
        return meta.arrayOrNull("ownerReferences")
            ?.firstOrNull { it.isJsonObject }
            ?.asJsonObject?.stringOrNull("name")
    }

    private fun parseObject(json: String?): JsonObject? {
        if (json.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(json) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }
}

/** 安全取嵌套对象，字段缺失或为 null 时返回 null */
internal fun JsonObject.objectOrNull(field: String): JsonObject? {
    val el = get(field) ?: return null
    return if (el.isJsonObject) el.asJsonObject else null
}

/** 安全取字符串，字段缺失、为 null 或不是字符串时返回 null */
internal fun JsonObject.stringOrNull(field: String): String? {
    val el = get(field) ?: return null
    return if (!el.isJsonNull && el.isJsonPrimitive) el.asString else null
}

/**
 * 安全取数组。
 *
 * 注意：Gson 的 `getAsJsonArray()` 遇到 `null` 会抛 ClassCastException，
 * 而真实集群里 `metadata.ownerReferences` 完全可能显式为 null，
 * 因此这里必须先判断类型再转换。
 */
internal fun JsonObject.arrayOrNull(field: String): com.google.gson.JsonArray? {
    val el = get(field) ?: return null
    return if (el.isJsonArray) el.asJsonArray else null
}
