package org.cosmicide.plugins.java

import kotlinx.coroutines.flow.map
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorContextMenuContext
import org.cosmicide.editor.EditorContextMenuItem
import org.cosmicide.editor.EditorContextMenuProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.LspServerConnection
import org.cosmicide.editor.LspServerDefinition
import org.cosmicide.editor.LspServerProvider
import org.cosmicide.editor.LspServerRequest
import org.cosmicide.editor.TreeSitterGrammarProvider
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.plugin.api.HostPlatformServices
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.OperationMessageKind
import org.cosmicide.project.OperationReporter
import org.cosmicide.project.OperationUpdate
import org.cosmicide.project.Project
import org.cosmicide.project.ProjectAction
import org.cosmicide.project.ProjectActionProvider
import org.cosmicide.project.ProjectActionRequest
import org.cosmicide.project.ProjectActionResult
import org.cosmicide.project.ProjectCommand
import org.cosmicide.project.ProjectCommandKind
import org.cosmicide.project.ProjectCommandProvider
import org.cosmicide.project.ProjectExtensionPoints
import org.cosmicide.project.ProjectTask
import org.cosmicide.project.ProjectTaskProvider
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
import java.util.concurrent.ConcurrentHashMap

class JavaPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.java"
) {

    @Volatile
    private var pluginDir: String? = null

    override val setupActions: List<PluginSetupAction>
        get() {
            val baseDir = pluginDir ?: "\$HOME/.local/share/cosmicide/java"
            return listOf(
                PluginSetupAction(
                    id = "org.cosmicide.plugins.java.installLSP",
                    label = "Install Java LSP",
                    command = $$"""
                        set -e
                        if [ ! -f "$HOME/.sdkman/bin/sdkman-init.sh" ]; then
                            curl -s "https://get.sdkman.io" | bash
                        fi
                        if [ -f "$HOME/.sdkman/etc/config" ]; then
                            sed -i -e 's/sdkman_auto_answer=false/sdkman_auto_answer=true/g' "$HOME/.sdkman/etc/config" 2>/dev/null || true
                        fi
                        export SDKMAN_DIR="$HOME/.sdkman"
                        . "$HOME/.sdkman/bin/sdkman-init.sh"
                        sdk install java < /dev/null || true
                        rm -rf "$$baseDir/jdtls"
                        mkdir -p "$$baseDir/jdtls"
                        curl -fL https://download.eclipse.org/jdtls/snapshots/jdt-language-server-latest.tar.gz | unpigz | tar -x -C "$$baseDir/jdtls"
                    """.trimIndent(),
                    description = "Install Java JDK and Eclipse JDT Language Server."
                )
            )
        }

    override fun activate(context: PluginContext) {
        val processService = context.services.require(IdeServices.TOOL_PROCESS)

        pluginDir = context.services.require(HostPlatformServices.PLUGIN_DIRECTORY).absolutePath

        val javaTreeSitterPointer = runCatching { JavaTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Java Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.java.treesitter",
            displayName = "Java Tree-sitter highlighting",
            languageId = "java",
            highlightQuery = JavaTreeSitterGrammarProvider.highlightQuery,
            languagePointer = javaTreeSitterPointer,
            priority = 350,
            "java"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = JavaServerProvider(
                processService, context, context.logger
            ),
            priority = 350
        )
        val javaDapDescriptor = mapOf<String, Any?>(
            "id" to "org.cosmicide.plugins.java.dap",
            "displayName" to "Java Debugger (JDB / JDWP DAP)",
            "adapterType" to "java",
            "priority" to 350,
            "fileExtensions" to setOf("java"),
            "defaultProgram" to "\${file}",
            "commandResolver" to { project: Project, _: File? ->
                val storageDir = context.services.get(PluginStorage.KEY)?.cacheDir
                    ?: project.root.resolve(".cosmic/cache")
                val script = JavaDapBridge.ensureScript(storageDir)
                CommandRequest(
                    command = "python3",
                    arguments = listOf("-u", script.absolutePath),
                    workingDirectory = project.root
                )
            }
        )
        context.register(
            point = ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java),
            extension = javaDapDescriptor,
            priority = 350
        )
        context.events.emit("dap.adapter.register", javaDapDescriptor)
        context.registerDisposable {
            context.events.emit("dap.adapter.unregister", mapOf("id" to javaDapDescriptor["id"]))
            javaProjectCache.clear()
        }
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = JavaProjectCommandProvider(context),
            priority = 320
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = JavaProjectTaskProvider(context),
            priority = 320
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = JavaProjectActionProvider(commandService, context),
            priority = 320
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = JavaRunConfigurationProvider(context),
            priority = 320
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = JavaEditorActionProvider(context),
            priority = 320
        )
        context.register(
            point = EditorExtensionPoints.CONTEXT_MENU_PROVIDER,
            extension = JavaContextMenuProvider(context),
            priority = 320
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.java.settings",
            label = "Java (JDT LS)",
            description = "Configure Eclipse JDT Language Server memory, hints, and javac release target"
        ) {
            section("Language Server (JDT LS)") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable JDT LS language server",
                        summary = "Provide diagnostics, completion, and refactoring via Eclipse JDT LS",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLombok",
                        title = "Enable Lombok annotation processing",
                        summary = "Enable Eclipse JDT LS Lombok support for @Data/@Builder projects",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "jdtlsHeapMb",
                        title = "JDT LS max heap size",
                        summary = "Maximum JVM memory (-Xmx) allocated to Eclipse JDT LS",
                        defaultValue = 1024,
                        minValue = 512,
                        maxValue = 4096,
                        step = 256,
                        unitSuffix = " MB"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableInlayHints",
                        title = "Parameter & type inlay hints",
                        summary = "Display inline parameter name hints in Java files",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableSignatureHelp",
                        title = "Signature help",
                        summary = "Show method parameter info popups while typing",
                        defaultValue = true
                    )
                )
            }
            section("Standalone Compilation") {
                add(
                    PluginSettingSpec.Choice(
                        key = "javacRelease",
                        title = "Javac --release target",
                        summary = "Target Java release for standalone Java projects",
                        defaultValue = "auto",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "auto",
                                "Default JDK",
                                "Use installed JDK default"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "17",
                                "Java 17",
                                "Compile with --release 17"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "21",
                                "Java 21",
                                "Compile with --release 21"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "25",
                                "Java 25",
                                "Compile with --release 25"
                            )
                        )
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.java.statusBar",
            displayName = "Java Status"
        ) { statusContext ->
            val isJava = statusContext.activeFile?.extension.equals("java", ignoreCase = true) ||
                    isStandaloneJavaProject(statusContext.project.root)
            if (!isJava) return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            context.settings.observeInt("jdtlsHeapMb", 1024).map { heapMb ->
                StatusBarItem(
                    id = "java.status",
                    text = "Java · JDT LS (${heapMb}MB)",
                    icon = "code",
                    tooltip = "Click for Java tools and JDT LS actions",
                    alignment = StatusBarAlignment.END,
                    priority = 140,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Java Tools",
                                items = listOf(
                                    QuickPickItem(
                                        "compile",
                                        "Compile Java Project",
                                        "Run javac on standalone Java sources"
                                    ),
                                    QuickPickItem(
                                        "clearCache",
                                        "Clear JDT LS Cache",
                                        "Remove cached Eclipse workspace metadata"
                                    )
                                ),
                                placeholder = "Select a Java action…"
                            ) ?: return@launch
                            when (picked.id) {
                                "compile" -> runInTerminal(
                                    context,
                                    "Compile Java",
                                    statusContext.project.root,
                                    javaCompileCommand(context)
                                )

                                "clearCache" -> {
                                    val cleared = clearJdtlsCache(context)
                                    ui.notify(
                                        if (cleared) "Cleared JDT LS cache" else "No JDT LS cache found",
                                        NotificationSeverity.INFO
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.java.ideCommands",
            displayName = "Java Commands",
            description = "Command Palette actions for Java projects"
        ) { cmdContext ->
            val project = cmdContext.project
            buildList {
                add(
                    IdeCommand(
                        id = "org.cosmicide.plugins.java.cmd.clearCache",
                        title = "Java: Clear JDT LS Cache",
                        category = "Java",
                        description = "Delete cached JDT LS Eclipse workspace metadata"
                    ) {
                        val cleared = clearJdtlsCache(context)
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            if (cleared) "Cleared JDT LS workspace cache" else "JDT LS cache is already clean",
                            NotificationSeverity.INFO
                        )
                    }
                )
                if (project != null && isStandaloneJavaProject(project.root)) {
                    val mainClasses = discoverJavaMainClasses(project.root)
                    val compileCmd = javaCompileCommand(context)
                    add(
                        IdeCommand(
                            id = "org.cosmicide.plugins.java.cmd.compile",
                            title = "Java: Compile Project",
                            category = "Java",
                            description = "Compile Java sources into build/classes",
                            execute = { ctx ->
                                val activeProject = ctx.project ?: return@IdeCommand
                                runInTerminal(
                                    context,
                                    "Compile Java",
                                    activeProject.root,
                                    compileCmd
                                )
                            }
                        )
                    )
                    if (mainClasses.isNotEmpty()) {
                        val primaryMain = mainClasses.first()
                        add(
                            IdeCommand(
                                id = "org.cosmicide.plugins.java.cmd.run",
                                title = "Java: Run $primaryMain",
                                category = "Java",
                                description = "Compile and run $primaryMain",
                                execute = { ctx ->
                                    val activeProject = ctx.project ?: return@IdeCommand
                                    runInTerminal(
                                        context,
                                        "Run $primaryMain",
                                        activeProject.root,
                                        "$compileCmd && java -cp build/classes $primaryMain"
                                    )
                                }
                            )
                        )
                    }
                }
            }
        }

        context.logger.info("Java language and DAP debugger support registered")
    }
}

private fun runInTerminal(
    context: PluginContext,
    title: String,
    workingDir: File,
    shellCommand: String
) {
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val opened = terminal?.openTerminal(
        title = title,
        workingDirectory = workingDir,
        command = "sh",
        arguments = listOf("-c", shellCommand)
    ) == true
    if (!opened) {
        ui?.notify("Terminal service unavailable for $title", NotificationSeverity.WARNING)
    }
}

private class JavaServerProvider(
    private val processes: ToolProcessService,
    private val pluginContext: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {

    override val id = "org.cosmicide.plugins.java.lsp"
    override val displayName = "Java language support"
    override val description = "Java editing powered by Eclipse JDT Language Server"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean {
        return pluginContext.settings.getBoolean("enableLsp", true) &&
                request.extension.equals("java", ignoreCase = true)
    }

    override fun createDefinition(
        request: LspServerRequest
    ): LspServerDefinition {
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("java"),
            displayName = "JDT LS",
            connectionFactory = {
                JdtServerConnection(processes, it, pluginContext, logger)
            },
            treeSitterHighlightQuery = JavaTreeSitterGrammarProvider.highlightQuery,
            enableInlayHints = pluginContext.settings.getBoolean("enableInlayHints", true),
            enableSignatureHelp = pluginContext.settings.getBoolean("enableSignatureHelp", true),
            initializationTimeoutMillis = 120_000
        )
    }
}

private object JavaTreeSitterNative {
    private const val LIBRARY = "java_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object JavaTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.java.treesitter"
    override val displayName = "Java Tree-sitter highlighting"
    override val languageId = "java"
    override val fileExtensions = listOf("java")
    override val highlightQuery: String by lazy {
        JavaPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: JavaPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Java highlights.scm not found")
    }
}

private class JdtServerConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val pluginContext: PluginContext,
    private val logger: PluginLogger
) : LspServerConnection {

    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) {
            "JDT LS connection has already started"
        }

        val pluginRoot = pluginContext.services.require(HostPlatformServices.PLUGIN_DIRECTORY)

        val jdtlsDir = pluginRoot.resolve("jdtls")
        val launcherJar = findEquinoxLauncher(jdtlsDir)
            ?: error("Equinox launcher not found in ${jdtlsDir.resolve("plugins")}")

        val workspaceId =
            "${request.project.name}-${request.project.root.absolutePath.hashCode().toUInt()}"

        val configurationDir =
            pluginRoot.resolve("cache/jdtls-config/$workspaceId").apply { mkdirs() }

        val workspaceDir =
            pluginRoot.resolve("cache/jdtls-workspace/$workspaceId").apply { mkdirs() }

        // Clean up stale .snap files from previous abrupt shutdowns or hard crashes
        // so Eclipse JDT-LS starts clean without attempting corrupted snapshot recovery
        val resourcesDir = workspaceDir.resolve(".metadata/.plugins/org.eclipse.core.resources")
        if (resourcesDir.exists()) {
            try {
                resourcesDir.listFiles()?.filter { it.extension == "snap" }?.forEach { snapFile ->
                    snapFile.delete()
                }
            } catch (_: Throwable) {
            }
        }

        val heapMb = pluginContext.settings.getInt("jdtlsHeapMb", 1024).coerceIn(512, 4096)
        val enableLombok = pluginContext.settings.getBoolean("enableLombok", false)

        process = processes.start(
            CommandRequest(
                command = "java", arguments = listOf(
                    "-Djdk.xml.maxGeneralEntitySizeLimit=0",
                    "-Djdk.xml.totalEntitySizeLimit=0",
                    "-Djdk.lang.Process.launchMechanism=FORK",
                    "-Declipse.application=org.eclipse.jdt.ls.core.id1",
                    "-Dosgi.bundles.defaultStartLevel=4",
                    "-Declipse.product=org.eclipse.jdt.ls.core.product",
                    "-Dlog.level=WARNING",
                    "-Xms256m",
                    "-Xmx${heapMb}m",
                    "-XX:+UseG1GC",
                    "-XX:+TieredCompilation",
                    "-XX:TieredStopAtLevel=1",
                    "-Dorg.eclipse.jdt.ls.lombok.support=$enableLombok",
                    "--add-modules=ALL-SYSTEM",
                    "--add-opens",
                    "java.base/java.util=ALL-UNNAMED",
                    "--add-opens",
                    "java.base/java.lang=ALL-UNNAMED",
                    "-Dosgi.checkConfiguration=false",
                    "-Dosgi.sharedConfiguration.area=${jdtlsDir.resolve("config_linux")}",
                    "-Dosgi.sharedConfiguration.area.readOnly=true",
                    "-Dosgi.configuration.cascaded=true",
                    "-jar",
                    launcherJar.absolutePath,
                    "-configuration",
                    configurationDir.absolutePath,
                    "-data",
                    workspaceDir.absolutePath
                ), workingDirectory = request.project.root, environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ), redirectErrorStream = false
        ).also {
            drainStderr(it.errorStream)
            logger.info("JDT LS started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) {
            "JDT LS has not started"
        }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) {
            "JDT LS has not started"
        }.inputStream

    override val isClosed: Boolean
        get() = process?.isAlive != true

    @Synchronized
    override fun close() {
        val p = process ?: return
        process = null
        try { p.outputStream.close() } catch (_: Throwable) {}
        try { p.inputStream.close() } catch (_: Throwable) {}
        try { p.errorStream.close() } catch (_: Throwable) {}
        if (p.isAlive) {
            val exited =
                runCatching { p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(
                    false
                )
            if (!exited && p.isAlive) {
                p.destroy()
                if (runCatching {
                        !p.waitFor(
                            2,
                            java.util.concurrent.TimeUnit.SECONDS
                        )
                    }.getOrDefault(true) && p.isAlive) {
                    p.destroyForcibly()
                }
            }
        }
    }

    private fun drainStderr(stderr: InputStream) {
        Thread {
            try {
                stderr.bufferedReader().useLines { lines ->
                    lines.forEach(logger::debug)
                }
            } catch (_: Throwable) {
            }
        }.apply {
            name = "JDTLS-Stderr"
            isDaemon = true
            start()
        }
    }
}

