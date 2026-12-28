package org.cosmicide.plugins.gleam

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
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

class GleamPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.gleam",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.gleam.installToolchain",
            label = "Install Gleam",
            command = GLEAM_INSTALL_COMMAND,
            description = "Install the Gleam compiler and language server."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val gleamTreeSitterPointer = runCatching { GleamTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Gleam Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.gleam.treesitter",
            displayName = "Gleam Tree-sitter highlighting",
            languageId = "gleam",
            highlightQuery = GleamTreeSitterGrammarProvider.highlightQuery,
            languagePointer = gleamTreeSitterPointer,
            priority = 350,
            "gleam"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = GleamAnalyzerProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = GleamFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = GleamProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = GleamProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = GleamProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = GleamProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = GleamProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = GleamRunConfigurationProvider(context),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.gleam.settings",
            label = "Gleam",
            description = "Configure Gleam target runtime, language server, and formatter"
        ) {
            section("Compiler & Runtime") {
                add(
                    PluginSettingSpec.Choice(
                        key = "defaultTarget",
                        title = "Default target runtime",
                        summary = "Fallback target passed to Gleam check/build/run/test when gleam.toml omits target",
                        defaultValue = "erlang",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("erlang", "Erlang"),
                            PluginSettingSpec.ChoiceOption("javascript", "JavaScript")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "jsRuntime",
                        title = "JavaScript runtime",
                        summary = "Runtime passed via --runtime when running JavaScript-target Gleam projects",
                        defaultValue = "auto",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("auto", "Auto (Gleam default)"),
                            PluginSettingSpec.ChoiceOption("nodejs", "Node.js"),
                            PluginSettingSpec.ChoiceOption("deno", "Deno"),
                            PluginSettingSpec.ChoiceOption("bun", "Bun")
                        )
                    )
                )
            }
            section("Language Server & Formatting") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable gleam lsp",
                        summary = "Use gleam lsp for completions, diagnostics, and navigation",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable gleam lsp inlay hints",
                        summary = "Show inferred type annotations inline",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable gleam format",
                        summary = "Format Gleam files using gleam format",
                        defaultValue = true
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.gleam.statusBar",
            displayName = "Gleam Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!GleamProjectTypeProvider.supports(project.root)) {
                return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            }
            context.settings.observeString("defaultTarget", "erlang").map { defaultTarget ->
                val target = gleamTarget(project.root) ?: defaultTarget
                StatusBarItem(
                    id = "gleam.status",
                    text = "Gleam · $target",
                    icon = "code",
                    tooltip = "Click to run Gleam commands",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Gleam ($target)",
                                items = listOf(
                                    QuickPickItem("check", "gleam check", "Type-check project"),
                                    QuickPickItem("build", "gleam build", "Compile project"),
                                    QuickPickItem("run", "gleam run", "Build and run"),
                                    QuickPickItem("test", "gleam test", "Run tests"),
                                    QuickPickItem("format", "gleam format", "Format sources")
                                ),
                                placeholder = "Select a Gleam command…"
                            ) ?: return@launch
                            val args = when (picked.id) {
                                "check", "build", "test" -> listOf(picked.id) + gleamTargetArgs(context, project.root, includeRuntime = false)
                                "run" -> listOf("run") + gleamTargetArgs(context, project.root, includeRuntime = true)
                                else -> listOf(picked.id)
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "gleam",
                                arguments = args
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.gleam.ideCommands",
            displayName = "Gleam commands",
            description = "Command Palette actions for Gleam toolchain and project workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.gleam.cmd.installToolchain",
                    title = "Gleam: Install toolchain",
                    category = "Gleam",
                    description = "Install the Gleam compiler and language server"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Gleam",
                            workingDir,
                            "sh",
                            listOf("-c", GLEAM_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Gleam…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                gleamCommand(
                    context,
                    "check",
                    "Gleam: Check",
                    "Type-check the project",
                    listOf("check")
                ),
                gleamCommand(
                    context,
                    "build",
                    "Gleam: Build",
                    "Compile the project",
                    listOf("build")
                ),
                gleamCommand(
                    context,
                    "run",
                    "Gleam: Run",
                    "Compile and run the project",
                    listOf("run")
                ),
                gleamCommand(
                    context,
                    "dev",
                    "Gleam: Run dev module",
                    "Run the project's development module",
                    listOf("dev")
                ),
                gleamCommand(
                    context,
                    "test",
                    "Gleam: Test",
                    "Run the project tests",
                    listOf("test")
                ),
                gleamCommand(
                    context,
                    "format",
                    "Gleam: Format",
                    "Format all Gleam source files",
                    listOf("format")
                ),
                gleamCommand(
                    context,
                    "depsUpdate",
                    "Gleam: Update dependencies",
                    "Update dependencies to compatible versions",
                    listOf("update")
                ),
                gleamCommand(
                    context,
                    "clean",
                    "Gleam: Clean",
                    "Delete the project's build artifacts",
                    listOf("clean")
                )
            )
        }

        context.logger.info("Gleam language and gleam project support registered")
    }
}

