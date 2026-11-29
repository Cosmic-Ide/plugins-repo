package org.cosmicide.plugins.zig

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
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
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugin.api.events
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

class ZigPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.zig",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.zig.installToolchain",
            label = "Install Zig, ZLS and LLDB",
            command = ZIG_INSTALL_COMMAND,
            description = "Install the Zig compiler, ZLS language server, and LLDB debugger."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processes = context.services.require(IdeServices.TOOL_PROCESS)
        context.register(
            point = EditorExtensionPoints.TREE_SITTER_PROVIDER,
            extension = ZigTreeSitterGrammarProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = ZlsProvider(processes, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = ZigFmtFormatterProvider(commands, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = ZigEditorActionProvider(context),
            priority = 350
        )
        val zigDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.zig.dap",
            "displayName" to "Zig Debugger (lldb-dap)",
            "adapterType" to "zig",
            "priority" to 350,
            "fileExtensions" to setOf("zig"),
            "defaultProgram" to "\${workspaceFolder}/zig-out/bin/\${workspaceFolderBasename}",
            "stopOnEntry" to true,
            "commandResolver" to { project: Project, _: File? ->
                CommandRequest(
                    command = "lldb-dap",
                    workingDirectory = project.root
                )
            }
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = zigDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", zigDapDescriptor)
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = ZigProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = ZigProjectCreationProvider(commands),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = ZigProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = ZigRunConfigurationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = ZigProjectTaskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = ZigProjectActionProvider(commands),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.zig.settings",
            label = "Zig & ZLS",
            description = "Configure Zig build optimization mode and ZLS hints"
        ) {
            section("Zig Build") {
                add(
                    PluginSettingSpec.Choice(
                        key = "optimizeMode",
                        title = "Default optimize mode",
                        summary = "Optimization mode used for zig build tasks",
                        defaultValue = "Debug",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("Debug", "Debug"),
                            PluginSettingSpec.ChoiceOption("ReleaseSafe", "ReleaseSafe"),
                            PluginSettingSpec.ChoiceOption("ReleaseFast", "ReleaseFast"),
                            PluginSettingSpec.ChoiceOption("ReleaseSmall", "ReleaseSmall")
                        )
                    )
                )
            }
            section("ZLS") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable ZLS inlay hints",
                        summary = "Show parameter and type hints in Zig files",
                        defaultValue = true
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.zig.statusBar",
            displayName = "Zig Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!ZigProjectTypeProvider.supports(project.root)) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(
                null
            )
            context.settings.observeString("optimizeMode", "Debug").map { opt ->
                StatusBarItem(
                    id = "zig.status",
                    text = "Zig · $opt",
                    icon = "code",
                    tooltip = "Click to run Zig build steps",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Zig ($opt)",
                                items = listOf(
                                    QuickPickItem(
                                        "build",
                                        "zig build -Doptimize=$opt",
                                        "Build project"
                                    ),
                                    QuickPickItem(
                                        "run",
                                        "zig build run -Doptimize=$opt",
                                        "Build and run"
                                    ),
                                    QuickPickItem("test", "zig build test", "Run tests"),
                                    QuickPickItem("fmt", "zig fmt .", "Format Zig sources")
                                ),
                                placeholder = "Select a Zig command…"
                            ) ?: return@launch
                            val args = when (picked.id) {
                                "build" -> listOf("build", "-Doptimize=$opt")
                                "run" -> listOf("build", "run", "-Doptimize=$opt")
                                "test" -> listOf("build", "test")
                                "fmt" -> listOf("fmt", ".")
                                else -> return@launch
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "zig",
                                arguments = args
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.zig.ideCommands",
            displayName = "Zig commands",
            description = "Command Palette actions for Zig toolchain and build.zig workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.zig.cmd.installToolchain",
                    title = "Zig: Install Zig, ZLS and LLDB",
                    category = "Zig",
                    description = "Install the Zig compiler, ZLS language server, and LLDB debugger"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Zig & ZLS",
                            workingDir,
                            "sh",
                            listOf("-c", ZIG_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Zig, ZLS and LLDB…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                zigCommand(
                    context,
                    "build",
                    "Zig: Build",
                    "Build the Zig project",
                    "zig",
                    listOf("build")
                ),
                zigCommand(
                    context,
                    "run",
                    "Zig: Run",
                    "Build and run the Zig project",
                    "zig",
                    listOf("build", "run")
                ),
                zigCommand(
                    context,
                    "test",
                    "Zig: Test",
                    "Run Zig project tests",
                    "zig",
                    listOf("build", "test")
                ),
                zigCommand(
                    context,
                    "clean",
                    "Zig: Clean",
                    "Remove Zig build outputs",
                    "rm",
                    listOf("-rf", "zig-cache", ".zig-cache", "zig-out")
                )
            )
        }
        context.logger.info("Zig language, project, and DAP debugger support registered")
    }
}

