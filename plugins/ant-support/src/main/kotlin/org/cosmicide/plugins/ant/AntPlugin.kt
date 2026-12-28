package org.cosmicide.plugins.ant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.OperationMessageKind
import org.cosmicide.project.OperationReporter
import org.cosmicide.project.OperationUpdate
import org.cosmicide.project.PluginFormField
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

class AntPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.ant",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.ant.installAnt",
            label = "Install Ant",
            command = ANT_INSTALL_COMMAND,
            description = "Install Java and Apache Ant through SDKMAN."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)
        val taskProvider = AntProjectTaskProvider(context, commands)
        context.registerDisposable {
            taskProvider.clearCache()
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = AntProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = AntProjectCreationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = AntProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = taskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = AntRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = AntProjectActionProvider(context, commands),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = AntCompletionProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.ant.settings",
            label = "Apache Ant",
            description = "Configure Ant build file, execution flags, and JVM environment"
        ) {
            section("Build Options") {
                add(
                    PluginSettingSpec.Text(
                        key = "buildFile",
                        title = "Build file (-f)",
                        summary = "Path to the Ant XML build file relative to the project root",
                        defaultValue = "build.xml",
                        placeholder = "build.xml"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "verboseOutput",
                        title = "Verbose output (-v)",
                        summary = "Print detailed Ant execution logs",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "quietMode",
                        title = "Quiet mode (-q)",
                        summary = "Suppress informational Ant build messages",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "keepGoing",
                        title = "Keep going (-k)",
                        summary = "Execute targets that do not depend on failed targets",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraArgs",
                        title = "Extra Ant properties",
                        summary = "Additional CLI arguments appended to Ant commands",
                        placeholder = "-Doptimize=true"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "antOpts",
                        title = "ANT_OPTS",
                        summary = "JVM options passed via ANT_OPTS (e.g. -Xmx512m)",
                        defaultValue = "",
                        placeholder = "-Xmx512m"
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.ant.statusBar",
            displayName = "Ant Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!AntProjectTypeProvider.supports(project.root)) return@registerStatusBarItem flowOf(
                null
            )
            val projectName = antProjectName(project.root, antBuildFileName(context)) ?: project.name
            flowOf(
                StatusBarItem(
                    id = "ant.status",
                    text = "Ant · $projectName",
                    icon = "build",
                    tooltip = "Click to run an Ant target",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Ant Targets",
                                items = listOf(
                                    QuickPickItem("jar", "ant jar", "Compile and package JAR"),
                                    QuickPickItem("compile", "ant compile", "Compile Java sources"),
                                    QuickPickItem("test", "ant test", "Run Ant test target"),
                                    QuickPickItem("clean", "ant clean", "Remove build outputs")
                                ),
                                placeholder = "Select an Ant target…"
                            ) ?: return@launch
                            val shellCmd = antShellCommand(context, listOf(picked.id))
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "sh",
                                arguments = listOf("-c", shellCmd)
                            )
                        }
                    }
                )
            )
        }
        context.launch {
            context.events.observe<WorkspaceEvent.DocumentSaved>().collect { event ->
                val buildFileName = File(antBuildFileName(context)).name
                if (event.file.name == "build.xml" || event.file.name == buildFileName) {
                    taskProvider.clearCache(event.project.root)
                }
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.ant.ideCommands",
            displayName = "Ant Commands",
            description = "Command Palette actions for Apache Ant projects"
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!AntProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()

            fun antCommand(
                id: String,
                title: String,
                description: String,
                commandSupplier: (File) -> String
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Ant",
                description = description,
                isEnabled = { ctx -> ctx.project?.let { AntProjectTypeProvider.supports(it.root) } == true },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        command = "sh",
                        arguments = listOf("-c", commandSupplier(activeProject.root))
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
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.build",
                    title = "Ant: Build",
                    description = "Compile and package the Ant project (ant jar)",
                    commandSupplier = { antShellCommand(context, listOf("jar")) }
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.run",
                    title = "Ant: Run",
                    description = "Compile and run the Ant project",
                    commandSupplier = { root -> antRunCommand(root, context) }
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.test",
                    title = "Ant: Test",
                    description = "Run the Ant test target",
                    commandSupplier = { antShellCommand(context, listOf("test")) }
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.clean",
                    title = "Ant: Clean",
                    description = "Remove Ant build outputs",
                    commandSupplier = { antShellCommand(context, listOf("clean")) }
                )
            )
        }
        val javaActive = context.isPluginActive("org.cosmicide.plugins.java")
        context.logger.info("Ant project support registered (Java Support: ${if (javaActive) "active" else "configured"})")
    }
}

