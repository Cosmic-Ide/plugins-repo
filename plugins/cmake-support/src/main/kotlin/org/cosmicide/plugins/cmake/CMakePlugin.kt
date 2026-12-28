package org.cosmicide.plugins.cmake

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.core.editor.completion.CompletionItem
import org.cosmicide.core.editor.completion.CompletionItemKind
import org.cosmicide.core.editor.model.TextPosition
import org.cosmicide.editor.CompletionProvider
import org.cosmicide.editor.EditorDocumentContext
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.HoverProvider
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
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

class CMakePlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.cmake",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.cmake.installTools",
            label = "Install CMake tools",
            command = CMAKE_INSTALL_COMMAND,
            description = "Install CMake and Make."
        )
    )
) {
    override fun activate(context: PluginContext) {
        context.registerDisposable {
            cmakeTargetCache.clear()
        }
        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = CMakeProjectTypeProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = CMakeProjectCreationProvider,
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = CMakeProjectCommandProvider(context),
            priority = 350
        )
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = CMakeRunConfigurationProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = CMakeProjectTaskProvider(context),
            priority = 350
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = CMakeProjectActionProvider(commandService, context),
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = CMakeCompletionProvider,
            priority = 350
        )
        context.register(
            point = EditorExtensionPoints.HOVER_PROVIDER,
            extension = CMakeHoverProvider,
            priority = 350
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.cmake.settings",
            label = "CMake",
            description = "Configure default build type, generator, compilers, parallel jobs, and compile_commands.json export"
        ) {
            section("Configuration") {
                add(
                    PluginSettingSpec.Choice(
                        key = "buildType",
                        title = "Default build type",
                        summary = "CMAKE_BUILD_TYPE used for configure commands",
                        defaultValue = "Debug",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "Debug",
                                "Debug",
                                "Unoptimized with debug symbols"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "Release",
                                "Release",
                                "Optimized release build"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "RelWithDebInfo",
                                "RelWithDebInfo",
                                "Optimized with debug info"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "MinSizeRel",
                                "MinSizeRel",
                                "Size-optimized release"
                            )
                        )
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = "generator",
                        title = "CMake generator (-G)",
                        summary = "Build system generator used when configuring projects",
                        defaultValue = "Unix Makefiles",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption(
                                "Unix Makefiles",
                                "Unix Makefiles",
                                "Standard POSIX Makefiles"
                            ),
                            PluginSettingSpec.ChoiceOption(
                                "Ninja",
                                "Ninja",
                                "Fast incremental Ninja builds (requires ninja package)"
                            )
                        )
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "buildDirectory",
                        title = "Build directory",
                        summary = "Directory for generated Makefiles and objects",
                        defaultValue = "build",
                        placeholder = "build"
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = "parallelJobs",
                        title = "Parallel build jobs (-j)",
                        summary = "Number of parallel jobs passed to cmake --build",
                        defaultValue = 4,
                        minValue = 1,
                        maxValue = 16
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "exportCompileCommands",
                        title = "Export compile_commands.json",
                        summary = "Symlink compile_commands.json to project root for clangd",
                        defaultValue = true
                    )
                )
            }
            section("Toolchain & Flags") {
                add(
                    PluginSettingSpec.Text(
                        key = "cCompiler",
                        title = "C compiler (CMAKE_C_COMPILER)",
                        summary = "Leave blank to auto-detect system C compiler",
                        defaultValue = "",
                        placeholder = "clang"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "cxxCompiler",
                        title = "C++ compiler (CMAKE_CXX_COMPILER)",
                        summary = "Leave blank to auto-detect system C++ compiler",
                        defaultValue = "",
                        placeholder = "clang++"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "extraConfigureArgs",
                        title = "Extra configure arguments",
                        summary = "Additional -D flags or CMake options passed during configure",
                        defaultValue = "",
                        placeholder = "-DBUILD_TESTING=ON"
                    )
                )
            }
        }
        context.launch {
            context.events.observe<WorkspaceEvent.DocumentSaved>().collect { event ->
                val fileName = event.file.name
                if (fileName == "CMakeLists.txt" || fileName.endsWith(".cmake") || fileName == "CMakePresets.json") {
                    cmakeTargetCache.remove(runCatching { event.project.root.canonicalFile.path }.getOrDefault(event.project.root.absolutePath))
                }
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.cmake.statusBar",
            displayName = "CMake Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!CMakeProjectTypeProvider.supports(project.root)) {
                return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            }
            combine(
                context.settings.observeString("buildType", "Debug"),
                context.settings.observeString("generator", "Unix Makefiles")
            ) { buildType, _ ->
                val targetCount = cmakeExecutableTargetsCached(project.root).size
                StatusBarItem(
                    id = "cmake.status",
                    text = "CMake · $buildType ($targetCount)",
                    icon = "build",
                    tooltip = "Click to switch CMake build type or configure",
                    alignment = StatusBarAlignment.END,
                    priority = 150,
                    tone = if (buildType == "Debug") StatusBarTone.ACCENT else StatusBarTone.NEUTRAL,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "CMake Build Type & Actions",
                                items = listOf(
                                    QuickPickItem(
                                        "Debug",
                                        "Configure Debug",
                                        "Switch to Debug & configure"
                                    ),
                                    QuickPickItem(
                                        "Release",
                                        "Configure Release",
                                        "Switch to Release & configure"
                                    ),
                                    QuickPickItem(
                                        "RelWithDebInfo",
                                        "Configure RelWithDebInfo",
                                        "Switch to RelWithDebInfo & configure"
                                    ),
                                    QuickPickItem(
                                        "build",
                                        "Build Project",
                                        "Build configured targets"
                                    )
                                ),
                                placeholder = "Select CMake action…"
                            ) ?: return@launch
                            val cfg = cmakeConfig(context)
                            if (picked.id == "build") {
                                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                    title = "CMake Build",
                                    workingDirectory = project.root,
                                    command = "cmake",
                                    arguments = listOf(
                                        "--build",
                                        cfg.buildDir,
                                        "--parallel",
                                        cfg.jobs.toString()
                                    )
                                )
                            } else {
                                context.settings.putString("buildType", picked.id)
                                val cmd = cfg.copy(buildType = picked.id).configureCommand()
                                context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                    title = "CMake Configure (${picked.id})",
                                    workingDirectory = project.root,
                                    command = "sh",
                                    arguments = listOf("-c", cmd)
                                )
                            }
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.cmake.ideCommands",
            displayName = "CMake commands",
            description = "Command Palette actions for CMake configure, build, run, and test"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.cmake.cmd.installTools",
                    title = "CMake: Install tools",
                    category = "CMake",
                    description = "Install CMake and Make"
                ) { cmdContext ->
                    val workingDir = cmdContext.project?.root
                        ?: context.services.get(IdeServices.WORKSPACE)?.activeProject?.value?.root
                        ?: context.services.get(PluginStorage.KEY)?.dataDir
                        ?: File(".")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    if (terminal?.openTerminal(
                            "Install CMake Tools",
                            workingDir,
                            "sh",
                            listOf("-c", CMAKE_INSTALL_COMMAND)
                        ) == true
                    ) {
                        ui?.notify("Installing CMake and Make…", NotificationSeverity.INFO)
                    } else {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                cmakeShellCommand(
                    context,
                    "configureDebug",
                    "CMake: Configure (Debug)",
                    "Configure a Debug build"
                ) { cmakeConfig(context).copy(buildType = "Debug").configureCommand() },
                cmakeShellCommand(
                    context,
                    "configureRelease",
                    "CMake: Configure (Release)",
                    "Configure an optimized Release build"
                ) { cmakeConfig(context).copy(buildType = "Release").configureCommand() },
                cmakeDirectCommand(
                    context,
                    "build",
                    "CMake: Build",
                    "Build the configured CMake project",
                    "cmake"
                ) { cfg -> listOf("--build", cfg.buildDir, "--parallel", cfg.jobs.toString()) },
                IdeCommand(
                    id = "org.cosmicide.plugins.cmake.cmd.run",
                    title = "CMake: Build and run target",
                    category = "CMake",
                    description = "Build and run an executable target declared in CMakeLists.txt",
                    isEnabled = { cmdContext ->
                        val project = cmdContext.project
                        project != null && CMakeProjectTypeProvider.supports(project.root)
                    }
                ) { cmdContext ->
                    val project = cmdContext.project ?: return@IdeCommand
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val targets = withContext(Dispatchers.IO) { cmakeExecutableTargetsCached(project.root) }
                    if (targets.isEmpty()) {
                        ui?.notify(
                            "No CMake executable targets found",
                            NotificationSeverity.WARNING
                        )
                        return@IdeCommand
                    }
                    val chosen = if (targets.size == 1) {
                        targets.first()
                    } else {
                        val picked = ui?.showQuickPick(
                            title = "Select CMake Target",
                            items = targets.map {
                                QuickPickItem(
                                    id = it.name,
                                    label = it.name,
                                    description = "Executable target"
                                )
                            },
                            placeholder = "Filter CMake targets…"
                        )
                        targets.firstOrNull { it.name == picked?.id } ?: return@IdeCommand
                    }
                    val cmd = cmakeConfig(context).buildAndRunCommand(chosen.name)
                    if (terminal?.openTerminal(
                            "Run ${chosen.name}",
                            project.root,
                            "sh",
                            listOf("-c", cmd)
                        ) != true
                    ) {
                        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                    }
                },
                cmakeDirectCommand(
                    context,
                    "test",
                    "CMake: Run tests",
                    "Run tests registered with CTest",
                    "ctest"
                ) { cfg -> listOf("--test-dir", cfg.buildDir, "--output-on-failure") },
                cmakeDirectCommand(
                    context,
                    "install",
                    "CMake: Install",
                    "Install the configured project",
                    "cmake"
                ) { cfg -> listOf("--install", cfg.buildDir) },
                cmakeDirectCommand(
                    context,
                    "clean",
                    "CMake: Clean",
                    "Clean generated build outputs",
                    "cmake"
                ) { cfg -> listOf("--build", cfg.buildDir, "--target", "clean") }
            )
        }

        val clangdActive = context.isPluginActive("org.cosmicide.plugins.clangd")
        context.logger.info("CMake project support registered (Clangd Support: ${if (clangdActive) "active" else "not active"})")
    }
}

