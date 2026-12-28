package org.cosmicide.plugins.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.cosmicide.plugins.ai.engine.AcpClient
import org.cosmicide.project.ToolProcessService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpProtocolTest {

    @Test
    fun `handleSessionUpdate parses agent_message_chunk and tool_call`() {
        val text = StringBuilder()
        var lastTool = ""
        var completed = false

        val client = AcpClient(
            toolProcessService = ToolProcessService { _, _ -> error("unused") },
            workspace = null,
            commandExecution = null,
            mcpServer = null,
            mcpClient = null
        )
        client.setCallbacksForTest(
            onText = { text.append(it) },
            onThought = {},
            onTool = {
                lastTool = it.name
                completed = it.completed
            }
        )

        client.handleSessionUpdate(buildJsonObject {
            put("update", buildJsonObject {
                put("sessionUpdate", "agent_message_chunk")
                put("content", buildJsonObject { put("text", "Checking ") })
            })
        })
        client.handleSessionUpdate(buildJsonObject {
            put("update", buildJsonObject {
                put("sessionUpdate", "tool_call_update")
                put("toolCallId", "tc1")
                put("title", "Read Main.kt")
                put("status", "completed")
            })
        })

        assertEquals("Checking ", text.toString())
        assertEquals("Read Main.kt", lastTool)
        assertTrue(completed)
    }
}