private object AntProjectCreationProvider : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.ant.createProject"
    override val displayName = "New Ant project"
    override val description = "Create a Java application with an Ant build file"
    override val actionLabel = "Create"
    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello-ant",
            required = true
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(PROJECT_NAME_REGEX)) {
            "Project name may contain letters, numbers, underscores, and hyphens"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        reporter.report(org.cosmicide.project.OperationUpdate("Creating Ant project…\n"))
        try {
            check(root.mkdirs()) { "Could not create the project directory" }
            root.resolve("src/main/java").mkdirs()
            root.resolve("src/main/java/Main.java").writeText(ANT_MAIN_SOURCE)
            root.resolve("build.xml").writeText(antBuildFile(name))
            root.resolve(".gitignore").writeText("build/\ndist/\n")
        } catch (failure: Throwable) {
            if (root.exists()) root.deleteRecursively()
            throw failure
        }

        return ProjectCreationResult(
            project = AntProjectTypeProvider.project(root),
            message = "Ant project created successfully"
        )
    }
}

private object AntProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.ant.projectType"
    override val displayName = "Ant projects"
    override val description = "Recognizes projects containing build.xml"
    override val languageName = "Java"
    override val fileExtension = "xml"

    override fun supports(projectRoot: File): Boolean =
        projectRoot.resolve("build.xml").isFile
}

private class AntProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.ant.commands"
    override val displayName = "Ant commands"
    override val description = "Build, test, and clean Ant projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!AntProjectTypeProvider.supports(project.root)) return emptyList()
        val runCmd = antRunCommand(project.root, context)
        return listOf(
            command(
                "run",
                runCmd,
                "Run",
                "Compile and run the Ant project",
                ProjectCommandKind.RUN
            ),
            command(
                "build",
                antShellCommand(context, listOf("jar")),
                "Build",
                "Compile and package the Ant project",
                ProjectCommandKind.BUILD
            ),
            command("test", antShellCommand(context, listOf("test")), "Test", "Run the Ant test target"),
            command("clean", antShellCommand(context, listOf("clean")), "Clean", "Remove Ant build outputs")
        )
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

private class AntRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.ant.runConfigurations"
    override val displayName = "Ant Run Configurations"
    override val description = "Runnable target for Apache Ant projects"

    override fun supports(project: Project): Boolean =
        AntProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Ant: Run",
                command = antRunCommand(project.root, context),
                workingDirectory = project.root,
                environment = antConfiguredEnvironment(context),
                description = "Compile and run the Ant project"
            )
        )
    }
}

private fun antRunCommand(projectRoot: File, context: PluginContext? = null): String {
    val buildFileName = context?.let(::antBuildFileName) ?: "build.xml"
    val buildXml = runCatching { projectRoot.resolve(buildFileName).readText() }.getOrDefault("")
    val hasRunTarget = Regex("""<target\s+[^>]*name\s*=\s*["']run["']""").containsMatchIn(buildXml)
    return if (hasRunTarget) {
        antShellCommand(context, listOf("run"))
    } else {
        "${antShellCommand(context, listOf("compile"))} && java -cp build/classes Main"
    }
}

private data class AntTaskCacheEntry(
    val fingerprint: String,
    val tasks: List<ProjectTask>
)

