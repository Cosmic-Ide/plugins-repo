package org.cosmicide.plugins.flutter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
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
import org.cosmicide.plugin.api.PluginEvents
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.observeTopic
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
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File

class FlutterPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.flutter",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.flutter.installSdk",
            label = "Install Flutter SDK",
            command = INSTALL_FLUTTER_COMMAND,
            description = "Install the Flutter SDK (requires Git and Dart/Android tools as needed)."
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)

        context.register(
            point = ProjectExtensionPoints.TYPE_PROVIDER,
            extension = FlutterProjectTypeProvider,
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.CREATION_PROVIDER,
            extension = FlutterProjectCreationProvider(commandService, context.events),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.COMMAND_PROVIDER,
            extension = FlutterProjectCommandProvider(context),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = FlutterRunConfigurationProvider(context),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = FlutterProjectTaskProvider(context),
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = FlutterProjectActionProvider(commandService, context),
            priority = 360
        )
        context.register(
            point = EditorExtensionPoints.COMPLETION_PROVIDER,
            extension = FlutterPubspecCompletionProvider,
            priority = 360
        )
        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.flutter.settings",
            label = "Flutter SDK",
            description = "Configure Flutter build mode, pub get automation, and verbosity"
        ) {
            section("Build & Workflow") {
                add(
                    PluginSettingSpec.Choice(
                        key = "buildMode",
                        title = "Default build mode",
                        summary = "Build mode passed to flutter run/build commands",
                        defaultValue = "debug",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("debug", "Debug"),
                            PluginSettingSpec.ChoiceOption("profile", "Profile"),
                            PluginSettingSpec.ChoiceOption("release", "Release")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "autoPubGet",
                        title = "Auto pub get on pubspec.yaml save",
                        summary = "Automatically fetch dependencies when pubspec.yaml is saved",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = "verboseLogs",
                        title = "Verbose Flutter logs (-v)",
                        summary = "Include verbose diagnostic logs during Flutter builds",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "targetDevice",
                        title = "Default target device (-d)",
                        summary = "Optional device id passed to flutter run (e.g. linux, chrome, emulator-5554)",
                        defaultValue = "",
                        placeholder = "auto"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = "flavor",
                        title = "Default build flavor (--flavor)",
                        summary = "Optional product flavor passed to flutter run and build commands",
                        defaultValue = "",
                        placeholder = "dev"
                    )
                )
            }
        }
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.flutter.statusBar",
            displayName = "Flutter Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!FlutterProjectTypeProvider.supports(project.root)) {
                return@registerStatusBarItem kotlinx.coroutines.flow.flowOf(null)
            }
            val appName = flutterAppName(project.root) ?: project.name
            context.settings.observeString("buildMode", "debug").map { mode ->
                StatusBarItem(
                    id = "flutter.status",
                    text = "Flutter · $appName ($mode)",
                    icon = "code",
                    tooltip = "Click to run Flutter commands",
                    alignment = StatusBarAlignment.END,
                    priority = 155,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Flutter ($appName · $mode)",
                                items = listOf(
                                    QuickPickItem(
                                        "pub get",
                                        "flutter pub get",
                                        "Get package dependencies"
                                    ),
                                    QuickPickItem(
                                        "run --$mode",
                                        "flutter run --$mode",
                                        "Run app in $mode mode"
                                    ),
                                    QuickPickItem(
                                        "build apk --$mode",
                                        "flutter build apk --$mode",
                                        "Build Android APK"
                                    ),
                                    QuickPickItem("test", "flutter test", "Run Flutter tests"),
                                    QuickPickItem(
                                        "doctor",
                                        "flutter doctor",
                                        "Inspect Flutter environment"
                                    )
                                ),
                                placeholder = "Select a Flutter command…"
                            ) ?: return@launch
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                title = picked.label,
                                workingDirectory = project.root,
                                command = "flutter",
                                arguments = picked.id.split(' ') +
                                    if (context.settings.getBoolean("verboseLogs", false)) listOf("-v") else emptyList()
                            )
                        }
                    }
                )
            }
        }
        val pubGetJobs = ConcurrentHashMap<String, Job>()
        val pubGetMutexes = ConcurrentHashMap<String, Mutex>()
        context.launch {
            context.events.observe<WorkspaceEvent.DocumentSaved>().collect { event ->
                if (event.file.name == "pubspec.yaml" &&
                    FlutterProjectTypeProvider.supports(event.project.root) &&
                    context.settings.getBoolean("autoPubGet", true)
                ) {
                    val key = event.project.root.absolutePath
                    pubGetJobs[key]?.cancel()
                    pubGetJobs[key] = context.launch {
                        delay(1_500L)
                        val mutex = pubGetMutexes.getOrPut(key) { Mutex() }
                        mutex.withLock {
                            val args = mutableListOf("pub", "get").apply {
                                if (context.settings.getBoolean("verboseLogs", false)) add("-v")
                            }
                            val res = commandService.execute(
                                CommandRequest("flutter", args, event.project.root)
                            )
                            context.services.get(IdeServices.USER_INTERACTION)?.notify(
                                message = if (res.successful) "flutter pub get completed" else "flutter pub get failed",
                                severity = if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.WARNING
                            )
                        }
                    }
                }
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.flutter.ideCommands",
            displayName = "Flutter Commands",
            description = "Command Palette actions for Flutter projects"
        ) { cmdContext ->
            val project = cmdContext.project
            val isFlutterProject =
                project != null && FlutterProjectTypeProvider.supports(project.root)

            fun flutterCommand(
                id: String,
                title: String,
                description: String,
                args: List<String>,
                requiresProject: Boolean = true
            ) = IdeCommand(
                id = id,
                title = title,
                category = "Flutter",
                description = description,
                isEnabled = { ctx ->
                    !requiresProject || ctx.project?.let { FlutterProjectTypeProvider.supports(it.root) } == true
                },
                execute = { ctx ->
                    val workDir = ctx.project?.root ?: File("/")
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val ui = context.services.get(IdeServices.USER_INTERACTION)
                    val opened = terminal?.openTerminal(
                        title = title,
                        workingDirectory = workDir,
                        command = "flutter",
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

            buildList {
                if (isFlutterProject) {
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.pubGet",
                            "Flutter: Pub Get",
                            "Get Flutter package dependencies",
                            flutterConfiguredArgs(context, listOf("pub", "get"))
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.run",
                            "Flutter: Run",
                            "Run the Flutter app",
                            flutterConfiguredArgs(context, listOf("run"), includeMode = true, includeDevice = true, includeFlavor = true)
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.buildApk",
                            "Flutter: Build APK",
                            "Build an Android APK",
                            flutterConfiguredArgs(context, listOf("build", "apk"), includeMode = true, includeFlavor = true)
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.test",
                            "Flutter: Test",
                            "Run Flutter tests",
                            flutterConfiguredArgs(context, listOf("test"))
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.clean",
                            "Flutter: Clean",
                            "Clean Flutter build artifacts",
                            flutterConfiguredArgs(context, listOf("clean"))
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.analyze",
                            "Flutter: Analyze",
                            "Analyze Flutter project code",
                            flutterConfiguredArgs(context, listOf("analyze"))
                        )
                    )
                }
                add(
                    flutterCommand(
                        "org.cosmicide.plugins.flutter.cmd.doctor",
                        "Flutter: Doctor",
                        "Inspect Flutter toolchain status",
                        flutterConfiguredArgs(context, listOf("doctor")),
                        requiresProject = false
                    )
                )
            }
        }

        val dartActive = context.isPluginActive("org.cosmicide.plugins.dart")
        val androidActive = context.isPluginActive("org.cosmicide.plugins.android")
        if (dartActive && androidActive) {
            context.logger.info("Flutter project support registered with active Dart & Android dependencies")
        } else {
            context.logger.info("Flutter project support registered (Dart: $dartActive, Android: $androidActive)")
        }

        context.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    val syncFlutterScript = """
                        DETECTED_ROOT="${'$'}{FLUTTER_ROOT:-}"
                        if [ -z "${'$'}DETECTED_ROOT" ] || [ ! -d "${'$'}DETECTED_ROOT" ]; then
                            if [ -d "/opt/flutter" ]; then
                                DETECTED_ROOT="/opt/flutter"
                            elif [ -d "${'$'}HOME/development/flutter" ]; then
                                DETECTED_ROOT="${'$'}HOME/development/flutter"
                            fi
                        fi
                        if [ -n "${'$'}DETECTED_ROOT" ] && [ -d "${'$'}DETECTED_ROOT" ]; then
                            export FLUTTER_ROOT="${'$'}DETECTED_ROOT"
                            export PATH="${'$'}FLUTTER_ROOT/bin:${'$'}PATH"
                            for rc in "${'$'}HOME/.bashrc" "${'$'}HOME/.profile" "${'$'}HOME/.bash_profile"; do
                                touch "${'$'}rc"
                                if ! grep -q "FLUTTER_ROOT" "${'$'}rc" 2>/dev/null; then
                                    echo "export FLUTTER_ROOT=\"${'$'}DETECTED_ROOT\"" >> "${'$'}rc"
                                    echo 'export PATH="${'$'}FLUTTER_ROOT/bin:${'$'}PATH"' >> "${'$'}rc"
                                fi
                            done
                        fi
                        export ANDROID_HOME="${'$'}{ANDROID_HOME:-${'$'}HOME/Android/sdk}"
                        if [ -d "${'$'}ANDROID_HOME" ] && command -v flutter >/dev/null 2>&1; then
                            flutter config --android-sdk "${'$'}ANDROID_HOME" >/dev/null 2>&1 || true
                        fi
                    """.trimIndent()
                    commandService.execute(
                        CommandRequest(
                            command = "bash",
                            arguments = listOf("-c", syncFlutterScript),
                            workingDirectory = File("/")
                        )
                    )
                }
            }
        }

        context.launch {
            context.events.observeTopic<Map<String, Any?>>("dart.toolchain.status")
                .collect { status ->
                    context.logger.info("Flutter plugin received Dart toolchain status: $status")
                }
        }
    }
}

