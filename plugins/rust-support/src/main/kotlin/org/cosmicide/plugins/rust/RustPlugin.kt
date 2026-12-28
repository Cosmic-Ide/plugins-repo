package org.cosmicide.plugins.rust

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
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
import org.cosmicide.editor.HoverProvider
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

class RustPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.rust",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.rust.installToolchain",
            label = "Install Rust toolchain",
            command = RUST_INSTALL_COMMAND,
            description = "Install Rust, Cargo, GCC, LLDB, and rust-analyzer."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        val rustTreeSitterPointer = runCatching { RustTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Rust Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.rust.treesitter",
            displayName = "Rust Tree-sitter highlighting",
            languageId = "rust",
            highlightQuery = RustTreeSitterGrammarProvider.highlightQuery,
            languagePointer = rustTreeSitterPointer,
            priority = 350,
            "rs"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = RustAnalyzerProvider(processService, context, context.logger),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = RustfmtFormatterProvider(commandService, context),
            priority = 300
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = CargoTomlCompletionProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.HOVER_PROVIDER,
            extension = CargoTomlHoverProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = RustEditorActionProvider(context),
            priority = 350
        )
        val rustDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.rust.dap",
            "displayName" to "Rust Debugger (lldb-dap)",
            "adapterType" to "rust",
            "priority" to 350,
            "fileExtensions" to setOf("rs"),
            "defaultProgram" to $$"${workspaceFolder}/target/debug/${workspaceFolderBasename}",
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
            extension = rustDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", rustDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to rustDapDescriptor["id"]))
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = RustProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = RustProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = RustProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = RustRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = RustProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = RustProjectActionProvider(context, commandService),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.rust.settings",
            label = "Rust & Cargo",
            description = "Configure rust-analyzer check command, formatting, inlay hints, and Cargo flags"
        ) {
            section("rust-analyzer") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable rust-analyzer language server",
                        summary = "Provide diagnostics, completion, hover, and code actions via rust-analyzer",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "checkCommand",
                        title = "Check command",
                        summary = "Cargo subcommand run by rust-analyzer on save",
                        defaultValue = "clippy",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "clippy",
                                "cargo clippy",
                                "Run Clippy lints and compiler checks"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "check",
                                "cargo check",
                                "Faster compiler type-checking only"
                            )
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Inlay type & parameter hints",
                        summary = "Display inferred types, chaining hints, and parameter names",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "procMacroEnable",
                        title = "Enable proc-macro expansion",
                        summary = "Expand procedural macros inside rust-analyzer",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable rustfmt formatting",
                        summary = "Format Rust source files with rustfmt",
                        defaultValue = true
                    )
                )
            }
            section("Cargo") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "offlineMode",
                        title = "Cargo offline mode (--offline)",
                        summary = "Run Cargo commands without accessing the network",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraCargoArgs",
                        title = "Extra Cargo flags",
                        summary = "Additional CLI arguments passed to Cargo commands (e.g. --all-features)",
                        defaultValue = "",
                        placeholder = "--all-features"
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.rust.statusBar",
            displayName = "Cargo Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!RustProjectTypeProvider.supports(project.root)) return@registerStatusBarItem flowOf(
                null
            )
            val crate = cargoPackageName(project.root) ?: project.name
            flowOf(
                StatusBarItem(
                    id = "rust.cargo",
                    text = "Cargo · $crate",
                    icon = "code",
                    tooltip = "Click to run Cargo commands",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Cargo ($crate)",
                                items = listOf(
                                    QuickPickItem("check", "cargo check", "Type-check crate"),
                                    QuickPickItem("clippy", "cargo clippy", "Run Clippy lints"),
                                    QuickPickItem("build", "cargo build", "Compile debug build"),
                                    QuickPickItem("run", "cargo run", "Build and run binary"),
                                    QuickPickItem(
                                        "test",
                                        "cargo test",
                                        "Run unit & integration tests"
                                    )
                                ),
                                placeholder = "Select a Cargo command…"
                            ) ?: return@launch
                            val args = listOf(picked.id) + cargoConfiguredFlags(context)
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "cargo",
                                arguments = args
                            )
                        }
                    }
                )
            )
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.rust.ideCommands",
            displayName = "Rust & Cargo commands",
            description = "Command Palette actions for Rust toolchain and Cargo workflows"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.rust.cmd.installToolchain",
                    title = "Rust: Install toolchain",
                    category = "Rust",
                    description = "Install Rust, Cargo, GCC, LLDB, and rust-analyzer"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Rust Toolchain",
                            workingDir,
                            "sh",
                            listOf("-c", RUST_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Rust toolchain…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                cargoCommand(
                    context,
                    "fetch",
                    "Cargo: Fetch dependencies",
                    "Download Cargo dependencies",
                    listOf("fetch")
                ),
                cargoCommand(
                    context,
                    "check",
                    "Cargo: Check",
                    "Type-check the Rust project",
                    listOf("check")
                ),
                cargoCommand(
                    context,
                    "build",
                    "Cargo: Build",
                    "Build the Rust project",
                    listOf("build")
                ),
                cargoCommand(
                    context = context,
                    key = "run",
                    title = "Cargo: Run",
                    description = "Build and run the Rust binary",
                    args = listOf("run"),
                    extraCheck = { rustHasBinaryTarget(it.root) }
                ),
                cargoCommand(context, "test", "Cargo: Test", "Run Rust tests", listOf("test"))
            )
        }

        context.logger.info("Rust language, Cargo project, and DAP debugger support registered")
    }
}

