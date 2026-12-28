package org.cosmicide.plugins.python

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorContextMenuContext
import org.cosmicide.editor.EditorContextMenuItem
import org.cosmicide.editor.EditorContextMenuProvider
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
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class PythonPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.python",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.python.installToolchain",
            label = "Install Python tools",
            command = PYTHON_INSTALL_COMMAND,
            description = "Install Python, python-lsp-server, debugpy, Ruff, pytest, pip, and build."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val pythonTreeSitterPointer = runCatching { PythonTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Python Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.python.treesitter",
            displayName = "Python Tree-sitter highlighting",
            languageId = "python",
            highlightQuery = PythonTreeSitterGrammarProvider.highlightQuery,
            languagePointer = pythonTreeSitterPointer,
            priority = 350,
            "py", "pyw", "pyi"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = PythonLanguageServerProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = RuffFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = PythonEditorActionProvider(context),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.CONTEXT_MENU_PROVIDER,
            extension = PythonContextMenuProvider(context),
            priority = 350
        )
        val pythonDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.python.dap",
            "displayName" to "Python Debugger (debugpy / bdb)",
            "adapterType" to "python",
            "priority" to 350,
            "fileExtensions" to setOf("py", "pyw"),
            "defaultProgram" to "\${file}",
            "commandResolver" to { project: Project, _: File? ->
                val storageDir = context.services.get(PluginStorage.KEY)?.cacheDir
                    ?: project.root.resolve(".cosmic/cache")
                val fallbackScript = PythonDapBridge.ensureScript(storageDir)
                val pythonBin = resolvePythonExecutable(context, project.root)
                CommandRequest(
                    command = "sh",
                    arguments = listOf(
                        "-c",
                        "if \"\$1\" -c 'import debugpy' >/dev/null 2>&1; then exec \"\$1\" -m debugpy.adapter; else exec \"\$1\" -u \"\$2\"; fi",
                        "sh",
                        pythonBin,
                        fallbackScript.absolutePath
                    ),
                    workingDirectory = project.root
                )
            }
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = pythonDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", pythonDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to pythonDapDescriptor["id"]))
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = PythonProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = PythonProjectCreationProvider(commandService, context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = PythonProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = PythonRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = PythonProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = PythonProjectActionProvider(commandService, context),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.python.settings",
            label = "Python & Ruff",
            description = "Configure Python interpreters, pylsp, Ruff formatting, and pytest"
        ) {
            section("Environment & Tools") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "preferVenv",
                        title = "Prefer project .venv interpreter",
                        summary = "Use .venv/bin/python when available in the project root",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "pythonPath",
                        title = "Custom Python interpreter",
                        summary = "Optional path or command name for Python when no .venv is selected",
                        defaultValue = "",
                        placeholder = "python"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "pytestVerbose",
                        title = "Verbose pytest output (-v)",
                        summary = "Show individual test names when running pytest",
                        defaultValue = true
                    )
                )
            }
            section("Language Server & Formatting") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable python-lsp-server",
                        summary = "Use pylsp for Python completions, diagnostics, and navigation",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable pylsp inlay hints",
                        summary = "Show inline parameter and type hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable Ruff formatter",
                        summary = "Format Python files using ruff format",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "ruffLineLength",
                        title = "Ruff format line length",
                        summary = "Maximum line width used by Ruff formatter",
                        defaultValue = 88,
                        minValue = 72,
                        maxValue = 120,
                        step = 4
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.python.statusBar",
            displayName = "Python Environment Status"
        ) { statusContext ->
            val project = statusContext.project
            val isPy = PythonProjectTypeProvider.supports(project.root) ||
                    statusContext.activeFile?.extension?.lowercase() in PYTHON_FILE_EXTENSIONS
            if (!isPy) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            context.settings.observeBoolean("preferVenv", true).map { preferVenv ->
                val hasVenv = preferVenv && project.root.resolve(".venv/bin/python").exists()
                StatusBarItem(
                    id = "python.env",
                    text = if (hasVenv) "Python · .venv" else "Python · System",
                    icon = "code",
                    tooltip = "Click for Python quick actions",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    tone = if (hasVenv) StatusBarTone.SUCCESS else StatusBarTone.NEUTRAL,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Python Tools",
                                items = listOf(
                                    QuickPickItem("pytest", "Run pytest", "Execute test suite"),
                                    QuickPickItem(
                                        "ruffFormat",
                                        "Ruff: Format project",
                                        "Format Python files with Ruff"
                                    ),
                                    QuickPickItem(
                                        "ruffCheck",
                                        "Ruff: Lint project",
                                        "Lint Python files with Ruff"
                                    ),
                                    QuickPickItem(
                                        "createVenv",
                                        "Create .venv",
                                        "Create local virtual environment"
                                    )
                                ),
                                placeholder = "Select a Python action…"
                            ) ?: return@launch
                            val py = shellSingleQuote(resolvePythonExecutable(context, project.root))
                            val cmd = when (picked.id) {
                                "pytest" -> if (context.settings.getBoolean("pytestVerbose", true)) {
                                    "$py -m pytest -v"
                                } else {
                                    "$py -m pytest"
                                }
                                "ruffFormat" -> "ruff format ."
                                "ruffCheck" -> "ruff check ."
                                "createVenv" -> "$py -m venv --system-site-packages .venv"
                                else -> return@launch
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "sh",
                                arguments = listOf("-c", cmd)
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.python.ideCommands",
            displayName = "Python commands",
            description = "Command Palette actions for Python tools and project workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.python.cmd.installToolchain",
                    title = "Python: Install tools",
                    category = "Python",
                    description = "Install Python, python-lsp-server, Ruff, pytest, pip, and build"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Python Tools",
                            workingDir,
                            "sh",
                            listOf("-c", PYTHON_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Python tools…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.python.cmd.run",
                    title = "Python: Run entry point",
                    category = "Python",
                    description = "Run the Python application entry point (main.py or __main__.py)",
                    isEnabled = { cmdContext ->
                        val project = cmdContext.project
                        project != null && PythonProjectTypeProvider.supports(project.root) && findPythonEntryPoint(
                            project.root
                        ) != null
                    }
                ) { cmdContext ->
                    val project = cmdContext.project ?: return@IdeCommand
                    val entryPoint = findPythonEntryPoint(project.root) ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val pyCmd = "${shellSingleQuote(resolvePythonExecutable(context, project.root))} ${shellSingleQuote(entryPoint)}"
                    if (terminal?.openTerminal(
                            "Run $entryPoint",
                            project.root,
                            "sh",
                            listOf("-c", pyCmd)
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.python.cmd.test",
                    title = "Python: Run pytest",
                    category = "Python",
                    description = "Run the project test suite with pytest",
                    isEnabled = { cmdContext ->
                        val project = cmdContext.project
                        project != null && PythonProjectTypeProvider.supports(project.root) && project.hasPythonTests()
                    }
                ) { cmdContext ->
                    val project = cmdContext.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val pytestFlag = if (context.settings.getBoolean("pytestVerbose", true)) "-m pytest -v" else "-m pytest"
                    val pyCmd = "${shellSingleQuote(resolvePythonExecutable(context, project.root))} $pytestFlag"
                    if (terminal?.openTerminal(
                            "Pytest",
                            project.root,
                            "sh",
                            listOf("-c", pyCmd)
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                pythonDirectCommand(
                    context,
                    "format",
                    "Python: Format with Ruff",
                    "Format Python sources with Ruff",
                    "ruff",
                    listOf("format", ".")
                ),
                pythonDirectCommand(
                    context,
                    "lint",
                    "Python: Lint with Ruff",
                    "Check Python sources with Ruff",
                    "ruff",
                    listOf("check", ".")
                ),
                pythonDirectCommand(
                    context = context,
                    key = "build",
                    title = "Python: Build package",
                    description = "Build the package source distribution and wheel",
                    executable = "python",
                    args = listOf("-m", "build"),
                    extraCheck = { it.isBuildablePythonPackage() }
                )
            )
        }

        context.logger.info("Python language, project, pylsp, and DAP debugger support registered")
    }
}

private fun findPythonEntryPoint(root: File): String? = when {
    root.resolve("main.py").isFile -> "main.py"
    root.resolve("__main__.py").isFile -> "__main__.py"
    else -> null
}

private fun resolvePythonExecutable(context: PluginContext, projectRoot: File): String {
    val preferVenv = context.settings.getBoolean("preferVenv", true)
    if (preferVenv) {
        val venvPython = projectRoot.resolve(".venv/bin/python")
        if (venvPython.isFile && venvPython.canExecute()) return venvPython.absolutePath
    }
    return resolveBasePythonExecutable(context)
}

private fun resolveBasePythonExecutable(context: PluginContext): String =
    context.settings.getString("pythonPath", "").trim().ifEmpty { "python" }

private fun shellSingleQuote(value: String): String =
    if (value.all { it.isLetterOrDigit() || it in "-._/:=" }) value
    else "'${value.replace("'", "'\"'\"'")}'"

private fun pythonShellCommand(
    arguments: String,
    customPython: String = "python",
    preferVenv: Boolean = true
): String {
    val base = shellSingleQuote(customPython)
    return if (preferVenv) {
        "if [ -x .venv/bin/python ]; then .venv/bin/python $arguments; else $base $arguments; fi"
    } else {
        "$base $arguments"
    }
}

private fun Project.hasPythonTests(): Boolean {
    return root.resolve("tests").isDirectory ||
            root.resolve("pytest.ini").isFile ||
            root.resolve("conftest.py").isFile ||
            root.listFiles()?.any {
                it.isFile && it.name.startsWith("test_") && it.extension.lowercase() == "py"
            } == true
}

private fun Project.isBuildablePythonPackage(): Boolean {
    if (root.resolve("setup.py").isFile) return true
    val pyproject = root.resolve("pyproject.toml")
    return pyproject.isFile &&
            runCatching { "[build-system]" in pyproject.readText() }.getOrDefault(false)
}

private fun pythonDirectCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    executable: String,
    args: List<String>,
    extraCheck: (Project) -> Boolean = { true }
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.python.cmd.$key",
    title = title,
    category = "Python",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && PythonProjectTypeProvider.supports(project.root) && extraCheck(project)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val resolvedExec = if (executable == "python") resolvePythonExecutable(context, project.root) else executable
    if (terminal?.openTerminal(title, project.root, resolvedExec, args) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private class PythonRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.python.runConfigurations"
    override val displayName = "Python run configurations"
    override val description = "Run configurations for Python entry points and pytest"

    override fun supports(project: Project): Boolean =
        PythonProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        val basePython = resolveBasePythonExecutable(context)
        val preferVenv = context.settings.getBoolean("preferVenv", true)
        val pytestArgs = if (context.settings.getBoolean("pytestVerbose", true)) "-m pytest -v" else "-m pytest"
        return buildList {
            findPythonEntryPoint(project.root)?.let { entryPoint ->
                add(
                    RunConfiguration(
                        id = "org.cosmicide.plugins.python.run.entry",
                        name = "Run $entryPoint",
                        command = pythonShellCommand(shellSingleQuote(entryPoint), basePython, preferVenv),
                        workingDirectory = project.root,
                        description = "Run the Python application",
                        supportsDebug = true
                    )
                )
            }
            if (project.hasPythonTests()) {
                add(
                    RunConfiguration(
                        id = "org.cosmicide.plugins.python.run.pytest",
                        name = "Pytest",
                        command = pythonShellCommand(pytestArgs, basePython, preferVenv),
                        workingDirectory = project.root,
                        description = "Run the project test suite with pytest"
                    )
                )
            }
        }
    }
}

private class PythonLanguageServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.python.pylsp"
    override val displayName = "Python language support"
    override val description = "Python editing powered by python-lsp-server"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean("enableLsp", true) &&
            request.extension.lowercase() in PYTHON_FILE_EXTENSIONS
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        return LspServerDefinition(
            id = id,
            fileExtensions = PYTHON_FILE_EXTENSIONS,
            displayName = "python-lsp-server",
            connectionFactory = {
                PythonLanguageServerConnection(processes, context, it, logger)
            },
            treeSitterHighlightQuery = PythonTreeSitterGrammarProvider.highlightQuery,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
    }
}

