package org.cosmicide.plugins.go

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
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
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugin.api.launch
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

class GoPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.go",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.go.installToolchain",
            label = "Install Go and gopls",
            command = GO_INSTALL_COMMAND,
            description = "Install the Go compiler, toolchain, and gopls language server."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val goTreeSitterPointer = runCatching { GoTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Go Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.go.treesitter",
            displayName = "Go Tree-sitter highlighting",
            languageId = "go",
            highlightQuery = GoTreeSitterGrammarProvider.highlightQuery,
            languagePointer = goTreeSitterPointer,
            priority = 350,
            "go"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = GoplsProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = GoFmtFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = GoEditorActionProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = GoProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = GoProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = GoProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = GoProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = GoProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = GoRunConfigurationProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.go.settings",
            label = "Go & gopls",
            description = "Configure gopls staticcheck, gofumpt formatting, inlay hints, and test verbosity"
        ) {
            section("gopls") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable gopls language server",
                        summary = "Provide diagnostics, completion, and refactoring via gopls",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "staticcheck",
                        title = "Enable staticcheck analysis",
                        summary = "Run staticcheck lint rules inside gopls",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable Go formatting",
                        summary = "Format Go files using gofumpt or gofmt",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "gofumpt",
                        title = "Use stricter gofumpt formatting",
                        summary = "Format with gofumpt rules when available (falls back to gofmt)",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Parameter & type inlay hints",
                        summary = "Display inline parameter and constant hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "testVerbose",
                        title = "Verbose go test (-v)",
                        summary = "Pass -v to Go test commands",
                        defaultValue = true
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.go.statusBar",
            displayName = "Go Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!GoProjectTypeProvider.supports(project.root)) return@registerStatusBarItem flowOf(
                null
            )
            val moduleName = goModuleName(project.root) ?: project.name
            flowOf(
                StatusBarItem(
                    id = "go.status",
                    text = "Go · $moduleName",
                    icon = "code",
                    tooltip = "Click to run Go commands",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Go ($moduleName)",
                                items = listOf(
                                    QuickPickItem("build", "go build ./...", "Build all packages"),
                                    QuickPickItem("test", "go test ./...", "Run all tests"),
                                    QuickPickItem("vet", "go vet ./...", "Run go vet"),
                                    QuickPickItem(
                                        "tidy",
                                        "go mod tidy",
                                        "Synchronize go.mod and go.sum"
                                    )
                                ),
                                placeholder = "Select a Go command…"
                            ) ?: return@launch
                            val args = when (picked.id) {
                                "build" -> listOf("build", "./...")
                                "test" -> if (context.settings.getBoolean(
                                        "testVerbose",
                                        true
                                    )
                                ) listOf("test", "-v", "./...") else listOf("test", "./...")

                                "vet" -> listOf("vet", "./...")
                                "tidy" -> listOf("mod", "tidy")
                                else -> return@launch
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "go",
                                arguments = args
                            )
                        }
                    }
                )
            )
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.go.ideCommands",
            displayName = "Go commands",
            description = "Command Palette actions for Go toolchain and module workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.go.cmd.installToolchain",
                    title = "Go: Install Go and gopls",
                    category = "Go",
                    description = "Install the Go compiler, toolchain, and gopls language server"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Go & gopls",
                            workingDir,
                            "sh",
                            listOf("-c", GO_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Go and gopls…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                goCommand(
                    context,
                    "build",
                    "Go: Build",
                    "Build all packages in the project",
                    listOf("build", "./...")
                ),
                goCommand(
                    context = context,
                    key = "run",
                    title = "Go: Run",
                    description = "Compile and run the root package",
                    args = listOf("run", "."),
                    extraCheck = { it.root.resolve("go.mod").isFile && it.root.resolve("main.go").isFile }
                ),
                goCommand(
                    context,
                    "test",
                    "Go: Test",
                    "Test all packages",
                    listOf("test", "./...")
                ),
                goCommand(
                    context,
                    "fmt",
                    "Go: Format",
                    "Format all packages",
                    listOf("fmt", "./...")
                ),
                goCommand(
                    context,
                    "vet",
                    "Go: Vet",
                    "Report likely mistakes in all packages",
                    listOf("vet", "./...")
                ),
                goCommand(
                    context = context,
                    key = "modTidy",
                    title = "Go: Mod tidy",
                    description = "Synchronize go.mod and go.sum with source imports",
                    args = listOf("mod", "tidy"),
                    extraCheck = { it.root.resolve("go.mod").isFile }
                ),
                goCommand(
                    context = context,
                    key = "workSync",
                    title = "Go: Workspace sync",
                    description = "Synchronize workspace module dependencies",
                    args = listOf("work", "sync"),
                    extraCheck = { it.root.resolve("go.work").isFile }
                )
            )
        }

        context.logger.info("Go language, module, and workspace support registered")
    }
}