private object FlutterProjectTypeProvider : ProjectTypeProvider {
    override val id = "org.cosmicide.plugins.flutter.projectType"
    override val displayName = "Flutter projects"
    override val description = "Recognizes Flutter applications, modules, and plugins"
    override val languageName = "Dart"
    override val fileExtension = "dart"

    override fun supports(projectRoot: File): Boolean {
        val pubspec = projectRoot.resolve("pubspec.yaml")
        if (!pubspec.isFile) return false
        val content = runCatching { pubspec.readText() }.getOrDefault("")
        return content.contains("flutter:") || content.contains("sdk: flutter")
    }
}

private class FlutterProjectCreationProvider(
    private val commands: CommandExecutionService,
    private val events: PluginEvents? = null
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.flutter.createProject"
    override val displayName = "New Flutter project"
    override val description = "Create a Flutter app, module, or plugin using flutter create."

    override val actionLabel = "Create"

    override val fields = listOf(
        PluginFormField(
            id = "name",
            label = "Project name",
            placeholder = "my_flutter_app",
            required = true
        ),
        PluginFormField(
            id = "template",
            label = "Template",
            type = PluginFormFieldType.CHOICE,
            defaultValue = "app",
            options = listOf(
                PluginFormOption("app", "Flutter app"),
                PluginFormOption("module", "Flutter module"),
                PluginFormOption("package", "Flutter package"),
                PluginFormOption("plugin", "Flutter plugin"),
                PluginFormOption("plugin_ffi", "Plugin with FFI"),
                PluginFormOption("skeleton", "Skeleton app")
            )
        ),
        PluginFormField(
            id = "org",
            label = "Organization (optional)",
            placeholder = "com.example"
        ),
        PluginFormField(
            id = "platforms",
            label = "Platforms (optional)",
            placeholder = "android,ios,web,linux,macos,windows"
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val name = request.values["name"].orEmpty().trim()
        require(name.matches(Regex("[a-z][a-z0-9_]*"))) {
            "Project name must be a valid Dart/Flutter package name (lowercase, underscores)"
        }

        val projectsRoot = request.projectsDirectory.canonicalFile
        val root = projectsRoot.resolve(name).canonicalFile
        require(root.parentFile == projectsRoot) { "Invalid project name" }
        require(!root.exists()) { "A project with this name already exists" }

        val template = request.values["template"].orEmpty().ifBlank { "app" }
        val org = request.values["org"]?.trim().orEmpty()
        val platforms = request.values["platforms"]?.trim().orEmpty()

        reporter.report(OperationUpdate("Creating Flutter project…\n"))

        val args = mutableListOf<String>().apply {
            add("create")
            add("--template=$template")
            if (org.isNotEmpty()) {
                add("--org")
                add(org)
            }
            if (platforms.isNotEmpty()) {
                add("--platforms")
                add(platforms)
            }
            add(name)
        }

        val result = commands.execute(
            CommandRequest(
                command = "flutter",
                arguments = args,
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
                    ?: "Project creation failed with exit code ${result.exitCode}"
            )
        }

        events?.emit(
            "flutter.project.created",
            mapOf("path" to root.absolutePath, "name" to name)
        )

        return ProjectCreationResult(
            project = FlutterProjectTypeProvider.project(root),
            message = "Flutter project created successfully"
        )
    }
}

private fun flutterConfiguredArgs(
    context: PluginContext,
    baseArgs: List<String>,
    includeMode: Boolean = false,
    includeDevice: Boolean = false,
    includeFlavor: Boolean = false
): List<String> = buildList {
    addAll(baseArgs)
    if (includeMode) {
        val mode = context.settings.getString("buildMode", "debug").trim()
        if (mode in setOf("debug", "profile", "release")) add("--$mode")
    }
    if (includeDevice) {
        val device = context.settings.getString("targetDevice", "").trim()
        if (device.isNotEmpty() && !device.equals("auto", ignoreCase = true)) {
            add("-d")
            add(device)
        }
    }
    if (includeFlavor) {
        val flavor = context.settings.getString("flavor", "").trim()
        if (flavor.isNotEmpty()) {
            add("--flavor")
            add(flavor)
        }
    }
    if (context.settings.getBoolean("verboseLogs", false)) {
        add("-v")
    }
}

private fun flutterShellCommand(
    context: PluginContext,
    baseArgs: List<String>,
    includeMode: Boolean = false,
    includeDevice: Boolean = false,
    includeFlavor: Boolean = false
): String = (listOf("flutter") + flutterConfiguredArgs(
    context,
    baseArgs,
    includeMode = includeMode,
    includeDevice = includeDevice,
    includeFlavor = includeFlavor
)).joinToString(" ") { arg ->
    if (arg.all { it.isLetterOrDigit() || it in "-._/:=" }) arg
    else "'${arg.replace("'", "'\"'\"'")}'"
}

