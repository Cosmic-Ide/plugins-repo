package org.cosmicide.plugins.bun

import kotlinx.coroutines.flow.flowOf
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorContextMenuContext
import org.cosmicide.editor.EditorContextMenuItem
import org.cosmicide.editor.EditorContextMenuProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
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
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class BunPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.bun",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.bun.installToolchain",
            label = "Install Bun",
            command = INSTALL_COMMAND,
            description = "Install the Bun runtime via official script and upgrade to canary."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)

        val typeProvider = BunProjectTypeProvider(context)
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = typeProvider,
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = BunProjectCreationProvider(commandService, typeProvider),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = BunProjectCommandProvider(context, typeProvider),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = BunRunConfigurationProvider(context, typeProvider),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = BunProjectTaskProvider(context, typeProvider),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = BunProjectActionProvider(commandService, typeProvider),
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = BunEditorActionProvider(context),
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.CONTEXT_MENU_PROVIDER,
            extension = BunContextMenuProvider(context),
            priority = 360
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.bun.settings",
            label = "Bun Runtime",
            description = "Configure Bun runtime flags and project detection behavior"
        ) {
            section("Runtime Flags") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "hotReload",
                        title = "Enable --hot reloading",
                        summary = "Pass --hot when running scripts and files with Bun",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "smolMode",
                        title = "Enable --smol memory-saving mode",
                        summary = "Use less memory at the cost of more frequent GC",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraBunArgs",
                        title = "Extra Bun arguments",
                        summary = "Additional CLI flags prepended to bun run/dev invocations",
                        defaultValue = "",
                        placeholder = "--watch"
                    )
                )
            }
            section("Project Detection") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "matchAllPackageJson",
                        title = "Match any package.json project as Bun",
                        summary = "If disabled, only projects with bun.lock, bun.lockb, or bunfig.toml register as Bun",
                        defaultValue = false
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.bun.statusBar",
            displayName = "Bun Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!typeProvider.supports(project.root)) return@registerStatusBarItem flowOf(
                null
            )
            flowOf(
                StatusBarItem(
                    id = "bun.status",
                    text = "Bun",
                    icon = "terminal",
                    tooltip = "Click to run Bun scripts",
                    alignment = StatusBarAlignment.END,
                    priority = 155,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val scripts = bunPackageScripts(project.root)
                            val items = buildList {
                                add(
                                    QuickPickItem(
                                        "__install",
                                        "bun install",
                                        "Install dependencies"
                                    )
                                )
                                add(QuickPickItem("__test", "bun test", "Run Bun test suite"))
                                scripts.forEach { (name, cmd) ->
                                    add(QuickPickItem(name, "bun run $name", cmd))
                                }
                            }
                            val picked = ui.showQuickPick(
                                title = "Bun Scripts",
                                items = items,
                                placeholder = "Select a Bun command…"
                            ) ?: return@launch
                            val args = when (picked.id) {
                                "__install" -> listOf("install")
                                "__test" -> listOf("test")
                                else -> bunRuntimeFlags(context) + listOf("run", picked.id)
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "bun",
                                arguments = args
                            )
                        }
                    }
                )
            )
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.bun.ideCommands",
            displayName = "Bun Commands",
            description = "Run bun install, dev, build, start, and test from the Command Palette",
            priority = 360
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!typeProvider.supports(project.root)) return@registerCommands emptyList()
            val runInTerminal: (String, List<String>) -> Unit = { title, args ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = title,
                    workingDirectory = project.root,
                    command = "bun",
                    arguments = args
                )
            }
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.bun.cmd.install",
                    title = "Bun: Install Dependencies",
                    category = "Bun",
                    description = "Run bun install in the project root"
                ) { runInTerminal("bun install", listOf("install")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.bun.cmd.dev",
                    title = "Bun: Start Dev Server",
                    category = "Bun",
                    description = "Run bun dev in the project root"
                ) { runInTerminal("bun dev", bunRuntimeFlags(context) + "dev") },
                IdeCommand(
                    id = "org.cosmicide.plugins.bun.cmd.build",
                    title = "Bun: Build Project",
                    category = "Bun",
                    description = "Run bun run build in the project root"
                ) { runInTerminal("bun run build", listOf("run", "build")) },
                IdeCommand(
                    id = "org.cosmicide.plugins.bun.cmd.start",
                    title = "Bun: Start Production Server",
                    category = "Bun",
                    description = "Run bun start in the project root"
                ) { runInTerminal("bun start", bunRuntimeFlags(context) + "start") },
                IdeCommand(
                    id = "org.cosmicide.plugins.bun.cmd.test",
                    title = "Bun: Run Tests",
                    category = "Bun",
                    description = "Run bun test in the project root"
                ) { runInTerminal("bun test", listOf("test")) }
            )
        }

        context.logger.info("Bun project creation and command support registered")
    }
}

