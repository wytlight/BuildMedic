package io.github.wytlight.buildmedic

import com.intellij.openapi.util.SystemInfo
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import com.intellij.build.issue.BuildIssue
import com.intellij.build.issue.BuildIssueQuickFix
import com.intellij.build.issue.quickfix.OpenFileQuickFix
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.pom.Navigatable
import io.github.wytlight.buildmedic.core.Cause
import io.github.wytlight.buildmedic.core.ConfigAdvisor
import io.github.wytlight.buildmedic.core.DaemonLogs
import io.github.wytlight.buildmedic.core.Diagnosis
import io.github.wytlight.buildmedic.core.Explainer
import io.github.wytlight.buildmedic.core.GradleProperties
import io.github.wytlight.buildmedic.core.HeapDumps
import io.github.wytlight.buildmedic.core.OutOfMemory
import java.time.Instant
import org.jetbrains.plugins.gradle.issue.GradleIssueChecker
import org.jetbrains.plugins.gradle.issue.GradleIssueData
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

private val LOG = Logger.getInstance("BuildMedic")

/**
 * Called by Studio when a Gradle sync or build fails. Registered with order="first": otherwise JetBrains'
 * own out-of-memory checker answers first and this one never runs. Returns null for failures it doesn't
 * recognise, so Studio's usual message shows instead.
 */
class MedicIssueChecker : GradleIssueChecker {
    override fun check(issueData: GradleIssueData): BuildIssue? {
        val failure = FailureData(issueData)
        val projectDir = failure.projectDir ?: return null
        service<OutsideBuilds>().handledByStudio(projectDir) // the log watcher leaves this one alone
        // The real error is often only in Gradle's log: the build itself just says the daemon went away.
        val text = listOf(failure.text, DaemonLogs.lastBuildErrors(projectDir)).filter { it.isNotEmpty() }.joinToString("\n")
        val diagnoses = diagnose(text, failure.jvmArguments, projectDir)
        LOG.info("BuildMedic: ${diagnoses.map { it.cause }} for failure chain:\n${text.take(4000)}")
        if (diagnoses.isEmpty()) return null
        // Studio syncs run a "phased build action"; builds say "Could not execute build".
        val retry = if (text.lineSequence().first().contains("phased", ignoreCase = true)) Retry.SYNC else Retry.BUILD
        notifyFailure(diagnoses, projectDir, retry)
        return MedicIssue(diagnoses, projectDir)
    }
}

/**
 * Explains a failed build of [projectDir], and remembers an out-of-memory one: that's what lets the Memory settings tab
 * suggest a higher limit, and the pop-up then names the same numbers as that tab. [buildJvmArgs]: the daemon's own.
 */
internal fun diagnose(text: String, buildJvmArgs: List<String>, projectDir: Path): List<Diagnosis> {
    val settings = ConfigAdvisor.settings(projectDir)
    // Studio may not hand over the daemon's settings when it vanished; the files say what it was started with.
    val jvmArgs = buildJvmArgs.ifEmpty { settings.firstOrNull { it.key == "org.gradle.jvmargs" }?.value?.split(Regex("\\s+")).orEmpty() }
    val dump = HeapDumps.recentGradleDump(projectDir)
    val causes = Explainer.explain(text, jvmArgs, heapDump = dump).map { it.cause }
    val (limits, current) = if (SystemInfo.isMac) MacMemory.now().run {
        val now = ConfigAdvisor.advise(settings, ramMb, studioMb, emulatorsMb).limits
        OomHistory.record(causes, Explainer.xmx(jvmArgs) ?: now.gradleXmxMb, now.kotlinXmxMb, projectDir)
        ConfigAdvisor.advise(settings, ramMb, studioMb, emulatorsMb, OomHistory.all()).limits to now
    } else null to null
    return Explainer.explain(text, jvmArgs, limits, dump, current)
}

/**
 * The Build window entry is easy to miss (Studio selects its own raw error first), so also pop up the fix. At most two
 * buttons: a third gets hidden under "More". [retry] is null for a build that didn't come from Studio.
 */
internal fun notifyFailure(diagnoses: List<Diagnosis>, projectDir: Path, retry: Retry?) {
    val project = ProjectManager.getInstance().openProjects.let { open ->
        open.firstOrNull { it.basePath?.let(Path::of) == projectDir } ?: open.firstOrNull().takeIf { retry == null }
    }
    val first = diagnoses.first()
    val also = diagnoses.drop(1).joinToString("") { "<br>Also: ${it.title}." }
    val where = if (retry == null) "A build outside Android Studio failed, in ${projectDir.fileName}.<br>" else ""
    val notification = NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
        .createNotification("BuildMedic: ${first.title}", where + first.fix + also, NotificationType.ERROR)
    if (project != null) {
        // Memory limits depend on each Mac, so the fix goes in the user's own file, not the team's.
        first.settingKey?.let { key ->
            notification.addAction(NotificationAction.createSimple("Open your gradle.properties") {
                openGradleProperties(project, GradleProperties.userFile(), key)
            })
        }
        if (SystemInfo.isMac && first.cause == Cause.DISK_FULL) { // the Disk tab measures with du and macOS folders
            notification.addAction(NotificationAction.createSimpleExpiring("Open the Disk tab") { openDiskTab(project) })
        }
        // Every cause but a full disk or a missing device is fixed, or finished off, by fresh daemons.
        if (SystemInfo.isMac && diagnoses.any { it.cause != Cause.DISK_FULL && it.cause != Cause.NO_DEVICE }) { // stopping daemons uses ps (macOS only for now)
            notification.addAction(NotificationAction.createSimpleExpiring("Stop daemons") { stopDaemons(project, retry) }) // the result pop-up takes over
        }
    }
    notification.notify(project)
}