private class FlutterProjectCommandProvider(
    private val context: PluginContext
) : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.flutter.commands"
    override val displayName = "Flutter commands"
    override val description = "flutter pub get, run, build, test, clean, and doctor commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!FlutterProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            val pubGetCmd = flutterShellCommand(context, listOf("pub", "get"))
            add(
                ProjectCommand(
                    id = "$id.pubget",
                    label = "flutter pub get",
                    command = pubGetCmd,
                    description = "Get dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            val pubUpgradeCmd = flutterShellCommand(context, listOf("pub", "upgrade"))
            add(
                ProjectCommand(
                    id = "$id.pubupgrade",
                    label = "flutter pub upgrade",
                    command = pubUpgradeCmd,
                    description = "Upgrade dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            val runCmd = flutterShellCommand(
                context,
                listOf("run"),
                includeMode = true,
                includeDevice = true,
                includeFlavor = true
            )
            add(
                ProjectCommand(
                    id = "$id.run",
                    label = runCmd,
                    command = runCmd,
                    description = "Run the app",
                    kind = ProjectCommandKind.RUN
                )
            )
            val buildApkCmd = flutterShellCommand(
                context,
                listOf("build", "apk"),
                includeMode = true,
                includeFlavor = true
            )
            add(
                ProjectCommand(
                    id = "$id.buildApk",
                    label = buildApkCmd,
                    command = buildApkCmd,
                    description = "Build APK",
                    kind = ProjectCommandKind.BUILD
                )
            )
            val buildAabCmd = flutterShellCommand(
                context,
                listOf("build", "appbundle"),
                includeMode = true,
                includeFlavor = true
            )
            add(
                ProjectCommand(
                    id = "$id.buildAppbundle",
                    label = buildAabCmd,
                    command = buildAabCmd,
                    description = "Build App Bundle",
                    kind = ProjectCommandKind.BUILD
                )
            )
            val testCmd = flutterShellCommand(context, listOf("test"))
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "flutter test",
                    command = testCmd,
                    description = "Run tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
            val cleanCmd = flutterShellCommand(context, listOf("clean"))
            add(
                ProjectCommand(
                    id = "$id.clean",
                    label = "flutter clean",
                    command = cleanCmd,
                    description = "Clean build artifacts",
                    kind = ProjectCommandKind.OTHER
                )
            )
            val doctorCmd = flutterShellCommand(context, listOf("doctor"))
            add(
                ProjectCommand(
                    id = "$id.doctor",
                    label = "flutter doctor",
                    command = doctorCmd,
                    description = "Run Flutter doctor",
                    kind = ProjectCommandKind.OTHER
                )
            )
            val analyzeCmd = flutterShellCommand(context, listOf("analyze"))
            add(
                ProjectCommand(
                    id = "$id.analyze",
                    label = "flutter analyze",
                    command = analyzeCmd,
                    description = "Analyze code",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.format",
                    label = "dart format .",
                    command = "dart format .",
                    description = "Format Dart source files",
                    kind = ProjectCommandKind.OTHER
                )
            )
        }
    }
}

