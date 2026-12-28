package org.cosmicide.plugins.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.diagnostic.DiagnosticItem
import org.cosmicide.core.editor.diagnostic.DiagnosticSeverity
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.core.editor.model.TextRange
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.DiagnosticProvider
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorContextMenuContext
import org.cosmicide.editor.EditorContextMenuItem
import org.cosmicide.editor.EditorContextMenuProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorFormatterProvider
import org.cosmicide.editor.EditorFormatterRequest
import org.cosmicide.editor.EditorFormatterResult
import org.cosmicide.editor.HoverProvider
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugins.http.editor.HttpEditorSubscriber
import org.cosmicide.plugins.http.editor.HttpTabManager
import org.cosmicide.plugins.http.engine.HttpSessionManager
import org.cosmicide.plugins.http.parser.HttpFileParser
import org.cosmicide.plugins.http.ui.HttpEditorOverlayProvider
import org.cosmicide.plugins.http.ui.HttpFilePreviewProvider
import org.cosmicide.plugins.http.ui.HttpPluginScreenProvider
import org.cosmicide.plugins.http.ui.HttpToolWindowProvider
import org.cosmicide.plugins.http.ui.HttpWorkspaceTabProvider
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/**
 * HTTP / REST API Client Tester Plugin for Cosmic IDE.
 *
 * Features:
 * - `.http` and `.rest` file support with syntax highlighting, request block folding,
 *   gutter play buttons, and floating inline **▶ Send** CodeLens buttons above each request.
 * - Formatted JSON response viewer, headers, cookies, timing, and status codes in a
 *   mobile-friendly `ModalBottomSheet` upon tapping Send.
 * - Dedicated **REST Client** editor tab (`.cosmic/REST Client`) + `.http` visual preview tab +
 *   bottom tool window — mobile-optimized Insomnia experience powered by Ktor.
 */
class HttpPlugin : CosmicPlugin by plugin(id = PLUGIN_ID) {

    override fun activate(context: PluginContext) {
        HttpSessionManager.init(context)
        context.registerDisposable { HttpSessionManager.shutdown() }

        // 1. Editor session subscriber for .http / .rest files (syntax highlighting, folding, gutter ▶ buttons)
        context.register(
            point = EditorExtensionPoints.SESSION_SUBSCRIBER,
            extension = HttpEditorSubscriber,
            priority = 500
        )

        // 2. Editor overlay provider (floating "▶ Send" CodeLens pills + Response ModalBottomSheet)
        context.register(
            point = UiExtensionPoints.OVERLAY_PROVIDER,
            extension = HttpEditorOverlayProvider,
            priority = 500
        )

        // 3. Dedicated "REST Client" tab in the editor tab bar (PREVIEW_ONLY on `.cosmic/REST Client`)
        context.register(
            point = EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER,
            extension = HttpWorkspaceTabProvider,
            priority = 500
        )

        // 4. Visual ".http Runner" toggle/split preview on any `.http` or `.rest` file
        context.register(
            point = EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER,
            extension = HttpFilePreviewProvider,
            priority = 450
        )

        // 5. Bottom tool window ("HTTP Client")
        context.register(
            point = UiExtensionPoints.TOOL_WINDOW_PROVIDER,
            extension = HttpToolWindowProvider,
            priority = 450
        )

        // 6. Full-screen plugin screen
        context.register(
            point = UiExtensionPoints.PLUGIN_SCREEN,
            extension = HttpPluginScreenProvider,
            priority = 450
        )

        // 7. Editor toolbar actions ("▶ Send HTTP Request", "Open REST Client Tab", "New Sample requests.http")
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = HttpEditorActionProvider,
            priority = 450
        )

        // 8. Editor context menu ("▶ Send HTTP Request at Cursor" inside .http / .rest files)
        context.register(
            point = EditorExtensionPoints.CONTEXT_MENU_PROVIDER,
            extension = HttpContextMenuProvider,
            priority = 450
        )

