package org.cosmicide.plugins.kotlin

import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.LspServerConnection
import org.cosmicide.editor.LspServerDefinition
import org.cosmicide.editor.LspServerProvider
import org.cosmicide.editor.LspServerRequest
import org.cosmicide.editor.registerCliFormatter
import org.cosmicide.editor.registerTreeSitterFromResource
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.HostPlatformServices
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginLogger
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.plugin
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.ToolProcessService
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarContext
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarItemProvider
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.registerSettingsSchema
import kotlinx.coroutines.flow.flowOf
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class KotlinPlugin : CosmicPlugin by plugin(
    id = "org.cosmicide.plugins.kotlin"
) {

    @Volatile
    private var pluginDir: String? = null

    override val setupActions: List<PluginSetupAction>
        get() {
            val baseDir = pluginDir ?: "\$HOME/.local/share/cosmicide/kotlin"
            return listOf(
                PluginSetupAction(
                    id = "org.cosmicide.plugins.kotlin.installLSP",
                    label = "Install Kotlin LSP",
                    command = $$"""
                        set -e
                        TARGET_DIR="$$baseDir/kotlin-lsp"
                        rm -rf "$TARGET_DIR"
                        mkdir -p "$TARGET_DIR"
                        echo "Installing JetBrains Kotlin Language Server..."
                        if command -v pacman >/dev/null 2>&1 && pacman -Si kotlin-lsp >/dev/null 2>&1; then
                            pacman -Sy --needed --noconfirm kotlin-lsp
                        fi
                        if command -v kotlin-lsp >/dev/null 2>&1; then
                            ln -sf "$(command -v kotlin-lsp)" "$TARGET_DIR/kotlin-lsp"
                            exit 0
                        fi
                        ASSET_URL="$(curl -fsSL https://api.github.com/repos/Kotlin/kotlin-lsp/releases/latest 2>/dev/null | grep -Eo 'https://[^"]+kotlin-lsp[^"]*(linux[-_]aarch64|linux[-_]arm64|portable)[^"]*\.zip' | head -n1 || true)"
                        if [ -n "$ASSET_URL" ]; then
                            curl -fSL "$ASSET_URL" -o /tmp/kotlin-lsp.zip
                            unzip -q -o /tmp/kotlin-lsp.zip -d "$TARGET_DIR"
                            rm -f /tmp/kotlin-lsp.zip
                            chmod +x "$TARGET_DIR/kotlin-lsp" 2>/dev/null || chmod +x "$TARGET_DIR"/bin/kotlin-lsp 2>/dev/null || true
                            exit 0
                        fi
                        echo "Please install kotlin-lsp into PATH or $TARGET_DIR/kotlin-lsp" >&2
                        exit 1
                    """.trimIndent(),
                    description = "Install JetBrains Kotlin Language Server."
                )
            )
        }

    override fun activate(context: PluginContext) {
        val processService = context.services.require(IdeServices.TOOL_PROCESS)
        val resolvedPluginDir =
            context.services.require(HostPlatformServices.PLUGIN_DIRECTORY).absolutePath
        pluginDir = resolvedPluginDir

        context.register(
            point = EditorExtensionPoints.LSP_SERVER_PROVIDER,
            extension = KotlinLspServerProvider(processService, context, resolvedPluginDir),
            priority = 320
        )

        context.registerTreeSitterFromResource(
            id = "org.cosmicide.plugins.kotlin.treesitter",
            displayName = "Kotlin TreeSitter",
            languageId = "kotlin",
            ownerClass = KotlinPlugin::class.java,
            fileExtensions = setOf("kt", "kts"),
            priority = 320
        )

        context.registerCliFormatter(
            id = "org.cosmicide.plugins.kotlin.formatter.ktfmt",
            displayName = "ktfmt",
            description = "Format Kotlin files using ktfmt",
            fileExtensions = setOf("kt", "kts"),
            command = "ktfmt",
            argsBuilder = { tempFile, _ -> listOf(tempFile.absolutePath) }
        )

        context.register(
            point = UiExtensionPoints.STATUS_BAR_ITEM,
            extension = object : StatusBarItemProvider {
                override val id: String = "org.cosmicide.plugins.kotlin.statusBar"
                override val displayName: String = "Kotlin Status"
                override fun observeItem(ctx: StatusBarContext) = flowOf(
                    ctx.activeFile?.takeIf {
                        it.extension.equals("kt", true) || it.extension.equals("kts", true)
                    }?.let {
                        val enabled = context.settings.getBoolean(KEY_ENABLE_LSP, true)
                        StatusBarItem(
                            id = id,
                            text = if (enabled) "Kotlin LSP" else "Kotlin (LSP off)",
                            tooltip = "Kotlin Language Server status",
                            icon = "code",
                            tone = if (enabled) StatusBarTone.ACCENT else StatusBarTone.NEUTRAL,
                            alignment = StatusBarAlignment.END,
                            priority = 50
                        )
                    }
                )
            }
        )

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.kotlin.settings",
            label = "Kotlin (Kotlin LSP)",
            description = "Configure JetBrains Kotlin Language Server memory, startup flags, and editor hints"
        ) {
            section("Language Server (Kotlin LSP)") {
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_ENABLE_LSP,
                        title = "Enable Kotlin language server",
                        summary = "Provide diagnostics, completion, and navigation via Kotlin LSP",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = KEY_LSP_HEAP_MB,
                        title = "Kotlin LSP max heap size",
                        summary = "Maximum JVM memory (-Xmx) allocated to Kotlin LSP",
                        defaultValue = 1024,
                        minValue = 512,
                        maxValue = 4096,
                        step = 256,
                        unitSuffix = " MB"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = KEY_LSP_ARGS,
                        title = "Extra LSP startup arguments",
                        summary = "Additional arguments appended after --stdio for new Kotlin LSP sessions",
                        defaultValue = "",
                        placeholder = "e.g. --multi-client"
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_INLAY_HINTS,
                        title = "Type & parameter inlay hints",
                        summary = "Display inline type and parameter hints in Kotlin files",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = KEY_SIGNATURE_HELP,
                        title = "Signature help",
                        summary = "Show function parameter info popups while typing",
                        defaultValue = true
                    )
                )
            }
            section("Compilation") {
                add(
                    PluginSettingSpec.Choice(
                        key = KEY_JVM_TARGET,
                        title = "Kotlin JVM target",
                        summary = "Target JVM bytecode version for standalone Kotlin tasks",
                        defaultValue = "auto",
                        options = listOf(
                            PluginSettingSpec.ChoiceOption("auto", "Default", "Use project or compiler default"),
                            PluginSettingSpec.ChoiceOption("17", "JVM 17", "Compile targeting JVM 17"),
                            PluginSettingSpec.ChoiceOption("21", "JVM 21", "Compile targeting JVM 21")
                        )
                    )
                )
            }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.kotlin.commands",
            displayName = "Kotlin Commands",
            description = "Install Kotlin LSP and configure startup arguments"
        ) {
            listOf(
                IdeCommand(
                    id = "org.cosmicide.plugins.kotlin.cmd.installLsp",
                    title = "Install Kotlin LSP",
                    category = "Kotlin",
                    description = "Download or link JetBrains Kotlin Language Server"
                ) { ctx ->
                    val project = ctx.project ?: return@IdeCommand
                    val terminal = context.services.get(IdeServices.TERMINAL)
                    val action = setupActions.first()
                    terminal?.openTerminal(
                        title = action.label,
                        workingDirectory = project.root,
                        command = "sh",
                        arguments = listOf("-c", action.command)
                    )
                },
                IdeCommand(
                    id = "org.cosmicide.plugins.kotlin.cmd.editArgs",
                    title = "Kotlin: Edit LSP Startup Arguments",
                    category = "Kotlin",
                    description = "Configure extra arguments passed after --stdio"
                ) {
                    val ui = context.services.get(IdeServices.USER_INTERACTION) ?: return@IdeCommand
                    val current = context.settings.getString(KEY_LSP_ARGS, "")
                    val updated = ui.promptInput(
                        title = "Kotlin LSP Startup Arguments",
                        message = "Extra flags appended after --stdio (applied to new sessions):",
                        initialValue = current,
                        placeholder = "--multi-client"
                    ) ?: return@IdeCommand
                    context.settings.putString(KEY_LSP_ARGS, updated.trim())
                    ui.notify("Saved Kotlin LSP startup arguments", NotificationSeverity.SUCCESS)
                }
            )
        }
    }

    companion object {
        const val KEY_ENABLE_LSP = "enableLsp"
        const val KEY_LSP_HEAP_MB = "kotlinLspHeapMb"
        const val KEY_LSP_ARGS = "kotlinLspArgs"
        const val KEY_INLAY_HINTS = "enableInlayHints"
        const val KEY_SIGNATURE_HELP = "enableSignatureHelp"
        const val KEY_JVM_TARGET = "kotlinJvmTarget"
    }
}

