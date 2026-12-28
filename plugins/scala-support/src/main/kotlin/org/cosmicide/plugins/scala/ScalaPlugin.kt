package org.cosmicide.plugins.scala

import kotlinx.coroutines.flow.map
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.LspServerConnection
import org.cosmicide.editor.LspServerDefinition
import org.cosmicide.editor.LspServerProvider
import org.cosmicide.editor.LspServerRequest
import org.cosmicide.editor.TreeSitterGrammarProvider
import org.cosmicide.editor.registerTreeSitterGrammar
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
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
import java.util.concurrent.ConcurrentHashMap

class ScalaPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.scala",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.scala.installTools",
            label = "Install Scala tools",
            command = SCALA_INSTALL_COMMAND,
            description = "Install Metals, sbt, and Scala CLI with Coursier."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val processes = context.services.require(IdeServices.TOOL_PROCESS)
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)

        val scalaTreeSitterPointer = runCatching { ScalaTreeSitterNative.languagePointer() }
            .onFailure { error ->
                context.logger.warn("Scala Tree-sitter grammar could not be loaded", error)
            }
            .getOrDefault(0L)
        context.registerTreeSitterGrammar(
            id = "org.cosmicide.plugins.scala.treesitter",
            displayName = "Scala Tree-sitter highlighting",
            languageId = "scala",
            highlightQuery = ScalaTreeSitterGrammarProvider.highlightQuery,
            languagePointer = scalaTreeSitterPointer,
            priority = 350,
            "scala",
            "sc",
            "sbt",
            "mill"
        )
        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = MetalsServerProvider(processes, context, context.logger),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = ScalaProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = ScalaProjectCreationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = ScalaProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = ScalaProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = ScalaRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = ScalaProjectActionProvider(commands, context),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            extension = ScalaEditorActionProvider(context),
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.scala.settings",
            label = "Scala (Metals)",
            description = "Configure Metals language server and Scala build tool preferences"
        ) {
            section("Metals Language Server") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableLsp",
                        title = "Enable Metals language server",
                        summary = "Use Metals LSP for Scala completions, diagnostics, and navigation",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "metalsHeapMb",
                        title = "Metals max heap size",
                        summary = "Maximum JVM memory (-Xmx) allocated to Metals",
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
                        title = "Type & parameter inlay hints",
                        summary = "Display inferred types and parameter hints from Metals",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "enableSignatureHelp",
                        title = "Signature help",
                        summary = "Show Scala method signature popups",
                        defaultValue = true
                    )
                )
            }
            section("Build Tool") {
                add(
                    PluginSettingSpec.Choice(
                        key = "preferredBuildTool",
                        title = "Preferred build tool",
                        summary = "Override automatic build tool detection for Scala projects",
                        defaultValue = "auto",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "auto",
                                "Auto-detect",
                                "Detect sbt, Gradle, Maven, Mill, or Scala CLI"
                            ),
                            PluginSettingSpec.ChoiceOption("sbt", "sbt", "Always use sbt"),
                            PluginSettingSpec.ChoiceOption(
                                "scala-cli",
                                "Scala CLI",
                                "Always use scala-cli"
                            ),
                            PluginSettingSpec.ChoiceOption("mill", "Mill", "Always use Mill"),
                            PluginSettingSpec.ChoiceOption("gradle", "Gradle", "Always use Gradle"),
                            PluginSettingSpec.ChoiceOption("maven", "Maven", "Always use Maven")
                        )
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.scala.statusBar",
            displayName = "Scala Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!ScalaProjectTypeProvider.supports(project.root)) {
                return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            }
            context.settings.observeString("preferredBuildTool", "auto").map { pref ->
                val tool = resolveScalaBuildTool(project.root, pref)
                StatusBarItem(
                    id = "scala.status",
                    text = "Scala · ${tool.displayName}",
                    icon = "code",
                    tooltip = "Click to run Scala build operations",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Scala (${tool.displayName})",
                                items = tool.operations.map { (op, label) ->
                                    QuickPickItem(op, label, tool.command(op))
                                },
                                placeholder = "Select a Scala operation…"
                            ) ?: return@launch
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = "Scala: ${picked.label}",
                                workingDirectory = project.root,
                                command = "sh",
                                arguments = listOf("-c", tool.command(picked.id))
                            )
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.scala.ideCommands",
            displayName = "Scala Commands",
            description = "Command Palette actions for Scala projects"
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!ScalaProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()
            val tool = resolveScalaBuildTool(
                project.root,
                context.settings.getString("preferredBuildTool", "auto")
            )

            fun scalaCommand(
                operation: String,
                title: String,
                description: String
            ) = IdeCommand(
                id = "org.cosmicide.plugins.scala.cmd.$operation",
                title = title,
                category = "Scala",
                description = description,
                isEnabled = { ctx -> ctx.project?.let { ScalaProjectTypeProvider.supports(it.root) } == true },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val activeTool = resolveScalaBuildTool(
                        activeProject.root,
                        context.settings.getString("preferredBuildTool", "auto")
                    )
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        command = "sh",
                        arguments = listOf("-c", activeTool.command(operation))
                    ) == true
                    if (!opened) {
                        ui?.notify(
                            "Terminal service unavailable for $title",
                            NotificationSeverity.WARNING
                        )
                    }
                }
            )

            buildList {
                add(
                    scalaCommand(
                        "resolve",
                        "Scala: Resolve Dependencies",
                        "Resolve dependencies with ${tool.displayName}"
                    )
                )
                add(scalaCommand("build", "Scala: Build", "Build project with ${tool.displayName}"))
                if (hasRunnableScalaSource(project.root)) {
                    add(scalaCommand("run", "Scala: Run", "Run project with ${tool.displayName}"))
                }
                add(scalaCommand("test", "Scala: Test", "Run tests with ${tool.displayName}"))
                add(scalaCommand("clean", "Scala: Clean", "Clean outputs with ${tool.displayName}"))
            }
        }

        context.logger.info("Scala language, project, and Metals support registered")
    }
}