private class BunProjectTypeProvider(
    private val context: PluginContext
) : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.bun.projectType"
    override val displayName = "Bun projects"
    override val description = "Recognizes Bun JavaScript/TypeScript projects"
    override val languageName = "JavaScript / TypeScript"
    override val fileExtension = "ts"

    override fun supports(projectRoot: File): Boolean {
        if (projectRoot.resolve("bun.lockb").isFile ||
            projectRoot.resolve("bun.lock").isFile ||
            projectRoot.resolve("bunfig.toml").isFile
        ) {
            return true
        }
        return context.settings.getBoolean("matchAllPackageJson", false) &&
                projectRoot.resolve("package.json").isFile
    }
}

private class BunProjectCreationProvider(
    private val commands: CommandExecutionService,
    private val typeProvider: BunProjectTypeProvider
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.bun.createProject"
    override val displayName = "New Bun project"
    override val description =
        "Create an empty Bun project or scaffold using Vite, Next.js, React, Vue, Svelte, or a custom command."

    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name", label = "Project name", placeholder = "my-bun-app", required = true
        ), PluginFormField(
            id = "template",
            label = "Project template",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "bun",
            options = listOf(
                PluginFormOption("bun", "Empty Bun project"),
                PluginFormOption("vite", "Vite (Vanilla)"),
                PluginFormOption("react", "React (Vite)"),
                PluginFormOption("next", "Next.js"),
                PluginFormOption("vue", "Vue (Vite)"),
                PluginFormOption("svelte", "Svelte (Vite)"),
                PluginFormOption("lit", "Lit (Vite)"),
                PluginFormOption("solid", "Solid (Vite)"),
                PluginFormOption("qwik", "Qwik (Vite)"),
                PluginFormOption("custom", "Custom command")
            )
        ),

        // Language Option (Used by Vite, React, and Vue templates)
        PluginFormField(
            id = "language",
            label = "Language variant",
            description = "Used by Vite, React, and Vue templates.",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "ts",
            options = listOf(
                PluginFormOption("ts", "TypeScript"), PluginFormOption("js", "JavaScript")
            )
        ),

        // Next.js Specific Options
        PluginFormField(
            id = "next_app_router",
            label = "Use App Router",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "yes",
            options = listOf(
                PluginFormOption("yes", "Yes (Recommended)"),
                PluginFormOption("no", "No (Pages Router)")
            ),
            visibleWhen = mapOf("template" to "next")
        ), PluginFormField(
            id = "next_tailwind",
            label = "Include Tailwind CSS",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "yes",
            options = listOf(
                PluginFormOption("yes", "Yes"), PluginFormOption("no", "No")
            ),
            visibleWhen = mapOf("template" to "next")
        ),

        // Custom Command Option
        PluginFormField(
            id = "command",
            label = "Create command",
            placeholder = "bun create my-cli-app {name}",
            description = "Optional. Used only when Project template is Custom command.",
            visibleWhen = mapOf("template" to "custom")
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest, reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*"))) {
            "Project name may contain letters, numbers, underscores, periods, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val template = request.values["template"].orEmpty().ifBlank { "bun" }

        reporter.report(OperationUpdate("Scaffolding Bun project…\n"))

        val result = if (template == "bun") {
            createEmptyBunProject(root, reporter)
        } else {
            val commandParts = buildScaffoldCommand(template, name, request.values)
            commands.execute(
                CommandRequest(
                    command = commandParts.first(),
                    arguments = commandParts.drop(1),
                    workingDirectory = projectsRoot
                )
            ) { output ->
                reporter.report(
                    OperationUpdate(
                        message = output, kind = OperationMessageKind.OUTPUT
                    )
                )
            }
        }

        if (!result.successful) {
            if (root.exists()) root.deleteRecursively()
            error(result.output.lineSequence().lastOrNull { it.isNotBlank() }
                ?: "Project scaffolding failed with exit code ${result.exitCode}")
        }

        return ProjectCreationResult(
            project = typeProvider.project(root),
            message = "Bun project created successfully"
        )
    }

    private suspend fun createEmptyBunProject(
        root: File, reporter: OperationReporter
    ): CommandResult {
        check(root.mkdirs()) { "Failed to create directory ${root.absolutePath}" }
        return commands.execute(
            CommandRequest(
                command = "bun", arguments = listOf("init", "-y"), workingDirectory = root
            )
        ) { output ->
            reporter.report(
                OperationUpdate(
                    message = output, kind = OperationMessageKind.OUTPUT
                )
            )
        }
    }

    private fun buildScaffoldCommand(
        template: String, name: String, values: Map<String, String>
    ): List<String> {
        val lang = values["language"] ?: "ts"
        fun vitePipeCommand(viteTemplate: String): List<String> = listOf(
            "sh",
            "-c",
            "yes '' | bun create vite ${name.shellQuote()} --template ${viteTemplate.shellQuote()}"
        )

        return when (template) {
            "vite" -> vitePipeCommand(if (lang == "ts") "vanilla-ts" else "vanilla")
            "react" -> vitePipeCommand(if (lang == "ts") "react-ts" else "react")
            "vue" -> vitePipeCommand(if (lang == "ts") "vue-ts" else "vue")
            "svelte" -> vitePipeCommand(if (lang == "ts") "svelte-ts" else "svelte")
            "lit" -> vitePipeCommand(if (lang == "ts") "lit-ts" else "lit")
            "solid" -> vitePipeCommand(if (lang == "ts") "solid-ts" else "solid")
            "qwik" -> vitePipeCommand(if (lang == "ts") "qwik-ts" else "qwik")

            "next" -> {
                val appRouter = if (values["next_app_router"] == "no") "--no-app" else "--app"
                val tailwind =
                    if (values["next_tailwind"] == "no") "--no-tailwind" else "--tailwind"
                listOf(
                    "bun",
                    "create",
                    "next-app",
                    name,
                    "--ts",
                    appRouter,
                    tailwind,
                    "--use-bun",
                    "--no-src-dir",
                    "--import-alias",
                    "@/*"
                )
            }

            "custom" -> {
                val raw = values["command"].orEmpty().trim()
                require(raw.isNotBlank()) { "Custom command cannot be empty" }
                parseCommandString(raw, name)
            }

            else -> error("Unsupported Bun template: $template")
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

private class BunProjectCommandProvider(
    private val context: PluginContext,
    private val typeProvider: BunProjectTypeProvider
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.bun.commands"
    override val displayName = "Bun commands"
    override val description =
        "bun install, bun dev, bun run build, bun start, and bun test commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!typeProvider.supports(project.root)) return emptyList()
        val flags = bunRuntimeFlagsString(context)

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.install",
                    label = "bun install",
                    command = "bun install",
                    description = "Install project dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.dev",
                    label = "bun dev",
                    command = "bun${flags} dev",
                    description = "Start development server",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "bun run build",
                    command = "bun run build",
                    description = "Build project for production",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.start",
                    label = "bun start",
                    command = "bun${flags} start",
                    description = "Start production server",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "bun test",
                    command = "bun test",
                    description = "Run Bun tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private class BunRunConfigurationProvider(
    private val context: PluginContext,
    private val typeProvider: BunProjectTypeProvider
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.bun.runConfigs"
    override val displayName = "Bun Run Configurations"
    override val description = "Run dev, start, and test configurations for Bun projects"

    override fun supports(project: Project): Boolean = typeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        val flags = bunRuntimeFlagsString(context)
        return listOf(
            RunConfiguration(
                id = "$id.dev",
                name = "bun dev",
                command = "bun${flags} dev",
                workingDirectory = project.root,
                description = "Start Bun development server"
            ),
            RunConfiguration(
                id = "$id.start",
                name = "bun start",
                command = "bun${flags} start",
                workingDirectory = project.root,
                description = "Start Bun production server"
            ),
            RunConfiguration(
                id = "$id.test",
                name = "bun test",
                command = "bun test",
                workingDirectory = project.root,
                description = "Run Bun test suite"
            )
        )
    }
}

private val INSTALL_COMMAND = $$"""
    set -e
    curl -fsSL https://bun.com/install | bash
    if [ -f "$HOME/.bash_profile" ]; then
        . "$HOME/.bash_profile"
    elif [ -f "$HOME/.bashrc" ]; then
        . "$HOME/.bashrc"
    fi
    command -v bun >/dev/null 2>&1 && bun upgrade || true
""".trimIndent()

private data class BunPkgCacheEntry(
    val lastModified: Long,
    val length: Long,
    val scripts: List<Pair<String, String>>
)

private val bunPkgCache = ConcurrentHashMap<String, BunPkgCacheEntry>()

private fun bunPackageScripts(root: File): List<Pair<String, String>> {
    val pkg = root.resolve("package.json")
    if (!pkg.isFile) return emptyList()
    val key = runCatching { pkg.canonicalFile.path }.getOrDefault(pkg.absolutePath)
    val mtime = pkg.lastModified()
    val size = pkg.length()
    bunPkgCache[key]?.takeIf { it.lastModified == mtime && it.length == size }?.let { return it.scripts }
    val parsed = runCatching {
        val scripts = JSONObject(pkg.readText()).optJSONObject("scripts") ?: return emptyList()
        scripts.keys().asSequence().map { k -> k to scripts.optString(k) }.toList()
    }.getOrDefault(emptyList())
    bunPkgCache[key] = BunPkgCacheEntry(mtime, size, parsed)
    return parsed
}

private fun bunRuntimeFlags(context: PluginContext): List<String> = buildList {
    if (context.settings.getBoolean("hotReload", false)) add("--hot")
    if (context.settings.getBoolean("smolMode", false)) add("--smol")
    val extra = context.settings.getString("extraBunArgs", "").trim()
    if (extra.isNotEmpty()) {
        addAll(extra.split(Regex("\\s+")))
    }
}

private fun bunRuntimeFlagsString(context: PluginContext): String {
    val flags = bunRuntimeFlags(context)
    return if (flags.isEmpty()) "" else flags.joinToString(" ", prefix = " ") { it.shellQuote() }
}

private fun String.shellQuote(): String = "'${replace("'", "'\"'\"'")}'"