private class AntProjectTaskProvider(
    private val context: PluginContext,
    private val commands: CommandExecutionService
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.ant.tasks"
    override val displayName = "Ant targets"
    override val description = "Targets discovered from the Ant build file"

    private val cache = ConcurrentHashMap<String, AntTaskCacheEntry>()

    override fun supports(project: Project): Boolean =
        AntProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val root = project.root.canonicalFile
        val buildFileName = antBuildFileName(context)
        val buildFile = root.resolve(buildFileName)
        val extraFlags = antConfiguredArgs(context)
        val opts = antConfiguredEnvironment(context)["ANT_OPTS"].orEmpty()
        val fingerprint = withContext(Dispatchers.IO) {
            "${buildFile.length()}:${buildFile.lastModified()}:$buildFileName:${extraFlags.joinToString(" ")}:$opts"
        }
        cache[root.path]?.takeIf { it.fingerprint == fingerprint }?.let { return it.tasks }

        val execArgs = buildList {
            if (buildFileName != "build.xml") {
                add("-f")
                add(buildFileName)
            }
            add("-p")
        }
        val result = commands.execute(
            CommandRequest(
                command = "ant",
                arguments = execArgs,
                workingDirectory = root,
                environment = antConfiguredEnvironment(context)
            )
        ) { }
        val targets = if (result.successful) {
            parseAntTargets(result.output).ifEmpty { DEFAULT_ANT_TARGETS }
        } else {
            DEFAULT_ANT_TARGETS
        }
        val tasks = targets.map { target ->
            ProjectTask(
                id = "$id.${target.commandId()}",
                label = target,
                command = antShellCommand(context, listOf(target)),
                description = "Run Ant target $target",
                group = "Targets"
            )
        }
        cache[root.path] = AntTaskCacheEntry(fingerprint, tasks)
        return tasks
    }

    fun clearCache(projectRoot: File? = null) {
        if (projectRoot == null) {
            cache.clear()
        } else {
            val key = runCatching { projectRoot.canonicalFile.path }.getOrDefault(projectRoot.absolutePath)
            cache.remove(key)
        }
    }
}

internal fun parseAntTargets(output: String): List<String> =
    output.lineSequence()
        .dropWhile { !it.trim().equals("Main targets:", ignoreCase = true) }
        .drop(1)
        .mapNotNull { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() ||
                trimmed.endsWith(':') ||
                trimmed.startsWith("Default target:", ignoreCase = true) ||
                trimmed.all { it == '-' || it == '=' }
            ) {
                return@mapNotNull null
            }
            TARGET_LINE_REGEX.matchEntire(trimmed)?.groupValues?.get(1)
        }
        .distinct()
        .toList()

private fun String.commandId(): String =
    replace(Regex("[^A-Za-z0-9_.-]"), "_")

private val ANT_INSTALL_COMMAND = $$"""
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
    sdk install ant < /dev/null || true
""".trimIndent()

private val DEFAULT_ANT_TARGETS = listOf("compile", "jar", "test", "clean")
private val TARGET_LINE_REGEX = Regex("""^([A-Za-z0-9_.-]+)(?:\s+.*)?$""")
private val PROJECT_NAME_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
private val ANT_MAIN_SOURCE = """
    public final class Main {
        private Main() {}

        public static void main(String[] args) {
            System.out.println("Hello from Ant!");
        }
    }
""".trimIndent() + "\n"

private fun antBuildFile(projectName: String) = $$"""
    <?xml version="1.0" encoding="UTF-8"?>
    <project name="$$projectName" default="jar" basedir=".">
        <property name="src.dir" value="src/main/java"/>
        <property name="build.dir" value="build"/>
        <property name="classes.dir" value="${build.dir}/classes"/>
        <property name="dist.dir" value="dist"/>

        <target name="clean">
            <delete dir="${build.dir}"/>
            <delete dir="${dist.dir}"/>
        </target>

        <target name="compile">
            <mkdir dir="${classes.dir}"/>
            <javac srcdir="${src.dir}" destdir="${classes.dir}" includeantruntime="false"/>
        </target>

        <target name="test" depends="compile"/>

        <target name="jar" depends="compile">
            <mkdir dir="${dist.dir}"/>
            <jar destfile="${dist.dir}/$projectName.jar" basedir="${classes.dir}"/>
        </target>

        <target name="run" depends="compile">
            <java classname="Main" classpath="${classes.dir}" fork="true"/>
        </target>
    </project>
""".trimIndent() + "\n"

private fun antBuildFileName(context: PluginContext): String =
    context.settings.getString("buildFile", "build.xml").trim().ifEmpty { "build.xml" }

private fun antConfiguredArgs(context: PluginContext): List<String> = buildList {
    val buildFile = antBuildFileName(context)
    if (buildFile != "build.xml") {
        add("-f")
        add(buildFile)
    }
    if (context.settings.getBoolean("verboseOutput", false)) add("-v")
    if (context.settings.getBoolean("quietMode", false)) add("-q")
    if (context.settings.getBoolean("keepGoing", false)) add("-k")
    addAll(splitAntShellArguments(context.settings.getString("extraArgs", "")))
}

