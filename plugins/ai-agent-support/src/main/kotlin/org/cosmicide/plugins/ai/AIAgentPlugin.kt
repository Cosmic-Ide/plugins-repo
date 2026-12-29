package org.cosmicide.plugins.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.cosmicide.command.CommandExtensionPoints
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.IdeCommandContext
import org.cosmicide.command.IdeCommandProvider
import org.cosmicide.editor.CustomEditorTabProvider
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionContext
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.editor.EditorPreviewPresentation
import org.cosmicide.editor.EditorTextActionContext
import org.cosmicide.editor.EditorTextActionItem
import org.cosmicide.editor.EditorTextActionProvider
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.Disposable
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugin.api.storage
import org.cosmicide.plugins.ai.engine.AcpClient
import org.cosmicide.plugins.ai.engine.ByokAgentEngine
import org.cosmicide.plugins.ai.engine.LlmClients
import org.cosmicide.plugins.ai.settings.AISettingsStore
import org.cosmicide.plugins.ai.ui.AIAgentController
import org.cosmicide.plugins.ai.ui.AIAgentScreen
import org.cosmicide.plugins.ai.ui.AISettingsUi
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.ui.PluginScreenProvider
import org.cosmicide.ui.SettingsUiProvider
import org.cosmicide.ui.UiExtensionPoints
import java.io.File

class AIAgentPlugin : CosmicPlugin {

    override val setupActions: List<PluginSetupAction> = listOf(
        PluginSetupAction(
            id = "ai.install.antigravity",
            label = "Install & Sign In: Antigravity",
            command = "export PATH=\"\$HOME/.local/bin:\$PATH\" && curl -fsSL https://antigravity.google/cli/install.sh | bash && echo '' && echo 'Starting Antigravity login...' && agy",
            description = "Install Google Antigravity CLI and sign in via browser OAuth"
        ),
        PluginSetupAction(
            id = "ai.install.gemini",
            label = "Install & Sign In: Gemini CLI",
            command = "pacman -Syu --needed --noconfirm gemini-cli && echo '' && echo 'Starting Gemini CLI login...' && gemini",
            description = "Install Google Gemini CLI via pacman and sign in"
        ),
        PluginSetupAction(
            id = "ai.install.opencode",
            label = "Install & Sign In: OpenCode",
            command = "pacman -Syu --needed --noconfirm opencode && echo '' && echo 'Starting OpenCode authentication...' && opencode auth login",
            description = "Install OpenCode via pacman and configure authentication"
        ),
        PluginSetupAction(
            id = "ai.install.claude",
            label = "Install & Sign In: Claude Code",
            command = "pacman -Syu --needed --noconfirm bun && bun add -g @anthropic-ai/claude-code @zed-industries/claude-agent-acp && echo '' && echo 'Starting Claude Code login...' && claude auth login",
            description = "Install Bun, Claude Code + ACP adapter, and sign in"
        ),
        PluginSetupAction(
            id = "ai.install.codex",
            label = "Install & Sign In: Codex CLI",
            command = "pacman -Syu --needed --noconfirm bun && bun add -g @openai/codex @zed-industries/codex-acp && echo '' && echo 'Starting Codex login...' && codex login",
            description = "Install Bun, Codex CLI + ACP adapter, and sign in"
        )
    )

    private var acpClientRef: AcpClient? = null

