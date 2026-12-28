package org.cosmicide.plugins.lua

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class LuaPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.lua",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.lua.installToolchain",
            label = "Install Lua tools",
            command = LUA_INSTALL_COMMAND,
            description = "Install Lua, LuaLS, StyLua, LuaRocks, and Luacheck."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val processService = context.services.require(IdeServices.TOOL_PROCESS)
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)

        val luaTreeSitterPointer = runCatching { LuaTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Lua Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.lua.treesitter",
            displayName = "Lua Tree-sitter highlighting",
            languageId = "lua",
            highlightQuery = LuaTreeSitterGrammarProvider.highlightQuery,
            languagePointer = luaTreeSitterPointer,
            priority = 350,
            "lua"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = LuaLanguageServerProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = StyLuaFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = LuaEditorActionProvider(context),
            priority = 350
        )
        val luaDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.lua.dap",
            "displayName" to "Lua Debugger (local-lua-debugger-vscode)",
            "adapterType" to "lua-local",
            "priority" to 350,
            "command" to "local-lua-dbg",
            "fileExtensions" to setOf("lua"),
            "defaultProgram" to "\${file}"
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = luaDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", luaDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to luaDapDescriptor["id"]))
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = LuaProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = LuaProjectCreationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = LuaProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = LuaProjectTaskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = LuaProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = LuaRunConfigurationProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.lua.settings",
            label = "Lua & LuaLS",
            description = "Configure LuaLS runtime version, hints, and StyLua formatting"
        ) {
            section("LuaLS") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable LuaLS language server",
                        summary = "Use lua-language-server for completions, diagnostics, and navigation",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "luaVersion",
                        title = "Lua runtime version",
                        summary = "Target Lua version reported to LuaLS",
                        defaultValue = "Lua 5.4",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("Lua 5.5", "Lua 5.5"),
                            PluginSettingSpec.ChoiceOption("Lua 5.4", "Lua 5.4"),
                            PluginSettingSpec.ChoiceOption("Lua 5.3", "Lua 5.3"),
                            PluginSettingSpec.ChoiceOption("Lua 5.1", "Lua 5.1"),
                            PluginSettingSpec.ChoiceOption("LuaJIT", "LuaJIT")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable LuaLS inlay hints",
                        summary = "Display inline parameter and type hints",
                        defaultValue = true
                    )
                )
            }
            section("StyLua") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable StyLua formatter",
                        summary = "Format Lua files with StyLua",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "respectStyluaConfig",
                        title = "Respect stylua.toml when present",
                        summary = "Prefer project stylua.toml/.stylua.toml settings over plugin indent width",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "styluaIndentWidth",
                        title = "Fallback StyLua indent width",
                        summary = "Spaces per indentation level when no stylua.toml is used",
                        defaultValue = 4,
                        minValue = 2,
                        maxValue = 8
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.lua.statusBar",
            displayName = "Lua Status"
        ) { statusContext ->
            val project = statusContext.project
            val isLua = LuaProjectTypeProvider.supports(project.root) ||
                    statusContext.activeFile?.extension.equals("lua", ignoreCase = true)
            if (!isLua) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            context.settings.observeString("luaVersion", "Lua 5.4").map { version ->
                StatusBarItem(
                    id = "lua.status",
                    text = version,
                    icon = "code",
                    tooltip = "Click to run Lua tools",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Lua Tools ($version)",
                                items = listOf(
                                    QuickPickItem(
                                        "repl",
                                        "Open Lua REPL",
                                        "Interactive lua -i session"
                                    ),
                                    QuickPickItem("stylua", "Format with StyLua", "Run stylua ."),
                                    QuickPickItem(
                                        "luacheck",
                                        "Lint with Luacheck",
                                        "Run luacheck ."
                                    ),
                                    QuickPickItem(
                                        "luac",
                                        "Check syntax",
                                        "Verify syntax with luac -p"
                                    )
                                ),
                                placeholder = "Select a Lua action…"
                            ) ?: return@launch
                            val cmd = when (picked.id) {
                                "repl" -> "lua -i"
                                "stylua" -> "stylua ."
                                "luacheck" -> "luacheck ."
                                "luac" -> "find . -type f -name '*.lua' -exec luac -p {} +"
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
            id = "org.cosmicide.plugins.lua.ideCommands",
            displayName = "Lua commands",
            description = "Command Palette actions for Lua tools and project workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.lua.cmd.installToolchain",
                    title = "Lua: Install tools",
                    category = "Lua",
                    description = "Install Lua, LuaLS, StyLua, LuaRocks, and Luacheck"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Lua Tools",
                            workingDir,
                            "sh",
                            listOf("-c", LUA_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Lua tools…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.lua.cmd.run",
                    title = "Lua: Run entry file",
                    category = "Lua",
                    description = "Run the project entry file (main.lua or init.lua)",
                    isEnabled = { cmdContext ->
                        val project = cmdContext.project
                        project != null && LuaProjectTypeProvider.supports(project.root) && findLuaEntryFile(
                            project.root
                        ) != null
                    }
                ) { cmdContext ->
                    val project = cmdContext.project ?: return@IdeCommand
                    val entryFile = findLuaEntryFile(project.root) ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Run $entryFile",
                            project.root,
                            "lua",
                            listOf(entryFile)
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                luaDirectCommand(
                    context,
                    "repl",
                    "Lua: Open REPL",
                    "Open an interactive Lua session",
                    "lua",
                    listOf("-i")
                ),
                IdeCommand(
                    id = "org.cosmicide.plugins.lua.cmd.check",
                    title = "Lua: Check syntax",
                    category = "Lua",
                    description = "Check every Lua source file for syntax errors",
                    isEnabled = { cmdContext ->
                        val project = cmdContext.project
                        project != null && LuaProjectTypeProvider.supports(project.root)
                    }
                ) { cmdContext ->
                    val project = cmdContext.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Lua Syntax Check",
                            project.root,
                            "sh",
                            listOf("-c", "find . -type f -name '*.lua' -exec luac -p {} +")
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                luaDirectCommand(
                    context,
                    "format",
                    "Lua: Format project (StyLua)",
                    "Format all Lua files with StyLua",
                    "stylua",
                    listOf(".")
                ),
                luaDirectCommand(
                    context,
                    "lint",
                    "Lua: Lint project (Luacheck)",
                    "Analyze Lua sources with Luacheck",
                    "luacheck",
                    listOf(".")
                )
            )
        }

        context.logger.info("Lua language, project, LuaLS, and DAP debugger support registered")
    }
}

private fun findLuaEntryFile(root: File): String? = when {
    root.resolve("main.lua").isFile -> "main.lua"
    root.resolve("init.lua").isFile -> "init.lua"
    else -> null
}

private fun luaDirectCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    executable: String,
    args: List<String>
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.lua.cmd.$key",
    title = title,
    category = "Lua",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && LuaProjectTypeProvider.supports(project.root)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    if (terminal?.openTerminal(title, project.root, executable, args) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private object LuaRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.lua.runConfigurations"
    override val displayName = "Lua run configurations"
    override val description = "Run configurations for Lua entry files"

    override fun supports(project: Project): Boolean = LuaProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        val entryFile = findLuaEntryFile(project.root) ?: return emptyList()
        return listOf(
            RunConfiguration(
                id = "org.cosmicide.plugins.lua.run.entry",
                name = "Run $entryFile",
                command = "lua '${entryFile.replace("'", "'\"'\"'")}'",
                workingDirectory = project.root,
                description = "Run the Lua project entry file",
                supportsDebug = true
            )
        )
    }
}