private class MetalsServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val logger: PluginLogger
) : LspServerProvider {
    override val id = "org.cosmicide.plugins.scala.metals"
    override val displayName = "Scala language support"
    override val description = "Scala editing powered by Metals"
    override val priority = 350

    override fun supports(request: LspServerRequest): Boolean =
        context.settings.getBoolean("enableLsp", true) &&
            request.extension.lowercase() in SCALA_FILE_EXTENSIONS

    override fun createDefinition(request: LspServerRequest) = LspServerDefinition(
        id = id,
        fileExtensions = SCALA_FILE_EXTENSIONS,
        displayName = "Metals",
        connectionFactory = { MetalsServerConnection(processes, context, it, logger) },
        treeSitterHighlightQuery = ScalaTreeSitterGrammarProvider.highlightQuery,
        enableInlayHints = context.settings.getBoolean("enableInlayHints", true),
        enableSignatureHelp = context.settings.getBoolean("enableSignatureHelp", true),
        initializationTimeoutMillis = 120_000
    )
}

private object ScalaTreeSitterNative {
    private const val LIBRARY = "scala_treesitter"

    init {
        System.loadLibrary(LIBRARY)
    }

    @JvmStatic
    external fun languagePointer(): Long
}

private object ScalaTreeSitterGrammarProvider : TreeSitterGrammarProvider {
    override val id = "org.cosmicide.plugins.scala.treesitter"
    override val displayName = "Scala Tree-sitter highlighting"
    override val languageId = "scala"
    override val fileExtensions = SCALA_FILE_EXTENSIONS.toList()
    override val highlightQuery: String by lazy {
        ScalaPlugin::class.java.classLoader?.getResourceAsStream("tree-sitter/highlights.scm")
            ?.bufferedReader()?.use { it.readText() }
            ?: ScalaPlugin::class.java.getResourceAsStream("/tree-sitter/highlights.scm")
                ?.bufferedReader()?.use { it.readText() }
            ?: error("Scala highlights.scm not found")
    }
}