private fun gleamCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    args: List<String>
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.gleam.cmd.$key",
    title = title,
    category = "Gleam",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && GleamProjectTypeProvider.supports(project.root)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val finalArgs = when (key) {
        "check", "build", "test" -> args + gleamTargetArgs(context, project.root, includeRuntime = false)
        "run", "dev" -> args + gleamTargetArgs(context, project.root, includeRuntime = true)
        else -> args
    }
    if (terminal?.openTerminal(title, project.root, "gleam", finalArgs) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private fun gleamTargetArgs(
    context: PluginContext,
    projectRoot: File,
    includeRuntime: Boolean
): List<String> = buildList {
    val target = gleamTarget(projectRoot)
        ?: context.settings.getString("defaultTarget", "erlang").trim()
    if (target == "erlang" || target == "javascript") {
        add("--target")
        add(target)
    }
    if (includeRuntime && target == "javascript") {
        val runtime = context.settings.getString("jsRuntime", "auto").trim()
        if (runtime in setOf("nodejs", "deno", "bun")) {
            add("--runtime")
            add(runtime)
        }
    }
}

private class GleamRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.gleam.runConfigurations"
    override val displayName = "Gleam run configurations"
    override val description = "Run configurations for Gleam projects"

    override fun supports(project: Project): Boolean =
        GleamProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        val targetArgs = gleamTargetArgs(context, project.root, includeRuntime = true)
        val suffix = if (targetArgs.isEmpty()) "" else " " + targetArgs.joinToString(" ")
        return listOf(
            RunConfiguration(
                id = "org.cosmicide.plugins.gleam.run.default",
                name = "Gleam Run",
                command = "gleam run$suffix",
                workingDirectory = project.root,
                description = "Compile and run the Gleam project"
            ),
            RunConfiguration(
                id = "org.cosmicide.plugins.gleam.run.dev",
                name = "Gleam Dev",
                command = "gleam dev$suffix",
                workingDirectory = project.root,
                description = "Run the project's development module"
            )
        )
    }
}

private class GleamAnalyzerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.gleam.lsp"
    override val displayName = "Gleam language support"
    override val description = "Gleam editing powered by gleam lsp"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean("enableLsp", true) &&
            request.extension.equals("gleam", ignoreCase = true)
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("gleam"),
            displayName = "gleam lsp",
            connectionFactory = {
                GleamAnalyzerConnection(processes, it, logger)
            },
            treeSitterHighlightQuery = GleamTreeSitterGrammarProvider.highlightQuery,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
    }
}