private fun goCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    args: List<String>,
    extraCheck: (Project) -> Boolean = { it.root.resolve("go.mod").isFile }
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.go.cmd.$key",
    title = title,
    category = "Go",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && GoProjectTypeProvider.supports(project.root) && extraCheck(project)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    if (terminal?.openTerminal(title, project.root, "go", args) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private object GoRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.go.runConfigurations"
    override val displayName = "Go run configurations"
    override val description = "Run configurations for Go applications"

    override fun supports(project: Project): Boolean = GoProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!project.root.resolve("go.mod").isFile || !project.root.resolve("main.go").isFile) {
            return emptyList()
        }
        return listOf(
            RunConfiguration(
                id = "org.cosmicide.plugins.go.run.main",
                name = "Go Run",
                command = "go run .",
                workingDirectory = project.root,
                description = "Compile and run the root package"
            )
        )
    }
}

private class GoplsProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.go.lsp"
    override val displayName = "Go language support"
    override val description = "Go editing powered by gopls"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        context.settings.getBoolean("enableLsp", true) &&
                request.extension.equals("go", ignoreCase = true)

    override fun createDefinition(request: LspServerRequest): LspServerDefinition =
        LspServerDefinition(
            id = id,
            fileExtensions = setOf("go"),
            displayName = "gopls",
            connectionFactory = { GoplsConnection(processes, it, logger) },
            treeSitterHighlightQuery = GoTreeSitterGrammarProvider.highlightQuery,
            initializationOptions = mapOf(
                "staticcheck" to context.settings.getBoolean("staticcheck", true),
                "gofumpt" to context.settings.getBoolean("gofumpt", false)
            ),
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
}

private class GoFmtFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.go.formatter"
    override val displayName = "gofmt / gofumpt"
    override val description = "Formats Go files with gofumpt or gofmt"
    override val priority = 300

    private val availabilityCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
                request.file.extension.equals("go", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        if (!context.settings.getBoolean("enableFormatter", true)) {
            return EditorFormatterResult(request.text)
        }
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        val preferGofumpt = context.settings.getBoolean("gofumpt", false)
        val formatterTool = when {
            preferGofumpt && isAvailable("gofumpt", workDir) -> "gofumpt"
            isAvailable("gofmt", workDir) -> "gofmt"
            else -> return EditorFormatterResult(request.text)
        }
        val tempFile = context.storage.resolveCache("gofmt-${System.nanoTime()}.go")
        return withContext(Dispatchers.IO) {
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val res = commands.execute(
                    CommandRequest(formatterTool, listOf("-w", tempFile.absolutePath), workDir)
                )
                if (res.successful) EditorFormatterResult(tempFile.readText()) else EditorFormatterResult(
                    request.text
                )
            } finally {
                runCatching { tempFile.delete() }
            }
        }
    }

    private suspend fun isAvailable(tool: String, workDir: File): Boolean {
        val dirKey = runCatching { workDir.canonicalFile.path }.getOrDefault(workDir.absolutePath)
        val cacheKey = "$tool:$dirKey"
        val now = System.currentTimeMillis()
        availabilityCache[cacheKey]?.takeIf { now - it.first < 30_000L }?.let { return it.second }
        return commands.isCommandAvailable(tool, workDir).also {
            availabilityCache[cacheKey] = now to it
        }
    }
}

