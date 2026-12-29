package org.cosmicide.plugins.ai.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cosmicide.plugins.ai.model.ByokProfile
import org.cosmicide.plugins.ai.model.LlmProviderType
import org.cosmicide.plugins.ai.model.LlmToolDefinition

sealed interface LlmTurnMessage {
    data class User(val text: String) : LlmTurnMessage
    data class Assistant(
        val text: String,
        val toolCalls: List<LlmToolCall> = emptyList()
    ) : LlmTurnMessage
    data class ToolResult(
        val callId: String,
        val toolName: String,
        val output: String
    ) : LlmTurnMessage
}

data class LlmToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject
)

data class LlmResponse(
    val text: String,
    val thinking: String = "",
    val toolCalls: List<LlmToolCall> = emptyList()
)

class LlmClients(
    private val httpClient: HttpClient = defaultClient()
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun close() {
        try { httpClient.close() } catch (_: Throwable) {}
    }

    suspend fun streamTurn(
        profile: ByokProfile,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<LlmToolDefinition>,
        onTextDelta: (String) -> Unit = {},
        onThinkingDelta: (String) -> Unit = {}
    ): LlmResponse {
        return when (profile.providerType) {
            LlmProviderType.ANTHROPIC -> streamAnthropic(profile, systemPrompt, messages, tools, onTextDelta, onThinkingDelta)
            LlmProviderType.GEMINI -> streamGemini(profile, systemPrompt, messages, tools, onTextDelta)
            LlmProviderType.OPENAI,
            LlmProviderType.OPENROUTER,
            LlmProviderType.OLLAMA,
            LlmProviderType.CUSTOM_OPENAI -> streamOpenAICompatible(profile, systemPrompt, messages, tools, onTextDelta)
        }
    }

    suspend fun testConnection(profile: ByokProfile): Result<String> = runCatching {
        val response = streamTurn(
            profile = profile.copy(maxTokens = 64),
            systemPrompt = "You are a helpful assistant.",
            messages = listOf(LlmTurnMessage.User("Reply with exactly: OK")),
            tools = emptyList()
        )
        response.text.ifBlank { "Connected" }
    }

    private suspend fun streamOpenAICompatible(
        profile: ByokProfile,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<LlmToolDefinition>,
        onTextDelta: (String) -> Unit
    ): LlmResponse {
        val base = profile.baseUrl.trimEnd('/').ifBlank { profile.providerType.defaultBaseUrl }
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val body = buildJsonObject {
            put("model", profile.model)
            put("stream", true)
            put("temperature", profile.temperature)
            put("max_tokens", profile.maxTokens)
            put("messages", buildJsonArray {
                if (systemPrompt.isNotBlank()) {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                }
                messages.forEach { msg ->
                    when (msg) {
                        is LlmTurnMessage.User -> add(buildJsonObject {
                            put("role", "user")
                            put("content", msg.text)
                        })
                        is LlmTurnMessage.Assistant -> add(buildJsonObject {
                            put("role", "assistant")
                            if (msg.text.isNotEmpty()) put("content", msg.text)
                            if (msg.toolCalls.isNotEmpty()) {
                                put("tool_calls", buildJsonArray {
                                    msg.toolCalls.forEach { tc ->
                                        add(buildJsonObject {
                                            put("id", tc.id)
                                            put("type", "function")
                                            put("function", buildJsonObject {
                                                put("name", tc.name)
                                                put("arguments", tc.arguments.toString())
                                            })
                                        })
                                    }
                                })
                            }
                        })
                        is LlmTurnMessage.ToolResult -> add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", msg.callId)
                            put("content", msg.output)
                        })
                    }
                }
            })
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.inputSchema)
                            })
                        })
                    }
                })
            }
        }

        val resp = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "text/event-stream")
            if (profile.apiKey.isNotBlank()) {
                header(HttpHeaders.Authorization, "Bearer ${profile.apiKey}")
            }
            setBody(body.toString())
        }

        if (resp.status.value >= 400) {
            error("HTTP ${resp.status.value}: ${resp.bodyAsText()}")
        }

        val textBuilder = StringBuilder()
        val toolAccumulators = linkedMapOf<Int, MutableOpenAIToolCall>()
        val channel = resp.bodyAsChannel()
        while (!channel.isClosedForRead) {
            val line = channel.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]" || data.isEmpty()) continue
            parseOpenAISseChunk(data, textBuilder, toolAccumulators, onTextDelta)
        }

        val calls = toolAccumulators.values.map { acc ->
            val args = runCatching {
                json.parseToJsonElement(acc.args.toString().ifBlank { "{}" }).jsonObject
            }.getOrDefault(JsonObject(emptyMap()))
            LlmToolCall(
                id = acc.id.ifBlank { "call_${acc.name}" },
                name = acc.name,
                arguments = args
            )
        }
        return LlmResponse(text = textBuilder.toString(), toolCalls = calls)
    }

    internal fun parseOpenAISseChunk(
        data: String,
        textBuilder: StringBuilder,
        toolAccumulators: MutableMap<Int, MutableOpenAIToolCall>,
        onTextDelta: (String) -> Unit
    ) {
        val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
        val choices = obj["choices"] as? JsonArray ?: return
        val delta = (choices.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject ?: return
        delta["content"]?.jsonPrimitive?.contentOrNull?.let { chunk ->
            textBuilder.append(chunk)
            onTextDelta(chunk)
        }
        val tcArr = delta["tool_calls"] as? JsonArray ?: return
        tcArr.forEach { el ->
            val tc = el as? JsonObject ?: return@forEach
            val idx = tc["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val acc = toolAccumulators.getOrPut(idx) { MutableOpenAIToolCall() }
            tc["id"]?.jsonPrimitive?.contentOrNull?.let { if (it.isNotEmpty()) acc.id = it }
            val fn = tc["function"] as? JsonObject
            fn?.get("name")?.jsonPrimitive?.contentOrNull?.let { if (it.isNotEmpty()) acc.name += it }
            fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { acc.args.append(it) }
        }
    }

    private suspend fun streamAnthropic(
        profile: ByokProfile,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<LlmToolDefinition>,
        onTextDelta: (String) -> Unit,
        onThinkingDelta: (String) -> Unit
    ): LlmResponse {
        val base = profile.baseUrl.trimEnd('/').ifBlank { profile.providerType.defaultBaseUrl }
        val url = if (base.endsWith("/v1/messages")) base else "$base/v1/messages"
        val body = buildJsonObject {
            put("model", profile.model)
            put("max_tokens", profile.maxTokens)
            put("stream", true)
            if (systemPrompt.isNotBlank()) put("system", systemPrompt)
            put("messages", buildJsonArray {
                messages.forEach { msg ->
                    when (msg) {
                        is LlmTurnMessage.User -> add(buildJsonObject {
                            put("role", "user")
                            put("content", msg.text)
                        })
                        is LlmTurnMessage.Assistant -> add(buildJsonObject {
                            put("role", "assistant")
                            put("content", buildJsonArray {
                                if (msg.text.isNotEmpty()) {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", msg.text)
                                    })
                                }
                                msg.toolCalls.forEach { tc ->
                                    add(buildJsonObject {
                                        put("type", "tool_use")
                                        put("id", tc.id)
                                        put("name", tc.name)
                                        put("input", tc.arguments)
                                    })
                                }
                            })
                        })
                        is LlmTurnMessage.ToolResult -> add(buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", msg.callId)
                                    put("content", msg.output)
                                })
                            })
                        })
                    }
                }
            })
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.inputSchema)
                        })
                    }
                })
            }
        }

        val resp = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            header("x-api-key", profile.apiKey)
            header("anthropic-version", "2023-06-01")
            header(HttpHeaders.Accept, "text/event-stream")
            setBody(body.toString())
        }
        if (resp.status.value >= 400) {
            error("HTTP ${resp.status.value}: ${resp.bodyAsText()}")
        }

        val textBuilder = StringBuilder()
        val thinkingBuilder = StringBuilder()
        val toolBlocks = linkedMapOf<Int, MutableOpenAIToolCall>()
        val channel = resp.bodyAsChannel()
        while (!channel.isClosedForRead) {
            val line = channel.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "content_block_start" -> {
                    val idx = obj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                    val block = obj["content_block"] as? JsonObject
                    if (block?.get("type")?.jsonPrimitive?.contentOrNull == "tool_use") {
                        toolBlocks[idx] = MutableOpenAIToolCall(
                            id = block["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            name = block["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        )
                    }
                }
                "content_block_delta" -> {
                    val idx = obj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                    val delta = obj["delta"] as? JsonObject ?: continue
                    when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                        "text_delta" -> delta["text"]?.jsonPrimitive?.contentOrNull?.let {
                            textBuilder.append(it)
                            onTextDelta(it)
                        }
                        "thinking_delta" -> delta["thinking"]?.jsonPrimitive?.contentOrNull?.let {
                            thinkingBuilder.append(it)
                            onThinkingDelta(it)
                        }
                        "input_json_delta" -> delta["partial_json"]?.jsonPrimitive?.contentOrNull?.let {
                            toolBlocks[idx]?.args?.append(it)
                        }
                    }
                }
            }
        }

        val calls = toolBlocks.values.map { acc ->
            val args = runCatching {
                json.parseToJsonElement(acc.args.toString().ifBlank { "{}" }).jsonObject
            }.getOrDefault(JsonObject(emptyMap()))
            LlmToolCall(id = acc.id, name = acc.name, arguments = args)
        }
        return LlmResponse(
            text = textBuilder.toString(),
            thinking = thinkingBuilder.toString(),
            toolCalls = calls
        )
    }

    private suspend fun streamGemini(
        profile: ByokProfile,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<LlmToolDefinition>,
        onTextDelta: (String) -> Unit
    ): LlmResponse {
        val base = profile.baseUrl.trimEnd('/').ifBlank { profile.providerType.defaultBaseUrl }
        val url = "$base/models/${profile.model}:streamGenerateContent?alt=sse"
        val body = buildJsonObject {
            if (systemPrompt.isNotBlank()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", systemPrompt) })
                    })
                })
            }
            put("contents", buildJsonArray {
                messages.forEach { msg ->
                    when (msg) {
                        is LlmTurnMessage.User -> add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", msg.text) }) })
                        })
                        is LlmTurnMessage.Assistant -> add(buildJsonObject {
                            put("role", "model")
                            put("parts", buildJsonArray {
                                if (msg.text.isNotEmpty()) add(buildJsonObject { put("text", msg.text) })
                                msg.toolCalls.forEach { tc ->
                                    add(buildJsonObject {
                                        put("functionCall", buildJsonObject {
                                            put("name", tc.name)
                                            put("args", tc.arguments)
                                        })
                                    })
                                }
                            })
                        })
                        is LlmTurnMessage.ToolResult -> add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("functionResponse", buildJsonObject {
                                        put("name", msg.toolName)
                                        put("response", buildJsonObject { put("result", msg.output) })
                                    })
                                })
                            })
                        })
                    }
                }
            })
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.inputSchema)
                                })
                            }
                        })
                    })
                })
            }
        }

        val resp = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            header("x-goog-api-key", profile.apiKey)
            header(HttpHeaders.Accept, "text/event-stream")
            setBody(body.toString())
        }
        if (resp.status.value >= 400) {
            error("HTTP ${resp.status.value}: ${resp.bodyAsText()}")
        }

        val textBuilder = StringBuilder()
        val calls = mutableListOf<LlmToolCall>()
        val channel = resp.bodyAsChannel()
        while (!channel.isClosedForRead) {
            val line = channel.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
            val candidates = obj["candidates"] as? JsonArray ?: continue
            val parts = ((candidates.firstOrNull() as? JsonObject)
                ?.get("content") as? JsonObject)
                ?.get("parts") as? JsonArray ?: continue
            parts.forEach { partEl ->
                val part = partEl as? JsonObject ?: return@forEach
                part["text"]?.jsonPrimitive?.contentOrNull?.let {
                    textBuilder.append(it)
                    onTextDelta(it)
                }
                val fc = part["functionCall"] as? JsonObject
                if (fc != null) {
                    val name = fc["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = (fc["args"] as? JsonObject) ?: JsonObject(emptyMap())
                    calls += LlmToolCall(id = "gemini_${name}_${calls.size}", name = name, arguments = args)
                }
            }
        }
        return LlmResponse(text = textBuilder.toString(), toolCalls = calls)
    }

    internal class MutableOpenAIToolCall(
        var id: String = "",
        var name: String = "",
        val args: StringBuilder = StringBuilder()
    )

    companion object {
        fun defaultClient(): HttpClient = HttpClient(CIO) {
            install(HttpTimeout) {
                requestTimeoutMillis = 120_000L
                connectTimeoutMillis = 15_000L
                socketTimeoutMillis = 120_000L
            }
        }
    }
}