private class MetalsServerConnection(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val request: LspServerRequest,
    private val logger: PluginLogger
) : LspServerConnection {
    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "Metals connection has already started" }
        val heapMb = context.settings.getInt("metalsHeapMb", 1024).coerceIn(512, 4096)
        process = processes.start(
            CommandRequest(
                command = "metals",
                workingDirectory = request.project.root,
                environment = mapOf(
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath,
                    "JAVA_OPTS" to "-Xmx${heapMb}m"
                )
            ),
            redirectErrorStream = false
        ).also { started ->
            drainStderr(started.errorStream)
            logger.info("Metals started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "Metals has not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "Metals has not started" }.inputStream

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
                logger.warn("Metals stderr logger stopped", it)
            }
        }.apply {
            name = "Metals-Stderr"
            isDaemon = true
            start()
        }
    }
}

private object ScalaProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.scala.projectType"
    override val displayName = "Scala projects"
    override val description = "Recognizes Scala build files and source layouts"
    override val languageName = "Scala"
    override val fileExtension = "scala"

    override fun supports(projectRoot: File): Boolean = scalaProjectMarkers(projectRoot).any()
}

private object ScalaProjectCreationProvider : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.scala.createProject"
    override val displayName = "New Scala project"
    override val description = "Create an sbt-based Scala 3 application or library"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello-scala",
            required = true
        ),
        PluginFormField(
            id = "package_name",
            label = "Package",
            defaultValue = "com.example",
            placeholder = "com.example",
            required = true
        ),
        PluginFormField(
            id = "kind",
            label = "Project type",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "application",
            options = listOf(
                PluginFormOption("application", "Application"),
                PluginFormOption("library", "Library")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(PROJECT_NAME)) {
            "Project name may contain letters, numbers, dots, underscores, and hyphens"
        }
        val packageName = request.values["package_name"].orEmpty().trim()
        require(packageName.matches(SCALA_PACKAGE)) {
            "Package must be a dot-separated Scala identifier"
        }
        val kind = request.values["kind"].orEmpty().ifBlank { "application" }
        require(kind == "application" || kind == "library") {
            "Unsupported Scala project type"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        reporter.report(OperationUpdate("Creating Scala sbt project…\n"))
        try {
            check(root.mkdirs()) { "Could not create the project directory" }
            root.resolve("project").mkdirs()
            root.resolve("project/build.properties").writeText("sbt.version=$SBT_VERSION\n")
            root.resolve("build.sbt").writeText(scalaBuildSbt(name, packageName))
            root.resolve(".gitignore").writeText(
                ".bloop/\n.bsp/\n.metals/\n.scala-build/\ntarget/\nproject/target/\n"
            )
            root.writeScalaSource(packageName, kind)
        } catch (failure: Throwable) {
            if (root.exists()) root.deleteRecursively()
            throw failure
        }

        return ProjectCreationResult(
            project = ScalaProjectTypeProvider.project(root),
            message = "Scala project created successfully"
        )
    }
}

private class ScalaProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.scala.commands"
    override val displayName = "Scala commands"
    override val description = "Build, run, test, and maintain Scala projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!ScalaProjectTypeProvider.supports(project.root)) return emptyList()
        val tool = resolveScalaBuildTool(
            project.root,
            context.settings.getString("preferredBuildTool", "auto")
        )

        return buildList {
            add(tool.command("resolve", "Resolve dependencies", ProjectCommandKind.SYNC))
            add(tool.command("build", "Build", ProjectCommandKind.BUILD))
            if (hasRunnableScalaSource(project.root)) {
                add(tool.command("run", "Run", ProjectCommandKind.RUN))
            }
            add(tool.command("test", "Test"))
            add(tool.command("clean", "Clean"))
        }
    }

    private fun ScalaBuildTool.command(
        operation: String,
        label: String,
        kind: ProjectCommandKind = ProjectCommandKind.OTHER
    ) = ProjectCommand(
        id = "${this@ScalaProjectCommandProvider.id}.${name.lowercase()}.$operation",
        label = label,
        command = command(operation),
        description = "$label with $displayName",
        kind = kind
    )
}

