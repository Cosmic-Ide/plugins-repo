package org.cosmicide.plugins.dart

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorFormatterProvider
import org.cosmicide.editor.EditorFormatterRequest
import org.cosmicide.editor.EditorFormatterResult
import org.cosmicide.editor.LspServerConnection
import org.cosmicide.editor.LspServerDefinition
import org.cosmicide.editor.LspServerProvider
import org.cosmicide.editor.LspServerRequest
import org.cosmicide.editor.TreeSitterGrammarProvider
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observeTopic
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugin.api.storage
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.OperationMessageKind
import org.cosmicide.project.OperationReporter
import org.cosmicide.project.OperationUpdate
import org.cosmicide.project.PluginFormField
import org.cosmicide.project.PluginFormFieldType
import org.cosmicide.project.PluginFormOption
import org.cosmicide.project.Project
import org.cosmicide.project.ProjectAction
import org.cosmicide.project.ProjectActionProvider
import org.cosmicide.project.ProjectActionRequest
import org.cosmicide.project.ProjectActionResult
import org.cosmicide.project.ProjectCommand
import org.cosmicide.project.ProjectCommandKind
import org.cosmicide.project.ProjectCommandProvider
import org.cosmicide.project.ProjectCreationProvider
import org.cosmicide.project.ProjectCreationRequest
import org.cosmicide.project.ProjectCreationResult
import org.cosmicide.project.ProjectExtensionPoints
import org.cosmicide.project.ProjectTask
import org.cosmicide.project.ProjectTaskProvider
import org.cosmicide.project.ProjectTypeProvider
import org.cosmicide.project.RunConfiguration
import org.cosmicide.project.RunConfigurationProvider
import org.cosmicide.project.ToolProcessService
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class DartPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.dart",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.dart.installSdk",
            label = "Install Dart SDK",
            command = INSTALL_DART_COMMAND,
            description = "Install the Dart SDK using pacman."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val treeSitterPointer = runCatching { DartTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Dart Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.dart.treesitter",
            displayName = "Dart Tree-sitter highlighting",
            languageId = "dart",
            highlightQuery = DartTreeSitterGrammarProvider.highlightQuery,
            languagePointer = treeSitterPointer,
            priority = 350,
            "dart"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = DartServerProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = DartFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = DartEditorActionProvider(context),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = PubspecCompletionProvider,
            priority = 350
        )
        val dartDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.dart.dap",
            "displayName" to "Dart Debugger (dart debug_adapter)",
            "adapterType" to "dart",
            "priority" to 350,
            "command" to "dart",
            "args" to listOf("debug_adapter"),
            "fileExtensions" to setOf("dart"),
            "defaultProgram" to "\${file}"
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = dartDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", dartDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to dartDapDescriptor["id"]))
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = DartProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = DartProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = DartProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = DartProjectTaskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = DartProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = DartRunConfigurationProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.dart.settings",
            label = "Dart SDK",
            description = "Configure Dart Analysis Server hints and dart format line length"
        ) {
            section("Analyzer & Formatting") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable Dart Analysis Server",
                        summary = "Use dart language-server for completions, diagnostics, and navigation",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable dart format",
                        summary = "Format Dart source files using dart format",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "formatLineLength",
                        title = "dart format line length",
                        summary = "Maximum line length used by dart format",
                        defaultValue = 80,
                        minValue = 60,
                        maxValue = 140,
                        step = 10
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable Dart inlay hints",
                        summary = "Show inferred types and parameter name hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableSignatureHelp",
                        title = "Enable signature help",
                        summary = "Show function parameter hints while typing",
                        defaultValue = true
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.dart.statusBar",
            displayName = "Dart Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!DartProjectTypeProvider.supports(project.root)) return@registerStatusBarItem flowOf(
                null
            )
            val pkgName = dartPubspecName(project.root) ?: project.name
            flowOf(
                StatusBarItem(
                    id = "dart.status",
                    text = "Dart · $pkgName",
                    icon = "code",
                    tooltip = "Click to run Dart commands",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Dart ($pkgName)",
                                items = listOf(
                                    QuickPickItem(
                                        "pub get",
                                        "dart pub get",
                                        "Install dependencies"
                                    ),
                                    QuickPickItem("run", "dart run", "Run Dart application"),
                                    QuickPickItem("test", "dart test", "Run unit tests"),
                                    QuickPickItem("analyze", "dart analyze", "Run static analyzer"),
                                    QuickPickItem("format", "dart format .", "Format Dart sources")
                                ),
                                placeholder = "Select a Dart command…"
                            ) ?: return@launch
                            val args =
                                picked.id.split(' ') + if (picked.id == "format") listOf(".") else emptyList()
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "dart",
                                arguments = args
                            )
                        }
                    }
                )
            )
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.dart.ideCommands",
            displayName = "Dart Commands",
            description = "Command Palette actions for Dart projects"
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!DartProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()

            fun dartCommand(
                id: String,
                title: String,
                description: String,
                args: List<String>
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Dart",
                description = description,
                isEnabled = { ctx -> ctx.project?.let { DartProjectTypeProvider.supports(it.root) } == true },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        command = "dart",
                        arguments = args
                    ) == true
                    if (!opened) {
                        ui?.notify(
                            "Terminal service unavailable for $title",
                            NotificationSeverity.WARNING
                        )
                    }
                }
            )

            listOf(
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.pubGet",
                    "Dart: Pub Get",
                    "Get Dart package dependencies",
                    listOf("pub", "get")
                ),
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.run",
                    "Dart: Run",
                    "Run the Dart project",
                    listOf("run")
                ),
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.test",
                    "Dart: Test",
                    "Run Dart tests",
                    listOf("test")
                ),
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.build",
                    "Dart: Compile Executable",
                    "Compile Dart executable with dart compile exe",
                    dartBuildArgs(project.root)
                ),
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.analyze",
                    "Dart: Analyze",
                    "Analyze Dart code",
                    listOf("analyze")
                ),
                dartCommand(
                    "org.cosmicide.plugins.dart.cmd.format",
                    "Dart: Format Project",
                    "Format Dart source files",
                    listOf("format", ".")
                )
            )
        }

        // Notify dependent plugins of Dart toolchain availability
        context.events.emit(
            "dart.toolchain.status",
            mapOf("active" to true, "version" to "1.0.0")
        )

        // Listen for project events from dependent plugins (such as Flutter project creation)
        context.launch {
            context.events.observeTopic<Map<String, Any?>>("flutter.project.created")
                .collect { info ->
                    context.logger.info("Dart plugin noted Flutter project created: ${info["name"]} at ${info["path"]}")
                }
        }

        context.logger.info("Dart language and project support registered")
    }
}