private fun findEquinoxLauncher(jdtlsDir: File): File? {
    return jdtlsDir.resolve("plugins").listFiles()?.firstOrNull {
        it.name.startsWith("org.eclipse.equinox.launcher_") && it.extension == "jar"
    }
}

private const val JAVA_COMPILE_CMD =
    "mkdir -p build/classes && find . -name '*.java' -not -path './build/*' -not -path './.*' -print0 | xargs -0 javac -d build/classes"

private val JAVA_PACKAGE_REGEX =
    Regex("""^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;""", RegexOption.MULTILINE)
private val JAVA_MAIN_METHOD_REGEX = Regex("""\bpublic\s+static\s+void\s+main\s*\(\s*String""")

private fun hasManagedBuildTool(root: File): Boolean =
    root.resolve("build.gradle").isFile ||
            root.resolve("build.gradle.kts").isFile ||
            root.resolve("gradlew").isFile ||
            root.resolve("pom.xml").isFile ||
            root.resolve("build.xml").isFile

private fun findStandaloneJavaFiles(root: File): List<File> =
    root.walkTopDown()
        .onEnter { dir ->
            dir == root || (dir.name !in setOf(
                "build",
                "out",
                ".git",
                ".gradle",
                ".idea",
                ".cosmic"
            ) && !dir.name.startsWith("."))
        }
        .filter { it.isFile && it.extension.equals("java", ignoreCase = true) }
        .toList()