private class ScalaProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.scala.tasks"
    override val displayName = "Scala tasks"
    override val description = "Tasks for the detected Scala build tool"

    override fun supports(project: Project): Boolean =
        ScalaProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val tool = resolveScalaBuildTool(
            project.root,
            context.settings.getString("preferredBuildTool", "auto")
        )
        return tool.operations
            .filter { (operation, _) ->
                operation != "run" || hasRunnableScalaSource(project.root)
            }
            .map { (operation, label) ->
                ProjectTask(
                    id = "$id.${tool.name.lowercase()}.$operation",
                    label = label,
                    command = tool.command(operation),
                    description = "$label with ${tool.displayName}",
                    group = tool.displayName
                )
            }
    }
}

private class ScalaRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.scala.runConfigurations"
    override val displayName = "Scala Run Configurations"
    override val description = "Runnable Scala targets for the detected build tool"

    override fun supports(project: Project): Boolean =
        ScalaProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project) || !hasRunnableScalaSource(project.root)) return emptyList()
        val tool = resolveScalaBuildTool(
            project.root,
            context.settings.getString("preferredBuildTool", "auto")
        )
        return listOf(
            RunConfiguration(
                id = "$id.${tool.name.lowercase()}.run",
                name = "Scala: Run (${tool.displayName})",
                command = tool.command("run"),
                workingDirectory = project.root,
                description = "Run Scala application with ${tool.displayName}"
            )
        )
    }
}

internal enum class ScalaBuildTool(
    val displayName: String,
    val operations: List<Pair<String, String>>
) {
    SBT(
        "sbt",
        listOf(
            "resolve" to "Update dependencies",
            "build" to "Compile",
            "run" to "Run",
            "test" to "Test",
            "clean" to "Clean",
            "console" to "Scala console",
            "dependencyTree" to "Dependency tree",
            "reload" to "Reload build"
        )
    ),
    GRADLE(
        "Gradle",
        listOf(
            "resolve" to "Resolve dependencies",
            "build" to "Build",
            "run" to "Run",
            "test" to "Test",
            "clean" to "Clean"
        )
    ),
    MAVEN(
        "Maven",
        listOf(
            "resolve" to "Resolve dependencies",
            "build" to "Package",
            "run" to "Run",
            "test" to "Test",
            "clean" to "Clean"
        )
    ),
    MILL(
        "Mill",
        listOf(
            "resolve" to "Resolve dependencies",
            "build" to "Compile",
            "run" to "Run",
            "test" to "Test",
            "clean" to "Clean"
        )
    ),
    SCALA_CLI(
        "Scala CLI",
        listOf(
            "resolve" to "Resolve dependencies",
            "build" to "Compile",
            "run" to "Run",
            "test" to "Test",
            "clean" to "Clean",
            "console" to "Scala console",
            "setupIde" to "Set up IDE"
        )
    );

    fun command(operation: String): String = when (this) {
        SBT -> when (operation) {
            "resolve" -> "sbt update"
            "build" -> "sbt compile"
            "run" -> "sbt run"
            "test" -> "sbt test"
            "clean" -> "sbt clean"
            "console" -> "sbt console"
            "dependencyTree" -> "sbt dependencyTree"
            "reload" -> "sbt reload"
            else -> error("Unsupported sbt operation: $operation")
        }
        GRADLE -> "./gradlew ${if (operation == "resolve") "dependencies" else operation}"
        MAVEN -> when (operation) {
            "resolve" -> "mvn dependency:go-offline"
            "build" -> "mvn package"
            "run" -> "mvn scala:run"
            else -> "mvn $operation"
        }
        MILL -> when (operation) {
            "resolve" -> "mill __.ivyDepsTree"
            "build" -> "mill __.compile"
            "run" -> "mill __.run"
            "test" -> "mill __.test"
            "clean" -> "mill clean"
            else -> error("Unsupported Mill operation: $operation")
        }
        SCALA_CLI -> when (operation) {
            "resolve" -> "scala-cli compile ."
            "build" -> "scala-cli compile ."
            "run" -> "scala-cli run ."
            "test" -> "scala-cli test ."
            "clean" -> "scala-cli clean ."
            "console" -> "scala-cli repl ."
            "setupIde" -> "scala-cli setup-ide ."
            else -> error("Unsupported Scala CLI operation: $operation")
        }
    }
}