        // 9. Command Palette commands
        context.registerCommands(
            id = "org.cosmicide.plugins.http.ideCommands",
            displayName = "HTTP / REST Client Commands",
            description = "Send HTTP requests, open REST Client tab, or create a sample requests.http",
            priority = 450
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.http.cmd.sendAtCursor",
                    title = "HTTP: Send Request at Cursor",
                    category = "HTTP",
                    description = "Execute the HTTP request at the current cursor line in a .http/.rest file",
                    isEnabled = { ctx -> ctx.activeFile?.let { HttpFileParser.isHttpFile(it) } == true }
                ) { ctx ->
                    val targetFile = ctx.activeFile ?: return@IdeCommand
                    val editor = ctx.activeEditor ?: HttpSessionManager.getEditorState(targetFile)
                    val cursorLine = editor?.cursorPosition?.line ?: 0
                    val text = editor?.buffer?.getText()
                        ?: runCatching { targetFile.readText() }.getOrDefault("")
                    val doc = HttpSessionManager.updateParsedDocument(targetFile, text)
                    val targetReq =
                        doc.requests.firstOrNull { cursorLine in it.headerStartLine..it.endLine }
                            ?: doc.requests.firstOrNull()
                    if (targetReq != null) {
                        HttpSessionManager.sendRequest(
                            spec = targetReq,
                            fileVariables = doc.fileVariables,
                            openBottomSheet = true
                        )
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.http.cmd.openRestTab",
                    title = "HTTP: Open REST Client Tab",
                    category = "HTTP",
                    description = "Open the mobile-optimized REST API Client tab",
                    isEnabled = { ctx -> ctx.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    HttpSessionManager.loadProjectEnvironments(project)
                    ctx.openFile(HttpTabManager.restClientTabFile(project.root))
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.http.cmd.newSampleHttpFile",
                    title = "HTTP: New Sample requests.http",
                    category = "HTTP",
                    description = "Create and open a sample requests.http file",
                    isEnabled = { ctx -> ctx.project != null }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    HttpSessionManager.loadProjectEnvironments(project)
                    val sampleFile = withContext(Dispatchers.IO) {
                        HttpSessionManager.ensureSampleHttpFile(project)
                    }
                    ctx.openFile(sampleFile)
                }
            )
        }

        // 10. Declarative plugin settings
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.http.settings",
            label = "HTTP & REST Client",
            description = "Configure inline Send lenses, timeouts, redirects, TLS, and response limits"
        ) {
            section("Editor") {
                add(
                    PluginSettingSpec.Toggle(
                        key = HttpSessionManager.SETTING_SHOW_INLINE_LENSES,
                        title = "Show inline Send Request lenses",
                        summary = "Display floating Send buttons above requests in .http and .rest files",
                        defaultValue = true
                    )
                )
            }
            section("Network & Limits") {
                add(
                    PluginSettingSpec.IntSlider(
                        key = HttpSessionManager.SETTING_TIMEOUT_SECONDS,
                        title = "Request timeout",
                        summary = "Connect, socket, and request timeout in seconds",
                        defaultValue = 30,
                        minValue = 5,
                        maxValue = 180,
                        step = 5,
                        unitSuffix = "s"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = HttpSessionManager.SETTING_FOLLOW_REDIRECTS,
                        title = "Follow HTTP redirects",
                        summary = "Automatically follow 3xx redirect responses",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = HttpSessionManager.SETTING_VERIFY_SSL,
                        title = "Verify TLS/SSL certificates",
                        summary = "Disable only when testing local self-signed HTTPS servers",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = HttpSessionManager.SETTING_MAX_RESPONSE_SIZE_KB,
                        title = "Max response body size",
                        summary = "Truncate responses larger than this limit to keep UI responsive",
                        defaultValue = 2048,
                        minValue = 128,
                        maxValue = 8192,
                        step = 256,
                        unitSuffix = " KB"
                    )
                )
            }
            section("Environments & History") {
                add(
                    PluginSettingSpec.Text(
                        key = HttpSessionManager.SETTING_DEFAULT_ENVIRONMENT,
                        title = "Default environment",
                        summary = "Initial environment selected when activating the plugin",
                        defaultValue = "dev",
                        placeholder = "dev"
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = HttpSessionManager.SETTING_MAX_HISTORY_ENTRIES,
                        title = "History retention limit",
                        summary = "Maximum number of recent responses kept in session history",
                        defaultValue = 50,
                        minValue = 10,
                        maxValue = 200,
                        step = 10,
                        unitSuffix = " items"
                    )
                )
            }
        }

        // 11. HTTP intelligence providers & formatter
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = HttpFileFormatterProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.DIAGNOSTIC_PROVIDER,
            extension = HttpDiagnosticProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.HOVER_PROVIDER,
            extension = HttpVariableHoverProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = HttpCompletionProvider,
            priority = 350
        )

        // 12. Reactive HTTP environment status bar pill
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.http.statusBar",
            displayName = "HTTP Environment Status"
        ) { statusContext ->
            val file = statusContext.activeFile
            val isHttp =
                file != null && (HttpFileParser.isHttpFile(file) || HttpTabManager.isRestClientTab(
                    file
                ))
            if (!isHttp) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            HttpSessionManager.selectedEnvironmentName.map { envName ->
                StatusBarItem(
                    id = "http.env",
                    text = "HTTP · $envName",
                    icon = "terminal",
                    tooltip = "Active HTTP environment ($envName) — tap to switch",
                    alignment = StatusBarAlignment.END,
                    priority = 160,
                    tone = StatusBarTone.ACCENT,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val envs = HttpSessionManager.environments.value
                            val picked = ui.showQuickPick(
                                title = "Select HTTP Environment",
                                items = envs.map { env ->
                                    QuickPickItem(
                                        id = env.name,
                                        label = env.name,
                                        description = "${env.variables.size} variable(s)"
                                    )
                                },
                                placeholder = "Filter environments…"
                            ) ?: return@launch
                            HttpSessionManager.selectEnvironment(picked.id)
                            ui.notify(
                                "Switched HTTP environment to ${picked.id}",
                                NotificationSeverity.INFO
                            )
                        }
                    }
                )
            }
        }

        context.logger.info("HTTP / REST Client plugin activated (Ktor engine)")
    }

    companion object {
        const val PLUGIN_ID = "org.cosmicide.plugins.http"
    }
}

