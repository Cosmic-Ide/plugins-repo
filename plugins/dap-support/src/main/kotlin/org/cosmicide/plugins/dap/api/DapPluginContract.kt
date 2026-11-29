package org.cosmicide.plugins.dap.api

import org.cosmicide.plugin.api.ExtensionPoint
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.project.ToolProcessService
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Inter-plugin communication contract between `:plugins:dap-support` and language plugins
 * (Python, C/C++, Rust, Zig, Swift, Java, Dart, Lua, etc.).
 *
 * Because each Cosmic IDE plugin runs in its own isolated `DexClassLoader`, plugins communicate
 * across plugin boundaries without polluting `:ide-api` by sharing a common [ExtensionPoint]
 * backed by boot-classloader types (`java.util.Map`) and host-classloader types
 * ([Project], [File], [CommandRequest], [Process], and Kotlin function lambdas).
 *
 * Language plugins can register a DAP adapter descriptor either:
 * 1. Via `context.register( ExtensionPoint("org.cosmicide.dap.adapterProvider", Map::class.java), descriptorMap, priority )`
 * 2. Or via the inter-plugin event bus: `context.events.emit("dap.adapter.register", descriptorMap)`
 */
object DapPluginContract {

    const val ADAPTER_EXTENSION_POINT_ID = "org.cosmicide.dap.adapterProvider"
    const val EVENT_REGISTER_ADAPTER = "dap.adapter.register"
    const val EVENT_QUERY_ADAPTERS = "dap.adapter.query"

    @JvmField
    val ADAPTER_EXTENSION_POINT: ExtensionPoint<Map<*, *>> = ExtensionPoint(
        ADAPTER_EXTENSION_POINT_ID,
        Map::class.java
    )

