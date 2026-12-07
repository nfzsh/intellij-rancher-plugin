package com.github.nfzsh.intellijrancherplugin.settings

import com.github.nfzsh.intellijrancherplugin.MyBundle
import com.github.nfzsh.intellijrancherplugin.listeners.ConfigChangeNotifier
import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.github.nfzsh.intellijrancherplugin.util.SettingUtil
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.ui.JBUI
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.time.LocalDateTime
import javax.swing.*
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import javax.swing.border.TitledBorder

/**
 *
 * @author 祝世豪
 * @since 2024/12/24 00:41
 */
class SettingsConfigurable(private val project: Project) : Configurable {
    private val globalRancherHost = JBTextField()
    private val globalRancherApiKey = JBTextField()

    private val projectRancherHost = JBTextField()
    private val projectRancherApiKey = JBTextField()

    private var mainPanel: JBPanel<*>? = null

    /** 是否允许 IDE 内的 AI 客户端（MCP）触发重新部署等写操作 */
    private val allowMcpWritesCheckBox = com.intellij.ui.components.JBCheckBox()

    override fun getDisplayName(): String {
        return MyBundle.message("rancher_setting")
    }

    override fun createComponent(): JComponent {
        // 主面板
        val mainPanel = JBPanel<JBPanel<*>>()
        mainPanel.layout = BoxLayout(mainPanel, BoxLayout.Y_AXIS)

        // 全局配置面板
        val globalMainPanel = JBPanel<JBPanel<*>>()
        globalMainPanel.layout = GridBagLayout()
        globalMainPanel.border = BorderFactory.createTitledBorder(
            BorderFactory.createEtchedBorder(),
            MyBundle.message("global_settings"),
            TitledBorder.LEFT,
            TitledBorder.TOP
        )

        // 添加全局配置输入框
        addLabelAndTextField(globalMainPanel, MyBundle.message("rancher_host"), globalRancherHost, 0)
        addLabelAndTextField(globalMainPanel, MyBundle.message("rancher_api_key"), globalRancherApiKey, 1)

        // 项目级配置面板
        val projectMainPanel = JBPanel<JBPanel<*>>()
        projectMainPanel.layout = GridBagLayout()
        projectMainPanel.border = BorderFactory.createTitledBorder(
            BorderFactory.createEtchedBorder(),
            MyBundle.message("project_settings"),
            TitledBorder.LEFT,
            TitledBorder.TOP
        )

        // 添加项目级配置输入框
        addLabelAndTextField(projectMainPanel, MyBundle.message("rancher_host"), projectRancherHost, 0)
        addLabelAndTextField(projectMainPanel, MyBundle.message("rancher_api_key"), projectRancherApiKey, 1)

        // 校验按钮
        val validateButton = com.intellij.ui.components.ActionLink(MyBundle.message("validate_config")) {
            validateConfiguration()
        }

        // AI / MCP 面板：控制是否允许 IDE 内的 AI 客户端触发写操作
        val mcpPanel = JBPanel<JBPanel<*>>()
        mcpPanel.layout = GridBagLayout()
        mcpPanel.border = BorderFactory.createTitledBorder(
            BorderFactory.createEtchedBorder(),
            MyBundle.message("mcp_settings"),
            TitledBorder.LEFT,
            TitledBorder.TOP
        )
        val mcpHint = com.intellij.ui.components.JBLabel(
            "<html><body style='width:420px'>${MyBundle.message("mcp_write_hint")}</body></html>"
        )
        val gbcHint = GridBagConstraints().apply {
            gridx = 0; gridy = 0; gridwidth = 2
            anchor = GridBagConstraints.WEST
            insets = JBUI.insets(5)
        }
        mcpPanel.add(mcpHint, gbcHint)
        val gbcCheck = GridBagConstraints().apply {
            gridx = 0; gridy = 1; gridwidth = 2
            anchor = GridBagConstraints.WEST
            insets = JBUI.insets(5)
        }
        mcpPanel.add(allowMcpWritesCheckBox, gbcCheck)
        allowMcpWritesCheckBox.text = MyBundle.message("allow_mcp_writes")

        // 将子面板和按钮加入主面板
        mainPanel.add(globalMainPanel)
        mainPanel.add(Box.createVerticalStrut(10)) // 增加间距
        mainPanel.add(projectMainPanel)
        mainPanel.add(Box.createVerticalStrut(10)) // 增加间距
        mainPanel.add(mcpPanel)
        mainPanel.add(Box.createVerticalStrut(10)) // 增加间距
        mainPanel.add(validateButton)

        return mainPanel
    }

