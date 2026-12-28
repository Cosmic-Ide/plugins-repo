package org.cosmicide.plugins.dap.protocol

import org.cosmicide.plugins.dap.api.ContributedDapAdapter
import org.cosmicide.project.Project
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Transport mechanism for communicating with a Debug Adapter Protocol server.
 */
enum class DapTransportMode(val id: String, val label: String) {
    PROVIDER("provider", "Language Plugin Provider"),
    STDIO("stdio", "Custom Stdio Process"),
    SOCKET("socket", "TCP Socket");

    companion object {
        fun fromId(id: String?): DapTransportMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: STDIO
    }
}

/**
 * Request mode for starting a DAP session (`launch` vs `attach`).
 */
enum class DapRequestType(val id: String, val label: String) {
    LAUNCH("launch", "Launch Program"),
    ATTACH("attach", "Attach to Target");

    companion object {
        fun fromId(id: String?): DapRequestType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: LAUNCH
    }
}

/**
 * High-level state of the DAP debugger session.
 */
enum class DapSessionState(val label: String) {
    IDLE("Idle"),
    INITIALIZING("Initializing"),
    RUNNING("Running"),
    PAUSED("Paused"),
    TERMINATED("Terminated"),
    ERROR("Error");

    val isActive: Boolean
        get() = this == INITIALIZING || this == RUNNING || this == PAUSED
}

/**
 * Negotiated DAP server capabilities returned from `initialize`.
 */
data class DapCapabilities(
    val supportsConfigurationDoneRequest: Boolean = false,
    val supportsFunctionBreakpoints: Boolean = false,
    val supportsConditionalBreakpoints: Boolean = false,
    val supportsHitConditionalBreakpoints: Boolean = false,
    val supportsEvaluateForHovers: Boolean = false,
    val supportsStepBack: Boolean = false,
    val supportsSetVariable: Boolean = false,
    val supportsRestartFrame: Boolean = false,
    val supportsTerminateRequest: Boolean = false,
    val supportsLogPoints: Boolean = false,
    val exceptionBreakpointFilters: List<DapExceptionFilter> = emptyList()
) {
    companion object {
        fun fromJson(body: JSONObject?): DapCapabilities {
            if (body == null) return DapCapabilities()
            val filtersArr = body.optJSONArray("exceptionBreakpointFilters")
            val filters = mutableListOf<DapExceptionFilter>()
            if (filtersArr != null) {
                for (i in 0 until filtersArr.length()) {
                    val item = filtersArr.optJSONObject(i) ?: continue
                    filters.add(
                        DapExceptionFilter(
                            filter = item.optString("filter", ""),
                            label = item.optString("label", item.optString("filter", "Exceptions")),
                            defaultEnabled = item.optBoolean("default", false)
                        )
                    )
                }
            }
            return DapCapabilities(
                supportsConfigurationDoneRequest = body.optBoolean(
                    "supportsConfigurationDoneRequest",
                    false
                ),
                supportsFunctionBreakpoints = body.optBoolean("supportsFunctionBreakpoints", false),
                supportsConditionalBreakpoints = body.optBoolean(
                    "supportsConditionalBreakpoints",
                    false
                ),
                supportsHitConditionalBreakpoints = body.optBoolean(
                    "supportsHitConditionalBreakpoints",
                    false
                ),
                supportsEvaluateForHovers = body.optBoolean("supportsEvaluateForHovers", false),
                supportsStepBack = body.optBoolean("supportsStepBack", false),
                supportsSetVariable = body.optBoolean("supportsSetVariable", false),
                supportsRestartFrame = body.optBoolean("supportsRestartFrame", false),
                supportsTerminateRequest = body.optBoolean("supportsTerminateRequest", false),
                supportsLogPoints = body.optBoolean("supportsLogPoints", false),
                exceptionBreakpointFilters = filters
            )
        }
    }
}

data class DapExceptionFilter(
    val filter: String,
    val label: String,
    val defaultEnabled: Boolean = false
)

/**
 * Represents a Debug Adapter launch/attach configuration (compatible with `.cosmic/launch.json`
 * and language-plugin contributed [DapServerProvider] definitions).
 */
