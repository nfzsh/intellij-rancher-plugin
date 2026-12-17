package com.github.nfzsh.intellijrancherplugin.toolWindow

/**
 *
 * @author 祝世豪
 * @since 2025/5/12 19:40
 */
import com.github.nfzsh.intellijrancherplugin.MyBundle
import com.github.nfzsh.intellijrancherplugin.actions.*
import com.github.nfzsh.intellijrancherplugin.listeners.ConfigChangeListener
import com.github.nfzsh.intellijrancherplugin.listeners.ConfigChangeNotifier
import com.github.nfzsh.intellijrancherplugin.listeners.RancherDataLoadedListener
import com.github.nfzsh.intellijrancherplugin.listeners.RancherDataLoadedNotifier
import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.terminal.JBTerminalSystemSettingsProviderBase
import com.intellij.terminal.JBTerminalWidget
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBEmptyBorder
import java.awt.BorderLayout
import javax.swing.*
import com.intellij.ui.components.JBPanel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreeSelectionModel

class ToolWindowPanel(private val project: Project) : JBPanel<JBPanel<*>>(BorderLayout()), Disposable {

    // updateActionsImmediately() 在新版 IDE 被标记为废弃，替代的 updateActionsAsync()
    // 从 2024.1 才提供；本插件支持到 2023.1，因此保留旧 API。
    @Suppress("DEPRECATION")

    private var basicInfo: Triple<String, String, String>? = null
    private var deploymentName = ""
    private var podName = ""

    private var currentWorker: SwingWorker<JBPanel<*>, Void>? = null
    private val rancherInfoService = project.getService(RancherInfoService::class.java)
    private val remoteToolWindow = ToolWindowManager.getInstance(project).getToolWindow("Remote")
    private val actionManager = RancherActionManager.getInstance(project)
    // 用 JBLabel 而非 JLabel，保证字体与颜色跟随 IDE 主题
    val statusLabel = com.intellij.ui.components.JBLabel(MyBundle.message("ready")).apply {
        horizontalAlignment = SwingConstants.LEFT
        border = JBEmptyBorder(5, 10, 5, 10)
        foreground = JBColor.GREEN
    }
    private val contentPanel = JBPanel<JBPanel<*>>(BorderLayout())

    // Action实例
    private val refreshAction = RefreshAction { reloadContent() }
    private val redeployAction = RedeployAction { handleRedeploy() }
    private val remoteLogAction = RemoteLogAction { handleRemoteLog() }
    private val remoteShellAction = RemoteShellAction { handleRemoteShell() }
    private val editDeploymentAction = EditDeploymentAction { handleEditDeployment() }
    override fun dispose() {
    }
    init {
        // 初始化时禁用所有操作按钮
        redeployAction.setEnabled(false)
        remoteLogAction.setEnabled(false)
        remoteShellAction.setEnabled(false)
        editDeploymentAction.setEnabled(false)

        // 初始化 UI
        setupLayout()
        subscribeToConfigChanges()
        // 监听 RancherInfoService 初始化完成事件（仅在拓扑变化时触发）
        project.messageBus.connect(this)
            .subscribe(RancherDataLoadedNotifier.TOPIC, object : RancherDataLoadedListener {
                override fun onDataLoaded() {
                    reloadContent()
                }
            })
        // 先订阅再触发加载，避免加载完成事件早于订阅而丢失
        rancherInfoService.ensureLoaded()
        // 面板可能晚于首次加载创建；此时不会再有事件，直接用已有拓扑渲染
        if (rancherInfoService.basicInfo.isNotEmpty()) {
            reloadContent()
        }
    }

    // 保存ActionToolbar引用以便更新UI
    private lateinit var toolbar: ActionToolbar

    private fun setupLayout() {
        // 创建顶部工具栏
        val actionGroup = DefaultActionGroup().apply {
            add(refreshAction)
            addSeparator()
            add(redeployAction)
            add(editDeploymentAction)
            add(remoteLogAction)
            add(remoteShellAction)
            // 未来可以在这里轻松添加更多按钮
        }

        toolbar = ActionManager.getInstance().createActionToolbar(
            ActionPlaces.TOOLBAR, actionGroup, true
        ).apply {
            targetComponent = this@ToolWindowPanel
            setReservePlaceAutoPopupIcon(false)
        }

        contentPanel.add(
            com.intellij.ui.components.JBLabel(MyBundle.message("loading"), SwingConstants.CENTER),
            BorderLayout.CENTER
        )
        add(statusLabel, BorderLayout.NORTH)
        add(contentPanel, BorderLayout.CENTER)
        add(toolbar.component, BorderLayout.NORTH)
    }

    private fun subscribeToConfigChanges() {
        project.messageBus.connect(this).subscribe(ConfigChangeNotifier.topic, object : ConfigChangeListener {
            override fun onConfigChanged() {
                reloadContent()
            }
        })
    }