private object DartProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.dart.projectType"
    override val displayName = "Dart projects"
    override val description = "Recognizes Dart packages and applications"
    override val languageName = "Dart"
    override val fileExtension = "dart"

    override fun supports(projectRoot: File): Boolean {
        val pubspec = projectRoot.resolve("pubspec.yaml")
        if (!pubspec.isFile) return false
        val content = runCatching { pubspec.readText() }.getOrDefault("")
        if (content.contains("flutter:") || content.contains("sdk: flutter")) {
            return false
        }
        return true
    }
}

private class DartProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.dart.createProject"
    override val displayName = "New Dart project"
    override val description = "Create a Dart application or package using dart create."

    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "my_dart_app",
            required = true
        ),
        PluginFormField(
            id = "template",
            label = "Template",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "console",
            options = listOf(
                PluginFormOption("console", "Console application"),
                PluginFormOption("package", "Dart package"),
                PluginFormOption("server-shelf", "Server shelf"),
                PluginFormOption("cli", "CLI tool")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[a-z][a-z0-9_]*"))) {
            "Project name must be a valid Dart package name (lowercase, underscores)"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val template = request.values["template"].orEmpty().ifBlank { "console" }

        reporter.report(OperationUpdate("Creating Dart project…\n"))

        val result = commands.execute(
            CommandRequest(
                command = "dart",
                arguments = listOf("create", "-t", template, name),
                workingDirectory = projectsRoot
            )
        ) { output ->
            reporter.report(
                OperationUpdate(
                    message = output,
                    kind = OperationMessageKind.OUTPUT
                )
            )
        }

        if (!result.successful) {
            if (root.exists()) root.deleteRecursively()
            error(
                result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "Project creation failed with exit code ${result.exitCode}"
            )
        }

        return ProjectCreationResult(
            project = DartProjectTypeProvider.project(root),
            message = "Dart project created successfully"
        )
    }
}

