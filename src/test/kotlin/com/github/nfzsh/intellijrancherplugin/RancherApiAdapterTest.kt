package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.api.RancherApiAdapter
import com.github.nfzsh.intellijrancherplugin.api.RancherApiFlavor
import com.github.nfzsh.intellijrancherplugin.api.RancherHttpResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自适应层是本次迁移的核心：必须保证「新集群走 K8s 代理、老集群回落 v3」都成立，
 * 且探测过程不会因为某个请求失败而整体崩溃。
 */
class RancherApiAdapterTest {

    private fun json(body: String) = RancherHttpResponse(200, body)

    @Test
    fun prefersK8sProxyWhenAvailable() {
        val adapter = RancherApiAdapter { path ->
            when {
                path.contains("management.cattle.io/v3/clusters") ->
                    json("""{"items":[{"metadata":{"name":"local"}}]}""")
                path.contains("/api/v1/namespaces") ->
                    json("""{"items":[
                        {"metadata":{"name":"default","annotations":{"field.cattle.io/projectId":"c-abc:p-1"}}}
                    ]}""")
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertEquals(RancherApiFlavor.K8S_PROXY, adapter.flavor)
        assertEquals(1, result.size)
        assertEquals("c-abc:p-1", result[0].projectId)
        assertEquals("default", result[0].namespace)
    }

    @Test
    fun fallsBackToV3WhenProxyNamespacesForbidden() {
        // 实测场景：/version 返回 200，但受限 token 读 namespaces 是 403。
        // 必须以真实拓扑接口为准，不能因 /version 通就认为代理可用。
        val adapter = RancherApiAdapter { path ->
            when {
                path.endsWith("/version") -> json("""{"gitVersion":"v1.31"}""")
                path.contains("/k8s/clusters/") -> RancherHttpResponse(403, "")
                path == "/v3/projects" -> json("""{"data":[{"id":"c-abc:p-1"}]}""")
                path == "/v3/clusters/c-abc/namespaces" -> json(
                    """{"data":[{"id":"ns-1","projectId":"c-abc:p-1"}]}"""
                )
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertEquals(RancherApiFlavor.V3_NORMAN, adapter.flavor)
        assertEquals(1, result.size)
        assertEquals("ns-1", result[0].namespace)
    }

    @Test
    fun fallsBackToV3WhenProxyUnavailable() {
        val adapter = RancherApiAdapter { path ->
            when {
                // 代理被网关拦截
                path.contains("/k8s/clusters/") && path.endsWith("/version") ->
                    RancherHttpResponse(404, "")
                path == "/v3/projects" -> json(
                    """{"data":[{"id":"c-abc:p-1"}]}"""
                )
                path == "/v3/clusters/c-abc/namespaces" -> json(
                    """{"data":[
                        {"id":"ns-1","projectId":"c-abc:p-1"},
                        {"id":"ns-other","projectId":"c-abc:p-2"}
                    ]}"""
                )
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertEquals(RancherApiFlavor.V3_NORMAN, adapter.flavor)
        assertEquals(1, result.size)
        assertEquals("ns-1", result[0].namespace)
    }

    @Test
    fun doesNotMixNamespacesFromOtherProjects() {
        // v3 路径下同一个集群的所有命名空间都会返回，必须按 projectId 过滤
        val adapter = RancherApiAdapter { path ->
            when {
                path.contains("/version") -> RancherHttpResponse(500, "")
                path == "/v3/projects" -> json(
                    """{"data":[{"id":"c-a:p1"},{"id":"c-a:p2"}]}"""
                )
                path == "/v3/clusters/c-a/namespaces" -> json(
                    """{"data":[
                        {"id":"n1","projectId":"c-a:p1"},
                        {"id":"n2","projectId":"c-a:p2"}
                    ]}"""
                )
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertEquals(2, result.size)
        assertEquals(setOf("c-a:p1", "c-a:p2"), result.map { it.projectId }.toSet())
    }

    @Test
    fun namespaceWithoutProjectAnnotationGetsFallbackId() {
        val adapter = RancherApiAdapter { path ->
            when {
                path.endsWith("/version") -> json("""{}""")
                path.contains("management.cattle.io/v3/clusters") -> json("""{"items":[]}""")
                path.contains("/api/v1/namespaces") -> json(
                    """{"items":[{"metadata":{"name":"kube-system"}}]}"""
                )
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertEquals(1, result.size)
        assertEquals("local:kube-system", result[0].projectId)
    }

    @Test
    fun emptyResultDoesNotThrow() {
        val adapter = RancherApiAdapter { RancherHttpResponse(500, "") }
        val result = adapter.loadTopology()
        assertTrue(result.isEmpty())
        // 全部请求失败时必须标记失败，周期刷新据此保留旧数据、不通知 UI
        assertFalse(adapter.lastLoadSucceeded)
    }

    @Test
    fun malformedJsonIsTolerated() {
        val adapter = RancherApiAdapter { path ->
            if (path.endsWith("/version")) RancherHttpResponse(200, "not json")
            else RancherHttpResponse(200, "<<<not json>>>")
        }
        // 不应抛出
        adapter.loadTopology()
        assertFalse(adapter.lastLoadSucceeded)
    }

    @Test
    fun proxyEmptyResultCountsAsSuccess() {
        val adapter = RancherApiAdapter { path ->
            when {
                path.contains("management.cattle.io/v3/clusters") -> json("""{"items":[]}""")
                path.contains("/api/v1/namespaces") -> json("""{"items":[]}""")
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertTrue(result.isEmpty())
        assertTrue(adapter.lastLoadSucceeded)
        assertEquals(RancherApiFlavor.K8S_PROXY, adapter.flavor)
    }

    @Test
    fun v3ProjectsSucceededButNamespaceRequestFailedIsNotSuccess() {
        val adapter = RancherApiAdapter { path ->
            when {
                path.contains("/k8s/clusters/") -> RancherHttpResponse(403, "")
                path == "/v3/projects" -> json("""{"data":[{"id":"c-a:p1"}]}""")
                else -> RancherHttpResponse(500, "")
            }
        }

        val result = adapter.loadTopology()

        assertTrue(result.isEmpty())
        assertFalse(adapter.lastLoadSucceeded)
        assertEquals(RancherApiFlavor.V3_NORMAN, adapter.flavor)
    }

    @Test
    fun v3EmptyProjectsCountsAsSuccess() {
        val adapter = RancherApiAdapter { path ->
            when {
                path.contains("/k8s/clusters/") -> RancherHttpResponse(403, "")
                path == "/v3/projects" -> json("""{"data":[]}""")
                else -> RancherHttpResponse(404, "")
            }
        }

        val result = adapter.loadTopology()

        assertTrue(result.isEmpty())
        assertTrue(adapter.lastLoadSucceeded)
    }
}
