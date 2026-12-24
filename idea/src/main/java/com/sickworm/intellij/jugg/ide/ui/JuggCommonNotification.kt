package com.sickworm.intellij.jugg.ide.ui

import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationDisplayType
import com.intellij.notification.NotificationGroup
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.server.protocols.NotificationData

/**
 * Show notification for Jugg.
 */
class JuggCommonNotification(private val project: Project) {

    fun showUpgrade(downloadUrl: String) {
        show(NotificationData("Jugg is ready to upgrade", "", "Download", downloadUrl, false))
    }

    fun show(data: NotificationData) {
        try {
            doShow(data)
        } catch (e: Throwable) {
            // ignore, catch for test
        }
    }

    fun showWithActions(
        title: String,
        content: String,
        type: NotificationType = NotificationType.INFORMATION,
        isSticky: Boolean = false,
        actions: List<Pair<String, () -> Unit>> = emptyList(),
    ) {
        try {
            if (project.isDisposed) return
            val notificationGroup = getGroup(isSticky)
            val notification = notificationGroup.createNotification(title, content, type)
            for ((label, handler) in actions) {
                notification.addAction(object : AnAction(label) {
                    override fun actionPerformed(e: AnActionEvent) {
                        if (!project.isDisposed) {
                            handler()
                        }
                    }
                })
            }
            notification.notify(project)
        } catch (_: Throwable) {
            // ignore, catch for test
        }
    }

    private fun doShow(data: NotificationData) {
        val notificationGroup = getGroup(data.isSticky)
        val notification = notificationGroup.createNotification(
            data.title, data.content, NotificationType.INFORMATION)
        if (!data.buttonText.isNullOrEmpty()) {
            notification.addAction(object : AnAction(data.buttonText) {
                override fun actionPerformed(e: AnActionEvent) {
                    val jumpUrl = data.buttonText
                    if (!jumpUrl.isNullOrEmpty()) {
                        BrowserUtil.browse(jumpUrl)
                    }
                }
            })
        }
        notification.notify(project)
    }

    private fun getGroup(isSticky: Boolean): NotificationGroup {
        if (isSticky) {
            if (NotificationGroup.isGroupRegistered("Jugg Important Notification")) {
                return NotificationGroupManager.getInstance().getNotificationGroup("Jugg Important Notification")
            }
        } else {
            if (NotificationGroup.isGroupRegistered("Jugg Notification")) {
                return NotificationGroupManager.getInstance().getNotificationGroup("Jugg Notification")
            }
        }
        // hot update compat
        return NotificationGroupManager.getInstance().getNotificationGroup("Jugg Notification Group")
    }
}
