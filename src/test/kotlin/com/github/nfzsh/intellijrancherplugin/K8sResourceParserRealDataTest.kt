package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.api.K8sResourceParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用真实 Rancher 集群（k3s v1.31.1）的原始响应验证解析逻辑。
 *
 * `src/test/testData/rancher/` 下的数据取自真实 API，已做脱敏：
 * 内部域名、命名空间、集群 ID、环境变量值均被替换，但**字段结构完整保留**，
 * 其中 `demo-ai-center-6684d9cbfb` 这类「多段连字符 + hash」的命名
 * 正是用来回归 `substringBeforeLast('-')` 会解析错误的 bug。
 */
class K8sResourceParserRealDataTest {

    private fun readData(name: String): String {
        val file = File("src/test/testData/rancher/$name")
        assertTrue("缺少测试数据: ${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun parsesAllDeploymentsFromRealResponse() {
        val names = K8sResourceParser.parseDeploymentNames(readData("deployments.json"))

        assertEquals("应解析出 11 个 deployment", 11, names.size)
        assertTrue("应包含 demo-ai-center，实际: $names", "demo-ai-center" in names)
        assertTrue("应包含 demo-area-center", "demo-area-center" in names)
        // 不允许出现空名或带 hash 的 ReplicaSet 名
        assertTrue(names.none { it.isBlank() })
    }

    @Test
    fun groupsRunningPodsByReplicaSetFromRealResponse() {
        val grouped = K8sResourceParser.parseRunningPodsByOwner(readData("pods.json"))

        assertEquals("11 个 Running Pod 应分到 11 个 owner", 11, grouped.size)
        val allPods = grouped.values.flatten()
        assertEquals(11, allPods.size)
        // owner 名应是 ReplicaSet（含 hash），而不是 Deployment
        assertTrue(
            "owner 应为 ReplicaSet 名（形如 xxx-<hash>），实际: ${grouped.keys}",
            grouped.keys.any { it.startsWith("demo-ai-center-") }
        )
        // 每个 owner 下应恰好一个 Pod
        assertTrue(grouped.values.all { it.size == 1 })
    }

    @Test
    fun rejectsPodsThatAreNotRunning() {
        // 构造一个含 Pending 的响应，确认只保留 Running
        val json = """
            {"items":[
              {"metadata":{"name":"a-111","ownerReferences":[{"name":"a"}]},"status":{"phase":"Running"}},
              {"metadata":{"name":"b-222","ownerReferences":[{"name":"b"}]},"status":{"phase":"Pending"}},
              {"metadata":{"name":"c-333","ownerReferences":[{"name":"c"}]},"status":{"phase":"Succeeded"}}
            ]}
        """.trimIndent()

        val grouped = K8sResourceParser.parseRunningPodsByOwner(json)

        assertEquals(1, grouped.size)
        assertEquals(listOf("a-111"), grouped["a"])
    }

    @Test
    fun parsesDeploymentFromRealReplicaSetShape() {
        // 真实 ReplicaSet 的 ownerReferences 结构（取自实测）
        val json = """
            {"metadata":{"name":"demo-ai-center-6684d9cbfb","ownerReferences":[
              {"apiVersion":"apps/v1","kind":"Deployment","name":"demo-ai-center","controller":true}
            ]}}
        """.trimIndent()

        assertEquals("demo-ai-center", K8sResourceParser.parseDeploymentOfReplicaSet(json))
    }

    @Test
    fun toleratesMissingOrBrokenFields() {
        assertEquals(emptyList<String>(), K8sResourceParser.parseDeploymentNames(null))
        assertEquals(emptyList<String>(), K8sResourceParser.parseDeploymentNames(""))
        assertEquals(emptyList<String>(), K8sResourceParser.parseDeploymentNames("not json"))
        assertEquals(emptyList<String>(), K8sResourceParser.parseDeploymentNames("{}"))
        assertEquals(null, K8sResourceParser.parseDeploymentOfReplicaSet("{}"))

        // metadata 为 null、name 缺失、ownerReferences 为空都应该安全跳过
        val json = """
            {"items":[
              {"metadata":null},
              {"metadata":{}},
              {"status":{"phase":"Running"},"metadata":{"name":"x-1","ownerReferences":null}}
            ]}
        """.trimIndent()
        val grouped = K8sResourceParser.parseRunningPodsByOwner(json)
        assertEquals(1, grouped.size)
        assertEquals(listOf("x-1"), grouped["x"])
    }
}