private data class JavaProjectCacheEntry(
    val stampMs: Long,
    val standalone: Boolean,
    val mainClasses: List<String>
)

private val javaProjectCache = ConcurrentHashMap<String, JavaProjectCacheEntry>()

private fun javaProjectSnapshot(root: File): JavaProjectCacheEntry {
    val key = runCatching { root.canonicalFile.path }.getOrDefault(root.absolutePath)
    val now = System.currentTimeMillis()
    javaProjectCache[key]?.takeIf { now - it.stampMs < 4_000L }?.let { return it }
    val standalone = !hasManagedBuildTool(root) && findStandaloneJavaFiles(root).isNotEmpty()
    val mainClasses = if (standalone) {
        findStandaloneJavaFiles(root).mapNotNull { file ->
            val content = runCatching { file.readText() }.getOrNull() ?: return@mapNotNull null
            if (!JAVA_MAIN_METHOD_REGEX.containsMatchIn(content)) return@mapNotNull null
            val pkg = JAVA_PACKAGE_REGEX.find(content)?.groupValues?.get(1)
            val className = file.nameWithoutExtension
            if (pkg.isNullOrBlank()) className else "$pkg.$className"
        }.distinct()
    } else {
        emptyList()
    }
    return JavaProjectCacheEntry(now, standalone, mainClasses).also {
        javaProjectCache[key] = it
    }
}

