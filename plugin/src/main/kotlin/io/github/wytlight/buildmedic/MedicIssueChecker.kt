package io.github.wytlight.buildmedic

import com.intellij.build.issue.BuildIssue
import com.intellij.build.issue.BuildIssueQuickFix
import com.intellij.build.issue.quickfix.OpenFileQuickFix
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.pom.Navigatable
import io.github.wytlight.buildmedic.core.Diagnosis
import io.github.wytlight.buildmedic.core.Explainer
import io.github.wytlight.buildmedic.core.GradleProperties
import org.jetbrains.plugins.gradle.issue.GradleIssueChecker
import org.jetbrains.plugins.gradle.issue.GradleIssueData
import java.nio.file.Path

private val LOG = Logger.getInstance("BuildMedic")

/**
 * Called by Studio when a Gradle sync or build fails. Registered with order="first": otherwise JetBrains'
 * own out-of-memory checker answers first and this one never runs. Returns null for failures it doesn't
 * recognise, so Studio's usual message shows instead.
 */
class MedicIssueChecker : GradleIssueChecker {
    override fun check(issueData: GradleIssueData): BuildIssue? {
        // toString() keeps the original exception class (e.g. java.lang.OutOfMemoryError) across Gradle's wrappers.
        val text = generateSequence(issueData.error) { it.cause }.take(30).joinToString("\n") { it.toString() }
        val jvmArgs = issueData.buildEnvironment?.java?.jvmArguments.orEmpty()
        val diagnoses = Explainer.explain(text, jvmArgs)
        LOG.info("BuildMedic: ${diagnoses.map { it.cause }} for failure chain:\n${text.take(4000)}")
        if (diagnoses.isEmpty()) return null
        val projectDir = Path.of(issueData.projectPath)
        notify(diagnoses, projectDir)
        return MedicIssue(diagnoses, projectDir)
    }

    /** The Build window entry is easy to miss (Studio selects its own raw error first), so also pop up the fix. */
    private fun notify(diagnoses: List<Diagnosis>, projectDir: Path) {
        val project = ProjectManager.getInstance().openProjects.firstOrNull { it.basePath?.let(Path::of) == projectDir }
        val first = diagnoses.first()
        val also = diagnoses.drop(1).joinToString("") { "<br>Also: ${it.title}." }
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
            .createNotification("BuildMedic: ${first.title}", first.fix + also, NotificationType.ERROR)
        if (project != null) {
            first.settingKey?.let { key ->
                val file = GradleProperties.fileFor(key, projectDir)
                notification.addAction(NotificationAction.createSimple("Open ${file.fileName}") {
                    OpenFileQuickFix.showFile(project, file, key)
                })
            }
            notification.addAction(NotificationAction.createSimple("Show details") {
                ToolWindowManager.getInstance(project).getToolWindow("Build")?.activate(null) // Studio's Build window id
            })
        }
        notification.notify(project)
    }
}

private class MedicIssue(diagnoses: List<Diagnosis>, projectDir: Path) : BuildIssue {
    override val title = diagnoses.first().title
    override val quickFixes: List<BuildIssueQuickFix>
    override val description: String

    init {
        val fixes = mutableListOf<BuildIssueQuickFix>()
        description = diagnoses.joinToString("\n\n") { d ->
            val link = d.settingKey?.let { key ->
                val file = GradleProperties.fileFor(key, projectDir)
                val fix = OpenFileQuickFix(file, key).also { fixes += it }
                "\n<a href=\"${fix.id}\">Open ${file.fileName} (${pretty(file)})</a>"
            }.orEmpty()
            "BuildMedic: ${d.title}\n${d.explanation}\n\nWhat to do: ${d.fix}$link"
        }
        quickFixes = fixes.distinctBy { it.id }
    }

    override fun getNavigatable(project: Project): Navigatable? = null

    private fun pretty(file: Path) =
        if (file.startsWith(GradleProperties.defaultUserHome())) "your personal Gradle settings" else "this project"
}