private class RuffFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.python.formatter"
    override val displayName = "Ruff Formatter"
    override val description = "Formats Python files using Ruff"
    override val priority = 300

    @Volatile
    private var cachedRuffAvailable: Boolean? = null

    @Volatile
    private var ruffCheckedAtMs: Long = 0L

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
            request.file.extension.lowercase() in PYTHON_FILE_EXTENSIONS

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    private suspend fun isRuffAvailable(workDir: File): Boolean {
        val now = System.currentTimeMillis()
        cachedRuffAvailable?.let { cached ->
            if (now - ruffCheckedAtMs < 30_000L) return cached
        }
        return commands.isCommandAvailable("ruff", workDir).also { available ->
            cachedRuffAvailable = available
            ruffCheckedAtMs = System.currentTimeMillis()
        }
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!isRuffAvailable(workDir)) return EditorFormatterResult(request.text)
        val lineLength = context.settings.getInt("ruffLineLength", 88)
        return withContext(Dispatchers.IO) {
            val stamp = System.nanoTime()
            val inputFile = context.storage.resolveCache("ruff-in-$stamp.${request.file.extension}")
            val outputFile = context.storage.resolveCache("ruff-out-$stamp.${request.file.extension}")
            try {
                inputFile.parentFile?.mkdirs()
                inputFile.writeText(request.text)
                val res = commands.execute(
                    CommandRequest(
                        command = "sh",
                        arguments = listOf(
                            "-c",
                            "ruff format --line-length \"\$1\" --stdin-filename \"\$2\" - < \"\$3\" > \"\$4\"",
                            "sh",
                            lineLength.toString(),
                            request.file.absolutePath,
                            inputFile.absolutePath,
                            outputFile.absolutePath
                        ),
                        workingDirectory = workDir
                    )
                )
                if (res.successful && outputFile.isFile) {
                    EditorFormatterResult(outputFile.readText())
                } else {
                    EditorFormatterResult(request.text)
                }
            } finally {
                runCatching { inputFile.delete() }
                runCatching { outputFile.delete() }
            }
        }
    }
}

