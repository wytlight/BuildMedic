package io.github.wytlight.buildmedic

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import io.github.wytlight.buildmedic.core.CleanupItem
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.DiskCleanup
import io.github.wytlight.buildmedic.core.Disposal
import io.github.wytlight.buildmedic.core.Emulators
import io.github.wytlight.buildmedic.core.RunningEmulator
import java.awt.BorderLayout
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable

/** The "Emulators" tab: each emulator with what can go from it, gentlest first, and the running ones' own storage. */
class EmulatorsTab(private val project: Project) {
    val component = JPanel(BorderLayout())
    private val status = Ui.text("")
    private val list = object : JPanel(BorderLayout()), Scrollable { // follows the panel's width, so text wraps
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    init {
        component.add(JPanel(BorderLayout(Ui.gap(10), 0)).apply {
            border = JBUI.Borders.empty(10, 14, 8, 14)
            add(JButton("Refresh").apply { addActionListener { refresh() } }, BorderLayout.WEST)
            add(status, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        component.putClientProperty(REFRESH, Runnable { refresh() })
    }

    fun refresh() {
        status.text = "Measuring emulators…"
        object : Task.Backgroundable(project, "BuildMedic: measuring emulators", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val env = scanEnv(project)
                    // Under 1 MB isn't worth a row and would read "0 MB"; an emulator's own row always shows, to hold its card.
                    val items = DiskCleanup.emulators(env).filter { it.sizeKb >= 1024 || it.paths.first().toString() == it.group }
                    val running = adb()?.let(Emulators::running).orEmpty()
                    // Running, but adb can't see it (no SDK found, or an unusual port): still say it's there.
                    val unseen = env.runningAvds - running.map { it.name }.toSet()
                    ApplicationManager.getApplication().invokeLater { show(items, running, unseen) }
                } catch (e: ProcessCanceledException) {
                    ApplicationManager.getApplication().invokeLater { status.text = "Cancelled." }
                    throw e
                }
            }
        }.queue()
    }

    private fun show(items: List<CleanupItem>, running: List<RunningEmulator>, unseen: Set<String>) {
        val content = JPanel(VerticalLayout(Ui.gap(6))).apply { border = JBUI.Borders.empty(4, 14, 12, 14) }
        val (grouped, leftovers) = items.partition { it.group != null }
        val emulators = grouped.groupBy { it.group!! }
        if (running.isNotEmpty() || unseen.isNotEmpty()) {
            content.add(TitledSeparator("Running"))
            content.add(Ui.text("Their own storage can't be made bigger after they're created, but app caches can go: apps, " +
                "their data and the Google sign-in stay. Close one to see its snapshots and wipe options.", muted = true, small = true))
            running.forEach { content.add(runningRow(it)) }
            unseen.forEach { content.add(Ui.text("$it  —  running", small = true)) }
        }
        emulators.forEach { (dir, rows) -> content.add(card(dir, rows)) }
        if (leftovers.isNotEmpty()) {
            content.add(TitledSeparator("Not in Device Manager  (${gb(leftovers.sumOf { it.sizeKb } / 1024)})"))
            content.add(Ui.text(leftovers.first().why, muted = true, small = true))
            leftovers.forEach { item ->
                content.add(Ui.textAndLink(Ui.text("${item.title.removeSuffix(" (not in Device Manager)")}  —  ${gb(item.sizeKb / 1024)}"),
                    Ui.row(Ui.link("Show in Finder") { RevealFileAction.openFile(item.paths.first().toFile()) }, actionLink(item))))
            }
        }
        if (items.isEmpty() && running.isEmpty() && unseen.isEmpty()) content.add(Ui.text("No emulators on this Mac."))
        list.removeAll()
        list.add(content, BorderLayout.NORTH)
        list.revalidate(); list.repaint()
        val total = items.filter { it.group == null || it.paths.first().toString() == it.group }.sumOf { it.sizeKb }
        status.text = "${emulators.size + running.size + unseen.size} emulators" +
            (if (total > 0) ", ${gb(total / 1024)} on this Mac" else "") +
            (if (running.isNotEmpty() || unseen.isNotEmpty()) ", ${running.size + unseen.size} running" else "") + "."
    }

    /** One emulator: its size and age, then each thing that can go from it, gentlest first. */
    private fun card(dir: String, rows: List<CleanupItem>): JComponent {
        val whole = rows.first { it.paths.first().toString() == dir }
        val panel = JPanel(VerticalLayout(Ui.gap(4))).apply { isOpaque = false }
        panel.add(TitledSeparator("${whole.title}  (${gb(whole.sizeKb / 1024)})"))
        val used = whole.lastUsed?.let { "Last used ${DATE.format(it)}." } ?: ""
        panel.add(Ui.textAndLink(Ui.text(used, muted = true, small = true),
            Ui.link("Show in Finder") { RevealFileAction.openFile(whole.paths.first().toFile()) }))
        rows.forEach { item ->
            val name = if (item === whole) "The whole emulator" else item.title.removePrefix("${whole.title}: ").replaceFirstChar(Char::uppercase)
            panel.add(Ui.textAndLink(Ui.text("$name  —  ${gb(item.sizeKb / 1024)}"), actionLink(item, whole.title, item === whole)))
            panel.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(0, 12, 8, 0)
                add(Ui.text(item.why, muted = true, small = true))
            })
        }
        return panel
    }