private class FlutterRunConfigurationProvider(
    private val context: PluginContext
) : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.flutter.runConfigurations"
    override val displayName = "Flutter Run Configurations"
    override val description = "Run configuration for Flutter applications"

    override fun supports(project: Project): Boolean =
        FlutterProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        val runCmd = flutterShellCommand(
            context,
            listOf("run"),
            includeMode = true,
            includeDevice = true,
            includeFlavor = true
        )
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Flutter: Run",
                command = runCmd,
                workingDirectory = project.root,
                description = "Run the Flutter app"
            )
        )
    }
}

private const val FLUTTER_PKG_URL =
    "https://github.com/PranavPurwar/android-tools/releases/download/latest/flutter-aarch64.pkg.tar.zst"

private val INSTALL_FLUTTER_COMMAND = $$"""
    set -e
    if command -v flutter >/dev/null 2>&1; then
        echo "Flutter SDK already installed"
        exit 0
    fi

    TMP_DIR="$(mktemp -d)"
    trap 'rm -rf "$TMP_DIR"' EXIT

    curl -fSL "$$FLUTTER_PKG_URL" -o "${TMP_DIR}/flutter-aarch64.pkg.tar.zst"
    pacman -U --noconfirm "${TMP_DIR}/flutter-aarch64.pkg.tar.zst"

    export FLUTTER_ROOT="/opt/flutter"
    export PATH="$FLUTTER_ROOT/bin:$PATH"

    for rc in "$HOME/.bashrc" "$HOME/.profile" "$HOME/.bash_profile"; do
        touch "$rc"
        sed -i '/^export FLUTTER_ROOT=/d' "$rc" 2>/dev/null || true
        echo 'export FLUTTER_ROOT=/opt/flutter' >> "$rc"
        if ! grep -q '/opt/flutter/bin' "$rc" 2>/dev/null; then
            echo 'export PATH=$FLUTTER_ROOT/bin:$PATH' >> "$rc"
        fi
    done

    export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/sdk}"
    if [ -d "$ANDROID_HOME" ]; then
        flutter config --android-sdk "$ANDROID_HOME" || true
    fi

    flutter --version || true
    yes | flutter doctor --android-licenses >/dev/null 2>&1 || true
""".trimIndent()