private class KotlinLspServerProvider(
    private val processes: ToolProcessService,
    private val context: PluginContext,
    private val pluginDir: String
) : LspServerProvider {
    override val id: String = "org.cosmicide.plugins.kotlin.lsp"
    override val displayName: String = "Kotlin Language Server"
    override val description: String = "Kotlin editing powered by JetBrains Kotlin Language Server"
    override val priority: Int = 350

    override fun supports(request: LspServerRequest): Boolean {
        return context.settings.getBoolean(KotlinPlugin.KEY_ENABLE_LSP, true) && (
            request.extension.equals("kt", ignoreCase = true) ||
                request.extension.equals("kts", ignoreCase = true)
            )
    }

    override fun createDefinition(request: LspServerRequest): LspServerDefinition {
        val jvmTarget = context.settings.getString(KotlinPlugin.KEY_JVM_TARGET, "auto")
            .takeIf { it != "auto" && it.isNotBlank() }
        val initOptions = jvmTarget?.let { mapOf("jvmTarget" to it) }
        return LspServerDefinition(
            id = id,
            fileExtensions = setOf("kt", "kts"),
            displayName = "Kotlin LSP",
            connectionFactory = { req ->
                KotlinLspConnection(processes, req, context, pluginDir, context.logger)
            },
            initializationOptions = initOptions,
            enableInlayHints = context.settings.getBoolean(KotlinPlugin.KEY_INLAY_HINTS, true),
            enableSignatureHelp = context.settings.getBoolean(KotlinPlugin.KEY_SIGNATURE_HELP, true),
            initializationTimeoutMillis = 120_000
        )
    }
}

