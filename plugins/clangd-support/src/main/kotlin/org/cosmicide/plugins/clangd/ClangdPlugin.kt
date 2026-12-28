package org.cosmicide.plugins.clangd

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
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugin.api.storage
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.project.ToolProcessService
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class ClangdPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.clangd",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.clangd.installToolchain",
            label = "Install Clang & LLDB tools",
            command = CLANGD_INSTALL_COMMAND,
            description = "Install Clang, clangd language server, and the LLDB DAP debugger."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)
        val processes = context.services.require(IdeServices.TOOL_PROCESS)
        val cQuery = loadQuery("tree-sitter/c.scm")
        val cppQuery = loadQuery("tree-sitter/cpp.scm")

        val cTreeSitterPointer = runCatching { ClangdTreeSitterNative.cLanguagePointer() }
            .onFailure { error ->
                context.logger.warn("C Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        val cppTreeSitterPointer = runCatching { ClangdTreeSitterNative.cppLanguagePointer() }
            .onFailure { error ->
                context.logger.warn("C++ Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)

        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.clangd.treesitter.c",
            displayName = "C Tree-sitter highlighting",
            languageId = "c",
            highlightQuery = cQuery,
            languagePointer = cTreeSitterPointer,
            priority = 350,
            fileExtensions = arrayOf("c", "i")
        )
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.clangd.treesitter.cpp",
            displayName = "C++ Tree-sitter highlighting",
            languageId = "cpp",
            highlightQuery = cppQuery,
            languagePointer = cppTreeSitterPointer,
            priority = 350,
            fileExtensions = arrayOf(
                "cpp", "cc", "cxx", "c++", "cp", "cppm", "ccm", "cxxm", "c++m",
                "h", "hh", "hpp", "hxx", "h++", "ii", "ino", "inl",
                "ipp", "ixx", "tcc", "tpp", "txx", "m", "mm", "M", "cu", "cuh"
            )
        )

        val queriesMap = buildMap {
            listOf("c", "i").forEach { put(it, cQuery) }
            listOf(
                "cpp", "cc", "cxx", "c++", "cp", "cppm", "ccm", "cxxm", "c++m",
                "h", "hh", "hpp", "hxx", "h++", "ii", "ino", "inl",
                "ipp", "ixx", "tcc", "tpp", "txx", "m", "mm", "M", "cu", "cuh"
            ).forEach { put(it.lowercase(), cppQuery) }
        }

        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = ClangdServerProvider(processes, context, context.logger, queriesMap),
            priority = 350
        )

        context.register(
            point = EditorExtensionPoints.FORMATTER_PROVIDER,
            extension = ClangFormatProvider(commands, context),
            priority = 300
        )

        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = ClangdEditorActionProvider(context),
            priority = 350
        )

        val clangdDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.clangd.dap",
            "displayName" to "C/C++ Debugger (lldb-dap)",
            "adapterType" to "cppdbg",
            "priority" to 350,
            "fileExtensions" to setOf("c", "cpp", "cc", "cxx", "c++", "h", "hpp"),
            "defaultProgram" to "\${workspaceFolder}/a.out",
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
            extension = clangdDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", clangdDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to clangdDapDescriptor["id"]))
        }

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.clangd.settings",
            label = "C/C++ (Clangd)",
            description = "Configure clangd indexing, clang-tidy, completion style, and clang-format"
        ) {
            section("Clangd Language Server") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable clangd language server",
                        summary = "Provide completion, diagnostics, navigation, and inlay hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "backgroundIndex",
                        title = "Background indexing",
                        summary = "Index project C/C++ files in the background",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "clangTidy",
                        title = "Enable clang-tidy",
                        summary = "Run clang-tidy static analysis diagnostics inside clangd",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "completionStyle",
                        title = "Completion style",
                        summary = "Detail level for completion items",
                        defaultValue = "detailed",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "detailed",
                                "Detailed",
                                "Separate overloads with full signatures"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "bundled",
                                "Bundled",
                                "Group overloads together"
                            )
                        )
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "headerInsertion",
                        title = "Automatic header insertion",
                        summary = "Insert #include directives when completing symbols",
                        defaultValue = "iwyu",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "iwyu",
                                "Include What You Use",
                                "Automatically insert headers"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "never",
                                "Never",
                                "Disable automatic #include edits"
                            )
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Parameter & deduced type hints",
                        summary = "Display inline clangd inlay hints",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraClangdArgs",
                        title = "Extra clangd flags",
                        summary = "Additional arguments passed to clangd (e.g. -j=2 --pch-storage=memory)",
                        defaultValue = "",
                        placeholder = "-j=2 --pch-storage=memory"
                    )
                )
            }
            section("Formatting") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableFormatter",
                        title = "Enable clang-format formatting",
                        summary = "Format C/C++ files with clang-format",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "clangFormatFallbackStyle",
                        title = "Fallback style",
                        summary = "Style used by clang-format when no .clang-format exists",
                        defaultValue = "LLVM",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("LLVM", "LLVM"),
                            PluginSettingSpec.ChoiceOption("Google", "Google"),
                            PluginSettingSpec.ChoiceOption("Chromium", "Chromium"),
                            PluginSettingSpec.ChoiceOption("WebKit", "WebKit"),
                            PluginSettingSpec.ChoiceOption("Microsoft", "Microsoft")
                        )
                    )
                )
            }
        }

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.clangd.statusBar",
            displayName = "Clangd Status"
        ) { statusContext ->
            val ext = statusContext.activeFile?.extension?.lowercase().orEmpty()
            if (ext !in CLANGD_EXTENSIONS) return@registerStatusBarItem flowOf(null)
            val hasCompileDb =
                statusContext.project.root.resolve("compile_commands.json").exists() ||
                        statusContext.project.root.resolve("build/compile_commands.json").exists()
            flowOf(
                StatusBarItem(
                    id = "clangd.status",
                    text = if (hasCompileDb) "clangd ✓" else "clangd (no compile_commands.json)",
                    icon = "code",
                    tooltip = if (hasCompileDb) "compile_commands.json detected" else "Run CMake Configure to generate compile_commands.json",
                    alignment = StatusBarAlignment.END,
                    priority = 140,
                    tone = if (hasCompileDb) StatusBarTone.SUCCESS else StatusBarTone.WARNING,
                    onClick = {
                        switchHeaderSource(context, statusContext.project, statusContext.activeFile)
                    }
                )
            )
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.clangd.ideCommands",
            displayName = "C/C++ commands",
            description = "Command Palette actions for Clangd and LLDB"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.clangd.cmd.switchHeaderSource",
                    title = "C/C++: Switch Header / Source",
                    category = "C/C++",
                    description = "Toggle between matching .h/.hpp and .c/.cpp files",
                    isEnabled = { ctx -> ctx.activeFile?.extension?.lowercase() in CLANGD_EXTENSIONS }
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    switchHeaderSource(context, project, ctx.activeFile)
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.clangd.cmd.installToolchain",
                    title = "C/C++: Install Clang & LLDB tools",
                    category = "C/C++",
                    description = "Install Clang, clangd language server, and LLDB DAP debugger"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install Clang & LLDB",
                            workingDir,
                            "sh",
                            listOf("-c", CLANGD_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing Clang & LLDB tools…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.clangd.cmd.version",
                    title = "Clangd: Show version",
                    category = "C/C++",
                    description = "Display the installed clangd version"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Clangd Version",
                            workingDir,
                            "clangd",
                            listOf("--version")
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                }
            )
        }

        context.logger.info("Clangd language and DAP debugger support registered")
    }

    private fun loadQuery(path: String): String {
        return ClangdPlugin::class.java.classLoader?.getResourceAsStream(path)
            ?.bufferedReader()?.use { it.readText() }
            ?: ClangdPlugin::class.java.getResourceAsStream("/$path")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Clangd query $path not found")
    }
}

