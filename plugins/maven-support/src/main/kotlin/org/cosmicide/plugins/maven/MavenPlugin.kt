package org.cosmicide.plugins.maven

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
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
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MavenPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.maven",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.maven.installMaven",
            label = "Install Maven",
            command = MAVEN_INSTALL_COMMAND,
            description = "Install Apache Maven."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)

        val mavenTaskProvider = MavenProjectTaskProvider(context)
        context.registerDisposable {
            mavenTaskProvider.clearAll()
        }

        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = MavenProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = MavenProjectCreationProvider(commandService),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = MavenProjectCommandProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = mavenTaskProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = MavenRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = MavenProjectActionProvider(context, commandService),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = MavenCompletionProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.maven.settings",
            label = "Apache Maven",
            description = "Configure Maven offline mode, profiles, threads, and execution flags"
        ) {
            section("Build Options") {
                add(
                    PluginSettingSpec.Toggle(
                        key = "offlineMode",
                        title = "Offline mode (-o)",
                        summary = "Do not attempt network downloads when resolving dependencies",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "skipTests",
                        title = "Skip tests on package/install (-DskipTests)",
                        summary = "Skip running unit tests during Maven package and install commands",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "threads",
                        title = "Build threads (-T)",
                        summary = "Number of threads used by Maven reactor builds",
                        defaultValue = 1,
                        minValue = 1,
                        maxValue = 8
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "debugOutput",
                        title = "Debug output (-X)",
                        summary = "Produce execution debug output for troubleshooting",
                        defaultValue = false
                    )
                )
            }
            section("Profiles & Environment") {
                add(
                    PluginSettingSpec.Text(
                        key = "activeProfiles",
                        title = "Active profiles (-P)",
                        summary = "Comma-separated Maven profiles to activate (e.g. prod,local)",
                        defaultValue = "",
                        placeholder = "prod"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "customSettingsXml",
                        title = "Custom settings.xml path (-s)",
                        summary = "Optional alternate Maven settings.xml file",
                        defaultValue = "",
                        placeholder = "~/.m2/settings.xml"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraMavenArgs",
                        title = "Extra Maven arguments",
                        summary = "Additional CLI flags passed to Maven invocations (e.g. -U --fail-fast)",
                        defaultValue = "",
                        placeholder = "-U"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "mavenOpts",
                        title = "MAVEN_OPTS",
                        summary = "JVM options passed via MAVEN_OPTS (e.g. -Xmx1024m)",
                        defaultValue = "",
                        placeholder = "-Xmx1024m"
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.maven.statusBar",
            displayName = "Maven Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!MavenProjectTypeProvider.supports(project.root)) {
                return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            }
            val artifact = mavenRootArtifactId(project.root) ?: project.name
            context.settings.observeBoolean("offlineMode", false).map { offline ->
                StatusBarItem(
                    id = "maven.status",
                    text = if (offline) "Maven · $artifact (Offline)" else "Maven · $artifact",
                    icon = "build",
                    tooltip = "Click to run Maven goals",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    tone = if (offline) StatusBarTone.WARNING else StatusBarTone.NEUTRAL,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Maven Goals",
                                items = listOf(
                                    QuickPickItem("compile", "mvn compile", "Compile main sources"),
                                    QuickPickItem("test", "mvn test", "Run unit tests"),
                                    QuickPickItem(
                                        "package",
                                        "mvn package",
                                        "Build JAR/WAR package"
                                    ),
                                    QuickPickItem("clean", "mvn clean", "Clean target directory"),
                                    QuickPickItem(
                                        "dependency:tree",
                                        "mvn dependency:tree",
                                        "Inspect dependency tree"
                                    )
                                ),
                                placeholder = "Select a Maven goal…"
                            ) ?: return@launch
                            openMavenTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                context = context,
                                baseArgs = picked.id.split(' ')
                            )
                        }
                    }
                )
            }
        }
        context.launch {
            context.events.observe<WorkspaceEvent.DocumentSaved>().collect { event ->
                if (event.file.name == "pom.xml") {
                    mavenTaskProvider.clearCache(event.project.root)
                }
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.maven.ideCommands",
            displayName = "Maven Commands",
            description = "Command Palette actions for Maven projects"
        ) { cmdContext ->
            val project = cmdContext.project ?: return@registerCommands emptyList()
            if (!MavenProjectTypeProvider.supports(project.root)) return@registerCommands emptyList()

            fun mavenCommand(
                id: String,
                title: String,
                description: String,
                args: List<String>
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Maven",
                description = description,
                isEnabled = { ctx -> ctx.project?.let { MavenProjectTypeProvider.supports(it.root) } == true },
                execute = { ctx ->
                    val activeProject = ctx.project ?: return@IdeCommand
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = openMavenTerminal(
                        title = title,
                        workingDirectory = activeProject.root,
                        context = context,
                        baseArgs = args
                    )
                    if (!opened) {
                        ui?.notify(
                            "Terminal service unavailable for $title",
                            NotificationSeverity.WARNING
                        )
                    }
                }
            )

            listOf(
                mavenCommand(
                    id = "org.cosmicide.plugins.maven.cmd.sync",
                    title = "Maven: Sync Project",
                    description = "Resolve Maven dependencies and go offline",
                    args = listOf("dependency:resolve", "dependency:go-offline")
                ),
                mavenCommand(
                    id = "org.cosmicide.plugins.maven.cmd.build",
                    title = "Maven: Build",
                    description = "Compile, test, and package the Maven project",
                    args = listOf("package")
                ),
                mavenCommand(
                    id = "org.cosmicide.plugins.maven.cmd.test",
                    title = "Maven: Test",
                    description = "Run the Maven test phase",
                    args = listOf("test")
                ),
                mavenCommand(
                    id = "org.cosmicide.plugins.maven.cmd.clean",
                    title = "Maven: Clean",
                    description = "Clean Maven build outputs",
                    args = listOf("clean")
                ),
                mavenCommand(
                    id = "org.cosmicide.plugins.maven.cmd.dependencyTree",
                    title = "Maven: Dependency Tree",
                    description = "Display Maven dependency tree",
                    args = listOf("dependency:tree")
                )
            )
        }

        val javaActive = context.isPluginActive("org.cosmicide.plugins.java")
        if (javaActive) {
            context.logger.info("Maven project support registered with active Java dependency")
        } else {
            context.logger.info("Maven project support registered")
        }
    }
}