private fun flutterAppName(root: File): String? {
    val pubspec = root.resolve("pubspec.yaml")
    if (!pubspec.isFile) return null
    val text = runCatching { pubspec.readText() }.getOrDefault("")
    return Regex("""(?m)^\s*name\s*:\s*([A-Za-z0-9_-]+)""").find(text)?.groupValues?.getOrNull(1)
}

private class FlutterProjectTaskProvider(
    private val context: PluginContext
) : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.flutter.tasks"
    override val displayName = "Flutter Tasks"

    override fun supports(project: Project): Boolean =
        FlutterProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val runCmd = flutterShellCommand(
            context,
            listOf("run"),
            includeMode = true,
            includeDevice = true,
            includeFlavor = true
        )
        val buildApkCmd = flutterShellCommand(
            context,
            listOf("build", "apk"),
            includeMode = true,
            includeFlavor = true
        )
        val buildAabCmd = flutterShellCommand(
            context,
            listOf("build", "appbundle"),
            includeMode = true,
            includeFlavor = true
        )
        return listOf(
            ProjectTask(
                "$id.pubGet",
                "flutter pub get",
                flutterShellCommand(context, listOf("pub", "get")),
                "Fetch Flutter packages",
                "Dependencies"
            ),
            ProjectTask(
                "$id.pubUpgrade",
                "flutter pub upgrade",
                flutterShellCommand(context, listOf("pub", "upgrade")),
                "Upgrade Flutter packages",
                "Dependencies"
            ),
            ProjectTask("$id.run", runCmd, runCmd, "Run Flutter app", "Run"),
            ProjectTask(
                "$id.buildApk",
                buildApkCmd,
                buildApkCmd,
                "Build Android APK",
                "Build"
            ),
            ProjectTask(
                "$id.buildAab",
                buildAabCmd,
                buildAabCmd,
                "Build Android App Bundle",
                "Build"
            ),
            ProjectTask(
                "$id.test",
                "flutter test",
                flutterShellCommand(context, listOf("test")),
                "Run Flutter widget & unit tests",
                "Verification"
            ),
            ProjectTask(
                "$id.analyze",
                "flutter analyze",
                flutterShellCommand(context, listOf("analyze")),
                "Analyze Dart/Flutter code",
                "Verification"
            ),
            ProjectTask(
                "$id.clean",
                "flutter clean",
                flutterShellCommand(context, listOf("clean")),
                "Clean Flutter build outputs",
                "Lifecycle"
            ),
            ProjectTask(
                "$id.doctor",
                "flutter doctor",
                flutterShellCommand(context, listOf("doctor")),
                "Inspect toolchain status",
                "Diagnostics"
            )
        )
    }
}