    /**
     * 校验配置是否正确
     */
    private fun validateConfiguration(): Boolean {
        val globalHost = globalRancherHost.text
        val globalApiKey = globalRancherApiKey.text
        val projectHost = projectRancherHost.text
        val projectApiKey = projectRancherApiKey.text
        val host = SettingUtil.getHost(globalHost, projectHost)
        val apiKey = SettingUtil.getApiKey(globalApiKey, projectApiKey)
        val date = RancherInfoService.getTokenExpiredTime(host, apiKey)
        var isValid = true // 假设校验通过
        if (date == null) {
            isValid = false
        }
        if (isValid) {
            if (date?.isBefore(LocalDateTime.now()) == true) {
                Messages.showErrorDialog(MyBundle.message("token_expired"), MyBundle.message("rancher_setting"))
                return false
            }
            Messages.showInfoMessage(MyBundle.message("check_success"), MyBundle.message("rancher_setting"))
            return true
        } else {
            Messages.showErrorDialog(MyBundle.message("check_failed"), MyBundle.message("rancher_setting"))
            return false
        }
    }

    /**
     * 辅助方法：向面板中添加标签和输入框
     */
    private fun addLabelAndTextField(panel: JBPanel<*>, labelText: String, textField: JTextField, row: Int) {
        val gbc = GridBagConstraints()
        gbc.gridx = 0
        gbc.gridy = row
        gbc.anchor = GridBagConstraints.WEST
        gbc.insets = JBUI.insets(5) // 设置组件间距
        panel.add(com.intellij.ui.components.JBLabel(labelText), gbc)

        gbc.gridx = 1
        gbc.fill = GridBagConstraints.HORIZONTAL
        gbc.weightx = 1.0 // 允许输入框水平扩展
        panel.add(textField, gbc)
    }

    override fun isModified(): Boolean {
        // 检查配置是否被修改
        return projectRancherHost.text != ProjectSettings.getInstance(project).rancherHost ||
                projectRancherApiKey.text != ProjectSettings.getInstance(project).rancherApiKey ||
                globalRancherHost.text != GlobalSettings.instance.rancherHost ||
                globalRancherApiKey.text != GlobalSettings.instance.rancherApiKey ||
                allowMcpWritesCheckBox.isSelected != GlobalSettings.instance.allowMcpWrites
    }

    override fun apply() {
        // 保存用户输入的配置
        val globalSettings = GlobalSettings.instance
        globalSettings.rancherHost = globalRancherHost.text
        globalSettings.rancherApiKey = globalRancherApiKey.text
        globalSettings.allowMcpWrites = allowMcpWritesCheckBox.isSelected
        val projectSettings = ProjectSettings.getInstance(project)
        projectSettings.rancherHost = projectRancherHost.text
        projectSettings.rancherApiKey = projectRancherApiKey.text
        ConfigChangeNotifier.notifyConfigChanged(project)
    }

    override fun reset() {
        // 加载当前配置到输入框
        val globalSettings = GlobalSettings.instance
        globalRancherHost.text = globalSettings.rancherHost
        globalRancherApiKey.text = globalSettings.rancherApiKey
        allowMcpWritesCheckBox.isSelected = globalSettings.allowMcpWrites

        val projectSettings = ProjectSettings.getInstance(project)
        projectRancherHost.text = projectSettings.rancherHost
        projectRancherApiKey.text = projectSettings.rancherApiKey
    }

    override fun disposeUIResources() {
        mainPanel = null
    }
}