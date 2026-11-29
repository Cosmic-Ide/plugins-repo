package org.cosmicide.plugins.web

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
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugin.api.storage
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.CommandResult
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
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class WebPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.web",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.web.installToolchain",
            label = "Install Web related packages",
            command = INSTALL_COMMAND,
            description = "Install NodeJS and the typescript language server."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val jsQuery = loadQuery("tree-sitter/javascript.scm")
        val tsQuery = loadQuery("tree-sitter/typescript.scm")
        val htmlQuery = loadQuery("tree-sitter/html.scm")
        val cssQuery = loadQuery("tree-sitter/css.scm")

        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.web.treesitter.javascript",
            displayName = "JavaScript TreeSitter",
            languageId = "javascript",
            highlightQuery = jsQuery,
            fileExtensions = arrayOf("js", "mjs", "cjs", "jsx")
        )
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.web.treesitter.typescript",
            displayName = "TypeScript TreeSitter",
            languageId = "typescript",
            highlightQuery = tsQuery,
            fileExtensions = arrayOf("ts", "mts", "cts", "tsx")
        )
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.web.treesitter.html",
            displayName = "HTML TreeSitter",
            languageId = "html",
            highlightQuery = htmlQuery,
            fileExtensions = arrayOf("html", "htm")
        )
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.web.treesitter.css",
            displayName = "CSS TreeSitter",
            languageId = "css",
            highlightQuery = cssQuery,
            fileExtensions = arrayOf("css", "scss", "less")
        )

        val queriesMap = mapOf(
            "js" to jsQuery,
            "mjs" to jsQuery,
            "cjs" to jsQuery,
            "jsx" to jsQuery,
            "ts" to tsQuery,
            "mts" to tsQuery,
            "cts" to tsQuery,
            "tsx" to tsQuery,
            "html" to htmlQuery,
            "htm" to htmlQuery,
            "css" to cssQuery,
            "scss" to cssQuery,
            "less" to cssQuery
        )

        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = WebServerProvider(processService, context, context.logger, queriesMap),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = PrettierFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = WebEditorActionProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = WebProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = WebProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = WebProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = WebProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = WebProjectActionProvider(commandService, context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = WebRunConfigurationProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.web.settings",
            label = "Web (JS/TS/HTML/CSS)",
            description = "Configure TypeScript language server, Prettier, and Node package manager"
        ) {
            section("Language Server & Formatting") {
                add(
                    PluginSettingSpec.Choice(
                        key = "packageManager",
                        title = "Package manager",
                        summary = "Package manager used for Web project tasks and actions",
                        defaultValue = "npm",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("npm", "npm"),
                            PluginSettingSpec.ChoiceOption("pnpm", "pnpm"),
                            PluginSettingSpec.ChoiceOption("yarn", "yarn")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Enable TypeScript inlay hints",
                        summary = "Show parameter names and inferred types in JS/TS files",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "prettierPrintWidth",
                        title = "Prettier print width",
                        summary = "Target line length when formatting with Prettier",
                        defaultValue = 80,
                        minValue = 60,
                        maxValue = 140,
                        step = 10
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.web.statusBar",
            displayName = "Web Project Status"
        ) { statusContext ->
            val project = statusContext.project
            val isWeb = WebProjectTypeProvider.supports(project.root) ||
                    statusContext.activeFile?.extension?.lowercase() in SUPPORTED_FILE_EXTENSIONS
            if (!isWeb) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            val pkgName = readPackageJsonName(project.root) ?: project.name
            context.settings.observeString("packageManager", "npm").map { pm ->
                StatusBarItem(
                    id = "web.status",
                    text = "Web · $pkgName ($pm)",
                    icon = "code",
                    tooltip = "Click to run package.json scripts",
                    alignment = StatusBarAlignment.END,
                    priority = 140,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val scripts = readPackageJsonScripts(project.root)
                            val items = buildList {
                                add(
                                    QuickPickItem(
                                        "__install",
                                        "$pm install",
                                        "Install dependencies"
                                    )
                                )
                                scripts.forEach { (name, cmd) ->
                                    add(QuickPickItem(name, "$pm run $name", cmd))
                                }
                            }
                            val picked = ui.showQuickPick(
                                title = "$pm Scripts ($pkgName)",
                                items = items,
                                placeholder = "Select a script…"
                            ) ?: return@launch
                            val args = if (picked.id == "__install") listOf("install") else listOf(
                                "run",
                                picked.id
                            )
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = pm,
                                arguments = args
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.web.ideCommands",
            displayName = "Web & npm Commands",
            description = "Run npm install, dev, build, start, and test from the Command Palette",
            priority = 350
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!WebProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()
            val runInTerminal: (String, List<String>) -> Unit = { title, args ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = title,
                    workingDirectory = project.root,
                    command = "npm",
                    arguments = args
                )
            }
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.web.cmd.install",
                    title = "npm: Install Dependencies",
                    category = "Web",
                    description = "Run npm install in the project root"
                ) { runInTerminal("npm install", listOf("install")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.web.cmd.dev",
                    title = "npm: Run Dev Server",
                    category = "Web",
                    description = "Run npm run dev in the project root"
                ) { runInTerminal("npm run dev", listOf("run", "dev")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.web.cmd.build",
                    title = "npm: Build Project",
                    category = "Web",
                    description = "Run npm run build in the project root"
                ) { runInTerminal("npm run build", listOf("run", "build")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.web.cmd.start",
                    title = "npm: Start Server",
                    category = "Web",
                    description = "Run npm start in the project root"
                ) { runInTerminal("npm start", listOf("start")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.web.cmd.test",
                    title = "npm: Run Tests",
                    category = "Web",
                    description = "Run npm test in the project root"
                ) { runInTerminal("npm test", listOf("test")) }
            )
        }

        context.logger.info("Web language and project support registered")
    }

    private fun loadQuery(path: String): String {
        return WebPlugin::class.java.classLoader?.getResourceAsStream(path)
            ?.bufferedReader()?.use { it.readText() }
            ?: WebPlugin::class.java.getResourceAsStream("/$path")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Web query $path not found")
    }
}

private object WebProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.web.projectType"
    override val displayName = "Web projects"
    override val description = "Recognizes JavaScript/TypeScript npm projects"
    override val languageName = "JavaScript / TypeScript"
    override val fileExtension = "ts"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("package.json").isFile
    }
}

private class WebProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.web.createProject"
    override val displayName = "New Web project"
    override val description =
        "Create an npm project or scaffold one using Vite, Next.js, React, Vue, Svelte, or a custom command."

    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "my-app",
            required = true
        ),
        PluginFormField(
            id = "template",
            label = "Project framework",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "vite",
            options = listOf(
                PluginFormOption("vite", "Vite (Vanilla TS/JS)"),
                PluginFormOption("react", "React (Vite)"),
                PluginFormOption("next", "Next.js"),
                PluginFormOption("vue", "Vue (Vite)"),
                PluginFormOption("svelte", "Svelte (Vite)"),
                PluginFormOption("npm", "Empty npm project"),
                PluginFormOption("custom", "Custom command")
            )
        ),
        PluginFormField(
            id = "command",
            label = "Create command",
            placeholder = "npm create next-app@latest",
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*"))) {
            "Project name may contain letters, numbers, underscores, periods, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val template = request.values["template"].orEmpty().ifBlank { "vite" }

        reporter.report(OperationUpdate("Scaffolding Web project…\n"))

        val result = if (template == "npm") {
            createEmptyNpmProject(root, reporter)
        } else {
            val commandParts = buildScaffoldCommand(template, name, request.values["command"])
            commands.execute(
                CommandRequest(
                    command = commandParts.first(),
                    arguments = commandParts.drop(1),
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
        }

        if (!result.successful) {
            if (root.exists()) root.deleteRecursively()
            error(
                result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "Project scaffolding failed with exit code ${result.exitCode}"
            )
        }

        return ProjectCreationResult(
            project = WebProjectTypeProvider.project(root),
            message = "Web project created successfully"
        )
    }

    private suspend fun createEmptyNpmProject(
        root: File,
        reporter: OperationReporter
    ): CommandResult {
        check(root.mkdirs()) { "Failed to create directory ${root.absolutePath}" }
        return commands.execute(
            CommandRequest(
                command = "npm",
                arguments = listOf("init", "-y"),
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
    }

    private fun buildScaffoldCommand(
        template: String,
        name: String,
        customCommand: String?
    ): List<String> {
        return when (template) {
            "vite" -> listOf("npm", "create", "vite@latest", name, "--", "--template", "vanilla-ts")
            "react" -> listOf("npm", "create", "vite@latest", name, "--", "--template", "react-ts")
            "next" -> listOf(
                "npx",
                "create-next-app@latest",
                name,
                "--typescript",
                "--eslint",
                "--no-src-dir",
                "--no-app",
                "--import-alias",
                "@/*"
            )

            "vue" -> listOf("npm", "create", "vite@latest", name, "--", "--template", "vue-ts")
            "svelte" -> listOf(
                "npm",
                "create",
                "vite@latest",
                name,
                "--",
                "--template",
                "svelte-ts"
            )

            "custom" -> {
                val raw = customCommand.orEmpty().trim()
                require(raw.isNotBlank()) { "Custom command cannot be empty" }
                parseCommandString(raw, name)
            }

            else -> error("Unsupported web template: $template")
        }
    }

    private fun parseCommandString(rawCommand: String, projectName: String): List<String> {
        val replaced = if (rawCommand.contains("{name}")) {
            rawCommand.replace("{name}", projectName)
        } else {
            "$rawCommand $projectName"
        }
        return replaced.split(Regex("\\s+"))
    }
}

private object WebProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.web.commands"
    override val displayName = "npm commands"
    override val description = "npm install, run dev, run build, run start, and run test commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!WebProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.install",
                    label = "npm install",
                    command = "npm install",
                    description = "Install project dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.dev",
                    label = "npm run dev",
                    command = "npm run dev",
                    description = "Start local development server",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "npm run build",
                    command = "npm run build",
                    description = "Build project for production",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.start",
                    label = "npm start",
                    command = "npm start",
                    description = "Start production server",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "npm test",
                    command = "npm test",
                    description = "Run project test suite",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private object WebRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.web.runConfigs"
    override val displayName = "npm Run Configurations"
    override val description = "Run dev, start, and test configurations for npm projects"

    override fun supports(project: Project): Boolean = WebProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        return listOf(
            RunConfiguration(
                id = "$id.dev",
                name = "npm run dev",
                command = "npm run dev",
                workingDirectory = project.root,
                description = "Start local development server"
            ),
            RunConfiguration(
                id = "$id.start",
                name = "npm start",
                command = "npm start",
                workingDirectory = project.root,
                description = "Start production server"
            ),
            RunConfiguration(
                id = "$id.test",
                name = "npm test",
                command = "npm test",
                workingDirectory = project.root,
                description = "Run project test suite"
            )
        )
    }
}

private class WebServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger,
    private val highlightQueries: Map<String, String>
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.web.lsp"
    override val displayName = "Web language support"
    override val description = "JS/TS, CSS, and HTML language support"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return request.extension.lowercase() in SUPPORTED_FILE_EXTENSIONS
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        return LspServerDefinition(
            id = id,
            fileExtensions = SUPPORTED_FILE_EXTENSIONS,
            displayName = "web",
            connectionFactory = {
                WebServerConnection(processes, it, logger)
            },
            treeSitterHighlightQueries = highlightQueries,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
    }
}

private class PrettierFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.web.formatter"
    override val displayName = "Prettier"
    override val priority = 300

    override fun supports(request: EditorFormatterRequest): Boolean =
        request.file.extension.lowercase() in SUPPORTED_FILE_EXTENSIONS

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!commands.isCommandAvailable(
                "prettier",
                workDir
            )
        ) return EditorFormatterResult(request.text)
        val printWidth = context.settings.getInt("prettierPrintWidth", 80)
        val tempFile =
            context.storage.resolveCache("prettier-${System.nanoTime()}.${request.file.extension}")
        return try {
            tempFile.parentFile?.mkdirs()
            tempFile.writeText(request.text)
            val res = commands.execute(
                CommandRequest(
                    command = "prettier",
                    arguments = listOf(
                        "--print-width",
                        printWidth.toString(),
                        "--write",
                        tempFile.absolutePath
                    ),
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

private class WebEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.web.editorActions"
    override val displayName = "Web File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in setOf(
                "js",
                "mjs",
                "cjs"
            )
        ) return emptyList()
        val rel = file.relativeToOrNull(project.root)?.path ?: file.name
        return listOf(
            EditorAction(
                id = "$id.runNode",
                label = "Run ${file.name} (node)",
                description = "Execute ${file.name} with Node.js",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "node ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "node",
                    arguments = listOf(rel)
                )
            }
        )
    }
}

