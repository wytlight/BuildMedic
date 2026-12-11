package io.github.wytlight.buildmedic

// Step 1 spike: three candidate ways to notice a failed build. Each logs "BuildMedic hook" to idea.log
// and shows a balloon, so we can see which ones fire for Android Studio's own builds.
// ponytail: throwaway probe; step 2 keeps only the hook(s) that work and deletes the rest.

import com.android.tools.idea.gradle.project.build.BuildContext
import com.android.tools.idea.gradle.project.build.BuildStatus
import com.android.tools.idea.gradle.project.build.GradleBuildListener
import com.intellij.build.issue.BuildIssue
import com.intellij.execution.process.ProcessOutputType
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener
import com.intellij.openapi.project.Project
import org.jetbrains.plugins.gradle.issue.GradleIssueChecker
import org.jetbrains.plugins.gradle.issue.GradleIssueData
import java.util.concurrent.ConcurrentHashMap

private fun report(hook: String, project: Project?, detail: String) {
    val firstLine = detail.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(200)
    Logger.getInstance("BuildMedic").warn("BuildMedic hook [$hook] fired: $firstLine")
    NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
        .createNotification("BuildMedic saw a failed build", "via $hook: $firstLine", NotificationType.WARNING)
        .notify(project)
}

/** Hook A: JetBrains' generic listener for every Gradle task run. Also sees the raw output. */
class TaskListenerProbe : ExternalSystemTaskNotificationListener {
    private val output = ConcurrentHashMap<ExternalSystemTaskId, StringBuilder>()

    override fun onTaskOutput(id: ExternalSystemTaskId, text: String, outputType: ProcessOutputType) {
        output.getOrPut(id) { StringBuilder() }.append(text)
    }

    // The newer (projectPath, id, ...) overloads forward to these older ones, so overriding these catches both.
    @Deprecated("Overrides a deprecated platform method")
    override fun onFailure(id: ExternalSystemTaskId, e: Exception) {
        val captured = output[id]?.length ?: 0
        report("task listener (${id.type}, $captured chars of output)", id.findProject(), e.message ?: e.javaClass.name)
    }

    @Deprecated("Overrides a deprecated platform method")
    override fun onEnd(id: ExternalSystemTaskId) {
        output.remove(id)
    }
}

/** Hook B: Gradle issue checker. Its result is shown in the Build window with quick-fix links. */
class IssueCheckerProbe : GradleIssueChecker {
    override fun check(issueData: GradleIssueData): BuildIssue? {
        report("issue checker", null, issueData.error.message ?: issueData.error.javaClass.name)
        return null
    }
}

/** Hook C: Android Studio's own build-finished event (Make, Run, Build APK). No output text. */
class StudioBuildProbe(private val project: Project) : GradleBuildListener {
    override fun buildStarted(context: BuildContext) {}

    override fun buildFinished(status: BuildStatus, context: BuildContext) {
        if (status == BuildStatus.FAILED) report("Studio build event", project, "tasks ${context.gradleTasks}")
    }
}
