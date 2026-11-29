package org.cosmicide.plugins.md

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.diagnostic.DiagnosticItem
import org.cosmicide.core.editor.diagnostic.DiagnosticSeverity
import org.cosmicide.core.editor.folding.FoldRegion
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.core.editor.model.TextRange
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.DiagnosticProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorTextActionContext
import org.cosmicide.editor.EditorTextActionItem
import org.cosmicide.editor.EditorTextActionProvider
import org.cosmicide.editor.FoldingRangeProvider
import org.cosmicide.editor.registerLspServer
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.IdeServices
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import kotlin.math.ceil

class MDPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.md",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.md.installToolchain",
            label = "Install markdown-oxide LSP",
            command = """
                set -e
                pacman -Sy --needed --noconfirm markdown-oxide
            """.trimIndent(),
            description = "Install markdown-oxide language server for Markdown."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val query =
            MDPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: MDPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("Markdown highlights.scm not found")

        context.registerLspServer(
            id = "org.cosmicide.plugins.md.lsp",
            displayName = "Markdown language support"
        ) {
            command = "markdown-oxide"
            registerTreeSitter(
                query = query,
                "md", "markdown", "mdown", "mkdn",
                languageId = "markdown"
            )
        }

        context.register(
            point = EditorExtensionPoints.DIAGNOSTIC_PROVIDER,
            extension = MarkdownLinkDiagnosticProvider(context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.FOLDING_RANGE_PROVIDER,
            extension = MarkdownFoldingRangeProvider,
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = MarkdownCompletionProvider,
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.TEXT_ACTION_PROVIDER,
            extension = MarkdownTextActionProvider,
            priority = 300
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.md.settings",
            label = "Markdown",
            description = "Configure word count status bar, reading speed, and relative link checks"
        ) {
            section("Editor & Status Bar") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "showWordCount",
                        title = "Show word count & reading time",
                        summary = "Display live word count and estimated reading time in the status bar",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "wordsPerMinute",
                        title = "Reading speed (WPM)",
                        summary = "Words per minute used to estimate reading time",
                        defaultValue = 200,
                        minValue = 125,
                        maxValue = 350,
                        step = 25,
                        unitSuffix = " wpm"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "validateLinks",
                        title = "Validate relative workspace links",
                        summary = "Warn when a relative Markdown link points to a missing file",
                        defaultValue = true
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.md.statusBar",
            displayName = "Markdown Word Count"
        ) { statusContext ->
            val file = statusContext.activeFile
            if (file == null || file.extension.lowercase() !in MD_EXTENSIONS) {
                return@registerStatusBarItem flowOf(null)
            }
            val workspace = context.services.get(IdeServices.WORKSPACE)
            val trigger = merge(
                context.events.observe<WorkspaceEvent.DocumentChanged>(),
                context.events.observe<WorkspaceEvent.DocumentSaved>(),
                context.events.observe<WorkspaceEvent.ActiveEditorChanged>()
            ).onStart {
                emit(WorkspaceEvent.ActiveEditorChanged(statusContext.project, file, file))
            }
            trigger.map {
                if (!context.settings.getBoolean("showWordCount", true)) return@map null
                val active = workspace?.activeFile?.value ?: file
                if (active.extension.lowercase() !in MD_EXTENSIONS) return@map null
                val text = runCatching {
                    workspace?.readFile(active)?.getOrNull() ?: active.readText()
                }.getOrDefault("")
                val wpm = context.settings.getInt("wordsPerMinute", 200)
                val stats = MarkdownTools.computeStats(text, wpm)
                StatusBarItem(
                    id = "md.wordcount",
                    text = "${stats.words} words · ${stats.readingMinutes}m read",
                    icon = "info",
                    tooltip = "${stats.words} words, ${stats.headings} headings, ${stats.lines} lines",
                    alignment = StatusBarAlignment.END,
                    priority = 130,
                    onClick = {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "${active.name}: ${stats.words} words, ${stats.headings} headings (~${stats.readingMinutes} min read)",
                            NotificationSeverity.INFO
                        )
                    }
                )
            }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.md.ideCommands",
            displayName = "Markdown Commands",
            description = "Insert table of contents, inspect word count, or install markdown-oxide"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.md.cmd.insertToc",
                    title = "Markdown: Insert Table of Contents",
                    category = "Markdown",
                    description = "Generate and insert a Markdown TOC at the cursor",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in MD_EXTENSIONS && ctx.activeEditor != null }
                ) { ctx ->
                    val editor = ctx.activeEditor ?: return@IdeCommand
                    val toc = MarkdownTools.generateToc(editor.buffer.getText())
                    if (toc.isBlank()) {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "No headings found to build a Table of Contents",
                            NotificationSeverity.INFO
                        )
                    } else {
                        editor.insertText(toc)
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.md.cmd.wordCount",
                    title = "Markdown: Word Count Summary",
                    category = "Markdown",
                    description = "Show word, heading, and reading-time statistics",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in MD_EXTENSIONS && ctx.activeEditor != null }
                ) { ctx ->
                    val editor = ctx.activeEditor ?: return@IdeCommand
                    val wpm = context.settings.getInt("wordsPerMinute", 200)
                    val stats = MarkdownTools.computeStats(editor.buffer.getText(), wpm)
                    context.services.get(IdeServices.USER_INTERACTION)?.notify(
                        "${stats.words} words · ${stats.headings} headings · ${stats.lines} lines · ~${stats.readingMinutes}m read",
                        NotificationSeverity.INFO
                    )
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.md.cmd.installToolchain",
                    title = "Markdown: Install markdown-oxide LSP",
                    category = "Markdown",
                    description = "Install markdown-oxide language server via pacman"
                ) { cmdContext ->
                    val workDir = cmdContext.project?.root ?: File("/")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val opened = terminal?.openTerminal(
                        title = "Install markdown-oxide",
                        workingDirectory = workDir,
                        command = "bash",
                        arguments = listOf(
                            "-lc",
                            "set -e && pacman -Sy --needed --noconfirm markdown-oxide"
                        )
                    ) == true
                    if (!opened) {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            message = "Unable to open terminal to install markdown-oxide.",
                            severity = NotificationSeverity.WARNING
                        )
                    }
                }
            )
        }

        context.logger.info("Markdown language, diagnostics, folding, and word-count support registered")
    }
}