private fun goModuleName(root: File): String? {
    val goMod = root.resolve("go.mod")
    if (!goMod.isFile) return null
    return runCatching {
        goMod.bufferedReader().useLines { lines ->
            lines.firstOrNull { it.trim().startsWith("module ") }
                ?.trim()?.removePrefix("module ")?.trim()
        }
    }.getOrNull()
}

private class GoEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.go.editorActions"
    override val displayName = "Go Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !file.extension.equals("go", ignoreCase = true)) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.runPackage",
                label = if (file.name.endsWith("_test.go")) "Run Go Tests" else "Run Go File",
                description = "Execute current Go file or tests",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                val rel = file.relativeToOrNull(ctx.project.root)?.path ?: file.name
                val args = if (file.name.endsWith("_test.go")) {
                    val pkgDir =
                        file.parentFile?.relativeToOrNull(ctx.project.root)?.path?.let { "./$it" }
                            ?: "."
                    listOf("test", "-v", pkgDir)
                } else {
                    listOf("run", rel)
                }
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "Go: ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "go",
                    arguments = args
                )
            }
        )
    }
}

private class GoProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.go.tasks"
    override val displayName = "Go Tasks"

    override fun supports(project: Project): Boolean = GoProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = buildList {
        val hasGoWork = project.root.resolve("go.work").isFile
        val testCmd = if (context.settings.getBoolean("testVerbose", true)) "go test -v ./..." else "go test ./..."
        add(
            ProjectTask(
                "$id.build",
                "go build ./...",
                "go build ./...",
                "Build all packages",
                "Build"
            )
        )
        if (project.root.resolve("main.go").isFile) {
            add(ProjectTask("$id.run", "go run .", "go run .", "Run root package", "Run"))
        }
        add(
            ProjectTask(
                "$id.test",
                "go test ./...",
                testCmd,
                "Run all tests",
                "Verification"
            )
        )
        add(
            ProjectTask(
                "$id.testRace",
                "go test -race ./...",
                "go test -race ./...",
                "Run tests with race detector",
                "Verification"
            )
        )
        add(ProjectTask("$id.vet", "go vet ./...", "go vet ./...", "Static checks", "Verification"))
        add(
            ProjectTask(
                "$id.fmt",
                "go fmt ./...",
                "go fmt ./...",
                "Format all Go files",
                "Formatting"
            )
        )
        if (hasGoWork) {
            add(ProjectTask("$id.workSync", "go work sync", "go work sync", "Sync go.work workspace", "Dependencies"))
        }
        if (project.root.resolve("go.mod").isFile) {
            add(ProjectTask("$id.modTidy", "go mod tidy", "go mod tidy", "Tidy go.mod", "Dependencies"))
        }
    }
}

private class GoProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.go.actions"
    override val displayName = "Go Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!GoProjectTypeProvider.supports(project.root)) return emptyList()
        return buildList {
            if (project.root.resolve("go.work").isFile) {
                add(ProjectAction("workSync", "Go: Work sync", "Synchronize go.work workspace"))
            }
            if (project.root.resolve("go.mod").isFile) {
                add(ProjectAction("tidy", "Go: Mod tidy", "Synchronize go.mod and go.sum"))
            }
            add(ProjectAction("clean", "Go: Clean", "Remove Go object files"))
        }
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val args = when (request.actionId) {
            "workSync" -> listOf("work", "sync")
            "tidy" -> listOf("mod", "tidy")
            "clean" -> listOf("clean")
            else -> error("Unsupported Go action: ${request.actionId}")
        }
        reporter.report(OperationUpdate("Running go ${args.joinToString(" ")}…\n"))
        val res = commands.execute(CommandRequest("go", args, request.project.root)) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(res.successful) { "go ${args.joinToString(" ")} failed (${res.exitCode})" }
        return ProjectActionResult("Go ${request.actionId} completed", refreshProject = true)
    }
}

