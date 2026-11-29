package org.cosmicide.plugins.swift

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorFormatterProvider
import org.cosmicide.editor.EditorFormatterRequest
import org.cosmicide.editor.EditorFormatterResult
import org.cosmicide.editor.registerLspServer
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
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
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File

class SwiftPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.swift",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.swift.installToolchain",
            label = "Install Swift toolchain",
            command = SWIFT_INSTALL_COMMAND,
            description = "Install Swift dependencies (libxml2-legacy, libncurses), swiftly, and the latest Swift toolchain."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)

        val query =
            SwiftPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: SwiftPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("Swift highlights.scm not found")

        context.registerLspServer(
            id = "org.cosmicide.plugins.swift.lsp",
            displayName = "Swift language support"
        ) {
            command = "sourcekit-lsp"
            registerTreeSitter(query, "swift", languageId = "swift")
        }

        val swiftDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.swift.dap",
            "displayName" to "Swift Debugger (lldb-dap)",
            "adapterType" to "swift-lldb",
            "priority" to 350,
            "command" to "lldb-dap",
            "fileExtensions" to setOf("swift"),
            "defaultProgram" to "\${workspaceFolder}/.build/debug/\${workspaceFolderBasename}",
            "stopOnEntry" to true
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = swiftDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", swiftDapDescriptor)

        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = SwiftFormatProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = SwiftProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = SwiftProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = SwiftProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = SwiftProjectTaskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = SwiftProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = SwiftRunConfigurationProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.swift.settings",
            label = "Swift & SPM",
            description = "Configure Swift Package Manager build configuration"
        ) {
            section("Swift Package Manager") {
                add(
                    PluginSettingSpec.Choice(
                        key = "configuration",
                        title = "Default build configuration",
                        summary = "Configuration passed to swift build/run",
                        defaultValue = "debug",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("debug", "debug"),
                            PluginSettingSpec.ChoiceOption("release", "release")
                        )
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.swift.statusBar",
            displayName = "Swift Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!SwiftProjectTypeProvider.supports(project.root)) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(
                null
            )
            context.settings.observeString("configuration", "debug").map { cfg ->
                StatusBarItem(
                    id = "swift.status",
                    text = "Swift · $cfg",
                    icon = "code",
                    tooltip = "Click to run Swift Package Manager commands",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Swift ($cfg)",
                                items = listOf(
                                    QuickPickItem("build", "swift build -c $cfg", "Build package"),
                                    QuickPickItem("run", "swift run -c $cfg", "Build and run"),
                                    QuickPickItem("test", "swift test", "Run XCTest suite"),
                                    QuickPickItem(
                                        "resolve",
                                        "swift package resolve",
                                        "Resolve dependencies"
                                    )
                                ),
                                placeholder = "Select a Swift command…"
                            ) ?: return@launch
                            val args = when (picked.id) {
                                "build" -> listOf("build", "-c", cfg)
                                "run" -> listOf("run", "-c", cfg)
                                "test" -> listOf("test")
                                "resolve" -> listOf("package", "resolve")
                                else -> return@launch
                            }
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "swift",
                                arguments = args
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.swift.ideCommands",
            displayName = "Swift Commands",
            description = "Command Palette actions for Swift packages"
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!SwiftProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()

            fun swiftCommand(
                id: String,
                title: String,
                description: String,
                args: List<String>
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Swift",
                description = description,
                isEnabled = { ctx -> ctx.project?.let { SwiftProjectTypeProvider.supports(it.root) } == true },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        command = "swift",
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
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.build",
                    "Swift: Build",
                    "Build the Swift package",
                    listOf("build")
                ),
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.run",
                    "Swift: Run",
                    "Build and run the Swift executable",
                    listOf("run")
                ),
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.test",
                    "Swift: Test",
                    "Run Swift package tests",
                    listOf("test")
                ),
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.resolve",
                    "Swift: Resolve Dependencies",
                    "Resolve Swift package dependencies",
                    listOf("package", "resolve")
                ),
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.clean",
                    "Swift: Clean",
                    "Clean Swift build artifacts",
                    listOf("package", "clean")
                )
            )
        }

        context.logger.info("Swift language, Package Manager, and DAP debugger support registered")
    }
}

private object SwiftProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.swift.projectType"
    override val displayName = "Swift packages"
    override val description = "Recognizes Swift packages with Package.swift"
    override val languageName = "Swift"
    override val fileExtension = "swift"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("Package.swift").isFile
    }
}

private class SwiftProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.swift.createProject"
    override val displayName = "New Swift package"
    override val description = "Create a Swift executable or library package"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Package name",
            placeholder = "MySwiftApp",
            required = true
        ),
        PluginFormField(
            id = "type",
            label = "Package type",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "executable",
            options = listOf(
                PluginFormOption("executable", "Executable (Application)"),
                PluginFormOption("library", "Library")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) {
            "Package name may contain letters, numbers, underscores, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid package name" }
        require(!root.exists()) { "A project with this name already exists" }

        val type = request.values["type"].orEmpty().ifBlank { "executable" }
        require(type == "executable" || type == "library") { "Unsupported package type" }

        root.mkdirs()
        reporter.report(OperationUpdate("Creating Swift package…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "swift",
                arguments = listOf("package", "init", "--name", name, "--type", type),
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
            if (root.exists()) root.deleteRecursively()
            error(
                result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "swift package init failed with exit code ${result.exitCode}"
            )
        }

        return ProjectCreationResult(
            project = SwiftProjectTypeProvider.project(root),
            message = "Swift package created successfully"
        )
    }
}

