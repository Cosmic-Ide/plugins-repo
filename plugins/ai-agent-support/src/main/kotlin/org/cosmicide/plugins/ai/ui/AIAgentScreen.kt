package org.cosmicide.plugins.ai.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.cosmicide.mcp.McpClientService
import org.cosmicide.mcp.McpConnectionState
import org.cosmicide.plugins.ai.engine.AcpClient
import org.cosmicide.plugins.ai.engine.ByokAgentEngine
import org.cosmicide.plugins.ai.model.AgentRunMode
import org.cosmicide.plugins.ai.model.ChatMessage
import org.cosmicide.plugins.ai.model.ChatRole
import org.cosmicide.plugins.ai.model.ChatSession
import org.cosmicide.plugins.ai.model.LlmProviderType
import org.cosmicide.plugins.ai.model.PendingAgentPermission
import org.cosmicide.plugins.ai.model.ToolCallRecord
import org.cosmicide.plugins.ai.settings.AISettingsStore
import org.cosmicide.project.Project
import org.cosmicide.ui.LocalPluginScreenScope
import org.cosmicide.ui.PluginMarkdownView
import org.cosmicide.workspace.WorkspaceService
import java.io.File
import java.util.UUID

class AIAgentController(
    private val settingsStore: AISettingsStore,
    private val byokEngine: ByokAgentEngine,
    private val acpClient: AcpClient,
    private val workspace: WorkspaceService?
) {
    val queuedPrompts = MutableStateFlow<String?>(null)

    fun queuePrompt(prompt: String) {
        queuedPrompts.value = prompt
    }

    fun consumeQueuedPrompt(): String? {
        val v = queuedPrompts.value
        queuedPrompts.value = null
        return v
    }
}

private data class SlashCommandSpec(
    val command: String,
    val description: String,
    val insertOnly: Boolean = false
)

private val BUILTIN_SLASH_COMMANDS = listOf(
    SlashCommandSpec("/explain", "Explain the active file or selection"),
    SlashCommandSpec("/fix", "Inspect and fix open editor diagnostics"),
    SlashCommandSpec("/refactor", "Refactor the active selection or file cleanly"),
    SlashCommandSpec("/review", "Review the active file for bugs and edge cases"),
    SlashCommandSpec("/tests", "Generate unit tests for the active file"),
    SlashCommandSpec("/model ", "Switch BYOK model ID (e.g. /model gpt-4o)", insertOnly = true),
    SlashCommandSpec("/mcp", "List connected MCP servers and available tools"),
    SlashCommandSpec("/new", "Start a new chat session"),
    SlashCommandSpec("/clear", "Clear messages in the current chat"),
    SlashCommandSpec("/help", "Show available slash commands")
)