private fun zigCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    executable: String,
    args: List<String>
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.zig.cmd.$key",
    title = title,
    category = "Zig",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && ZigProjectTypeProvider.supports(project.root)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    if (terminal?.openTerminal(title, project.root, executable, args) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private object ZigRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.zig.runConfigurations"
    override val displayName = "Zig run configurations"
    override val description = "Run configurations for Zig build.zig projects"

    override fun supports(project: Project): Boolean = ZigProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        return listOf(
            RunConfiguration(
                id = "org.cosmicide.plugins.zig.run.default",
                name = "Zig Build Run",
                command = "zig build run",
                workingDirectory = project.root,
                description = "Build and run the Zig project",
                supportsDebug = true
            )
        )
    }
}

private class ZigProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.zig.createProject"
    override val displayName = "New Zig project"
    override val description = "Create a Zig executable project"
    override val actionLabel = "Create"
    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello-zig",
            required = true
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(PROJECT_NAME_REGEX)) {
            "Project name may contain letters, numbers, underscores, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        reporter.report(OperationUpdate("Creating Zig project…\n"))
        try {
            check(root.mkdirs()) { "Could not create the project directory" }
            val result = commands.execute(
                CommandRequest(
                    command = "zig",
                    arguments = listOf("init"),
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
            if (!result.successful) {
                error(
                    result.output.lineSequence().lastOrNull(String::isNotBlank)
                        ?: "zig init failed with exit code ${result.exitCode}"
                )
            }
        } catch (failure: Throwable) {
            if (root.exists()) root.deleteRecursively()
            throw failure
        }

        return ProjectCreationResult(
            project = ZigProjectTypeProvider.project(root),
            message = "Zig project created successfully"
        )
    }
}

private class ZlsProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.zig.lsp"
    override val displayName = "Zig language support"
    override val description = "Zig editing powered by ZLS"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        request.extension.lowercase() in setOf("zig", "zon")

    override fun createDefinition(request: LspServerRequest): LspServerDefinition =
        LspServerDefinition(
            id = id,
            fileExtensions = setOf("zig", "zon"),
            displayName = "ZLS",
            connectionFactory = { ZlsConnection(processes, it, logger) },
            treeSitterHighlightQuery = ZigTreeSitterGrammarProvider.highlightQuery,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
}

private class ZigFmtFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.zig.formatter"
    override val displayName = "zig fmt"
    override val description = "Formats Zig files using zig fmt"
    override val priority = 300

    override fun supports(request: EditorFormatterRequest): Boolean =
        request.file.extension.lowercase() in setOf("zig", "zon")

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!commands.isCommandAvailable("zig", workDir)) return EditorFormatterResult(request.text)
        val tempFile =
            context.storage.resolveCache("zigfmt-${System.nanoTime()}.${request.file.extension}")
        return try {
            tempFile.parentFile?.mkdirs()
            tempFile.writeText(request.text)
            val res = commands.execute(
                CommandRequest("zig", listOf("fmt", tempFile.absolutePath), workDir)
            )
            if (res.successful) EditorFormatterResult(tempFile.readText()) else EditorFormatterResult(
                request.text
            )
        } finally {
            runCatching { tempFile.delete() }
        }
    }
}