    override fun activate(context: PluginContext) {
        val workspace = context.services.get(IdeServices.WORKSPACE)
        val commandExecution = context.services.get(IdeServices.COMMAND_EXECUTION)
        val toolProcess = context.services.get(IdeServices.TOOL_PROCESS)
        val terminalHost = context.services.get(IdeServices.TERMINAL)
        val mcpClient = context.services.get(IdeServices.MCP_CLIENT)
        val mcpServer = context.services.get(IdeServices.MCP_SERVER)

        val settingsStore = AISettingsStore(context.settings, context.storage)
        val llmClients = LlmClients()
        val byokEngine = ByokAgentEngine(
            llmClients = llmClients,
            workspace = workspace,
            commandExecution = commandExecution,
            mcpClient = mcpClient
        )
        val acpClient = toolProcess?.let {
            AcpClient(
                toolProcessService = it,
                workspace = workspace,
                commandExecution = commandExecution,
                mcpServer = mcpServer,
                mcpClient = mcpClient
            )
        }
        val effectiveAcp = acpClient ?: AcpClient(
            toolProcessService = { _, _ -> error("ToolProcessService unavailable") },
            workspace = workspace,
            commandExecution = commandExecution,
            mcpServer = mcpServer,
            mcpClient = mcpClient
        )
        acpClientRef = effectiveAcp
        val controller = AIAgentController(
            settingsStore = settingsStore,
            byokEngine = byokEngine,
            acpClient = effectiveAcp,
            workspace = workspace
        )

        context.registerDisposable(Disposable {
            acpClientRef?.close()
            acpClientRef = null
            try { llmClients.close() } catch (_: Throwable) {}
        })

        fun openAiEditorTab(project: Project) {
            val tabFile = File(project.root, ".cosmic/AI Agent")
            try {
                tabFile.parentFile?.mkdirs()
                if (!tabFile.exists()) tabFile.writeText("")
            } catch (_: Throwable) {
            }
            workspace?.openFile(tabFile)
        }

        val customEditorTab = object : CustomEditorTabProvider {
            override val id = "org.cosmicide.plugins.ai.editorTab"
            override val displayName = "AI Agent Tab"
            override val priority = 100
            override val presentation = EditorPreviewPresentation.PREVIEW_ONLY

            override fun supports(project: Project, file: File): Boolean =
                file.name == "AI Agent" && file.parentFile?.name == ".cosmic"

            @Composable
            override fun Content(project: Project, file: File, textContent: String?) {
                val activeFile = workspace?.activeFile?.collectAsState()?.value
                val nonAgentFile = activeFile?.takeUnless { supports(project, it) }
                AIAgentScreen(
                    project = project,
                    activeFile = nonAgentFile,
                    settingsStore = settingsStore,
                    byokEngine = byokEngine,
                    acpClient = effectiveAcp,
                    workspace = workspace,
                    mcpClient = mcpClient,
                    controller = controller,
                    embeddedInTab = true
                )
            }
        }
        context.registerDisposable(
            context.extensions.register(EditorExtensionPoints.CUSTOM_EDITOR_TAB_PROVIDER, customEditorTab, context.descriptor.id)
        )

        val agentScreen = object : PluginScreenProvider {
            override val id = "org.cosmicide.plugins.ai.agentScreen"
            override val screenId = "ai_agent"
            override val title = "AI Agent"

            @Composable
            override fun Content() {
                val project = workspace?.activeProject?.collectAsState()?.value
                val activeFile = workspace?.activeFile?.collectAsState()?.value
                AIAgentScreen(
                    project = project,
                    activeFile = activeFile,
                    settingsStore = settingsStore,
                    byokEngine = byokEngine,
                    acpClient = effectiveAcp,
                    workspace = workspace,
                    mcpClient = mcpClient,
                    controller = controller,
                    embeddedInTab = false
                )
            }
        }
        context.registerDisposable(
            context.extensions.register(UiExtensionPoints.PLUGIN_SCREEN, agentScreen, context.descriptor.id)
        )

        val settingsScreen = object : PluginScreenProvider {
            override val id = "org.cosmicide.plugins.ai.settingsScreen"
            override val screenId = "ai_settings"
            override val title = "AI Coding Agent Settings"

            @Composable
            override fun Content() {
                val projectRoot = workspace?.activeProject?.collectAsState()?.value?.root ?: context.storage.dataDir
                AISettingsUi(
                    settingsStore = settingsStore,
                    llmClients = llmClients,
                    terminalHost = terminalHost,
                    commandExecution = commandExecution,
                    workingDirectory = projectRoot
                )
            }
        }
        context.registerDisposable(
            context.extensions.register(UiExtensionPoints.PLUGIN_SCREEN, settingsScreen, context.descriptor.id)
        )

        val settingsProvider = object : SettingsUiProvider {
            override val id = "org.cosmicide.plugins.ai.settings"
            override val label = "AI Coding Agent"

            @Composable
            override fun Content() {
                val projectRoot = workspace?.activeProject?.collectAsState()?.value?.root ?: context.storage.dataDir
                AISettingsUi(
                    settingsStore = settingsStore,
                    llmClients = llmClients,
                    terminalHost = terminalHost,
                    commandExecution = commandExecution,
                    workingDirectory = projectRoot
                )
            }
        }
        context.registerDisposable(
            context.extensions.register(UiExtensionPoints.SETTINGS_UI, settingsProvider, context.descriptor.id)
        )

        val editorActionProvider = object : EditorActionProvider {
            override val id = "org.cosmicide.plugins.ai.editorAction"

            override fun actions(project: Project, file: File?): List<EditorAction> = listOf(
                EditorAction(
                    id = "ai.openAgent",
                    label = "AI Agent",
                    description = "Open AI Coding Agent tab in editor",
                    group = "AI"
                ) {
                    openAiEditorTab(project)
                },
                EditorAction(
                    id = "ai.openSettings",
                    label = "AI Settings",
                    description = "Configure BYOK providers and ACP CLI agents",
                    group = "AI"
                ) { ctx: EditorActionContext ->
                    ctx.navigateToPluginScreen("ai_settings", emptyMap())
                }
            )
        }
        context.registerDisposable(
            context.extensions.register(EditorExtensionPoints.EDITOR_ACTION_PROVIDER, editorActionProvider, context.descriptor.id)
        )

        val textActionProvider = object : EditorTextActionProvider {
            override val id = "org.cosmicide.plugins.ai.textActions"

            override fun textActions(context: EditorTextActionContext): List<EditorTextActionItem> {
                if (context.selectedText.isBlank()) return emptyList()
                return listOf(
                    EditorTextActionItem(
                        id = "ai.explain",
                        label = "Explain with AI"
                    ) { ctx ->
                        controller.queuePrompt(
                            "Explain this code from ${ctx.file.name}:\n\n```\n${ctx.selectedText}\n```"
                        )
                        openAiEditorTab(ctx.project)
                    },
                    EditorTextActionItem(
                        id = "ai.refactor",
                        label = "Refactor with AI"
                    ) { ctx ->
                        controller.queuePrompt(
                            "Suggest and apply a clean refactoring for this selection in ${ctx.file.name}:\n\n```\n${ctx.selectedText}\n```"
                        )
                        openAiEditorTab(ctx.project)
                    }
                )
            }
        }
        context.registerDisposable(
            context.extensions.register(EditorExtensionPoints.TEXT_ACTION_PROVIDER, textActionProvider, context.descriptor.id)
        )

        val commandProvider = object : IdeCommandProvider {
            override val id = "org.cosmicide.plugins.ai.commands"

            override fun commands(context: IdeCommandContext): List<IdeCommand> = listOf(
                IdeCommand(
                    id = "ai.openTab",
                    title = "AI: Open AI Agent Tab",
                    category = "AI"
                ) {
                    context.project?.let(::openAiEditorTab)
                },
                IdeCommand(
                    id = "ai.fixDiagnostics",
                    title = "AI: Fix Open Diagnostics",
                    category = "AI"
                ) {
                    controller.queuePrompt("Inspect ide_get_diagnostics and fix all errors in the open files.")
                    context.project?.let(::openAiEditorTab)
                },
                IdeCommand(
                    id = "ai.explainActiveFile",
                    title = "AI: Explain Active File",
                    category = "AI"
                ) {
                    val fileName = context.activeFile?.name ?: "the active file"
                    controller.queuePrompt("Read and explain $fileName.")
                    context.project?.let(::openAiEditorTab)
                }
            )
        }
        context.registerDisposable(
            context.extensions.register(CommandExtensionPoints.COMMAND_PROVIDER, commandProvider, context.descriptor.id)
        )
    }

    override fun deactivate() {
        acpClientRef?.close()
        acpClientRef = null
    }
}
