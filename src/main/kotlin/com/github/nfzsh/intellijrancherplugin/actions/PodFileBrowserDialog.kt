package com.github.nfzsh.intellijrancherplugin.actions

import com.github.nfzsh.intellijrancherplugin.MyBundle
import com.github.nfzsh.intellijrancherplugin.services.PodFileEntry
import com.github.nfzsh.intellijrancherplugin.services.PodFileListing
import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import com.intellij.ui.components.JBPanel

/**
 * Pod 文件浏览器对话框。
 *
 * 特点：
 * - 下载前先读取 Pod 内的真实目录结构，像本地文件管理器一样逐层浏览
 * - 顶部显示当前路径，可手工编辑后回车跳转
 * - 双击目录进入、双击文件选中，也支持 `..` 返回上级
 * - 通过后台线程加载目录，不阻塞 EDT
 *
 * 只用 `JBList` / `DialogWrapper` / `JBTextField` 这些长期稳定的组件，
 * 避免依赖仅在某个版本存在的 API（例如 ColoredListCellRenderer 的无参构造）。
 */
class PodFileBrowserDialog(
    private val project: Project,
    private val cluster: String,
    private val namespace: String,
    private val podName: String,
    private val mode: Mode,
    /** null 表示由对话框在后台探测（通常是容器的当前工作目录） */
    initialPath: String? = null
) : DialogWrapper(project) {

    enum class Mode { DOWNLOAD, UPLOAD }

    private val service: RancherInfoService = project.service()

    private val pathField = JBTextField()
    private val listModel = DefaultListModel<EntryItem>()
    private val fileList = JBList(listModel)
    private val statusLabel = JBLabel()
    private var currentPath: String = initialPath?.let { PodFileListing.normalize(it) } ?: "/"
    private val pendingInitialPath: String? = initialPath

    /** 用户最终选中的文件绝对路径 */
    var selectedPath: String? = null
        private set

    /** 上传模式下：当前所在目录（作为上传目标） */
    fun currentPathOrNull(): String? = currentPath

    /** 上传模式下选中的本地文件 */
    var selectedLocalFile: java.io.File? = null
        private set

    init {
        title = if (mode == Mode.DOWNLOAD) {
            MyBundle.message("browse_pod_file_download")
        } else {
            MyBundle.message("browse_pod_dir_upload")
        }
        // 下载模式用独立动作按钮（直接下载 / 压缩下载），不用内置 OK 按钮
        if (mode == Mode.UPLOAD) {
            isOKActionEnabled = true
            setOKButtonText(MyBundle.message("use_this_directory"))
        }
        init()
        // 调用方没指定路径时，后台探测容器的当前工作目录作为起点
        if (pendingInitialPath == null) {
            resolveStartDirectoryThenLoad()
        } else {
            loadDirectory(currentPath)
        }
    }

    /**
     * 根据当前选中项更新 OK 按钮状态。
     *
     * - 下载模式：选中普通文件或目录才可确认（目录会打包成 tar 下载）
     * - 上传模式：始终可确认（表示使用当前目录）
     */
    private fun updateOkEnabled() {
        if (mode == Mode.UPLOAD) {
            isOKActionEnabled = true
            return
        }
        val item = fileList.selectedValue
        isOKActionEnabled = item != null
    }

    /**
     * 同步下载按钮状态：
     * - 「直接下载」只在选中普通文件时可用（目录没法原样传）
     * - 「压缩下载」选中文件或目录都可用
     */
    private fun syncActionButtons() {
        if (mode != Mode.DOWNLOAD) return
        val item = fileList.selectedValue
        downloadAction.isEnabled = item != null && !item.entry.isDirectory
        downloadArchiveAction.isEnabled = item != null
    }

    /** 在后台探测起始目录，避免在 EDT 上发网络请求 */
    private fun resolveStartDirectoryThenLoad() {
        statusLabel.text = MyBundle.message("loading")
        object : Task.Backgroundable(project, MyBundle.message("loading"), false) {
            private var start: String = "/"

            override fun run(indicator: ProgressIndicator) {
                start = runCatching {
                    service.guessPodStartDirectory(cluster, namespace, podName)
                }.getOrDefault("/")
            }

            override fun onFinished() {
                ApplicationManager.getApplication().invokeLater {
                    loadDirectory(start)
                }
            }
        }.queue()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JBPanel<JBPanel<*>>(BorderLayout(0, JBUI.scale(8)))
        panel.preferredSize = Dimension(660, 460)
        panel.border = JBUI.Borders.empty(10)

        // 路径栏：可编辑，回车跳转
        val pathPanel = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(6), 0)).apply {
            add(JBLabel(MyBundle.message("pod_path")), BorderLayout.WEST)
            add(pathField, BorderLayout.CENTER)
            add(
                JButton(AllIcons.Actions.Refresh).apply {
                    isBorderPainted = false
                    isContentAreaFilled = false
                    toolTipText = MyBundle.message("refresh")
                    addActionListener { loadDirectory(PodFileListing.normalize(pathField.text)) }
                },
                BorderLayout.EAST
            )
        }
        pathField.addActionListener { loadDirectory(PodFileListing.normalize(pathField.text)) }

        fileList.apply {
            cellRenderer = EntryRenderer()
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) activateSelection()
                }
            })
            addListSelectionListener {
                val item = selectedValue
                if (item != null) {
                    statusLabel.text = if (item.entry.isDirectory) {
                        MyBundle.message("pod_dir_hint")
                    } else {
                        MyBundle.message("pod_file_size", item.entry.humanSize())
                    }
                }
                // 下载模式下只有选中「普通文件」才允许确认；
                // 选中目录/.. 时点确认是进入目录，不需要 OK。
                updateOkEnabled()
            }
        }
        // 选择变化时同步两个下载按钮的可用状态：
        // 目录只能压缩下载，文件两种都行
        fileList.addListSelectionListener { syncActionButtons() }

        // 用 ToolbarDecorator 套出 IDE 标准的列表外观（边框、背景、滚动条样式）
        val decorated = com.intellij.ui.ToolbarDecorator.createDecorator(fileList)
            .disableAddAction()
            .disableRemoveAction()
            .disableUpDownActions()
            .createPanel()

        panel.add(pathPanel, BorderLayout.NORTH)
        panel.add(decorated, BorderLayout.CENTER)

        val bottom = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            border = JBUI.Borders.emptyTop(6)
            add(statusLabel, BorderLayout.WEST)
        }
        panel.add(bottom, BorderLayout.SOUTH)
        return panel
    }

    override fun createActions(): Array<Action> =
        if (mode == Mode.DOWNLOAD) {
            // 文件：可直接下载，也可压缩下载
            // 目录：只能压缩下载（整个目录打成 tar.gz）
            arrayOf(downloadAction, downloadArchiveAction, cancelAction)
        } else {
            arrayOf(okAction, cancelAction)
        }

    /** 直接下载选中的文件（二进制原样传输） */
    private val downloadAction: Action = object : DialogWrapperAction(
        MyBundle.message("download_directly")
    ) {
        override fun doAction(e: java.awt.event.ActionEvent?) {
            val item = fileList.selectedValue ?: return
            if (item.entry.isDirectory) return   // 目录不支持逐个传输
            selectedPath = PodFileListing.child(currentPath, item.entry.name)
            archiveMode = false
            close(OK_EXIT_CODE)
        }

    }

    /** 压缩下载：目录递归打包，文件也压缩（日志类收益明显） */
    private val downloadArchiveAction: Action = object : DialogWrapperAction(
        MyBundle.message("download_archive")
    ) {
        override fun doAction(e: java.awt.event.ActionEvent?) {
            val item = fileList.selectedValue ?: return
            selectedPath = if (item.isParent) currentPath
            else PodFileListing.child(currentPath, item.entry.name)
            archiveMode = true
            close(OK_EXIT_CODE)
        }

    }

    /** true 表示走压缩打包下载 */
    var archiveMode: Boolean = false
        private set

    override fun getPreferredFocusedComponent(): JComponent = fileList

    override fun doOKAction() {
        // 下载模式的两个动作已经独立处理，OK 只用于上传确认
        if (mode == Mode.UPLOAD) super.doOKAction()
    }

    private fun activateSelection() {
        val item = fileList.selectedValue ?: return
        if (item.entry.isDirectory) {
            if (item.isParent) loadDirectory(PodFileListing.parent(currentPath))
            else loadDirectory(PodFileListing.child(currentPath, item.entry.name))
        } else if (mode == Mode.DOWNLOAD) {
            doOKAction()
        }
    }

    /**
     * 后台加载目录，避免在 EDT 上做网络请求。
     */
    private fun loadDirectory(path: String) {
        val target = PodFileListing.normalize(path)
        statusLabel.text = MyBundle.message("loading")
        fileList.isEnabled = false

        object : Task.Backgroundable(project, MyBundle.message("loading"), false) {
            private var entries: List<PodFileEntry> = emptyList()
            private var error: String? = null

            override fun run(indicator: ProgressIndicator) {
                try {
                    entries = service.listPodDirectory(cluster, namespace, podName, target)
                } catch (e: Exception) {
                    error = e.message
                }
            }

            override fun onFinished() {
                ApplicationManager.getApplication().invokeLater {
                    fileList.isEnabled = true
                    if (error != null) {
                        statusLabel.text = MyBundle.message("pod_list_failed", error ?: "")
                        return@invokeLater
                    }
                    currentPath = target
                    pathField.text = target
                    rebuildList(entries)
                }
            }
        }.queue()
    }

    private fun rebuildList(entries: List<PodFileEntry>) {
        listModel.clear()
        // 非根目录时提供上级入口
        if (currentPath != "/") {
            listModel.addElement(EntryItem(PodFileEntry("..", isDirectory = true, size = 0), isParent = true))
        }
        entries.forEach { listModel.addElement(EntryItem(it)) }
        if (listModel.size() > 0) fileList.selectedIndex = 0
        statusLabel.text = MyBundle.message("pod_item_count", entries.size.toString())
    }

    /** 列表项：包装真实条目，并标记「上级目录」这种特殊项 */
    private class EntryItem(val entry: PodFileEntry, val isParent: Boolean = false)

    private class EntryRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
        ): java.awt.Component {
            val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
            val item = value as? EntryItem ?: return comp
            val e = item.entry
            when {
                item.isParent -> {
                    icon = AllIcons.Nodes.Folder
                    text = ".."
                }
                e.isDirectory -> {
                    icon = AllIcons.Nodes.Folder
                    text = e.name + "/"
                }
                else -> {
                    icon = AllIcons.FileTypes.Unknown
                    text = "${e.name}    ${e.humanSize()}"
                }
            }
            border = JBUI.Borders.empty(2, 4)
            return comp
        }
    }
}