    private fun reloadContent() {
        // 如果当前有任务在执行，则取消任务
        if (currentWorker != null && !currentWorker!!.isDone) {
            currentWorker!!.cancel(true)
            currentWorker = null
            // 恢复刷新按钮状态
            refreshAction.setCancelMode(false)
            refreshAction.setEnabled(true)
            toolbar.updateActionsImmediately()
            statusLabel.text = MyBundle.message("ready")
            return
        }

        // 1. 设置状态为加载中
        statusLabel.text = MyBundle.message("loading_status")

        val worker = object : SwingWorker<JBPanel<*>, Void>() {
            override fun doInBackground(): JBPanel<*> {
                // 连通性检查必须放在后台线程：
                // 原实现在 EDT 上直接发起同步网络请求，Rancher 不可达时会把整个 IDE 卡住。
                if (!rancherInfoService.checkReady()) {
                    throw IllegalStateException(MyBundle.message("check_settings"))
                }
                val panel = JBPanel<JBPanel<*>>(BorderLayout())
                val tree = createTree()
                panel.add(JBScrollPane(tree).apply {
                    border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
                }, BorderLayout.CENTER)
                return panel
            }

            override fun done() {
                try {
                    if (!isCancelled) {
                        val newContent = get()
                        contentPanel.removeAll()
                        contentPanel.add(newContent, BorderLayout.CENTER)
                    }
                    statusLabel.text = MyBundle.message("ready")
                    statusLabel.toolTipText = null
                } catch (e: Exception) {
                    // 后台自动刷新 / 合盖唤醒瞬间网络可能尚未就绪，这里只在工具窗口内提示，
                    // 不弹模态错误框打断用户；网络恢复后下一次刷新会自动成功。
                    val cause = e.cause ?: e
                    thisLogger().warn("Failed to reload Rancher content: ${cause.message}", cause)
                    statusLabel.text = MyBundle.message("failed")
                    statusLabel.toolTipText = cause.message ?: MyBundle.message("check_settings")
                } finally {
                    // 更新Action状态（成功/失败/取消都要复位）
                    refreshAction.setCancelMode(false)
                    refreshAction.setEnabled(true)
                    toolbar.updateActionsImmediately()
                    currentWorker = null
                    contentPanel.revalidate()
                    contentPanel.repaint()
                }
            }
        }

        // 更新刷新按钮为取消按钮
        refreshAction.setCancelMode(true)
        refreshAction.setEnabled(true)
        toolbar.updateActionsImmediately()

        currentWorker = worker
        worker.execute()
    }

    private fun createTree(): Tree {
        val basicInfos = rancherInfoService.basicInfo
        val rootNode = DefaultMutableTreeNode(MyBundle.message("projects"))

        // 按命名空间并发拉取：deployment/pod 都是命名空间级资源，
        // 既避免跨命名空间数据错位，也避免重复请求。
        //
        // 这里刻意用平台的 AppExecutorUtil 而非 kotlinx.coroutines：
        // 协程相关字节码会引用 IDE 内置版本未必提供的内部类（如 SpillingKt），
        // 导致在 2023.3~2024.3 上 NoSuchClassError。平台自带的线程池没有这个问题。
        val futures = basicInfos.map { info ->
            com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().submit<DefaultMutableTreeNode> {
                val (cluster, _, namespace) = info
                val deployments = rancherInfoService.getDeployments(cluster, namespace)
                val podsByDeployment = rancherInfoService.getPodsByDeployment(cluster, namespace)
                val namespaceNode = DefaultMutableTreeNode(namespace)
                deployments.forEach { deployment ->
                    val deploymentNode = DefaultMutableTreeNode(deployment)
                    podsByDeployment[deployment]?.forEach { pod ->
                        deploymentNode.add(DefaultMutableTreeNode(pod))
                    }
                    namespaceNode.add(deploymentNode)
                }
                namespaceNode
            }
        }
        futures.forEach { future ->
            // 单个命名空间失败不应拖垮整棵树
            runCatching { future.get() }.getOrNull()?.let { rootNode.add(it) }
        }

        return Tree(rootNode).apply {
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION

            // 添加树节点选择监听器
            addTreeSelectionListener { event ->
                when (event.path.pathCount) {
                    3 -> {
                        deploymentName = event.path.lastPathComponent.toString()
                        val namespace = event.path.parentPath.lastPathComponent.toString()
                        val projectId =
                            basicInfos.find { it.third == namespace }?.second ?: return@addTreeSelectionListener
                        val cluster = projectId.split(":").getOrNull(0) ?: ""
                        basicInfo = Triple(cluster, projectId, namespace)

                        // 更新Action状态
                        redeployAction.setEnabled(true)
                        editDeploymentAction.setEnabled(true)
                        remoteLogAction.setEnabled(false)
                        remoteShellAction.setEnabled(false)

                        // 刷新工具栏UI
                        toolbar.updateActionsImmediately()
                    }

                    4 -> {
                        podName = event.path.lastPathComponent.toString()
                        deploymentName = event.path.parentPath.lastPathComponent.toString()
                        val namespace = event.path.parentPath.parentPath.lastPathComponent.toString()
                        val projectId =
                            basicInfos.find { it.third == namespace }?.second ?: return@addTreeSelectionListener
                        val cluster = projectId.split(":").getOrNull(0) ?: ""
                        basicInfo = Triple(cluster, projectId, namespace)

                        // 更新Action状态
                        redeployAction.setEnabled(false)
                        editDeploymentAction.setEnabled(false)
                        remoteLogAction.setEnabled(true)
                        remoteShellAction.setEnabled(true)

                        // 刷新工具栏UI
                        toolbar.updateActionsImmediately()
                    }

                    else -> {
                        deploymentName = ""
                        podName = ""

                        // 刷新Action状态
                        redeployAction.setEnabled(false)
                        editDeploymentAction.setEnabled(false)
                        remoteLogAction.setEnabled(false)
                        remoteShellAction.setEnabled(false)

                        // 刷新工具栏UI
                        toolbar.updateActionsImmediately()
                    }
                }
            }

            // 添加右键菜单
            val popupActionGroup = TreeNodeActionGroup()
            PopupHandler.installPopupMenu(this, popupActionGroup, ActionPlaces.POPUP)
        }
    }