private fun antConfiguredEnvironment(context: PluginContext): Map<String, String> {
    val opts = context.settings.getString("antOpts", "").trim()
    return if (opts.isNotEmpty()) mapOf("ANT_OPTS" to opts) else emptyMap()
}

internal fun antShellCommand(context: PluginContext?, targets: List<String>): String {
    val args = if (context != null) antConfiguredArgs(context) + targets else targets
    val opts = context?.settings?.getString("antOpts", "")?.trim().orEmpty()
    val prefix = if (opts.isNotEmpty()) "ANT_OPTS=${opts.shellQuote()} " else ""
    val joined = args.joinToString(" ") { arg ->
        if (arg.all { it.isLetterOrDigit() || it in "-_.:/=" }) arg else arg.shellQuote()
    }
    return if (joined.isEmpty()) "${prefix}ant" else "${prefix}ant $joined"
}

private fun String.shellQuote(): String = "'${replace("'", "'\"'\"'")}'"

internal fun splitAntShellArguments(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val out = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false
    for (ch in raw) {
        when {
            escaped -> {
                current.append(ch)
                escaped = false
            }
            ch == '\\' && !inSingle -> escaped = true
            ch == '\'' && !inDouble -> inSingle = !inSingle
            ch == '"' && !inSingle -> inDouble = !inDouble
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (current.isNotEmpty()) {
                    out += current.toString()
                    current.setLength(0)
                }
            }
            else -> current.append(ch)
        }
    }
    if (current.isNotEmpty()) out += current.toString()
    return out
}

private fun antProjectName(projectRoot: File, buildFileName: String = "build.xml"): String? {
    val buildXml = projectRoot.resolve(buildFileName)
    if (!buildXml.isFile) return null
    val text = runCatching { buildXml.readText() }.getOrDefault("")
    return Regex("""<project\b[^>]*\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.getOrNull(1)
}

private class AntProjectActionProvider(
    private val context: PluginContext,
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.ant.actions"
    override val displayName = "Ant Actions"
    override val description = "Clean, compile, or package Ant projects"

    override fun actions(project: Project): List<ProjectAction> {
        if (!AntProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("clean", "Ant: Clean", "Delete build and dist directories"),
            ProjectAction("jar", "Ant: Build JAR", "Compile and package JAR distribution"),
            ProjectAction("test", "Ant: Run Tests", "Run the Ant test target")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val target = request.actionId
        require(target in setOf("clean", "jar", "test")) { "Unsupported Ant action: $target" }
        val args = antConfiguredArgs(context) + target
        reporter.report(OperationUpdate("Running ant ${args.joinToString(" ")}…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "ant",
                arguments = args,
                workingDirectory = request.project.root,
                environment = antConfiguredEnvironment(context)
            )
        ) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(result.successful) {
            result.output.lineSequence().lastOrNull(String::isNotBlank)
                ?: "ant $target failed (${result.exitCode})"
        }
        return ProjectActionResult("Ant $target completed", refreshProject = true)
    }
}

private object AntCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.ant.completions"
    override val displayName = "Ant build.xml Snippets"
    override val description = "Provides common Ant target and task snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "build.xml"

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                label = "target",
                kind = CompletionItemKind.Snippet,
                detail = "Ant target block",
                insertText = "<target name=\"custom\" depends=\"compile\">\n    \n</target>",
                isSnippet = true
            ),
            CompletionItem(
                label = "javac",
                kind = CompletionItemKind.Snippet,
                detail = "Ant javac task",
                insertText = "<javac srcdir=\"src\" destdir=\"build/classes\" includeantruntime=\"false\"/>",
                isSnippet = true
            ),
            CompletionItem(
                label = "jar",
                kind = CompletionItemKind.Snippet,
                detail = "Ant jar task",
                insertText = "<jar destfile=\"dist/app.jar\" basedir=\"build/classes\"/>",
                isSnippet = true
            ),
            CompletionItem(
                label = "property",
                kind = CompletionItemKind.Snippet,
                detail = "Ant property",
                insertText = "<property name=\"src.dir\" value=\"src/main/java\"/>",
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