private class MedicIssue(diagnoses: List<Diagnosis>, projectDir: Path) : BuildIssue {
    override val title = diagnoses.first().title
    override val quickFixes: List<BuildIssueQuickFix>
    override val description: String

    init {
        val fixes = mutableListOf<BuildIssueQuickFix>()
        description = diagnoses.joinToString("\n\n") { d ->
            val links = d.settingKey?.let { key ->
                val yours = OpenPropertiesFix(GradleProperties.userFile(), key, "buildmedic.open.user.$key").also { fixes += it }
                val team = OpenPropertiesFix(projectDir.resolve("gradle.properties"), key, "buildmedic.open.project.$key").also { fixes += it }
                "\n<a href=\"${yours.id}\">Open your gradle.properties</a> (this Mac only; it replaces the project's whole line, " +
                    "so copy over the project's other options)" +
                    "\n<a href=\"${team.id}\">Open the project's gradle.properties</a> (the whole team, through Git)"
            }.orEmpty()
            "BuildMedic: ${d.title}\n${d.explanation}\n\nWhat to do: ${d.fix}$links"
        }
        quickFixes = fixes.distinctBy { it.id }
    }

    override fun getNavigatable(project: Project): Navigatable? = null
}

private class OpenPropertiesFix(private val file: Path, private val key: String, override val id: String) : BuildIssueQuickFix {
    override fun runQuickFix(project: Project, dataContext: DataContext): CompletableFuture<*> {
        openGradleProperties(project, file, key)
        return CompletableFuture.completedFuture(null)
    }
}

/** Opens a gradle.properties at [key], creating the file first if it doesn't exist yet (common for ~/.gradle). */
fun openGradleProperties(project: Project, file: Path, key: String) {
    // The personal file usually holds passwords and signing keys: opening it puts them on screen.
    if (file == GradleProperties.userFile() && Messages.showOkCancelDialog(project,
            "Your own gradle.properties often holds passwords and signing keys, and opening it shows them on screen.\n\n" +
                "Check nobody can see your screen and you aren't recording or sharing it. " +
                "To avoid opening it at all, use \"Copy line\" in BuildMedic's Memory settings tab and paste the line in yourself.",
            "BuildMedic: Open Your gradle.properties?", "Open", "Cancel", Messages.getWarningIcon()) != Messages.OK) return
    if (!Files.exists(file)) runCatching { Files.createDirectories(file.parent); Files.createFile(file) }
        .onFailure { LOG.warn("BuildMedic couldn't create $file", it) }
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
    OpenFileQuickFix.showFile(project, file, key)
}

/**
 * Out-of-memory failures BuildMedic has seen, app-wide (your own gradle.properties covers every project).
 * Stored as "CAUSE|limitMb|epochMillis|project" lines, newest last.
 */
object OomHistory {
    private const val KEY = "buildmedic.outOfMemory"
    fun interface Listener { fun recorded() }
    val TOPIC: Topic<Listener> = Topic.create("BuildMedic out of memory", Listener::class.java)
    private val kinds = setOf(Cause.GRADLE_HEAP, Cause.KOTLIN_DAEMON_MEMORY)

    fun all(): List<OutOfMemory> = PropertiesComponent.getInstance().getValue(KEY).orEmpty().lines().mapNotNull { line ->
        val (cause, mb, at, project) = line.split('|', limit = 4).takeIf { it.size == 4 } ?: return@mapNotNull null
        OutOfMemory(runCatching { Cause.valueOf(cause) }.getOrNull() ?: return@mapNotNull null,
            mb.toLongOrNull() ?: return@mapNotNull null, Instant.ofEpochMilli(at.toLongOrNull() ?: return@mapNotNull null), project)
    }

    fun record(causes: List<Cause>, gradleMb: Long, kotlinMb: Long, projectDir: Path) {
        val now = Instant.now()
        val old = all()
        val new = causes.filter { it in kinds }.map { OutOfMemory(it, if (it == Cause.GRADLE_HEAP) gradleMb else kotlinMb, now, projectDir.fileName.toString()) }
            // Studio asks the checker twice per failure.
            .filterNot { n -> old.any { it.cause == n.cause && it.limitMb == n.limitMb && it.at > now.minusSeconds(60) } }
        if (new.isEmpty()) return
        PropertiesComponent.getInstance().setValue(KEY, (old + new).takeLast(20)
            .joinToString("\n") { "${it.cause}|${it.limitMb}|${it.at.toEpochMilli()}|${it.project}" })
        ApplicationManager.getApplication().messageBus.syncPublisher(TOPIC).recorded()
    }
}