    /**
     * 处理重新部署
     */
    private fun handleRedeploy() {
        basicInfo?.let {
            // 直接调用服务方法，不需要传递TreePath
            if (rancherInfoService.redeploy(deploymentName, it)) {
                Messages.showInfoMessage(project, MyBundle.message("redeploy_success"), MyBundle.message("success"))
            } else {
                Messages.showErrorDialog(project, MyBundle.message("redeploy_failed"), MyBundle.message("error_title"))
            }
        }
    }

    /**
     * 处理远程日志
     */
    @Suppress("removal")
    private fun handleRemoteLog() {
        basicInfo?.let {
            // 创建控制台视图并显示日志
            val consoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            val logContent =
                ContentFactory.getInstance().createContent(consoleView.component, "console_$podName", false)
                    .apply {
                        isCloseable = true
                    }
            remoteToolWindow?.apply {
                contentManager.addContent(logContent)
                contentManager.setSelectedContent(logContent)
                show()
                val webSocket = rancherInfoService.getLogs(it, deploymentName, podName, consoleView)
                contentManager.addContentManagerListener(object : ContentManagerListener {
                    override fun contentRemoved(event: ContentManagerEvent) {
                        if (event.content == logContent) {
                            webSocket.close(1000, "")
                        }
                    }
                })
            }
        }
    }

    /**
     * 处理远程Shell
     */
    @Suppress("removal")
    private fun handleRemoteShell() {
        basicInfo?.let {
            // 创建终端并连接到远程Shell
            val terminalSettingsProvider = JBTerminalSystemSettingsProviderBase()
            val parentDisposable = Disposer.newDisposable("ShellDisposable_$podName")
            val terminalWidget = JBTerminalWidget(project, terminalSettingsProvider, parentDisposable)
            val shellContent =
                ContentFactory.getInstance().createContent(terminalWidget.component, "shell_$podName", false)
                    .apply {
                        isCloseable = true
                    }
            val connector = rancherInfoService.createWebSocketTtyConnector(
                terminalWidget,
                remoteToolWindow?.contentManager!!,
                shellContent,
                it,
                deploymentName,
                podName
            )
            terminalWidget.createTerminalSession(connector)
            terminalWidget.start(connector)
            remoteToolWindow.apply {
                contentManager.addContent(shellContent)
                contentManager.setSelectedContent(shellContent)
                show()
            }
        }
    }

    /**
     * 处理编辑Deployment
     */
    private fun handleEditDeployment() {
        basicInfo?.let {
            try {
                // 直接调用服务方法获取Deployment详细信息并打开编辑器
                val deploymentDetail = rancherInfoService.getDeploymentDetail(it, deploymentName)
                // 创建编辑器工厂并打开编辑器
                val deploymentEditorFactory = DeploymentEditorFactory(project)
                deploymentEditorFactory.openEditor(deploymentDetail, it, deploymentName)
            } catch (e: Exception) {
                Messages.showErrorDialog(
                    project,
                    e.message ?: MyBundle.message("deployment_load_failed"),
                    MyBundle.message("deployment_detail_title")
                )
            }
        }
    }
}