private object MavenProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.maven.projectType"
    override val displayName = "Maven projects"
    override val description = "Recognizes projects containing pom.xml"
    override val languageName = "Java"
    override val fileExtension = "java"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("pom.xml").isFile
    }
}

private class MavenProjectCreationProvider(
    private val commands: CommandExecutionService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.maven.createProject"
    override val displayName = "New Maven project"
    override val description =
        "Generate a Java quickstart, simple JAR, web app, or multi-module build"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "artifact_id",
            label = "Artifact ID",
            placeholder = "my-application",
            required = true
        ),
        PluginFormField(
            id = "group_id",
            label = "Group ID",
            defaultValue = "com.example",
            placeholder = "com.example",
            required = true
        ),
        PluginFormField(
            id = "version",
            label = "Version",
            defaultValue = "1.0-SNAPSHOT",
            required = true
        ),
        PluginFormField(
            id = "package_name",
            label = "Java package",
            description = "Leave blank to use the group ID.",
            placeholder = "com.example.app"
        ),
        PluginFormField(
            id = "kind",
            label = "Project type",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "application",
            options = listOf(
                PluginFormOption("application", "Java quickstart"),
                PluginFormOption("library", "Simple JAR project"),
                PluginFormOption("webapp", "Web application"),
                PluginFormOption("multi-module", "Multi-module application")
            )
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val artifactId = request.values["artifact_id"].orEmpty().trim()
        require(artifactId.matches(ARTIFACT_ID_REGEX)) {
            "Artifact ID may contain letters, numbers, dots, underscores, and hyphens"
        }

        val groupId = request.values["group_id"].orEmpty().trim()
        require(groupId.matches(JAVA_PACKAGE_REGEX)) {
            "Group ID must be a dot-separated Java identifier"
        }

        val version = request.values["version"].orEmpty().trim()
        require(version.matches(VERSION_REGEX)) {
            "Version contains unsupported characters"
        }

        val packageName = request.values["package_name"].orEmpty().trim().ifBlank { groupId }
        require(packageName.matches(JAVA_PACKAGE_REGEX)) {
            "Package must be a dot-separated Java identifier"
        }

        val kind = request.values["kind"].orEmpty().ifBlank { "application" }
        require(kind in MAVEN_PROJECT_KINDS) { "Unsupported Maven project type" }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(artifactId).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid artifact ID" }
        require(!root.exists()) { "A project with this artifact ID already exists" }

        reporter.report(OperationUpdate("Creating Maven project…\n"))
        try {
            when (kind) {
                "multi-module" -> {
                    check(root.mkdirs()) { "Could not create the project directory" }
                    createMultiModule(root, groupId, artifactId, version, packageName)
                }
                else -> generateFromArchetype(
                    projectsRoot = projectsRoot,
                    root = root,
                    kind = kind,
                    groupId = groupId,
                    artifactId = artifactId,
                    version = version,
                    packageName = packageName,
                    reporter = reporter
                )
            }
            check(root.resolve("pom.xml").isFile) {
                "Maven project generation completed without creating pom.xml"
            }
            root.resolve(".gitignore").writeText("target/\n**/target/\n")
        } catch (failure: Throwable) {
            if (root.exists()) root.deleteRecursively()
            throw failure
        }

        return ProjectCreationResult(
            project = MavenProjectTypeProvider.project(root),
            message = "Maven project created successfully"
        )
    }

    private suspend fun generateFromArchetype(
        projectsRoot: File,
        root: File,
        kind: String,
        groupId: String,
        artifactId: String,
        version: String,
        packageName: String,
        reporter: OperationReporter
    ) {
        val archetype = checkNotNull(MAVEN_ARCHETYPES[kind]) {
            "No Maven archetype configured for project type '$kind'"
        }
        reporter.report(
            OperationUpdate(
                "Generating ${archetype.label} with Maven Archetype…\n"
            )
        )
        val result = commands.execute(
            CommandRequest(
                command = "mvn",
                arguments = mavenArchetypeArguments(
                    archetype = archetype,
                    groupId = groupId,
                    artifactId = artifactId,
                    version = version,
                    packageName = packageName
                ),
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
            error(
                result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "mvn archetype:generate failed with exit code ${result.exitCode}"
            )
        }
    }

    private fun createMultiModule(
        root: File,
        groupId: String,
        artifactId: String,
        version: String,
        packageName: String
    ) {
        root.resolve("pom.xml").writeText(parentPom(groupId, artifactId, version))

        val libraryRoot = root.resolve("library")
        val appRoot = root.resolve("app")
        check(libraryRoot.mkdirs() && appRoot.mkdirs()) {
            "Could not create Maven modules"
        }

        libraryRoot.resolve("pom.xml").writeText(
            modulePom(
                groupId = groupId,
                parentArtifactId = artifactId,
                version = version,
                artifactId = "library"
            )
        )
        libraryRoot.writeJavaSource(
            "$packageName.library",
            "Greeting.java",
            """
                package $packageName.library;

                public final class Greeting {
                    private Greeting() {}

                    public static String message() {
                        return "Hello from $artifactId!";
                    }
                }
            """
        )

        val mainClass = "$packageName.app.Main"
        appRoot.resolve("pom.xml").writeText(
            modulePom(
                groupId = groupId,
                parentArtifactId = artifactId,
                version = version,
                artifactId = "app",
                dependencyArtifactId = "library",
                execMainClass = mainClass
            )
        )
        appRoot.writeJavaSource(
            "$packageName.app",
            "Main.java",
            """
                package $packageName.app;

                import $packageName.library.Greeting;

                public final class Main {
                    private Main() {}

                    public static void main(String[] args) {
                        System.out.println(Greeting.message());
                    }
                }
            """
        )
    }
}

