package io.github.wytlight.buildmedic

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import io.github.wytlight.buildmedic.Ui.setLink
import io.github.wytlight.buildmedic.core.Advice
import io.github.wytlight.buildmedic.core.ConfigAdvisor
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.Daemons
import io.github.wytlight.buildmedic.core.GradleProperties
import io.github.wytlight.buildmedic.core.Recommendation
import io.github.wytlight.buildmedic.core.Source
import io.github.wytlight.buildmedic.core.GradleRun
import io.github.wytlight.buildmedic.core.SettingsSnapshot
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.awt.BorderLayout
import java.awt.Color
import java.awt.datatransfer.StringSelection
import java.lang.management.ManagementFactory
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Timer

/** The "BuildMedic" side panel: the Memory settings tab, the Disk tab, then the Gradle processes tab. */
class BuildMedicToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val factory = ContentFactory.getInstance()
        if (!SystemInfo.isMac) { // reads processes with ps and du, and macOS folders
            toolWindow.contentManager.addContent(factory.createContent(JLabel("BuildMedic supports macOS only for now."), "", false))
            return
        }
        val memory = MemoryTab(project)
        toolWindow.contentManager.addContent(factory.createContent(memory.component, "Memory settings", false).apply {
            preferredFocusableComponent = memory.focusTarget // without focus, Studio never shows the panel's button as selected
        })
        toolWindow.contentManager.addContent(factory.createContent(DiskTab(project).component, "Disk", false))
        val processes = ProcessesTab(project)
        val processesContent = factory.createContent(processes.component, "Gradle processes", false)
        toolWindow.contentManager.addContent(processesContent)
        // Processes come and go, so look again each time the tab is opened.
        toolWindow.contentManager.addContentManagerListener(object : com.intellij.ui.content.ContentManagerListener {
            override fun selectionChanged(event: com.intellij.ui.content.ContentManagerEvent) {
                if (event.content == processesContent && event.operation == com.intellij.ui.content.ContentManagerEvent.ContentOperation.add) processes.refresh()
            }
        })
        memory.refresh()
        // A build just ran out of memory: the tab may now have a limit to suggest.
        ApplicationManager.getApplication().messageBus.connect(toolWindow.disposable).subscribe(OomHistory.TOPIC, OomHistory.Listener { memory.refresh() })
        // Refresh by itself when any gradle.properties is saved (project's or personal), so it never shows stale values.
        project.messageBus.connect(toolWindow.disposable).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { it.path.endsWith("/gradle.properties") }) memory.refresh()
            }
        })
    }
}

/** What this Mac has and what's already taken, in MB. The tab and the failure pop-up both size limits from this. */
internal class MacMemory(val ramMb: Long, val studioMb: Long, val emulatorsMb: Long) {
    companion object {
        private const val MB = 1024L * 1024
        fun now() = MacMemory(
            (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize / MB,
            Runtime.getRuntime().maxMemory() / MB,
            Daemons.emulatorsMb(),
        )
    }
}

/** Effective memory settings, what they add up to, and which file to change. Short at first; details fold out. */
private class MemoryTab(private val project: Project) {
    private val content = Ui.WidthTracking().apply { border = JBUI.Borders.empty(12, 14, 16, 14) }
    private val scroll = JBScrollPane(content).apply { border = null }
    val component: JComponent = scroll
    val focusTarget: JComponent = content.apply { isFocusable = true }
    private val projectDir = project.basePath?.let(Path::of)
    private val open = mutableSetOf<String>() // folded parts the user opened, kept across refreshes

    init { content.add(Ui.text("Reading settings…", muted = true)) }

