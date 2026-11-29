package org.cosmicide.plugins.json

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.diagnostic.DiagnosticItem
import org.cosmicide.core.editor.diagnostic.DiagnosticSeverity
import org.cosmicide.core.editor.folding.FoldRegion
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.core.editor.model.TextRange
import org.cosmicide.editor.CodeActionProvider
import org.cosmicide.editor.DiagnosticProvider
import org.cosmicide.editor.EditorCodeAction
import org.cosmicide.editor.EditorCodeActionKind
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorFormatterProvider
import org.cosmicide.editor.EditorFormatterRequest
import org.cosmicide.editor.EditorFormatterResult
import org.cosmicide.editor.FoldingRangeProvider
import org.cosmicide.editor.registerContextMenuAction
import org.cosmicide.editor.registerLspServer
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.IdeServices
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.workspace.WorkspaceEvent
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

class JSONPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.json",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.json.installToolchain",
            label = "Install JSON language server",
            command = """
                set -e
                pacman -Sy --needed --noconfirm vscode-json-languageserver
            """.trimIndent(),
            description = "Install Node.js and vscode-json-languageserver."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val query =
            JSONPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: JSONPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("JSON highlights.scm not found")

        context.registerLspServer(
            id = "org.cosmicide.plugins.json.lsp",
            displayName = "JSON language support"
        ) {
            command = "vscode-json-languageserver"
            args = listOf("--stdio")
            enableInlayHints = false

            registerTreeSitter(query, "json", "jsonc", "json5", languageId = "json")
        }

        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = JsonFormatterProvider(context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.DIAGNOSTIC_PROVIDER,
            extension = JsonDiagnosticProvider(context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.FOLDING_RANGE_PROVIDER,
            extension = JsonFoldingRangeProvider,
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.CODE_ACTION_PROVIDER,
            extension = JsonCodeActionProvider(context),
            priority = 300
        )

        context.registerContextMenuAction(
            id = "org.cosmicide.plugins.json.ctx.format",
            label = "Format JSON"
        ) { ctx ->
            val indent = context.settings.getInt("indentSpaces", 2)
            val sortKeys = context.settings.getBoolean("sortKeysOnFormat", false)
            val formatted = JsonTools.format(ctx.editor.buffer.getText(), indent, sortKeys)
            if (formatted != null) {
                ctx.editor.buffer.setText(formatted)
            } else {
                context.services.get(IdeServices.USER_INTERACTION)?.notify(
                    "Invalid JSON — cannot format",
                    NotificationSeverity.WARNING
                )
            }
        }

        context.registerContextMenuAction(
            id = "org.cosmicide.plugins.json.ctx.minify",
            label = "Minify JSON"
        ) { ctx ->
            val minified = JsonTools.minify(ctx.editor.buffer.getText())
            if (minified != null) {
                ctx.editor.buffer.setText(minified)
            } else {
                context.services.get(IdeServices.USER_INTERACTION)?.notify(
                    "Invalid JSON — cannot minify",
                    NotificationSeverity.WARNING
                )
            }
        }

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.json.settings",
            label = "JSON & Schema Tools",
            description = "Configure built-in JSON formatting, key sorting, and syntax validation"
        ) {
            section("Formatting") {
                add(
                    PluginSettingSpec.IntSlider(
                        key = "indentSpaces",
                        title = "Indent spaces",
                        summary = "Number of spaces per indentation level",
                        defaultValue = 2,
                        minValue = 2,
                        maxValue = 8,
                        step = 2
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "sortKeysOnFormat",
                        title = "Sort object keys alphabetically",
                        summary = "Sort JSON object keys recursively when formatting",
                        defaultValue = false
                    )
                )
            }
            section("Validation") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "validateSyntax",
                        title = "Validate JSON syntax",
                        summary = "Report syntax errors in .json files without requiring an LSP server",
                        defaultValue = true
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.json.statusBar",
            displayName = "JSON Validation Status"
        ) { statusContext ->
            val file = statusContext.activeFile
            if (file == null || !file.extension.equals("json", ignoreCase = true)) {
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
                val active = workspace?.activeFile?.value ?: file
                if (!active.extension.equals("json", ignoreCase = true)) return@map null
                val content = runCatching {
                    workspace?.readFile(active)?.getOrNull() ?: active.readText()
                }.getOrDefault("")
                val error = JsonTools.validate(content)
                StatusBarItem(
                    id = "json.validation",
                    text = if (error == null) "JSON ✓" else "JSON ✕ Ln ${error.line + 1}",
                    icon = "code",
                    tooltip = error?.message ?: "Valid JSON (tap to format)",
                    alignment = StatusBarAlignment.END,
                    priority = 135,
                    tone = if (error == null) StatusBarTone.SUCCESS else StatusBarTone.ERROR,
                    onClick = {
                        context.launch {
                            val ws = context.services.get(IdeServices.WORKSPACE) ?: return@launch
                            val ui = context.services.get(IdeServices.USER_INTERACTION)
                            val raw = ws.readFile(active).getOrNull() ?: return@launch
                            val indent = context.settings.getInt("indentSpaces", 2)
                            val sortKeys = context.settings.getBoolean("sortKeysOnFormat", false)
                            val formatted = JsonTools.format(raw, indent, sortKeys)
                            if (formatted != null) {
                                ws.writeFile(active, formatted)
                                ui?.notify("Formatted ${active.name}", NotificationSeverity.SUCCESS)
                            } else {
                                ui?.notify(
                                    error?.message ?: "Invalid JSON",
                                    NotificationSeverity.ERROR
                                )
                            }
                        }
                    }
                )
            }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.json.ideCommands",
            displayName = "JSON Commands",
            description = "Format, minify, sort keys, or install JSON LSP"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.json.cmd.format",
                    title = "JSON: Format Document",
                    category = "JSON",
                    description = "Pretty-print the active JSON document",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in JSON_EXTENSIONS }
                ) { ctx ->
                    val editor = ctx.activeEditor ?: return@IdeCommand
                    val indent = context.settings.getInt("indentSpaces", 2)
                    val sortKeys = context.settings.getBoolean("sortKeysOnFormat", false)
                    val formatted = JsonTools.format(editor.buffer.getText(), indent, sortKeys)
                    if (formatted != null) {
                        editor.buffer.setText(formatted)
                    } else {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "Invalid JSON — unable to format",
                            NotificationSeverity.ERROR
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.json.cmd.sortKeys",
                    title = "JSON: Sort Keys Alphabetically",
                    category = "JSON",
                    description = "Sort all object keys in the active JSON document",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in JSON_EXTENSIONS }
                ) { ctx ->
                    val editor = ctx.activeEditor ?: return@IdeCommand
                    val indent = context.settings.getInt("indentSpaces", 2)
                    val formatted =
                        JsonTools.format(editor.buffer.getText(), indent, sortKeys = true)
                    if (formatted != null) {
                        editor.buffer.setText(formatted)
                    } else {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "Invalid JSON — unable to sort keys",
                            NotificationSeverity.ERROR
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.json.cmd.minify",
                    title = "JSON: Minify Document",
                    category = "JSON",
                    description = "Compact the active JSON document to a single line",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in JSON_EXTENSIONS }
                ) { ctx ->
                    val editor = ctx.activeEditor ?: return@IdeCommand
                    val minified = JsonTools.minify(editor.buffer.getText())
                    if (minified != null) {
                        editor.buffer.setText(minified)
                    } else {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "Invalid JSON — unable to minify",
                            NotificationSeverity.ERROR
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.json.cmd.installToolchain",
                    title = "JSON: Install Language Server",
                    category = "JSON",
                    description = "Install vscode-json-languageserver via pacman"
                ) { cmdContext ->
                    val workDir = cmdContext.project?.root ?: File("/")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val opened = terminal?.openTerminal(
                        title = "Install JSON LSP",
                        workingDirectory = workDir,
                        command = "bash",
                        arguments = listOf(
                            "-lc",
                            "set -e && pacman -Sy --needed --noconfirm vscode-json-languageserver"
                        )
                    ) == true
                    if (!opened) {
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            message = "Unable to open terminal to install vscode-json-languageserver.",
                            severity = NotificationSeverity.WARNING
                        )
                    }
                }
            )
        }

        context.logger.info("JSON language, formatter, diagnostics, and folding support registered")
    }
}

