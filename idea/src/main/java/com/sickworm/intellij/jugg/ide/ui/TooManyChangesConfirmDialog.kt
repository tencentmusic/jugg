package com.sickworm.intellij.jugg.ide.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.sickworm.intellij.jugg.compiler.TooManyChangesInfo
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextPane
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import kotlin.math.min

/**
 * Confirms whether a large incremental compile should fall back to Gradle.
 * The default action is immediately available; continuing incremental compile waits for a short countdown.
 */
class TooManyChangesConfirmDialog(
    titleArg: String,
    content: String,
    private val fallbackButtonText: String,
    private val continueButtonText: String,
) : DialogWrapper(true) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainPanel: JPanel = JPanel(BorderLayout())

    private val fallbackButton = object : AbstractAction(fallbackButtonText) {
        init {
            putValue("DefaultAction", true)
        }
        override fun actionPerformed(e: ActionEvent?) {
            result = TooManyChangesConfirmResult.FALLBACK
            close(OK_EXIT_CODE)
        }
    }

    private val continueButton = object : AbstractAction(continueButtonText) {
        override fun actionPerformed(e: ActionEvent?) {
            result = TooManyChangesConfirmResult.CONTINUE
            close(CLOSE_EXIT_CODE)
        }
    }

    private var result: TooManyChangesConfirmResult = TooManyChangesConfirmResult.CANCEL
    private var confirmCountDown = 2

    init {
        title = titleArg
        val label = JBLabel()
        val contentView = object : JTextPane() {
            override fun getScrollableTracksViewportWidth(): Boolean = true
        }.apply {
            contentType = if (content.startsWith("<html>", ignoreCase = true)) "text/html" else "text/plain"
            text = content
            isEditable = false
            isOpaque = false
            isFocusable = false
            border = null
            font = label.font
            foreground = label.foreground
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            caretPosition = 0
        }
        val screenSize = Toolkit.getDefaultToolkit().screenSize
        val contentWidth = min(contentView.preferredSize.width, JBUI.scale(520))
        contentView.setSize(contentWidth, screenSize.height)
        val contentHeight = min(contentView.preferredSize.height, screenSize.height / 2)
        val scrollPane = JScrollPane(contentView).apply {
            border = null
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            preferredSize = Dimension(contentWidth, contentHeight)
        }
        mainPanel.border = JBUI.Borders.empty(4, 0, 8, 0)
        mainPanel.add(scrollPane, BorderLayout.CENTER)
        isResizable = true

        Disposer.register(disposable) {
            scope.cancel()
        }

        init()
        scope.launch {
            while (confirmCountDown > 0) {
                delay(1000)
                confirmCountDown--
                SwingUtilities.invokeLater {
                    if (!isDisposed) {
                        updateConfirmText()
                    }
                }
            }
        }
    }

    override fun createCenterPanel(): JComponent = mainPanel

    override fun createActions(): Array<Action> {
        updateConfirmText()
        return arrayOf(fallbackButton, cancelAction)
    }

    override fun createLeftSideActions(): Array<Action> {
        return arrayOf(continueButton)
    }

    private fun updateConfirmText() {
        if (confirmCountDown > 0) {
            continueButton.putValue("Name", "$continueButtonText (${confirmCountDown}s)")
            continueButton.isEnabled = false
        } else {
            continueButton.putValue("Name", continueButtonText)
            continueButton.isEnabled = true
        }
    }

    companion object {
        private const val MAX_DISPLAYED_MODULES = 4

        fun showAndGetResult(info: TooManyChangesInfo): TooManyChangesConfirmResult {
            lateinit var dialog: TooManyChangesConfirmDialog
            ApplicationManager.getApplication().invokeAndWait {
                dialog = TooManyChangesConfirmDialog(
                    titleArg = "Too many changes for incremental compile",
                    content = buildContent(info),
                    fallbackButtonText = "Fallback to Gradle",
                    continueButtonText = "Continue incremental compile",
                )
                dialog.showAndGet()
            }
            return dialog.result
        }

        internal fun buildContent(info: TooManyChangesInfo): String {
            val accentColor = ColorUtil.toHtmlColor(JBColor(0x0066CC, 0x589DF6))
            val fallbackColor = ColorUtil.toHtmlColor(JBColor(0xB35900, 0xE5C07B))
            val mutedColor = ColorUtil.toHtmlColor(JBColor(0x6C707E, 0x868A91))
            val cardBgColor = ColorUtil.toHtmlColor(JBColor(0xEBECF0, 0x2B2D30))
            val cardBorderColor = ColorUtil.toHtmlColor(JBColor(0xD3D5DB, 0x393B40))

            val reasonPhrase = if (info.exceededByModules) {
                "compiling changes across this many modules incrementally is usually slower"
            } else {
                "compiling this many files incrementally is usually slower"
            }
            val headline = "Jugg will <b><font color='$fallbackColor'>fall back to Gradle</font></b> " +
                "because $reasonPhrase."

            val totalFiles = info.kotlinFileCount + info.javaFileCount
            val filesPrimaryText = when {
                info.kotlinFileCount > 0 && info.javaFileCount > 0 ->
                    "$totalFiles ${if (totalFiles == 1) "file" else "files"}"
                info.kotlinFileCount > 0 ->
                    "${info.kotlinFileCount} Kotlin ${if (info.kotlinFileCount == 1) "file" else "files"}"
                info.javaFileCount > 0 ->
                    "${info.javaFileCount} Java ${if (info.javaFileCount == 1) "file" else "files"}"
                else -> "0 files"
            }
            val filesPrimaryHtml = if (!info.exceededByModules) {
                "<b><font color='$fallbackColor'>$filesPrimaryText</font></b>"
            } else {
                "<b>$filesPrimaryText</b>"
            }
            val filesDetailHtml = if (info.kotlinFileCount > 0 && info.javaFileCount > 0) {
                " <font color='$mutedColor'>(${info.kotlinFileCount} Kotlin, ${info.javaFileCount} Java)</font>"
            } else {
                ""
            }

            val modulesText = "${info.moduleCount} ${if (info.moduleCount == 1) "module" else "modules"}"
            val modulesHtml = if (info.exceededByModules) {
                "<b><font color='$fallbackColor'>$modulesText</font></b>"
            } else {
                "<b>$modulesText</b>"
            }

            val hasTopModules = info.topModules.isNotEmpty()
            val topModulesHtml = if (hasTopModules) {
                val shown = info.topModules.take(MAX_DISPLAYED_MODULES).joinToString(", ") { (name, count) ->
                    "<b><font color='$accentColor'><code>${escapeHtml(name)}</code></font></b> " +
                        "<font color='$mutedColor'>($count)</font>"
                }
                val overflowCount = info.topModules.size - MAX_DISPLAYED_MODULES
                if (overflowCount > 0) {
                    "$shown, <font color='$mutedColor'>+$overflowCount more</font>"
                } else {
                    shown
                }
            } else {
                null
            }

            val modulesBottomPadding = if (hasTopModules) "3px" else "6px"

            return buildString {
                append("<html>")
                append("<p>").append(headline).append("</p>")
                append("<table width='100%' cellspacing='0' cellpadding='0' ")
                append("style='background-color:").append(cardBgColor)
                append("; border:1px solid ").append(cardBorderColor).append(";'>")
                append("<tr>")
                append("<td valign='top' nowrap style='padding-top:6px; padding-right:12px; padding-bottom:3px; padding-left:10px;'>")
                append("<b><font color='").append(mutedColor).append("'>Files</font></b>")
                append("</td>")
                append("<td valign='top' style='padding-top:6px; padding-right:10px; padding-bottom:3px; padding-left:0px;'>")
                append(filesPrimaryHtml).append(filesDetailHtml)
                append("</td>")
                append("</tr>")
                append("<tr>")
                append("<td valign='top' nowrap style='padding-top:2px; padding-right:12px; padding-bottom:")
                append(modulesBottomPadding).append("; padding-left:10px;'>")
                append("<b><font color='").append(mutedColor).append("'>Modules</font></b>")
                append("</td>")
                append("<td valign='top' style='padding-top:2px; padding-right:10px; padding-bottom:")
                append(modulesBottomPadding).append("; padding-left:0px;'>")
                append(modulesHtml)
                append("</td>")
                append("</tr>")
                if (topModulesHtml != null) {
                    append("<tr>")
                    append("<td valign='top' nowrap style='padding-top:2px; padding-right:12px; padding-bottom:6px; padding-left:10px;'>")
                    append("<b><font color='").append(mutedColor).append("'>Top modules</font></b>")
                    append("</td>")
                    append("<td valign='top' style='padding-top:2px; padding-right:10px; padding-bottom:6px; padding-left:0px;'>")
                    append(topModulesHtml)
                    append("</td>")
                    append("</tr>")
                }
                append("</table>")
                append("<p><font color='").append(mutedColor).append("'>")
                append("Continue incremental compile only if you still want Jugg to handle this large change.")
                append("</font></p>")
                append("</html>")
            }
        }

        private fun escapeHtml(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }
}
