package org.cosmicide.plugins.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.cosmicide.plugins.ai.engine.LlmClients
import org.cosmicide.plugins.ai.engine.LlmTurnMessage
import org.cosmicide.plugins.ai.model.ByokProfile
import org.cosmicide.plugins.ai.model.LlmProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class LlmPayloadParserTest {

    @Test
    fun `OpenAI SSE stream accumulates text and tool call deltas`() = runBlocking {
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"Hello "}}]}""",
            """data: {"choices":[{"delta":{"content":"world!"}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"ide_read_file","arguments":"{\"path\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Main.kt\"}"}}]}}]}""",
            """data: [DONE]"""
        ).joinToString("\n") + "\n"

        val mockClient = HttpClient(MockEngine {
            respond(
                content = sse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream")
            )
        })

        val clients = LlmClients(mockClient)
        val profile = ByokProfile(
            id = "test",
            name = "Test",
            providerType = LlmProviderType.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-test",
            model = "gpt-4o"
        )
        val resp = clients.streamTurn(
            profile = profile,
            systemPrompt = "sys",
            messages = listOf(LlmTurnMessage.User("hi")),
            tools = emptyList()
        )
        assertEquals("Hello world!", resp.text)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("call_1", resp.toolCalls[0].id)
        assertEquals("ide_read_file", resp.toolCalls[0].name)
        assertEquals("Main.kt", resp.toolCalls[0].arguments["path"]?.toString()?.trim('"'))
    }

    @Test
    fun `Anthropic SSE stream accumulates text, thinking, and tool_use`() = runBlocking {
        val sse = listOf(
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Let me check."}}""",
            """data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Done."}}""",
            """data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tu_1","name":"ide_list_files"}}""",
            """data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"Main\"}"}}"""
        ).joinToString("\n") + "\n"

        val mockClient = HttpClient(MockEngine {
            respond(
                content = sse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream")
            )
        })

        val clients = LlmClients(mockClient)
        val profile = ByokProfile(
            id = "anth",
            name = "Anthropic",
            providerType = LlmProviderType.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            apiKey = "sk-ant",
            model = "claude-sonnet-4-20250514"
        )
        val resp = clients.streamTurn(
            profile = profile,
            systemPrompt = "sys",
            messages = listOf(LlmTurnMessage.User("hi")),
            tools = emptyList()
        )
        assertEquals("Done.", resp.text)
        assertEquals("Let me check.", resp.thinking)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("ide_list_files", resp.toolCalls[0].name)
    }
}