private fun cmakeShellCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    shellCommandSupplier: () -> String
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.cmake.cmd.$key",
    title = title,
    category = "CMake",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && CMakeProjectTypeProvider.supports(project.root)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    if (terminal?.openTerminal(title, project.root, "sh", listOf("-c", shellCommandSupplier())) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private fun cmakeDirectCommand(
    context: PluginContext,
    key: String,
    title: String,
    description: String,
    executable: String,
    argsSupplier: (CMakeConfig) -> List<String>
): IdeCommand = IdeCommand(
    id = "org.cosmicide.plugins.cmake.cmd.$key",
    title = title,
    category = "CMake",
    description = description,
    isEnabled = { cmdContext ->
        val project = cmdContext.project
        project != null && CMakeProjectTypeProvider.supports(project.root)
    }
) { cmdContext ->
    val project = cmdContext.project ?: return@IdeCommand
    val terminal = context.services.get(IdeServices.TERMINAL)
    val ui = context.services.get(IdeServices.USER_INTERACTION)
    val args = argsSupplier(cmakeConfig(context))
    if (terminal?.openTerminal(title, project.root, executable, args) != true) {
        ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
    }
}

private class CMakeRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.cmake.runConfigurations"
    override val displayName = "CMake run configurations"
    override val description = "Run configurations for declared CMake executable targets"

    override fun supports(project: Project): Boolean =
        CMakeProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        val cfg = cmakeConfig(context)
        return withContext(Dispatchers.IO) { cmakeExecutableTargetsCached(project.root) }.map { target ->
            RunConfiguration(
                id = "org.cosmicide.plugins.cmake.run.${target.commandId}",
                name = target.name,
                command = cfg.buildAndRunCommand(target.name),
                workingDirectory = project.root,
                description = "Build and run the ${target.name} executable",
                supportsDebug = true
            )
        }
    }
}