private class GoplsConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "gopls connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "gopls",
                arguments = listOf("serve"),
                workingDirectory = request.project.root,
                environment = mapOf("COSMIC_PROJECT_ROOT" to request.project.root.absolutePath)
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("gopls started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "gopls has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "gopls has not started" }.inputStream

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

    private fun drainStderr(stderr: InputStream) {
        Thread {
            runCatching {
                stderr.bufferedReader().useLines { lines -> lines.forEach(logger::debug) }
            }.onFailure { logger.warn("gopls stderr logger stopped", it) }
        }.apply {
            name = "Gopls-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object GoTreeSitterNative {
    private const val LIBRARY = "go_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object GoTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.go.treesitter"
    override val displayName = "Go Tree-sitter highlighting"
    override val languageId = "go"
    override val fileExtensions = listOf("go")
    override val highlightQuery: String by lazy {
        GoPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: GoPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Go highlights.scm not found")
    }
}

private object GoProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.go.projectType"
    override val displayName = "Go projects"
    override val description = "Recognizes Go modules and workspaces"
    override val languageName = "Go"
    override val fileExtension = "go"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("go.mod").isFile ||
            projectRoot.resolve("go.work").isFile
    }
}

private class GoProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.go.createProject"
    override val displayName = "New Go project"
    override val description = "Create a Go module"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project directory",
            placeholder = "hello-go",
            required = true
        ),
        PluginFormField(
            id = "module",
            label = "Module path",
            description = "Usually the repository location, such as example.com/hello.",
            placeholder = "example.com/hello",
            required = true
        ),
        PluginFormField(
            id = "kind",
            label = "Project kind",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "application",
            options = listOf(
                PluginFormOption("application", "Application"),
                PluginFormOption("library", "Library")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) {
            "Project directory may contain letters, numbers, dots, underscores, and hyphens"
        }

        val modulePath = request.values["module"].orEmpty().trim()
        require(
            modulePath.isNotEmpty() &&
                modulePath.none(Char::isWhitespace) &&
                !modulePath.startsWith("-")
        ) {
            "Module path must not be blank, contain whitespace, or start with '-'"
        }

        val kind = request.values["kind"].orEmpty().ifBlank { "application" }
        require(kind == "application" || kind == "library") {
            "Unsupported Go project kind"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project directory" }
        require(!root.exists()) { "A project with this name already exists" }
        require(root.mkdirs()) { "Could not create the project directory" }

        val result = try {
            reporter.report(OperationUpdate("Initializing Go module…\n"))
            commands.execute(
                CommandRequest(
                    command = "go",
                    arguments = listOf("mod", "init", modulePath),
                    workingDirectory = root
                )
            ) { output ->
                reporter.report(
                    OperationUpdate(
                        message = output,
                        kind = OperationMessageKind.OUTPUT
                    )
                )
            }
        } catch (error: Throwable) {
            root.deleteRecursively()
            throw error
        }

        if (!result.successful) {
            root.deleteRecursively()
            error(
                result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "go mod init failed with exit code ${result.exitCode}"
            )
        }

        try {
            if (kind == "application") {
                root.resolve("main.go").writeText(GO_APPLICATION_TEMPLATE)
            } else {
                root.resolve("${name.toGoPackageName()}.go").writeText(
                    GO_LIBRARY_TEMPLATE.replace("{{PACKAGE}}", name.toGoPackageName())
                )
            }
        } catch (error: Throwable) {
            root.deleteRecursively()
            throw error
        }

        return ProjectCreationResult(
            project = GoProjectTypeProvider.project(root),
            message = "Go project created successfully"
        )
    }
}