private class MarkdownLinkDiagnosticProvider(
    private val context: PluginContext
) : DiagnosticProvider {
    override val id = "org.cosmicide.plugins.md.linkDiagnostics"
    override val displayName = "Markdown Link Validator"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        this.context.settings.getBoolean("validateLinks", true) &&
                context.extension in MD_EXTENSIONS

    override suspend fun analyze(context: EditorDocumentContext): List<DiagnosticItem> {
        val baseDir = context.file.parentFile ?: context.project.root
        val projectRoot = context.project.root.canonicalFile
        val diagnostics = mutableListOf<DiagnosticItem>()
        context.text.lineSequence().forEachIndexed { lineIdx, line ->
            MD_LINK_REGEX.findAll(line).forEach { match ->
                val rawTarget = match.groupValues[1].trim()
                val cleanTarget = rawTarget.substringBefore('#').substringBefore('?').trim()
                if (cleanTarget.isEmpty() ||
                    cleanTarget.startsWith("http://", ignoreCase = true) ||
                    cleanTarget.startsWith("https://", ignoreCase = true) ||
                    cleanTarget.startsWith("mailto:", ignoreCase = true) ||
                    cleanTarget.startsWith("#")
                ) {
                    return@forEach
                }
                val resolved = runCatching { File(baseDir, cleanTarget).canonicalFile }.getOrNull()
                val insideProject =
                    resolved != null && resolved.toPath().startsWith(projectRoot.toPath())
                if (resolved == null || !insideProject || !resolved.exists()) {
                    diagnostics += DiagnosticItem(
                        range = TextRange(
                            TextPosition(lineIdx, match.range.first),
                            TextPosition(lineIdx, (match.range.last + 1).coerceAtMost(line.length))
                        ),
                        message = "Broken relative link target: '$cleanTarget'",
                        severity = DiagnosticSeverity.Warning,
                        source = "Markdown Link Checker"
                    )
                }
            }
        }
        return diagnostics
    }
}

private object MarkdownFoldingRangeProvider : FoldingRangeProvider {
    override val id = "org.cosmicide.plugins.md.folding"
    override val displayName = "Markdown Section & Code Folding"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension in MD_EXTENSIONS

    override suspend fun provideFoldingRanges(context: EditorDocumentContext): List<FoldRegion> =
        MarkdownTools.computeFoldRegions(context.text)
}