private class MavenProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.maven.commands"
    override val displayName = "Maven commands"
    override val description = "Build, run, test, and inspect Maven projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!MavenProjectTypeProvider.supports(project.root)) return emptyList()

        val prefix = mavenShellPrefix(context)
        val generalFlags = mavenConfiguredShellFlags(context, includeSkipTests = false)
        val packageFlags = mavenConfiguredShellFlags(context, includeSkipTests = true)
        val runTargets = mavenRunTargetsCached(project.root)
        return buildList {
            add(
                command(
                    name = "sync",
                    command = "${prefix}mvn dependency:resolve dependency:go-offline$generalFlags",
                    label = "Sync project",
                    description = "Sync Maven project and resolve dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                command(
                    name = "resolve",
                    command = "${prefix}mvn dependency:go-offline$generalFlags",
                    label = "Resolve dependencies",
                    description = "Resolve project dependencies and plugins",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                command(
                    name = "build",
                    command = "${prefix}mvn package$packageFlags",
                    label = "Build",
                    description = "Compile, test, and package the project",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (runTargets.isNotEmpty()) {
                add(
                    ProjectCommand(
                        id = "$id.run",
                        label = "Build and run",
                        children = runTargets.map { target ->
                            command(
                                name = "run.${target.commandId}",
                                command = target.commandWithConfig(prefix, generalFlags),
                                label = target.label,
                                description = "Build and run ${target.mainClass}",
                                kind = ProjectCommandKind.RUN
                            )
                        }
                    )
                )
            }
            add(
                command(
                    name = "test",
                    command = "${prefix}mvn test$generalFlags",
                    label = "Test",
                    description = "Run the Maven test phase"
                )
            )
            add(
                command(
                    name = "clean",
                    command = "${prefix}mvn clean$generalFlags",
                    label = "Clean",
                    description = "Clean Maven build outputs"
                )
            )
        }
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

private data class MavenTaskCacheEntry(
    val fingerprint: String,
    val tasks: List<ProjectTask>
)

class MavenProjectTaskProvider(
    private val context: PluginContext? = null
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.maven.tasks"
    override val displayName = "Maven goals"
    override val description =
        "Choose a lifecycle phase or plugin goal discovered from the Maven project"

    private val taskCache = ConcurrentHashMap<String, MavenTaskCacheEntry>()

    override fun supports(project: Project): Boolean =
        MavenProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val canonicalRoot = project.root.canonicalFile
        val cacheKey = canonicalRoot.path
        val optsPrefix = context?.let(::mavenShellPrefix).orEmpty()
        val extraFlags = context?.let { mavenConfiguredShellFlags(it, includeSkipTests = false) }.orEmpty()
        val packageFlags = context?.let { mavenConfiguredShellFlags(it, includeSkipTests = true) }.orEmpty()
        val pomFingerprint = withContext(Dispatchers.IO) {
            mavenPomFiles(canonicalRoot).joinToString("|") { pom ->
                "${pom.relativeTo(canonicalRoot).invariantSeparatorsPath}:${pom.length()}:${pom.lastModified()}"
            }
        }
        val fingerprint = "$pomFingerprint|$optsPrefix|$extraFlags|$packageFlags"

        taskCache[cacheKey]?.takeIf { it.fingerprint == fingerprint }?.let { return it.tasks }

        val tasks = withContext(Dispatchers.IO) {
            mavenTasks(
                projectRoot = canonicalRoot,
                optsPrefix = optsPrefix,
                generalFlags = extraFlags,
                packageFlags = packageFlags
            )
        }
        taskCache[cacheKey] = MavenTaskCacheEntry(fingerprint, tasks)
        return tasks
    }

    fun clearCache(projectRoot: File) {
        val key = runCatching { projectRoot.canonicalFile.path }.getOrDefault(projectRoot.absolutePath)
        taskCache.remove(key)
        mavenRunTargetCache.remove(key)
        mavenRootArtifactCache.remove(key)
    }

    fun clearAll() {
        taskCache.clear()
        mavenRunTargetCache.clear()
        mavenRootArtifactCache.clear()
    }
}

private class MavenRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.maven.runConfigurations"
    override val displayName = "Maven Run Configurations"
    override val description = "Runnable Java entry points detected across Maven modules"

    override fun supports(project: Project): Boolean =
        MavenProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        val flags = mavenConfiguredShellFlags(context, includeSkipTests = false)
        val env = mavenConfiguredEnvironment(context)
        return mavenRunTargetsCached(project.root).map { target ->
            RunConfiguration(
                id = "$id.${target.commandId}",
                name = "Maven: ${target.label}",
                command = target.commandWithConfig(prefix = "", extraFlags = flags),
                workingDirectory = project.root,
                environment = env,
                description = "Build and run ${target.mainClass}",
                supportsDebug = true
            )
        }
    }
}