private fun gleamTarget(root: File): String? {
    val toml = root.resolve("gleam.toml")
    if (!toml.isFile) return null
    val text = runCatching { toml.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*target\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.getOrNull(1)
}

private class GleamFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.gleam.formatter"
    override val displayName = "gleam format"
    override val priority = 300

    @Volatile
    private var cachedGleamAvailable: Boolean? = null

    @Volatile
    private var gleamCheckedAtMs: Long = 0L

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
            request.file.extension.equals("gleam", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    private suspend fun isGleamAvailable(workDir: File): Boolean {
        val now = System.currentTimeMillis()
        cachedGleamAvailable?.let { cached ->
            if (now - gleamCheckedAtMs < 30_000L) return cached
        }
        return commands.isCommandAvailable("gleam", workDir).also { available ->
            cachedGleamAvailable = available
            gleamCheckedAtMs = System.currentTimeMillis()
        }
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!isGleamAvailable(workDir)) return EditorFormatterResult(request.text)
        return withContext(Dispatchers.IO) {
            val tempFile = context.storage.resolveCache("gleamfmt-${System.nanoTime()}.gleam")
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val res = commands.execute(
                    CommandRequest(
                        "gleam",
                        listOf("format", tempFile.absolutePath),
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

private class GleamProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.gleam.tasks"
    override val displayName = "Gleam Tasks"

    override fun supports(project: Project): Boolean =
        GleamProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val checkSuffix = gleamTargetArgs(context, project.root, includeRuntime = false)
            .let { if (it.isEmpty()) "" else " " + it.joinToString(" ") }
        val runSuffix = gleamTargetArgs(context, project.root, includeRuntime = true)
            .let { if (it.isEmpty()) "" else " " + it.joinToString(" ") }
        return listOf(
            ProjectTask(
                "$id.check",
                "gleam check",
                "gleam check$checkSuffix",
                "Type-check project",
                "Verification"
            ),
            ProjectTask(
                "$id.build",
                "gleam build",
                "gleam build$checkSuffix",
                "Compile Gleam project",
                "Build"
            ),
            ProjectTask(
                "$id.run",
                "gleam run",
                "gleam run$runSuffix",
                "Run Gleam application",
                "Run"
            ),
            ProjectTask(
                "$id.test",
                "gleam test",
                "gleam test$checkSuffix",
                "Run Gleam tests",
                "Verification"
            ),
            ProjectTask(
                "$id.format",
                "gleam format",
                "gleam format",
                "Format Gleam files",
                "Formatting"
            ),
            ProjectTask(
                "$id.docs",
                "gleam docs build",
                "gleam docs build",
                "Build HTML documentation",
                "Documentation"
            ),
            ProjectTask(
                "$id.clean",
                "gleam clean",
                "gleam clean",
                "Clean build artifacts",
                "Lifecycle"
            )
        )
    }
}

private class GleamProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.gleam.actions"
    override val displayName = "Gleam Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!GleamProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("update", "Gleam: Update dependencies", "Run gleam update"),
            ProjectAction("clean", "Gleam: Clean", "Run gleam clean")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val cmd = request.actionId
        require(cmd == "update" || cmd == "clean") { "Unsupported Gleam action: $cmd" }
        val res =
            commands.execute(CommandRequest("gleam", listOf(cmd), request.project.root)) { chunk ->
                reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
            }
        check(res.successful) { "gleam $cmd failed (${res.exitCode})" }
        return ProjectActionResult("gleam $cmd completed", refreshProject = true)
    }
}

private object GleamTreeSitterNative {
    private const val LIBRARY = "gleam_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object GleamTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.gleam.treesitter"
    override val displayName = "Gleam Tree-sitter highlighting"
    override val languageId = "gleam"
    override val fileExtensions = listOf("gleam")
    override val highlightQuery: String by lazy {
        GleamPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: GleamPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Gleam highlights.scm not found")
    }
}

private class GleamAnalyzerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "gleam lsp connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "gleam",
                arguments = listOf("lsp"),
                workingDirectory = request.project.root,
                environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("gleam lsp started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "gleam lsp has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "gleam lsp has not started" }.inputStream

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
                stderr.bufferedReader().useLines { lines ->
                    lines.forEach(logger::debug)
                }
            }.onFailure {
                logger.warn("gleam lsp stderr logger stopped", it)
            }
        }.apply {
            name = "Gleam-Analyzer-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object GleamProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.gleam.projectType"
    override val displayName = "Gleam projects"
    override val description = "Recognizes Gleam projects"
    override val languageName = "Gleam"
    override val fileExtension = "gleam"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("gleam.toml").isFile
    }
}

private class GleamProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.gleam.createProject"
    override val displayName = "New Gleam project"
    override val description = "Create a Gleam project"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello_gleam",
            required = true
        ),
        PluginFormField(
            id = "template",
            label = "The template to use",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "erlang",
            options = listOf(
                PluginFormOption("erlang", "Erlang"),
                PluginFormOption("javascript", "JavaScript")
            )
        ),
        PluginFormField(
            id = "skip_git",
            label = "Skip git initialization",
            type = PluginFormFieldType.BOOLEAN,
            defaultValue = "false"
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[a-z][a-z0-9_]*"))) {
            "Project name must start with a lowercase letter and contain only lowercase letters, numbers, and underscores"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val template = request.values["template"].orEmpty().ifBlank { "erlang" }
        require(template == "erlang" || template == "javascript") {
            "Unsupported Gleam project template"
        }
        val skipGit = request.values["skip_git"].toBoolean()

        reporter.report(OperationUpdate("Creating Gleam project…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "gleam",
                arguments = buildList {
                    add("new")
                    add("--name")
                    add(name)
                    add("--template")
                    add(template)
                    if (skipGit) add("--skip-git")
                    add(root.absolutePath)
                },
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
            error(result.output.lineSequence().lastOrNull { it.isNotBlank() }
                ?: "Gleam new failed with exit code ${result.exitCode}")
        }

        return ProjectCreationResult(
            project = GleamProjectTypeProvider.project(root),
            message = "Gleam project created successfully"
        )
    }
}