private object ClangdTreeSitterNative {
    private const val LIBRARY = "clangd_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun cLanguagePointer(): Long

    @JvmStatic
    external fun cppLanguagePointer(): Long
}

private fun switchHeaderSource(context: PluginContext, project: Project, activeFile: File?) {
    val file = activeFile ?: return
    val ext = file.extension.lowercase()
    val candidates = when (ext) {
        in setOf("c", "cpp", "cc", "cxx", "c++", "m", "mm", "cu") ->
            listOf("hpp", "h", "hxx", "hh", "cuh")

        in setOf("h", "hh", "hpp", "hxx", "h++", "cuh") ->
            listOf("cpp", "c", "cc", "cxx", "mm", "m", "cu")

        else -> emptyList()
    }
    val parent = file.parentFile ?: return
    val base = file.nameWithoutExtension
    val match = candidates.asSequence()
        .map { parent.resolve("$base.$it") }
        .firstOrNull { it.isFile }
        ?: run {
            val includeDir = project.root.resolve("include")
            val srcDir = project.root.resolve("src")
            candidates.asSequence()
                .flatMap { candExt ->
                    sequenceOf(
                        includeDir.resolve("$base.$candExt"),
                        srcDir.resolve("$base.$candExt")
                    )
                }
                .firstOrNull { it.isFile }
        }
    val workspace = context.services.get(IdeServices.WORKSPACE)
    if (match != null && workspace?.openFile(match) == true) {
        return
    }
    context.services.get(IdeServices.USER_INTERACTION)?.notify(
        message = "No matching header/source found for ${file.name}",
        severity = NotificationSeverity.INFO
    )
}