    /**
     * Delete / Move to Trash for gentle rows; Wipe Data and Remove are marked as dangerous. [emulator] is the card's
     * emulator, null for a leftover folder.
     */
    private fun actionLink(item: CleanupItem, emulator: String? = null, whole: Boolean = false): JComponent {
        val wipe = item.title.endsWith(": wipe data")
        val label = when {
            whole -> "Remove…"
            wipe -> "Wipe Data…"
            item.disposal == Disposal.DELETE -> "Delete…"
            else -> "Move to Trash…"
        }
        val part = emulator?.let { item.title.removePrefix("$it: ") }
        val question = when {
            emulator == null -> "Move ${item.title} to the Trash"
            whole -> "Remove the emulator $emulator"
            wipe -> "Wipe the data of $emulator"
            item.disposal == Disposal.DELETE -> "Delete the $part of $emulator"
            else -> "Move $part of $emulator to the Trash"
        }
        val tip = "You lose: ${item.cost}"
        val verb = label.removeSuffix("…")
        return if (whole || wipe) Ui.dangerLink(label, tip) { confirm(item, verb, question) }
            else Ui.link(label, tip) { confirm(item, verb, question) }
    }

    /** [question] names what goes and from which emulator, e.g. "Wipe the data of Pixel 9"; its size is added. */
    private fun confirm(item: CleanupItem, verb: String, question: String) {
        val where = if (item.disposal == Disposal.DELETE) "It's deleted for good, not moved to the Trash."
            else "It goes to the Trash, so you can put it back. Space is only freed once you empty the Trash."
        val ok = Messages.showOkCancelDialog(project,
            "$question (${gb(item.sizeKb / 1024)})?\n\nYou lose: ${item.cost}\n\n$where",
            "BuildMedic: $verb?", verb, "Cancel", Messages.getWarningIcon())
        if (ok != Messages.OK) return
        object : Task.Backgroundable(project, "BuildMedic: ${verb.lowercase()}", false) {
            override fun run(indicator: ProgressIndicator) {
                // A fresh look at what's running, so an emulator started since the list was drawn is refused.
                notifyCleanup(project, DiskCleanup.clean(listOf(item), scanEnv(project), ::moveToTrash))
                ApplicationManager.getApplication().invokeLater { refresh() }
            }
        }.queue()
    }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneId.systemDefault())
    }
}
