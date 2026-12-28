package org.cosmicide.plugins.swift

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
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.project.ToolProcessService
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val query =
            SwiftPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
                ?: SwiftPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                    ?.bufferedReader()?.use { it.readText() }
                ?: error("Swift highlights.scm not found")

        val swiftTreeSitterPointer = runCatching { SwiftTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Swift Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.swift.lsp.treesitter.swift",
            displayName = "Swift language support TreeSitter (swift)",
            languageId = "swift",
            highlightQuery = query,
            languagePointer = swiftTreeSitterPointer,
            priority = 350,
            "swift"
        )

        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = SwiftLspServerProvider(processService, context, context.logger, query),
            priority = 350
        )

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
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to swiftDapDescriptor["id"]))
        }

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
            extension = SwiftProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = SwiftProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = SwiftProjectActionProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = SwiftRunConfigurationProvider(context),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.swift.settings",
            label = "Swift & SPM",
            description = "Configure Swift Package Manager build configuration, LSP, and formatting"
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
                add(
                    PluginSettingSpec.Text(
                        key = "extraSwiftArgs",
                        title = "Extra Swift build/run flags",
                        summary = "Additional arguments appended to swift build/run commands",
                        defaultValue = "",
                        placeholder = "-Xswiftc -warnings-as-errors"
                    )
                )
            }
            section("Language Server & Formatting") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable sourcekit-lsp language server",
                        summary = "Provide diagnostics, completion, and navigation via sourcekit-lsp",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable swift-format formatting",
                        summary = "Format Swift files using swift-format",
                        defaultValue = true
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
                            val extra = splitSwiftArgs(context.settings.getString("extraSwiftArgs", ""))
                            val args = when (picked.id) {
                                "build" -> listOf("build", "-c", cfg) + extra
                                "run" -> listOf("run", "-c", cfg) + extra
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
                extraEnabled: (File) -> Boolean = { true },
                argsSupplier: () -> List<String>
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Swift",
                description = description,
                isEnabled = { ctx ->
                    ctx.project?.let {
                        SwiftProjectTypeProvider.supports(it.root) && extraEnabled(it.root)
                    } == true
                },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        command = "swift",
                        arguments = argsSupplier()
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
                    "Build the Swift package"
                ) { swiftBuildArgs(context, "build") },
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.run",
                    "Swift: Run",
                    "Build and run the Swift executable",
                    extraEnabled = ::swiftHasExecutableTarget
                ) { swiftBuildArgs(context, "run") },
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.test",
                    "Swift: Test",
                    "Run Swift package tests"
                ) { listOf("test") },
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.resolve",
                    "Swift: Resolve Dependencies",
                    "Resolve Swift package dependencies"
                ) { listOf("package", "resolve") },
                swiftCommand(
                    "org.cosmicide.plugins.swift.cmd.clean",
                    "Swift: Clean",
                    "Clean Swift build artifacts"
                ) { listOf("package", "clean") }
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

        check(root.mkdirs()) { "Could not create the package directory" }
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

