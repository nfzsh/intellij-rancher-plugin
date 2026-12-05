package com.github.nfzsh.intellijrancherplugin.startup

import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.github.nfzsh.intellijrancherplugin.services.TokenExpiryService
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupActivity

class RancherStartupActivity : StartupActivity.DumbAware {
    override fun runActivity(project: Project) {
        val service = project.getService(RancherInfoService::class.java)
        service.refreshAsync()
        service.startAutoRefresh()

        // 检查 API Token 有效期并给出提醒（过期/即将过期时弹通知）
        project.getService(TokenExpiryService::class.java).checkAndNotify()

        // 不再在这里手动发「数据已加载」事件：
        // 此时数据还在异步拉取中，提前发事件只会让 UI 拿到空列表。
        // 真正的加载完成事件由 RancherInfoService 在拿到数据后发出。
    }
}
