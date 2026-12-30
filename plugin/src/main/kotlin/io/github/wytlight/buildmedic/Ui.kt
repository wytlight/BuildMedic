package io.github.wytlight.buildmedic

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs

/** The shared look of BuildMedic's tabs: wrapping text, always-underlined links, cards and usage bars. */
object Ui {
    // Links have one colour that nothing else uses; risky actions have their own.
    val link: Color get() = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val linkHover: Color get() = JBUI.CurrentTheme.Link.Foreground.HOVERED
    val danger: Color = JBColor(Color(0xC62828), Color(0xF07070))
    val dangerHover: Color = JBColor(Color(0x8E0000), Color(0xFF9A9A))
    val warn: Color = JBColor(Color(0xB86E00), Color(0xE2A53A))
    val muted: Color get() = UIUtil.getContextHelpForeground()

    /** The panel background nudged towards the text colour: 0 = background, 1 = text. Works in light and dark themes. */
    fun raised(amount: Double): Color = ColorUtil.mix(UIUtil.getPanelBackground(), UIUtil.getLabelForeground(), amount)

    fun gap(px: Int) = JBUI.scale(px)

    /** Text that wraps to the width it gets, unlike a label, which would hold the whole tab wide. */
    fun text(s: String, muted: Boolean = false, bold: Boolean = false, mono: Boolean = false, small: Boolean = false) = JBTextArea(s).apply {
        isEditable = false; isFocusable = false; isOpaque = false
        lineWrap = true; wrapStyleWord = true
        // A text area scrolls its caret into view once it's laid out: in a long list the last one won, so the Disk tab
        // opened scrolled to the bottom (seen for real). Read-only text needs no caret that scrolls.
        caret = object : javax.swing.text.DefaultCaret() { override fun adjustVisibility(nloc: java.awt.Rectangle?) {} }
        border = null; margin = JBUI.emptyInsets()
        val base = if (mono) EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN).deriveFont(JBUI.Fonts.label().size2D)
            else if (small) JBUI.Fonts.smallFont() else JBUI.Fonts.label()
        font = if (bold) base.deriveFont(Font.BOLD) else base
        if (muted) foreground = Ui.muted
    }

    fun heading(s: String) = text(s, bold = true).apply { font = font.deriveFont(font.size2D + 1f) }

    /** A link: always underlined, fades to its hover colour, optional tooltip. [label] can be changed later with [setLink]. */
    fun link(label: String, tip: String? = null, color: () -> Color = { link }, hover: () -> Color = { linkHover }, onClick: () -> Unit) =
        JLabel().apply {
            setLink(label)
            foreground = color(); toolTipText = tip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            hoverFade(this, listOf(this), color, hover) { foreground = it }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) { if (SwingUtilities.isLeftMouseButton(e)) onClick() }
            })
        }

    fun JLabel.setLink(label: String) { text = "<html><u>${escapeXmlEntities(label)}</u></html>" }

    fun dangerLink(label: String, tip: String, onClick: () -> Unit) = link(label, tip, { danger }, { dangerHover }, onClick)

    /**
     * Wrapping text with a link to its right. Not [row]: a wrapping row squeezes wrapping text into a narrow column
     * (seen for real: project folders and emulator names broke after every few letters).
     */
    fun textAndLink(text: JComponent, link: JComponent) = JPanel(BorderLayout(gap(14), 0)).apply {
        isOpaque = false
        add(text, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(link, BorderLayout.NORTH) }, BorderLayout.EAST)
    }

    /** A row of links that wraps onto a new line when narrow. */
    fun row(vararg cs: JComponent) = JPanel(WrapLayout(FlowLayout.LEFT, gap(14), gap(2))).apply {
        isOpaque = false
        (layout as FlowLayout).alignOnBaseline = true
        border = JBUI.Borders.empty(0, -gap(14) / 2 - gap(1), 0, 0) // FlowLayout's own left gap, undone
        cs.forEach { add(it) }
    }

    fun swatch(label: String, color: Color, tip: String) =
        JLabel(label, ColorIcon(gap(10), color), JLabel.LEFT).apply { toolTipText = tip; iconTextGap = gap(5) }

    /** Fades [apply] between two colours while the mouse is over [owner] or any of [listenOn]. */
    fun hoverFade(owner: JComponent, listenOn: List<JComponent>, normal: () -> Color, hover: () -> Color, apply: (Color) -> Unit) {
        var t = 0.0
        var target = 0.0
        val timer = Timer(15, null)
        timer.addActionListener {
            t += (target - t).coerceIn(-0.2, 0.2)
            if (abs(target - t) < 1e-6) { t = target; timer.stop() }
            apply(ColorUtil.mix(normal(), hover(), t))
        }
        val listener = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { target = 1.0; timer.start() }
            override fun mouseExited(e: MouseEvent) { if (owner.getMousePosition(true) == null) { target = 0.0; timer.start() } }
        }
        listenOn.forEach { it.addMouseListener(listener) }
    }

    /** A rounded card with a coloured bar on the left. Call [hoverable] once its content is added. */
    class Card(private val accent: Color) : JPanel(VerticalLayout(gap(8))) {
        private var bg = raised(0.06)

        init {
            isOpaque = false
            border = JBUI.Borders.empty(12, 18, 14, 14)
        }

        fun hoverable() = apply {
            fun all(c: java.awt.Container): List<JComponent> = c.components.filterIsInstance<JComponent>().flatMap { listOf(it) + all(it) }
            hoverFade(this, listOf(this) + all(this), { raised(0.06) }, { raised(0.10) }) { bg = it; repaint() }
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = gap(10).toFloat()
            val shape = RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc)
            g2.color = bg; g2.fill(shape)
            g2.clip(shape)
            g2.color = accent; g2.fillRect(0, 0, gap(4), height)
            g2.dispose()
        }
    }

    /** A small rounded tag, e.g. where a setting comes from. */
    class Pill(label: String) : JLabel(label) {
        init {
            font = JBUI.Fonts.smallFont(); foreground = muted
            border = JBUI.Borders.empty(2, 8)
            isOpaque = false
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = raised(0.16)
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), height.toFloat(), height.toFloat()))
            g2.dispose()
            super.paintComponent(g)
        }
    }

    /** A thin line between rows inside a card. */
    fun divider() = JPanel().apply {
        background = raised(0.14)
        preferredSize = Dimension(gap(10), JBUI.scale(1)); minimumSize = Dimension(0, JBUI.scale(1))
    }

    /** A box for the longer "why" text: slightly deeper than its card, with its own small heading. */
    fun whyBox(body: String, vararg extra: JComponent) = JPanel(VerticalLayout(gap(6))).apply {
        isOpaque = true
        background = raised(0.12)
        border = JBUI.Borders.empty(10, 12)
        add(text("Why", bold = true, small = true))
        add(text(body))
        extra.forEach { add(it) }
        isVisible = false
    }

    /** A horizontal bar of coloured parts against a capacity, with a tooltip and highlight for the part under the mouse. */
    class UsageBar : JComponent() {
        data class Part(val label: String, val value: Long, val color: Color, val tip: String)

        var parts: List<Part> = emptyList()
            set(v) { field = v; repaint() }
        var capacity: Long = 1
            set(v) { field = v; repaint() }
        var capacityTip: String = ""
        private var hovered = -1

        init {
            toolTipText = "" // turns tooltips on; the text comes from getToolTipText(event)
            val mouse = object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) { indexAt(e.x).let { if (it != hovered) { hovered = it; repaint() } } }
                override fun mouseExited(e: MouseEvent) { hovered = -1; repaint() }
            }
            addMouseListener(mouse); addMouseMotionListener(mouse)
        }

        private fun scale() = maxOf(capacity, parts.sumOf { it.value }, 1).toDouble()

        private fun edges(): List<Int> {
            var acc = 0L
            return listOf(0) + parts.map { acc += it.value; (acc / scale() * width).toInt() }
        }

        private fun indexAt(x: Int): Int { val e = edges(); return parts.indices.firstOrNull { x >= e[it] && x < e[it + 1] } ?: -1 }

        override fun getToolTipText(e: MouseEvent): String = indexAt(e.x).let { if (it >= 0) parts[it].tip else capacityTip }
        override fun getPreferredSize() = Dimension(gap(100), gap(14))
        override fun getMinimumSize() = Dimension(0, gap(14))

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val shape = RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), height.toFloat(), height.toFloat())
            g2.color = raised(0.14); g2.fill(shape)
            g2.clip(shape)
            val e = edges()
            parts.forEachIndexed { i, p ->
                g2.color = if (i == hovered) ColorUtil.mix(p.color, UIUtil.getLabelForeground(), 0.25) else p.color
                g2.fillRect(e[i], 0, e[i + 1] - e[i], height)
            }
            // When the parts add up to more than the capacity, mark where the capacity ends.
            if (parts.sumOf { it.value } > capacity) {
                val x = (capacity / scale() * width).toInt()
                g2.color = danger; g2.stroke = BasicStroke(gap(2).toFloat()); g2.drawLine(x, 0, x, height)
            }
            g2.dispose()
        }
    }

    /** A panel that follows the scroll pane's width, so its text wraps instead of needing a sideways scroll. */
    class WidthTracking : JPanel(VerticalLayout(gap(10))), Scrollable {
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = gap(16)
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
}