internal fun scalaBuildTool(root: File): ScalaBuildTool = when {
    root.resolve("build.sbt").isFile -> ScalaBuildTool.SBT
    root.resolve("gradlew").isFile -> ScalaBuildTool.GRADLE
    root.resolve("pom.xml").isFile -> ScalaBuildTool.MAVEN
    root.resolve("mill").isFile ||
        root.resolve("build.sc").isFile ||
        root.resolve("build.mill").isFile -> ScalaBuildTool.MILL
    else -> ScalaBuildTool.SCALA_CLI
}

internal fun scalaBuildSbt(name: String, organization: String): String = """
    ThisBuild / organization := "$organization"
    ThisBuild / scalaVersion := "$SCALA_VERSION"

    lazy val root = project
      .in(file("."))
      .settings(
        name := "$name"
      )
""".trimIndent() + "\n"

private fun scalaProjectMarkers(root: File): Sequence<File> = sequence {
    SCALA_BUILD_MARKERS.map(root::resolve).filter(File::isFile).forEach { yield(it) }
    listOf("src/main/scala", "app/src/main/scala")
        .map(root::resolve)
        .filter(File::isDirectory)
        .forEach { yield(it) }
    root.listFiles().orEmpty()
        .filter { it.isFile && it.extension.lowercase() in setOf("scala", "sc") }
        .forEach { yield(it) }
}

private val runnableScalaCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()
private const val RUNNABLE_SCALA_CACHE_TTL_MS = 4_000L

private fun hasRunnableScalaSource(root: File): Boolean {
    val key = root.absolutePath
    val now = System.currentTimeMillis()
    runnableScalaCache[key]?.let { (cachedAt, value) ->
        if (now - cachedAt < RUNNABLE_SCALA_CACHE_TTL_MS) return value
    }
    val detected = root.walkTopDown()
        .onEnter { it == root || it.name !in SCAN_EXCLUDED_DIRECTORIES }
        .filter { it.isFile && it.extension.lowercase() in setOf("scala", "sc") }
        .any { source ->
            val text = runCatching(source::readText).getOrDefault("")
            SCALA_MAIN_REGEX.containsMatchIn(text)
        }
    runnableScalaCache[key] = now to detected
    return detected
}

private fun File.writeScalaSource(packageName: String, kind: String) {
    val sourceDirectory = resolve("src/main/scala/${packageName.replace('.', '/')}")
    check(sourceDirectory.mkdirs()) { "Could not create Scala source directory" }
    if (kind == "application") {
        sourceDirectory.resolve("Main.scala").writeText(
            """
                package $packageName

                @main def main(): Unit =
                  println("Hello from Scala!")
            """.trimIndent() + "\n"
        )
    } else {
        sourceDirectory.resolve("Library.scala").writeText(
            """
                package $packageName

                object Library:
                  def greeting: String = "Hello from Scala!"
            """.trimIndent() + "\n"
        )
    }
}

private const val SCALA_VERSION = "3.3.8"
private const val SBT_VERSION = "1.12.11"
private const val COURSIER_URL =
    "https://github.com/coursier/coursier/releases/download/v2.1.25-M26/cs-aarch64-pc-linux.gz"
