package org.cosmicide.plugins.android

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.HostPlatformServices
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSettings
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
import org.cosmicide.project.OperationReporter
import org.cosmicide.project.OperationUpdate
import org.cosmicide.project.Project
import org.cosmicide.project.ProjectAction
import org.cosmicide.project.ProjectActionProvider
import org.cosmicide.project.ProjectActionRequest
import org.cosmicide.project.ProjectActionResult
import org.cosmicide.project.ProjectExtensionPoints
import org.cosmicide.project.ProjectTask
import org.cosmicide.project.ProjectTaskProvider
import org.cosmicide.ui.LocalPluginScreenScope
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.SettingsUiProvider
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.UserInteractionService
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

class AndroidPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.android",
    setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.android.installSdk",
            label = "Install Android SDK",
            command = INSTALL_COMMAND,
            description = "Download and install Android Command Line Tools and Build Tools 37.0.0"
        )
    )
) {
    override fun activate(context: PluginContext) {
        val commandService = context.services.require(IdeServices.COMMAND_EXECUTION)
        val appContext = context.services.get(HostPlatformServices.APPLICATION_CONTEXT)
        val sdkReadyFlow = MutableStateFlow(false)

        context.registerDisposable {
            androidProjectCache.clear()
        }

        fun refreshSdkStatusAsync() {
            context.launch {
                sdkReadyFlow.value = withContext(Dispatchers.IO) {
                    isAndroidSdkInstalled(appContext, context.settings)
                }
            }
        }
        refreshSdkStatusAsync()

        context.register(
            point = UiExtensionPoints.SETTINGS_UI,
            extension = AndroidSettingsUiProvider(
                commands = commandService,
                settings = context.settings,
                userInteraction = { context.services.get(IdeServices.USER_INTERACTION) },
                onSdkChanged = ::refreshSdkStatusAsync
            )
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.android.preferences",
            label = "Android Build Preferences",
            description = "Configure Android SDK path, Build Tools version, and local.properties sync",
            priority = 340
        ) {
            section("SDK & Build Tools") {
                add(
                    PluginSettingSpec.Text(
                        key = KEY_SDK_PATH,
                        title = "Custom Android SDK path",
                        summary = "Leave blank to auto-detect (\$ANDROID_HOME or arch/home/Android/sdk)",
                        defaultValue = "",
                        placeholder = "/home/Android/sdk"
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = KEY_BUILD_TOOLS_VERSION,
                        title = "Target Build Tools version",
                        summary = "Build Tools version used by setup and patching",
                        defaultValue = "37.0.0",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("37.0.0", "37.0.0"),
                            PluginSettingSpec.ChoiceOption("36.1.0", "36.1.0"),
                            PluginSettingSpec.ChoiceOption("36.0.0", "36.0.0"),
                            PluginSettingSpec.ChoiceOption("35.0.1", "35.0.1")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Choice(
                        key = KEY_COMPILE_SDK_VERSION,
                        title = "Default compileSdk",
                        summary = "Target Android API level metadata",
                        defaultValue = "37",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("37", "API 37"),
                            PluginSettingSpec.ChoiceOption("36", "API 36"),
                            PluginSettingSpec.ChoiceOption("35", "API 35")
                        )
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_AUTO_SYNC_LOCAL_PROPS,
                        title = "Auto-sync local.properties on project open",
                        summary = "Automatically write sdk.dir when opening an Android project without local.properties",
                        defaultValue = false
                    )
                )
            }
        }

        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = AndroidProjectActionProvider(commandService, appContext, context.settings, ::refreshSdkStatusAsync),
            priority = 340
        )
        context.register(
            point = ProjectExtensionPoints.TASK_PROVIDER,
            extension = AndroidProjectTaskProvider,
            priority = 340
        )
        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.android.statusBar",
            displayName = "Android SDK Status"
        ) { statusContext ->
            val project = statusContext.project
            if (!isAndroidProject(project.root)) return@registerStatusBarItem flowOf(null)
            sdkReadyFlow.map { sdkReady ->
                StatusBarItem(
                    id = "android.sdk",
                    text = if (sdkReady) "Android SDK ✓" else "Android SDK Missing",
                    icon = "build",
                    tooltip = if (sdkReady) "Android SDK installed — tap for Android tools" else "Android SDK not found — tap to configure",
                    alignment = StatusBarAlignment.END,
                    priority = 145,
                    tone = if (sdkReady) StatusBarTone.SUCCESS else StatusBarTone.WARNING,
                    onClick = {
                        context.launch {
                            val ui =
                                context.services.get(IdeServices.USER_INTERACTION) ?: return@launch
                            val picked = ui.showQuickPick(
                                title = "Android SDK Tools",
                                items = listOf(
                                    QuickPickItem(
                                        "localProps",
                                        "Write local.properties",
                                        "Set sdk.dir in project root"
                                    ),
                                    QuickPickItem(
                                        "syncEnv",
                                        "Sync SDK Environment",
                                        "Export ANDROID_HOME to shell profiles"
                                    ),
                                    QuickPickItem(
                                        "adbDevices",
                                        "List ADB Devices",
                                        "Run adb devices in terminal"
                                    )
                                ),
                                placeholder = "Select an Android action…"
                            ) ?: return@launch
                            when (picked.id) {
                                "localProps" -> {
                                    val sdkDir = writeLocalProperties(project.root, appContext, context.settings)
                                    ui.notify(
                                        "Wrote local.properties (${sdkDir.absolutePath})",
                                        NotificationSeverity.SUCCESS
                                    )
                                }

                                "syncEnv" -> {
                                    val res = syncAndroidShellEnvironment(commandService)
                                    refreshSdkStatusAsync()
                                    ui.notify(
                                        if (res?.successful == true) "Android SDK environment synced" else "Sync failed",
                                        if (res?.successful == true) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                                    )
                                }

                                "adbDevices" -> {
                                    context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                        title = "ADB Devices",
                                        workingDirectory = project.root,
                                        command = "adb",
                                        arguments = listOf("devices")
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
        context.registerCommands(
            id = "org.cosmicide.plugins.android.ideCommands",
            displayName = "Android SDK Commands",
            description = "Command Palette actions for Android SDK management"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.android.cmd.writeLocalProperties",
                    title = "Android: Write local.properties",
                    category = "Android",
                    description = "Write sdk.dir to the active project's local.properties",
                    isEnabled = { ctx -> ctx.project?.let { isAndroidProject(it.root) } == true },
                    execute = { ctx ->
                        val project = ctx.project ?: return@IdeCommand
                        val sdkDir = writeLocalProperties(project.root, appContext, context.settings)
                        context.services.get(IdeServices.USER_INTERACTION)?.notify(
                            "Updated local.properties -> ${sdkDir.absolutePath}",
                            NotificationSeverity.SUCCESS
                        )
                    }
                ),
                IdeCommand(
                    id = "org.cosmicide.plugins.android.cmd.installSdk",
                    title = "Android: Install SDK",
                    category = "Android",
                    description = "Install Android Command Line Tools and Build Tools in a terminal",
                    execute = { cmdContext ->
                        val terminal = context.services.get(IdeServices.TERMINAL)
                        val ui = context.services.get(IdeServices.USER_INTERACTION)
                        val workDir = cmdContext.project?.root ?: File("/")
                        val opened = terminal?.openTerminal(
                            title = "Install Android SDK",
                            workingDirectory = workDir,
                            command = "bash",
                            arguments = listOf("-c", INSTALL_COMMAND)
                        ) == true
                        if (opened) {
                            ui?.notify("Started Android SDK installation in terminal", NotificationSeverity.INFO)
                        } else {
                            ui?.notify("Terminal service unavailable", NotificationSeverity.WARNING)
                        }
                    }
                ),
                IdeCommand(
                    id = "org.cosmicide.plugins.android.cmd.syncEnv",
                    title = "Android: Sync SDK Environment",
                    category = "Android",
                    description = "Ensure shell profiles export ANDROID_HOME and SDK PATH",
                    execute = {
                        val ui = context.services.get(IdeServices.USER_INTERACTION)
                        val result = syncAndroidShellEnvironment(commandService)
                        refreshSdkStatusAsync()
                        if (result?.successful == true) {
                            ui?.notify("Android SDK environment synced", NotificationSeverity.SUCCESS)
                        } else {
                            ui?.notify("Failed to sync Android SDK environment", NotificationSeverity.ERROR)
                        }
                    }
                )
            )
        }

        context.launch {
            syncAndroidShellEnvironment(commandService)
            refreshSdkStatusAsync()
        }

        context.launch {
            context.events.observe<WorkspaceEvent.ProjectOpened>().collect { event ->
                val root = event.project.root
                if (context.settings.getBoolean(KEY_AUTO_SYNC_LOCAL_PROPS, false) &&
                    isAndroidProject(root) &&
                    !root.resolve("local.properties").exists()
                ) {
                    writeLocalProperties(root, appContext, context.settings)
                }
            }
        }

        val javaActive = context.isPluginActive("org.cosmicide.plugins.java")
        context.logger.info("Android SDK support registered (Java Support: ${if (javaActive) "active" else "configured"})")
    }

    companion object {
        const val KEY_SDK_PATH = "androidSdkPath"
        const val KEY_BUILD_TOOLS_VERSION = "buildToolsVersion"
        const val KEY_COMPILE_SDK_VERSION = "compileSdkVersion"
        const val KEY_AUTO_SYNC_LOCAL_PROPS = "autoSyncLocalProperties"
    }
}

private suspend fun writeLocalProperties(
    projectRoot: File,
    appContext: Context?,
    settings: PluginSettings?
): File = withContext(Dispatchers.IO) {
    val sdkDir = resolveAndroidSdkDir(appContext, settings)
    projectRoot.resolve("local.properties").writeText("sdk.dir=${sdkDir.absolutePath}\n")
    sdkDir
}

private suspend fun syncAndroidShellEnvironment(commandService: CommandExecutionService) =
    withContext(Dispatchers.IO) {
        runCatching {
            val syncEnvScript = $$"""
            for rc in "$HOME/.bashrc" "$HOME/.profile" "$HOME/.bash_profile"; do
                touch "$rc"
                if ! grep -q "ANDROID_HOME" "$rc" 2>/dev/null; then
                    echo 'export ANDROID_HOME=$HOME/Android/sdk' >> "$rc"
                    echo 'export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools' >> "$rc"
                fi
                sed -i '/^export SDK_TEST_BASE_URL=/d' "$rc" 2>/dev/null || true
                echo 'export SDK_TEST_BASE_URL="$$SDK_REPO_BASE_URL"' >> "$rc"
            done
            """.trimIndent()
            commandService.execute(
                CommandRequest(
                    command = "bash",
                    arguments = listOf("-c", syncEnvScript),
                    workingDirectory = File("/")
                )
            )
        }.getOrNull()
    }

private data class AndroidSdkSnapshot(
    val sdkPath: String,
    val buildTools: List<Pair<String, Boolean>>,
    val ndks: List<Pair<String, Boolean>>
)

private class AndroidSettingsUiProvider(
    private val commands: CommandExecutionService,
    private val settings: PluginSettings,
    private val userInteraction: () -> UserInteractionService?,
    private val onSdkChanged: () -> Unit
) : SettingsUiProvider {
    override val id: String = "org.cosmicide.plugins.android.settings"
    override val label: String = "Android SDK"

    private val NDK_ARM_URLS = mapOf(
        "26" to "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r26/android-ndk-r26d-aarch64-linux-gnu.tar.xz",
        "27" to "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r27/android-ndk-r27d-aarch64-linux-gnu.tar.xz",
        "28" to "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r28/android-ndk-r28c-aarch64-linux-gnu.tar.xz",
        "29" to "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r29/android-ndk-r29-aarch64-linux-gnu.tar.xz",
        "30" to "https://github.com/HomuHomu833/android-ndk-custom/releases/download/r30/android-ndk-r30-beta3-aarch64-linux-gnu.tar.xz"
    )

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val screenScope = LocalPluginScreenScope.current
        val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        var refreshTrigger by remember { mutableIntStateOf(0) }
        var snapshot by remember {
            mutableStateOf(
                AndroidSdkSnapshot(
                    sdkPath = resolveAndroidSdkDir(context, settings).absolutePath,
                    buildTools = emptyList(),
                    ndks = emptyList()
                )
            )
        }

        LaunchedEffect(refreshTrigger) {
            snapshot = withContext(Dispatchers.IO) {
                val sdkDir = resolveAndroidSdkDir(context, settings)
                val buildToolsRoot = File(sdkDir, "build-tools")
                val ndkRoot = File(sdkDir, "ndk")
                val bt = buildToolsRoot.listFiles()?.filter { it.isDirectory }
                    ?.map { it.name to isPatched(it) }
                    ?.sortedByDescending { it.first }
                    ?: emptyList()
                val nk = ndkRoot.listFiles()?.filter { it.isDirectory }
                    ?.map { it.name to isPatched(it) }
                    ?.sortedByDescending { it.first }
                    ?: emptyList()
                AndroidSdkSnapshot(sdkDir.absolutePath, bt, nk)
            }
            onSdkChanged()
        }

        var isExecuting by remember { mutableStateOf(false) }
        val outputLogs = remember { mutableStateListOf<String>() }

        suspend fun log(message: String) {
            val lines = message.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return
            withContext(Dispatchers.Main) {
                outputLogs.addAll(lines)
                while (outputLogs.size > 500) {
                    outputLogs.removeAt(0)
                }
            }
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(label) },
                    navigationIcon = {
                        IconButton(onClick = {
                            if (screenScope != null) {
                                screenScope.navigateBack()
                            } else {
                                backDispatcher?.onBackPressed()
                            }
                        }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                )
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                Text(
                    text = "Android SDK Status",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Text(text = "SDK Path", style = MaterialTheme.typography.labelLarge)
                Text(
                    text = snapshot.sdkPath,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                SectionTitle("Build Tools")
                if (snapshot.buildTools.isEmpty()) {
                    Text(
                        text = "No Build Tools installed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    snapshot.buildTools.forEach { (version, patched) ->
                        VersionItem(
                            version = version,
                            isSupported = isBuildToolSupported(version),
                            isPatched = patched
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                SectionTitle("NDK")
                if (snapshot.ndks.isEmpty()) {
                    Text(
                        text = "No NDK installed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    snapshot.ndks.forEach { (version, patched) ->
                        VersionItem(
                            version = version,
                            isSupported = isNdkSupported(version),
                            isPatched = patched
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            if (!isExecuting) {
                                isExecuting = true
                                outputLogs.clear()
                                scope.launch {
                                    try {
                                        installSdk(snapshot.sdkPath, ::log)
                                    } finally {
                                        isExecuting = false
                                        refreshTrigger += 1
                                    }
                                }
                            }
                        },
                        enabled = !isExecuting,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Install SDK")
                    }

                    Button(
                        onClick = {
                            if (!isExecuting) {
                                isExecuting = true
                                outputLogs.clear()
                                scope.launch {
                                    try {
                                        patchAll(snapshot.sdkPath, context, ::log)
                                    } finally {
                                        isExecuting = false
                                        refreshTrigger += 1
                                    }
                                }
                            }
                        },
                        enabled = !isExecuting,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Patch Tools")
                    }
                }

                if (isExecuting || outputLogs.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(20.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isExecuting) "Terminal Output (Running...)" else "Terminal Output",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!isExecuting && outputLogs.isNotEmpty()) {
                                TextButton(onClick = { outputLogs.clear() }) { Text("Clear") }
                            }
                            if (isExecuting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val listState = rememberLazyListState()
                    LaunchedEffect(outputLogs.size) {
                        if (outputLogs.isNotEmpty()) {
                            listState.scrollToItem(outputLogs.size - 1)
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = Color(0xFF1E1E1E),
                        contentColor = Color(0xFFD4D4D4)
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(outputLogs) { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    ),
                                    color = Color(0xFFD4D4D4)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun installSdk(sdkPath: String, log: suspend (String) -> Unit) {
        val sdkDir = File(sdkPath)
        withContext(Dispatchers.IO) { sdkDir.mkdirs() }
        val btVersion = settings.getString(AndroidPlugin.KEY_BUILD_TOOLS_VERSION, "37.0.0")
            .ifBlank { "37.0.0" }
        log("Installing Android SDK (build-tools;$btVersion) at ${sdkDir.absolutePath}...")
        val result = withContext(Dispatchers.IO) {
            commands.execute(
                CommandRequest(
                    command = "bash",
                    arguments = listOf("-c", buildInstallCommand(btVersion)),
                    workingDirectory = sdkDir
                )
            ) { line ->
                // Output is buffered/posted; log synchronously on caller if needed
            }
        }
        if (result.output.isNotBlank()) log(result.output)

        if (result.exitCode == 0) {
            log("Android SDK installation completed successfully.")
            userInteraction()?.notify("Android SDK installed successfully", NotificationSeverity.SUCCESS)
        } else {
            log("Android SDK installation failed with exit code ${result.exitCode}")
            userInteraction()?.notify(
                "Android SDK installation failed (exit code ${result.exitCode})",
                NotificationSeverity.ERROR
            )
        }
    }

    private suspend fun patchAll(
        sdkPath: String,
        context: Context,
        log: suspend (String) -> Unit
    ) {
        val sdkDir = File(sdkPath)
        val buildToolsRoot = File(sdkDir, "build-tools")
        val ndkRoot = File(sdkDir, "ndk")
        val installScript = File(sdkDir, "install.sh")

        log("Downloading build-tools patch script...")
        val dlRes = withContext(Dispatchers.IO) {
            commands.execute(
                CommandRequest(
                    command = "curl",
                    arguments = listOf(
                        "-fsSL",
                        "https://raw.githubusercontent.com/Commit451/android-arm-build-tools/main/install.sh",
                        "-o",
                        installScript.absolutePath
                    ),
                    workingDirectory = sdkDir
                )
            )
        }
        if (!dlRes.successful) {
            log("Failed to download build-tools patch script (exit code ${dlRes.exitCode}): ${dlRes.output}")
            return
        }

        val chmodRes = withContext(Dispatchers.IO) {
            commands.execute(
                CommandRequest(
                    command = "chmod",
                    arguments = listOf("+x", installScript.absolutePath),
                    workingDirectory = sdkDir
                )
            )
        }
        if (!chmodRes.successful) {
            log("Failed to mark patch script executable (exit code ${chmodRes.exitCode})")
            return
        }

        val supportedBuildTools = setOf("35.0.1", "36.0.0", "36.1.0", "37.0.0")
        val unpatchedBuildTools = withContext(Dispatchers.IO) {
            buildToolsRoot.listFiles()
                ?.filter { it.isDirectory && it.name in supportedBuildTools && !isPatched(it) }
                ?: emptyList()
        }

        if (unpatchedBuildTools.isEmpty()) {
            log("No unpatched build-tools found.")
        } else {
            for (dir in unpatchedBuildTools) {
                log("Patching build-tools ${dir.name}...")
                val result = withContext(Dispatchers.IO) {
                    commands.execute(
                        CommandRequest(
                            command = installScript.absolutePath,
                            arguments = listOf("--version", dir.name),
                            workingDirectory = sdkDir
                        )
                    )
                }
                if (result.output.isNotBlank()) log(result.output)

                if (result.exitCode == 0) {
                    withContext(Dispatchers.IO) { File(dir, ".patched").createNewFile() }
                    log("Successfully patched build-tools ${dir.name}")
                } else {
                    log("Failed to patch build-tools ${dir.name} (exit code ${result.exitCode})")
                }
            }
        }

        val unpatchedNdks = withContext(Dispatchers.IO) {
            ndkRoot.listFiles()
                ?.filter { it.isDirectory && !isPatched(it) }
                ?: emptyList()
        }

        if (unpatchedNdks.isEmpty()) {
            log("No unpatched NDK found.")
        } else {
            for (dir in unpatchedNdks) {
                val version = dir.name
                val roughVersion = version.substringBefore(".")
                val url = NDK_ARM_URLS[roughVersion]
                if (!url.isNullOrBlank()) {
                    log("Patching NDK $version...")
                    patchNdk(sdkPath, dir, url, context, log)
                } else {
                    log("No custom ARM NDK URL available for version $version (rough $roughVersion)")
                }
            }
        }

        log("Patch process finished.")
    }

    private suspend fun patchNdk(
        sdkPath: String,
        dir: File,
        url: String,
        context: Context,
        log: suspend (String) -> Unit
    ) {
        val version = dir.name
        val downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (downloadDir == null) {
            log("External downloads directory unavailable for DownloadManager; aborting NDK patch.")
            return
        }
        val tempDownloadFile = File(downloadDir, "ndk_$version.tar.xz")

        log("Downloading NDK $version via Android DownloadManager...")
        val downloaded = downloadWithDownloadManager(
            context = context,
            url = url,
            title = "Android NDK $version",
            destinationFile = tempDownloadFile,
            onProgress = { msg -> log(msg) }
        )

        if (!downloaded || !withContext(Dispatchers.IO) { tempDownloadFile.exists() }) {
            log("NDK download failed for $version. Aborting NDK patch.")
            return
        }

        val tempDir = File(sdkPath, "tmp_ndk_$version")
        withContext(Dispatchers.IO) { tempDir.mkdirs() }

        log("Extracting NDK $version...")
        val extractResult = withContext(Dispatchers.IO) {
            commands.execute(
                CommandRequest(
                    command = "tar",
                    arguments = listOf("-xf", tempDownloadFile.absolutePath, "-C", tempDir.absolutePath),
                    workingDirectory = File(sdkPath)
                )
            )
        }
        withContext(Dispatchers.IO) { tempDownloadFile.delete() }

        if (extractResult.exitCode != 0) {
            log("Extraction failed for NDK $version (exit code ${extractResult.exitCode})")
            withContext(Dispatchers.IO) { tempDir.deleteRecursively() }
            return
        }

        val extracted = withContext(Dispatchers.IO) {
            tempDir.listFiles()?.firstOrNull { it.isDirectory }
        }
        if (extracted != null) {
            log("Replacing legacy NDK files with custom ARM binaries...")
            val rmRes = withContext(Dispatchers.IO) {
                commands.execute(
                    CommandRequest(
                        command = "rm",
                        arguments = listOf("-rf", dir.absolutePath),
                        workingDirectory = File(sdkPath)
                    )
                )
            }
            if (!rmRes.successful) {
                log("Failed to remove old NDK dir (exit code ${rmRes.exitCode})")
                withContext(Dispatchers.IO) { tempDir.deleteRecursively() }
                return
            }

            val mvRes = withContext(Dispatchers.IO) {
                commands.execute(
                    CommandRequest(
                        command = "mv",
                        arguments = listOf(extracted.absolutePath, dir.absolutePath),
                        workingDirectory = File(sdkPath)
                    )
                )
            }
            if (!mvRes.successful) {
                log("Failed to move extracted NDK (exit code ${mvRes.exitCode})")
                withContext(Dispatchers.IO) { tempDir.deleteRecursively() }
                return
            }

            withContext(Dispatchers.IO) { File(dir, ".patched").createNewFile() }
            log("Successfully patched NDK $version")
        } else {
            log("Extraction succeeded but no inner directory was found in NDK archive.")
        }
        withContext(Dispatchers.IO) { tempDir.deleteRecursively() }
    }

    private suspend fun downloadWithDownloadManager(
        context: Context,
        url: String,
        title: String,
        destinationFile: File,
        onProgress: suspend (String) -> Unit
    ): Boolean {
        val downloadManager =
            context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: run {
                    onProgress("DownloadManager service unavailable.")
                    return false
                }
        var downloadId = -1L
        var completed = false
        try {
            withContext(Dispatchers.IO) {
                if (destinationFile.exists()) destinationFile.delete()
                destinationFile.parentFile?.mkdirs()
            }

            val request = DownloadManager.Request(url.toUri())
                .setTitle(title)
                .setDescription("Downloading...")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationUri(Uri.fromFile(destinationFile))

            downloadId = downloadManager.enqueue(request)
            onProgress("Enqueued $title (ID: $downloadId)")

            var downloading = true
            var success = false
            var lastLogTime = 0L

            while (downloading && currentCoroutineContext().isActive) {
                var progressMsg: String? = null
                withContext(Dispatchers.IO) {
                    val query = DownloadManager.Query().setFilterById(downloadId)
                    downloadManager.query(query)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                            val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1
                            val bytesDownloadedIdx =
                                cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                            val bytesTotalIdx =
                                cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                            val downloaded =
                                if (bytesDownloadedIdx >= 0) cursor.getLong(bytesDownloadedIdx) else 0L
                            val total = if (bytesTotalIdx >= 0) cursor.getLong(bytesTotalIdx) else 0L

                            val now = System.currentTimeMillis()
                            if (now - lastLogTime >= 1000) {
                                lastLogTime = now
                                progressMsg = if (total > 0) {
                                    val percent = (downloaded * 100 / total).toInt()
                                    "$title: ${downloaded / (1024 * 1024)} MB / ${total / (1024 * 1024)} MB ($percent%)"
                                } else if (downloaded > 0) {
                                    "$title: ${downloaded / (1024 * 1024)} MB downloaded"
                                } else null
                            }

                            when (status) {
                                DownloadManager.STATUS_SUCCESSFUL -> {
                                    downloading = false
                                    success = true
                                    completed = true
                                    progressMsg = "Download completed: ${destinationFile.name}"
                                }
                                DownloadManager.STATUS_FAILED -> {
                                    val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                                    val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else -1
                                    downloading = false
                                    success = false
                                    completed = true
                                    progressMsg = "Download failed with reason code: $reason"
                                }
                            }
                        } else {
                            downloading = false
                        }
                    }
                }
                if (progressMsg != null) onProgress(progressMsg)
                if (downloading) delay(500.milliseconds)
            }
            return success
        } catch (e: Exception) {
            onProgress("Download error: ${e.message}")
            return false
        } finally {
            if (!completed && downloadId >= 0L) {
                runCatching { downloadManager.remove(downloadId) }
            }
        }
    }

    @Composable
    private fun SectionTitle(title: String) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    @Composable
    private fun VersionItem(version: String, isSupported: Boolean, isPatched: Boolean) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = version,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )

            val (status, color) = when {
                isSupported && isPatched -> "Supported" to Color(0xFF4CAF50)
                isSupported && !isPatched -> "Unpatched" to Color(0xFFFFC107)
                else -> "Unsupported" to Color(0xFFF44336)
            }

            Surface(
                color = color.copy(alpha = 0.1f),
                shape = MaterialTheme.shapes.extraSmall,
                border = BorderStroke(1.dp, color.copy(alpha = 0.5f))
            ) {
                Text(
                    text = status.uppercase(),
                    color = color,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }

    private fun isPatched(dir: File) =
        File(dir, ".patched").exists() || File(dir, "aapt2.bak").exists() || File(
            dir,
            ".arm64_patched"
        ).exists()

    private fun isBuildToolSupported(version: String) =
        version.substringBefore(".").toIntOrNull()?.let { it >= 31 } == true

    private fun isNdkSupported(version: String): Boolean {
        val prefixes = listOf("26.", "27.", "28.", "29.", "30.")
        return prefixes.any { version.startsWith(it) }
    }
}

private const val SDK_REPO_BASE_URL =
    "https://github.com/PranavPurwar/android-tools/releases/download/latest/"

private fun buildInstallCommand(buildToolsVersion: String): String = $$"""
set -e
SDK_DIR="$HOME/Android/sdk"
mkdir -p "${SDK_DIR}/cmdline-tools/latest"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip -o "${TMP_DIR}/cmdline-tools.zip"
unzip -q "${TMP_DIR}/cmdline-tools.zip" -d "${TMP_DIR}"
cp -rf "${TMP_DIR}/cmdline-tools"/* "${SDK_DIR}/cmdline-tools/latest/"

for rc in "$HOME/.bashrc" "$HOME/.profile" "$HOME/.bash_profile"; do
    touch "$rc"
    grep -q "ANDROID_HOME" "$rc" 2>/dev/null || {
        echo 'export ANDROID_HOME=$HOME/Android/sdk' >> "$rc"
        echo 'export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools' >> "$rc"
    }
    sed -i '/^export SDK_TEST_BASE_URL=/d' "$rc" 2>/dev/null || true
    echo 'export SDK_TEST_BASE_URL="$$SDK_REPO_BASE_URL"' >> "$rc"
done

export ANDROID_HOME="${SDK_DIR}"
export PATH="$PATH:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools"
export SDK_TEST_BASE_URL="$$SDK_REPO_BASE_URL"

yes | sdkmanager --licenses >/dev/null || true
sdkmanager "build-tools;$$buildToolsVersion"
touch "${ANDROID_HOME}/build-tools/$$buildToolsVersion/.patched"

mkdir -p "$HOME/.gradle"
sed -i '/^android\.aapt2FromMavenOverride=/d' "$HOME/.gradle/gradle.properties" 2>/dev/null || true
echo "android.aapt2FromMavenOverride=${ANDROID_HOME}/build-tools/$$buildToolsVersion/aapt2" >> "$HOME/.gradle/gradle.properties"
""".trimIndent()

private val INSTALL_COMMAND = buildInstallCommand("37.0.0")

private val androidProjectCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

private fun isAndroidProject(root: File): Boolean {
    if (root.resolve("app/src/main/AndroidManifest.xml").isFile ||
        root.resolve("src/main/AndroidManifest.xml").isFile
    ) {
        return true
    }
    val candidates = listOf(
        "app/build.gradle.kts",
        "app/build.gradle",
        "build.gradle.kts",
        "build.gradle"
    )
    var fingerprint = 0L
    for (rel in candidates) {
        val f = root.resolve(rel)
        if (f.isFile) fingerprint = 31 * fingerprint + f.lastModified()
    }
    val key = root.absolutePath
    androidProjectCache[key]?.let { (cachedFp, cachedVal) ->
        if (cachedFp == fingerprint) return cachedVal
    }
    val detected = candidates.any { rel ->
        val f = root.resolve(rel)
        f.isFile && runCatching { f.readText().contains("com.android.") }.getOrDefault(false)
    }
    androidProjectCache[key] = fingerprint to detected
    return detected
}

private fun resolveAndroidSdkDir(appContext: Context?, settings: PluginSettings?): File {
    val configured = settings?.getString(AndroidPlugin.KEY_SDK_PATH, "")?.trim()
    if (!configured.isNullOrBlank()) return File(configured)
    val envHome = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
    if (envHome != null) return File(envHome)
    val archSdk = appContext?.filesDir?.resolve("arch/home/Android/sdk")
    if (archSdk != null && archSdk.exists()) return archSdk
    val userHome = System.getenv("HOME")?.takeIf { it.isNotBlank() }
        ?: archSdk?.parentFile?.parentFile?.absolutePath
        ?: "/root"
    return File(userHome, "Android/sdk")
}

private fun isAndroidSdkInstalled(appContext: Context?, settings: PluginSettings?): Boolean {
    val sdk = resolveAndroidSdkDir(appContext, settings)
    return sdk.resolve("cmdline-tools").isDirectory || sdk.resolve("build-tools").isDirectory
}

private class AndroidProjectActionProvider(
    private val commands: CommandExecutionService,
    private val appContext: Context?,
    private val settings: PluginSettings,
    private val onSdkChanged: () -> Unit
) : ProjectActionProvider {
    override val id = "org.cosmicide.plugins.android.actions"
    override val displayName = "Android SDK Actions"

    override fun actions(project: Project): List<ProjectAction> {
        if (!isAndroidProject(project.root)) return emptyList()
        return listOf(
            ProjectAction(
                "localProps",
                "Android: Write local.properties",
                "Configure sdk.dir in local.properties"
            ),
            ProjectAction(
                "syncEnv",
                "Android: Sync SDK Environment",
                "Export ANDROID_HOME to shell profiles"
            )
        )
    }

    override suspend fun execute(
        request: ProjectActionRequest,
        reporter: OperationReporter
    ): ProjectActionResult {
        return when (request.actionId) {
            "localProps" -> {
                val sdkDir = writeLocalProperties(request.project.root, appContext, settings)
                ProjectActionResult(
                    "Wrote local.properties (${sdkDir.absolutePath})",
                    refreshProject = true
                )
            }

            "syncEnv" -> {
                reporter.report(OperationUpdate("Syncing Android SDK environment…\n"))
                val res = syncAndroidShellEnvironment(commands)
                onSdkChanged()
                check(res?.successful == true) { "Failed to sync Android SDK environment" }
                ProjectActionResult("Android SDK environment synced")
            }

            else -> error("Unsupported Android action: ${request.actionId}")
        }
    }
}

private object AndroidProjectTaskProvider : ProjectTaskProvider {
    override val id = "org.cosmicide.plugins.android.tasks"
    override val displayName = "Android SDK & ADB Tasks"

    override fun supports(project: Project): Boolean = isAndroidProject(project.root)

    override suspend fun tasks(project: Project): List<ProjectTask> {
        val gradleCmd = if (project.root.resolve("gradlew").isFile) "./gradlew" else "gradle"
        return listOf(
            ProjectTask(
                "$id.assembleDebug",
                "Assemble Debug APK",
                "$gradleCmd assembleDebug",
                "Build debug APK with Gradle",
                "Android Build"
            ),
            ProjectTask(
                "$id.assembleRelease",
                "Assemble Release APK",
                "$gradleCmd assembleRelease",
                "Build release APK with Gradle",
                "Android Build"
            ),
            ProjectTask(
                "$id.installDebug",
                "Install Debug APK (ADB)",
                "$gradleCmd installDebug",
                "Install debug APK onto a connected ADB device",
                "Android Build"
            ),
            ProjectTask(
                "$id.adbDevices",
                "adb devices",
                "adb devices",
                "List connected Android devices",
                "Android"
            ),
            ProjectTask(
                "$id.sdkList",
                "sdkmanager --list_installed",
                "sdkmanager --list_installed",
                "List installed Android SDK packages",
                "Android"
            )
        )
    }
}
