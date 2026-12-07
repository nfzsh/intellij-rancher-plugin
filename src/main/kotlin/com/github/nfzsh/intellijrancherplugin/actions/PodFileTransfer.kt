package com.github.nfzsh.intellijrancherplugin.actions

import com.github.nfzsh.intellijrancherplugin.MyBundle
import com.github.nfzsh.intellijrancherplugin.services.RancherInfoService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import java.io.File

/**
 * Pod 文件上传/下载的 UI 入口。
 *
 * 下载走 [PodFileBrowserDialog]：先读取 Pod 内真实目录并逐层浏览，
 * 选中文件后再选择本地保存位置。
 *
 * 上传：先选本地文件，再用同一个浏览器选择 Pod 内的目标目录。
 */
class PodFileTransfer(private val project: Project) {

    private val service = project.service<RancherInfoService>()

    fun download(cluster: String, namespace: String, podName: String, startPath: String?) {
        val dialog = PodFileBrowserDialog(
            project, cluster, namespace, podName,
            PodFileBrowserDialog.Mode.DOWNLOAD, startPath
        )
        if (!dialog.showAndGet()) return
        val remotePath = dialog.selectedPath ?: return
        val useArchive = dialog.archiveMode

        // 压缩下载的默认文件名带 .tar.gz，直接下载保留原文件名
        val defaultName = if (useArchive) {
            remotePath.substringAfterLast('/').ifBlank { "pod-dir" } + ".tar.gz"
        } else {
            remotePath.substringAfterLast('/')
        }
        val localTarget = chooseSaveTarget(defaultName) ?: return

        object : Task.Backgroundable(project, MyBundle.message("downloading_pod_file"), true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = MyBundle.message("downloading_pod_file")
                val bytes = if (useArchive) {
                    service.downloadAsArchive(cluster, namespace, podName, remotePath)
                } else {
                    service.downloadFileFromPod(cluster, namespace, podName, remotePath)
                }
                if (bytes == null) {
                    notifyError(MyBundle.message("pod_file_download_failed"))
                    return
                }
                try {
                    localTarget.parentFile?.mkdirs()
                    localTarget.writeBytes(bytes)
                    notifyInfo(MyBundle.message("pod_file_download_ok", localTarget.absolutePath, bytes.size.toString()))
                } catch (e: Exception) {
                    thisLogger().warn("Failed to save downloaded pod file", e)
                    notifyError(MyBundle.message("pod_file_save_failed", e.message ?: ""))
                }
            }
        }.queue()
    }

    fun upload(cluster: String, namespace: String, podName: String, startPath: String?) {
        val file = chooseLocalFile() ?: return

        val dialog = PodFileBrowserDialog(
            project, cluster, namespace, podName,
            PodFileBrowserDialog.Mode.UPLOAD, startPath
        )
        // 上传模式确认的是「目录」，因此允许直接 OK 当前目录
        if (!dialog.showAndGet()) return
        val remoteDir = dialog.currentPathOrNull() ?: return

        object : Task.Backgroundable(project, MyBundle.message("uploading_pod_file"), true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = MyBundle.message("uploading_pod_file")
                val ok = service.uploadFileToPod(
                    cluster, namespace, podName, remoteDir, file.name, file.readBytes()
                )
                if (ok) {
                    notifyInfo(MyBundle.message("pod_file_upload_ok", file.name, remoteDir))
                } else {
                    notifyError(MyBundle.message("pod_file_upload_failed"))
                }
            }
        }.queue()
    }

    /**
     * 选择本地保存位置。
     *
     * 用平台的 [FileSaverDialog] 而不是 AWT 的 `JFileChooser`：
     * JFileChooser 用的是系统原生外观，与 IDE 的 Darcula/新UI 风格完全不一致。
     */
    private fun chooseSaveTarget(defaultName: String): File? {
        val descriptor = FileSaverDescriptor(
            MyBundle.message("choose_save_location"),
            MyBundle.message("choose_save_location_desc"),
            *arrayOf<String>()
        )
        val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
        // 显式用 Path 重载，避免 null 在两个重载间产生歧义
        val wrapper = dialog.save(null as java.nio.file.Path?, defaultName.ifBlank { "download.bin" })
            ?: return null
        return wrapper.file
    }

    /**
     * 选择要上传的本地文件，同样使用平台原生选择器。
     */
    private fun chooseLocalFile(): File? {
        val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
            .withTitle(MyBundle.message("choose_local_file"))
        val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return null
        return File(chosen.path)
    }

    private fun notifyInfo(message: String) = ApplicationManager.getApplication()
        .invokeLater { Messages.showInfoMessage(project, message, MyBundle.message("success")) }

    private fun notifyError(message: String) = ApplicationManager.getApplication()
        .invokeLater { Messages.showErrorDialog(project, message, MyBundle.message("error_title")) }
}