private val SCALA_FILE_EXTENSIONS = setOf("scala", "sc", "sbt", "mill")
private val SCALA_BUILD_MARKERS = setOf(
    "build.sbt",
    "build.sc",
    "build.mill",
    "mill",
    "project.scala",
    "scala-cli.yaml"
)
private val SCAN_EXCLUDED_DIRECTORIES = setOf(
    ".bloop",
    ".git",
    ".gradle",
    ".metals",
    ".scala-build",
    "build",
    "target"
)
private val PROJECT_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
private val SCALA_PACKAGE =
    Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
private val SCALA_MAIN_REGEX = Regex(
    """(?m)(?:@\s*main\b|def\s+main\s*\(|extends\s+App\b)"""
)
private val SCALA_INSTALL_COMMAND = $$"""
    set -e
    if [ ! -f "$HOME/.sdkman/bin/sdkman-init.sh" ]; then
        curl -fsSL "https://get.sdkman.io?ci=true" | bash
    fi
    set +e
    . "$HOME/.sdkman/bin/sdkman-init.sh"
    export sdkman_auto_answer=true
    sdk install java </dev/null || true
    sdk install scala </dev/null || true
    sdk install sbt </dev/null || true
    set -e

    mkdir -p "$HOME/.local/bin"
    export PATH="$HOME/.local/bin:$HOME/.local/share/coursier/bin:$PATH"
    if ! command -v cs >/dev/null 2>&1; then
        TMP_GZ="$(mktemp)"
        trap 'rm -f "$TMP_GZ"' EXIT
        curl -fsSL "$$COURSIER_URL" -o "$TMP_GZ"
        gzip -dc "$TMP_GZ" > "$HOME/.local/bin/cs"
        chmod +x "$HOME/.local/bin/cs"
    fi
    cs install metals scala-cli --install-dir "$HOME/.local/bin"
""".trimIndent()

private fun resolveScalaBuildTool(root: File, preferred: String): ScalaBuildTool =
    when (preferred) {
        "sbt" -> ScalaBuildTool.SBT
        "gradle" -> ScalaBuildTool.GRADLE
        "maven" -> ScalaBuildTool.MAVEN
        "mill" -> ScalaBuildTool.MILL
        "scala-cli" -> ScalaBuildTool.SCALA_CLI
        else -> scalaBuildTool(root)
    }

private class ScalaProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.scala.actions"
    override val displayName = "Scala Actions"
    override val description = "Compile or clean Scala projects"

    override fun actions(project: Project): List<ProjectAction> {
        if (!ScalaProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("build", "Scala: Compile", "Compile the Scala project"),
            ProjectAction("clean", "Scala: Clean", "Clean Scala build outputs")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val tool = resolveScalaBuildTool(
            request.project.root,
            context.settings.getString("preferredBuildTool", "auto")
        )
        val cmd = tool.command(request.actionId)
        reporter.report(OperationUpdate("Running $cmd…\n"))
        val res = commands.execute(
            CommandRequest("sh", listOf("-c", cmd), request.project.root)
        ) { chunk -> reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT)) }
        check(res.successful) { "$cmd failed (${res.exitCode})" }
        return ProjectActionResult("Scala ${request.actionId} completed", refreshProject = true)
    }
}

private class ScalaEditorActionProvider(
    private val context: PluginContext
) : EditorActionProvider {
    override val id = "org.cosmicide.plugins.scala.editorActions"
    override val displayName = "Scala File Actions"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        if (file == null || file.extension.lowercase() !in setOf("scala", "sc")) return emptyList()
        return listOf(
            EditorAction(
                id = "$id.runScript",
                label = "Run ${file.name} (scala-cli)",
                description = "Run this Scala file or worksheet via scala-cli",
                placement = EditorActionPlacement.RUN_MENU
            ) { ctx ->
                val rel = file.relativeToOrNull(ctx.project.root)?.path ?: file.absolutePath
                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                    title = "Run ${file.name}",
                    workingDirectory = ctx.project.root,
                    command = "scala-cli",
                    arguments = listOf("run", rel)
                )
            }
        )
    }
}
