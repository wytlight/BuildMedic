package io.github.wytlight.buildmedic

import com.intellij.openapi.util.SystemInfo
import com.android.tools.idea.gradle.project.build.GradleBuildState
import com.android.tools.idea.gradle.project.build.invoker.GradleBuildInvoker
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.BranchChangeListener
import io.github.wytlight.buildmedic.core.Daemons
import java.io.File

/** What "Try again" repeats: the sync, or the Gradle tasks of the build that just failed. */
enum class Retry { SYNC, BUILD }

private const val AUTO_STOP_KEY = "buildmedic.stopDaemonsOnBranchSwitch"

private fun daemons(n: Int) = if (n == 1) "1 daemon" else "$n daemons"

private fun gb(mb: Long) = if (mb >= 1024) "%.1f GB".format(mb / 1024.0) else "$mb MB"

/** Asks first, then stops the Gradle and Kotlin daemons: the Memory tab's link and the Tools menu item. */
fun confirmAndStopDaemons(project: Project) {
    val ok = Messages.showOkCancelDialog(project,
        "Stop the Gradle and Kotlin daemons now?\n\nA build that's running will fail. The next build starts a bit slower while new daemons warm up.",
        "BuildMedic: Stop Daemons?", "Stop Daemons", "Cancel", Messages.getQuestionIcon())
    if (ok == Messages.OK) stopDaemons(project, retry = null)
}

/**
 * Stops this user's Gradle and Kotlin daemons (only those in [only], if given) in the background, then reports what
 * happened and calls [then] on the UI thread.
 */
fun stopDaemons(project: Project?, retry: Retry?, only: Set<Long>? = null, then: () -> Unit = {}) {
    object : Task.Backgroundable(project, "Stopping Gradle and Kotlin daemons", false) {
        override fun onFinished() = then()

        override fun run(indicator: ProgressIndicator) {
            val daemons = Daemons.list().filter { only == null || it.pid in only }
            if (daemons.isEmpty()) {
                notifyResult(project, "No Gradle or Kotlin daemons were running.", NotificationType.INFORMATION, retry)
                return
            }
            val busy = Daemons.busy(daemons)
            val toStop = if (busy.isEmpty()) daemons else when (askAboutBusy(project, busy.size)) {
                0 -> daemons
                1 -> daemons.filter { it.pid !in busy }
                else -> return
            }
            if (toStop.isEmpty()) return
            val r = Daemons.stop(toStop)
            val forced = if (r.forced > 0) " ${r.forced} didn't respond and had to be force-stopped." else ""
            val stuck = if (r.stillRunning > 0) " ${r.stillRunning} could not be stopped; restarting your Mac will clear them." else ""
            notifyResult(
                project,
                "Stopped ${daemons(r.stopped)}, freeing about ${gb(r.freedMb)}.$forced$stuck " +
                    "The next build will be a bit slower while they warm up.",
                if (r.stillRunning > 0) NotificationType.WARNING else NotificationType.INFORMATION,
                retry,
            )
        }
    }.queue()
}

/** 0 = stop all, 1 = only the idle ones, anything else = cancel. */
private fun askAboutBusy(project: Project?, count: Int): Int {
    var choice = 2
    ApplicationManager.getApplication().invokeAndWait {
        choice = Messages.showDialog(
            project,
            "${daemons(count)} ${if (count == 1) "seems" else "seem"} to be working right now. Another build may be running (another window, the Terminal, " +
                "VS Code) and would fail, or a daemon may be stuck after running out of memory.",
            "BuildMedic: Stop Busy Daemons?",
            arrayOf("Stop All", "Only the Idle Ones", "Cancel"),
            0,
            Messages.getWarningIcon(),
        )
    }
    return choice
}

private fun notifyResult(project: Project?, text: String, type: NotificationType, retry: Retry?) {
    val n = NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
        .createNotification("BuildMedic: daemons stopped", text, type)
    if (project != null && retry != null) {
        n.addAction(NotificationAction.createSimpleExpiring(if (retry == Retry.SYNC) "Sync again" else "Build again") {
            tryAgain(project, retry)
        })
    }
    n.notify(project)
}

private fun tryAgain(project: Project, retry: Retry) {
    when (retry) {
        Retry.SYNC -> ActionManager.getInstance().getAction("Android.SyncProject")?.let { action ->
            val event = AnActionEvent.createEvent(action, SimpleDataContext.getProjectContext(project),
                action.templatePresentation.clone(), ActionPlaces.NOTIFICATION, ActionUiKind.NONE, null)
            ActionUtil.performAction(action, event)
        }
        Retry.BUILD -> {
            val last = GradleBuildState.getInstance(project).lastFinishedBuildSummary?.context ?: return
            val root = project.basePath ?: return
            val request = GradleBuildInvoker.Request.Builder(project, File(root), last.gradleTasks, null)
                .setMode(last.buildMode)
                .build()
            GradleBuildInvoker.getInstance(project).executeTasks(request)
        }
    }
}

/** After a branch switch, offer to stop the daemons still holding memory from before it (or do it, if the user chose that). */
class BranchSwitchListener(private val project: Project) : BranchChangeListener {
    override fun branchWillChange(branchName: String) {}

    override fun branchHasChanged(branchName: String) {
        if (!SystemInfo.isMac) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val daemons = Daemons.list()
            if (daemons.isEmpty()) return@executeOnPooledThread
            if (PropertiesComponent.getInstance().getBoolean(AUTO_STOP_KEY)) {
                stopDaemons(project, retry = null)
                return@executeOnPooledThread
            }
            NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic branch switch")
                .createNotification(
                    "BuildMedic: free memory after the branch switch?",
                    "${daemons(daemons.size)} from before the switch are using about " +
                        "${gb(daemons.sumOf { it.memoryMb })}. Stopping them frees that memory and avoids lock errors; " +
                        "the next build will be a bit slower while they warm up.",
                    NotificationType.INFORMATION,
                )
                .addAction(NotificationAction.createSimpleExpiring("Stop daemons") { stopDaemons(project, retry = null) })
                .addAction(NotificationAction.createSimpleExpiring("Always do this") {
                    PropertiesComponent.getInstance().setValue(AUTO_STOP_KEY, true)
                    stopDaemons(project, retry = null)
                    NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic branch switch")
                        .createNotification(
                            "BuildMedic will now stop daemons after every branch switch.",
                            NotificationType.INFORMATION,
                        )
                        .addAction(object : NotificationAction("Undo") {
                            override fun actionPerformed(e: AnActionEvent, n: Notification) {
                                PropertiesComponent.getInstance().unsetValue(AUTO_STOP_KEY)
                                n.expire()
                            }
                        })
                        .notify(project)
                })
                .notify(project)
        }
    }
}
