package org.cosmicide.plugins.dap

import org.cosmicide.plugins.dap.api.DapPluginContract
import org.cosmicide.plugins.dap.protocol.DapCapabilities
import org.cosmicide.plugins.dap.protocol.DapLaunchConfig
import org.cosmicide.plugins.dap.protocol.DapTransport
import org.cosmicide.plugins.dap.protocol.DapTransportMode
import org.cosmicide.plugins.dap.protocol.DapVariable
import org.cosmicide.plugins.dap.session.DapSessionManager
import org.cosmicide.project.Project
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class DapProtocolTest {

    @Test
    fun `formatFrame and readNextFrame round-trip UTF-8 JSON payloads`() {
        val msg1 =
            """{"seq":1,"type":"request","command":"initialize","arguments":{"adapterID":"python"}}"""
        val msg2 = """{"seq":2,"type":"event","event":"output","body":{"output":"val = 42 • ✓"}}"""

        val combined = DapTransport.formatFrame(msg1) + DapTransport.formatFrame(msg2)
        val input = ByteArrayInputStream(combined)

        val read1 = DapTransport.readNextFrame(input)
        val read2 = DapTransport.readNextFrame(input)
        val read3 = DapTransport.readNextFrame(input)

        assertEquals(msg1, read1)
        assertEquals(msg2, read2)
        assertNull(read3)
    }

    @Test
    fun `DapCapabilities parses server capabilities and exception filters`() {
        val json = JSONObject(
            """
            {
                "supportsConfigurationDoneRequest": true,
                "supportsConditionalBreakpoints": true,
                "supportsLogPoints": true,
                "exceptionBreakpointFilters": [
                    {"filter": "uncaught", "label": "Uncaught Exceptions", "default": true}
                ]
            }
            """.trimIndent()
        )
        val caps = DapCapabilities.fromJson(json)
        assertTrue(caps.supportsConfigurationDoneRequest)
        assertTrue(caps.supportsConditionalBreakpoints)
        assertTrue(caps.supportsLogPoints)
        assertEquals(1, caps.exceptionBreakpointFilters.size)
        assertEquals("uncaught", caps.exceptionBreakpointFilters[0].filter)
        assertTrue(caps.exceptionBreakpointFilters[0].defaultEnabled)
    }

    @Test
    fun `buildConfigsFromProviders prioritizes matching language plugin DAP descriptor`() {
        val projectRoot = File("/workspace/sample")
        val activeFile = File("/workspace/sample/src/main.py")
        val project = Project(root = projectRoot, language = org.cosmicide.project.Language.Empty)

        val descriptorMap = mapOf(
            "id" to "org.cosmicide.plugins.python.dap",
            "adapterType" to "python",
            "displayName" to "Python Debugger (debugpy / bdb)",
            "priority" to 350,
            "fileExtensions" to setOf("py", "pyw"),
            "defaultProgram" to "\${file}",
            "command" to "python3",
            "args" to listOf("-m", "debugpy.adapter")
        )

        val parsedAdapter = DapPluginContract.parseDescriptor(descriptorMap)
        assertNotNull(parsedAdapter)

        val configs = DapLaunchConfig.buildConfigsFromProviders(
            providers = listOf(parsedAdapter!!),
            project = project,
            activeFile = activeFile
        )

        val first = configs.first()
        assertEquals("org.cosmicide.plugins.python.dap", first.providerId)
        assertEquals(DapTransportMode.PROVIDER, first.transportMode)

        val resolved = first.resolveVariables(projectRoot, activeFile)
        assertEquals("python", resolved.adapterType)
        assertEquals("/workspace/sample/src/main.py", resolved.program)
        assertEquals("/workspace/sample", resolved.cwd)
    }

    @Test
    fun `computeInlineValuesForSource matches local variables on source lines near execution line`() {
        val sourceLines = listOf(
            "def compute_total(price, qty):",
            "    subtotal = price * qty",
            "    tax = subtotal * 0.1",
            "    return subtotal + tax"
        )
        val variables = listOf(
            DapVariable(name = "price", value = "25"),
            DapVariable(name = "qty", value = "4"),
            DapVariable(name = "subtotal", value = "100")
        )

        val inlineMap = DapSessionManager.computeInlineValuesForSource(
            sourceLines = sourceLines,
            stoppedEditorLine = 2,
            variables = variables
        )

        assertTrue(inlineMap[0]?.contains("price = 25") == true)
        assertTrue(inlineMap[0]?.contains("qty = 4") == true)
        assertTrue(inlineMap[1]?.contains("subtotal = 100") == true)
        assertTrue(inlineMap[2]?.contains("subtotal = 100") == true)
    }

    @Test
    fun `resolveVariables expands workspaceFolderBasename in program path`() {
        val projectRoot = File("/workspace/hello-rust")
        val config = DapLaunchConfig(
            name = "Debug Rust",
            adapterType = "lldb",
            program = "\${workspaceFolder}/target/debug/\${workspaceFolderBasename}",
            cwd = "\${workspaceFolder}"
        )
        val resolved = config.resolveVariables(projectRoot, null)
        assertEquals("/workspace/hello-rust/target/debug/hello-rust", resolved.program)
        assertEquals("/workspace/hello-rust", resolved.cwd)
    }
}