private fun cargoCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    args: List<String>,
    extraCheck: (Project) -> Boolean = { true }
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.rust.cmd.$key",
    title = title,
    category = "Rust",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && RustProjectTypeProvider.supports(project.root) && extraCheck(project)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val finalArgs = args + cargoConfiguredFlags(context)
    if (terminal?.openTerminal(title, project.root, "cargo", finalArgs) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private class RustRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.rust.runConfigurations"
    override val displayName = "Cargo run configurations"
    override val description = "Run configurations for Cargo binaries"

    override fun supports(project: Project): Boolean =
        RustProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!rustHasBinaryTarget(project.root)) return emptyList()
        val flags = cargoConfiguredFlagsString(context)
        return listOf(
            RunConfiguration(
                id = "org.cosmicide.plugins.rust.run.cargo",
                name = "Cargo Run",
                command = "cargo run$flags",
                workingDirectory = project.root,
                description = "Build and run the Rust binary",
                supportsDebug = true
            )
        )
    }
}

private class RustAnalyzerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.rust.lsp"
    override val displayName = "Rust language support"
    override val description = "Rust editing powered by rust-analyzer"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean("enableLsp", true) &&
                request.extension.equals("rs", ignoreCase = true)
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        val checkCmd = context.settings.getString("checkCommand", "clippy")
        val procMacro = context.settings.getBoolean("procMacroEnable", true)
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("rs"),
            displayName = "rust-analyzer",
            connectionFactory = {
                RustAnalyzerConnection(processes, it, logger)
            },
            treeSitterHighlightQuery = RustTreeSitterGrammarProvider.highlightQuery,
            initializationOptions = mapOf(
                "check" to mapOf("command" to checkCmd),
                "procMacro" to mapOf("enable" to procMacro)
            ),
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            initializationTimeoutMillis = 120_000
        )
    }
}