private class ClangdEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.clangd.editorActions"
    override val displayName = "C/C++ Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in CLANGD_EXTENSIONS) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.switchHeaderSource",
                label = "Switch Header/Source",
                description = "Open corresponding header or source file",
                placement = EditorActionPlacement.OVERFLOW
            ) { ctx ->
                switchHeaderSource(context, ctx.project, ctx.file)
            }
        )
    }
}

private class ClangFormatProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : EditorFormatterProvider {
    override val id = "org.cosmicide.plugins.clangd.formatter"
    override val displayName = "clang-format"
    override val description = "Formats C, C++, Objective-C, and CUDA files with clang-format"
    override val priority = 300

    private val availabilityCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    override fun supports(request: EditorFormatterRequest): Boolean =
        context.settings.getBoolean("enableFormatter", true) &&
                request.file.extension.lowercase() in CLANGD_EXTENSIONS

    override fun format(request: EditorFormatterRequest): EditorFormatterResult = runBlocking {
        formatAsync(request)
    }

    override suspend fun formatAsync(request: EditorFormatterRequest): EditorFormatterResult {
        if (!context.settings.getBoolean("enableFormatter", true)) {
            return EditorFormatterResult(request.text)
        }
        val workDir = request.project?.root ?: request.file.parentFile ?: File("/")
        val cacheKey = runCatching { workDir.canonicalFile.path }.getOrDefault(workDir.absolutePath)
        val now = System.currentTimeMillis()
        val available = availabilityCache[cacheKey]?.takeIf { now - it.first < 30_000L }?.second
            ?: commands.isCommandAvailable("clang-format", workDir).also {
                availabilityCache[cacheKey] = now to it
            }
        if (!available) return EditorFormatterResult(request.text)

        val fallbackStyle = context.settings.getString("clangFormatFallbackStyle", "LLVM")
        val tempFile =
            context.storage.resolveCache("clangfmt-${System.nanoTime()}.${request.file.extension}")
        return withContext(Dispatchers.IO) {
            try {
                tempFile.parentFile?.mkdirs()
                tempFile.writeText(request.text)
                val result = commands.execute(
                    CommandRequest(
                        command = "clang-format",
                        arguments = listOf(
                            "--assume-filename=${request.file.absolutePath}",
                            "--fallback-style=$fallbackStyle",
                            "-i",
                            tempFile.absolutePath
                        ),
                        workingDirectory = workDir
                    )
                )
                if (result.successful) EditorFormatterResult(tempFile.readText()) else EditorFormatterResult(
                    request.text
                )
            } finally {
                runCatching { tempFile.delete() }
            }
        }
    }
}

private class ClangdServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger,
    private val queries: Map<String, String>
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.clangd.lsp"
    override val displayName = "Clangd language support"
    override val description = "C, C++, Objective-C, and CUDA intelligence powered by clangd"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        context.settings.getBoolean("enableLsp", true) &&
                request.extension.lowercase() in CLANGD_EXTENSIONS

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        val args = buildList {
            if (context.settings.getBoolean("backgroundIndex", true)) add("--background-index")
            if (context.settings.getBoolean("clangTidy", true)) add("--clang-tidy")
            add("--completion-style=${context.settings.getString("completionStyle", "detailed")}")
            add("--header-insertion=${context.settings.getString("headerInsertion", "iwyu")}")
            val extra = context.settings.getString("extraClangdArgs", "").trim()
            if (extra.isNotEmpty()) addAll(extra.split(Regex("\\s+")))
        }
        return LspServerDefinition(
            id = id,
            fileExtensions = CLANGD_EXTENSIONS,
            displayName = "clangd",
            connectionFactory = { ClangdConnection(processes, it, args, logger) },
            treeSitterHighlightQueries = queries,
            enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = true,
            initializationTimeoutMillis = 120_000
        )
    }
}

private class ClangdConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val args: List<String>,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "clangd connection has already started" }
        process = processes.start(
            CommandRequest(
                command = "clangd",
                arguments = args,
                workingDirectory = request.project.root,
                environment = mapOf("COSMIC_PROJECT_ROOT" to request.project.root.absolutePath)
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("clangd started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "clangd has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "clangd has not started" }.inputStream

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
            }.onFailure { logger.warn("clangd stderr logger stopped", it) }
        }.apply {
            name = "Clangd-Stderr"
            isDaemon = true
            start()
        }
    }
}

private val CLANGD_EXTENSIONS = setOf(
    "c", "i", "cpp", "cc", "cxx", "c++", "cp", "cppm", "ccm", "cxxm", "c++m",
    "h", "hh", "hpp", "hxx", "h++", "ii", "ino", "inl",
    "ipp", "ixx", "tcc", "tpp", "txx", "m", "mm", "cu", "cuh"
)

private val CLANGD_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm clang lldb
""".trimIndent()