private fun isStandaloneJavaProject(root: File): Boolean = javaProjectSnapshot(root).standalone

private fun discoverJavaMainClasses(root: File): List<String> = javaProjectSnapshot(root).mainClasses

private fun javaCompileCommand(context: PluginContext): String {
    val release = context.settings.getString("javacRelease", "auto")
    val releaseFlag =
        if (release != "auto" && release.all(Char::isDigit)) "--release $release " else ""
    return "mkdir -p build/classes && find . -name '*.java' -not -path './build/*' -not -path './.*' -print0 | xargs -r -0 javac ${releaseFlag}-d build/classes"
}

private fun clearJdtlsCache(context: PluginContext): Boolean {
    val pluginRoot = context.services.get(HostPlatformServices.PLUGIN_DIRECTORY) ?: return false
    val cacheDir = pluginRoot.resolve("cache")
    if (!cacheDir.exists()) return false
    return cacheDir.deleteRecursively()
}

private fun mainClassNameForFile(file: File): String? {
    if (!file.isFile || !file.extension.equals("java", ignoreCase = true)) return null
    val content = runCatching { file.readText() }.getOrNull() ?: return null
    if (!JAVA_MAIN_METHOD_REGEX.containsMatchIn(content)) return null
    val pkg = JAVA_PACKAGE_REGEX.find(content)?.groupValues?.get(1)
    val className = file.nameWithoutExtension
    return if (pkg.isNullOrBlank()) className else "$pkg.$className"
}