    fun refresh() {
        val dir = projectDir ?: return show { add(Ui.text("Open a Gradle project to see its memory settings.", muted = true)) }
        ApplicationManager.getApplication().executeOnPooledThread {
            val advice = MacMemory.now().run { ConfigAdvisor.advise(ConfigAdvisor.settings(dir), ramMb, studioMb, emulatorsMb, OomHistory.all()) }
            PersonalSettings.record()
            val history = PersonalSettings.all()
            ApplicationManager.getApplication().invokeLater { show { render(advice, dir); add(Ui.text("Reading Gradle's logs…", muted = true)) } }
            // Logs can be hundreds of MB, so the rest of the tab doesn't wait for them.
            val runs = RecentRuns.read()
            ApplicationManager.getApplication().invokeLater { show { render(advice, dir); history(history, runs) } }
        }
    }

    /** Rebuilds the tab, keeping the scroll position. */
    private fun show(build: JPanel.() -> Unit) {
        val at = scroll.viewport.viewPosition
        content.removeAll()
        content.build()
        content.revalidate(); content.repaint()
        ApplicationManager.getApplication().invokeLater { scroll.viewport.viewPosition = at }
    }

    private fun JPanel.render(a: Advice, dir: Path) {
        summary(a)
        if (a.findings.isNotEmpty()) {
            add(section("Worth a look"))
            a.findings.forEachIndexed { i, f ->
                val extra = listOfNotNull(f.settingKey?.let { key ->
                    Ui.link("Open the file that sets it") { openGradleProperties(project, GradleProperties.fileFor(key, dir), key) }
                })
                add(Ui.Card(Ui.warn).apply {
                    add(Ui.text(f.title, bold = true))
                    foldable("finding:$i", f.detail, extra)
                }.hoverable())
            }
        }

        add(section("Suggested changes"))
        if (a.recommendations.isEmpty()) add(Ui.Card(SETTLED).apply { add(Ui.text(
            "No changes to suggest. BuildMedic suggests new limits only when they don't fit this Mac, or after a build runs out of memory.")) })
        a.recommendations.forEach { add(card(it, dir)) }
        add(Ui.text("After changing anything, stop the daemons so the new limits apply.", muted = true))
        add(Ui.row(Ui.dangerLink("Stop Gradle and Kotlin daemons…",
            "Ends the background Gradle and Kotlin processes. A running build fails, and the next one starts slower.") {
            val ok = Messages.showOkCancelDialog(project,
                "Stop the Gradle and Kotlin daemons now?\n\nA build that's running will fail. The next build starts a bit slower while new daemons warm up.",
                "BuildMedic: Stop Daemons?", "Stop Daemons", "Cancel", Messages.getQuestionIcon())
            if (ok == Messages.OK) stopDaemons(project, retry = null)
        }))

        add(section("Where each setting comes from"))
        settingsList(a, dir)
    }

    /** What you had before, and what Gradle ran with: your own gradle.properties isn't in Git, so this is the only record. */
    private fun JPanel.history(snapshots: List<SettingsSnapshot>, runs: List<GradleRun>) {
        add(section("Your earlier settings"))
        val current = snapshots.lastOrNull()?.values.orEmpty()
        // Newest first; each one was in use until the next.
        val earlier = snapshots.zipWithNext().reversed().take(10)
        add(Ui.Card(SETTLED).apply {
            if (earlier.isEmpty()) add(Ui.text("BuildMedic keeps a dated copy each time the build settings in your own gradle.properties " +
                "change, so you can go back. Nothing has changed since it started keeping them.", muted = true))
            earlier.forEachIndexed { i, (was, next) ->
                if (i > 0) add(Ui.divider())
                add(Ui.text("${WHEN.format(was.at)} to ${WHEN.format(next.at)}", muted = true, small = true))
                val changed = (was.values.keys + current.keys).filter { was.values[it] != current[it] }
                changed.forEach { key ->
                    val line = was.values[key]?.let { "$key=$it" } ?: "$key  (not set)"
                    add(codeBox(line))
                    if (key in was.values) add(Ui.row(copyLink(line)))
                }
            }
        }.hoverable())

        add(section("Earlier Gradle runs"))
        add(Ui.text("From Gradle's own logs: the settings each Gradle daemon started with, the projects it built and how they went. " +
            "Changing settings starts a new daemon, so this shows what was tried.", muted = true, small = true))
        add(Ui.Card(SETTLED).apply {
            if (runs.isEmpty()) add(Ui.text("No Gradle logs with builds in them.", muted = true))
            runs.forEachIndexed { i, run ->
                if (i > 0) add(Ui.divider())
                val result = when {
                    run.vanished -> "stopped mid-build"
                    run.outOfMemory -> "ran out of memory"
                    else -> listOfNotNull(run.succeeded.takeIf { it > 0 }?.let { "$it worked" }, run.failed.takeIf { it > 0 }?.let { "$it failed" })
                        .joinToString(", ").ifEmpty { "no finished builds" }
                }
                val projects = run.projects.joinToString { Path.of(it).fileName.toString() }
                add(Ui.text(listOfNotNull(run.started?.let(WHEN::format), projects, result).joinToString("  ·  "),
                    bold = run.vanished || run.outOfMemory))
                val line = "org.gradle.jvmargs=" + run.jvmOpts.joinToString(" ")
                add(codeBox(line))
                add(Ui.row(copyLink(line)))
            }
        }.hoverable())
    }