private object DartProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.dart.commands"
    override val displayName = "Dart commands"
    override val description = "dart pub get, run, test, and build commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!DartProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.get",
                    label = "dart pub get",
                    command = "dart pub get",
                    description = "Get dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.upgrade",
                    label = "dart pub upgrade",
                    command = "dart pub upgrade",
                    description = "Upgrade dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.run",
                    label = "dart run",
                    command = "dart run",
                    description = "Run the project",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "dart test",
                    command = "dart test",
                    description = "Run tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
            val buildArgs = dartBuildArgs(project.root)
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "dart ${buildArgs.joinToString(" ")}",
                    command = "dart ${buildArgs.joinToString(" ")}",
                    description = "Compile Dart executable",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.format",
                    label = "dart format .",
                    command = "dart format .",
                    description = "Format source files",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.analyze",
                    label = "dart analyze",
                    command = "dart analyze",
                    description = "Analyze code",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private object DartRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.dart.runConfigurations"
    override val displayName = "Dart Run Configurations"
    override val description = "Run configuration for Dart projects"

    override fun supports(project: Project): Boolean =
        DartProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Dart: Run",
                command = "dart run",
                workingDirectory = project.root,
                description = "Run the Dart project",
                supportsDebug = true
            )
        )
    }
}

private class DartServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.dart.lsp"
    override val displayName = "Dart language support"
    override val description = "Dart editing powered by Dart Analysis Server"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean("enableLsp", true) &&
            request.extension.equals("dart", ignoreCase = true)
    }

    override fun createDefinition(
        request: LspServerRequest
    ): LspServerDefinition {
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("dart"),
            displayName = "Dart Analysis Server",
            connectionFactory = {
                DartServerConnection(processes, it, logger)
            },
            treeSitterHighlightQuery = DartTreeSitterGrammarProvider.highlightQuery,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = context.settings.getBoolean("enableSignatureHelp", true),
            initializationTimeoutMillis = 120_000
        )
    }
}

private fun dartBuildArgs(root: File): List<String> {
    val pkgName = dartPubspecName(root) ?: root.name
    val binDir = root.resolve("bin")
    val preferred = listOf("$pkgName.dart", "main.dart")
        .map(binDir::resolve)
        .firstOrNull { it.isFile }
        ?: binDir.listFiles().orEmpty().firstOrNull { it.isFile && it.extension.equals("dart", ignoreCase = true) }
    return if (preferred != null) {
        val rel = preferred.relativeTo(root).path
        listOf("compile", "exe", rel)
    } else {
        listOf("build", "cli")
    }
}