private object CMakeProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.cmake.projectType"
    override val displayName = "CMake projects"
    override val description = "Recognizes projects containing CMakeLists.txt"
    override val languageName = "CMake"
    override val fileExtension = "cmake"

    override fun supports(projectRoot: File): Boolean {
        return projectRoot.resolve("CMakeLists.txt").isFile
    }
}

private object CMakeProjectCreationProvider : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.cmake.createProject"
    override val displayName = "New CMake project"
    override val description = "Create a C or C++ CMake project"
    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "hello-cmake",
            required = true
        ),
        PluginFormField(
            id = "language",
            label = "Language",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "cpp",
            options = listOf(
                PluginFormOption("cpp", "C++"),
                PluginFormOption("c", "C")
            )
        ),
        PluginFormField(
            id = "kind",
            label = "Target type",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "executable",
            options = listOf(
                PluginFormOption("executable", "Executable"),
                PluginFormOption("library", "Static library")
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

        val language = request.values["language"].orEmpty().ifBlank { "cpp" }
        require(language == "c" || language == "cpp") {
            "Unsupported CMake project language"
        }

        val kind = request.values["kind"].orEmpty().ifBlank { "executable" }
        require(kind == "executable" || kind == "library") {
            "Unsupported CMake target type"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        reporter.report(OperationUpdate("Creating CMake project…\n"))
        try {
            check(root.mkdirs()) { "Could not create the project directory" }

            val sourceExtension = if (language == "c") "c" else "cpp"
            val languageName = if (language == "c") "C" else "CXX"
            val sourceFile = if (kind == "executable") {
                "src/main.$sourceExtension"
            } else {
                "src/$name.$sourceExtension"
            }
            val targetCommand = if (kind == "executable") {
                "add_executable($name $sourceFile)"
            } else {
                """
                    add_library($name STATIC $sourceFile)
                    target_include_directories($name PUBLIC include)
                """.trimIndent()
            }

            root.resolve("src").mkdirs()
            root.resolve("CMakeLists.txt").writeText(
                cmakeLists(name, languageName, targetCommand)
            )
            root.resolve(sourceFile).writeText(
                sourceTemplate(name, language, kind)
            )

            if (kind == "library") {
                root.resolve("include").mkdirs()
                root.resolve("include/$name.h").writeText(headerTemplate(name))
            }

            root.resolve(".gitignore").writeText("build/\ncompile_commands.json\n")
        } catch (failure: Throwable) {
            if (root.exists()) root.deleteRecursively()
            throw failure
        }

        return ProjectCreationResult(
            project = CMakeProjectTypeProvider.project(root),
            message = "CMake project created successfully"
        )
    }

    private fun cmakeLists(
        name: String,
        language: String,
        targetCommand: String
    ): String = """
        cmake_minimum_required(VERSION 3.16)
        project($name VERSION 0.1.0 LANGUAGES $language)

        set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

        $targetCommand
    """.trimIndent() + "\n"

    private fun sourceTemplate(
        name: String,
        language: String,
        kind: String
    ): String {
        if (kind == "library") {
            return """
                #include "$name.h"

                int ${identifier(name)}_answer(void) {
                    return 42;
                }
            """.trimIndent() + "\n"
        }

        return if (language == "c") {
            """
                #include <stdio.h>

                int main(void) {
                    puts("Hello from $name!");
                    return 0;
                }
            """.trimIndent() + "\n"
        } else {
            """
                #include <iostream>

                int main() {
                    std::cout << "Hello from $name!\n";
                    return 0;
                }
            """.trimIndent() + "\n"
        }
    }

    private fun headerTemplate(name: String): String {
        val guard = "${identifier(name).uppercase()}_H"
        return """
            #ifndef $guard
            #define $guard

            int ${identifier(name)}_answer(void);

            #endif
        """.trimIndent() + "\n"
    }

    private fun identifier(name: String): String {
        return name.replace('-', '_')
    }
}

private class CMakeProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.cmake.commands"
    override val displayName = "CMake commands"
    override val description = "Configure, build, run, test, install, and clean CMake projects"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!CMakeProjectTypeProvider.supports(project.root)) return emptyList()

        val cfg = cmakeConfig(context)
        val quotedBuildDir = cfg.buildDir.shellQuote()
        val executableTargets = cmakeExecutableTargetsCached(project.root)
        return buildList {
            add(
                ProjectCommand(
                    id = "$id.configure",
                    label = "Configure",
                    children = listOf(
                        command(
                            name = "configure.debug",
                            command = cfg.copy(buildType = "Debug").configureCommand(),
                            label = "Debug",
                            description = "Configure a Debug build",
                            kind = ProjectCommandKind.SYNC
                        ),
                        command(
                            name = "configure.release",
                            command = cfg.copy(buildType = "Release").configureCommand(),
                            label = "Release",
                            description = "Configure an optimized Release build",
                            kind = ProjectCommandKind.SYNC
                        )
                    )
                )
            )
            add(
                command(
                    name = "build",
                    command = "cmake --build $quotedBuildDir --parallel ${cfg.jobs}",
                    label = "Build",
                    description = "Build the configured CMake project",
                    kind = ProjectCommandKind.BUILD
                )
            )
            if (executableTargets.isNotEmpty()) {
                add(
                    ProjectCommand(
                        id = "$id.run",
                        label = "Build and run",
                        children = executableTargets.map { target ->
                            command(
                                name = "run.${target.commandId}",
                                command = cfg.buildAndRunCommand(target.name),
                                label = target.name,
                                description = "Build and run the ${target.name} executable",
                                kind = ProjectCommandKind.RUN
                            )
                        }
                    )
                )
            }
            add(
                command(
                    name = "test",
                    command = "ctest --test-dir $quotedBuildDir --output-on-failure",
                    label = "Run tests",
                    description = "Run tests registered with CTest"
                )
            )
            add(
                command(
                    name = "install",
                    command = "cmake --install $quotedBuildDir",
                    label = "Install",
                    description = "Install the configured project"
                )
            )
            add(
                command(
                    name = "clean",
                    command = "cmake --build $quotedBuildDir --target clean",
                    label = "Clean",
                    description = "Clean generated build outputs"
                )
            )
            add(
                command(
                    name = "version",
                    command = "cmake --version && make --version",
                    label = "Tool versions",
                    description = "Show the installed CMake and Make versions"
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

internal data class CMakeConfig(
    val buildType: String,
    val buildDir: String,
    val jobs: Int,
    val exportCompileCommands: Boolean,
    val generator: String,
    val extraConfigureArgs: String,
    val cCompiler: String,
    val cxxCompiler: String
) {
    fun configureCommand(): String = cmakeConfigureCommand(
        buildType = buildType,
        buildDir = buildDir,
        exportCompileCommands = exportCompileCommands,
        generator = generator,
        extraConfigureArgs = extraConfigureArgs,
        cCompiler = cCompiler,
        cxxCompiler = cxxCompiler
    )

    fun buildAndRunCommand(target: String): String = cmakeBuildAndRunCommand(
        target = target,
        config = this
    )
}

private fun cmakeConfig(context: PluginContext): CMakeConfig = CMakeConfig(
    buildType = context.settings.getString("buildType", "Debug").trim().ifEmpty { "Debug" },
    buildDir = context.settings.getString("buildDirectory", "build").trim().ifEmpty { "build" },
    jobs = context.settings.getInt("parallelJobs", 4).coerceIn(1, 16),
    exportCompileCommands = context.settings.getBoolean("exportCompileCommands", true),
    generator = context.settings.getString("generator", "Unix Makefiles").trim().ifEmpty { "Unix Makefiles" },
    extraConfigureArgs = context.settings.getString("extraConfigureArgs", "").trim(),
    cCompiler = context.settings.getString("cCompiler", "").trim(),
    cxxCompiler = context.settings.getString("cxxCompiler", "").trim()
)

private fun cmakeConfigureCommand(
    buildType: String,
    buildDir: String = "build",
    exportCompileCommands: Boolean = true,
    generator: String = "Unix Makefiles",
    extraConfigureArgs: String = "",
    cCompiler: String = "",
    cxxCompiler: String = ""
): String {
    val quotedDir = buildDir.shellQuote()
    val parts = buildList {
        add("cmake")
        add("-S")
        add(".")
        add("-B")
        add(quotedDir)
        add("-G")
        add(generator.shellQuote())
        add("-DCMAKE_BUILD_TYPE=${buildType.shellQuote()}")
        if (exportCompileCommands) add("-DCMAKE_EXPORT_COMPILE_COMMANDS=ON")
        if (cCompiler.isNotEmpty()) add("-DCMAKE_C_COMPILER=${cCompiler.shellQuote()}")
        if (cxxCompiler.isNotEmpty()) add("-DCMAKE_CXX_COMPILER=${cxxCompiler.shellQuote()}")
        splitCmakeShellArguments(extraConfigureArgs).forEach { add(it.shellQuote()) }
    }
    val configureCmd = parts.joinToString(" ")
    return if (exportCompileCommands) {
        "$configureCmd && ln -sf ${"$buildDir/compile_commands.json".shellQuote()} compile_commands.json"
    } else {
        configureCmd
    }
}

private class CMakeProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.cmake.tasks"
    override val displayName = "CMake Tasks"
    override val description = "Configure, build, test, install, and run declared CMake targets"

    override fun supports(project: Project): Boolean =
        CMakeProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = withContext(Dispatchers.IO) {
        val cfg = cmakeConfig(context)
        val quotedDir = cfg.buildDir.shellQuote()
        val targets = cmakeExecutableTargetsCached(project.root)
        buildList {
            add(
                ProjectTask(
                    "$id.configureDebug",
                    "Configure (Debug)",
                    cfg.copy(buildType = "Debug").configureCommand(),
                    "Configure Debug build",
                    "Configure"
                )
            )
            add(
                ProjectTask(
                    "$id.configureRelease",
                    "Configure (Release)",
                    cfg.copy(buildType = "Release").configureCommand(),
                    "Configure Release build",
                    "Configure"
                )
            )
            add(
                ProjectTask(
                    "$id.build",
                    "Build All",
                    "cmake --build $quotedDir --parallel ${cfg.jobs}",
                    "Build all targets",
                    "Build"
                )
            )
            targets.forEach { target ->
                add(
                    ProjectTask(
                        id = "$id.run.${target.commandId}",
                        label = "Run ${target.name}",
                        command = cfg.buildAndRunCommand(target.name),
                        description = "Build and execute ${target.name}",
                        group = "Run"
                    )
                )
            }
            add(
                ProjectTask(
                    "$id.test",
                    "CTest",
                    "ctest --test-dir $quotedDir --output-on-failure",
                    "Run CTest suite",
                    "Verification"
                )
            )
            add(
                ProjectTask(
                    "$id.install",
                    "Install",
                    "cmake --install $quotedDir",
                    "Install targets",
                    "Lifecycle"
                )
            )
            add(
                ProjectTask(
                    "$id.clean",
                    "Clean",
                    "cmake --build $quotedDir --target clean",
                    "Clean build artifacts",
                    "Lifecycle"
                )
            )
        }
    }
}

private class CMakeProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.cmake.actions"
    override val displayName = "CMake Actions"
    override val description = "Configure or clean CMake build outputs"

    override fun actions(project: Project): List<ProjectAction> {
        if (!CMakeProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction(
                "reconfigure",
                "CMake: Reconfigure",
                "Re-run CMake configure with active settings"
            ),
            ProjectAction(
                "cleanBuild",
                "CMake: Delete build directory",
                "Remove the CMake build directory",
                destructive = true
            )
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val cfg = cmakeConfig(context)
        return when (request.actionId) {
            "reconfigure" -> {
                val cmd = cfg.configureCommand()
                reporter.report(OperationUpdate("Configuring CMake (${cfg.buildType})…\n"))
                val result = commands.execute(
                    CommandRequest("sh", listOf("-c", cmd), request.project.root)
                ) { chunk ->
                    reporter.report(
                        OperationUpdate(
                            chunk,
                            kind = OperationMessageKind.OUTPUT
                        )
                    )
                }
                check(result.successful) { "CMake configure failed (${result.exitCode})" }
                ProjectActionResult("CMake configured (${cfg.buildType})", refreshProject = true)
            }

            "cleanBuild" -> {
                val dir = request.project.root.resolve(cfg.buildDir)
                if (dir.exists()) dir.deleteRecursively()
                val ccLink = request.project.root.resolve("compile_commands.json").toPath()
                if (Files.isSymbolicLink(ccLink)) {
                    runCatching { Files.deleteIfExists(ccLink) }
                }
                ProjectActionResult("Deleted ${cfg.buildDir}/", refreshProject = true)
            }

            else -> error("Unsupported CMake action: ${request.actionId}")
        }
    }
}

private object CMakeCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.cmake.completions"
    override val displayName = "CMake Snippets"
    override val description = "Provides CMakeLists.txt command completions"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "CMakeLists.txt" || context.extension == "cmake"

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                "add_executable",
                CompletionItemKind.Function,
                "Define an executable target",
                insertText = "add_executable(app main.cpp)",
                isSnippet = true
            ),
            CompletionItem(
                "add_library",
                CompletionItemKind.Function,
                "Define a library target",
                insertText = "add_library(lib STATIC lib.cpp)",
                isSnippet = true
            ),
            CompletionItem(
                "target_link_libraries",
                CompletionItemKind.Function,
                "Link libraries to target",
                insertText = "target_link_libraries(app PRIVATE )",
                isSnippet = true
            ),
            CompletionItem(
                "target_include_directories",
                CompletionItemKind.Function,
                "Add include directories",
                insertText = "target_include_directories(app PRIVATE include)",
                isSnippet = true
            ),
            CompletionItem(
                "find_package",
                CompletionItemKind.Function,
                "Find external package",
                insertText = "find_package(Threads REQUIRED)",
                isSnippet = true
            ),
            CompletionItem(
                "cmake_minimum_required",
                CompletionItemKind.Function,
                "Minimum CMake version",
                insertText = "cmake_minimum_required(VERSION 3.20)",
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

private object CMakeHoverProvider : HoverProvider {
    override val id = "org.cosmicide.plugins.cmake.hover"
    override val displayName = "CMake Hover Docs"
    override val description = "Quick documentation for CMake commands"

    private val docs = mapOf(
        "add_executable" to "`add_executable(<name> [source1] ...)` — Adds an executable target called `<name>` to be built from the listed source files.",
        "add_library" to "`add_library(<name> [STATIC|SHARED|INTERFACE] [source1] ...)` — Adds a library target.",
        "target_link_libraries" to "`target_link_libraries(<target> <PRIVATE|PUBLIC|INTERFACE> <item>...)` — Specifies libraries or flags to use when linking a target.",
        "target_include_directories" to "`target_include_directories(<target> <PRIVATE|PUBLIC|INTERFACE> <dir>...)` — Specifies include directories for compiling a target.",
        "find_package" to "`find_package(<PackageName> [version] [REQUIRED])` — Finds and loads settings from an external project."
    )

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "CMakeLists.txt" || context.extension == "cmake"

    override suspend fun provideHover(
        context: EditorDocumentContext,
        position: TextPosition
    ): String? {
        val line = context.text.lineSequence().elementAtOrNull(position.line) ?: return null
        val match = CMAKE_HOVER_COMMAND_REGEX.find(line) ?: return null
        val commandGroup = match.groups[1] ?: return null
        if (position.column !in commandGroup.range) return null
        return docs[commandGroup.value.lowercase()]
    }
}

internal fun cmakeBuildAndRunCommand(
    target: String,
    config: CMakeConfig? = null
): String {
    val quotedTarget = target.shellQuote()
    val buildDir = config?.buildDir ?: "build"
    val quotedDir = buildDir.shellQuote()
    val jobsFlag = config?.let { "--parallel ${it.jobs}" } ?: "--parallel"
    val configureCmd = config?.configureCommand() ?: cmakeConfigureCommand("Debug")
    val cacheFile = "$buildDir/CMakeCache.txt".shellQuote()
    return "if [ ! -f $cacheFile ]; then $configureCmd; fi && " +
        "cmake --build $quotedDir --target $quotedTarget $jobsFlag && " +
        "executable=\"\$(find $quotedDir \\( -type f -o -type l \\) -name $quotedTarget " +
        "! -path '*/CMakeFiles/*' | while IFS= read -r candidate; do " +
        "if [ -x \"\$candidate\" ]; then printf '%s\\n' \"\$candidate\"; break; fi; done)\" && " +
        "if [ -z \"\$executable\" ]; then " +
        "printf 'Built %s but could not locate its executable.\\n' $quotedTarget >&2; exit 1; fi && " +
        "\"\$executable\""
}

private data class CMakeTargetCacheEntry(
    val stampMs: Long,
    val targets: List<CMakeExecutableTarget>
)

private val cmakeTargetCache = ConcurrentHashMap<String, CMakeTargetCacheEntry>()

internal fun cmakeExecutableTargetsCached(projectRoot: File): List<CMakeExecutableTarget> {
    val key = runCatching { projectRoot.canonicalFile.path }.getOrDefault(projectRoot.absolutePath)
    val now = System.currentTimeMillis()
    val cached = cmakeTargetCache[key]
    if (cached != null && now - cached.stampMs < 5_000L) return cached.targets
    return cmakeExecutableTargets(projectRoot).also { targets ->
        cmakeTargetCache[key] = CMakeTargetCacheEntry(now, targets)
    }
}

private fun String.shellQuote(): String = "'${replace("'", "'\"'\"'")}'"

