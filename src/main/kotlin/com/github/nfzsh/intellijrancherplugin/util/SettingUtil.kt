package com.github.nfzsh.intellijrancherplugin.util

/**
 *
 * @author 祝世豪
 * @since 2025/1/16 15:36
 */
object SettingUtil {
    /**
     * 归一化 Rancher 服务器地址，输出不带协议前缀、以 `/` 结尾的纯主机名。
     *
     * 调用方统一以 `"https://$host$path"` 拼接，因此这里必须剥离用户可能输入的
     * `https://` / `http://` 前缀，否则会拼成 `https://https://...` 而请求失败。
     * 同时清理末尾多余的 `/` 与空白字符。
     */
    fun getHost(globalHost: String, projectHost: String): String {
        val raw = projectHost.ifBlank { globalHost }.trim()
        if (raw.isEmpty()) {
            return ""
        }
        val withoutScheme = raw
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        if (withoutScheme.isEmpty()) {
            return ""
        }
        return "$withoutScheme/"
    }

    /**
     * 归一化 API Key，输出带 `Bearer ` 前缀的鉴权头。
     *
     * 用户可能已经粘贴了包含 `Bearer ` 的完整值，这里需要避免重复拼接。
     */
    fun getApiKey(globalApiKey: String, projectApiKey: String): String {
        val raw = projectApiKey.ifBlank { globalApiKey }.trim()
        if (raw.isEmpty()) {
            return ""
        }
        val token = raw.removePrefix("Bearer ").trim()
        if (token.isEmpty()) {
            return ""
        }
        return "Bearer $token"
    }
}