internal fun mavenTasks(
    projectRoot: File,
    optsPrefix: String = "",
    generalFlags: String = "",
    packageFlags: String = ""
): List<ProjectTask> {
    val (detectedPlugins, configuredGoals) = collectPomPluginMetadata(projectRoot)
    val packaging = mavenRootPackaging(projectRoot)

    return buildList {
        addGoalTasks(
            group = "Lifecycle",
            goals = listOf(
                "clean" to "Clean",
                "validate" to "Validate",
                "compile" to "Compile",
                "test" to "Test",
                "package" to "Package",
                "verify" to "Verify",
                "install" to "Install locally"
            ),
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        addGoalTasks(
            group = "Dependencies",
            goals = listOf(
                "dependency:resolve" to "Resolve",
                "dependency:tree" to "Dependency tree",
                "dependency:analyze" to "Analyze",
                "dependency:resolve-sources" to "Download sources",
                "dependency:copy-dependencies" to "Copy dependencies"
            ),
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        addGoalTasks(
            group = "Project information",
            goals = listOf(
                "help:effective-pom" to "Effective POM",
                "help:active-profiles" to "Active profiles",
                "help:effective-settings" to "Effective settings",
                "help:all-profiles" to "All profiles"
            ),
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        addGoalTasks(
            group = "Documentation",
            goals = listOf(
                "javadoc:javadoc" to "Generate Javadoc",
                "site:site" to "Generate project site"
            ),
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        addGoalTasks(
            group = "Plugin goals",
            goals = detectedPluginGoals(packaging, detectedPlugins),
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        addGoalTasks(
            group = "Configured executions",
            goals = configuredGoals.map { goal -> goal to goal },
            optsPrefix = optsPrefix,
            generalFlags = generalFlags,
            packageFlags = packageFlags
        )
        add(
            ProjectTask(
                id = "org.cosmicide.plugins.maven.tasks.custom",
                label = "Custom goals…",
                command = CUSTOM_MAVEN_GOALS_COMMAND,
                description = "Enter any Maven goals and options in the terminal",
                group = "Other"
            )
        )
    }.distinctBy(ProjectTask::id)
}

private fun MutableList<ProjectTask>.addGoalTasks(
    group: String,
    goals: List<Pair<String, String>>,
    optsPrefix: String = "",
    generalFlags: String = "",
    packageFlags: String = ""
) {
    goals.forEach { (goal, label) ->
        val flags = if (goal == "package" || goal == "install" || goal == "verify") packageFlags else generalFlags
        add(
            ProjectTask(
                id = "org.cosmicide.plugins.maven.tasks.${group.commandId()}.${goal.commandId()}",
                label = label,
                command = "${optsPrefix}mvn $goal$flags",
                description = "Run mvn $goal",
                group = group
            )
        )
    }
}

private fun detectedPluginGoals(
    packaging: String,
    plugins: Set<String>
): List<Pair<String, String>> = buildList {
    if (packaging == "war" || "maven-war-plugin" in plugins) {
        add("war:war" to "Build WAR")
        add("war:exploded" to "Exploded WAR")
        add("war:inplace" to "In-place WAR")
    }
    if ("exec-maven-plugin" in plugins) {
        add("exec:java" to "Exec Java")
        add("exec:exec" to "Exec program")
    }
    if ("spring-boot-maven-plugin" in plugins) {
        add("spring-boot:run" to "Spring Boot run")
        add("spring-boot:repackage" to "Spring Boot repackage")
    }
    if ("quarkus-maven-plugin" in plugins) {
        add("quarkus:dev" to "Quarkus dev")
        add("quarkus:build" to "Quarkus build")
    }
    if ("javafx-maven-plugin" in plugins) {
        add("javafx:run" to "JavaFX run")
    }
    if ("maven-shade-plugin" in plugins) {
        add("shade:shade" to "Shade JAR")
    }
    if ("maven-assembly-plugin" in plugins) {
        add("assembly:single" to "Build assembly")
    }
    if ("maven-checkstyle-plugin" in plugins) {
        add("checkstyle:check" to "Checkstyle")
    }
    if ("spotless-maven-plugin" in plugins) {
        add("spotless:check" to "Spotless check")
        add("spotless:apply" to "Spotless apply")
    }
    if ("maven-javadoc-plugin" in plugins) {
        add("javadoc:javadoc" to "Generate Javadoc")
    }
}

internal data class MavenRunTarget(
    val modulePath: String,
    val mainClass: String
) {
    val label: String
        get() = if (modulePath == ".") mainClass else "$modulePath — $mainClass"

    val commandId: String
        get() = "$modulePath:$mainClass".commandId()

    val command: String
        get() = commandWithConfig(prefix = "", extraFlags = "")

    fun commandWithConfig(prefix: String, extraFlags: String): String {
        val execGoal = "org.codehaus.mojo:exec-maven-plugin:$EXEC_PLUGIN_VERSION:java"
        val mainOption = "-Dexec.mainClass=${mainClass.shellQuote()}"
        return if (modulePath == ".") {
            "${prefix}mvn compile$extraFlags $execGoal $mainOption"
        } else {
            val module = modulePath.shellQuote()
            "${prefix}mvn -pl $module -am install -DskipTests$extraFlags && " +
                    "${prefix}mvn -pl $module$extraFlags $execGoal $mainOption"
        }
    }
}

private data class MavenRunTargetCacheEntry(
    val stampMs: Long,
    val targets: List<MavenRunTarget>
)

private val mavenRunTargetCache = ConcurrentHashMap<String, MavenRunTargetCacheEntry>()

internal fun mavenRunTargetsCached(projectRoot: File): List<MavenRunTarget> {
    val rootPath = runCatching { projectRoot.canonicalFile.path }.getOrDefault(projectRoot.absolutePath)
    val now = System.currentTimeMillis()
    val existing = mavenRunTargetCache[rootPath]
    if (existing != null && now - existing.stampMs < 5_000L) {
        return existing.targets
    }
    return mavenRunTargets(projectRoot).also { targets ->
        mavenRunTargetCache[rootPath] = MavenRunTargetCacheEntry(now, targets)
    }
}

internal fun mavenRunTargets(projectRoot: File): List<MavenRunTarget> {
    return mavenPomFiles(projectRoot)
        .flatMap { pom ->
            val moduleRoot = checkNotNull(pom.parentFile)
            val modulePath = moduleRoot.relativeTo(projectRoot)
                .invariantSeparatorsPath
                .ifBlank { "." }
            val sourceRoot = moduleRoot.resolve("src/main/java")
            if (!sourceRoot.isDirectory) {
                emptySequence()
            } else {
                sourceRoot.walkTopDown()
                    .filter { source -> source.isFile && source.extension == "java" }
                    .mapNotNull { source ->
                        val rawText = runCatching { source.readText() }.getOrDefault("")
                        val stripped = rawText
                            .replace(JAVA_BLOCK_COMMENT_REGEX, " ")
                            .replace(JAVA_LINE_COMMENT_REGEX, " ")
                        if (!JAVA_MAIN_METHOD_REGEX.containsMatchIn(stripped)) return@mapNotNull null
                        val packageName = JAVA_PACKAGE_DECLARATION_REGEX
                            .find(rawText)
                            ?.groupValues
                            ?.get(1)
                        val className = source.nameWithoutExtension
                        MavenRunTarget(
                            modulePath = modulePath,
                            mainClass = listOfNotNull(packageName, className).joinToString(".")
                        )
                    }
            }
        }
        .distinctBy { "${it.modulePath}:${it.mainClass}" }
        .toList()
}

private fun collectPomPluginMetadata(projectRoot: File): Pair<Set<String>, List<String>> {
    val pluginArtifacts = linkedSetOf<String>()
    val configuredGoals = linkedSetOf<String>()
    mavenPomFiles(projectRoot).forEach { pom ->
        val text = runCatching { pom.readText() }.getOrDefault("")
        MAVEN_PLUGIN_BLOCK_REGEX.findAll(text).forEach { plugin ->
            val pluginBody = plugin.groupValues[1]
            val artifactId = MAVEN_ARTIFACT_ID_REGEX
                .find(pluginBody)
                ?.groupValues
                ?.get(1)
                ?: return@forEach
            pluginArtifacts += artifactId.lowercase()
            val prefix = mavenPluginPrefix(artifactId)
            MAVEN_GOAL_REGEX.findAll(pluginBody).forEach { goal ->
                configuredGoals += "$prefix:${goal.groupValues[1]}"
            }
        }
    }
    return pluginArtifacts to configuredGoals.toList()
}

internal fun mavenPluginArtifactIds(projectRoot: File): Set<String> =
    collectPomPluginMetadata(projectRoot).first

internal fun mavenConfiguredGoals(projectRoot: File): List<String> =
    collectPomPluginMetadata(projectRoot).second

internal fun mavenRootPackaging(projectRoot: File): String {
    val text = runCatching { projectRoot.resolve("pom.xml").readText() }.getOrDefault("")
    return MAVEN_PACKAGING_REGEX.find(text)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "jar" }
}

private fun mavenPomFiles(projectRoot: File): Sequence<File> {
    return projectRoot.walkTopDown()
        .onEnter { directory ->
            directory == projectRoot ||
                    directory.name !in MAVEN_SCAN_EXCLUDED_DIRECTORIES
        }
        .filter { it.isFile && it.name == "pom.xml" }
        .sortedWith(
            compareBy<File>(
                { it.relativeTo(projectRoot).invariantSeparatorsPath.count { char -> char == '/' } },
                { it.relativeTo(projectRoot).invariantSeparatorsPath }
            )
        )
}

private fun File.writeJavaSource(
    packageName: String,
    fileName: String,
    source: String
) {
    val directory = resolve("src/main/java/${packageName.replace('.', '/')}")
    check(directory.mkdirs()) { "Could not create Java source directory" }
    directory.resolve(fileName).writeText(source.trimIndent() + "\n")
}

internal data class MavenArchetype(
    val artifactId: String,
    val version: String,
    val label: String,
    val properties: Map<String, String> = emptyMap()
)

internal fun mavenArchetypeArguments(
    archetype: MavenArchetype,
    groupId: String,
    artifactId: String,
    version: String,
    packageName: String
): List<String> = buildList {
    add(MAVEN_ARCHETYPE_GENERATE_GOAL)
    add("-B")
    add("-DarchetypeCatalog=internal")
    add("-DarchetypeGroupId=$MAVEN_ARCHETYPE_GROUP")
    add("-DarchetypeArtifactId=${archetype.artifactId}")
    add("-DarchetypeVersion=${archetype.version}")
    add("-DgroupId=$groupId")
    add("-DartifactId=$artifactId")
    add("-Dversion=$version")
    add("-Dpackage=$packageName")
    archetype.properties.forEach { (name, value) ->
        add("-D$name=$value")
    }
}

internal fun parentPom(
    groupId: String,
    artifactId: String,
    version: String
): String = """
    <?xml version="1.0" encoding="UTF-8"?>
    <project xmlns="http://maven.apache.org/POM/4.0.0"
             xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
             xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
      <modelVersion>4.0.0</modelVersion>

      <groupId>$groupId</groupId>
      <artifactId>$artifactId</artifactId>
      <version>$version</version>
      <packaging>pom</packaging>

    ${mavenProperties().prependIndent("  ")}
      <modules>
        <module>library</module>
        <module>app</module>
      </modules>
    </project>
""".trimIndent().trimStart() + "\n"

internal fun modulePom(
    groupId: String,
    parentArtifactId: String,
    version: String,
    artifactId: String,
    dependencyArtifactId: String? = null,
    execMainClass: String? = null
): String {
    val dependency = dependencyArtifactId?.let {
        """
            <dependencies>
              <dependency>
                <groupId>$groupId</groupId>
                <artifactId>$it</artifactId>
                <version>${'$'}{project.version}</version>
              </dependency>
            </dependencies>
        """.trimIndent()
    }.orEmpty()

    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <project xmlns="http://maven.apache.org/POM/4.0.0"
                 xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                 xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
          <modelVersion>4.0.0</modelVersion>

          <parent>
            <groupId>$groupId</groupId>
            <artifactId>$parentArtifactId</artifactId>
            <version>$version</version>
          </parent>

          <artifactId>$artifactId</artifactId>

        ${dependency.prependIndent("  ")}
        ${mavenBuild(execMainClass).prependIndent("  ")}
        </project>
    """.trimIndent().trimStart() + "\n"
}

private fun mavenProperties(): String = """
    <properties>
      <maven.compiler.release>17</maven.compiler.release>
      <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>
""".trimIndent()

private fun mavenBuild(execMainClass: String?): String {
    val execPlugin = execMainClass?.let {
        """
            <plugin>
              <groupId>org.codehaus.mojo</groupId>
              <artifactId>exec-maven-plugin</artifactId>
              <version>$EXEC_PLUGIN_VERSION</version>
              <configuration>
                <mainClass>$it</mainClass>
              </configuration>
            </plugin>
        """.trimIndent()
    }

    return """
        <build>
          <plugins>
            <plugin>
              <groupId>org.apache.maven.plugins</groupId>
              <artifactId>maven-compiler-plugin</artifactId>
              <version>$COMPILER_PLUGIN_VERSION</version>
            </plugin>
            <plugin>
              <groupId>org.apache.maven.plugins</groupId>
              <artifactId>maven-surefire-plugin</artifactId>
              <version>$SUREFIRE_PLUGIN_VERSION</version>
            </plugin>
        ${execPlugin?.prependIndent("    ").orEmpty()}
          </plugins>
        </build>
    """.trimIndent()
}

private fun String.shellQuote(): String = "'${replace("'", "'\"'\"'")}'"

private fun String.commandId(): String {
    val readable = replace(Regex("[^A-Za-z0-9_.-]"), "_")
    return "$readable.${hashCode().toUInt().toString(16)}"
}

private fun mavenPluginPrefix(artifactId: String): String {
    return when {
        artifactId.startsWith("maven-") && artifactId.endsWith("-plugin") ->
            artifactId.removePrefix("maven-").removeSuffix("-plugin")
        artifactId.endsWith("-maven-plugin") ->
            artifactId.removeSuffix("-maven-plugin")
        artifactId.endsWith("-plugin") ->
            artifactId.removeSuffix("-plugin")
        else -> artifactId
    }
}

private val MAVEN_INSTALL_COMMAND = $$"""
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
    sdk install maven < /dev/null || true
""".trimIndent()
private const val MAVEN_ARCHETYPE_GENERATE_GOAL =
    "org.apache.maven.plugins:maven-archetype-plugin:3.4.1:generate"
private const val MAVEN_ARCHETYPE_GROUP = "org.apache.maven.archetypes"
private const val COMPILER_PLUGIN_VERSION = "3.14.1"
private const val SUREFIRE_PLUGIN_VERSION = "3.5.5"
private const val EXEC_PLUGIN_VERSION = "3.6.3"
private val MAVEN_ARCHETYPES = mapOf(
    "application" to MavenArchetype(
        artifactId = "maven-archetype-quickstart",
        version = "1.5",
        label = "Java quickstart",
        properties = mapOf(
            "javaCompilerVersion" to "17",
            "junitVersion" to "5.11.0"
        )
    ),
    "library" to MavenArchetype(
        artifactId = "maven-archetype-simple",
        version = "1.5",
        label = "simple JAR project"
    ),
    "webapp" to MavenArchetype(
        artifactId = "maven-archetype-webapp",
        version = "1.5",
        label = "web application"
    )
)
private val MAVEN_PROJECT_KINDS = setOf(
    "application",
    "library",
    "webapp",
    "multi-module"
)
private val MAVEN_SCAN_EXCLUDED_DIRECTORIES = setOf(
    ".git",
    ".gradle",
    ".idea",
    "build",
    "target"
)
private val ARTIFACT_ID_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
private val JAVA_PACKAGE_REGEX =
    Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
private val VERSION_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._+-]*")
private val JAVA_MAIN_METHOD_REGEX = Regex(
    """\bpublic\s+static\s+void\s+main\s*\(\s*(?:final\s+)?String\s*(?:\[\s*]\s*\w+|\w+\s*\[\s*]|\.\.\.\s*\w+)\s*\)"""
)
private val JAVA_BLOCK_COMMENT_REGEX = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
private val JAVA_LINE_COMMENT_REGEX = Regex("""(?m)//.*$""")
private val JAVA_PACKAGE_DECLARATION_REGEX =
    Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;""")
private val MAVEN_PACKAGING_REGEX =
    Regex("""<packaging>\s*([^<]+)\s*</packaging>""", RegexOption.IGNORE_CASE)
private val MAVEN_PLUGIN_BLOCK_REGEX = Regex(
    """<plugin\b[^>]*>(.*?)</plugin>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val MAVEN_ARTIFACT_ID_REGEX =
    Regex("""<artifactId>\s*([A-Za-z0-9_.-]+)\s*</artifactId>""", RegexOption.IGNORE_CASE)
private val MAVEN_GOAL_REGEX =
    Regex("""<goal>\s*([A-Za-z0-9_.-]+)\s*</goal>""", RegexOption.IGNORE_CASE)
private const val CUSTOM_MAVEN_GOALS_COMMAND =
    "printf 'Maven goals and options: '; IFS= read -r goals; " +
            "if [ -z \"\$goals\" ]; then echo 'No goals entered.'; " +
            "else set -f; mvn \$goals; fi"

private fun mavenConfiguredArgs(
    context: PluginContext,
    baseArgs: List<String> = emptyList()
): List<String> = buildList {
    addAll(baseArgs)
    if (context.settings.getBoolean("offlineMode", false) && "-o" !in baseArgs) add("-o")
    if (context.settings.getBoolean("skipTests", false) &&
        baseArgs.any { it == "package" || it == "install" || it == "verify" } &&
        "-DskipTests" !in baseArgs
    ) {
        add("-DskipTests")
    }
    val threads = context.settings.getInt("threads", 1)
    if (threads > 1 && "-T" !in baseArgs) {
        add("-T")
        add(threads.toString())
    }
    if (context.settings.getBoolean("debugOutput", false) && "-X" !in baseArgs) add("-X")
    val profiles = context.settings.getString("activeProfiles", "").trim()
    if (profiles.isNotEmpty() && "-P" !in baseArgs) {
        add("-P")
        add(profiles)
    }
    val settingsXml = context.settings.getString("customSettingsXml", "").trim()
    if (settingsXml.isNotEmpty() && "-s" !in baseArgs) {
        add("-s")
        add(settingsXml)
    }
    addAll(splitShellArguments(context.settings.getString("extraMavenArgs", "")))
}

private fun mavenConfiguredShellFlags(
    context: PluginContext,
    includeSkipTests: Boolean
): String {
    val args = buildList {
        if (context.settings.getBoolean("offlineMode", false)) add("-o")
        if (includeSkipTests && context.settings.getBoolean("skipTests", false)) add("-DskipTests")
        val threads = context.settings.getInt("threads", 1)
        if (threads > 1) {
            add("-T")
            add(threads.toString())
        }
        if (context.settings.getBoolean("debugOutput", false)) add("-X")
        val profiles = context.settings.getString("activeProfiles", "").trim()
        if (profiles.isNotEmpty()) {
            add("-P")
            add(profiles)
        }
        val settingsXml = context.settings.getString("customSettingsXml", "").trim()
        if (settingsXml.isNotEmpty()) {
            add("-s")
            add(settingsXml)
        }
        addAll(splitShellArguments(context.settings.getString("extraMavenArgs", "")))
    }
    return if (args.isEmpty()) "" else args.joinToString(" ", prefix = " ") { it.shellQuote() }
}

private fun mavenConfiguredEnvironment(context: PluginContext): Map<String, String> {
    val opts = context.settings.getString("mavenOpts", "").trim()
    return if (opts.isNotEmpty()) mapOf("MAVEN_OPTS" to opts) else emptyMap()
}

private fun mavenShellPrefix(context: PluginContext): String {
    val opts = context.settings.getString("mavenOpts", "").trim()
    return if (opts.isNotEmpty()) "MAVEN_OPTS=${opts.shellQuote()} " else ""
}

private fun openMavenTerminal(
    title: String,
    workingDirectory: File,
    context: PluginContext,
    baseArgs: List<String>
): Boolean {
    val terminal = context.services.get(IdeServices.TERMINAL) ?: return false
    val finalArgs = mavenConfiguredArgs(context, baseArgs)
    val opts = context.settings.getString("mavenOpts", "").trim()
    return if (opts.isNotEmpty()) {
        val cmdLine = "MAVEN_OPTS=${opts.shellQuote()} mvn ${finalArgs.joinToString(" ") { it.shellQuote() }}"
        terminal.openTerminal(
            title = title,
            workingDirectory = workingDirectory,
            command = "sh",
            arguments = listOf("-c", cmdLine)
        )
    } else {
        terminal.openTerminal(
            title = title,
            workingDirectory = workingDirectory,
            command = "mvn",
            arguments = finalArgs
        )
    }
}

private fun splitShellArguments(raw: String): List<String> {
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

private data class MavenRootArtifactCacheEntry(
    val lastModified: Long,
    val length: Long,
    val artifactId: String?
)

private val mavenRootArtifactCache = ConcurrentHashMap<String, MavenRootArtifactCacheEntry>()

private fun mavenRootArtifactId(projectRoot: File): String? {
    val pom = projectRoot.resolve("pom.xml")
    if (!pom.isFile) return null
    val key = runCatching { projectRoot.canonicalFile.path }.getOrDefault(projectRoot.absolutePath)
    val mtime = pom.lastModified()
    val size = pom.length()
    mavenRootArtifactCache[key]
        ?.takeIf { it.lastModified == mtime && it.length == size }
        ?.let { return it.artifactId }
    val text = runCatching { pom.readText() }.getOrDefault("")
    val withoutParent =
        text.replace(Regex("""<parent\b[^>]*>.*?</parent>""", RegexOption.DOT_MATCHES_ALL), "")
    val parsed = MAVEN_ARTIFACT_ID_REGEX.find(withoutParent)?.groupValues?.getOrNull(1)
    mavenRootArtifactCache[key] = MavenRootArtifactCacheEntry(mtime, size, parsed)
    return parsed
}

private class MavenProjectActionProvider(
    private val context: PluginContext,
    private val commands: CommandExecutionService
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.maven.actions"
    override val displayName = "Maven Actions"
    override val description = "Clean, resolve dependencies, or verify Maven projects"

    override fun actions(project: Project): List<ProjectAction> {
        if (!MavenProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("clean", "Maven: Clean", "Remove Maven target directory"),
            ProjectAction(
                "resolve",
                "Maven: Resolve dependencies",
                "Resolve and download Maven dependencies"
            ),
            ProjectAction("verify", "Maven: Verify", "Run compile, test, and verify lifecycle")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val baseArgs = when (request.actionId) {
            "clean" -> listOf("clean")
            "resolve" -> listOf("dependency:resolve", "dependency:go-offline")
            "verify" -> listOf("verify")
            else -> error("Unsupported Maven action: ${request.actionId}")
        }
        val args = mavenConfiguredArgs(context) + baseArgs
        val env = mavenConfiguredEnvironment(context)
        reporter.report(OperationUpdate("Running mvn ${args.joinToString(" ")}…\n"))
        val result = commands.execute(
            CommandRequest(
                command = "mvn",
                arguments = args,
                workingDirectory = request.project.root,
                environment = env
            )
        ) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(result.successful) {
            result.output.lineSequence().lastOrNull(String::isNotBlank)
                ?: "Maven failed (${result.exitCode})"
        }
        return ProjectActionResult("Maven ${request.actionId} completed", refreshProject = true)
    }
}

private object MavenCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.maven.completions"
    override val displayName = "Maven POM Snippets"
    override val description = "Provides common pom.xml XML snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "pom.xml"

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                label = "dependency",
                kind = CompletionItemKind.Snippet,
                detail = "Maven dependency element",
                insertText = "<dependency>\n    <groupId>com.example</groupId>\n    <artifactId>artifact</artifactId>\n    <version>1.0.0</version>\n</dependency>",
                isSnippet = true
            ),
            CompletionItem(
                label = "plugin",
                kind = CompletionItemKind.Snippet,
                detail = "Maven build plugin",
                insertText = "<plugin>\n    <groupId>org.apache.maven.plugins</groupId>\n    <artifactId>maven-compiler-plugin</artifactId>\n    <version>3.14.1</version>\n</plugin>",
                isSnippet = true
            ),
            CompletionItem(
                label = "properties",
                kind = CompletionItemKind.Snippet,
                detail = "Maven properties block",
                insertText = "<properties>\n    <maven.compiler.release>17</maven.compiler.release>\n    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>\n</properties>",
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