private object SwiftProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.swift.commands"
    override val displayName = "Swift commands"
    override val description = "Swift build, run, test, and package management commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!SwiftProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "Swift build",
                    command = "swift build",
                    description = "Build the Swift package",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.run",
                    label = "Swift run",
                    command = "swift run",
                    description = "Build and run the Swift executable",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "Swift test",
                    command = "swift test",
                    description = "Run package unit tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.package",
                    label = "Package Manager",
                    children = listOf(
                        ProjectCommand(
                            id = "$id.package.resolve",
                            label = "Resolve dependencies",
                            command = "swift package resolve",
                            description = "Resolve and fetch package dependencies",
                            kind = ProjectCommandKind.SYNC
                        ),
                        ProjectCommand(
                            id = "$id.package.update",
                            label = "Update dependencies",
                            command = "swift package update",
                            description = "Update package dependencies to newest compatible versions",
                            kind = ProjectCommandKind.SYNC
                        ),
                        ProjectCommand(
                            id = "$id.package.clean",
                            label = "Clean build artifacts",
                            command = "swift package clean",
                            description = "Delete build artifacts"
                        ),
                        ProjectCommand(
                            id = "$id.package.reset",
                            label = "Reset package",
                            command = "swift package reset",
                            description = "Reset the complete cache and build directory"
                        )
                    )
                )
            )
        }
    }
}

private object SwiftRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.swift.runConfigurations"
    override val displayName = "Swift Run Configurations"
    override val description = "Run configuration for Swift packages"

    override fun supports(project: Project): Boolean =
        SwiftProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Swift: Run",
                command = "swift run",
                workingDirectory = project.root,
                description = "Build and run the Swift executable",
                supportsDebug = true
            )
        )
    }
}

private val SWIFT_INSTALL_COMMAND = $$"""
    set -e
    pacman -Sy --needed --noconfirm libxml2-legacy curl
    ln -sf libncursesw.so.6 /usr/lib/libncurses.so.6
    ARCH="$(uname -m)"
    curl -sL "https://download.swift.org/swiftly/linux/swiftly-${ARCH}.tar.gz" | tar -xzf - -C /tmp swiftly
    /tmp/swiftly init --platform ubuntu26.04 --skip-install -y
    "$HOME/.local/share/swiftly/bin/swiftly" install latest --no-verify -y 2>/dev/null || true
    for bin in "$HOME"/.local/share/swiftly/toolchains/*/usr/bin/*; do
        [ -e "$bin" ] || continue
        ln -sf "$bin" "$HOME/.local/share/swiftly/bin/"
        ln -sf "$bin" /usr/bin/
    done
""".trimIndent()

private class SwiftFormatProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.swift.formatter"
    override val displayName = "swift-format"
    override val priority = 300

    override fun supports(request: EditorFormatterRequest): Boolean =
        request.file.extension.equals("swift", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        if (!commands.isCommandAvailable("swift-format", workDir)) return EditorFormatterResult(
            request.text
        )
        val tempFile = context.storage.resolveCache("swiftfmt-${System.nanoTime()}.swift")
        return try {
            tempFile.parentFile?.mkdirs()
            tempFile.writeText(request.text)
            val res = commands.execute(
                CommandRequest(
                    "swift-format",
                    listOf("format", "--in-place", tempFile.absolutePath),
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

private object SwiftProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.swift.tasks"
    override val displayName = "Swift Package Tasks"

    override fun supports(project: Project): Boolean =
        SwiftProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = listOf(
        ProjectTask(
            "$id.build",
            "swift build",
            "swift build",
            "Build Swift package (debug)",
            "Build"
        ),
        ProjectTask(
            "$id.buildRelease",
            "swift build -c release",
            "swift build -c release",
            "Build Swift package (release)",
            "Build"
        ),
        ProjectTask("$id.run", "swift run", "swift run", "Build and run Swift executable", "Run"),
        ProjectTask(
            "$id.test",
            "swift test",
            "swift test",
            "Run Swift package tests",
            "Verification"
        ),
        ProjectTask(
            "$id.resolve",
            "swift package resolve",
            "swift package resolve",
            "Resolve package dependencies",
            "Dependencies"
        ),
        ProjectTask(
            "$id.update",
            "swift package update",
            "swift package update",
            "Update package dependencies",
            "Dependencies"
        ),
        ProjectTask(
            "$id.clean",
            "swift package clean",
            "swift package clean",
            "Clean build artifacts",
            "Lifecycle"
        )
    )
}

private class SwiftProjectActionProvider(
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.swift.actions"
    override val displayName = "Swift Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!SwiftProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("resolve", "Swift: Resolve dependencies", "Run swift package resolve"),
            ProjectAction("update", "Swift: Update dependencies", "Run swift package update"),
            ProjectAction("clean", "Swift: Clean", "Run swift package clean")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val args = when (request.actionId) {
            "resolve" -> listOf("package", "resolve")
            "update" -> listOf("package", "update")
            "clean" -> listOf("package", "clean")
            else -> error("Unsupported Swift action: ${request.actionId}")
        }
        reporter.report(OperationUpdate("Running swift ${args.joinToString(" ")}…\n"))
        val res = commands.execute(CommandRequest("swift", args, request.project.root)) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(res.successful) { "swift ${args.joinToString(" ")} failed (${res.exitCode})" }
        return ProjectActionResult("Swift ${request.actionId} completed", refreshProject = true)
    }
}
