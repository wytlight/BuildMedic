package io.github.wytlight.buildmedic

import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.wytlight.buildmedic.Ui.setLink
import io.github.wytlight.buildmedic.core.CleanupItem
import io.github.wytlight.buildmedic.core.CleanResult
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.DaemonLogs
import io.github.wytlight.buildmedic.core.Emulators
import io.github.wytlight.buildmedic.core.RunningEmulator
import io.github.wytlight.buildmedic.core.Daemons
import io.github.wytlight.buildmedic.core.DiskCleanup
import io.github.wytlight.buildmedic.core.Disposal
import io.github.wytlight.buildmedic.core.ScanEnv
import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.nio.file.Path
import kotlin.io.path.name
import com.intellij.ui.JBColor
import java.awt.Color
import java.nio.file.Files
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.Scrollable

private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance("BuildMedic")

fun scanEnv(project: Project, home: Path = Path.of(System.getProperty("user.home"))) = selectedXcode().let { xcode -> ScanEnv(
    home = home,
    projectDir = project.basePath?.let(Path::of),
    studioApp = Path.of(PathManager.getHomePath()).parent, // ".../Android Studio.app/Contents" -> the app
    runningPids = Daemons.list().map { it.pid }.toSet(),
    runningAvds = Daemons.runningAvds(),
    // Which Gradle versions are in use: Studio's recent and open projects, and projects built from the Terminal.
    knownProjects = {
        DiskCleanup.recentProjects(Path.of(PathManager.getOptionsPath(), "recentProjects.xml"), home) +
            ProjectManager.getInstance().openProjects.mapNotNull { it.basePath?.let(Path::of) } +
            DaemonLogs.builtProjects().filter { Files.isDirectory(it) }
    },
    selectedXcode = xcode,
    // Only with Xcode itself: without it, xcrun offers to install Apple's command-line tools.
    unavailableSimulators = { if (xcode != null) output("xcrun", "simctl", "list", "devices", "unavailable") else "" },
) }

private fun output(vararg cmd: String): String = runCatching {
    val p = ProcessBuilder(*cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    p.inputStream.bufferedReader().readText().also { p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) }
}.getOrDefault("")

/** The Xcode app `xcode-select` points at; null without Xcode (Apple's command-line tools alone don't count). */
internal fun selectedXcode(): Path? = output("xcode-select", "-p").trim().let { dev ->
    if (!dev.contains(".app/")) null else Path.of(dev.substringBefore(".app/") + ".app").takeIf { Files.isDirectory(it) }
}

/**
 * adb from the Android SDK. ponytail: ANDROID_HOME, ANDROID_SDK_ROOT or the default SDK folder only; ask Studio for its SDK
 * path when someone keeps theirs elsewhere.
 */
internal fun adb(): Path? = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
    "${System.getProperty("user.home")}/Library/Android/sdk")
    .map { Path.of(it, "platform-tools", "adb") }.firstOrNull { Files.isExecutable(it) }

private fun storage(e: RunningEmulator) = "${e.name}  —  ${gb(e.freeKb / 1024)} free of ${gb(e.totalKb / 1024)}"

/** A running emulator's own storage, with a link that clears its app caches. Shared by the Disk and Emulators tabs. */
internal fun runningRow(e: RunningEmulator): JPanel {
    val label = Ui.text(storage(e))
    lateinit var clear: javax.swing.JLabel
    clear = Ui.link("Clear app caches", "Android's own cache trim, as when storage runs low; nothing else is removed") {
        val adb = adb() ?: return@link
        clear.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            Emulators.clearCaches(adb, e.serial)
            val after = Emulators.running(adb).firstOrNull { it.serial == e.serial }
            ApplicationManager.getApplication().invokeLater {
                label.text = after?.let { "${storage(it)}. Freed ${gb((it.freeKb - e.freeKb).coerceAtLeast(0) / 1024)}." }
                    ?: "${e.name}: it stopped before BuildMedic could check."
            }
        }
    }
    return Ui.textAndLink(label, clear)
}

internal fun moveToTrash(file: java.io.File) =
    Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) && Desktop.getDesktop().moveToTrash(file)

/** What a cleanup did, for its notification. */
internal fun describe(r: CleanResult) = buildString {
    if (r.deletedKb > 0) append("Freed ${gb(r.deletedKb / 1024)}. ")
    if (r.trashedKb > 0) append("Moved ${gb(r.trashedKb / 1024)} to the Trash; empty the Trash to free that space. ")
    if (r.failed.isNotEmpty()) append("${r.failed.size} ${if (r.failed.size == 1) "item" else "items"} could not be removed and were left alone.")
}.ifBlank { "Nothing was removed." }

