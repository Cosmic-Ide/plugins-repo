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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.isPluginActive
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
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
import org.cosmicide.ui.QuickPickItem
import org.cosmicide.ui.SettingsUiProvider
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.UserInteractionService
import org.cosmicide.ui.registerStatusBarItem
import java.io.File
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
        context.register(
            point = UiExtensionPoints.SETTINGS_UI,
            extension = AndroidSettingsUiProvider(
                commands = commandService,
                userInteraction = { context.services.get(IdeServices.USER_INTERACTION) }
            )
        )
        context.register(
            point = ProjectExtensionPoints.ACTION_PROVIDER,
            extension = AndroidProjectActionProvider(commandService),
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
            val sdkReady = isAndroidSdkInstalled()
            flowOf(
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
                                    val sdkDir = resolveAndroidSdkDir()
                                    project.root.resolve("local.properties")
                                        .writeText("sdk.dir=${sdkDir.absolutePath}\n")
                                    ui.notify(
                                        "Wrote local.properties (${sdkDir.absolutePath})",
                                        NotificationSeverity.SUCCESS
                                    )
                                }

                                "syncEnv" -> {
                                    val res = withContext(Dispatchers.IO) {
                                        syncAndroidShellEnvironment(commandService)
                                    }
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
            )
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
                        val sdkDir = resolveAndroidSdkDir()
                        project.root.resolve("local.properties")
                            .writeText("sdk.dir=${sdkDir.absolutePath}\n")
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
                            ui?.notify(
                                "Started Android SDK installation in terminal",
                                NotificationSeverity.INFO
                            )
                        } else {
                            ui?.notify(
                                "Terminal service unavailable for Android SDK installation",
                                NotificationSeverity.WARNING
                            )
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
                        val result = withContext(Dispatchers.IO) {
                            syncAndroidShellEnvironment(commandService)
                        }
                        if (result?.successful == true) {
                            ui?.notify(
                                "Android SDK environment synced",
                                NotificationSeverity.SUCCESS
                            )
                        } else {
                            ui?.notify(
                                "Failed to sync Android SDK environment",
                                NotificationSeverity.ERROR
                            )
                        }
                    }
                )
            )
        }

        // Ensure shell profiles (.bashrc, .profile, .bash_profile) export ANDROID_HOME and PATH
        context.launch {
            withContext(Dispatchers.IO) {
                syncAndroidShellEnvironment(commandService)
            }
        }

        val javaActive = context.isPluginActive("org.cosmicide.plugins.java")
        context.logger.info("Android SDK support registered (Java Support: ${if (javaActive) "active" else "configured"})")
    }
}

