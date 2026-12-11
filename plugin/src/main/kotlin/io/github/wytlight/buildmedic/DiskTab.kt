package io.github.wytlight.buildmedic

import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.panel
import io.github.wytlight.buildmedic.core.CleanupItem
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.Daemons
import io.github.wytlight.buildmedic.core.DiskCleanup
import io.github.wytlight.buildmedic.core.Disposal
import io.github.wytlight.buildmedic.core.ScanEnv
import java.awt.BorderLayout
import java.awt.Desktop
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance("BuildMedic")

fun scanEnv(project: Project) = ScanEnv(
    home = Path.of(System.getProperty("user.home")),
    projectDir = project.basePath?.let(Path::of),
    studioApp = Path.of(PathManager.getHomePath()).parent, // ".../Android Studio.app/Contents" -> the app
    runningPids = Daemons.list().map { it.pid }.toSet(),
    runningAvds = Daemons.runningAvds(),
)

/** The "Disk" tab: what can be removed, its size and cost, and nothing goes without confirmation. */
class DiskTab(private val project: Project) {
    val component = JPanel(BorderLayout())
    private val status = JLabel("Click Scan to measure what can be cleaned up. Nothing is removed without asking.")
    private val list = JPanel(BorderLayout())
    private val cleanButton = JButton("Clean Up Selected…").apply { isEnabled = false }
    private var boxes: List<Pair<CleanupItem, JBCheckBox>> = emptyList()