internal fun notifyCleanup(project: Project, r: CleanResult) =
    NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
        .createNotification("BuildMedic: disk cleanup", describe(r), if (r.failed.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING)
        .notify(project)

/** The "Disk" tab: what can be removed, its size and cost, and nothing goes without confirmation. */
class DiskTab(private val project: Project) {
    val component = JPanel(BorderLayout())
    // A wrapping text area, not a label: a label can't wrap and would stop the whole tab from getting narrower.
    private val status = Ui.text("Click Scan to measure what can be cleaned up. Nothing is removed without asking.")
    // The disk at a glance: what's ticked, what else was found, everything else, and what's free.
    private val bar = Ui.UsageBar()
    private val legend = JPanel(BorderLayout()).apply { isOpaque = false }
    private var found: List<CleanupItem> = emptyList()
    // Follows the panel's width, so explanations wrap instead of needing a sideways scroll.
    private val list = object : JPanel(BorderLayout()), Scrollable {
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
    private val cleanButton = JButton("Clean Up Selected…").apply { isEnabled = false }
    private var boxes: List<Pair<CleanupItem, JBCheckBox>> = emptyList()

    init {
        val top = JPanel(VerticalLayout(Ui.gap(8))).apply {
            border = JBUI.Borders.empty(10, 14, 8, 14)
            add(JPanel(BorderLayout(Ui.gap(10), 0)).apply {
                add(JButton("Scan").apply { addActionListener { scan() } }, BorderLayout.WEST)
                add(status, BorderLayout.CENTER)
            })
            add(bar)
            add(legend)
        }
        cleanButton.addActionListener { confirmAndClean() }
        val props = PropertiesComponent.getInstance()
        val remind = JBCheckBox("Remind me every 4 weeks and after Android Studio or Xcode updates", props.getBoolean(REMINDER_ON_KEY, true))
        remind.minimumSize = Dimension(0, remind.preferredSize.height) // shortens with "…" rather than holding the tab wide
        remind.toolTipText = remind.text
        remind.addActionListener { props.setValue(REMINDER_ON_KEY, remind.isSelected, true) }
        val bottom = JPanel(BorderLayout()).apply {
            add(remind, BorderLayout.NORTH)
            add(cleanButton, BorderLayout.SOUTH)
        }
        component.add(top, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        component.add(bottom, BorderLayout.SOUTH)
        component.putClientProperty(DiskTab::class.java, this) // lets the reminder show its results here
        updateBar()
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
                    }
                    val running = adb()?.let(Emulators::running).orEmpty()
                    indicator.text = "Measuring the biggest folders in Library…"
                    ApplicationManager.getApplication().invokeLater { status.text = indicator.text }
                    val big = DiskCleanup.biggestLibraryFolders(Path.of(System.getProperty("user.home")))
                    ApplicationManager.getApplication().invokeLater { show(items, running, big) }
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

    fun show(found: List<CleanupItem>, running: List<RunningEmulator> = emptyList(), big: List<Pair<Path, Long>> = emptyList()) {
        val shown = found.filter { it.sizeKb >= 1024 } // under 1 MB isn't worth a line, and would read "0 MB"
        // Biggest first; one emulator's rows stay together in the scan's order (a stable sort on the group's biggest).
        val biggest = shown.filter { it.group != null }.groupBy { it.group }.mapValues { (_, g) -> g.maxOf { it.sizeKb } }
        val items = shown.sortedByDescending { it.group?.let(biggest::getValue) ?: it.sizeKb }
        val date = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneId.systemDefault())
        val made = mutableListOf<Pair<CleanupItem, JBCheckBox>>()
        // Plain wrapping text rather than a form layout: a form layout stops shrinking at some width and cuts text off.
        this.found = items
        val content = JPanel(VerticalLayout(Ui.gap(6))).apply { border = JBUI.Borders.empty(4, 14, 12, 14) }
        if (items.isEmpty()) content.add(Ui.text("Nothing to clean up in the places BuildMedic checks."))
        items.groupBy { it.category }.forEach { (category, group) ->
            content.add(TitledSeparator("$category  (${gb(group.sumOf { it.sizeKb } / 1024)})"))
            group.forEach { item ->
                val box = JBCheckBox("${item.title}  —  ${gb(item.sizeKb / 1024)}", item.recommended)
                box.minimumSize = Dimension(0, box.preferredSize.height) // a long title shortens with "…" instead of holding the tab wide
                box.toolTipText = box.text
                box.addActionListener {
                    // Removing an emulator and wiping its data overlap: ticking one unticks the other.
                    if (box.isSelected) made.filter { (other, b) -> b !== box && overlaps(item, other) }.forEach { it.second.isSelected = false }
                    updateTotal()
                }
                made += item to box
                content.add(box)
                val used = item.lastUsed?.let { " Last changed ${date.format(it)}." }.orEmpty()
                content.add(JPanel(VerticalLayout(Ui.gap(4))).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(0, 24, 10, 0)
                    add(Ui.text("${item.why}$used", muted = true, small = true))
                    add(Ui.text("If you remove it: ${verb(item.disposal)}. You lose: ${item.cost}", muted = true, small = true))
                    if (item.usedBy.isNotEmpty()) add(usedBy(item.usedBy))
                })
            }
        }
        if (running.isNotEmpty()) {
            content.add(TitledSeparator("Running emulators"))
            content.add(Ui.text("Not listed above while they run. Their own storage can't be made bigger after they're created, " +
                "but app caches can go: apps, their data and the Google sign-in stay.", muted = true, small = true))
            running.forEach { content.add(runningRow(it)) }
        }
        if (big.isNotEmpty()) {
            val home = System.getProperty("user.home")
            content.add(TitledSeparator("Biggest folders in Library  (look only)"))
            content.add(Ui.text("Where other apps and tools keep things. BuildMedic doesn't remove these; some are already " +
                "listed above. Look in Finder and decide. Other apps' private data, Mail and Messages aren't measured.",
                muted = true, small = true))
            big.forEach { (p, kb) ->
                content.add(Ui.textAndLink(Ui.text("${p.toString().replaceFirst(home, "~")}  —  ${gb(kb / 1024)}"),
                    Ui.link("Show in Finder") { RevealFileAction.openFile(p.toFile()) }))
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

    private fun verb(d: Disposal) =
        if (d == Disposal.DELETE) "it's deleted for good, not moved to the Trash" else "it's moved to the Trash, so you can put it back"

    /** "Used by 2 projects ▸", opening to each project's folder with a Show in Finder link. */
    private fun usedBy(projects: List<Path>): JPanel {
        val home = System.getProperty("user.home")
        val label = "Used by ${projects.size} ${if (projects.size == 1) "project" else "projects"}"
        val list = JPanel(VerticalLayout(Ui.gap(2))).apply {
            isOpaque = false; isVisible = false
            border = JBUI.Borders.emptyLeft(12)
            projects.forEach { p ->
                add(Ui.textAndLink(Ui.text("${p.name}  ${p.toString().replaceFirst(home, "~")}", small = true),
                    Ui.link("Show in Finder") { RevealFileAction.openDirectory(p.toFile()) }))
            }
        }
        lateinit var toggle: javax.swing.JLabel
        toggle = Ui.link("$label ▸", "The projects whose Gradle wrapper asks for this version") {
            list.isVisible = !list.isVisible
            toggle.setLink("$label ${if (list.isVisible) "▾" else "▸"}")
        }
        return JPanel(VerticalLayout(Ui.gap(2))).apply { isOpaque = false; add(toggle); add(list) }
    }

    private fun overlaps(a: CleanupItem, b: CleanupItem) = a.paths.any { p -> b.paths.any { q -> p.startsWith(q) || q.startsWith(p) } }

    private fun selected() = boxes.filter { it.second.isSelected }.map { it.first }

    private fun updateTotal() {
        val kb = selected().sumOf { it.sizeKb }
        cleanButton.text = "Clean Up Selected (${gb(kb / 1024)})…"
        cleanButton.isEnabled = kb > 0
        updateBar()
    }

    private fun updateBar() {
        val store = runCatching { Files.getFileStore(Path.of(System.getProperty("user.home"))) }.getOrNull() ?: return
        val totalMb = store.totalSpace / MB
        val usedMb = (store.totalSpace - store.usableSpace) / MB
        val tickedMb = selected().sumOf { it.sizeKb } / 1024
        val foundMb = found.sumOf { it.sizeKb } / 1024
        val parts = listOf(
            Ui.UsageBar.Part("Ticked", tickedMb, TICKED, "Ticked to clean up: ${gb(tickedMb)}"),
            Ui.UsageBar.Part("Found, not ticked", foundMb - tickedMb, FOUND, "Found but not ticked: ${gb(foundMb - tickedMb)}"),
            Ui.UsageBar.Part("Everything else", (usedMb - foundMb).coerceAtLeast(0), OTHER, "Used by everything else: ${gb((usedMb - foundMb).coerceAtLeast(0))}"),
        ).filter { it.value > 0 }
        bar.parts = parts
        bar.capacity = totalMb
        bar.capacityTip = "Free: ${gb(totalMb - usedMb)} of ${gb(totalMb)}"
        legend.removeAll()
        legend.add(Ui.row(*(parts.map { Ui.swatch("${it.label} ${gb(it.value)}", it.color, it.tip) } +
            Ui.swatch("Free ${gb(totalMb - usedMb)}", Ui.raised(0.14), bar.capacityTip)).toTypedArray()), BorderLayout.CENTER)
        legend.revalidate(); legend.repaint()
    }

    private companion object {
        const val MB = 1024L * 1024
        val TICKED: Color = JBColor(Color(0x4C8C5A), Color(0x5FA36E))
        val FOUND: Color = JBColor(Color(0xC9A227), Color(0xE0BC45))
        val OTHER: Color = JBColor(Color(0x8C8C8C), Color(0x7A7A7A))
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
                notifyCleanup(project, DiskCleanup.clean(items, env(), ::moveToTrash))
                ApplicationManager.getApplication().invokeLater { scan() }
            }
        }.queue()
    }

    private fun notify(text: String, type: NotificationType) =
        NotificationGroupManager.getInstance().getNotificationGroup("BuildMedic")
            .createNotification("BuildMedic: disk cleanup", text, type).notify(project)
}