private class SwiftProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.swift.commands"
    override val displayName = "Swift commands"
    override val description = "Swift build, run, test, and package management commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!SwiftProjectTypeProvider.supports(project.root)) return emptyList()
        val cfgFlags = swiftBuildFlagsString(context)

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "Swift build",
                    command = "swift build$cfgFlags",
                    description = "Build the Swift package",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (swiftHasExecutableTarget(project.root)) {
                add(
                    ProjectCommand(
                        id = "$id.run",
                        label = "Swift run",
                        command = "swift run$cfgFlags",
                        description = "Build and run the Swift executable",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }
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

private class SwiftRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.swift.runConfigurations"
    override val displayName = "Swift Run Configurations"
    override val description = "Run configuration for Swift packages"

    override fun supports(project: Project): Boolean =
        SwiftProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project) || !swiftHasExecutableTarget(project.root)) return emptyList()
        val cfgFlags = swiftBuildFlagsString(context)
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Swift: Run",
                command = "swift run$cfgFlags",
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
    rm -f /tmp/swiftly
    curl -fSL "https://download.swift.org/swiftly/linux/swiftly-${ARCH}.tar.gz" | tar -xzf - -C /tmp swiftly
    /tmp/swiftly init --platform ubuntu26.04 --skip-install -y
    "$HOME/.local/share/swiftly/bin/swiftly" install latest --no-verify -y
    mkdir -p "$HOME/.local/share/swiftly/bin"
    for bin in "$HOME"/.local/share/swiftly/toolchains/*/usr/bin/*; do
        [ -e "$bin" ] || continue
        ln -sf "$bin" "$HOME/.local/share/swiftly/bin/"
        ln -sf "$bin" /usr/bin/
    done
    command -v swift >/dev/null 2>&1 || { echo "Swift installation did not produce a swift binary" >&2; exit 1; }
""".trimIndent()

private fun swiftBuildArgs(context: PluginContext, subcommand: String): List<String> = buildList {
    add(subcommand)
    val cfg = context.settings.getString("configuration", "debug").ifBlank { "debug" }
    add("-c")
    add(cfg)
    addAll(splitSwiftArgs(context.settings.getString("extraSwiftArgs", "")))
}

private fun swiftBuildFlagsString(context: PluginContext): String {
    val cfg = context.settings.getString("configuration", "debug").ifBlank { "debug" }
    val extra = splitSwiftArgs(context.settings.getString("extraSwiftArgs", ""))
    return (listOf("-c", cfg) + extra).joinToString(" ", prefix = " ") {
        "'${it.replace("'", "'\"'\"'")}'"
    }
}

private fun splitSwiftArgs(raw: String): List<String> =
    raw.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+")).orEmpty()

private fun swiftHasExecutableTarget(root: File): Boolean {
    val manifest = root.resolve("Package.swift")
    if (manifest.isFile) {
        val text = runCatching { manifest.readText() }.getOrDefault("")
        if (text.contains(".executableTarget(") || text.contains(".executable(")) return true
    }
    val sources = root.resolve("Sources")
    if (!sources.isDirectory) return false
    return sources.walkTopDown().any { file ->
        file.isFile && (file.name == "main.swift" ||
                (file.extension.equals("swift", ignoreCase = true) &&
                        runCatching { file.readText().contains("@main") }.getOrDefault(false)))
    }
}

private class SwiftLspServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger,
    private val query: String
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.swift.lsp"
    override val displayName = "Swift language support"
    override val description = "Swift code intelligence powered by sourcekit-lsp"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        context.settings.getBoolean("enableLsp", true) &&
                request.extension.equals("swift", ignoreCase = true)

    override fun createDefinition(request: LspServerRequest): LspServerDefinition =
        LspServerDefinition(
            id = id,
            fileExtensions = setOf("swift"),
            displayName = "sourcekit-lsp",
            connectionFactory = { req -> SwiftLspConnection(processes, req, logger) },
            treeSitterHighlightQueries = mapOf("swift" to query),
            initializationTimeoutMillis = 120_000
        )
}

private class SwiftLspConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "sourcekit-lsp connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "sourcekit-lsp",
                workingDirectory = request.project.root
            ),
            redirectErrorStream = false
        ).also { started ->
            Thread {
                runCatching { started.errorStream.bufferedReader().useLines { it.forEach(logger::debug) } }
            }.apply {
                name = "SourceKit-LSP-Stderr"
                isDaemon = true
                start()
            }
            logger.info("sourcekit-lsp started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "sourcekit-lsp has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "sourcekit-lsp has not started" }.inputStream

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
            val exited = runCatching { running.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited && running.isAlive) {
                running.destroy()
                if (runCatching { !running.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true) && running.isAlive) {
                    running.destroyForcibly()
                }
            }
        }
    }
}

private class SwiftFormatProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.swift.formatter"
    override val displayName = "swift-format"
    override val priority = 300

    private val availabilityCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
                request.file.extension.equals("swift", ignoreCase = true)

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        if (!context.settings.getBoolean("enableFormatter", true)) {
            return EditorFormatterResult(request.text)
        }
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        val key = runCatching { workDir.canonicalFile.path }.getOrDefault(workDir.absolutePath)
        val now = System.currentTimeMillis()
        val available = availabilityCache[key]?.takeIf { now - it.first < 30_000L }?.second
            ?: commands.isCommandAvailable("swift-format", workDir).also {
                availabilityCache[key] = now to it
            }
        if (!available) return EditorFormatterResult(request.text)

        val tempFile = context.storage.resolveCache("swiftfmt-${System.nanoTime()}.swift")
        return withContext(Dispatchers.IO) {
            try {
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
}

private class SwiftProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.swift.tasks"
    override val displayName = "Swift Package Tasks"

    override fun supports(project: Project): Boolean =
        SwiftProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = buildList {
        val flags = swiftBuildFlagsString(context)
        add(
            ProjectTask(
                "$id.build",
                "swift build",
                "swift build$flags",
                "Build Swift package",
                "Build"
            )
        )
        add(
            ProjectTask(
                "$id.buildRelease",
                "swift build -c release",
                "swift build -c release",
                "Build Swift package (release)",
                "Build"
            )
        )
        if (swiftHasExecutableTarget(project.root)) {
            add(ProjectTask("$id.run", "swift run", "swift run$flags", "Build and run Swift executable", "Run"))
        }
        add(
            ProjectTask(
                "$id.test",
                "swift test",
                "swift test",
                "Run Swift package tests",
                "Verification"
            )
        )
        add(
            ProjectTask(
                "$id.resolve",
                "swift package resolve",
                "swift package resolve",
                "Resolve package dependencies",
                "Dependencies"
            )
        )
        add(
            ProjectTask(
                "$id.update",
                "swift package update",
                "swift package update",
                "Update package dependencies",
                "Dependencies"
            )
        )
        add(
            ProjectTask(
                "$id.clean",
                "swift package clean",
                "swift package clean",
                "Clean build artifacts",
                "Lifecycle"
            )
        )
    }
}

private object SwiftTreeSitterNative {
    private const val LIBRARY = "swift_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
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
