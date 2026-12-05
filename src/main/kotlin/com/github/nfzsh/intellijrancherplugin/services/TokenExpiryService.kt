package com.github.nfzsh.intellijrancherplugin.services

import com.github.nfzsh.intellijrancherplugin.MyBundle
import com.github.nfzsh.intellijrancherplugin.settings.Settings
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Rancher API Token 有效期监控。
 *
 * 背景：Rancher 的 API Token 由服务端 `kubeconfig-default-token-ttl-minutes` 决定有效期
 * （默认 30 天），**无法通过 API 续期**，只能重新生成。因此这里做的是「提前发现 + 主动提醒」，
 * 而不是自动续期。
 *
 * 提醒策略：
 * - 已过期：每次启动都提醒（错误级）
 * - 剩余 ≤ [WARN_THRESHOLD_DAYS] 天：提醒一次（警告级）
 * - 其余：不打扰
 */
@Service(Service.Level.PROJECT)
class TokenExpiryService(private val project: Project) {

    companion object {
        /** 距离过期多少天开始提醒 */
        private const val WARN_THRESHOLD_DAYS = 7L

        private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        private const val NOTIFICATION_GROUP = "Rancher Token"
    }

    /** 记录已经提醒过的状态，避免同一状态下反复弹通知 */
    private var lastNotifiedState: String? = null

    /** 在后台线程查询 token 过期时间，回到 EDT 弹通知 */
    fun checkAndNotify() {
        val settings = Settings(project)
        if (settings.rancherHost.isBlank() || settings.rancherApiKey.isBlank()) {
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val expiresAt = try {
                RancherInfoService.getTokenExpiredTime(settings.rancherHost, settings.rancherApiKey)
            } catch (e: Exception) {
                thisLogger().debug("Failed to query Rancher token expiry", e)
                null
            } ?: return@executeOnPooledThread

            val now = LocalDateTime.now()
            val daysLeft = Duration.between(now, expiresAt).toDays()
            val state = when {
                !expiresAt.isAfter(now) -> "expired@$expiresAt"
                daysLeft <= WARN_THRESHOLD_DAYS -> "warning@$expiresAt"
                else -> "ok@$expiresAt"
            }
            if (state == lastNotifiedState) return@executeOnPooledThread
            lastNotifiedState = state

            ApplicationManager.getApplication().invokeLater {
                when {
                    !expiresAt.isAfter(now) -> notify(
                        MyBundle.message("token_expiry_expired", DATE_FORMAT.format(expiresAt)),
                        NotificationType.ERROR
                    )

                    daysLeft <= WARN_THRESHOLD_DAYS -> notify(
                        MyBundle.message(
                            "token_expiry_warning",
                            daysLeft.toString(),
                            DATE_FORMAT.format(expiresAt)
                        ),
                        NotificationType.WARNING
                    )
                    // 有效期充足：不打扰用户
                }
            }
        }
    }

    private fun notify(content: String, type: NotificationType) {
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(MyBundle.message("token_expiry_title"), content, type)

        notification.addAction(object : NotificationAction(MyBundle.message("open_settings")) {
            override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "Rancher Plugin Setting")
                notification.expire()
            }
        })
        notification.notify(project)
    }
}