private class PythonEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.python.editorActions"
    override val displayName = "Python File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in PYTHON_FILE_EXTENSIONS) return emptyList()
        val rel = file.relativeToOrNull(project.root)?.path ?: file.absolutePath
        val isTest = file.name.startsWith("test_") || file.name.endsWith("_test.py")
        return listOf(
            EditorAction(
                id = "$id.runFile",
                label = if (isTest) "Run Pytest (${file.name})" else "Run ${file.name}",
                description = "Execute the current Python file",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                val py = shellSingleQuote(resolvePythonExecutable(context, ctx.project.root))
                val relQuoted = shellSingleQuote(rel)
                val cmd =
                    if (isTest) "$py -m pytest $relQuoted" else "$py $relQuoted"
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = file.name,
                    workingDirectory = ctx.project.root,
                    command = "sh",
                    arguments = listOf("-c", cmd)
                )
            }
        )
    }
}

private class PythonContextMenuProvider(
    private val context: PluginContext
) : EditorContextMenuProvider {
    override val id = "org.cosmicide.plugins.python.contextMenu"
    override val displayName = "Python Context Menu"

    override fun menuItems(context: EditorContextMenuContext): List<EditorContextMenuItem> {
        if (context.file.extension.lowercase() !in PYTHON_FILE_EXTENSIONS) return emptyList()
        val rel =
            context.file.relativeToOrNull(context.project.root)?.path ?: context.file.absolutePath
        return listOf(
            EditorContextMenuItem(
                id = "$id.runFile",
                label = "Run ${context.file.name}"
            ) { ctx ->
                val py = shellSingleQuote(resolvePythonExecutable(this.context, ctx.project.root))
                this.context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "Run ${ctx.file.name}",
                    workingDirectory = ctx.project.root,
                    command = "sh",
                    arguments = listOf("-c", "$py ${shellSingleQuote(rel)}")
                )
            }
        )
    }
}