private class FlutterProjectActionProvider(
    private val commands: CommandExecutionService,
    private val context: PluginContext
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.flutter.actions"
    override val displayName = "Flutter Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!FlutterProjectTypeProvider.supports(project.root)) return emptyList()
        return listOf(
            ProjectAction("pubGet", "Flutter: Pub Get", "Run flutter pub get"),
            ProjectAction("clean", "Flutter: Clean", "Run flutter clean"),
            ProjectAction("doctor", "Flutter: Doctor", "Check Flutter toolchain")
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        val baseArgs = when (request.actionId) {
            "pubGet" -> listOf("pub", "get")
            "clean" -> listOf("clean")
            "doctor" -> listOf("doctor")
            else -> error("Unsupported Flutter action: ${request.actionId}")
        }
        val args = flutterConfiguredArgs(context, baseArgs)
        val res = commands.execute(CommandRequest("flutter", args, request.project.root)) { chunk ->
            reporter.report(OperationUpdate(chunk, kind = OperationMessageKind.OUTPUT))
        }
        check(res.successful) { "flutter ${args.joinToString(" ")} failed (${res.exitCode})" }
        return ProjectActionResult(
            "flutter ${args.joinToString(" ")} completed",
            refreshProject = true
        )
    }
}

private object FlutterPubspecCompletionProvider : CompletionProvider {
    override val id = "org.cosmicide.plugins.flutter.pubspecCompletions"
    override val displayName = "Flutter pubspec.yaml Snippets"

    override fun supports(context: EditorDocumentContext): Boolean =
        context.file.name == "pubspec.yaml" &&
                (context.text.contains("flutter:") || context.text.contains("sdk: flutter"))

    override suspend fun provideCompletions(
        context: EditorDocumentContext,
        position: TextPosition,
        prefix: String
    ): List<CompletionItem> {
        val items = listOf(
            CompletionItem(
                "uses-material-design",
                CompletionItemKind.Property,
                "Enable Material icons",
                insertText = "uses-material-design: true"
            ),
            CompletionItem(
                "assets",
                CompletionItemKind.Snippet,
                "Flutter assets block",
                insertText = "assets:\n    - assets/images/",
                isSnippet = true
            ),
            CompletionItem(
                "flutter_lints",
                CompletionItemKind.Property,
                "Recommended Flutter lints",
                insertText = "flutter_lints: ^5.0.0"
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