private class GleamProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.gleam.commands"
    override val displayName = "Gleam commands"
    override val description = "Build, run, maintain, document, and publish Gleam projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!GleamProjectTypeProvider.supports(project.root)) return emptyList()
        val checkSuffix = gleamTargetArgs(context, project.root, includeRuntime = false)
            .let { if (it.isEmpty()) "" else " " + it.joinToString(" ") }
        val runSuffix = gleamTargetArgs(context, project.root, includeRuntime = true)
            .let { if (it.isEmpty()) "" else " " + it.joinToString(" ") }

        return listOf(
            command(
                name = "check",
                command = "gleam check$checkSuffix",
                description = "Type-check the project",
                kind = ProjectCommandKind.BUILD
            ),
            command(
                name = "build",
                command = "gleam build$checkSuffix",
                description = "Compile the project",
                kind = ProjectCommandKind.BUILD
            ),
            command(
                name = "run",
                command = "gleam run$runSuffix",
                description = "Compile and run the project",
                kind = ProjectCommandKind.RUN
            ),
            command(
                name = "dev",
                command = "gleam dev$runSuffix",
                description = "Run the project's development module"
            ),
            command(
                name = "test",
                command = "gleam test$checkSuffix",
                description = "Run the project tests"
            ),
            command(
                name = "format",
                description = "Format all Gleam source files"
            ),
            ProjectCommand(
                id = "$id.dependencies",
                label = "Dependencies",
                children = listOf(
                    command(
                        name = "deps.update",
                        command = "gleam update",
                        label = "Update",
                        description = "Update dependencies to compatible versions"
                    ),
                    command(
                        name = "deps.outdated",
                        command = "gleam deps outdated",
                        label = "Show outdated",
                        description = "List dependencies with newer versions"
                    ),
                    command(
                        name = "deps.list",
                        command = "gleam deps list",
                        label = "List",
                        description = "List dependency names and versions"
                    ),
                    command(
                        name = "deps.tree",
                        command = "gleam deps tree",
                        label = "Show tree",
                        description = "Display the dependency tree"
                    )
                )
            ),
            ProjectCommand(
                id = "$id.docs",
                label = "Documentation",
                children = listOf(
                    command(
                        name = "docs.build",
                        command = "gleam docs build",
                        label = "Build",
                        description = "Build the package documentation"
                    ),
                    command(
                        name = "docs.publish",
                        command = "gleam docs publish",
                        label = "Publish",
                        description = "Publish documentation to HexDocs"
                    )
                )
            ),
            ProjectCommand(
                id = "$id.export",
                label = "Export",
                children = listOf(
                    exportCommand(
                        name = "escript",
                        label = "Escript",
                        description = "Build a single-file Erlang executable"
                    ),
                    exportCommand(
                        name = "erlang-shipment",
                        label = "Erlang shipment",
                        description = "Build a deployable Erlang shipment"
                    ),
                    exportCommand(
                        name = "hex-tarball",
                        label = "Hex tarball",
                        description = "Build the package's Hex tarball"
                    ),
                    exportCommand(
                        name = "javascript-prelude",
                        label = "JavaScript prelude",
                        description = "Print the JavaScript prelude module"
                    ),
                    exportCommand(
                        name = "typescript-prelude",
                        label = "TypeScript prelude",
                        description = "Print the TypeScript prelude module"
                    )
                )
            ),
            ProjectCommand(
                id = "$id.maintenance",
                label = "Maintenance",
                children = listOf(
                    command(
                        name = "clean",
                        description = "Delete the project's build artifacts"
                    ),
                    command(
                        name = "fix",
                        description = "Apply automatic source and configuration fixes"
                    )
                )
            ),
            ProjectCommand(
                id = "$id.package",
                label = "Package",
                children = listOf(
                    command(
                        name = "publish",
                        description = "Publish the package to Hex"
                    ),
                )
            )
        )
    }

    private fun command(
        name: String,
        command: String = "gleam $name",
        label: String = "Gleam $name",
        description: String,
        kind: ProjectCommandKind = ProjectCommandKind.OTHER
    ) = ProjectCommand(
        id = "$id.$name",
        label = label,
        command = command,
        description = description,
        kind = kind
    )

    private fun exportCommand(
        name: String,
        label: String,
        description: String
    ) = command(
        name = "export.$name",
        command = "gleam export $name",
        label = label,
        description = description
    )
}

private val GLEAM_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm gcc erlang gleam
""".trimIndent()
