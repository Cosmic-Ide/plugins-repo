package org.cosmicide.plugins.ai.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cosmicide.mcp.McpClientService
import org.cosmicide.mcp.NamespacedMcpTool
import org.cosmicide.plugins.ai.model.ApprovalPolicy
import org.cosmicide.plugins.ai.model.ByokProfile
import org.cosmicide.plugins.ai.model.ChatMessage
import org.cosmicide.plugins.ai.model.ChatRole
import org.cosmicide.plugins.ai.model.LlmToolDefinition
import org.cosmicide.plugins.ai.model.PendingAgentPermission
import org.cosmicide.plugins.ai.model.PermissionOptionChoice
import org.cosmicide.plugins.ai.model.ToolCallRecord
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.Project
import org.cosmicide.workspace.WorkspaceService
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

class ByokAgentEngine(
    private val llmClients: LlmClients,
    private val workspace: WorkspaceService?,
    private val commandExecution: CommandExecutionService?,
    private val mcpClient: McpClientService?
) {

    suspend fun runTurn(
        profile: ByokProfile,
        project: Project?,
        history: List<ChatMessage>,
        userPrompt: String,
        approvalPolicy: ApprovalPolicy,
        onAssistantUpdate: (text: String, thinking: String, toolCalls: List<ToolCallRecord>) -> Unit,
        onRequestPermission: (PendingAgentPermission) -> Unit
    ): ChatMessage {
        val mcpTools = mcpClient?.listTools().orEmpty()
        val mcpMap = mcpTools.associateBy { it.qualifiedName }
        val allTools = builtinIdeTools() + mcpTools.map { nt ->
            LlmToolDefinition(
                name = nt.qualifiedName,
                description = "[MCP: ${nt.serverName}] ${nt.tool.description ?: nt.tool.name}",
                inputSchema = nt.tool.inputSchema
            )
        }

        val systemPrompt = buildSystemPrompt(project, mcpTools)
        val turns = mutableListOf<LlmTurnMessage>()
        history.forEach { msg ->
            when (msg.role) {
                ChatRole.USER -> turns += LlmTurnMessage.User(msg.text)
                ChatRole.ASSISTANT -> if (msg.text.isNotBlank()) turns += LlmTurnMessage.Assistant(msg.text)
                ChatRole.SYSTEM -> Unit
            }
        }
        turns += LlmTurnMessage.User(userPrompt)

        val accumulatedText = StringBuilder()
        val accumulatedThinking = StringBuilder()
        val executedTools = mutableListOf<ToolCallRecord>()

        var steps = 0
        while (steps < MAX_AGENT_STEPS) {
            steps++
            val turnText = StringBuilder()
            val turnThinking = StringBuilder()
            val response = llmClients.streamTurn(
                profile = profile,
                systemPrompt = systemPrompt,
                messages = turns,
                tools = allTools,
                onTextDelta = { chunk ->
                    turnText.append(chunk)
                    onAssistantUpdate(
                        accumulatedText.toString() + turnText.toString(),
                        accumulatedThinking.toString() + turnThinking.toString(),
                        executedTools.toList()
                    )
                },
                onThinkingDelta = { chunk ->
                    turnThinking.append(chunk)
                    onAssistantUpdate(
                        accumulatedText.toString() + turnText.toString(),
                        accumulatedThinking.toString() + turnThinking.toString(),
                        executedTools.toList()
                    )
                }
            )

            if (response.text.isNotEmpty()) {
                if (accumulatedText.isNotEmpty()) accumulatedText.append("\n\n")
                accumulatedText.append(response.text)
            }
            if (response.thinking.isNotEmpty()) {
                if (accumulatedThinking.isNotEmpty()) accumulatedThinking.append("\n")
                accumulatedThinking.append(response.thinking)
            }

            if (response.toolCalls.isEmpty()) {
                break
            }

            turns += LlmTurnMessage.Assistant(response.text, response.toolCalls)

            for (call in response.toolCalls) {
                val pendingRecord = ToolCallRecord(
                    id = call.id,
                    name = call.name,
                    argumentsJson = call.arguments.toString(),
                    completed = false
                )
                executedTools += pendingRecord
                val recordIndex = executedTools.lastIndex
                onAssistantUpdate(accumulatedText.toString(), accumulatedThinking.toString(), executedTools.toList())

                val (output, isError) = executeTool(
                    call = call,
                    project = project,
                    mcpMap = mcpMap,
                    approvalPolicy = approvalPolicy,
                    onRequestPermission = onRequestPermission
                )
                executedTools[recordIndex] = pendingRecord.copy(
                    output = output,
                    isError = isError,
                    completed = true
                )
                onAssistantUpdate(accumulatedText.toString(), accumulatedThinking.toString(), executedTools.toList())

                turns += LlmTurnMessage.ToolResult(
                    callId = call.id,
                    toolName = call.name,
                    output = output
                )
            }
        }

        return ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.ASSISTANT,
            text = accumulatedText.toString().ifBlank { "(No response)" },
            thinking = accumulatedThinking.toString(),
            toolCalls = executedTools.toList()
        )
    }

    private suspend fun executeTool(
        call: LlmToolCall,
        project: Project?,
        mcpMap: Map<String, NamespacedMcpTool>,
        approvalPolicy: ApprovalPolicy,
        onRequestPermission: (PendingAgentPermission) -> Unit
    ): Pair<String, Boolean> {
        mcpMap[call.name]?.let { nsTool ->
            if (approvalPolicy != ApprovalPolicy.AUTO_APPROVE_ALL) {
                val allowed = askPermission(
                    title = "Run MCP Tool",
                    detail = "Allow external MCP tool '${nsTool.tool.name}' on server '${nsTool.serverId}'?",
                    onRequestPermission = onRequestPermission
                )
                if (!allowed) return "User denied MCP tool '${nsTool.tool.name}'" to true
            }
            val res = mcpClient?.callTool(nsTool.serverId, nsTool.tool.name, call.arguments)
                ?: return "MCP client unavailable" to true
            return res.fold(
                onSuccess = { it.plainText() to it.isError },
                onFailure = { "MCP tool error: ${it.message}" to true }
            )
        }

        val ws = workspace ?: return "Workspace service unavailable" to true
        return when (call.name) {
            "ide_list_files" -> {
                val proj = project ?: return "No active project" to true
                val query = call.arguments["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val files = ws.findFiles(proj, nameContains = query, maxResults = 200)
                files.joinToString("\n") { relPath(proj.root, it) }.ifEmpty { "(no files)" } to false
            }
            "ide_read_file" -> {
                val proj = project ?: return "No active project" to true
                val path = call.arguments["path"]?.jsonPrimitive?.contentOrNull
                    ?: return "Missing path" to true
                val file = ws.resolveProjectFile(proj, path)
                    ?: return "Path escapes project root: $path" to true
                val text = ws.readFile(file).getOrElse { return "Read error: ${it.message}" to true }
                val startLine = call.arguments["startLine"]?.jsonPrimitive?.intOrNull
                val endLine = call.arguments["endLine"]?.jsonPrimitive?.intOrNull
                if (startLine == null && endLine == null) {
                    text to false
                } else {
                    val lines = text.lines()
                    val from = ((startLine ?: 1) - 1).coerceIn(0, lines.size)
                    val to = (endLine ?: lines.size).coerceIn(from, lines.size)
                    lines.subList(from, to).mapIndexed { i, l -> "${from + i + 1}: $l" }.joinToString("\n") to false
                }
            }
            "ide_search_text" -> {
                val proj = project ?: return "No active project" to true
                val query = call.arguments["query"]?.jsonPrimitive?.contentOrNull
                    ?: return "Missing query" to true
                val files = ws.findFiles(proj, maxResults = 300)
                val matches = mutableListOf<String>()
                for (f in files) {
                    if (matches.size >= 50) break
                    val text = ws.readFile(f).getOrNull() ?: continue
                    val rel = relPath(proj.root, f)
                    text.lines().forEachIndexed { idx, line ->
                        if (matches.size < 50 && line.contains(query, ignoreCase = true)) {
                            matches += "$rel:${idx + 1}: ${line.trim()}"
                        }
                    }
                }
                matches.joinToString("\n").ifEmpty { "No matches" } to false
            }
            "ide_get_active_editor" -> {
                val active = ws.activeFile.value ?: return "No active file" to false
                val sel = ws.getActiveSelection()
                buildString {
                    appendLine("File: ${project?.let { relPath(it.root, active) } ?: active.name}")
                    if (sel != null) {
                        appendLine("Selection: L${sel.startLine + 1}:${sel.startColumn + 1}..L${sel.endLine + 1}:${sel.endColumn + 1}")
                        if (sel.selectedText.isNotBlank()) {
                            appendLine("Selected text:\n${sel.selectedText}")
                        }
                    }
                } to false
            }
            "ide_get_diagnostics" -> {
                val diags = ws.getDiagnostics(null)
                if (diags.isEmpty()) "No diagnostics" to false
                else diags.joinToString("\n") { d ->
                    val rel = project?.let { relPath(it.root, d.file) } ?: d.file.name
                    "$rel:${d.startLine + 1}:${d.startColumn + 1} [${d.severity}] ${d.message}"
                } to false
            }
            "ide_edit_file" -> {
                val proj = project ?: return "No active project" to true
                val path = call.arguments["path"]?.jsonPrimitive?.contentOrNull
                    ?: return "Missing path" to true
                val content = call.arguments["content"]?.jsonPrimitive?.contentOrNull
                    ?: return "Missing content" to true
                val desc = call.arguments["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val file = ws.resolveProjectFile(proj, path)
                    ?: return "Path escapes project root: $path" to true
                if (approvalPolicy == ApprovalPolicy.AUTO_APPROVE_ALL) {
                    ws.writeFile(file, content).fold(
                        onSuccess = { "Updated $path" to false },
                        onFailure = { "Write error: ${it.message}" to true }
                    )
                } else {
                    ws.proposeEditWithDiff(file, content, "AI Edit: $path", desc).fold(
                        onSuccess = { approved ->
                            if (approved) "Applied edit to $path" to false else "User rejected edit to $path" to true
                        },
                        onFailure = { "Edit error: ${it.message}" to true }
                    )
                }
            }
            "ide_run_command" -> {
                val proj = project ?: return "No active project" to true
                val cmd = call.arguments["command"]?.jsonPrimitive?.contentOrNull
                    ?: return "Missing command" to true
                val exec = commandExecution ?: return "Command execution service unavailable" to true
                val allowed = if (approvalPolicy == ApprovalPolicy.AUTO_APPROVE_ALL) {
                    true
                } else {
                    askPermission(
                        title = "Run Shell Command",
                        detail = cmd,
                        onRequestPermission = onRequestPermission
                    )
                }
                if (!allowed) return "User declined command execution" to true
                val res = exec.execute(
                    CommandRequest(
                        command = "sh",
                        arguments = listOf("-c", cmd),
                        workingDirectory = proj.root
                    )
                )
                "Exit ${res.exitCode}\n${res.output}" to !res.successful
            }
            else -> "Unknown tool: ${call.name}" to true
        }
    }

    private suspend fun askPermission(
        title: String,
        detail: String,
        onRequestPermission: (PendingAgentPermission) -> Unit
    ): Boolean = suspendCancellableCoroutine { cont ->
        onRequestPermission(
            PendingAgentPermission(
                id = UUID.randomUUID().toString(),
                title = title,
                detail = detail,
                options = listOf(
                    PermissionOptionChoice("allow", "Allow", isDestructive = false),
                    PermissionOptionChoice("deny", "Deny", isDestructive = true)
                ),
                onRespond = { choice ->
                    if (cont.isActive) cont.resume(choice == "allow")
                }
            )
        )
    }

    private fun buildSystemPrompt(project: Project?, mcpTools: List<NamespacedMcpTool>): String = buildString {
        appendLine("You are Cosmic IDE's AI coding assistant.")
        if (project != null) {
            appendLine("Active project: ${project.name} (${project.language.name}) at ${project.root.absolutePath}")
        }
        appendLine("Use tools to inspect files, diagnostics, and active editor selection before proposing edits.")
        appendLine("When editing files, provide complete updated file content to ide_edit_file so the user can review the diff.")
        if (mcpTools.isNotEmpty()) {
            appendLine("Connected MCP tools available: ${mcpTools.joinToString(", ") { it.qualifiedName }}")
        }
    }

    private fun builtinIdeTools(): List<LlmToolDefinition> = listOf(
        toolDef("ide_list_files", "List project files", "query" to "Optional path substring"),
        toolDef("ide_read_file", "Read a project file", "path" to "Relative file path", required = listOf("path")),
        toolDef("ide_search_text", "Search text in project files", "query" to "Search string", required = listOf("query")),
        toolDef("ide_get_active_editor", "Get active file and selection"),
        toolDef("ide_get_diagnostics", "Get open editor diagnostics"),
        toolDef(
            "ide_edit_file",
            "Edit or create a project file with diff preview",
            "path" to "Relative file path",
            "content" to "Complete new file content",
            "description" to "Summary of the edit",
            required = listOf("path", "content")
        ),
        toolDef(
            "ide_run_command",
            "Run a shell command in the project directory",
            "command" to "Shell command",
            required = listOf("command")
        )
    )

    private fun toolDef(
        name: String,
        description: String,
        vararg params: Pair<String, String>,
        required: List<String> = emptyList()
    ): LlmToolDefinition = LlmToolDefinition(
        name = name,
        description = description,
        inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                params.forEach { (k, desc) ->
                    put(k, buildJsonObject {
                        put("type", "string")
                        put("description", desc)
                    })
                }
            })
            if (required.isNotEmpty()) {
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        }
    )

    private fun relPath(root: File, file: File): String =
        runCatching { file.canonicalFile.relativeTo(root.canonicalFile).path }.getOrDefault(file.name)

    private companion object {
        const val MAX_AGENT_STEPS = 12
    }
}