private class ZigEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.zig.editorActions"
    override val displayName = "Zig Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !file.extension.equals("zig", ignoreCase = true)) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.testFile",
                label = "Test ${file.name} (zig test)",
                description = "Run inline tests in ${file.name}",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                val rel = file.relativeToOrNull(ctx.project.root)?.path ?: file.name
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "zig test ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "zig",
                    arguments = listOf("test", rel)
                )
            }
        )
    }
}

private object ZigProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.zig.tasks"
    override val displayName = "Zig Build Steps"

    override fun supports(project: Project): Boolean = ZigProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val buildZig = runCatching { project.root.resolve("build.zig").readText() }.getOrDefault("")
        val steps = Regex("""b\.step\(\s*"([^"]+)"\s*,\s*"([^"]*)"""")
            .findAll(buildZig)
            .map { it.groupValues[1] to it.groupValues[2] }
            .distinctBy { it.first }
            .toList()

        return buildList {
            add(ProjectTask("$id.build", "zig build", "zig build", "Build default target", "Build"))
            steps.forEach { (step, desc) ->
                add(
                    ProjectTask(
                        "$id.step.$step",
                        "zig build $step",
                        "zig build $step",
                        desc,
                        "Steps"
                    )
                )
            }
            add(
                ProjectTask(
                    "$id.fmt",
                    "zig fmt .",
                    "zig fmt .",
                    "Format all Zig files",
                    "Formatting"
                )
            )
        }
    }
}

private class ZigProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.zig.actions"
    override val displayName = "Zig Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!ZigProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("fmt", "Zig: Format all files", "Run zig fmt ."),
            ProjectAction("clean", "Zig: Clean cache", "Delete .zig-cache and zig-out")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        return when (request.actionId) {
            "fmt" -> {
                val res = commands.execute(
                    CommandRequest(
                        "zig",
                        listOf("fmt", "."),
                        request.project.root
                    )
                )
                check(res.successful) { "zig fmt failed (${res.exitCode})" }
                ProjectActionResult("Formatted Zig sources")
            }

            "clean" -> {
                listOf("zig-cache", ".zig-cache", "zig-out").forEach {
                    request.project.root.resolve(it).deleteRecursively()
                }
                ProjectActionResult("Cleaned Zig build cache", refreshProject = true)
            }

            else -> error("Unsupported Zig action: ${request.actionId}")
        }
    }
}

private object ZigTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.zig.treesitter"
    override val displayName = "Zig Tree-sitter highlighting"
    override val languageId = "zig"
    override val fileExtensions = listOf("zig", "zon")
    override val highlightQuery: String by lazy {
        ZigPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: ZigPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Zig highlights.scm not found")
    }
}

private class ZlsConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "ZLS connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "zls",
                workingDirectory = request.project.root,
                environment = mapOf("COSMIC_PROJECT_ROOT" to request.project.root.absolutePath)
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("ZLS started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "ZLS has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "ZLS has not started" }.inputStream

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
            }.onFailure { logger.warn("ZLS stderr logger stopped", it) }
        }.apply {
            name = "ZLS-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object ZigProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.zig.projectType"
    override val displayName = "Zig projects"
    override val description = "Recognizes projects containing build.zig"
    override val languageName = "Zig"
    override val fileExtension = "zig"

    override fun supports(projectRoot: File): Boolean =
        projectRoot.resolve("build.zig").isFile
}

private object ZigProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.zig.commands"
    override val displayName = "Zig commands"
    override val description = "Build, run, test, and clean Zig projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!ZigProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            command(
                "build",
                "zig build",
                "Build",
                "Build the Zig project",
                ProjectCommandKind.BUILD
            ),
            command(
                "run",
                "zig build run",
                "Run",
                "Build and run the Zig project",
                ProjectCommandKind.RUN
            ),
            command("test", "zig build test", "Test", "Run Zig project tests"),
            command(
                "clean",
                "rm -rf zig-cache .zig-cache zig-out",
                "Clean",
                "Remove Zig build outputs"
            )
        )
    }

    private fun command(
        name: String,
        command: String,
        label: String,
        description: String,
        kind: ProjectCommandKind = ProjectCommandKind.OTHER
    ) = ProjectCommand("$id.$name", label, command, description, kind)
}

private val ZIG_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm zig zls lldb
""".trimIndent()

private val PROJECT_NAME_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