private object MarkdownCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.md.completions"
    override val displayName = "Markdown Snippets"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension in MD_EXTENSIONS

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                "codeblock",
                CompletionItemKind.Snippet,
                "Fenced code block",
                insertText = "```kotlin\n\n```",
                isSnippet = true
            ),
            CompletionItem(
                "table",
                CompletionItemKind.Snippet,
                "Markdown table",
                insertText = "| Column 1 | Column 2 |\n| --- | --- |\n| Value 1 | Value 2 |",
                isSnippet = true
            ),
            CompletionItem(
                "task",
                CompletionItemKind.Snippet,
                "Task checklist item",
                insertText = "- [ ] ",
                isSnippet = true
            ),
            CompletionItem(
                "note",
                CompletionItemKind.Snippet,
                "GitHub NOTE callout",
                insertText = "> [!NOTE]\n> ",
                isSnippet = true
            ),
            CompletionItem(
                "warning",
                CompletionItemKind.Snippet,
                "GitHub WARNING callout",
                insertText = "> [!WARNING]\n> ",
                isSnippet = true
            ),
            CompletionItem(
                "link",
                CompletionItemKind.Snippet,
                "Markdown link",
                insertText = "[title](url)",
                isSnippet = true
            )
        )
        return if (prefix.isBlank()) items else items.filter {
            it.label.startsWith(
                prefix,
                ignoreCase = true
            )
        }
    }
}

private object MarkdownTextActionProvider : EditorTextActionProvider {
    override val id = "org.cosmicide.plugins.md.textActions"
    override val displayName = "Markdown Formatting Actions"

    override fun textActions(context: EditorTextActionContext): List<EditorTextActionItem> {
        if (context.file.extension.lowercase() !in MD_EXTENSIONS || context.selectedText.isBlank()) {
            return emptyList()
        }
        return listOf(
            EditorTextActionItem("$id.bold", "Bold") { ctx ->
                ctx.editor.insertText("**${ctx.selectedText}**")
            },
            EditorTextActionItem("$id.italic", "Italic") { ctx ->
                ctx.editor.insertText("*${ctx.selectedText}*")
            },
            EditorTextActionItem("$id.code", "Code") { ctx ->
                ctx.editor.insertText("`${ctx.selectedText}`")
            },
            EditorTextActionItem("$id.link", "Link") { ctx ->
                ctx.editor.insertText("[${ctx.selectedText}](https://)")
            }
        )
    }
}

internal data class MarkdownStats(
    val words: Int,
    val headings: Int,
    val lines: Int,
    val readingMinutes: Int
)

internal object MarkdownTools {
    fun computeStats(text: String, wpm: Int = 200): MarkdownStats {
        val lines = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1
        val words = Regex("""\S+""").findAll(text).count()
        val headings = Regex("""(?m)^#{1,6}\s+\S""").findAll(text).count()
        val mins = if (words == 0) 0 else ceil(words.toDouble() / wpm.coerceAtLeast(50)).toInt()
            .coerceAtLeast(1)
        return MarkdownStats(words, headings, lines, mins)
    }

    fun generateToc(text: String): String {
        val sb = StringBuilder()
        var inCodeBlock = false
        text.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inCodeBlock = !inCodeBlock
                return@forEach
            }
            if (inCodeBlock) return@forEach
            val match = Regex("""^(#{1,6})\s+(.+)$""").find(trimmed) ?: return@forEach
            val level = match.groupValues[1].length
            val title = match.groupValues[2].trim().trimEnd('#').trim()
            val anchor = title.lowercase()
                .replace(Regex("""[^a-z0-9\s-]"""), "")
                .trim()
                .replace(Regex("""\s+"""), "-")
            val indent = "  ".repeat((level - 1).coerceAtLeast(0))
            sb.append("$indent- [$title](#$anchor)\n")
        }
        return sb.toString()
    }

    fun computeFoldRegions(text: String): List<FoldRegion> {
        val lines = text.lines()
        val regions = mutableListOf<FoldRegion>()
        val headingStack = ArrayDeque<Pair<Int, Int>>() // level to startLine
        var fenceStart: Int? = null
        var inCode = false

        lines.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                if (!inCode) {
                    inCode = true
                    fenceStart = idx
                } else {
                    inCode = false
                    val start = fenceStart
                    if (start != null && idx > start) {
                        regions += FoldRegion(start, idx, "```...```")
                    }
                    fenceStart = null
                }
                return@forEachIndexed
            }
            if (inCode) return@forEachIndexed
            val headingMatch = Regex("""^(#{1,6})\s+""").find(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                while (headingStack.isNotEmpty() && headingStack.last().first >= level) {
                    val (_, startLine) = headingStack.removeLast()
                    val endLine = idx - 1
                    if (endLine > startLine) {
                        regions += FoldRegion(startLine, endLine, "...")
                    }
                }
                headingStack.addLast(level to idx)
            }
        }
        val lastLine = lines.lastIndex
        while (headingStack.isNotEmpty()) {
            val (_, startLine) = headingStack.removeLast()
            if (lastLine > startLine) {
                regions += FoldRegion(startLine, lastLine, "...")
            }
        }
        return regions.sorted()
    }
}

private val MD_EXTENSIONS = setOf("md", "markdown", "mdown", "mkdn")
private val MD_LINK_REGEX = Regex("""!?\[[^\]]*]\(([^)]+)\)""")
