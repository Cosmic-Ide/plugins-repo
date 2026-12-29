package org.cosmicide.plugins.ai.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.cosmicide.mcp.McpClientService
import org.cosmicide.mcp.McpServerService
import org.cosmicide.mcp.McpTransportConfig
import org.cosmicide.plugins.ai.model.AcpAgentProfile
import org.cosmicide.plugins.ai.model.ApprovalPolicy
import org.cosmicide.plugins.ai.model.PendingAgentPermission
import org.cosmicide.plugins.ai.model.PermissionOptionChoice
import org.cosmicide.plugins.ai.model.ToolCallRecord
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.Project
import org.cosmicide.project.ToolProcessService
import org.cosmicide.workspace.WorkspaceService
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Agent Client Protocol (ACP) stdio JSON-RPC 2.0 client.
 * Launches external CLI coding agents (Claude Code, Gemini CLI, Codex, OpenCode) via
 * [ToolProcessService], pre-wiring Cosmic IDE's loopback MCP server and external MCP servers
 * into `session/new`.
 */
class AcpClient(
    private val toolProcessService: ToolProcessService,
    private val workspace: WorkspaceService?,
    private val commandExecution: CommandExecutionService?,
    private val mcpServer: McpServerService?,
    private val mcpClient: McpClientService?
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val nextId = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeProject: Project? = null

    @Volatile
    private var activeProfileId: String? = null

    @Volatile
    private var activeApprovalPolicy: ApprovalPolicy = ApprovalPolicy.ASK_FOR_WRITES_AND_COMMANDS

    @Volatile
    private var onTextChunk: (String) -> Unit = {}
    @Volatile
    private var onThoughtChunk: (String) -> Unit = {}
    @Volatile
    private var onToolUpdate: (ToolCallRecord) -> Unit = {}
    @Volatile
    private var onPermissionRequest: (PendingAgentPermission) -> Unit = {}

    suspend fun ensureSession(
        profile: AcpAgentProfile,
        project: Project
    ): String {
        val existingProcess = process
        val existingSession = activeSessionId
        if (existingProcess != null &&
            existingProcess.isAlive &&
            existingSession != null &&
            activeProfileId == profile.id &&
            activeProject?.root?.absolutePath == project.root.absolutePath
        ) {
            return existingSession
        }
        if (existingProcess != null) {
            close()
        }
        activeProject = project
        activeProfileId = profile.id

        val env = buildMap {
            putAll(profile.env)
            if (profile.apiKeyEnvName.isNotBlank() && profile.apiKeyEnvValue.isNotBlank()) {
                put(profile.apiKeyEnvName, profile.apiKeyEnvValue)
            }
        }
        val proc = toolProcessService.start(
            CommandRequest(
                command = profile.command,
                arguments = profile.args,
                workingDirectory = project.root,
                environment = env
            ),
            redirectErrorStream = false
        )
        process = proc
        writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

        scope.launch {
            try {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (!trimmed.startsWith("{")) continue
                        handleIncomingLine(trimmed)
                    }
                }
            } finally {
                val exitError = java.io.IOException("ACP process exited")
                pending.entries.forEach { (_, deferred) ->
                    deferred.completeExceptionally(exitError)
                }
                pending.clear()
                if (process === proc) {
                    process = null
                    activeSessionId = null
                    activeProfileId = null
                }
            }
        }
        scope.launch {
            BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { reader ->
                while (reader.readLine() != null) {
                    // Drain stderr separately from ACP stdout
                }
            }
        }

        sendRequest(
            "initialize",
            buildJsonObject {
                put("protocolVersion", 1)
                put("clientCapabilities", buildJsonObject {
                    put("fs", buildJsonObject {
                        put("readTextFile", true)
                        put("writeTextFile", true)
                    })
                    put("terminal", false)
                })
                put("clientInfo", buildJsonObject {
                    put("name", "Cosmic IDE")
                    put("version", "3.0.1")
                })
            }
        )

        val mcpServersArray = buildMcpServersArray()
        val sessionResp = sendRequest(
            "session/new",
            buildJsonObject {
                put("cwd", project.root.absolutePath)
                put("mcpServers", mcpServersArray)
            }
        )
        val resultObj = sessionResp["result"] as? JsonObject ?: JsonObject(emptyMap())
        val sid = resultObj["sessionId"]?.jsonPrimitive?.contentOrNull
            ?: error("ACP session/new did not return sessionId")
        activeSessionId = sid
        return sid
    }

    suspend fun prompt(
        profile: AcpAgentProfile,
        project: Project,
        promptText: String,
        approvalPolicy: ApprovalPolicy,
        onText: (String) -> Unit,
        onThought: (String) -> Unit,
        onTool: (ToolCallRecord) -> Unit,
        onPermission: (PendingAgentPermission) -> Unit
    ) {
        activeApprovalPolicy = approvalPolicy
        onTextChunk = onText
        onThoughtChunk = onThought
        onToolUpdate = onTool
        onPermissionRequest = onPermission

        val sid = ensureSession(profile, project)
        sendRequest(
            "session/prompt",
            buildJsonObject {
                put("sessionId", sid)
                put("prompt", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", promptText)
                    })
                })
            }
        )
    }

    suspend fun cancelTurn() {
        val sid = activeSessionId ?: return
        try {
            writeJson(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", "session/cancel")
                    put("params", buildJsonObject { put("sessionId", sid) })
                }
            )
        } catch (_: Throwable) {
        }
    }

    fun close() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        try { writer?.close() } catch (_: Throwable) {}
        try { process?.destroy() } catch (_: Throwable) {}
        process = null
        writer = null
        activeSessionId = null
        scope.cancel()
    }

    private suspend fun buildMcpServersArray(): JsonArray {
        val list = mutableListOf<JsonObject>()
        val server = mcpServer
        if (server != null) {
            val info = if (server.serverInfo.value.running) {
                server.serverInfo.value
            } else {
                server.start().getOrNull()
            }
            if (info != null && info.running) {
                list += buildJsonObject {
                    put("name", "cosmic-ide")
                    put("type", "http")
                    put("url", info.endpointUrl)
                    put("headers", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "Authorization")
                            put("value", "Bearer ${info.authToken}")
                        })
                    })
                }
            }
        }
        mcpClient?.listConfigs()?.filter { it.enabled }?.forEach { cfg ->
            when (val t = cfg.transport) {
                is McpTransportConfig.Stdio -> list += buildJsonObject {
                    put("name", cfg.name)
                    put("command", t.command)
                    put("args", buildJsonArray { t.args.forEach { add(JsonPrimitive(it)) } })
                    put("env", buildJsonArray {
                        t.env.forEach { (k, v) ->
                            add(buildJsonObject {
                                put("name", k)
                                put("value", v)
                            })
                        }
                    })
                }
                is McpTransportConfig.StreamableHttp -> list += buildJsonObject {
                    put("name", cfg.name)
                    put("type", "http")
                    put("url", t.url)
                }
            }
        }
        return buildJsonArray { list.forEach(::add) }
    }

    private suspend fun handleIncomingLine(line: String) {
        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        val id = obj["id"]
        val method = obj["method"]?.jsonPrimitive?.contentOrNull
        if (method == null && id != null && id !is JsonNull) {
            val idLong = id.jsonPrimitive.longOrNull ?: return
            pending.remove(idLong)?.complete(obj)
            return
        }
        val params = (obj["params"] as? JsonObject) ?: JsonObject(emptyMap())
        if (method != null && id != null && id !is JsonNull) {
            scope.launch { handleServerRequest(id, method, params) }
        } else if (method == "session/update") {
            handleSessionUpdate(params)
        }
    }

    internal fun setCallbacksForTest(
        onText: (String) -> Unit,
        onThought: (String) -> Unit,
        onTool: (ToolCallRecord) -> Unit
    ) {
        onTextChunk = onText
        onThoughtChunk = onThought
        onToolUpdate = onTool
    }

    internal fun handleSessionUpdate(params: JsonObject) {
        val update = (params["update"] as? JsonObject) ?: return
        when (update["sessionUpdate"]?.jsonPrimitive?.contentOrNull) {
            "agent_message_chunk" -> {
                val text = (update["content"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty()) onTextChunk(text)
            }
            "agent_thought_chunk" -> {
                val text = (update["content"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrEmpty()) onThoughtChunk(text)
            }
            "tool_call", "tool_call_update" -> {
                val id = update["toolCallId"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString()
                val title = update["title"]?.jsonPrimitive?.contentOrNull ?: update["kind"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val status = update["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val completed = status == "completed" || status == "failed"
                val rawOutput = update["rawOutput"]?.toString().orEmpty()
                onToolUpdate(
                    ToolCallRecord(
                        id = id,
                        name = title,
                        output = rawOutput,
                        isError = status == "failed",
                        completed = completed
                    )
                )
            }
        }
    }

    private suspend fun handleServerRequest(id: JsonElement, method: String, params: JsonObject) {
        val result: JsonObject = when (method) {
            "session/request_permission" -> handlePermissionRequest(params)
            "fs/read_text_file" -> {
                val path = params["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val proj = activeProject
                val ws = workspace
                val content = if (proj != null && ws != null) {
                    val f = resolveAcpFile(proj, ws, path)
                    f?.let { ws.readFile(it).getOrNull() }.orEmpty()
                } else ""
                buildJsonObject { put("content", content) }
            }
            "fs/write_text_file" -> {
                val path = params["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val content = params["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val proj = activeProject
                val ws = workspace
                if (proj != null && ws != null) {
                    val f = resolveAcpFile(proj, ws, path)
                    if (f != null) {
                        if (activeApprovalPolicy == ApprovalPolicy.AUTO_APPROVE_ALL) {
                            ws.writeFile(f, content)
                        } else {
                            ws.proposeEditWithDiff(f, content, "ACP Edit: ${f.name}", path)
                        }
                    }
                }
                JsonObject(emptyMap())
            }
            "terminal/create" -> {
                val cmd = params["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = (params["args"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                if (cmd.isBlank()) {
                    buildJsonObject { put("output", "Empty command"); put("exitCode", 1) }
                } else {
                    val allowed = if (activeApprovalPolicy == ApprovalPolicy.AUTO_APPROVE_ALL) {
                        true
                    } else {
                        val deferred = CompletableDeferred<String?>()
                        onPermissionRequest(
                            PendingAgentPermission(
                                id = UUID.randomUUID().toString(),
                                title = "Run Terminal Command",
                                detail = "$cmd ${args.joinToString(" ")}".trim(),
                                options = listOf(
                                    PermissionOptionChoice("allow", "Allow"),
                                    PermissionOptionChoice("reject", "Deny", isDestructive = true)
                                ),
                                onRespond = { deferred.complete(it) }
                            )
                        )
                        deferred.await() == "allow"
                    }
                    if (!allowed) {
                        buildJsonObject {
                            put("terminalId", UUID.randomUUID().toString())
                            put("output", "User denied command execution")
                            put("exitCode", 1)
                        }
                    } else {
                        val res = commandExecution?.execute(
                            CommandRequest(
                                command = cmd,
                                arguments = args,
                                workingDirectory = activeProject?.root ?: error("No active project")
                            )
                        )
                        buildJsonObject {
                            put("terminalId", UUID.randomUUID().toString())
                            put("output", res?.output.orEmpty())
                            put("exitCode", res?.exitCode ?: 0)
                        }
                    }
                }
            }
            else -> JsonObject(emptyMap())
        }

        writeJson(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }
        )
    }

    private suspend fun handlePermissionRequest(params: JsonObject): JsonObject {
        val options = (params["options"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            PermissionOptionChoice(
                optionId = obj["optionId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                label = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Allow",
                isDestructive = obj["kind"]?.jsonPrimitive?.contentOrNull?.contains("reject") == true
            )
        }.orEmpty()

        if (activeApprovalPolicy == ApprovalPolicy.AUTO_APPROVE_ALL && options.isNotEmpty()) {
            val allow = options.firstOrNull { !it.isDestructive } ?: options.first()
            return buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", allow.optionId)
                })
            }
        }

        val toolTitle = (params["toolCall"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull
            ?: "Agent Permission Request"
        val deferred = CompletableDeferred<String?>()
        onPermissionRequest(
            PendingAgentPermission(
                id = UUID.randomUUID().toString(),
                title = toolTitle,
                detail = "External ACP agent requests permission",
                options = options.ifEmpty {
                    listOf(
                        PermissionOptionChoice("allow", "Allow"),
                        PermissionOptionChoice("reject", "Deny", isDestructive = true)
                    )
                },
                onRespond = { deferred.complete(it) }
            )
        )
        val chosen = deferred.await()
        return if (chosen != null) {
            buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", chosen)
                })
            }
        } else {
            buildJsonObject {
                put("outcome", buildJsonObject { put("outcome", "cancelled") })
            }
        }
    }

    private fun resolveAcpFile(project: Project, ws: WorkspaceService, path: String): File? {
        val f = File(path)
        val rel = if (f.isAbsolute) {
            runCatching { f.canonicalFile.relativeTo(project.root.canonicalFile).path }.getOrNull() ?: return null
        } else {
            path
        }
        return ws.resolveProjectFile(project, rel)
    }

    private suspend fun sendRequest(method: String, params: JsonObject): JsonObject {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        writeJson(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            }
        )
        val resp = deferred.await()
        val err = resp["error"] as? JsonObject
        if (err != null) {
            val msg = err["message"]?.jsonPrimitive?.contentOrNull ?: "ACP error"
            val code = err["code"]?.jsonPrimitive?.intOrNull ?: -1
            error("ACP '$method' failed ($code): $msg")
        }
        return resp
    }

    private suspend fun writeJson(obj: JsonObject) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val out = checkNotNull(writer) { "ACP process is not running" }
            out.write(obj.toString())
            out.newLine()
            out.flush()
        }
    }
}