data class DapLaunchConfig(
    val name: String,
    val adapterType: String,
    val providerId: String? = null,
    val requestType: DapRequestType = DapRequestType.LAUNCH,
    val transportMode: DapTransportMode = DapTransportMode.PROVIDER,
    val adapterCommand: String = "",
    val adapterArgs: List<String> = emptyList(),
    val host: String = "127.0.0.1",
    val port: Int = 5678,
    val program: String = "\${file}",
    val programArgs: List<String> = emptyList(),
    val cwd: String = "\${workspaceFolder}",
    val env: Map<String, String> = emptyMap(),
    val stopOnEntry: Boolean = false,
    val extraLaunchArgs: Map<String, Any?> = emptyMap()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("type", adapterType)
        if (!providerId.isNullOrBlank()) {
            put("providerId", providerId)
        }
        put("request", requestType.id)
        put("transport", transportMode.id)
        if (adapterCommand.isNotBlank()) {
            put("adapterCommand", adapterCommand)
            put("adapterArgs", JSONArray(adapterArgs))
        }
        if (transportMode == DapTransportMode.SOCKET) {
            put("host", host)
            put("port", port)
        }
        put("program", program)
        put("args", JSONArray(programArgs))
        put("cwd", cwd)
        val envObj = JSONObject()
        env.forEach { (k, v) -> envObj.put(k, v) }
        put("env", envObj)
        put("stopOnEntry", stopOnEntry)
        if (extraLaunchArgs.isNotEmpty()) {
            val extraObj = JSONObject()
            extraLaunchArgs.forEach { (k, v) ->
                if (v != null) extraObj.put(k, v)
            }
            put("extraLaunchArgs", extraObj)
        }
    }

    fun resolveVariables(projectRoot: File, activeFile: File?): DapLaunchConfig {
        fun expand(value: String): String {
            var result = value
                .replace("\${workspaceFolderBasename}", projectRoot.name)
                .replace("\${workspaceFolder}", projectRoot.absolutePath)
            if (activeFile != null) {
                result = result
                    .replace("\${file}", activeFile.absolutePath)
                    .replace("\${fileBasename}", activeFile.name)
                    .replace("\${fileBasenameNoExtension}", activeFile.nameWithoutExtension)
                    .replace(
                        "\${fileDirname}",
                        activeFile.parentFile?.absolutePath ?: projectRoot.absolutePath
                    )
            }
            return result
        }
        return copy(
            adapterCommand = expand(adapterCommand),
            adapterArgs = adapterArgs.map(::expand),
            program = expand(program),
            programArgs = programArgs.map(::expand),
            cwd = expand(cwd),
            env = env.mapValues { (_, v) -> expand(v) },
            extraLaunchArgs = extraLaunchArgs.mapValues { (_, v) ->
                if (v is String) expand(v) else v
            }
        )
    }

    companion object {
        fun fromContributedAdapter(
            adapter: ContributedDapAdapter,
            project: Project,
            activeFile: File?
        ): DapLaunchConfig {
            return DapLaunchConfig(
                name = adapter.displayName,
                adapterType = adapter.adapterType,
                providerId = adapter.id,
                requestType = DapRequestType.fromId(adapter.requestType),
                transportMode = DapTransportMode.PROVIDER,
                program = adapter.defaultProgram,
                programArgs = adapter.defaultArgs,
                cwd = adapter.defaultWorkingDirectory,
                env = adapter.defaultEnvironment,
                stopOnEntry = adapter.stopOnEntry,
                extraLaunchArgs = adapter.resolveExtraLaunchArgs(project, activeFile)
            )
        }

        fun fromJson(obj: JSONObject): DapLaunchConfig {
            val adapterArgsArr = obj.optJSONArray("adapterArgs")
            val adapterArgs = mutableListOf<String>()
            if (adapterArgsArr != null) {
                for (i in 0 until adapterArgsArr.length()) {
                    adapterArgs.add(adapterArgsArr.optString(i))
                }
            }
            val argsArr = obj.optJSONArray("args")
            val progArgs = mutableListOf<String>()
            if (argsArr != null) {
                for (i in 0 until argsArr.length()) {
                    progArgs.add(argsArr.optString(i))
                }
            }
            val envObj = obj.optJSONObject("env")
            val envMap = mutableMapOf<String, String>()
            if (envObj != null) {
                val keys = envObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    envMap[k] = envObj.optString(k, "")
                }
            }
            val extraObj = obj.optJSONObject("extraLaunchArgs")
            val extraMap = mutableMapOf<String, Any?>()
            if (extraObj != null) {
                val keys = extraObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    extraMap[k] = extraObj.opt(k)
                }
            }
            val providerId = obj.optString("providerId", "").takeIf { it.isNotBlank() }
            val defaultTransport = if (providerId != null) "provider" else "stdio"
            return DapLaunchConfig(
                name = obj.optString("name", "Debug Configuration"),
                adapterType = obj.optString("type", "dap"),
                providerId = providerId,
                requestType = DapRequestType.fromId(obj.optString("request", "launch")),
                transportMode = DapTransportMode.fromId(
                    obj.optString(
                        "transport",
                        defaultTransport
                    )
                ),
                adapterCommand = obj.optString("adapterCommand", ""),
                adapterArgs = adapterArgs,
                host = obj.optString("host", "127.0.0.1"),
                port = obj.optInt("port", 5678),
                program = obj.optString("program", "\${file}"),
                programArgs = progArgs,
                cwd = obj.optString("cwd", "\${workspaceFolder}"),
                env = envMap,
                stopOnEntry = obj.optBoolean("stopOnEntry", false),
                extraLaunchArgs = extraMap
            )
        }

        fun genericSocketPreset(): DapLaunchConfig = DapLaunchConfig(
            name = "Attach to Remote DAP Server (TCP Socket)",
            adapterType = "remote",
            providerId = null,
            requestType = DapRequestType.ATTACH,
            transportMode = DapTransportMode.SOCKET,
            host = "127.0.0.1",
            port = 5678,
            program = "\${file}",
            cwd = "\${workspaceFolder}",
            stopOnEntry = false
        )

        fun buildConfigsFromProviders(
            providers: List<ContributedDapAdapter>,
            project: Project?,
            activeFile: File?
        ): List<DapLaunchConfig> {
            val dummyProject = project ?: Project(
                root = File("."),
                language = org.cosmicide.project.Language.Empty
            )
            val matchedConfigs = mutableListOf<DapLaunchConfig>()
            val otherConfigs = mutableListOf<DapLaunchConfig>()

            for (provider in providers.sortedByDescending { it.priority }) {
                val cfg = fromContributedAdapter(provider, dummyProject, activeFile)
                if (provider.supports(dummyProject, activeFile)) {
                    matchedConfigs.add(cfg)
                } else {
                    otherConfigs.add(cfg)
                }
            }
            return matchedConfigs + otherConfigs + listOf(genericSocketPreset())
        }
    }
}