private class JavaProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.java.commands"
    override val displayName = "Java commands"
    override val description = "Compile and run standalone Java projects"

    override fun commands(project: Project): List<ProjectCommand> {
        val root = project.root
        if (!isStandaloneJavaProject(root)) return emptyList()

        val mainClasses = discoverJavaMainClasses(root)
        val compileCmd = javaCompileCommand(context)

        return buildList {
            if (mainClasses.isNotEmpty()) {
                val primaryMain = mainClasses.first()
                add(
                    ProjectCommand(
                        id = "$id.run",
                        label = "Run $primaryMain",
                        command = "$compileCmd && java -cp build/classes $primaryMain",
                        description = "Compile and run $primaryMain",
                        kind = ProjectCommandKind.RUN
                    )
                )
            }
            add(
                ProjectCommand(
                    id = "$id.compile",
                    label = "Compile Java",
                    command = compileCmd,
                    description = "Compile Java sources into build/classes",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.clean",
                    label = "Clean Java Build",
                    command = "rm -rf build/classes",
                    description = "Remove compiled Java class files",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private class JavaProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.java.tasks"
    override val displayName = "Java Tasks"
    override val description = "Compile and run tasks for standalone Java projects"

    override fun supports(project: Project): Boolean = isStandaloneJavaProject(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val compileCmd = javaCompileCommand(context)
        return buildList {
            add(
                ProjectTask(
                    "$id.compile",
                    "Compile Java",
                    compileCmd,
                    "Compile all Java files",
                    "Build"
                )
            )
            discoverJavaMainClasses(project.root).forEach { mainClass ->
                add(
                    ProjectTask(
                        id = "$id.run.${mainClass.replace('.', '_')}",
                        label = "Run $mainClass",
                        command = "$compileCmd && java -cp build/classes '${mainClass.replace("'", "'\"'\"'")}'",
                        description = "Compile and run $mainClass",
                        group = "Run"
                    )
                )
            }
            add(
                ProjectTask(
                    "$id.clean",
                    "Clean",
                    "rm -rf build/classes",
                    "Remove build/classes",
                    "Lifecycle"
                )
            )
        }
    }
}

private class JavaProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.java.actions"
    override val displayName = "Java Actions"
    override val description = "Compile or clean standalone Java projects"

    override fun actions(project: Project): List<ProjectAction> {
        if (!isStandaloneJavaProject(project.root)) return emptyList()
        return listOf(
            ProjectAction(
                "compile",
                "Java: Compile",
                "Compile all Java sources into build/classes"
            ),
            ProjectAction("clean", "Java: Clean build/classes", "Delete compiled Java classes")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        return when (request.actionId) {
            "compile" -> {
                val cmd = javaCompileCommand(context)
                reporter.report(OperationUpdate("Compiling Java sources…\n"))
                val res = commands.execute(
                    CommandRequest(
                        "sh",
                        listOf("-c", cmd),
                        request.project.root
                    )
                ) { chunk ->
                    reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
                }
                check(res.successful) { "javac failed (${res.exitCode})" }
                ProjectActionResult("Java compilation succeeded", refreshProject = true)
            }

            "clean" -> {
                request.project.root.resolve("build/classes").deleteRecursively()
                ProjectActionResult("Cleaned build/classes", refreshProject = true)
            }

            else -> error("Unsupported Java action: ${request.actionId}")
        }
    }
}

private class JavaEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.java.editorActions"
    override val displayName = "Java File Actions"
    override val description = "Run the current standalone Java file with a main method"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || !isStandaloneJavaProject(project.root)) return emptyList()
        val mainClass = mainClassNameForFile(file) ?: return emptyList()
        return listOf(
            EditorAction(
                id = "$id.runFile",
                label = "Run ${file.nameWithoutExtension}.main",
                description = "Compile and run $mainClass",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                val cmd = "${javaCompileCommand(context)} && java -cp build/classes '${mainClass.replace("'", "'\"'\"'")}'"
                runInTerminal(context, "Run $mainClass", ctx.project.root, cmd)
            }
        )
    }
}