private fun readPackageJsonName(root: File): String? {
    val pkg = root.resolve("package.json")
    if (!pkg.isFile) return null
    return runCatching {
        JSONObject(pkg.readText()).optString("name").takeIf { it.isNotBlank() }
    }.getOrNull()
}

private fun readPackageJsonScripts(root: File): List<Pair<String, String>> {
    val pkg = root.resolve("package.json")
    if (!pkg.isFile) return emptyList()
    return runCatching {
        val scriptsObj = JSONObject(pkg.readText()).optJSONObject("scripts") ?: return emptyList()
        scriptsObj.keys().asSequence().map { key -> key to scriptsObj.optString(key) }.toList()
    }.getOrDefault(emptyList())
}

private class WebProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.web.tasks"
    override val displayName = "package.json Scripts"

    override fun supports(project: Project): Boolean = WebProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val pm = context.settings.getString("packageManager", "npm")
        return buildList {
            add(
                ProjectTask(
                    "$id.install",
                    "$pm install",
                    "$pm install",
                    "Install dependencies",
                    "Dependencies"
                )
            )
            readPackageJsonScripts(project.root).forEach { (name, script) ->
                add(
                    ProjectTask(
                        "$id.script.$name",
                        "$pm run $name",
                        "$pm run $name",
                        script,
                        "Scripts"
                    )
                )
            }
        }
    }
}