private class PythonProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.python.tasks"
    override val displayName = "Python Tasks"

    override fun supports(project: Project): Boolean =
        PythonProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val basePython = resolveBasePythonExecutable(context)
        val preferVenv = context.settings.getBoolean("preferVenv", true)
        val pytestArgs = if (context.settings.getBoolean("pytestVerbose", true)) "-m pytest -v" else "-m pytest"
        return buildList {
            findPythonEntryPoint(project.root)?.let { entry ->
                add(
                    ProjectTask(
                        "$id.run",
                        "Run $entry",
                        pythonShellCommand(shellSingleQuote(entry), basePython, preferVenv),
                        "Run Python entry point",
                        "Run"
                    )
                )
            }
            add(
                ProjectTask(
                    "$id.pytest",
                    "Run pytest",
                    pythonShellCommand(pytestArgs, basePython, preferVenv),
                    "Run test suite",
                    "Verification"
                )
            )
            add(
                ProjectTask(
                    "$id.ruffFormat",
                    "ruff format .",
                    "ruff format .",
                    "Format Python code",
                    "Formatting"
                )
            )
            add(
                ProjectTask(
                    "$id.ruffCheck",
                    "ruff check .",
                    "ruff check .",
                    "Lint Python code",
                    "Verification"
                )
            )
            if (project.isBuildablePythonPackage()) {
                add(
                    ProjectTask(
                        "$id.build",
                        "python -m build",
                        pythonShellCommand("-m build", basePython, preferVenv),
                        "Build wheel and sdist",
                        "Build"
                    )
                )
            }
        }
    }
}