    private fun copyLink(line: String): JLabel {
        lateinit var copy: JLabel
        copy = Ui.link("Copy line", "Copy this line, then paste it into the file yourself") {
            CopyPasteManager.getInstance().setContents(StringSelection(line))
            copy.setLink("Copied")
            Timer(1500) { copy.setLink("Copy line") }.apply { isRepeats = false; start() }
        }
        return copy
    }

    /** One line, the memory bar, and a legend whose swatches explain themselves on hover. */
    private fun JPanel.summary(a: Advice) {
        val over = a.totalMb > a.ramMb
        add(JPanel(BorderLayout(Ui.gap(10), 0)).apply {
            isOpaque = false
            add(Ui.text("A big build can use up to ${gb(a.totalMb)} of your ${gb(a.ramMb)}" +
                if (over) ", more than you have." else ".", bold = true).apply { if (over) foreground = Ui.danger }, BorderLayout.CENTER)
            add(Ui.link("Refresh", "Read the settings and memory again") { refresh() }, BorderLayout.EAST)
        })
        val parts = a.budget.mapIndexed { i, line ->
            Ui.UsageBar.Part(line.what, line.mb, PALETTE[i % PALETTE.size], "${line.what}: up to ${gb(line.mb)} (${line.note})")
        }
        add(Ui.UsageBar().apply {
            this.parts = parts
            capacity = a.ramMb
            capacityTip = "Not claimed by any limit: ${gb((a.ramMb - a.totalMb).coerceAtLeast(0))} of your ${gb(a.ramMb)}"
        })
        add(Ui.row(*parts.map { Ui.swatch("${it.label} ${gb(it.value)}", it.color, it.tip) }.toTypedArray()))
        add(Ui.text("These are ceilings, not memory in use: each process grows towards its limit during a big build " +
            "and keeps it until stopped.", muted = true, small = true))
    }

    private fun card(r: Recommendation, dir: Path): JComponent {
        val yours = r.where == Source.USER
        val file = if (yours) GradleProperties.userFile() else dir.resolve("gradle.properties")
        val line = "${r.key}=${r.line}"
        return Ui.Card(SUGGESTION).apply {
            add(Ui.text(r.title, bold = true))
            add(Ui.text(r.gain))
            add(codeBox(line))
            add(Ui.text("${r.action} to " + if (yours) "your gradle.properties · this Mac only" else "the project's gradle.properties · whole team",
                muted = true, small = true))
            val copy = copyLink(line)
            val openFile = Ui.link("Open the file", file.toString()) { openGradleProperties(project, file, r.key) }
            foldable("why:${r.key}:${r.where}", r.why, emptyList(), leading = listOf(copy, openFile))
        }.hoverable()
    }