private object HttpEditorActionProvider : EditorActionProvider {
    override val id: String = "org.cosmicide.plugins.http.actions"
    override val displayName: String = "HTTP / REST Client Actions"
    override val description: String = "Send HTTP requests and open the REST Client tab"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        val list = mutableListOf<EditorAction>()

        if (file != null && HttpFileParser.isHttpFile(file)) {
            list.add(
                EditorAction(
                    id = "org.cosmicide.plugins.http.action.sendAtCursor",
                    label = "▶ Send HTTP Request",
                    description = "Execute the HTTP request at the current cursor line and inspect the JSON response",
                    placement = EditorActionPlacement.PRIMARY_TOOLBAR
                ) { ctx ->
                    val targetFile = ctx.file ?: return@EditorAction
                    val editor = HttpSessionManager.getEditorState(targetFile)
                    val cursorLine = editor?.cursorPosition?.line ?: 0
                    val text = editor?.buffer?.getText()
                        ?: runCatching { targetFile.readText() }.getOrDefault("")
                    val doc = HttpSessionManager.updateParsedDocument(targetFile, text)
                    val targetReq =
                        doc.requests.firstOrNull { cursorLine in it.headerStartLine..it.endLine }
                            ?: doc.requests.firstOrNull()
                    if (targetReq != null) {
                        HttpSessionManager.sendRequest(
                            spec = targetReq,
                            fileVariables = doc.fileVariables,
                            openBottomSheet = true
                        )
                    }
                }
            )
        }

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.http.action.openRestTab",
                label = "Open REST Client Tab",
                description = "Open the mobile-optimized Insomnia REST API Client tab",
                placement = EditorActionPlacement.OVERFLOW,
                group = "HTTP"
            ) { ctx ->
                HttpSessionManager.loadProjectEnvironments(ctx.project)
                HttpTabManager.openRestClientTab(ctx.project)
            }
        )

        list.add(
            EditorAction(
                id = "org.cosmicide.plugins.http.action.newSampleHttpFile",
                label = "New Sample requests.http",
                description = "Create and open a sample requests.http file with inline ▶ Send lenses",
                placement = EditorActionPlacement.OVERFLOW,
                group = "HTTP"
            ) { ctx ->
                HttpSessionManager.loadProjectEnvironments(ctx.project)
                val sampleFile = HttpSessionManager.ensureSampleHttpFile(ctx.project)
                HttpTabManager.openFileInEditor(sampleFile)
            }
        )

        return list
    }
}

private object HttpContextMenuProvider : EditorContextMenuProvider {
    override val id: String = "org.cosmicide.plugins.http.contextMenu"
    override val displayName: String = "HTTP Request Context Menu"
    override val description: String = "Send or edit HTTP requests from .http / .rest files"