/**
 * DAP thread representation from `threads` response.
 */
data class DapThread(
    val id: Int,
    val name: String
)

/**
 * DAP stack frame representation from `stackTrace` response.
 */
data class DapStackFrame(
    val id: Int,
    val name: String,
    val sourcePath: String?,
    val sourceName: String?,
    val line: Int,   // 1-based DAP line
    val column: Int, // 1-based DAP column
    val presentationHint: String = "normal"
) {
    val editorLine: Int
        get() = (line - 1).coerceAtLeast(0)

    val editorColumn: Int
        get() = (column - 1).coerceAtLeast(0)
}

/**
 * DAP variable scope (`Locals`, `Globals`, `Registers`, etc.) from `scopes` response.
 */
data class DapScope(
    val name: String,
    val variablesReference: Int,
    val expensive: Boolean = false,
    val namedVariables: Int? = null,
    val indexedVariables: Int? = null
)

/**
 * DAP variable entry from `variables` response.
 */
data class DapVariable(
    val name: String,
    val value: String,
    val type: String? = null,
    val variablesReference: Int = 0,
    val evaluateName: String? = null,
    val parentVariablesReference: Int = 0
) {
    val isExpandable: Boolean
        get() = variablesReference > 0
}

/**
 * Result of evaluating a watch expression or REPL expression via DAP `evaluate`.
 */
data class DapWatchResult(
    val expression: String,
    val result: String,
    val type: String? = null,
    val variablesReference: Int = 0,
    val isError: Boolean = false
)

/**
 * Output category in the DAP Debug Console.
 */
enum class DapOutputCategory(val id: String, val label: String) {
    CONSOLE("console", "Console"),
    STDOUT("stdout", "Stdout"),
    STDERR("stderr", "Stderr"),
    TELEMETRY("telemetry", "Protocol"),
    REPL("repl", "REPL");

    companion object {
        fun fromId(id: String?): DapOutputCategory =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CONSOLE
    }
}

/**
 * Single log/output entry in the DAP Debug Console.
 */
data class DapOutputEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val category: DapOutputCategory = DapOutputCategory.CONSOLE,
    val text: String,
    val sourcePath: String? = null,
    val line: Int? = null
)