private class WebProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.web.actions"
    override val displayName = "Web Project Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!WebProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("install", "Install Dependencies", "Run package manager install"),
            ProjectAction(
                "cleanModules",
                "Clean node_modules",
                "Delete node_modules directory",
                destructive = true
            )
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val pm = context.settings.getString("packageManager", "npm")
        return when (request.actionId) {
            "install" -> {
                reporter.report(OperationUpdate("Running $pm install…\n"))
                val res = commands.execute(
                    CommandRequest(
                        pm,
                        listOf("install"),
                        request.project.root
                    )
                ) { chunk ->
                    reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
                }
                check(res.successful) { "$pm install failed (${res.exitCode})" }
                ProjectActionResult("$pm install completed", refreshProject = true)
            }

            "cleanModules" -> {
                request.project.root.resolve("node_modules").deleteRecursively()
                ProjectActionResult("Deleted node_modules", refreshProject = true)
            }

            else -> error("Unsupported Web action: ${request.actionId}")
        }
    }
}

private class WebServerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "web lsp connection has already started" }
        process = processes.start(
            CommandRequest(
                command = when (request.extension.lowercase()) {
                    "css", "scss", "less" -> "vscode-css-languageserver"
                    "html", "htm" -> "vscode-html-languageserver"
                    else -> "typescript-language-server"
                },
                arguments = listOf(
                    "--stdio"
                ),
                workingDirectory = request.project.root,
                environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("web lsp started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "web lsp has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "web lsp has not started" }.inputStream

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
                logger.warn("web lsp stderr logger stopped", it)
            }
        }.apply {
            name = "TypeScript-LSP-Stderr"
            isDaemon = true
            start()
        }
    }
}

private val INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm \
        nodejs \
        npm \
        yarn \
        typescript \
        typescript-language-server \
        vscode-css-languageserver \
        vscode-html-languageserver
""".trimIndent()

private val SUPPORTED_FILE_EXTENSIONS =
    setOf(
        "js",
        "mjs",
        "cjs",
        "jsx",
        "ts",
        "mts",
        "cts",
        "tsx",
        "css",
        "scss",
        "less",
        "html",
        "htm"
    )