private class LuaLanguageServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.lua.luals"
    override val displayName = "Lua language support"
    override val description = "Lua editing powered by LuaLS"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean("enableLsp", true) &&
            request.extension.equals("lua", ignoreCase = true)
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        val rawVersion = context.settings.getString("luaVersion", "Lua 5.4")
        val version = when (rawVersion.lowercase()) {
            "lua 5.5", "5.5" -> "Lua 5.5"
            "lua 5.4", "5.4" -> "Lua 5.4"
            "lua 5.3", "5.3" -> "Lua 5.3"
            "lua 5.2", "5.2" -> "Lua 5.2"
            "lua 5.1", "5.1" -> "Lua 5.1"
            "luajit" -> "LuaJIT"
            else -> "Lua 5.4"
        }
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("lua"),
            displayName = "LuaLS",
            connectionFactory = {
                LuaLanguageServerConnection(processes, it, logger)
            },
            treeSitterHighlightQuery = LuaTreeSitterGrammarProvider.highlightQuery,
            initializationOptions = mapOf(
                "Lua" to mapOf(
                    "runtime" to mapOf("version" to version),
                    "hint" to mapOf(
                        "enable" to context.settings.getBoolean(
                            "enableInlayHints",
                            true
                        )
                    )
                )
            ),
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
    }
}