    init {
        val top = JPanel(BorderLayout()).apply {
            add(JButton("Scan").apply { addActionListener { scan() } }, BorderLayout.WEST)
            add(status, BorderLayout.CENTER)
        }
        cleanButton.addActionListener { confirmAndClean() }
        val props = PropertiesComponent.getInstance()
        val remind = JBCheckBox("Remind me every 4 weeks and after Android Studio updates", props.getBoolean(REMINDER_ON_KEY, true))
        remind.addActionListener { props.setValue(REMINDER_ON_KEY, remind.isSelected, true) }
        val bottom = JPanel(BorderLayout()).apply {
            add(remind, BorderLayout.NORTH)
            add(cleanButton, BorderLayout.SOUTH)
        }
        component.add(top, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        component.add(bottom, BorderLayout.SOUTH)
        component.putClientProperty(DiskTab::class.java, this) // lets the reminder show its results here
    }

    private fun env() = scanEnv(project)

    fun scan() {
        status.text = "Starting…"
        cleanButton.isEnabled = false
        // A background task also shows Studio's own progress bar at the bottom of the window.
        object : Task.Backgroundable(project, "BuildMedic: measuring disk space", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val items = DiskCleanup.scan(env()) { step ->
                        indicator.checkCanceled()
                        indicator.text = step
                        ApplicationManager.getApplication().invokeLater { status.text = step }
                    }.sortedByDescending { it.sizeKb }
                    ApplicationManager.getApplication().invokeLater { show(items) }
                } catch (e: Exception) {
                    if (e is com.intellij.openapi.progress.ProcessCanceledException) {
                        ApplicationManager.getApplication().invokeLater { status.text = "Scan cancelled." }
                        throw e
                    }
                    LOG.warn("BuildMedic disk scan failed", e)
                    ApplicationManager.getApplication().invokeLater { status.text = "Scan failed: ${e.message}. Nothing was removed." }
                }
            }
        }.queue()
    }

    fun show(found: List<CleanupItem>) {
        val items = found.filter { it.sizeKb >= 1024 } // under 1 MB isn't worth a line, and would read "0 MB"
        val date = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneId.systemDefault())
        val made = mutableListOf<Pair<CleanupItem, JBCheckBox>>()
        val content = panel {
            if (items.isEmpty()) row { label("Nothing to clean up in the places BuildMedic checks.") }
            items.groupBy { it.category }.forEach { (category, group) ->
                group("$category  (${gb(group.sumOf { it.sizeKb } / 1024)})") {
                    group.forEach { item ->
                        val box = JBCheckBox("${item.title}  —  ${gb(item.sizeKb / 1024)}, ${verb(item.disposal)}", item.recommended)
                        box.addActionListener { updateTotal() }
                        made += item to box
                        row { cell(box) }
                        row {
                            val used = item.lastUsed?.let { " Last changed ${date.format(it)}." }.orEmpty()
                            comment("${item.why}$used You lose: ${item.cost}")
                        }
                    }
                }
            }
        }
        boxes = made
        list.removeAll()
        list.add(content, BorderLayout.NORTH)
        list.revalidate(); list.repaint()
        ApplicationManager.getApplication().invokeLater { list.scrollRectToVisible(java.awt.Rectangle(0, 0, 1, 1)) } // start at the top
        status.text = if (items.isEmpty()) "Nothing to clean up here."
            else "Found ${gb(items.sumOf { it.sizeKb } / 1024)}. Ticked items are safe to remove; check the rest."
        updateTotal()
    }

    private fun verb(d: Disposal) = if (d == Disposal.DELETE) "deleted for good" else "moved to the Trash"

    private fun selected() = boxes.filter { it.second.isSelected }.map { it.first }

    private fun updateTotal() {
        val kb = selected().sumOf { it.sizeKb }
        cleanButton.text = "Clean Up Selected (${gb(kb / 1024)})…"
        cleanButton.isEnabled = kb > 0
    }

    private fun confirmAndClean() {
        val items = selected()
        if (items.isEmpty()) return
        val (delete, trash) = items.partition { it.disposal == Disposal.DELETE }
        fun lines(group: List<CleanupItem>) = group.joinToString("\n") { "  • ${it.title} (${gb(it.sizeKb / 1024)})" }
        val message = buildString {
            if (delete.isNotEmpty()) append("Delete for good, ${gb(delete.sumOf { it.sizeKb } / 1024)}:\n${lines(delete)}\n\n")
            if (trash.isNotEmpty()) append("Move to the Trash, ${gb(trash.sumOf { it.sizeKb } / 1024)}:\n${lines(trash)}\n" +
                "Space is only freed once you empty the Trash.\n\n")
            if (items.any { it.stopsDaemons }) append("First stops the running Gradle and Kotlin daemons, so the next build starts cold.\n\n")
            append("You lose:\n")
            items.map { it.cost }.distinct().forEach { append("  • $it\n") }
        }
        val ok = Messages.showOkCancelDialog(project, message, "BuildMedic: Clean Up?", "Clean Up", "Cancel", Messages.getWarningIcon())
        if (ok != Messages.OK) return

        object : Task.Backgroundable(project, "Cleaning up disk space", false) {
            override fun run(indicator: ProgressIndicator) {
                if (items.any { it.stopsDaemons }) {
                    // Gradle's folders can't go from under a daemon; never stop one mid-build.
                    val daemons = Daemons.list()
                    if (Daemons.busy(daemons).isNotEmpty()) {
                        notify("A build is running, so nothing was removed. Try again when it's done.", NotificationType.WARNING)
                        return
                    }
                    indicator.text = "Stopping daemons…"
                    Daemons.stop(daemons)
                }
                indicator.text = "Removing…"
                val r = DiskCleanup.clean(items, env()) { file ->
                    Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) &&
                        Desktop.getDesktop().moveToTrash(file)
                }
                val text = buildString {
                    if (r.deletedKb > 0) append("Freed ${gb(r.deletedKb / 1024)}. ")
                    if (r.trashedKb > 0) append("Moved ${gb(r.trashedKb / 1024)} to the Trash; empty the Trash to free that space. ")
                    if (r.failed.isNotEmpty()) append("${r.failed.size} ${if (r.failed.size == 1) "item" else "items"} could not be removed and were left alone.")
                }
                notify(text.ifBlank { "Nothing was removed." }, if (r.failed.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING)
                ApplicationManager.getApplication().invokeLater { scan() }
            }
        }.queue()
    }

    private fun notify(text: String, type: NotificationType) =
        NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
            .createNotification("BuildMedic: disk cleanup", text, type).notify(project)
}