private fun bunRunFileArgs(context: PluginContext, relativePath: String): List<String> = buildList {
    addAll(bunRuntimeFlags(context))
    add("run")
    add(relativePath)
}

private class BunProjectTaskProvider(
    private val context: PluginContext,
    private val typeProvider: BunProjectTypeProvider
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.bun.tasks"
    override val displayName = "Bun Scripts & Tasks"

    override fun supports(project: Project): Boolean = typeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val flags = bunRuntimeFlagsString(context)
        return buildList {
            add(
                ProjectTask(
                    "$id.install",
                    "bun install",
                    "bun install",
                    "Install dependencies",
                    "Dependencies"
                )
            )
            add(ProjectTask("$id.test", "bun test", "bun test", "Run Bun test suite", "Verification"))
            add(
                ProjectTask(
                    "$id.update",
                    "bun update",
                    "bun update",
                    "Update dependencies",
                    "Dependencies"
                )
            )
            bunPackageScripts(project.root).forEach { (name, cmd) ->
                add(
                    ProjectTask(
                        "$id.script.$name",
                        "bun run $name",
                        "bun$flags run ${name.shellQuote()}",
                        cmd,
                        "Scripts"
                    )
                )
            }
        }
    }
}

private class BunProjectActionProvider(
    private val commands: CommandExecutionService,
    private val typeProvider: BunProjectTypeProvider
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.bun.actions"
    override val displayName = "Bun Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!typeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("install", "Bun: Install dependencies", "Run bun install"),
            ProjectAction("update", "Bun: Update dependencies", "Run bun update"),
            ProjectAction(
                "cleanModules",
                "Bun: Clean node_modules",
                "Delete node_modules directory",
                destructive = true
            )
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        return when (request.actionId) {
            "install", "update" -> {
                reporter.report(OperationUpdate("Running bun ${request.actionId}…\n"))
                val res = commands.execute(
                    CommandRequest(
                        "bun",
                        listOf(request.actionId),
                        request.project.root
                    )
                ) { chunk ->
                    reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
                }
                check(res.successful) { "bun ${request.actionId} failed (${res.exitCode})" }
                ProjectActionResult("bun ${request.actionId} completed", refreshProject = true)
            }

            "cleanModules" -> {
                request.project.root.resolve("node_modules").deleteRecursively()
                ProjectActionResult("Deleted node_modules", refreshProject = true)
            }

            else -> error("Unsupported Bun action: ${request.actionId}")
        }
    }
}

