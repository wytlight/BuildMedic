package io.github.wytlight.buildmedic

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.Daemon
import io.github.wytlight.buildmedic.core.DaemonActivity
import io.github.wytlight.buildmedic.core.DaemonKind
import io.github.wytlight.buildmedic.core.DaemonLogs
import io.github.wytlight.buildmedic.core.Daemons
import java.awt.BorderLayout
import java.awt.Dimension
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.Scrollable
import kotlin.io.path.name

/** The "Gradle processes" tab: each running Gradle and Kotlin daemon, what it's doing and for which project; stop any of them. */
class ProcessesTab(private val project: Project) {
    val component = JPanel(BorderLayout())
    private val status = Ui.text("")
    private val list = object : JPanel(BorderLayout()), Scrollable { // follows the panel's width, so text wraps
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
    private val stopButton = JButton("Stop Selected").apply { isEnabled = false }
    private var boxes: List<Pair<Daemon, JBCheckBox>> = emptyList()

    init {
        component.add(JPanel(BorderLayout(Ui.gap(10), 0)).apply {
            border = JBUI.Borders.empty(10, 14, 8, 14)
            add(JButton("Refresh").apply { addActionListener { refresh() } }, BorderLayout.WEST)
            add(status, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        component.add(stopButton, BorderLayout.SOUTH)
        component.putClientProperty(REFRESH, Runnable { refresh() })
        stopButton.addActionListener {
            val pids = boxes.filter { it.second.isSelected }.map { it.first.pid }.toSet()
            stopButton.isEnabled = false
            stopDaemons(project, retry = null, only = pids) { refresh() }
        }
    }

    fun refresh() {
        status.text = "Looking for Gradle processes…"
        ApplicationManager.getApplication().executeOnPooledThread {
            val daemons = Daemons.list().sortedWith(compareBy({ it.kind }, { -it.memoryMb }))
            val activity = daemons.filter { it.kind == DaemonKind.GRADLE }
                .associate { d -> d.pid to DaemonLogs.of(d.pid)?.let(DaemonLogs::activity) }
            ApplicationManager.getApplication().invokeLater { show(daemons, activity) }
        }
    }

    private fun show(daemons: List<Daemon>, activity: Map<Long, DaemonActivity?>) {
        val content = JPanel(VerticalLayout(Ui.gap(6))).apply { border = JBUI.Borders.empty(4, 14, 12, 14) }
        val made = mutableListOf<Pair<Daemon, JBCheckBox>>()
        daemons.groupBy { it.kind }.forEach { (kind, group) ->
            content.add(TitledSeparator(if (kind == DaemonKind.GRADLE) "Gradle daemons" else "Kotlin compiler daemons"))
            content.add(Ui.text(if (kind == DaemonKind.GRADLE)
                "Each runs builds for the projects below and stays in memory to make the next build faster. Stopping one " +
                    "fails a build it's running; the next build starts a new one, a bit slower."
            else "They compile Kotlin for Gradle builds. They're shared: any Gradle daemon with matching settings uses " +
                "them, so they aren't tied to one project. Stopping one only makes the next compile a bit slower.",
                muted = true, small = true))
            group.forEach { d ->
                val limit = d.xmxMb?.let { ", limit ${gb(it)}" }.orEmpty()
                val name = if (kind == DaemonKind.GRADLE) "Gradle ${d.version ?: ""}" else "Kotlin ${d.version ?: ""}"
                val box = JBCheckBox("$name  —  ${gb(d.memoryMb)} in use$limit", false)
                box.minimumSize = Dimension(0, box.preferredSize.height) // shortens with "…" instead of holding the tab wide
                box.toolTipText = box.text
                box.addActionListener { updateButton() }
                made += d to box
                content.add(box)
                content.add(details(d, activity[d.pid]))
            }
        }
        boxes = made
        list.removeAll()
        list.add(content, BorderLayout.NORTH)
        list.revalidate(); list.repaint()
        status.text = if (daemons.isEmpty()) "No Gradle or Kotlin daemons are running."
            else "${daemons.size} running, using ${gb(daemons.sumOf { it.memoryMb })} in all. Tick the ones to stop."
        updateButton()
    }

    /** What it's doing, where, and what started it, under its tick box. */
    private fun details(d: Daemon, a: DaemonActivity?) = JPanel(VerticalLayout(Ui.gap(4))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 24, 10, 0)
        val doing = when {
            d.kind == DaemonKind.KOTLIN -> null
            a == null -> "Gradle wrote no log for it, so BuildMedic can't tell which project it's for."
            a.projects.isEmpty() -> "No build in its log yet."
            a.building -> "Building ${a.projects.last().name}${a.since?.let { " since ${TIME.format(it)}" }.orEmpty()}."
            else -> "Idle${a.since?.let { " since ${TIME.format(it)}" }.orEmpty()}. Last built ${a.projects.last().name}."
        }
        val by = d.startedBy?.let { " Started by $it (it runs on $it's own Java)." }.orEmpty()
        add(Ui.text("${doing?.let { "$it " }.orEmpty()}Process ${d.pid}.$by", muted = true, small = true))
        a?.projects?.reversed()?.forEach { p -> add(projectRow(p)) }
    }

    private fun projectRow(p: Path) = Ui.textAndLink(
        Ui.text("${p.name}  ${p.toString().replaceFirst(System.getProperty("user.home"), "~")}", small = true),
        Ui.link("Show in Finder") { RevealFileAction.openDirectory(p.toFile()) },
    )

    private fun updateButton() {
        val picked = boxes.filter { it.second.isSelected }.map { it.first }
        stopButton.text = if (picked.isEmpty()) "Stop Selected" else "Stop Selected (${picked.size}, ${gb(picked.sumOf { it.memoryMb })})"
        stopButton.isEnabled = picked.isNotEmpty()
    }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(ZoneId.systemDefault())
    }
}