    override fun menuItems(context: EditorContextMenuContext): List<EditorContextMenuItem> {
        if (!HttpFileParser.isHttpFile(context.file)) return emptyList()

        return listOf(
            EditorContextMenuItem(
                id = "org.cosmicide.plugins.http.ctx.sendAtCursor",
                label = "▶ Send HTTP Request"
            ) { ctx ->
                val doc =
                    HttpSessionManager.updateParsedDocument(ctx.file, ctx.editor.buffer.getText())
                val req = doc.requests.firstOrNull { ctx.line in it.headerStartLine..it.endLine }
                    ?: doc.requests.firstOrNull()
                if (req != null) {
                    HttpSessionManager.sendRequest(
                        spec = req,
                        fileVariables = doc.fileVariables,
                        openBottomSheet = true
                    )
                }
            },
            EditorContextMenuItem(
                id = "org.cosmicide.plugins.http.ctx.openInRestTab",
                label = "Edit Request in REST Client Tab"
            ) { ctx ->
                val doc =
                    HttpSessionManager.updateParsedDocument(ctx.file, ctx.editor.buffer.getText())
                val req = doc.requests.firstOrNull { ctx.line in it.headerStartLine..it.endLine }
                    ?: doc.requests.firstOrNull()
                if (req != null) {
                    HttpSessionManager.updateActiveRequest(req)
                    HttpTabManager.openRestClientTab(ctx.project)
                }
            }
        )
    }
}

private object HttpFileFormatterProvider : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.http.formatter"
    override val displayName = "HTTP File Formatter"
    override val priority = 350

    override fun supports(request: EditorFormatterRequest): Boolean =
        HttpFileParser.isHttpFile(request.file)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult {
        val doc = HttpFileParser.parse(request.text, request.file)
        if (doc.requests.isEmpty()) return EditorFormatterResult(request.text)
        val out = StringBuilder()
        if (doc.fileVariables.isNotEmpty()) {
            doc.fileVariables.forEach { (k, v) -> out.append("@$k = $v\n") }
            out.append("\n")
        }
        doc.requests.forEachIndexed { idx, spec ->
            if (idx > 0) out.append("\n### ${spec.name}\n")
            else if (spec.name.isNotBlank() && spec.name != spec.url) out.append("### ${spec.name}\n")
            val formattedBody = if (spec.body.trimStart().startsWith("{") || spec.body.trimStart()
                    .startsWith("[")
            ) {
                runCatching {
                    when (val parsed = JSONTokener(spec.body).nextValue()) {
                        is JSONObject -> parsed.toString(2)
                        is JSONArray -> parsed.toString(2)
                        else -> spec.body
                    }
                }.getOrDefault(spec.body)
            } else spec.body
            out.append(HttpFileParser.formatToHttpBlock(spec.copy(body = formattedBody)))
        }
        return EditorFormatterResult(out.toString())
    }
}

private object HttpDiagnosticProvider : DiagnosticProvider {
    override val id = "org.cosmicide.plugins.http.diagnostics"
    override val displayName = "HTTP Request Validator"
    override val priority = 350

    private val VAR_REF_REGEX = Regex("""\{\{([A-Za-z0-9_.-]+|\$[A-Za-z0-9_]+)(?:\s+[^}]*)?\}\}""")
    private val BUILTINS = setOf("\$uuid", "\$guid", "\$timestamp", "\$isoTimestamp", "\$randomInt")

    override fun supports(context: EditorDocumentContext): Boolean =
        HttpFileParser.isHttpFile(context.file)