private class StyLuaFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.lua.formatter"
    override val displayName = "StyLua"
    override val priority = 300

    @Volatile
    private var cachedStyluaAvailable: Boolean? = null

    @Volatile
    private var styluaCheckedAtMs: Long = 0L

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
            request.file.extension.equals("lua", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    private suspend fun isStyluaAvailable(workDir: File): Boolean {
        val now = System.currentTimeMillis()
        cachedStyluaAvailable?.let { cached ->
            if (now - styluaCheckedAtMs < 30_000L) return cached
        }
        return commands.isCommandAvailable("stylua", workDir).also { available ->
            cachedStyluaAvailable = available
            styluaCheckedAtMs = System.currentTimeMillis()
        }
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!isStyluaAvailable(workDir)) return EditorFormatterResult(request.text)
        val respectConfig = context.settings.getBoolean("respectStyluaConfig", true)
        val configFile = if (respectConfig) {
            listOf("stylua.toml", ".stylua.toml")
                .map(workDir::resolve)
                .firstOrNull { it.isFile }
        } else {
            null
        }
        val indentWidth = context.settings.getInt("styluaIndentWidth", 4)
        return withContext(Dispatchers.IO) {
            val tempFile = context.storage.resolveCache("stylua-${System.nanoTime()}.lua")
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val args = buildList {
                    if (configFile != null) {
                        add("--config-path")
                        add(configFile.absolutePath)
                    } else {
                        add("--indent-type")
                        add("Spaces")
                        add("--indent-width")
                        add(indentWidth.toString())
                    }
                    add("--stdin-filepath")
                    add(request.file.absolutePath)
                    add(tempFile.absolutePath)
                }
                val res = commands.execute(
                    CommandRequest(
                        command = "stylua",
                        arguments = args,
                        workingDirectory = workDir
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

private class LuaEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.lua.editorActions"
    override val displayName = "Lua File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !file.extension.equals("lua", ignoreCase = true)) return emptyList()
        val rel = file.relativeToOrNull(project.root)?.path ?: file.name
        return listOf(
            EditorAction(
                id = "$id.runFile",
                label = "Run ${file.name}",
                description = "Execute ${file.name} with lua",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "lua ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "lua",
                    arguments = listOf(rel)
                )
            }
        )
    }
}

private object LuaProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.lua.tasks"
    override val displayName = "Lua Tasks"

    override fun supports(project: Project): Boolean = LuaProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = buildList {
        findLuaEntryFile(project.root)?.let { entry ->
            add(ProjectTask("$id.run", "lua $entry", "lua '${entry.replace("'", "'\"'\"'")}'", "Run Lua entry file", "Run"))
        }
        add(ProjectTask("$id.repl", "lua -i", "lua -i", "Open interactive Lua REPL", "Tools"))
        add(
            ProjectTask(
                "$id.check",
                "luac -p",
                "find . -type f -name '*.lua' -exec luac -p {} +",
                "Check Lua syntax",
                "Verification"
            )
        )
        add(
            ProjectTask(
                "$id.stylua",
                "stylua .",
                "stylua .",
                "Format Lua files with StyLua",
                "Formatting"
            )
        )
        add(
            ProjectTask(
                "$id.luacheck",
                "luacheck .",
                "luacheck .",
                "Lint Lua files with Luacheck",
                "Verification"
            )
        )
        add(
            ProjectTask(
                "$id.rocks",
                "luarocks list",
                "luarocks list",
                "List installed LuaRocks",
                "Dependencies"
            )
        )
    }
}

private class LuaProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.lua.actions"
    override val displayName = "Lua Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!LuaProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("check", "Lua: Check syntax", "Verify all .lua files with luac -p"),
            ProjectAction("lint", "Lua: Lint with Luacheck", "Run luacheck .")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val cmd = when (request.actionId) {
            "check" -> "find . -type f -name '*.lua' -exec luac -p {} +"
            "lint" -> "luacheck ."
            else -> error("Unsupported Lua action: ${request.actionId}")
        }
        val res = commands.execute(
            CommandRequest(
                "sh",
                listOf("-c", cmd),
                request.project.root
            )
        ) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(res.successful) { "Lua ${request.actionId} failed (${res.exitCode})" }
        return ProjectActionResult("Lua ${request.actionId} passed")
    }
}

private object LuaTreeSitterNative {
    private const val LIBRARY = "lua_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object LuaTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.lua.treesitter"
    override val displayName = "Lua Tree-sitter highlighting"
    override val languageId = "lua"
    override val fileExtensions = listOf("lua")
    override val highlightQuery: String by lazy {
        LuaPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: LuaPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Lua highlights.scm not found")
    }
}

private class LuaLanguageServerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "LuaLS connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "lua-language-server",
                workingDirectory = request.project.root,
                environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("LuaLS started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "LuaLS has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "LuaLS has not started" }.inputStream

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
                logger.warn("LuaLS stderr logger stopped", it)
            }
        }.apply {
            name = "Lua-Language-Server-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object LuaProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.lua.projectType"
    override val displayName = "Lua projects"
    override val description = "Recognizes configured Lua projects and Lua source roots"
    override val languageName = "Lua"
    override val fileExtension = "lua"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve(".luarc.json").isFile ||
            projectRoot.resolve(".luarc.jsonc").isFile ||
            projectRoot.resolve("stylua.toml").isFile ||
            projectRoot.listFiles()?.any { it.isFile && it.extension.equals("lua", true) } == true
    }
}