private fun splitCmakeShellArguments(raw: String): List<String> {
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

private val CMAKE_HOVER_COMMAND_REGEX = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

internal data class CMakeExecutableTarget(
    val name: String
) {
    val commandId: String
        get() {
            val readableName = name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            return "$readableName.${name.hashCode().toUInt().toString(16)}"
        }
}

internal fun cmakeExecutableTargets(projectRoot: File): List<CMakeExecutableTarget> {
    return projectRoot.walkTopDown()
        .onEnter { directory ->
            directory == projectRoot ||
                (
                    directory.name !in CMAKE_SCAN_EXCLUDED_DIRECTORIES &&
                        !directory.name.startsWith("cmake-build-")
                    )
        }
        .filter { it.isFile && it.name == "CMakeLists.txt" }
        .sortedWith(
            compareBy<File>(
                { it.relativeTo(projectRoot).invariantSeparatorsPath.count { char -> char == '/' } },
                { it.relativeTo(projectRoot).invariantSeparatorsPath }
            )
        )
        .flatMap { cmakeLists ->
            runCatching { cmakeLists.readText() }
                .getOrDefault("")
                .let(CMAKE_EXECUTABLE_TARGET_REGEX::findAll)
                .mapNotNull { match ->
                    val name = match.groupValues[1]
                    val arguments = match.groupValues[2].trimStart()
                    name.takeUnless {
                        arguments.startsWith("ALIAS", ignoreCase = true) ||
                            arguments.startsWith("IMPORTED", ignoreCase = true)
                    }
                }
        }
        .distinct()
        .map(::CMakeExecutableTarget)
        .toList()
}

private val CMAKE_INSTALL_COMMAND = """
    set -e
    pacman -Sy --needed --noconfirm cmake make
""".trimIndent()
private val CMAKE_SCAN_EXCLUDED_DIRECTORIES = setOf(
    ".git",
    ".gradle",
    ".idea",
    "build",
    "out"
)
private val CMAKE_EXECUTABLE_TARGET_REGEX = Regex(
    pattern = """(?im)^\s*add_executable\s*\(\s*"?([A-Za-z0-9_.+-]+)"?(?:\s+([^)]*))?\)"""
)