private class PythonProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.python.actions"
    override val displayName = "Python Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!PythonProjectTypeProvider.supports(project.root)) return emptyList()
        return buildList {
            add(
                ProjectAction(
                    "createVenv",
                    "Python: Create .venv",
                    "Create project-local virtual environment"
                )
            )
            if (project.root.resolve("requirements.txt").isFile) {
                add(
                    ProjectAction(
                        "installReqs",
                        "Python: Install requirements.txt",
                        "Install packages into .venv"
                    )
                )
            }
            add(
                ProjectAction(
                    "cleanCache",
                    "Python: Clean caches",
                    "Remove __pycache__ and .pytest_cache"
                )
            )
        }
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        return when (request.actionId) {
            "createVenv" -> {
                reporter.report(OperationUpdate("Creating .venv…\n"))
                val basePython = resolveBasePythonExecutable(context)
                val res = commands.execute(
                    CommandRequest(
                        basePython,
                        listOf("-m", "venv", "--system-site-packages", ".venv"),
                        request.project.root
                    )
                )
                check(res.successful) { "venv creation failed (${res.exitCode})" }
                ProjectActionResult("Created .venv", refreshProject = true)
            }

            "installReqs" -> {
                reporter.report(OperationUpdate("Installing requirements.txt…\n"))
                val basePython = shellSingleQuote(resolveBasePythonExecutable(context))
                val cmd =
                    "$basePython -m venv --system-site-packages .venv && .venv/bin/python -m pip install -r requirements.txt"
                val res = commands.execute(
                    CommandRequest(
                        "sh",
                        listOf("-c", cmd),
                        request.project.root
                    )
                ) { chunk ->
                    reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
                }
                check(res.successful) { "pip install failed (${res.exitCode})" }
                ProjectActionResult("Installed requirements.txt")
            }

            "cleanCache" -> {
                request.project.root.walkTopDown()
                    .filter {
                        it.isDirectory && it.name in setOf(
                            "__pycache__",
                            ".pytest_cache",
                            ".ruff_cache"
                        )
                    }
                    .toList()
                    .forEach { it.deleteRecursively() }
                ProjectActionResult("Cleaned Python caches", refreshProject = true)
            }

            else -> error("Unsupported Python action: ${request.actionId}")
        }
    }
}

private object PythonTreeSitterNative {
    private const val LIBRARY = "python_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object PythonTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.python.treesitter"
    override val displayName = "Python Tree-sitter highlighting"
    override val languageId = "python"
    override val fileExtensions = listOf("py", "pyw", "pyi")
    override val highlightQuery: String by lazy {
        PythonPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: PythonPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Python highlights.scm not found")
    }
}

private class PythonLanguageServerConnection(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "python-lsp-server connection has already started" }
        val pythonBin = resolvePythonExecutable(context, request.project.root)
        process = processes.start(
            CommandRequest(
                command = pythonBin,
                arguments = listOf("-m", "pylsp"),
                workingDirectory = request.project.root,
                environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("python-lsp-server started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "python-lsp-server has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "python-lsp-server has not started" }.inputStream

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
                logger.warn("python-lsp-server stderr logger stopped", it)
            }
        }.apply {
            name = "Python-Language-Server-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object PythonProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.python.projectType"
    override val displayName = "Python projects"
    override val description = "Recognizes Python applications and packages"
    override val languageName = "Python"
    override val fileExtension = "py"

    override fun supports(projectRoot: File): Boolean {
        return PYTHON_PROJECT_MARKERS.any { projectRoot.resolve(it).exists() } ||
            projectRoot.listFiles()?.any {
                it.isFile && it.extension.lowercase() in setOf("py", "pyw")
            } == true
    }
}