    /** Two cards: settings some gradle.properties sets, then the ones Gradle fills in itself. */
    private fun JPanel.settingsList(a: Advice, dir: Path) {
        val (set, builtIn) = a.settings.partition { it.source != Source.DEFAULT }
        if (set.isNotEmpty()) add(Ui.Card(SETTLED).apply {
            add(Ui.text("Set in a gradle.properties", muted = true, small = true))
            set.forEachIndexed { i, st ->
                if (i > 0) add(Ui.divider())
                add(JPanel(BorderLayout(Ui.gap(8), 0)).apply {
                    isOpaque = false
                    add(Ui.text(st.key, bold = true), BorderLayout.CENTER)
                    add(Ui.Pill(if (st.source == Source.USER) "Your file" else "Project's file"), BorderLayout.EAST)
                })
                add(codeBox(st.value.orEmpty()))
                st.hiddenProjectValue?.let { add(Ui.text("Replaces the project's $it", muted = true, small = true)) }
                add(Ui.row(Ui.link("Open the file", "Open the gradle.properties that sets ${st.key}") {
                    openGradleProperties(project, GradleProperties.fileFor(st.key, dir), st.key)
                }))
            }
        }.hoverable())
        if (builtIn.isNotEmpty()) add(Ui.Card(SETTLED).apply {
            add(Ui.text("Built into Gradle: no line in either file", muted = true, small = true))
            builtIn.forEachIndexed { i, st ->
                if (i > 0) add(Ui.divider())
                add(JPanel(BorderLayout(Ui.gap(8), 0)).apply {
                    isOpaque = false
                    add(Ui.text(st.key, bold = true), BorderLayout.CENTER)
                    add(Ui.Pill("Built in"), BorderLayout.EAST)
                })
                add(Ui.text(ConfigAdvisor.builtInValue(st.key), muted = true))
            }
        }.hoverable())
    }

    /** A value in code font on a slightly deeper background, like the suggested lines. */
    private fun codeBox(value: String) = JPanel(BorderLayout()).apply {
        background = Ui.raised(0.12)
        border = JBUI.Borders.empty(8, 10)
        add(Ui.text(value, mono = true), BorderLayout.CENTER)
    }

    /** A row of [leading] links plus "Why?", which folds out a [Ui.whyBox] holding [why] and [extra]. */
    private fun JPanel.foldable(id: String, why: String, extra: List<JComponent>, leading: List<JComponent> = emptyList()) {
        val box = Ui.whyBox(why, *extra.toTypedArray()).apply { isVisible = id in open }
        lateinit var toggle: JLabel
        toggle = Ui.link(if (id in open) "Why? ▾" else "Why? ▸", "What this is and what you gain") {
            if (!open.remove(id)) open += id
            box.isVisible = id in open
            toggle.setLink(if (id in open) "Why? ▾" else "Why? ▸")
            revalidate(); repaint()
        }
        add(Ui.row(*(leading + toggle).toTypedArray()))
        add(box)
    }

    private fun section(title: String) = Ui.heading(title).apply { border = JBUI.Borders.emptyTop(10) }

    private companion object {
        val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(ZoneId.systemDefault())
        val SUGGESTION: Color = JBColor(Color(0x4C8C5A), Color(0x5FA36E))
        val SETTLED: Color = JBColor(Color(0x9E9E9E), Color(0x6E6E6E))
        // Gradle, Metaspace, Kotlin, Studio, emulators, macOS and other apps: told apart by hue and lightness.
        val PALETTE = listOf(
            JBColor(Color(0x3F6FB5), Color(0x5B8FD9)), JBColor(Color(0x7FA9DE), Color(0x9CC1F0)),
            JBColor(Color(0x8E5BB5), Color(0xB07FD9)), JBColor(Color(0xC9A227), Color(0xE0BC45)),
            JBColor(Color(0x3E9C77), Color(0x5CC096)), JBColor(Color(0x8C8C8C), Color(0x9A9A9A)),
        )
    }
}