private object LuaProjectCreationProvider : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.lua.createProject"
    override val displayName = "New Lua project"
    override val description = "Create a Lua application or module"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project directory",
            placeholder = "hello-lua",
            required = true
        ),
        PluginFormField(
            id = "kind",
            label = "Project kind",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "application",
            options = listOf(
                PluginFormOption("application", "Application"),
                PluginFormOption("module", "Module")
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
        require(kind == "application" || kind == "module") {
            "Unsupported Lua project kind"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project directory" }
        require(!root.exists()) { "A project with this name already exists" }
        require(root.mkdirs()) { "Could not create the project directory" }

        try {
            reporter.report(OperationUpdate("Creating Lua project…\n"))
            root.resolve(".luarc.json").writeText(LUA_CONFIG_TEMPLATE)
            root.resolve("stylua.toml").writeText(STYLUA_CONFIG_TEMPLATE)
            if (kind == "application") {
                root.resolve("main.lua").writeText(LUA_APPLICATION_TEMPLATE)
            } else {
                root.resolve("init.lua").writeText(LUA_MODULE_TEMPLATE)
            }
        } catch (error: Throwable) {
            root.deleteRecursively()
            throw error
        }

        return ProjectCreationResult(
            project = LuaProjectTypeProvider.project(root),
            message = "Lua project created successfully"
        )
    }
}

private object LuaProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.lua.commands"
    override val displayName = "Lua commands"
    override val description = "Run, check, format, and maintain Lua projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!LuaProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            val entryFile = when {
                project.root.resolve("main.lua").isFile -> "main.lua"
                project.root.resolve("init.lua").isFile -> "init.lua"
                else -> null
            }
            if (entryFile != null) {
                add(
                    command(
                        name = "run",
                        command = "lua '${entryFile.replace("'", "'\"'\"'")}'",
                        label = "Run $entryFile",
                        description = "Run the project entry file",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }
            add(
                command(
                    name = "repl",
                    command = "lua -i",
                    label = "Lua REPL",
                    description = "Open an interactive Lua session",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                command(
                    name = "check",
                    command = "find . -type f -name '*.lua' -exec luac -p {} +",
                    label = "Check syntax",
                    description = "Check every Lua source file for syntax errors",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                command(
                    name = "format",
                    command = "stylua .",
                    label = "Format project",
                    description = "Format all Lua files with StyLua"
                )
            )
            add(
                ProjectCommand(
                    id = "$id.quality",
                    label = "Quality",
                    children = listOf(
                        command(
                            name = "format.check",
                            command = "stylua --check .",
                            label = "Check formatting",
                            description = "Check formatting without changing files"
                        ),
                        command(
                            name = "lint",
                            command = "luacheck .",
                            label = "Lint project",
                            description = "Analyze Lua sources with Luacheck",
                            kind = ProjectCommandKind.BUILD
                        )
                    )
                )
            )
            add(
                ProjectCommand(
                    id = "$id.rocks",
                    label = "LuaRocks",
                    children = listOf(
                        command(
                            name = "rocks.list",
                            command = "luarocks list",
                            label = "List installed rocks",
                            description = "List installed LuaRocks packages"
                        ),
                        command(
                            name = "rocks.path",
                            command = "luarocks path",
                            label = "Show paths",
                            description = "Print LuaRocks path environment settings"
                        )
                    )
                )
            )
            add(
                ProjectCommand(
                    id = "$id.information",
                    label = "Tool information",
                    children = listOf(
                        command(
                            name = "version.lua",
                            command = "lua -v",
                            label = "Lua version",
                            description = "Show the installed Lua version"
                        ),
                        command(
                            name = "version.luals",
                            command = "lua-language-server --version",
                            label = "LuaLS version",
                            description = "Show the installed LuaLS version"
                        ),
                        command(
                            name = "version.stylua",
                            command = "stylua --version",
                            label = "StyLua version",
                            description = "Show the installed StyLua version"
                        )
                    )
                )
            )
        }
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

private val LUA_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm lua lua-language-server stylua luarocks luacheck
""".trimIndent()
private val LUA_CONFIG_TEMPLATE = """
    {
      "runtime.version": "Lua 5.4",
      "workspace.checkThirdParty": false
    }
""".trimIndent() + "\n"
private val STYLUA_CONFIG_TEMPLATE = """
    column_width = 100
    indent_type = "Spaces"
    indent_width = 4
""".trimIndent() + "\n"
private val LUA_APPLICATION_TEMPLATE = """
    print("Hello, Lua!")
""".trimIndent() + "\n"
private val LUA_MODULE_TEMPLATE = """
    local module = {}

    return module
""".trimIndent() + "\n"