private class PythonProjectCreationProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.python.createProject"
    override val displayName = "New Python project"
    override val description = "Create a Python application or installable package"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project directory",
            placeholder = "hello-python",
            required = true
        ),
        PluginFormField(
            id = "kind",
            label = "Project kind",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "application",
            options = listOf(
                PluginFormOption("application", "Application"),
                PluginFormOption("package", "Package")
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

        val kind = request.values["kind"].orEmpty().ifBlank { "application" }
        require(kind == "application" || kind == "package") {
            "Unsupported Python project kind"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project directory" }
        require(!root.exists()) { "A project with this name already exists" }
        require(root.mkdirs()) { "Could not create the project directory" }

        try {
            reporter.report(OperationUpdate("Creating Python project…\n"))
            if (kind == "application") {
                root.resolve("main.py").writeText(PYTHON_APPLICATION_TEMPLATE)
            } else {
                createPackage(root, name)
            }

            reporter.report(OperationUpdate("Creating project virtual environment…\n"))
            val result = commands.execute(
                CommandRequest(
                    command = resolveBasePythonExecutable(context),
                    arguments = listOf(
                        "-m",
                        "venv",
                        "--system-site-packages",
                        ".venv"
                    ),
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
                    result.output.lineSequence().lastOrNull { it.isNotBlank() }
                        ?: "Could not create .venv (exit code ${result.exitCode})"
                )
            }
        } catch (error: Throwable) {
            root.deleteRecursively()
            throw error
        }

        return ProjectCreationResult(
            project = PythonProjectTypeProvider.project(root),
            message = "Python project and .venv created successfully"
        )
    }

    private fun createPackage(root: File, projectName: String) {
        val packageName = projectName.toPythonPackageName()
        val packageRoot = root.resolve("src").resolve(packageName)
        val testsRoot = root.resolve("tests")
        require(packageRoot.mkdirs()) { "Could not create the package source directory" }
        require(testsRoot.mkdirs()) { "Could not create the test directory" }

        root.resolve("pyproject.toml").writeText(
            PYPROJECT_TEMPLATE
                .replace("{{PROJECT_NAME}}", projectName)
                .replace("{{PACKAGE_NAME}}", packageName)
        )
        packageRoot.resolve("__init__.py").writeText(PYTHON_PACKAGE_TEMPLATE)
        testsRoot.resolve("test_$packageName.py").writeText(
            PYTHON_TEST_TEMPLATE.replace("{{PACKAGE_NAME}}", packageName)
        )
    }
}

private class PythonProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.python.commands"
    override val displayName = "Python commands"
    override val description = "Run, test, format, lint, build, and sync Python projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!PythonProjectTypeProvider.supports(project.root)) return emptyList()
        val basePython = resolveBasePythonExecutable(context)
        val preferVenv = context.settings.getBoolean("preferVenv", true)
        val pytestArgs = if (context.settings.getBoolean("pytestVerbose", true)) "-m pytest -v" else "-m pytest"

        return buildList {
            findPythonEntryPoint(project.root)?.let { entryPoint ->
                add(
                    command(
                        name = "run",
                        command = pythonShellCommand(shellSingleQuote(entryPoint), basePython, preferVenv),
                        label = "Run $entryPoint",
                        description = "Run the Python application",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }

            if (project.hasPythonTests()) {
                add(
                    command(
                        name = "test",
                        command = pythonShellCommand(pytestArgs, basePython, preferVenv),
                        label = "Run tests",
                        description = "Run the project test suite"
                    )
                )
            }

            add(
                command(
                    name = "format",
                    command = "ruff format .",
                    label = "Format project",
                    description = "Format Python sources with Ruff"
                )
            )
            add(
                command(
                    name = "lint",
                    command = "ruff check .",
                    label = "Lint project",
                    description = "Check Python sources with Ruff",
                    kind = ProjectCommandKind.BUILD
                )
            )

            if (project.isBuildablePythonPackage()) {
                add(
                    command(
                        name = "build",
                        command = pythonShellCommand("-m build", basePython, preferVenv),
                        label = "Build package",
                        description = "Build the package source distribution and wheel",
                        kind = ProjectCommandKind.BUILD
                    )
                )
            }

            val dependencyCommands = buildList {
                if (project.root.resolve("requirements.txt").isFile) {
                    add(
                        command(
                            name = "dependencies.runtime",
                            command = venvPipCommand(basePython, "-r requirements.txt"),
                            label = "Install requirements",
                            description = "Install requirements.txt into the project virtual environment",
                            kind = ProjectCommandKind.SYNC
                        )
                    )
                }
                if (project.root.resolve("requirements-dev.txt").isFile) {
                    add(
                        command(
                            name = "dependencies.development",
                            command = venvPipCommand(basePython, "-r requirements-dev.txt"),
                            label = "Install development requirements",
                            description = "Install requirements-dev.txt into the project virtual environment",
                            kind = ProjectCommandKind.SYNC
                        )
                    )
                }
                if (project.isBuildablePythonPackage()) {
                    add(
                        command(
                            name = "dependencies.editable",
                            command = venvPipCommand(basePython, "-e ."),
                            label = "Install package editable",
                            description = "Install this package into the project virtual environment",
                            kind = ProjectCommandKind.SYNC
                        )
                    )
                }
            }
            if (dependencyCommands.isNotEmpty()) {
                add(
                    ProjectCommand(
                        id = "$id.dependencies",
                        label = "Dependencies",
                        children = dependencyCommands
                    )
                )
            }
        }
    }

    private fun venvPipCommand(basePython: String, arguments: String): String {
        val py = shellSingleQuote(basePython)
        return "$py -m venv --system-site-packages .venv && " +
            ".venv/bin/python -m pip install $arguments"
    }

    private fun command(
        name: String,
        command: String,
        label: String,
        description: String,
        kind: ProjectCommandKind = ProjectCommandKind.OTHER
    ) = ProjectCommand(
        id = "$id.$name",
        label = label,
        command = command,
        description = description,
        kind = kind
    )
}

private fun String.toPythonPackageName(): String {
    val normalized = lowercase()
        .map { character ->
            if (character.isLetterOrDigit() || character == '_') character else '_'
        }
        .joinToString("")
        .trim('_')
    return normalized.takeIf { it.firstOrNull()?.isLetter() == true } ?: "package_name"
}

private val PYTHON_FILE_EXTENSIONS = setOf("py", "pyw", "pyi")
private val PYTHON_PROJECT_MARKERS = setOf(
    "pyproject.toml",
    "requirements.txt",
    "requirements-dev.txt",
    "setup.py",
    "setup.cfg",
    "Pipfile",
    "poetry.lock"
)
private val PYTHON_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm \
        python \
        python-lsp-server \
        python-lsp-black \
        python-debugpy \
        ruff \
        python-pytest \
        python-build \
        python-pip
""".trimIndent()
private val PYTHON_APPLICATION_TEMPLATE = """
    def main() -> None:
        print("Hello, Python!")

    if __name__ == "__main__":
        main()
""".trimIndent() + "\n"
private val PYPROJECT_TEMPLATE = """
    [build-system]
    requires = ["setuptools>=77"]
    build-backend = "setuptools.build_meta"

    [project]
    name = "{{PROJECT_NAME}}"
    version = "0.1.0"
    requires-python = ">=3.11"

    [tool.setuptools.packages.find]
    where = ["src"]
    include = ["{{PACKAGE_NAME}}*"]

    [tool.pytest.ini_options]
    pythonpath = ["src"]
""".trimIndent() + "\n"
private val PYTHON_PACKAGE_TEMPLATE = """
    def hello() -> str:
        return "Hello, Python!"
""".trimIndent() + "\n"
private val PYTHON_TEST_TEMPLATE = """
    from {{PACKAGE_NAME}} import hello


    def test_hello() -> None:
        assert hello() == "Hello, Python!"
""".trimIndent() + "\n"