private class JavaContextMenuProvider(
    private val context: PluginContext
) : EditorContextMenuProvider {
    override val id = "org.cosmicide.plugins.java.contextMenu"
    override val displayName = "Java Context Menu"

    override fun menuItems(context: EditorContextMenuContext): List<EditorContextMenuItem> {
        if (!isStandaloneJavaProject(context.project.root)) return emptyList()
        val mainClass = mainClassNameForFile(context.file) ?: return emptyList()
        return listOf(
            EditorContextMenuItem(
                id = "$id.runMain",
                label = "Run $mainClass"
            ) { ctx ->
                val cmd = "${javaCompileCommand(this.context)} && java -cp build/classes '${mainClass.replace("'", "'\"'\"'")}'"
                runInTerminal(this.context, "Run $mainClass", ctx.project.root, cmd)
            }
        )
    }
}

private class JavaRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.java.runConfigurations"
    override val displayName = "Java Run Configurations"
    override val description = "Runnable main classes in standalone Java projects"

    override fun supports(project: Project): Boolean =
        isStandaloneJavaProject(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        val compileCmd = javaCompileCommand(context)
        return discoverJavaMainClasses(project.root).map { mainClass ->
            RunConfiguration(
                id = "$id.${mainClass.replace('.', '_')}",
                name = "Java: $mainClass",
                command = "$compileCmd && java -cp build/classes $mainClass",
                workingDirectory = project.root,
                description = "Compile and run $mainClass",
                supportsDebug = true
            )
        }
    }
}
