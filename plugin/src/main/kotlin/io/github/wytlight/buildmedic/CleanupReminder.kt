package io.github.wytlight.buildmedic

import com.intellij.openapi.util.SystemInfo
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindowManager
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.DiskCleanup
import io.github.wytlight.buildmedic.core.Reminder
import java.time.Instant

const val REMINDER_ON_KEY = "buildmedic.cleanupReminder"
private const val LAST_CHECK_KEY = "buildmedic.cleanupReminder.lastCheck"
private const val LAST_BUILD_KEY = "buildmedic.cleanupReminder.lastBuild"

/** On project open: after a Studio update or every few weeks, measure quietly and suggest a cleanup if it's worth it. */
class CleanupReminder : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (!SystemInfo.isMac) return
        val props = PropertiesComponent.getInstance() // app-wide, so several open projects don't each remind
        if (!props.getBoolean(REMINDER_ON_KEY, true)) return
        val build = ApplicationInfo.getInstance().build.asString()
        val last = props.getValue(LAST_CHECK_KEY)?.toLongOrNull()?.let(Instant::ofEpochMilli)
        val why = Reminder.due(Instant.now(), last, props.getValue(LAST_BUILD_KEY), build)
        props.setValue(LAST_BUILD_KEY, build)
        if (last != null && why == null) return
        props.setValue(LAST_CHECK_KEY, System.currentTimeMillis().toString())
        if (why == null) return

        object : Task.Backgroundable(project, "BuildMedic: checking disk space", true) {
            override fun run(indicator: ProgressIndicator) {
                val items = DiskCleanup.scan(scanEnv(project)).sortedByDescending { it.sizeKb }
                val safeKb = items.filter { it.recommended }.sumOf { it.sizeKb }
                if (safeKb < Reminder.MIN_SAFE_KB) return
                val reason = if (why == Reminder.Why.STUDIO_UPDATED) "Android Studio was updated, so the old version's files can go."
                    else "It's been a few weeks since BuildMedic last looked."
                NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic cleanup reminder")
                    .createNotification("BuildMedic: ${gb(safeKb / 1024)} can be freed safely",
                        "$reason Nothing is removed until you review it in the Disk tab.", NotificationType.INFORMATION)
                    .addAction(NotificationAction.createSimpleExpiring("Review in Disk Tab") { openDiskTab(project, items) })
                    .addAction(NotificationAction.createSimpleExpiring("Don't Remind Me") {
                        props.setValue(REMINDER_ON_KEY, false, true)
                    })
                    .notify(project)
            }
        }.queue()
    }
}

/** Opens the Disk tab with [items] already scanned, or starts a scan when there are none yet. */
internal fun openDiskTab(project: Project, items: List<io.github.wytlight.buildmedic.core.CleanupItem>? = null) {
    val window = ToolWindowManager.getInstance(project).getToolWindow("BuildMedic") ?: return
    window.activate {
        val content = window.contentManager.findContent("Disk") ?: return@activate
        window.contentManager.setSelectedContent(content)
        val tab = content.component.getClientProperty(DiskTab::class.java) as? DiskTab ?: return@activate
        if (items != null) tab.show(items) else tab.scan()
    }
}