private fun curatedModelsFor(type: LlmProviderType): List<String> = when (type) {
    LlmProviderType.OPENAI -> listOf("gpt-4o", "gpt-4.1", "o3-mini", "gpt-4o-mini")
    LlmProviderType.ANTHROPIC -> listOf("claude-sonnet-4-20250514", "claude-opus-4-20250514", "claude-3-5-haiku-20241022")
    LlmProviderType.GEMINI -> listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash")
    LlmProviderType.OPENROUTER -> listOf("anthropic/claude-sonnet-4", "openai/gpt-4o", "google/gemini-2.5-pro", "deepseek/deepseek-r1")
    LlmProviderType.OLLAMA -> listOf("qwen2.5-coder", "llama3.2", "deepseek-r1", "codellama")
    LlmProviderType.CUSTOM_OPENAI -> emptyList()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AIAgentScreen(
    project: Project?,
    activeFile: File?,
    settingsStore: AISettingsStore,
    byokEngine: ByokAgentEngine,
    acpClient: AcpClient,
    workspace: WorkspaceService?,
    mcpClient: McpClientService?,
    controller: AIAgentController,
    embeddedInTab: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val screenScope = LocalPluginScreenScope.current

    val mode by settingsStore.activeMode.collectAsState()
    val byokProfiles by settingsStore.byokProfiles.collectAsState()
    val acpProfiles by settingsStore.acpProfiles.collectAsState()
    val activeByokId by settingsStore.activeByokId.collectAsState()
    val activeAcpId by settingsStore.activeAcpId.collectAsState()
    val approvalPolicy by settingsStore.approvalPolicy.collectAsState()
    val mcpServers by (mcpClient?.servers ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val queuedPrompt by controller.queuedPrompts.collectAsState()

    val connectedServers = mcpServers.filter { it.state == McpConnectionState.CONNECTED }

    var mcpPrompts by remember { mutableStateOf<List<SlashCommandSpec>>(emptyList()) }
    LaunchedEffect(connectedServers.size) {
        if (mcpClient != null && connectedServers.isNotEmpty()) {
            val loaded = mutableListOf<SlashCommandSpec>()
            connectedServers.forEach { srv ->
                mcpClient.listPrompts(srv.config.id).getOrNull()?.forEach { p ->
                    loaded += SlashCommandSpec(
                        command = "/mcp:${srv.config.id}:${p.name}",
                        description = "[MCP: ${srv.config.name}] ${p.description ?: p.name}"
                    )
                }
            }
            mcpPrompts = loaded
        } else {
            mcpPrompts = emptyList()
        }
    }

    var sessions by remember(project?.root?.absolutePath) {
        mutableStateOf(
            settingsStore.loadSessions(project?.root).ifEmpty {
                listOf(ChatSession(id = UUID.randomUUID().toString(), title = "New Chat"))
            }
        )
    }
    var activeSessionId by remember(project?.root?.absolutePath) {
        mutableStateOf(sessions.last().id)
    }
    val currentSession = sessions.firstOrNull { it.id == activeSessionId } ?: sessions.last()

    var inputText by remember { mutableStateOf("") }
    var isRunning by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var streamingText by remember { mutableStateOf("") }
    var streamingThinking by remember { mutableStateOf("") }
    val streamingTools = remember { mutableStateListOf<ToolCallRecord>() }
    var pendingPermission by remember { mutableStateOf<PendingAgentPermission?>(null) }

    var includeActiveFile by remember { mutableStateOf(false) }
    var includeSelection by remember { mutableStateOf(false) }
    var includeDiagnostics by remember { mutableStateOf(false) }

    var showSessionMenu by remember { mutableStateOf(false) }
    var showProjectMenu by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showComposerMenu by remember { mutableStateOf(false) }

    val availableProjects = remember(embeddedInTab, project?.root?.absolutePath) {
        if (!embeddedInTab) workspace?.listProjects().orEmpty() else emptyList()
    }

    val listState = rememberLazyListState()

    fun updateSessionMessages(updated: List<ChatMessage>) {
        val nextTitle = if (currentSession.title == "New Chat") {
            updated.firstOrNull { it.role == ChatRole.USER }?.text?.take(32)?.ifBlank { "Chat" } ?: "New Chat"
        } else currentSession.title
        sessions = sessions.map { s ->
            if (s.id == currentSession.id) {
                s.copy(title = nextTitle, messages = updated, updatedAtMs = System.currentTimeMillis())
            } else s
        }
        settingsStore.saveSessions(project?.root, sessions)
    }

    fun appendSystemMessage(text: String) {
        val msg = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.SYSTEM,
            text = text
        )
        updateSessionMessages(currentSession.messages + msg)
    }

    fun startNewSession() {
        val newSession = ChatSession(id = UUID.randomUUID().toString(), title = "New Chat")
        sessions = sessions + newSession
        activeSessionId = newSession.id
        settingsStore.saveSessions(project?.root, sessions)
    }

    fun deleteSession(sessionId: String) {
        val remaining = sessions.filterNot { it.id == sessionId }.ifEmpty {
            listOf(ChatSession(id = UUID.randomUUID().toString(), title = "New Chat"))
        }
        sessions = remaining
        if (activeSessionId == sessionId) {
            activeSessionId = remaining.last().id
        }
        settingsStore.saveSessions(project?.root, remaining)
    }

    fun submitPrompt(rawPrompt: String) {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty() || isRunning) return

        if (trimmed.startsWith("/")) {
            val parts = trimmed.split(" ", limit = 2)
            val cmd = parts[0].lowercase()
            val arg = parts.getOrNull(1)?.trim().orEmpty()
            when (cmd) {
                "/new" -> {
                    inputText = ""
                    startNewSession()
                    return
                }
                "/clear" -> {
                    inputText = ""
                    updateSessionMessages(emptyList())
                    return
                }
                "/help" -> {
                    inputText = ""
                    val helpText = (BUILTIN_SLASH_COMMANDS + mcpPrompts).joinToString("\n") {
                        "- `${it.command.trim()}` — ${it.description}"
                    }
                    appendSystemMessage("Available commands:\n$helpText")
                    return
                }
                "/mcp" -> {
                    inputText = ""
                    val summary = if (connectedServers.isEmpty()) {
                        "No external MCP servers connected. Configure servers in Settings > Extensions > MCP."
                    } else {
                        connectedServers.joinToString("\n") {
                            "- ${it.config.name} (${it.toolsCount} tools, ${it.resourcesCount} resources)"
                        }
                    }
                    appendSystemMessage("Connected MCP Servers:\n$summary")
                    return
                }
                "/model" -> {
                    inputText = ""
                    if (arg.isBlank()) {
                        showModelPicker = true
                    } else {
                        val active = settingsStore.activeByokProfile()
                        if (active != null) {
                            settingsStore.setActiveMode(AgentRunMode.BYOK)
                            settingsStore.saveByokProfile(active.copy(model = arg))
                            appendSystemMessage("Switched ${active.name} model to `$arg`.")
                        }
                    }
                    return
                }
            }
        }

        val expandedPrompt = when {
            trimmed.equals("/explain", ignoreCase = true) ->
                "Explain ${activeFile?.name ?: "the active file"} and the current selection clearly."
            trimmed.equals("/fix", ignoreCase = true) ->
                "Inspect ide_get_diagnostics and fix all errors in the open files."
            trimmed.equals("/refactor", ignoreCase = true) ->
                "Suggest and apply a clean refactoring for the active selection or ${activeFile?.name ?: "active file"}."
            trimmed.equals("/review", ignoreCase = true) ->
                "Review ${activeFile?.name ?: "the active file"} for bugs, edge cases, and improvements."
            trimmed.equals("/tests", ignoreCase = true) ->
                "Write unit tests for ${activeFile?.name ?: "the active file"}."
            else -> trimmed
        }

        val contextPrefix = buildString {
            if (includeActiveFile && activeFile != null) {
                appendLine("[Active file: ${activeFile.name}]")
            }
            if (includeSelection) {
                val sel = workspace?.getActiveSelection()
                if (sel != null && sel.selectedText.isNotBlank()) {
                    appendLine("[Selected code in ${sel.file.name} L${sel.startLine + 1}-L${sel.endLine + 1}:]")
                    appendLine("```\n${sel.selectedText}\n```")
                }
            }
            if (includeDiagnostics) {
                val diags = workspace?.getDiagnostics(null).orEmpty()
                if (diags.isNotEmpty()) {
                    appendLine("[Current Diagnostics:]")
                    diags.take(15).forEach { d ->
                        appendLine("- ${d.file.name}:${d.startLine + 1} [${d.severity}] ${d.message}")
                    }
                }
            }
        }

        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            text = trimmed
        )
        val historyBefore = currentSession.messages
        val withUser = historyBefore + userMsg
        updateSessionMessages(withUser)
        inputText = ""
        streamingText = ""
        streamingThinking = ""
        streamingTools.clear()
        isRunning = true

        activeJob = scope.launch {
            try {
                val resolvedPrompt = if (expandedPrompt.startsWith("/mcp:") && mcpClient != null) {
                    val segs = expandedPrompt.removePrefix("/mcp:").split(":", limit = 2)
                    if (segs.size == 2) {
                        val res = mcpClient.getPrompt(segs[0], segs[1].substringBefore(" "), emptyMap())
                        res.getOrNull()?.messages?.joinToString("\n") {
                            (it.content as? org.cosmicide.mcp.McpContent.Text)?.text.orEmpty()
                        }?.ifBlank { expandedPrompt } ?: expandedPrompt
                    } else expandedPrompt
                } else expandedPrompt

                val finalPrompt = if (contextPrefix.isNotBlank()) "$contextPrefix\n$resolvedPrompt" else resolvedPrompt

                if (mode == AgentRunMode.BYOK) {
                    val profile = settingsStore.activeByokProfile()
                        ?: error("No BYOK provider configured")
                    val assistantMsg = byokEngine.runTurn(
                        profile = profile,
                        project = project,
                        history = historyBefore,
                        userPrompt = finalPrompt,
                        approvalPolicy = approvalPolicy,
                        onAssistantUpdate = { t, th, tools ->
                            streamingText = t
                            streamingThinking = th
                            streamingTools.clear()
                            streamingTools.addAll(tools)
                        },
                        onRequestPermission = { perm ->
                            pendingPermission = perm
                        }
                    )
                    updateSessionMessages(withUser + assistantMsg)
                } else {
                    val proj = project ?: error("Open a project before launching an ACP CLI agent.")
                    val profile = settingsStore.activeAcpProfile()
                        ?: error("No ACP agent profile configured")
                    val textBuf = StringBuilder()
                    val thoughtBuf = StringBuilder()
                    acpClient.prompt(
                        profile = profile,
                        project = proj,
                        promptText = finalPrompt,
                        approvalPolicy = approvalPolicy,
                        onText = { chunk ->
                            textBuf.append(chunk)
                            streamingText = textBuf.toString()
                        },
                        onThought = { chunk ->
                            thoughtBuf.append(chunk)
                            streamingThinking = thoughtBuf.toString()
                        },
                        onTool = { rec ->
                            scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                val idx = streamingTools.indexOfFirst { it.id == rec.id }
                                if (idx >= 0) streamingTools[idx] = rec else streamingTools += rec
                            }
                        },
                        onPermission = { perm ->
                            pendingPermission = perm
                        }
                    )
                    val assistantMsg = ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatRole.ASSISTANT,
                        text = textBuf.toString().ifBlank { "(Completed)" },
                        thinking = thoughtBuf.toString(),
                        toolCalls = streamingTools.toList()
                    )
                    updateSessionMessages(withUser + assistantMsg)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                val errMsg = ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatRole.SYSTEM,
                    text = "Error: ${e.message ?: e::class.simpleName}"
                )
                updateSessionMessages(withUser + errMsg)
            } finally {
                pendingPermission = null
                streamingText = ""
                streamingThinking = ""
                streamingTools.clear()
                isRunning = false
            }
        }
    }

    LaunchedEffect(queuedPrompt) {
        val next = controller.consumeQueuedPrompt()
        if (!next.isNullOrBlank()) {
            submitPrompt(next)
        }
    }

    LaunchedEffect(currentSession.messages.size, streamingText.length) {
        val total = currentSession.messages.size + if (isRunning) 1 else 0
        if (total > 0) {
            try { listState.animateScrollToItem(total - 1) } catch (_: Throwable) {}
        }
    }

    val allSlashCommands = remember(mcpPrompts) { BUILTIN_SLASH_COMMANDS + mcpPrompts }
    val matchingSlash = remember(inputText, allSlashCommands) {
        if (!inputText.startsWith("/") || inputText.contains('\n')) {
            emptyList()
        } else {
            val q = inputText.lowercase()
            allSlashCommands.filter { it.command.lowercase().startsWith(q) }
        }
    }

    val activeModelLabel = if (mode == AgentRunMode.BYOK) {
        val p = byokProfiles.firstOrNull { it.id == activeByokId } ?: byokProfiles.firstOrNull()
        p?.model ?: "Model"
    } else {
        val p = acpProfiles.firstOrNull { it.id == activeAcpId } ?: acpProfiles.firstOrNull()
        p?.name ?: "Agent"
    }

    val bodyContent: @Composable (Modifier) -> Unit = { containerModifier ->
        Column(modifier = containerModifier.fillMaxSize()) {
            if (embeddedInTab) {
                // Single compact header bar for Editor tab (no extra TopAppBar padding)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SessionSwitcherAnchor(
                                currentSession = currentSession,
                                sessions = sessions,
                                subtitle = "${sessions.size} chat${if (sessions.size == 1) "" else "s"}",
                                expanded = showSessionMenu,
                                onExpandedChange = { showSessionMenu = it },
                                onSelectSession = { activeSessionId = it },
                                onDeleteSession = { deleteSession(it) }
                            )
                        }
                        AssistChip(
                            onClick = { showModelPicker = true },
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = activeModelLabel,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 120.dp)
                                    )
                                    Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp))
                                }
                            }
                        )
                        IconButton(onClick = { startNewSession() }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.Add, contentDescription = "New Chat", modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = { screenScope?.navigateToPluginScreen("ai_settings", emptyMap()) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Rounded.Settings, contentDescription = "AI Settings", modifier = Modifier.size(20.dp))
                        }
                    }
                }
            } else {
                // Standalone screen switcher strip (Project + Model + MCP)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box {
                            AssistChip(
                                onClick = { showProjectMenu = true },
                                label = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(project?.name ?: "Select Project", maxLines = 1)
                                        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp))
                                    }
                                }
                            )
                            DropdownMenu(
                                expanded = showProjectMenu,
                                onDismissRequest = { showProjectMenu = false }
                            ) {
                                if (availableProjects.isEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text("No projects found") },
                                        onClick = { showProjectMenu = false }
                                    )
                                } else {
                                    availableProjects.forEach { proj ->
                                        DropdownMenuItem(
                                            text = { Text(proj.name) },
                                            trailingIcon = if (proj.root.absolutePath == project?.root?.absolutePath) {
                                                { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }
                                            } else null,
                                            onClick = {
                                                workspace?.selectProject(proj)
                                                showProjectMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        AssistChip(
                            onClick = { showModelPicker = true },
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${if (mode == AgentRunMode.BYOK) "BYOK" else "ACP"} • $activeModelLabel", maxLines = 1)
                                    Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp))
                                }
                            }
                        )

                        AssistChip(
                            onClick = { submitPrompt("/mcp") },
                            label = { Text("MCP: ${connectedServers.size}") }
                        )
                    }
                }
            }

            // Messages Feed
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (currentSession.messages.isEmpty() && !isRunning) {
                    item {
                        WelcomeCard(
                            mode = mode,
                            onQuickPrompt = { submitPrompt(it) }
                        )
                    }
                }

                items(currentSession.messages, key = { it.id }) { msg ->
                    ChatMessageItem(
                        message = msg,
                        projectRoot = project?.root
                    )
                }

                if (isRunning) {
                    item {
                        ChatMessageItem(
                            message = ChatMessage(
                                id = "streaming",
                                role = ChatRole.ASSISTANT,
                                text = streamingText.ifBlank { "Thinking…" },
                                thinking = streamingThinking,
                                toolCalls = streamingTools.toList()
                            ),
                            projectRoot = project?.root,
                            isStreaming = true
                        )
                    }
                }
            }

            // Inline permission prompt
            pendingPermission?.let { perm ->
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(perm.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(perm.detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            perm.options.forEach { opt ->
                                if (opt.isDestructive) {
                                    OutlinedButton(onClick = {
                                        pendingPermission = null
                                        perm.onRespond(opt.optionId)
                                    }) { Text(opt.label) }
                                } else {
                                    Button(onClick = {
                                        pendingPermission = null
                                        perm.onRespond(opt.optionId)
                                    }) { Text(opt.label) }
                                }
                            }
                        }
                    }
                }
            }

            // Slash Command Autocomplete Popup
            AnimatedVisibility(visible = matchingSlash.isNotEmpty()) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 4.dp)
                    ) {
                        matchingSlash.forEach { spec ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (spec.insertOnly) {
                                            inputText = spec.command
                                        } else {
                                            submitPrompt(spec.command)
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = spec.command.trim(),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = spec.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Active attachments strip (only visible when at least one attachment is active)
            if (includeActiveFile || includeSelection || includeDiagnostics) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (includeActiveFile) {
                        InputChip(
                            selected = true,
                            onClick = { includeActiveFile = false },
                            label = { Text(activeFile?.name ?: "File") },
                            trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(14.dp)) }
                        )
                    }
                    if (includeSelection) {
                        InputChip(
                            selected = true,
                            onClick = { includeSelection = false },
                            label = { Text("Selection") },
                            trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(14.dp)) }
                        )
                    }
                    if (includeDiagnostics) {
                        InputChip(
                            selected = true,
                            onClick = { includeDiagnostics = false },
                            label = { Text("Diagnostics") },
                            trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(14.dp)) }
                        )
                    }
                }
            }

            // Simplified Google Messages-style Composer with '+' popup to the left of Send
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        if (inputText.isEmpty()) {
                            Text(
                                text = "Ask AI or type / for commands…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        BasicTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                // Popup menu button on the left of Send
                Box {
                    FilledTonalIconButton(
                        onClick = { showComposerMenu = true },
                        shape = CircleShape,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Attach & Commands")
                    }
                    DropdownMenu(
                        expanded = showComposerMenu,
                        onDismissRequest = { showComposerMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Attach ${activeFile?.name ?: "Active File"}") },
                            trailingIcon = if (includeActiveFile) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }
                            } else null,
                            onClick = {
                                includeActiveFile = !includeActiveFile
                                showComposerMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Attach Selection") },
                            trailingIcon = if (includeSelection) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }
                            } else null,
                            onClick = {
                                includeSelection = !includeSelection
                                showComposerMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Attach Diagnostics") },
                            trailingIcon = if (includeDiagnostics) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }
                            } else null,
                            onClick = {
                                includeDiagnostics = !includeDiagnostics
                                showComposerMenu = false
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Slash Commands (/)") },
                            onClick = {
                                inputText = "/"
                                showComposerMenu = false
                            }
                        )
                        if (currentSession.messages.isNotEmpty() && !isRunning) {
                            DropdownMenuItem(
                                text = { Text("Clear Chat") },
                                trailingIcon = { Icon(Icons.Rounded.Delete, null, Modifier.size(16.dp)) },
                                onClick = {
                                    updateSessionMessages(emptyList())
                                    showComposerMenu = false
                                }
                            )
                        }
                    }
                }

                if (isRunning) {
                    FilledIconButton(
                        onClick = {
                            scope.launch {
                                if (mode == AgentRunMode.ACP) acpClient.cancelTurn()
                                activeJob?.cancel()
                            }
                        },
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Stop")
                    }
                } else {
                    FilledIconButton(
                        onClick = { submitPrompt(inputText) },
                        enabled = inputText.isNotBlank(),
                        shape = CircleShape,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send")
                    }
                }
            }
        }
    }

    if (embeddedInTab) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            bodyContent(Modifier)
        }
    } else {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        if (screenScope != null) {
                            IconButton(onClick = { screenScope.navigateBack() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                    },
                    title = {
                        SessionSwitcherAnchor(
                            currentSession = currentSession,
                            sessions = sessions,
                            subtitle = project?.name ?: "Select a project below",
                            expanded = showSessionMenu,
                            onExpandedChange = { showSessionMenu = it },
                            onSelectSession = { activeSessionId = it },
                            onDeleteSession = { deleteSession(it) }
                        )
                    },
                    actions = {
                        IconButton(onClick = { startNewSession() }) {
                            Icon(Icons.Rounded.Add, contentDescription = "New Chat")
                        }
                        IconButton(onClick = {
                            screenScope?.navigateToPluginScreen("ai_settings", emptyMap())
                        }) {
                            Icon(Icons.Rounded.Settings, contentDescription = "AI Settings")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    )
                )
            }
        ) { innerPadding ->
            bodyContent(Modifier.padding(innerPadding))
        }
    }

    if (showModelPicker) {
        ModelAndAgentPickerDialog(
            mode = mode,
            byokProfiles = byokProfiles,
            acpProfiles = acpProfiles,
            activeByokId = activeByokId,
            activeAcpId = activeAcpId,
            onSelectByok = { profile, customModel ->
                settingsStore.setActiveMode(AgentRunMode.BYOK)
                settingsStore.setActiveByokId(profile.id)
                if (customModel != null && customModel.isNotBlank()) {
                    settingsStore.saveByokProfile(profile.copy(model = customModel.trim()))
                }
                showModelPicker = false
            },
            onSelectAcp = { profile ->
                settingsStore.setActiveMode(AgentRunMode.ACP)
                settingsStore.setActiveAcpId(profile.id)
                showModelPicker = false
            },
            onOpenSettings = {
                showModelPicker = false
                screenScope?.navigateToPluginScreen("ai_settings", emptyMap())
            },
            onDismiss = { showModelPicker = false }
        )
    }
}