private class GoProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.go.commands"
    override val displayName = "Go commands"
    override val description = "Build, run, test, format, and maintain Go projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!GoProjectTypeProvider.supports(project.root)) return emptyList()
        val hasGoWork = project.root.resolve("go.work").isFile
        val hasGoMod = project.root.resolve("go.mod").isFile
        val testCmd = if (context.settings.getBoolean("testVerbose", true)) "go test -v ./..." else "go test ./..."

        return buildList {
            if (hasGoWork) {
                add(
                    command(
                        name = "work.sync",
                        command = "go work sync",
                        label = "Go workspace sync",
                        description = "Synchronize workspace module dependencies",
                        kind = ProjectCommandKind.SYNC
                    )
                )
            }
            add(
                command(
                    name = "build",
                    command = "go build ./...",
                    description = "Build all packages in the project",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (project.root.resolve("main.go").isFile) {
                add(
                    command(
                        name = "run",
                        command = "go run .",
                        description = "Compile and run the root package",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }
            add(
                command(
                    name = "test",
                    command = testCmd,
                    description = "Test all packages"
                )
            )
            add(
                command(
                    name = "format",
                    command = "go fmt ./...",
                    description = "Format all packages"
                )
            )
            add(
                command(
                    name = "vet",
                    command = "go vet ./...",
                    description = "Report likely mistakes in all packages",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (hasGoMod) {
                add(
                    ProjectCommand(
                        id = "$id.modules",
                        label = "Modules",
                        children = listOf(
                            command(
                                name = "mod.download",
                                command = "go mod download",
                                label = "Download dependencies",
                                description = "Download modules to the local cache",
                                kind = ProjectCommandKind.SYNC
                            ),
                            command(
                                name = "mod.tidy",
                                command = "go mod tidy",
                                label = "Tidy",
                                description = "Synchronize go.mod and go.sum with source imports"
                            ),
                            command(
                                name = "mod.verify",
                                command = "go mod verify",
                                label = "Verify",
                                description = "Verify cached module content"
                            ),
                            command(
                                name = "mod.graph",
                                command = "go mod graph",
                                label = "Show graph",
                                description = "Print the module dependency graph"
                            ),
                            command(
                                name = "mod.vendor",
                                command = "go mod vendor",
                                label = "Vendor",
                                description = "Create a vendor directory for dependencies"
                            )
                        )
                    )
                )
            }
            add(
                ProjectCommand(
                    id = "$id.testing",
                    label = "Testing",
                    children = listOf(
                        command(
                            name = "test.race",
                            command = "go test -race ./...",
                            label = "Test with race detector",
                            description = "Run tests with data-race detection"
                        ),
                        command(
                            name = "test.cover",
                            command = "go test -cover ./...",
                            label = "Test with coverage",
                            description = "Run tests and report statement coverage"
                        ),
                        command(
                            name = "test.bench",
                            command = "go test -bench=. ./...",
                            label = "Run benchmarks",
                            description = "Run all package benchmarks"
                        )
                    )
                )
            )
            add(
                ProjectCommand(
                    id = "$id.maintenance",
                    label = "Maintenance",
                    children = listOf(
                        command(
                            name = "generate",
                            command = "go generate ./...",
                            description = "Run source-code generators"
                        ),
                        command(
                            name = "install",
                            command = "go install ./...",
                            description = "Compile and install project packages"
                        ),
                        command(
                            name = "clean",
                            command = "go clean",
                            description = "Remove build artifacts"
                        ),
                        command(
                            name = "clean.cache",
                            command = "go clean -cache",
                            label = "Clean build cache",
                            description = "Remove all entries from the Go build cache"
                        ),
                        command(
                            name = "clean.testcache",
                            command = "go clean -testcache",
                            label = "Clean test cache",
                            description = "Expire all results in the Go test cache"
                        )
                    )
                )
            )
        }
    }

    private fun command(
        name: String,
        command: String,
        description: String,
        label: String = "Go $name",
        kind: ProjectCommandKind = ProjectCommandKind.OTHER
    ) = ProjectCommand(
        id = "$id.$name",
        label = label,
        command = command,
        description = description,
        kind = kind
    )
}

private fun String.toGoPackageName(): String {
    val normalized = lowercase()
        .map { character ->
            if (character.isLetterOrDigit() || character == '_') character else '_'
        }
        .joinToString("")
        .trim('_')
    return normalized.takeIf { it.firstOrNull()?.isLetter() == true } ?: "project"
}

private val GO_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm go gopls
""".trimIndent()
private val GO_APPLICATION_TEMPLATE = """
    package main

    import "fmt"

    func main() {
    	fmt.Println("Hello, Go!")
    }
""".trimIndent() + "\n"
private val GO_LIBRARY_TEMPLATE = """
    package {{PACKAGE}}
""".trimIndent() + "\n"