private class KotlinLspConnection(
    private val processes: ToolProcessService,
    private val request: LspServerRequest,
    private val context: PluginContext,
    private val pluginDir: String,
    private val logger: PluginLogger
) : LspServerConnection {

    @Volatile
    private var process: Process? = null

    @Synchronized
    override fun start() {
        check(process == null) { "Kotlin LSP connection has already started" }

        val homeFallback = System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { home ->
            listOf(
                File(home, ".local/share/cosmicide/kotlin/kotlin-lsp/kotlin-lsp"),
                File(home, ".local/share/cosmicide/kotlin/kotlin-lsp/bin/kotlin-lsp")
            )
        }.orEmpty()
        val candidates = listOf(
            File(pluginDir, "kotlin-lsp/kotlin-lsp"),
            File(pluginDir, "kotlin-lsp/bin/kotlin-lsp")
        ) + homeFallback
        val executable = candidates.firstOrNull { it.canExecute() }?.absolutePath ?: "kotlin-lsp"
        val extraArgs = context.settings.getString(KotlinPlugin.KEY_LSP_ARGS, "")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        val heapMb = context.settings.getInt(KotlinPlugin.KEY_LSP_HEAP_MB, 1024).coerceIn(512, 4096)

        process = processes.start(
            request = CommandRequest(
                command = executable,
                arguments = listOf("--stdio") + extraArgs,
                workingDirectory = request.project.root,
                environment = mapOf(
                    "JAVA_OPTS" to "-Xmx${heapMb}m",
                    "COSMIC_PROJECT_ROOT" to request.project.root.absolutePath
                )
            ),
            redirectErrorStream = false
        ).also { proc ->
            thread(isDaemon = true, name = "kotlin-lsp-stderr") {
                runCatching {
                    proc.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { logger.debug(it) }
                    }
                }
            }
            logger.info("Kotlin LSP started for ${request.project.name}")
        }
    }

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "Kotlin LSP not started" }.outputStream

    override val inputStream: InputStream
        get() = checkNotNull(process) { "Kotlin LSP not started" }.inputStream

    override val isClosed: Boolean
        get() = process?.isAlive != true

    @Synchronized
    override fun close() {
        val current = process ?: return
        process = null
        runCatching { current.outputStream.close() }
        runCatching { current.inputStream.close() }
        runCatching { current.errorStream.close() }
        if (current.isAlive) {
            val exited = runCatching { current.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited && current.isAlive) {
                current.destroy()
                if (runCatching { !current.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true) && current.isAlive) {
                    current.destroyForcibly()
                }
            }
        }
    }
}
