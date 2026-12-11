package io.github.wytlight.buildmedic

import com.intellij.build.issue.quickfix.OpenFileQuickFix
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.HTMLEditorKitBuilder
import io.github.wytlight.buildmedic.core.Advice
import io.github.wytlight.buildmedic.core.ConfigAdvisor
import io.github.wytlight.buildmedic.core.ConfigAdvisor.gb
import io.github.wytlight.buildmedic.core.Daemons
import io.github.wytlight.buildmedic.core.GradleProperties
import io.github.wytlight.buildmedic.core.Source
import java.lang.management.ManagementFactory
import java.nio.file.Path
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent

/** The "BuildMedic" side panel: effective memory settings, what they add up to, and what to change. */
class BuildMedicToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val pane = JEditorPane().apply {
            editorKit = HTMLEditorKitBuilder.simple()
            isEditable = false
            text = "Reading settings…"
        }
        val projectDir = project.basePath?.let(Path::of)
        pane.addHyperlinkListener { e ->
            if (e.eventType != HyperlinkEvent.EventType.ACTIVATED || projectDir == null) return@addHyperlinkListener
            when (val link = e.description) {
                "refresh" -> refresh(pane, projectDir)
                "stop" -> stopDaemons(project, retry = null)
                else -> link.removePrefix("open:").let { key ->
                    OpenFileQuickFix.showFile(project, GradleProperties.fileFor(key, projectDir), key)
                }
            }
        }
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(JBScrollPane(pane), "Memory settings", false))
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(DiskTab(project).component, "Disk", false))
        if (projectDir == null) {
            pane.text = "Open a Gradle project to see its memory settings."
            return
        }
        refresh(pane, projectDir)
        // Refresh by itself when any gradle.properties is saved (project's or personal), so it never shows stale values.
        project.messageBus.connect(toolWindow.disposable).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { it.path.endsWith("/gradle.properties") }) refresh(pane, projectDir)
            }
        })
    }

    private fun refresh(pane: JEditorPane, projectDir: Path) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val ramMb = (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize / MB
            val studioMb = Runtime.getRuntime().maxMemory() / MB
            val advice = ConfigAdvisor.advise(ConfigAdvisor.settings(projectDir), ramMb, studioMb, Daemons.emulatorsMb())
            val html = render(advice)
            ApplicationManager.getApplication().invokeLater { pane.text = html; pane.caretPosition = 0 }
        }
    }

    private fun render(a: Advice): String = buildString {
        fun e(s: String) = escapeXmlEntities(s)
        append("<html><body style='margin:8px'>")
        append("<p><a href='refresh'>Refresh</a></p>")

        append("<h3>Memory budget</h3><table>")
        a.budget.forEach { append("<tr><td>${e(it.what)}</td><td align='right'><b>${gb(it.mb)}</b></td><td>${e(it.note)}</td></tr>") }
        val over = a.totalMb > a.ramMb
        append("<tr><td><b>Total</b></td><td align='right'><b>${gb(a.totalMb)}</b></td><td>")
        append(if (over) "<b>more than</b> your ${gb(a.ramMb)} of RAM" else "of ${gb(a.ramMb)} RAM")
        append("</td></tr></table>")
        append("<p>These are upper limits. Daemons grow towards them during big builds and don't give memory back until stopped.</p>")

        if (a.findings.isNotEmpty()) {
            append("<h3>Worth a look</h3>")
            a.findings.forEach { f ->
                append("<p><b>${e(f.title)}</b><br>${e(f.detail)}")
                f.settingKey?.let { append("<br><a href='open:$it'>Open the file that sets $it</a>") }
                append("</p>")
            }
        }

        val s = a.suggestion
        append("<h3>Suggested for this Mac</h3>")
        append("<p>Upper limits that fit next to Android Studio, running emulators and other apps:</p>")
        append("<pre>org.gradle.jvmargs=-Xmx${s.gradleXmxMb / 1024}g -XX:MaxMetaspaceSize=${s.metaspaceMb / 1024}g\n")
        append("kotlin.daemon.jvmargs=-Xmx${s.kotlinXmxMb / 1024}g</pre>")
        append("<p>Small projects are fine with less. On very large projects, raise Gradle's limit only if builds still run out ")
        append("of memory. After changing anything, <a href='stop'>stop the daemons</a> so the new values take effect ")
        append("(a running daemon keeps its limit; the next build will be a bit slower while it warms up).</p>")

        append("<h3>Settings and where they come from</h3><table>")
        a.settings.forEach { st ->
            val from = when (st.source) {
                Source.USER -> "your personal Gradle settings"
                Source.PROJECT -> "this project"
                Source.DEFAULT -> "default"
            }
            // Only link settings that are actually set: an unset key would open a file where it doesn't appear.
            val name = if (st.source == Source.DEFAULT) e(st.key) else "<a href='open:${st.key}'>${e(st.key)}</a>"
            append("<tr><td>$name</td><td>${e(st.value ?: "-")}</td><td>$from")
            st.hiddenProjectValue?.let { append("<br><i>replaces the project's: ${e(it)}</i>") }
            append("</td></tr>")
        }
        append("</table></body></html>")
    }

    private companion object { const val MB = 1024L * 1024 }
}
