package com.github.nfzsh.intellijrancherplugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 *
 * @author 祝世豪
 * @since 2024/12/24 00:33
 */
// 定义存储结构
@State(
    name = "GlobalSettings",
    storages = [Storage("global_settings.xml")]
)
@Service // 声明为服务
class GlobalSettings : PersistentStateComponent<GlobalSettings.State> {

    var rancherHost: String = ""
    var rancherApiKey: String = ""

    /**
     * 是否允许在 IDE 内运行的 AI 客户端（通过 MCP）触发「重新部署」这类写操作。
     * 默认关闭，避免 AI 误操作正在运行的集群。
     */
    var allowMcpWrites: Boolean = false

    data class State(
        var field1: String = "",
        var field2: String = "",
        var isFeatureEnabled: Boolean = false,
        var allowMcpWrites: Boolean = false
    )

    private var state = State()

    override fun getState(): State {
        state.field1 = rancherHost
        state.field2 = rancherApiKey
        state.allowMcpWrites = allowMcpWrites
        return state
    }

    override fun loadState(state: State) {
        this.rancherHost = state.field1
        this.rancherApiKey = state.field2
        this.allowMcpWrites = state.allowMcpWrites
    }

    companion object {
        val instance: GlobalSettings
            get() = ApplicationManager.getApplication().getService(GlobalSettings::class.java)
    }
}

