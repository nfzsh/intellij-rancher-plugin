package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.util.SettingUtil
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SettingUtil 是纯函数，不依赖平台，可以用普通 JUnit 测试覆盖。
 *
 * 这两类输入在过去会直接导致请求失败：
 * - 用户填 `https://rancher.example.com` 时，旧实现会拼成 `https://https://rancher.example.com`
 * - 用户填 `Bearer token` 时会拼成 `Bearer Bearer token`
 */
class SettingUtilTest {

    @Test
    fun `host strips https scheme and ensures trailing slash`() {
        assertEquals("rancher.example.com/", SettingUtil.getHost("", "https://rancher.example.com"))
    }

    @Test
    fun `host strips http scheme`() {
        assertEquals("rancher.example.com/", SettingUtil.getHost("", "http://rancher.example.com"))
    }

    @Test
    fun `host accepts bare host without scheme`() {
        assertEquals("rancher.example.com/", SettingUtil.getHost("", "rancher.example.com"))
    }

    @Test
    fun `host normalizes multiple trailing slashes`() {
        assertEquals("rancher.example.com/", SettingUtil.getHost("", "https://rancher.example.com///"))
    }

    @Test
    fun `host falls back to global when project value blank`() {
        assertEquals("global.example.com/", SettingUtil.getHost("global.example.com", "   "))
    }

    @Test
    fun `host returns empty when nothing configured`() {
        assertEquals("", SettingUtil.getHost("", ""))
    }

    @Test
    fun `host with only scheme returns empty`() {
        assertEquals("", SettingUtil.getHost("", "https://"))
    }

    @Test
    fun `api key adds bearer prefix`() {
        assertEquals("Bearer abc123", SettingUtil.getApiKey("", "abc123"))
    }

    @Test
    fun `api key does not duplicate existing bearer prefix`() {
        assertEquals("Bearer abc123", SettingUtil.getApiKey("", "Bearer abc123"))
    }

    @Test
    fun `api key falls back to global when project value blank`() {
        assertEquals("Bearer global", SettingUtil.getApiKey("global", ""))
    }

    @Test
    fun `api key returns empty when nothing configured`() {
        assertEquals("", SettingUtil.getApiKey("", ""))
    }
}