private suspend fun syncAndroidShellEnvironment(commandService: CommandExecutionService) =
    runCatching {
        val syncEnvScript = $$"""
        for rc in "$HOME/.bashrc" "$HOME/.profile" "$HOME/.bash_profile"; do
            touch "$rc"
            if ! grep -q "ANDROID_HOME" "$rc" 2>/dev/null; then
                echo 'export ANDROID_HOME=$HOME/Android/sdk' >> "$rc"
                echo 'export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools' >> "$rc"
            fi
            if ! grep -q "SDK_TEST_BASE_URL" "$rc" 2>/dev/null; then
                echo 'export SDK_TEST_BASE_URL="$$SDK_REPO_BASE_URL"' >> "$rc"
            fi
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

private class AndroidSettingsUiProvider(
    private val commands: CommandExecutionService,
    private val userInteraction: () -> UserInteractionService?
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
        val sdkPath = remember(context, refreshTrigger) {
            val candidates = listOfNotNull(
                File(context.filesDir, "arch/home/Android/sdk").absolutePath,
                File(System.getProperty("user.home"), "Android/sdk").absolutePath,
                File(
                    Environment.getExternalStorageDirectory(),
                    "Android/sdk"
                ).absolutePath
            )
            candidates.firstOrNull { File(it).exists() }
                ?: candidates.first()
        }

        val sdkDir = remember(sdkPath, refreshTrigger) { File(sdkPath) }
        val buildToolsRoot = remember(sdkDir, refreshTrigger) { File(sdkDir, "build-tools") }
        val ndkRoot = remember(sdkDir, refreshTrigger) { File(sdkDir, "ndk") }

        val installedBuildTools = remember(buildToolsRoot, refreshTrigger) {
            buildToolsRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }
                ?.sortedDescending() ?: emptyList()
        }

        val installedNdk = remember(ndkRoot, refreshTrigger) {
            ndkRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sortedDescending()
                ?: emptyList()
        }

        var isExecuting by remember { mutableStateOf(false) }
        val outputLogs = remember { mutableStateListOf<String>() }

        fun log(message: String) {
            message.lines().filter { it.isNotBlank() }.forEach { line ->
                outputLogs.add(line)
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
                    text = sdkPath,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                SectionTitle("Build Tools")
                if (installedBuildTools.isEmpty()) {
                    Text(
                        text = "No Build Tools installed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    installedBuildTools.forEach { version ->
                        VersionItem(
                            version = version,
                            isSupported = isBuildToolSupported(version),
                            isPatched = isPatched(File(buildToolsRoot, version))
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                SectionTitle("NDK")
                if (installedNdk.isEmpty()) {
                    Text(
                        text = "No NDK installed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    installedNdk.forEach { version ->
                        VersionItem(
                            version = version,
                            isSupported = isNdkSupported(version),
                            isPatched = isPatched(File(ndkRoot, version))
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
                                        installSdk(sdkPath, ::log)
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
                                        patchAll(sdkPath, context, ::log)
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
                        if (isExecuting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val listState = rememberLazyListState()
                    LaunchedEffect(outputLogs.size) {
                        if (outputLogs.isNotEmpty()) {
                            listState.animateScrollToItem(outputLogs.size - 1)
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

    private suspend fun installSdk(sdkPath: String, log: (String) -> Unit) {
        val sdkDir = File(sdkPath)
        sdkDir.mkdirs()
        log("Installing Android SDK at ${sdkDir.absolutePath}...")
        val result = commands.execute(
            CommandRequest(
                command = "bash",
                arguments = listOf("-c", INSTALL_COMMAND),
                workingDirectory = sdkDir
            )
        ) { log(it) }

        if (result.exitCode == 0) {
            log("Android SDK installation completed successfully.")
            userInteraction()?.notify(
                "Android SDK installed successfully",
                NotificationSeverity.SUCCESS
            )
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
        log: (String) -> Unit
    ) {
        val sdkDir = File(sdkPath)
        val buildToolsRoot = File(sdkDir, "build-tools")
        val ndkRoot = File(sdkDir, "ndk")
        val installScript = File(sdkDir, "install.sh")

        log("Downloading build-tools patch script...")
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
        ) { log(it) }

        commands.execute(
            CommandRequest(
                command = "chmod",
                arguments = listOf("+x", installScript.absolutePath),
                workingDirectory = sdkDir
            )
        ) { log(it) }

        // 2. Build Tools
        val supportedBuildTools = setOf("35.0.1", "36.0.0", "36.1.0", "37.0.0")
        val unpatchedBuildTools = buildToolsRoot.listFiles()
            ?.filter { it.isDirectory && it.name in supportedBuildTools && !isPatched(it) }
            ?: emptyList()

        if (unpatchedBuildTools.isEmpty()) {
            log("No unpatched build-tools found.")
        } else {
            unpatchedBuildTools.forEach { dir ->
                log("Patching build-tools ${dir.name}...")
                val result = commands.execute(
                    CommandRequest(
                        command = installScript.absolutePath,
                        arguments = listOf("--version", dir.name),
                        workingDirectory = sdkDir
                    )
                ) { log(it) }

                if (result.exitCode == 0) {
                    File(dir, ".patched").createNewFile()
                    log("Successfully patched build-tools ${dir.name}")
                } else {
                    log("Failed to patch build-tools ${dir.name} (exit code ${result.exitCode})")
                }
            }
        }

        // 3. NDK
        val unpatchedNdks = ndkRoot.listFiles()
            ?.filter { it.isDirectory && !isPatched(it) }
            ?: emptyList()

        if (unpatchedNdks.isEmpty()) {
            log("No unpatched NDK found.")
        } else {
            unpatchedNdks.forEach { dir ->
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
        log: (String) -> Unit
    ) {
        val version = dir.name
        val downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.cacheDir
        val tempDownloadFile = File(downloadDir, "ndk_$version.tar.xz")

        log("Downloading NDK $version via Android DownloadManager...")
        val downloaded = downloadWithDownloadManager(
            context = context,
            url = url,
            title = "Android NDK $version",
            destinationFile = tempDownloadFile,
            onProgress = log
        )

        if (!downloaded || !tempDownloadFile.exists()) {
            log("NDK download failed for $version. Aborting NDK patch.")
            return
        }

        val tempDir = File(sdkPath, "tmp_ndk_$version")
        tempDir.mkdirs()

        log("Extracting NDK $version...")
        val extractResult = commands.execute(
            CommandRequest(
                command = "tar",
                arguments = listOf(
                    "-xf",
                    tempDownloadFile.absolutePath,
                    "-C",
                    tempDir.absolutePath
                ),
                workingDirectory = File(sdkPath)
            )
        ) { log(it) }

        tempDownloadFile.delete()

        if (extractResult.exitCode != 0) {
            log("Extraction failed for NDK $version (exit code ${extractResult.exitCode})")
            tempDir.deleteRecursively()
            return
        }

        val extracted = tempDir.listFiles()?.firstOrNull { it.isDirectory }
        if (extracted != null) {
            log("Replacing legacy NDK files with custom ARM binaries...")
            commands.execute(
                CommandRequest(
                    command = "rm",
                    arguments = listOf("-rf", dir.absolutePath),
                    workingDirectory = File(sdkPath)
                )
            ) { log(it) }

            commands.execute(
                CommandRequest(
                    command = "mv",
                    arguments = listOf(extracted.absolutePath, dir.absolutePath),
                    workingDirectory = File(sdkPath)
                )
            ) { log(it) }

            File(dir, ".patched").createNewFile()
            log("Successfully patched NDK $version")
        } else {
            log("Extraction succeeded but no inner directory was found in NDK archive.")
        }
        tempDir.deleteRecursively()
    }

    private suspend fun downloadWithDownloadManager(
        context: Context,
        url: String,
        title: String,
        destinationFile: File,
        onProgress: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            destinationFile.parentFile?.mkdirs()

            val downloadManager =
                context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                    ?: run {
                        onProgress("DownloadManager service unavailable.")
                        return@withContext false
                    }

            val request = DownloadManager.Request(url.toUri())
                .setTitle(title)
                .setDescription("Downloading...")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationUri(Uri.fromFile(destinationFile))

            val downloadId = downloadManager.enqueue(request)
            onProgress("Enqueued $title (ID: $downloadId)")

            var downloading = true
            var success = false
            var lastLogTime = 0L

            while (downloading && currentCoroutineContext().isActive) {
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
                            if (total > 0) {
                                val percent = (downloaded * 100 / total).toInt()
                                val mbDownloaded = downloaded / (1024 * 1024)
                                val mbTotal = total / (1024 * 1024)
                                onProgress("$title: $mbDownloaded MB / $mbTotal MB ($percent%)")
                            } else if (downloaded > 0) {
                                val mbDownloaded = downloaded / (1024 * 1024)
                                onProgress("$title: $mbDownloaded MB downloaded")
                            }
                        }

                        when (status) {
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                downloading = false
                                success = true
                                onProgress("Download completed successfully: ${destinationFile.name}")
                            }

                            DownloadManager.STATUS_FAILED -> {
                                val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                                val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else -1
                                downloading = false
                                success = false
                                onProgress("Download failed with reason code: $reason")
                            }
                        }
                    } else {
                        downloading = false
                    }
                }
                if (downloading) {
                    delay(500.milliseconds)
                }
            }
            success
        } catch (e: Exception) {
            e.printStackTrace()
            onProgress("Download error: ${e.message}")
            false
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

private val INSTALL_COMMAND = $$"""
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
sdkmanager "build-tools;37.0.0"
touch "${ANDROID_HOME}/build-tools/37.0.0/.patched"

mkdir -p "$HOME/.gradle"
sed -i '/^android\.aapt2FromMavenOverride=/d' "$HOME/.gradle/gradle.properties" 2>/dev/null || true
echo "android.aapt2FromMavenOverride=${ANDROID_HOME}/build-tools/37.0.0/aapt2" >> "$HOME/.gradle/gradle.properties"
""".trimIndent()

private fun isAndroidProject(root: File): Boolean {
    if (root.resolve("app/src/main/AndroidManifest.xml").isFile ||
        root.resolve("src/main/AndroidManifest.xml").isFile
    ) {
        return true
    }
    return listOf(
        "app/build.gradle.kts",
        "app/build.gradle",
        "build.gradle.kts",
        "build.gradle"
    ).any { rel ->
        val f = root.resolve(rel)
        f.isFile && runCatching { f.readText().contains("com.android.") }.getOrDefault(false)
    }
}

private fun resolveAndroidSdkDir(): File {
    val envHome = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
    if (envHome != null) return File(envHome)
    val userHome = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: "/root"
    return File(userHome, "Android/sdk")
}

private fun isAndroidSdkInstalled(): Boolean {
    val sdk = resolveAndroidSdkDir()
    return sdk.resolve("cmdline-tools").isDirectory || sdk.resolve("build-tools").isDirectory
}

private class AndroidProjectActionProvider(
    private val commands: CommandExecutionService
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
                val sdkDir = resolveAndroidSdkDir()
                request.project.root.resolve("local.properties")
                    .writeText("sdk.dir=${sdkDir.absolutePath}\n")
                ProjectActionResult(
                    "Wrote local.properties (${sdkDir.absolutePath})",
                    refreshProject = true
                )
            }

            "syncEnv" -> {
                reporter.report(OperationUpdate("Syncing Android SDK environment…\n"))
                val res = syncAndroidShellEnvironment(commands)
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

    override suspend fun tasks(project: Project): List<ProjectTask> = listOf(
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