private class JsonFormatterProvider(
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.json.formatter"
    override val displayName = "JSON Formatter"
    override val description =
        "Formats JSON documents with configurable indentation and key sorting"
    override val priority = 300

    override fun supports(request: EditorFormatterRequest): Boolean =
        request.file.extension.equals("json", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult {
        val indent = context.settings.getInt("indentSpaces", 2)
        val sortKeys = context.settings.getBoolean("sortKeysOnFormat", false)
        val formatted = JsonTools.format(request.text, indent, sortKeys) ?: request.text
        return EditorFormatterResult(formatted)
    }
}

private class JsonDiagnosticProvider(
    private val context: PluginContext
) : DiagnosticProvider {
    override val id = "org.cosmicide.plugins.json.diagnostics"
    override val displayName = "JSON Syntax Validator"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        this.context.settings.getBoolean("validateSyntax", true) &&
                context.extension == "json"

    override suspend fun analyze(context: EditorDocumentContext): List<DiagnosticItem> {
        val error = JsonTools.validate(context.text) ?: return emptyList()
        val lineText = context.text.lineSequence().elementAtOrNull(error.line).orEmpty()
        val startCol = error.column.coerceIn(0, lineText.length)
        val endCol = (startCol + 1).coerceAtMost(lineText.length.coerceAtLeast(startCol))
        return listOf(
            DiagnosticItem(
                range = TextRange(
                    TextPosition(error.line, startCol),
                    TextPosition(error.line, endCol)
                ),
                message = error.message,
                severity = DiagnosticSeverity.Error,
                source = "JSON Validator"
            )
        )
    }
}

private object JsonFoldingRangeProvider : FoldingRangeProvider {
    override val id = "org.cosmicide.plugins.json.folding"
    override val displayName = "JSON Structure Folding"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension in JSON_EXTENSIONS

    override suspend fun provideFoldingRanges(context: EditorDocumentContext): List<FoldRegion> =
        JsonTools.computeFoldRegions(context.text)
}

private class JsonCodeActionProvider(
    private val context: PluginContext
) : CodeActionProvider {
    override val id = "org.cosmicide.plugins.json.codeActions"
    override val displayName = "JSON Quick Actions"
    override val priority = 300

    override fun supports(context: EditorDocumentContext): Boolean =
        context.extension == "json"

    override suspend fun provideCodeActions(
        context: EditorDocumentContext,
        range: TextRange,
        diagnostics: List<DiagnosticItem>
    ): List<EditorCodeAction> {
        val indent = this.context.settings.getInt("indentSpaces", 2)
        val formatted = JsonTools.format(context.text, indent, sortKeys = false)
        val sorted = JsonTools.format(context.text, indent, sortKeys = true)
        val minified = JsonTools.minify(context.text)
        return buildList {
            if (formatted != null && formatted != context.text) {
                add(
                    EditorCodeAction(
                        id = "$id.format",
                        title = "Format JSON",
                        kind = EditorCodeActionKind.SOURCE,
                        isPreferred = true,
                        apply = { it.buffer.setText(formatted) }
                    )
                )
            }
            if (sorted != null && sorted != context.text) {
                add(
                    EditorCodeAction(
                        id = "$id.sortKeys",
                        title = "Sort JSON Keys Alphabetically",
                        kind = EditorCodeActionKind.REFACTOR,
                        apply = { it.buffer.setText(sorted) }
                    )
                )
            }
            if (minified != null && minified != context.text) {
                add(
                    EditorCodeAction(
                        id = "$id.minify",
                        title = "Minify JSON",
                        kind = EditorCodeActionKind.REFACTOR,
                        apply = { it.buffer.setText(minified) }
                    )
                )
            }
        }
    }
}

internal data class JsonValidationError(
    val line: Int,
    val column: Int,
    val message: String
)

internal object JsonTools {
    fun validate(text: String): JsonValidationError? {
        if (text.isBlank()) return null
        return try {
            val parsed = JSONTokener(text).nextValue()
            if (parsed !is JSONObject && parsed !is JSONArray) {
                JsonValidationError(0, 0, "Root JSON value must be an object or array")
            } else {
                null
            }
        } catch (err: Throwable) {
            val msg = err.message ?: "Invalid JSON syntax"
            val charMatch = Regex("""at character (\d+)""").find(msg)
            val offset = charMatch?.groupValues?.get(1)?.toIntOrNull()
            if (offset != null) {
                val (line, col) = offsetToLineCol(text, offset)
                JsonValidationError(line, col, msg)
            } else {
                val lineMatch = Regex("""line (\d+)""").find(msg)
                val colMatch = Regex("""column (\d+)""").find(msg)
                val line =
                    ((lineMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
                val col = ((colMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
                JsonValidationError(line, col, msg)
            }
        }
    }

    fun format(text: String, indentSpaces: Int = 2, sortKeys: Boolean = false): String? {
        if (text.isBlank()) return text
        return runCatching {
            val value = JSONTokener(text).nextValue()
            val normalized = if (sortKeys) sortJsonValue(value) else value
            when (normalized) {
                is JSONObject -> normalized.toString(indentSpaces) + "\n"
                is JSONArray -> normalized.toString(indentSpaces) + "\n"
                else -> null
            }
        }.getOrNull()
    }

    fun minify(text: String): String? {
        if (text.isBlank()) return text
        return runCatching {
            when (val value = JSONTokener(text).nextValue()) {
                is JSONObject -> value.toString()
                is JSONArray -> value.toString()
                else -> null
            }
        }.getOrNull()
    }

    fun computeFoldRegions(text: String): List<FoldRegion> {
        val stack = ArrayDeque<Int>()
        val regions = mutableListOf<FoldRegion>()
        var line = 0
        var inString = false
        var escaped = false
        for (ch in text) {
            if (ch == '\n') {
                line++
                escaped = false
                continue
            }
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                when (ch) {
                    '{', '[' -> stack.addLast(line)
                    '}', ']' -> {
                        val startLine = stack.removeLastOrNull()
                        if (startLine != null && line > startLine) {
                            regions += FoldRegion(
                                startLine,
                                line,
                                if (ch == '}') "{...}" else "[...]"
                            )
                        }
                    }
                }
            }
        }
        return regions.sorted()
    }

    private fun sortJsonValue(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val sorted = JSONObject()
            value.keys().asSequence().toList().sorted().forEach { key ->
                sorted.put(key, sortJsonValue(value.opt(key)))
            }
            sorted
        }

        is JSONArray -> {
            val arr = JSONArray()
            for (i in 0 until value.length()) {
                arr.put(sortJsonValue(value.opt(i)))
            }
            arr
        }

        else -> value
    }

    private fun offsetToLineCol(text: String, offset: Int): Pair<Int, Int> {
        val clamped = offset.coerceIn(0, text.length)
        var line = 0
        var col = 0
        for (i in 0 until clamped) {
            if (text[i] == '\n') {
                line++
                col = 0
            } else {
                col++
            }
        }
        return line to col
    }
}

private val JSON_EXTENSIONS = setOf("json", "jsonc", "json5")
