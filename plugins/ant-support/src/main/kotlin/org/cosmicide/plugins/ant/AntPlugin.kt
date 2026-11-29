package org.cosmicide.plugins.ant

import kotlinx.coroutines.flow.flowOf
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
import org.cosmicide.plugin.api.isPluginActive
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
            extension = AntProjectCommandProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = AntProjectTaskProvider(commands),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = AntRunConfigurationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = AntProjectActionProvider(commands),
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
            description = "Configure Ant execution flags and output verbosity"
        ) {
            section("Build Options") {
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
            val projectName = antProjectName(project.root) ?: project.name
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
                            val flags = antConfiguredFlags(context)
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "sh",
                                arguments = listOf("-c", "ant ${picked.id}$flags")
                            )
                        }
                    }
                )
            )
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
                shellCommand: String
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
                        arguments = listOf("-c", shellCommand)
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
                    shellCommand = "ant jar"
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.run",
                    title = "Ant: Run",
                    description = "Compile and run the Ant project",
                    shellCommand = antRunCommand(project.root)
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.test",
                    title = "Ant: Test",
                    description = "Run the Ant test target",
                    shellCommand = "ant test"
                ),
                antCommand(
                    id = "org.cosmicide.plugins.ant.cmd.clean",
                    title = "Ant: Clean",
                    description = "Remove Ant build outputs",
                    shellCommand = "ant clean"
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

private object AntProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.ant.commands"
    override val displayName = "Ant commands"
    override val description = "Build, test, and clean Ant projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!AntProjectTypeProvider.supports(project.root)) return emptyList()
        val runCmd = antRunCommand(project.root)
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
                "ant jar",
                "Build",
                "Compile and package the Ant project",
                ProjectCommandKind.BUILD
            ),
            command("test", "ant test", "Test", "Run the Ant test target"),
            command("clean", "ant clean", "Clean", "Remove Ant build outputs")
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

private object AntRunConfigurationProvider : RunConfigurationProvider {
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
                command = antRunCommand(project.root),
                workingDirectory = project.root,
                description = "Compile and run the Ant project"
            )
        )
    }
}

private fun antRunCommand(projectRoot: File): String {
    val buildXml = runCatching { projectRoot.resolve("build.xml").readText() }.getOrDefault("")
    val hasRunTarget = Regex("""<target\s+[^>]*name\s*=\s*["']run["']""").containsMatchIn(buildXml)
    return if (hasRunTarget) {
        "ant run"
    } else {
        "ant compile && java -cp build/classes Main"
    }
}

private class AntProjectTaskProvider(
    private val commands: CommandExecutionService
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.ant.tasks"
    override val displayName = "Ant targets"
    override val description = "Targets discovered from the Ant build file"

    override fun supports(project: Project): Boolean =
        AntProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val root = project.root.canonicalFile
        val result = commands.execute(
            CommandRequest(
                command = "ant",
                arguments = listOf("-p"),
                workingDirectory = root
            )
        ) { }
        val targets = if (result.successful) parseAntTargets(result.output) else emptyList()
        return targets.map { target ->
            ProjectTask(
                id = "$id.${target.commandId()}",
                label = target,
                command = "ant $target",
                description = "Run Ant target $target",
                group = "Targets"
            )
        }
    }
}

private fun parseAntTargets(output: String): List<String> =
    output.lineSequence()
        .dropWhile { !it.trim().equals("Main targets:", ignoreCase = true) }
        .drop(1)
        .map { TARGET_LINE_REGEX.matchEntire(it.trim())?.groupValues?.get(1) }
        .filterNotNull()
        .filterNot { it == "Default target:" }
        .distinct()
        .toList()

private fun String.commandId(): String =
    replace(Regex("[^A-Za-z0-9_.-]"), "_")

private val ANT_INSTALL_COMMAND = $$"""
    set -e
    if [ ! -f "$HOME/.sdkman/bin/sdkman-init.sh" ]; then
        curl -s "https://get.sdkman.io" | bash
    fi
    . "$HOME/.sdkman/bin/sdkman-init.sh"
    sdk install java
    sdk install ant
""".trimIndent()

private val TARGET_LINE_REGEX = Regex("""^([A-Za-z0-9_.-]+)\s*(?:.*)$""")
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

private fun antConfiguredFlags(context: PluginContext): String = buildString {
    if (context.settings.getBoolean("verboseOutput", false)) append(" -v")
    if (context.settings.getBoolean("keepGoing", false)) append(" -k")
    val extra = context.settings.getString("extraArgs", "").trim()
    if (extra.isNotEmpty()) {
        append(' ')
        append(extra)
    }
}

private fun antProjectName(projectRoot: File): String? {
    val buildXml = projectRoot.resolve("build.xml")
    if (!buildXml.isFile) return null
    val text = runCatching { buildXml.readText() }.getOrDefault("")
    return Regex("""<project\b[^>]*\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.getOrNull(1)
}

private class AntProjectActionProvider(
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
        reporter.report(OperationUpdate("Running ant $target…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "ant",
                arguments = listOf(target),
                workingDirectory = request.project.root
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