private class BunEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.bun.editorActions"
    override val displayName = "Bun File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in setOf(
                "js",
                "mjs",
                "cjs",
                "jsx",
                "ts",
                "mts",
                "cts",
                "tsx"
            )
        ) {
            return emptyList()
        }
        val rel = file.relativeToOrNull(project.root)?.path ?: file.name
        return listOf(
            EditorAction(
                id = "$id.runFile",
                label = "Run ${file.name} (bun)",
                description = "Execute ${file.name} directly with Bun",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "bun ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "bun",
                    arguments = bunRunFileArgs(context, rel)
                )
            }
        )
    }
}

private class BunContextMenuProvider(
    private val context: PluginContext
) : EditorContextMenuProvider {
    override val id = "org.cosmicide.plugins.bun.contextMenu"
    override val displayName = "Bun Context Menu"

    override fun menuItems(context: EditorContextMenuContext): List<EditorContextMenuItem> {
        if (context.file.extension.lowercase() !in setOf(
                "js",
                "mjs",
                "cjs",
                "jsx",
                "ts",
                "mts",
                "cts",
                "tsx"
            )
        ) {
            return emptyList()
        }
        val rel = context.file.relativeToOrNull(context.project.root)?.path ?: context.file.name
        return listOf(
            EditorContextMenuItem(
                id = "$id.runFile",
                label = "Run ${context.file.name} with Bun"
            ) { ctx ->
                this.context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "bun ${ctx.file.name}",
                    workingDirectory = ctx.project.root,
                    command = "bun",
                    arguments = bunRunFileArgs(this.context, rel)
                )
            }
        )
    }
}