private fun dartPubspecName(root: File): String? {
    val pubspec = root.resolve("pubspec.yaml")
    if (!pubspec.isFile) return null
    val text = runCatching { pubspec.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*name\s*:\s*([A-Za-z0-9_-]+)""").find(text)?.groupValues?.getOrNull(1)
}

private class DartFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.dart.formatter"
    override val displayName = "dart format"
    override val priority = 300

    @Volatile
    private var cachedDartAvailable: Boolean? = null

    @Volatile
    private var dartCheckedAtMs: Long = 0L

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
            request.file.extension.equals("dart", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    private suspend fun isDartAvailable(workDir: File): Boolean {
        val now = System.currentTimeMillis()
        cachedDartAvailable?.let { cached ->
            if (now - dartCheckedAtMs < 30_000L) return cached
        }
        return commands.isCommandAvailable("dart", workDir).also { available ->
            cachedDartAvailable = available
            dartCheckedAtMs = System.currentTimeMillis()
        }
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!isDartAvailable(workDir)) return EditorFormatterResult(request.text)
        val lineLen = context.settings.getInt("formatLineLength", 80)
        return withContext(Dispatchers.IO) {
            val tempFile = context.storage.resolveCache("dartfmt-${System.nanoTime()}.dart")
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val res = commands.execute(
                    CommandRequest(
                        "dart",
                        listOf("format", "-l", lineLen.toString(), tempFile.absolutePath),
                        workDir
                    )
                )
                if (res.successful) EditorFormatterResult(tempFile.readText()) else EditorFormatterResult(
                    request.text
                )
            } finally {
                runCatching { tempFile.delete() }
            }
        }
    }
}

private class DartEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.dart.editorActions"
    override val displayName = "Dart File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !file.extension.equals("dart", ignoreCase = true)) return emptyList()
        val rel = file.relativeToOrNull(project.root)?.path ?: file.name
        return listOf(
            EditorAction(
                id = "$id.runFile",
                label = "Run ${file.name}",
                description = "Run ${file.name} with dart run",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "dart run ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "dart",
                    arguments = listOf("run", rel)
                )
            }
        )
    }
}

private object DartProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.dart.tasks"
    override val displayName = "Dart Tasks"

    override fun supports(project: Project): Boolean =
        DartProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = listOf(
        ProjectTask(
            "$id.pubGet",
            "dart pub get",
            "dart pub get",
            "Get package dependencies",
            "Dependencies"
        ),
        ProjectTask(
            "$id.pubUpgrade",
            "dart pub upgrade",
            "dart pub upgrade",
            "Upgrade dependencies",
            "Dependencies"
        ),
        ProjectTask(
            "$id.pubOutdated",
            "dart pub outdated",
            "dart pub outdated",
            "Check outdated dependencies",
            "Dependencies"
        ),
        ProjectTask("$id.run", "dart run", "dart run", "Run Dart application", "Run"),
        ProjectTask("$id.test", "dart test", "dart test", "Run Dart tests", "Verification"),
        ProjectTask(
            "$id.analyze",
            "dart analyze",
            "dart analyze",
            "Run Dart analyzer",
            "Verification"
        ),
        ProjectTask(
            "$id.format",
            "dart format .",
            "dart format .",
            "Format Dart sources",
            "Formatting"
        )
    )
}

private class DartProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.dart.actions"
    override val displayName = "Dart Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!DartProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("pubGet", "Dart: Pub Get", "Fetch dependencies in pubspec.yaml"),
            ProjectAction("fix", "Dart: Apply Fixes", "Run dart fix --apply")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val args = when (request.actionId) {
            "pubGet" -> listOf("pub", "get")
            "fix" -> listOf("fix", "--apply")
            else -> error("Unsupported Dart action: ${request.actionId}")
        }
        val res = commands.execute(CommandRequest("dart", args, request.project.root)) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(res.successful) { "dart ${args.joinToString(" ")} failed (${res.exitCode})" }
        return ProjectActionResult("Dart ${request.actionId} completed", refreshProject = true)
    }
}

private object PubspecCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.dart.pubspecCompletions"
    override val displayName = "pubspec.yaml Snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "pubspec.yaml"

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                "dependencies",
                CompletionItemKind.Snippet,
                "Dependencies section",
                insertText = "dependencies:\n  ",
                isSnippet = true
            ),
            CompletionItem(
                "dev_dependencies",
                CompletionItemKind.Snippet,
                "Dev dependencies section",
                insertText = "dev_dependencies:\n  test: ^1.25.0",
                isSnippet = true
            ),
            CompletionItem(
                "environment",
                CompletionItemKind.Snippet,
                "Dart SDK constraint",
                insertText = "environment:\n  sdk: ^3.5.0",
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

private object DartTreeSitterNative {
    private const val LIBRARY = "dart_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object DartTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.dart.treesitter"
    override val displayName = "Dart Tree-sitter highlighting"
    override val languageId = "dart"
    override val fileExtensions = listOf("dart")
    override val highlightQuery: String by lazy {
        DartPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: DartPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Dart highlights.scm not found")
    }
}

private class DartServerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {

    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "Dart Analysis Server connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "dart",
                arguments = listOf("language-server", "--protocol=lsp"),
                workingDirectory = request.project.root,
                environment = mapOf("COSMIC_PROJECT_ROOT" to request.project.root.absolutePath)
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("Dart Analysis Server started for ${request.project.name}")
        }
    }

    private fun drainStderr(stderr: InputStream) {
        Thread {
            runCatching {
                stderr.bufferedReader().useLines { lines ->
                    lines.forEach(logger::debug)
                }
            }
        }.apply {
            name = "Dart-LSP-Stderr"
            isDaemon = true
            start()
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "Dart Analysis Server has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "Dart Analysis Server has not started" }.inputStream

    override val isClosed: Boolean
        get() = process?.isAlive != true

    @Synchronized
    override fun close() {
        val running = process ?: return
        process = null
        runCatching { running.outputStream.close() }
        runCatching { running.inputStream.close() }
        runCatching { running.errorStream.close() }
        if (running.isAlive) {
            val exited = runCatching {
                running.waitFor(
                    3,
                    java.util.concurrent.TimeUnit.SECONDS
                )
            }.getOrDefault(false)
            if (!exited && running.isAlive) {
                running.destroy()
                if (runCatching {
                        !running.waitFor(
                            2,
                            java.util.concurrent.TimeUnit.SECONDS
                        )
                    }.getOrDefault(true) && running.isAlive) {
                    running.destroyForcibly()
                }
            }
        }
    }
}

private val INSTALL_DART_COMMAND = """
    set -e
    if command -v dart >/dev/null 2>&1; then
        echo "Dart SDK already installed"
        exit 0
    fi
    pacman -Sy --needed --noconfirm dart
""".trimIndent()