    @Suppress("UNCHECKED_CAST")
    fun parseDescriptor(raw: Map<*, *>): ContributedDapAdapter? {
        val id = raw["id"]?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val adapterType = raw["adapterType"]?.toString()?.ifBlank { id } ?: id
        val displayName = raw["displayName"]?.toString()?.ifBlank { id } ?: id
        val priority = (raw["priority"] as? Number)?.toInt() ?: 100
        val requestType = raw["requestType"]?.toString()?.ifBlank { "launch" } ?: "launch"
        val defaultProgram = raw["defaultProgram"]?.toString()?.ifBlank { "\${file}" } ?: "\${file}"
        val defaultArgs =
            (raw["defaultArgs"] as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()
        val defaultWorkingDirectory =
            raw["defaultWorkingDirectory"]?.toString()?.ifBlank { "\${workspaceFolder}" }
                ?: "\${workspaceFolder}"
        val defaultEnvironment = (raw["defaultEnvironment"] as? Map<*, *>)
            ?.entries
            ?.mapNotNull { (k, v) ->
                val key = k?.toString() ?: return@mapNotNull null
                val value = v?.toString() ?: return@mapNotNull null
                key to value
            }?.toMap() ?: emptyMap()
        val stopOnEntry = (raw["stopOnEntry"] as? Boolean) ?: false

        val fileExtensions = (raw["fileExtensions"] as? Iterable<*>)
            ?.mapNotNull { it?.toString()?.lowercase()?.trimStart('.')?.takeIf(String::isNotEmpty) }
            ?.toSet()
            ?: emptySet()

        val staticCommand = raw["command"]?.toString()?.takeIf { it.isNotBlank() }
        val staticArgs = (raw["args"] as? Iterable<*>)?.mapNotNull { it?.toString() } ?: emptyList()

        val projectDetector = raw["supports"] as? ((Project, File?) -> Boolean)
        val commandResolver = raw["commandResolver"] as? ((Project, File?) -> CommandRequest)
        val processFactory = raw["processFactory"] as? ((Project, File?) -> Process)
        val extraLaunchArgsProvider =
            raw["extraLaunchArgs"] as? ((Project, File?) -> Map<String, Any?>)
        val staticExtraLaunchArgs = (raw["extraLaunchArgs"] as? Map<*, *>)
            ?.entries
            ?.mapNotNull { (k, v) -> k?.toString()?.let { it to v } }
            ?.toMap() ?: emptyMap()

        return ContributedDapAdapter(
            id = id,
            adapterType = adapterType,
            displayName = displayName,
            priority = priority,
            requestType = requestType,
            fileExtensions = fileExtensions,
            defaultProgram = defaultProgram,
            defaultArgs = defaultArgs,
            defaultWorkingDirectory = defaultWorkingDirectory,
            defaultEnvironment = defaultEnvironment,
            stopOnEntry = stopOnEntry,
            staticCommand = staticCommand,
            staticArgs = staticArgs,
            projectDetector = projectDetector,
            commandResolver = commandResolver,
            processFactory = processFactory,
            extraLaunchArgsProvider = extraLaunchArgsProvider,
            staticExtraLaunchArgs = staticExtraLaunchArgs
        )
    }
}

/**
 * Active stdio connection to a language-plugin contributed DAP server process.
 */
interface DapAdapterConnection : AutoCloseable {
    fun start()
    val inputStream: InputStream
    val outputStream: OutputStream
    val errorStream: InputStream?
        get() = null
    val isClosed: Boolean
}

/**
 * Strongly-typed representation in `:plugins:dap-support` of a DAP adapter contributed
 * by a language plugin via [DapPluginContract].
 */
data class ContributedDapAdapter(
    val id: String,
    val adapterType: String,
    val displayName: String,
    val priority: Int = 100,
    val requestType: String = "launch",
    val fileExtensions: Set<String> = emptySet(),
    val defaultProgram: String = "\${file}",
    val defaultArgs: List<String> = emptyList(),
    val defaultWorkingDirectory: String = "\${workspaceFolder}",
    val defaultEnvironment: Map<String, String> = emptyMap(),
    val stopOnEntry: Boolean = false,
    val staticCommand: String? = null,
    val staticArgs: List<String> = emptyList(),
    val projectDetector: ((Project, File?) -> Boolean)? = null,
    val commandResolver: ((Project, File?) -> CommandRequest)? = null,
    val processFactory: ((Project, File?) -> Process)? = null,
    val extraLaunchArgsProvider: ((Project, File?) -> Map<String, Any?>)? = null,
    val staticExtraLaunchArgs: Map<String, Any?> = emptyMap(),
    val customConnectionFactory: ((Project, File?) -> DapAdapterConnection)? = null
) {
    fun supports(project: Project, activeFile: File?): Boolean {
        val ext = activeFile?.extension?.lowercase()
        if (ext != null && ext in fileExtensions) {
            return true
        }
        val detector = projectDetector ?: return false
        return runCatching { detector(project, activeFile) }.getOrDefault(false)
    }

    fun resolveExtraLaunchArgs(project: Project, activeFile: File?): Map<String, Any?> {
        val dynamic = extraLaunchArgsProvider?.let {
            runCatching { it(project, activeFile) }.getOrNull()
        }.orEmpty()
        return staticExtraLaunchArgs + dynamic
    }

    fun openConnection(
        project: Project,
        activeFile: File?,
        processService: ToolProcessService?
    ): DapAdapterConnection {
        customConnectionFactory?.let { factory ->
            return factory(project, activeFile)
        }
        processFactory?.let { factory ->
            return ProcessBackedDapConnection { factory(project, activeFile) }
        }
        val cmdRequest = commandResolver?.invoke(project, activeFile)
            ?: staticCommand?.let { cmd ->
                CommandRequest(
                    command = cmd,
                    arguments = staticArgs,
                    workingDirectory = project.root,
                    environment = defaultEnvironment
                )
            }
            ?: throw IllegalStateException("DAP adapter '$id' did not provide a commandResolver or command")

        val svc = processService
            ?: throw IllegalStateException("ToolProcessService is unavailable in PluginContext (${IdeServices.TOOL_PROCESS})")

        return ProcessBackedDapConnection {
            svc.start(cmdRequest, redirectErrorStream = false)
        }
    }
}

private class ProcessBackedDapConnection(
    private val starter: () -> Process
) : DapAdapterConnection {
    private var process: Process? = null

    override fun start() {
        if (process == null) {
            process = starter()
        }
    }

    override val inputStream: InputStream
        get() = checkNotNull(process) { "DAP process not started" }.inputStream

    override val outputStream: OutputStream
        get() = checkNotNull(process) { "DAP process not started" }.outputStream

    override val errorStream: InputStream?
        get() = process?.errorStream

    override val isClosed: Boolean
        get() = process?.isAlive != true

    override fun close() {
        process?.destroy()
        process = null
    }
}