@Composable
private fun WelcomeCard(
    mode: AgentRunMode,
    onQuickPrompt: (String) -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Cosmic AI Coding Agent",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (mode == AgentRunMode.BYOK) {
                    "BYOK mode with workspace, diagnostics, diff approval, and MCP tools."
                } else {
                    "ACP CLI mode, pre-wired with Cosmic IDE's MCP server."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AssistChip(onClick = { onQuickPrompt("/explain") }, label = { Text("Explain active file") })
                AssistChip(onClick = { onQuickPrompt("/fix") }, label = { Text("Fix diagnostics") })
                AssistChip(onClick = { onQuickPrompt("/review") }, label = { Text("Review code") })
                AssistChip(onClick = { onQuickPrompt("/help") }, label = { Text("/help") })
            }
        }
    }
}

@Composable
private fun ChatMessageItem(
    message: ChatMessage,
    projectRoot: File?,
    isStreaming: Boolean = false
) {
    when (message.role) {
        ChatRole.USER -> {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.CenterEnd
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.widthIn(max = 520.dp)
                ) {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
        }
        ChatRole.SYSTEM -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                PluginMarkdownView(
                    content = message.text,
                    rootDir = projectRoot,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }
        ChatRole.ASSISTANT -> {
            var showThinking by remember { mutableStateOf(false) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (message.thinking.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showThinking = !showThinking }
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Reasoning",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Icon(
                                    imageVector = if (showThinking) {
                                        Icons.Rounded.KeyboardArrowUp
                                    } else {
                                        Icons.Rounded.KeyboardArrowDown
                                    },
                                    contentDescription = "Toggle reasoning",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (showThinking) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = message.thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                if (message.toolCalls.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        message.toolCalls.forEach { tc ->
                            ToolCallCard(tc)
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PluginMarkdownView(
                            content = message.text,
                            rootDir = projectRoot
                        )
                        if (isStreaming) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallCard(tc: ToolCallRecord) {
    var expanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (!tc.completed) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (tc.isError) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.primary
                                )
                        )
                    }
                    Text(
                        text = tc.name,
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = if (tc.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Expand tool details",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            if (expanded) {
                if (tc.argumentsJson.isNotBlank() && tc.argumentsJson != "{}") {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Args: ${tc.argumentsJson}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (tc.output.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = tc.output.take(1200),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelAndAgentPickerDialog(
    mode: AgentRunMode,
    byokProfiles: List<org.cosmicide.plugins.ai.model.ByokProfile>,
    acpProfiles: List<org.cosmicide.plugins.ai.model.AcpAgentProfile>,
    activeByokId: String,
    activeAcpId: String,
    onSelectByok: (org.cosmicide.plugins.ai.model.ByokProfile, String?) -> Unit,
    onSelectAcp: (org.cosmicide.plugins.ai.model.AcpAgentProfile) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedTab by remember { mutableStateOf(mode) }
    val currentByok = byokProfiles.firstOrNull { it.id == activeByokId } ?: byokProfiles.firstOrNull()
    var customModel by remember(currentByok?.id) { mutableStateOf(currentByok?.model.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(0.8f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text("Switch Model or Agent") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedTab == AgentRunMode.BYOK,
                        onClick = { selectedTab = AgentRunMode.BYOK },
                        label = { Text("BYOK Models") }
                    )
                    FilterChip(
                        selected = selectedTab == AgentRunMode.ACP,
                        onClick = { selectedTab = AgentRunMode.ACP },
                        label = { Text("ACP CLI Agents") }
                    )
                }

                if (selectedTab == AgentRunMode.BYOK) {
                    byokProfiles.forEach { profile ->
                        val selected = profile.id == activeByokId
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectByok(profile, null) }
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${profile.providerType.displayName} • ${profile.model}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                val presets = curatedModelsFor(profile.providerType)
                                if (selected && presets.isNotEmpty()) {
                                    Spacer(Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        presets.forEach { m ->
                                            FilterChip(
                                                selected = profile.model == m,
                                                onClick = { onSelectByok(profile, m) },
                                                label = { Text(m) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (currentByok != null) {
                        HorizontalDivider()
                        OutlinedTextField(
                            value = customModel,
                            onValueChange = { customModel = it },
                            label = { Text("Custom model ID for ${currentByok.name}") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        FilledTonalButton(
                            onClick = { onSelectByok(currentByok, customModel) },
                            enabled = customModel.isNotBlank()
                        ) {
                            Text("Apply Model")
                        }
                    }
                } else {
                    acpProfiles.forEach { profile ->
                        val selected = profile.id == activeAcpId
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectAcp(profile) }
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${profile.command} ${profile.args.joinToString(" ")}".trim(),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenSettings) { Text("Configure") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun SessionSwitcherAnchor(
    currentSession: ChatSession,
    sessions: List<ChatSession>,
    subtitle: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit
) {
    Box {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onExpandedChange(true) }
                .padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = currentSession.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(2.dp))
                Icon(
                    Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Switch session",
                    modifier = Modifier.size(16.dp)
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            sessions.reversed().forEach { sess ->
                val isCurrent = sess.id == currentSession.id
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(
                                text = sess.title,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${sess.messages.size} message${if (sess.messages.size == 1) "" else "s"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isCurrent) {
                                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
                            }
                            if (sessions.size > 1) {
                                IconButton(
                                    onClick = { onDeleteSession(sess.id) },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Delete chat", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    },
                    onClick = {
                        onSelectSession(sess.id)
                        onExpandedChange(false)
                    }
                )
            }
        }
    }
}