    override suspend fun analyze(context: EditorDocumentContext): List<DiagnosticItem> {
        val doc = HttpFileParser.parse(context.text, context.file)
        val envVars = HttpSessionManager.activeEnvironmentVariables()
        val diagnostics = mutableListOf<DiagnosticItem>()
        val lines = context.text.lines()

        lines.forEachIndexed { lineIdx, line ->
            VAR_REF_REGEX.findAll(line).forEach { match ->
                val varName = match.groupValues[1]
                if (varName !in BUILTINS && varName !in doc.fileVariables && varName !in envVars) {
                    diagnostics += DiagnosticItem(
                        range = TextRange(
                            TextPosition(lineIdx, match.range.first),
                            TextPosition(lineIdx, (match.range.last + 1).coerceAtMost(line.length))
                        ),
                        message = "Undefined HTTP variable '{{$varName}}'",
                        severity = DiagnosticSeverity.Warning,
                        source = "HTTP Client"
                    )
                }
            }
        }

        doc.requests.forEach { spec ->
            val trimmedBody = spec.body.trim()
            val hasJsonHeader = spec.headers.any {
                it.key.equals("Content-Type", ignoreCase = true) && it.value.contains(
                    "json",
                    ignoreCase = true
                )
            }
            if ((hasJsonHeader || trimmedBody.startsWith("{") || trimmedBody.startsWith("[")) &&
                trimmedBody.isNotEmpty() && !trimmedBody.contains("{{")
            ) {
                runCatching { JSONTokener(trimmedBody).nextValue() }.onFailure { err ->
                    val errLine = spec.endLine.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
                    val lineLen = lines.getOrNull(errLine)?.length ?: 0
                    diagnostics += DiagnosticItem(
                        range = TextRange(TextPosition(errLine, 0), TextPosition(errLine, lineLen)),
                        message = "Invalid JSON request body: ${err.message}",
                        severity = DiagnosticSeverity.Error,
                        source = "HTTP Client"
                    )
                }
            }
        }
        return diagnostics
    }
}

private object HttpVariableHoverProvider : HoverProvider {
    override val id = "org.cosmicide.plugins.http.hover"
    override val displayName = "HTTP Variable Hover"
    override val priority = 350

    private val HOVER_VAR_REGEX = Regex("""\{\{([A-Za-z0-9_.-]+)\}\}""")

    override fun supports(context: EditorDocumentContext): Boolean =
        HttpFileParser.isHttpFile(context.file)

    override suspend fun provideHover(
        context: EditorDocumentContext,
        position: TextPosition
    ): String? {
        val line = context.text.lineSequence().elementAtOrNull(position.line) ?: return null
        val match = HOVER_VAR_REGEX.findAll(line)
            .firstOrNull { position.column in it.range } ?: return null
        val name = match.groupValues[1]
        val doc = HttpFileParser.parse(context.text, context.file)
        val envName = HttpSessionManager.selectedEnvironmentName.value
        val envVal = HttpSessionManager.activeEnvironmentVariables()[name]
        val fileVal = doc.fileVariables[name]
        return when {
            fileVal != null -> "`{{$name}}` = `$fileVal` *(file variable)*"
            envVal != null -> "`{{$name}}` = `$envVal` *(environment: $envName)*"
            else -> "`{{$name}}` *(undefined variable)*"
        }
    }
}

private object HttpCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.http.completions"
    override val displayName = "HTTP Request Snippets"
    override val priority = 350

    override fun supports(context: EditorDocumentContext): Boolean =
        HttpFileParser.isHttpFile(context.file)

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val doc = HttpFileParser.parse(context.text, context.file)
        val items = buildList {
            listOf(
                "GET",
                "POST",
                "PUT",
                "PATCH",
                "DELETE",
                "HEAD",
                "OPTIONS",
                "GRAPHQL"
            ).forEach { method ->
                add(
                    CompletionItem(
                        method,
                        CompletionItemKind.Keyword,
                        "HTTP $method request",
                        insertText = "$method {{baseUrl}}/"
                    )
                )
            }
            add(
                CompletionItem(
                    "Content-Type: application/json",
                    CompletionItemKind.Property,
                    "JSON Content-Type header"
                )
            )
            add(
                CompletionItem(
                    "Authorization: Bearer ",
                    CompletionItemKind.Property,
                    "Bearer Authorization header"
                )
            )
            add(
                CompletionItem(
                    "Accept: application/json",
                    CompletionItemKind.Property,
                    "Accept JSON header"
                )
            )
            (doc.fileVariables.keys + HttpSessionManager.activeEnvironmentVariables().keys).distinct()
                .forEach { v ->
                    add(
                        CompletionItem(
                            "{{$v}}",
                            CompletionItemKind.Variable,
                            "HTTP variable",
                            insertText = "{{$v}}"
                        )
                    )
                }
        }
        return if (prefix.isBlank()) items else items.filter {
            it.label.contains(
                prefix,
                ignoreCase = true
            )
        }
    }
}
