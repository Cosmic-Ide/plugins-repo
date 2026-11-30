package org.cosmicide.plugins.flutter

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
            extension = FlutterProjectCommandProvider,
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.RUN_CONFIGURATION_PROVIDER,
            extension = FlutterRunConfigurationProvider,
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = FlutterProjectTaskProvider,
            priority = 360
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = FlutterProjectActionProvider(commandService),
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
                                arguments = picked.id.split(' ')
                            )
                        }
                    }
                )
            }
        }
        context.launch {
            context.events.observe<WorkspaceEvent.DocumentSaved>().collect { event ->
                if (event.file.name == "pubspec.yaml" &&
                    FlutterProjectTypeProvider.supports(event.project.root) &&
                    context.settings.getBoolean("autoPubGet", true)
                ) {
                    val res = commandService.execute(
                        CommandRequest("flutter", listOf("pub", "get"), event.project.root)
                    )
                    context.services.get(IdeServices.USER_INTERACTION)?.notify(
                        message = if (res.successful) "flutter pub get completed" else "flutter pub get failed",
                        severity = if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.WARNING
                    )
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
                            listOf("pub", "get")
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.run",
                            "Flutter: Run",
                            "Run the Flutter app",
                            listOf("run")
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.buildApk",
                            "Flutter: Build APK",
                            "Build an Android APK",
                            listOf("build", "apk")
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.test",
                            "Flutter: Test",
                            "Run Flutter tests",
                            listOf("test")
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.clean",
                            "Flutter: Clean",
                            "Clean Flutter build artifacts",
                            listOf("clean")
                        )
                    )
                    add(
                        flutterCommand(
                            "org.cosmicide.plugins.flutter.cmd.analyze",
                            "Flutter: Analyze",
                            "Analyze Flutter project code",
                            listOf("analyze")
                        )
                    )
                }
                add(
                    flutterCommand(
                        "org.cosmicide.plugins.flutter.cmd.doctor",
                        "Flutter: Doctor",
                        "Inspect Flutter toolchain status",
                        listOf("doctor"),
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
                        if [ -d "${'$'}HOME/development/flutter" ]; then
                            for rc in "${'$'}HOME/.bashrc" "${'$'}HOME/.profile" "${'$'}HOME/.bash_profile"; do
                                touch "${'$'}rc"
                                if ! grep -q "FLUTTER_ROOT" "${'$'}rc" 2>/dev/null; then
                                    echo 'export FLUTTER_ROOT=${'$'}HOME/development/flutter' >> "${'$'}rc"
                                    echo 'export PATH=${'$'}FLUTTER_ROOT/bin:${'$'}PATH' >> "${'$'}rc"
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

private object FlutterProjectCommandProvider : ProjectCommandProvider {
    override val id = "org.cosmicide.plugins.flutter.commands"
    override val displayName = "Flutter commands"
    override val description = "flutter pub get, run, build, test, clean, and doctor commands"

    override fun commands(project: Project): List<ProjectCommand> {
        if (!FlutterProjectTypeProvider.supports(project.root)) return emptyList()

        return buildList {
            add(
                ProjectCommand(
                    id = "$id.pubget",
                    label = "flutter pub get",
                    command = "flutter pub get",
                    description = "Get dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.pubupgrade",
                    label = "flutter pub upgrade",
                    command = "flutter pub upgrade",
                    description = "Upgrade dependencies",
                    kind = ProjectCommandKind.SYNC
                )
            )
            add(
                ProjectCommand(
                    id = "$id.run",
                    label = "flutter run",
                    command = "flutter run",
                    description = "Run the app",
                    kind = ProjectCommandKind.RUN
                )
            )
            add(
                ProjectCommand(
                    id = "$id.buildApk",
                    label = "flutter build apk",
                    command = "flutter build apk",
                    description = "Build APK",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.buildAppbundle",
                    label = "flutter build appbundle",
                    command = "flutter build appbundle",
                    description = "Build App Bundle",
                    kind = ProjectCommandKind.BUILD
                )
            )
            add(
                ProjectCommand(
                    id = "$id.test",
                    label = "flutter test",
                    command = "flutter test",
                    description = "Run tests",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.clean",
                    label = "flutter clean",
                    command = "flutter clean",
                    description = "Clean build artifacts",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.doctor",
                    label = "flutter doctor",
                    command = "flutter doctor",
                    description = "Run Flutter doctor",
                    kind = ProjectCommandKind.OTHER
                )
            )
            add(
                ProjectCommand(
                    id = "$id.analyze",
                    label = "flutter analyze",
                    command = "flutter analyze",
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

private object FlutterRunConfigurationProvider : RunConfigurationProvider {
    override val id = "org.cosmicide.plugins.flutter.runConfigurations"
    override val displayName = "Flutter Run Configurations"
    override val description = "Run configuration for Flutter applications"

    override fun supports(project: Project): Boolean =
        FlutterProjectTypeProvider.supports(project.root)

    override suspend fun configurations(project: Project): List<RunConfiguration> {
        if (!supports(project)) return emptyList()
        return listOf(
            RunConfiguration(
                id = "$id.run",
                name = "Flutter: Run",
                command = "flutter run",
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

private object FlutterProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.flutter.tasks"
    override val displayName = "Flutter Tasks"

    override fun supports(project: Project): Boolean =
        FlutterProjectTypeProvider.supports(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> = listOf(
        ProjectTask(
            "$id.pubGet",
            "flutter pub get",
            "flutter pub get",
            "Fetch Flutter packages",
            "Dependencies"
        ),
        ProjectTask(
            "$id.pubUpgrade",
            "flutter pub upgrade",
            "flutter pub upgrade",
            "Upgrade Flutter packages",
            "Dependencies"
        ),
        ProjectTask("$id.run", "flutter run", "flutter run", "Run Flutter app", "Run"),
        ProjectTask(
            "$id.buildApk",
            "flutter build apk",
            "flutter build apk",
            "Build Android APK",
            "Build"
        ),
        ProjectTask(
            "$id.buildAab",
            "flutter build appbundle",
            "flutter build appbundle",
            "Build Android App Bundle",
            "Build"
        ),
        ProjectTask(
            "$id.test",
            "flutter test",
            "flutter test",
            "Run Flutter widget & unit tests",
            "Verification"
        ),
        ProjectTask(
            "$id.analyze",
            "flutter analyze",
            "flutter analyze",
            "Analyze Dart/Flutter code",
            "Verification"
        ),
        ProjectTask(
            "$id.clean",
            "flutter clean",
            "flutter clean",
            "Clean Flutter build outputs",
            "Lifecycle"
        ),
        ProjectTask(
            "$id.doctor",
            "flutter doctor",
            "flutter doctor",
            "Inspect toolchain status",
            "Diagnostics"
        )
    )
}

private class FlutterProjectActionProvider(
    private val commands: CommandExecutionService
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
        val args = when (request.actionId) {
            "pubGet" -> listOf("pub", "get")
            "clean" -> listOf("clean")
            "doctor" -> listOf("doctor")
            else -> error("Unsupported Flutter action: ${request.actionId}")
        }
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
