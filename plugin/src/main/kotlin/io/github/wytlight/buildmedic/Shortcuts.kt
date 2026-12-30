package io.github.wytlight.buildmedic

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.wytlight.buildmedic.core.CleanupItem
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import java.awt.Color
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.Timer

/** A tab's component carries its refresh under this key; the side panel runs it each time the tab is opened. */
internal const val REFRESH = "buildmedic.refresh"

internal fun refreshOf(c: JComponent) = c.getClientProperty(REFRESH) as? Runnable

/** Opens the side panel on the tab called [name]; a tab that was already showing is refreshed, as opening it would. */
internal fun openTab(project: Project, name: String, then: (JComponent) -> Unit = {}) {
    val window = ToolWindowManager.getInstance(project).getToolWindow("BuildMedic") ?: return
    window.activate {
        val content = window.contentManager.findContent(name) ?: return@activate
        val wasShown = window.contentManager.selectedContent == content
        window.contentManager.setSelectedContent(content)
        if (wasShown) refreshOf(content.component)?.run()
        then(content.component)
    }
}

/** Opens the Disk tab with [items] already scanned, or starts a scan when there are none yet. */
internal fun openDiskTab(project: Project, items: List<CleanupItem>? = null) = openTab(project, "Disk") { c ->
    val tab = c.getClientProperty(DiskTab::class.java) as? DiskTab ?: return@openTab
    if (items != null) tab.show(items) else tab.scan()
}

// --- Tools > BuildMedic, and Find Action. No default keyboard shortcuts: people pick their own in Settings > Keymap.

abstract class MedicAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = SystemInfo.isMac && e.project != null }
    override fun actionPerformed(e: AnActionEvent) { e.project?.let(::run) }
    abstract fun run(project: Project)
}

class FreeDiskSpaceAction : MedicAction() { override fun run(project: Project) = openDiskTab(project) }
class StopDaemonsAction : MedicAction() { override fun run(project: Project) = confirmAndStopDaemons(project) }
class ShowGradleProcessesAction : MedicAction() { override fun run(project: Project) = openTab(project, "Gradle processes") }
class ShowEmulatorsAction : MedicAction() { override fun run(project: Project) = openTab(project, "Emulators") }

// --- Free disk space in the status bar. Right-click the status bar to hide it.

private const val WIDGET_ID = "BuildMedic.FreeDisk"
private const val LOW_MB = 15L * 1024 // a big build and its caches can take this much
private const val VERY_LOW_MB = 5L * 1024 // builds start failing about here

class FreeDiskWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = WIDGET_ID
    override fun getDisplayName() = "BuildMedic: Free Disk Space"
    override fun isAvailable(project: Project) = SystemInfo.isMac
    override fun createWidget(project: Project): StatusBarWidget = FreeDiskWidget(project)
}

private class FreeDiskWidget(private val project: Project) : CustomStatusBarWidget {
    private val label = JLabel().apply {
        border = JBUI.Borders.empty(0, 6)
        font = JBUI.CurrentTheme.StatusBar.font() // as the status bar's own items
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = openDiskTab(project)
        })
    }
    private val timer = Timer(30_000) { update() }

    override fun ID() = WIDGET_ID
    override fun getComponent(): JComponent = label
    override fun install(statusBar: StatusBar) { update(); timer.start() }
    override fun dispose() = timer.stop()

    private fun update() {
        val store = runCatching { Files.getFileStore(Path.of(System.getProperty("user.home"))) }.getOrNull() ?: return
        val freeMb = store.usableSpace / (1024 * 1024)
        label.text = "${gb(freeMb)} free"
        label.foreground = when {
            freeMb < VERY_LOW_MB -> UIUtil.getErrorForeground()
            freeMb < LOW_MB -> JBColor(Color(0xB35900), Color(0xE89A3C))
            else -> JBUI.CurrentTheme.StatusBar.Widget.FOREGROUND
        }
        val warning = when {
            freeMb < VERY_LOW_MB -> " That's low enough for builds to fail."
            freeMb < LOW_MB -> " That's getting low for big builds."
            else -> ""
        }
        label.toolTipText = "<html>Free space on this Mac: ${gb(freeMb)} of ${gb(store.totalSpace / (1024 * 1024))}.$warning<br>" +
            "Click to see what BuildMedic can clean up.</html>"
    }
}