private class RustfmtFormatterProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.rust.formatter"
    override val displayName = "rustfmt"
    override val description = "Formats Rust source files with rustfmt"
    override val priority = 300

    private val availabilityCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
                request.file.extension.equals("rs", ignoreCase = true)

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
            ?: commands.isCommandAvailable("rustfmt", workDir).also {
                availabilityCache[key] = now to it
            }
        if (!available) return EditorFormatterResult(request.text)

        val edition = cargoPackageEdition(workDir)
        val tempFile = context.storage.resolveCache("rustfmt-${System.nanoTime()}.rs")
        return withContext(Dispatchers.IO) {
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val args = buildList {
                    if (edition != null) {
                        add("--edition")
                        add(edition)
                    }
                    add(tempFile.absolutePath)
                }
                val res = commands.execute(
                    CommandRequest(
                        command = "rustfmt",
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

private fun cargoPackageName(root: File): String? {
    val toml = root.resolve("Cargo.toml")
    if (!toml.isFile) return null
    val text = runCatching { toml.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*name\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.getOrNull(1)
}

private fun cargoPackageEdition(root: File): String? {
    val toml = root.resolve("Cargo.toml")
    if (!toml.isFile) return null
    val text = runCatching { toml.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*edition\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.getOrNull(1)
}

private fun rustHasBinaryTarget(root: File): Boolean {
    if (root.resolve("src/main.rs").isFile) return true
    val binDir = root.resolve("src/bin")
    if (binDir.isDirectory && binDir.listFiles()?.any { it.isFile && it.extension == "rs" } == true) {
        return true
    }
    val toml = root.resolve("Cargo.toml")
    if (!toml.isFile) return false
    val text = runCatching { toml.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*\[\[bin]]""").containsMatchIn(text)
}

private fun cargoConfiguredFlags(context: PluginContext): List<String> = buildList {
    if (context.settings.getBoolean("offlineMode", false)) add("--offline")
    val extra = context.settings.getString("extraCargoArgs", "").trim()
    if (extra.isNotEmpty()) addAll(extra.split(Regex("\\s+")))
}

private fun cargoConfiguredFlagsString(context: PluginContext): String {
    val flags = cargoConfiguredFlags(context)
    return if (flags.isEmpty()) "" else flags.joinToString(" ", prefix = " ") { it.rustShellQuote() }
}

private fun String.rustShellQuote(): String = "'${replace("'", "'\"'\"'")}'"

private class RustEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.rust.editorActions"
    override val displayName = "Rust File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !file.extension.equals("rs", ignoreCase = true)) return emptyList()
        if (!RustProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.clippy",
                label = "Cargo Clippy",
                description = "Run cargo clippy on the workspace",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "Cargo Clippy",
                    workingDirectory = ctx.project.root,
                    command = "cargo",
                    arguments = listOf("clippy") + cargoConfiguredFlags(context)
                )
            }
        )
    }
}

private class RustProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.rust.tasks"
    override val displayName = "Cargo Tasks"
    override val description = "Build, test, lint, document, and run Cargo targets"

    override fun supports(project: Project): Boolean =
        RustProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val flags = cargoConfiguredFlagsString(context)
        return buildList {
            add(
                ProjectTask(
                    "$id.check",
                    "Cargo check",
                    "cargo check$flags",
                    "Type-check workspace",
                    "Verification"
                )
            )
            add(
                ProjectTask(
                    "$id.clippy",
                    "Cargo clippy",
                    "cargo clippy$flags",
                    "Run Clippy lints",
                    "Verification"
                )
            )
            add(ProjectTask("$id.build", "Cargo build", "cargo build$flags", "Compile debug build", "Build"))
            add(
                ProjectTask(
                    "$id.buildRelease",
                    "Cargo build --release",
                    "cargo build --release$flags",
                    "Compile optimized release build",
                    "Build"
                )
            )
            if (rustHasBinaryTarget(project.root)) {
                add(
                    ProjectTask(
                        "$id.run",
                        "Cargo run",
                        "cargo run$flags",
                        "Build and run default binary",
                        "Run"
                    )
                )
            }
            add(
                ProjectTask(
                    "$id.test",
                    "Cargo test",
                    "cargo test$flags",
                    "Run all unit and integration tests",
                    "Verification"
                )
            )
            add(
                ProjectTask(
                    "$id.fmt",
                    "Cargo fmt",
                    "cargo fmt",
                    "Format all Rust sources",
                    "Formatting"
                )
            )
            add(
                ProjectTask(
                    "$id.doc",
                    "Cargo doc",
                    "cargo doc --no-deps$flags",
                    "Build documentation",
                    "Documentation"
                )
            )
            add(
                ProjectTask(
                    "$id.clean",
                    "Cargo clean",
                    "cargo clean",
                    "Remove target directory",
                    "Lifecycle"
                )
            )
        }
    }
}

private class RustProjectActionProvider(
    private val context: PluginContext,
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.rust.actions"
    override val displayName = "Cargo Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!RustProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction(
                "update",
                "Cargo: Update dependencies",
                "Update dependencies in Cargo.lock"
            ),
            ProjectAction("clean", "Cargo: Clean", "Remove target/ build artifacts")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val cmd = request.actionId
        require(cmd == "update" || cmd == "clean") { "Unsupported Cargo action: $cmd" }
        val args = if (cmd == "update") listOf(cmd) + cargoConfiguredFlags(context) else listOf(cmd)
        reporter.report(OperationUpdate("Running cargo ${args.joinToString(" ")}…\n"))
        val res =
            commands.execute(CommandRequest("cargo", args, request.project.root)) { chunk ->
                reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
            }
        check(res.successful) { "cargo $cmd failed (${res.exitCode})" }
        return ProjectActionResult("cargo $cmd completed", refreshProject = true)
    }
}

private object CargoTomlCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.rust.cargoTomlCompletions"
    override val displayName = "Cargo.toml Snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "Cargo.toml"

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                "[dependencies]",
                CompletionItemKind.Snippet,
                "Cargo dependencies section",
                insertText = "[dependencies]\n",
                isSnippet = true
            ),
            CompletionItem(
                "[dev-dependencies]",
                CompletionItemKind.Snippet,
                "Cargo dev-dependencies section",
                insertText = "[dev-dependencies]\n",
                isSnippet = true
            ),
            CompletionItem(
                "[[bin]]",
                CompletionItemKind.Snippet,
                "Additional binary target",
                insertText = "[[bin]]\nname = \"app\"\npath = \"src/bin/app.rs\"",
                isSnippet = true
            ),
            CompletionItem(
                "serde",
                CompletionItemKind.Property,
                "serde dependency",
                insertText = "serde = { version = \"1\", features = [\"derive\"] }",
                isSnippet = true
            ),
            CompletionItem(
                "tokio",
                CompletionItemKind.Property,
                "tokio async runtime",
                insertText = "tokio = { version = \"1\", features = [\"full\"] }",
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

private object CargoTomlHoverProvider : HoverProvider {
    override val id = "org.cosmicide.plugins.rust.cargoTomlHover"
    override val displayName = "Cargo.toml Hover Docs"

    private val docs = mapOf(
        "edition" to "**edition** — Rust edition (`\"2021\"`, `\"2024\"`, `\"2018\"`) used to compile this crate.",
        "dependencies" to "**[dependencies]** — Regular crate dependencies required to build your package.",
        "dev-dependencies" to "**[dev-dependencies]** — Dependencies used only for tests, examples, and benchmarks.",
        "features" to "**[features]** — Conditional compilation feature flags exposed by this crate."
    )

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "Cargo.toml"

    override suspend fun provideHover(
        context: EditorDocumentContext,
        position: TextPosition
    ): String? {
        val line = context.text.lineSequence().elementAtOrNull(position.line)?.trim() ?: return null
        val key = line.trim('[', ']').substringBefore('=').trim().lowercase()
        return docs[key]
    }
}

private object RustTreeSitterNative {
    private const val LIBRARY = "rust_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object RustTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.rust.treesitter"
    override val displayName = "Rust Tree-sitter highlighting"
    override val languageId = "rust"
    override val fileExtensions = listOf("rs")
    override val highlightQuery: String by lazy {
        RustPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: RustPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Rust highlights.scm not found")
    }
}

private class RustAnalyzerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "rust-analyzer connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "rust-analyzer",
                workingDirectory = request.project.root,
                environment = mapOf(
                    "RUST_BACKTRACE" to "1",
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("rust-analyzer started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "rust-analyzer has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "rust-analyzer has not started" }.inputStream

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
                logger.warn("rust-analyzer stderr logger stopped", it)
            }
        }.apply {
            name = "Rust-Analyzer-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object RustProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.rust.projectType"
    override val displayName = "Rust projects"
    override val description = "Recognizes Cargo projects"
    override val languageName = "Rust"
    override val fileExtension = "rs"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("Cargo.toml").isFile
    }
}

private class RustProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.rust.createProject"
    override val displayName = "New Rust project"
    override val description = "Create a Cargo binary or library project"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello-rust",
            required = true
        ),
        PluginFormField(
            id = "kind",
            label = "Project kind",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "bin",
            options = listOf(
                PluginFormOption("bin", "Binary"),
                PluginFormOption("lib", "Library")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) {
            "Project name may contain letters, numbers, underscores, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val kind = request.values["kind"].orEmpty().ifBlank { "bin" }
        require(kind == "bin" || kind == "lib") { "Unsupported Cargo project kind" }

        reporter.report(OperationUpdate("Creating Cargo project…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "cargo",
                arguments = listOf("new", "--name", name, "--$kind", root.absolutePath),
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
                ?: "cargo new failed with exit code ${result.exitCode}")
        }

        return ProjectCreationResult(
            project = RustProjectTypeProvider.project(root),
            message = "Rust project created successfully"
        )
    }
}

private class RustProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.rust.commands"
    override val displayName = "Cargo commands"
    override val description = "Cargo fetch, check, build, run, and test commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!RustProjectTypeProvider.supports(project.root)) return emptyList()
        val flags = cargoConfiguredFlagsString(context)

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.fetch",
                    label = "Cargo fetch",
                    command = "cargo fetch$flags",
                    description = "Download Cargo dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.check",
                    label = "Cargo check",
                    command = "cargo check$flags",
                    description = "Type-check the Rust project",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.build",
                    label = "Cargo build",
                    command = "cargo build$flags",
                    description = "Build the Rust project",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (rustHasBinaryTarget(project.root)) {
                add(
                    ProjectCommand(
                        id = "$id.run",
                        label = "Cargo run",
                        command = "cargo run$flags",
                        description = "Build and run the Rust binary",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "Cargo test",
                    command = "cargo test$flags",
                    description = "Run Rust tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private val RUST_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm gcc lldb rustup
    rustup default stable
    rustup component add rust-analyzer
""".trimIndent()
