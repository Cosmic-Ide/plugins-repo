package org.cosmicide.plugins.dap.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.cosmicide.core.editor.state.EditorState
import org.cosmicide.editor.EditorBreakpointInfo
import org.cosmicide.editor.EditorBreakpointListener
import org.cosmicide.editor.EditorDebuggerService
import org.cosmicide.editor.EditorExecutionPosition
import org.cosmicide.plugin.api.Disposable
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observeTopic
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugins.dap.api.ContributedDapAdapter
import org.cosmicide.plugins.dap.api.DapAdapterConnection
import org.cosmicide.plugins.dap.api.DapPluginContract
import org.cosmicide.plugins.dap.protocol.DapCapabilities
import org.cosmicide.plugins.dap.protocol.DapLaunchConfig
import org.cosmicide.plugins.dap.protocol.DapOutputCategory
import org.cosmicide.plugins.dap.protocol.DapOutputEntry
import org.cosmicide.plugins.dap.protocol.DapScope
import org.cosmicide.plugins.dap.protocol.DapSessionState
import org.cosmicide.plugins.dap.protocol.DapStackFrame
import org.cosmicide.plugins.dap.protocol.DapThread
import org.cosmicide.plugins.dap.protocol.DapTransport
import org.cosmicide.plugins.dap.protocol.DapTransportMode
import org.cosmicide.plugins.dap.protocol.DapVariable
import org.cosmicide.plugins.dap.protocol.DapWatchResult
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.workspace.WorkspaceService
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates the Debug Adapter Protocol (DAP) session lifecycle.
 *
 * Language plugins contribute their language-specific debuggers via
 * [DapPluginContract.ADAPTER_EXTENSION_POINT], while [DapSessionManager] provides the
 * protocol engine, breakpoint synchronization, call stack, variable/watch trees, REPL,
 * and visual editor highlighting via [IdeServices.DEBUGGER].
 */
object DapSessionManager {

    const val TOOL_WINDOW_TAB_ID = "dap-debugger"
    const val SETTING_VERBOSE_PROTOCOL_LOGS = "verboseProtocolLogs"

    @Volatile
    private var pluginContext: PluginContext? = null
    private var managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var breakpointSubscription: Disposable? = null

    @Volatile
    private var isUpdatingVerifiedLines: Boolean = false

    private val editorStatesByPath = ConcurrentHashMap<String, WeakReference<EditorState>>()
    private val emptyProjectFlow = MutableStateFlow<Project?>(null).asStateFlow()
    private val emptyFileFlow = MutableStateFlow<File?>(null).asStateFlow()
    private val emptyBreakpointsFlow =
        MutableStateFlow<Map<String, List<EditorBreakpointInfo>>>(emptyMap()).asStateFlow()
    private val emptyExecutionPositionFlow =
        MutableStateFlow<EditorExecutionPosition?>(null).asStateFlow()

    private var activeTransport: DapTransport? = null
    private var activeProviderConnection: DapAdapterConnection? = null
    private var activeProcess: Process? = null
    private var activeSocket: Socket? = null
    private var initializedSignal: CompletableDeferred<Unit>? = null

    private val eventContributedAdapters =
        java.util.concurrent.ConcurrentHashMap<String, ContributedDapAdapter>()

    private val _contributedProviders = MutableStateFlow<List<ContributedDapAdapter>>(emptyList())
    val contributedProviders: StateFlow<List<ContributedDapAdapter>> =
        _contributedProviders.asStateFlow()

    private val _sessionState = MutableStateFlow(DapSessionState.IDLE)
    val sessionState: StateFlow<DapSessionState> = _sessionState.asStateFlow()

    private val _statusDetail = MutableStateFlow("Ready to debug")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _capabilities = MutableStateFlow(DapCapabilities())
    val capabilities: StateFlow<DapCapabilities> = _capabilities.asStateFlow()

    private val _availableConfigs = MutableStateFlow(listOf(DapLaunchConfig.genericSocketPreset()))
    val availableConfigs: StateFlow<List<DapLaunchConfig>> = _availableConfigs.asStateFlow()

    private val _selectedConfig = MutableStateFlow(DapLaunchConfig.genericSocketPreset())
    val selectedConfig: StateFlow<DapLaunchConfig> = _selectedConfig.asStateFlow()

    private val _threads = MutableStateFlow<List<DapThread>>(emptyList())
    val threads: StateFlow<List<DapThread>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow<Int?>(null)
    val activeThreadId: StateFlow<Int?> = _activeThreadId.asStateFlow()

    private val _stackFrames = MutableStateFlow<List<DapStackFrame>>(emptyList())
    val stackFrames: StateFlow<List<DapStackFrame>> = _stackFrames.asStateFlow()

    private val _activeFrame = MutableStateFlow<DapStackFrame?>(null)
    val activeFrame: StateFlow<DapStackFrame?> = _activeFrame.asStateFlow()

    private val _scopes = MutableStateFlow<List<DapScope>>(emptyList())
    val scopes: StateFlow<List<DapScope>> = _scopes.asStateFlow()

    private val _variablesByRef = MutableStateFlow<Map<Int, List<DapVariable>>>(emptyMap())
    val variablesByRef: StateFlow<Map<Int, List<DapVariable>>> = _variablesByRef.asStateFlow()

    private val _watchExpressions = MutableStateFlow<List<String>>(emptyList())
    val watchExpressions: StateFlow<List<String>> = _watchExpressions.asStateFlow()

    private val _watchResults = MutableStateFlow<Map<String, DapWatchResult>>(emptyMap())
    val watchResults: StateFlow<Map<String, DapWatchResult>> = _watchResults.asStateFlow()

    private val _consoleEntries = MutableStateFlow<List<DapOutputEntry>>(emptyList())
    val consoleEntries: StateFlow<List<DapOutputEntry>> = _consoleEntries.asStateFlow()

    private val _verboseProtocolLogs = MutableStateFlow(false)
    val verboseProtocolLogs: StateFlow<Boolean> = _verboseProtocolLogs.asStateFlow()

    fun debuggerService(): EditorDebuggerService? =
        pluginContext?.services?.get(IdeServices.DEBUGGER)

    fun workspaceService(): WorkspaceService? =
        pluginContext?.services?.get(IdeServices.WORKSPACE)

    fun activeProject(): Project? = workspaceService()?.activeProject?.value

    fun activeFile(): File? = workspaceService()?.activeFile?.value

    fun activeProjectFlow(): StateFlow<Project?> =
        workspaceService()?.activeProject ?: emptyProjectFlow

    fun activeFileFlow(): StateFlow<File?> =
        workspaceService()?.activeFile ?: emptyFileFlow

    fun breakpointsFlow(): StateFlow<Map<String, List<EditorBreakpointInfo>>> =
        debuggerService()?.breakpointsFlow ?: emptyBreakpointsFlow

    fun executionPositionFlow(): StateFlow<EditorExecutionPosition?> =
        debuggerService()?.executionPosition ?: emptyExecutionPositionFlow

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalFile.absolutePath }.getOrElse { file.absolutePath }

    fun registerEditorState(file: File, state: EditorState) {
        editorStatesByPath[canonicalKey(file)] = WeakReference(state)
    }

    fun unregisterEditorState(file: File, state: EditorState) {
        val key = canonicalKey(file)
        if (editorStatesByPath[key]?.get() === state) {
            editorStatesByPath.remove(key)
        }
    }

    fun getCursorLine(file: File?): Int? {
        val target = file ?: return null
        return editorStatesByPath[canonicalKey(target)]?.get()?.cursorPosition?.line
    }

    fun getFileLines(file: File): List<String> {
        val state = editorStatesByPath[canonicalKey(file)]?.get()
        if (state != null) {
            return (0 until state.buffer.lineCount).map { state.buffer.getLine(it) }
        }
        return runCatching { file.readLines() }.getOrDefault(emptyList())
    }

    fun getAllBreakpoints(project: Project?): List<EditorBreakpointInfo> =
        debuggerService()?.getAllBreakpoints(project).orEmpty()

    fun toggleBreakpoint(file: File, line: Int): Boolean =
        debuggerService()?.toggleBreakpoint(file, line) == true

    fun setBreakpoint(
        file: File,
        line: Int,
        enabled: Boolean,
        condition: String? = null,
        hitCondition: String? = null,
        logMessage: String? = null,
        verified: Boolean = true
    ) {
        debuggerService()?.setBreakpoint(
            file,
            line,
            enabled,
            condition,
            hitCondition,
            logMessage,
            verified
        )
    }

    fun clearAllBreakpoints(project: Project?) {
        debuggerService()?.clearAllBreakpoints(project)
    }

    fun navigateTo(file: File, line: Int, column: Int = 0) {
        val debugger = debuggerService()
        if (debugger != null) {
            debugger.navigateTo(file, line, column)
        } else {
            workspaceService()?.openFile(file, line, column)
        }
    }

    fun openToolWindowTab(tabId: String) {
        debuggerService()?.openToolWindowTab(tabId)
    }

    fun init(context: PluginContext) {
        pluginContext = context
        _verboseProtocolLogs.value =
            context.settings.getBoolean(SETTING_VERBOSE_PROTOCOL_LOGS, false)
        context.launch {
            context.settings.observeBoolean(SETTING_VERBOSE_PROTOCOL_LOGS, false)
                .collect { enabled ->
                    _verboseProtocolLogs.value = enabled
                }
        }

        breakpointSubscription?.dispose()
        breakpointSubscription = debuggerService()?.addBreakpointListener(
            EditorBreakpointListener { file, breakpoints ->
                if (!isUpdatingVerifiedLines && _sessionState.value.isActive) {
                    managerScope.launch {
                        syncBreakpointsForFile(file, breakpoints)
                    }
                }
            }
        )
        // Observe all language-contributed DAP adapters dynamically via inter-plugin ExtensionPoint
        context.launch {
            context.extensions.observe(DapPluginContract.ADAPTER_EXTENSION_POINT)
                .collect { rawMaps ->
                    val parsed = rawMaps.mapNotNull { DapPluginContract.parseDescriptor(it) }
                    mergeAndPublishProviders(parsed)
                }
        }
        // Also observe inter-plugin event bus registrations on "dap.adapter.register"
        context.launch {
            context.events.observeTopic<Map<*, *>>(DapPluginContract.EVENT_REGISTER_ADAPTER)
                .collect { rawMap ->
                    val adapter = DapPluginContract.parseDescriptor(rawMap) ?: return@collect
                    eventContributedAdapters[adapter.id] = adapter
                    discoverProviders()
                    reloadProjectConfigs(activeProject(), activeFile())
                }
        }
        // Broadcast query event so any event-driven language plugin can announce its DAP adapter
        context.events.emit(
            DapPluginContract.EVENT_QUERY_ADAPTERS,
            mapOf("requester" to "org.cosmicide.plugins.dap")
        )
    }

    fun shutdown() {
        stopSession()
        breakpointSubscription?.dispose()
        breakpointSubscription = null
        editorStatesByPath.clear()
        eventContributedAdapters.clear()
        pluginContext = null
        managerScope.cancel()
        managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private fun mergeAndPublishProviders(extensionAdapters: List<ContributedDapAdapter>): List<ContributedDapAdapter> {
        val mergedById = LinkedHashMap<String, ContributedDapAdapter>()
        for (adapter in extensionAdapters) {
            mergedById[adapter.id] = adapter
        }
        for ((id, adapter) in eventContributedAdapters) {
            mergedById.putIfAbsent(id, adapter)
        }
        val list = mergedById.values.sortedByDescending { it.priority }
        _contributedProviders.value = list
        reloadProjectConfigs(activeProject(), activeFile())
        return list
    }

    fun discoverProviders(): List<ContributedDapAdapter> {
        val ctx = pluginContext ?: return _contributedProviders.value
        val rawMaps = ctx.extensions.extensions(DapPluginContract.ADAPTER_EXTENSION_POINT)
        val parsed = rawMaps.mapNotNull { DapPluginContract.parseDescriptor(it) }
        val mergedById = LinkedHashMap<String, ContributedDapAdapter>()
        for (adapter in parsed) {
            mergedById[adapter.id] = adapter
        }
        for ((id, adapter) in eventContributedAdapters) {
            mergedById.putIfAbsent(id, adapter)
        }
        val latest = mergedById.values.sortedByDescending { it.priority }
        _contributedProviders.value = latest
        return latest
    }

    fun reloadProjectConfigs(project: Project?, activeFile: File? = null) {
        val providers = discoverProviders()
        val configs = DapLaunchConfigStore.loadConfigs(project, activeFile, providers)
        _availableConfigs.value = configs
        if (project != null) {
            val matchingProvider = providers.firstOrNull {
                it.supports(project, activeFile)
            }
            if (matchingProvider != null) {
                val matchingCfg = configs.firstOrNull { it.providerId == matchingProvider.id }
                if (matchingCfg != null) {
                    _selectedConfig.value = matchingCfg
                    return
                }
            }
        }
        if (_selectedConfig.value !in configs && configs.isNotEmpty()) {
            _selectedConfig.value = configs.first()
        }
    }

    fun selectConfig(config: DapLaunchConfig) {
        _selectedConfig.value = config
    }

    fun setVerboseProtocolLogs(enabled: Boolean) {
        _verboseProtocolLogs.value = enabled
        pluginContext?.settings?.putBoolean(SETTING_VERBOSE_PROTOCOL_LOGS, enabled)
    }

    fun clearConsole() {
        _consoleEntries.value = emptyList()
    }

    fun addWatchExpression(expression: String) {
        val trimmed = expression.trim()
        if (trimmed.isEmpty()) return
        if (trimmed !in _watchExpressions.value) {
            _watchExpressions.value = _watchExpressions.value + trimmed
        }
        if (_sessionState.value == DapSessionState.PAUSED) {
            managerScope.launch {
                refreshWatches(_activeFrame.value?.id)
            }
        }
    }

    fun removeWatchExpression(expression: String) {
        _watchExpressions.value = _watchExpressions.value - expression
        _watchResults.value = _watchResults.value - expression
    }

    fun startAutoDebugSession(project: Project, activeFile: File?) {
        reloadProjectConfigs(project, activeFile)
        openToolWindowTab(TOOL_WINDOW_TAB_ID)
        startSession(project, activeFile, _selectedConfig.value)
    }

    fun startSession(
        project: Project,
        activeFile: File?,
        config: DapLaunchConfig = _selectedConfig.value
    ) {
        stopSession()
        val resolved = config.resolveVariables(project.root, activeFile)
        updateState(DapSessionState.INITIALIZING, "Starting ${resolved.name}...")
        openToolWindowTab(TOOL_WINDOW_TAB_ID)

        appendConsole(
            DapOutputCategory.CONSOLE,
            "▶ Starting DAP session '${resolved.name}' (${resolved.transportMode.label}, ${resolved.requestType.label})"
        )

        managerScope.launch {
            runCatching {
                val initDeferred = CompletableDeferred<Unit>()
                initializedSignal = initDeferred

                val transport = when (resolved.transportMode) {
                    DapTransportMode.PROVIDER -> openProviderTransport(
                        project,
                        activeFile,
                        resolved
                    )

                    DapTransportMode.STDIO -> openCustomStdioTransport(project, resolved)
                    DapTransportMode.SOCKET -> openSocketTransport(resolved)
                }
                activeTransport = transport
                transport.start()

                // 1. Send `initialize`
                val initArgs = JSONObject().apply {
                    put("clientID", "cosmic-ide")
                    put("clientName", "Cosmic IDE Visual Debugger")
                    put("adapterID", resolved.adapterType)
                    put("pathFormat", "path")
                    put("linesStartAt1", true)
                    put("columnsStartAt1", true)
                    put("supportsVariableType", true)
                    put("supportsVariablePaging", false)
                    put("supportsRunInTerminalRequest", true)
                }
                val initResp = transport.sendRequest("initialize", initArgs)
                if (!initResp.optBoolean("success", true)) {
                    val errMsg = initResp.optString("message", "DAP initialize failed")
                    throw IllegalStateException(errMsg)
                }
                _capabilities.value = DapCapabilities.fromJson(initResp.optJSONObject("body"))

                // 2. Send `launch` or `attach`
                val launchDeferred = managerScope.launch {
                    val reqArgs = JSONObject().apply {
                        put("name", resolved.name)
                        put("type", resolved.adapterType)
                        put("request", resolved.requestType.id)
                        put("program", resolved.program)
                        put("args", JSONArray(resolved.programArgs))
                        put("cwd", resolved.cwd)
                        put("stopOnEntry", resolved.stopOnEntry)
                        put("console", "internalConsole")
                        if (resolved.transportMode == DapTransportMode.SOCKET) {
                            put("host", resolved.host)
                            put("port", resolved.port)
                        }
                        for ((k, v) in resolved.extraLaunchArgs) {
                            if (v != null) put(k, v)
                        }
                    }
                    val resp =
                        transport.sendRequest(resolved.requestType.id, reqArgs, timeoutMs = 20_000L)
                    if (!resp.optBoolean("success", true)) {
                        appendConsole(
                            DapOutputCategory.STDERR,
                            "DAP ${resolved.requestType.id} warning: ${resp.optString("message")}"
                        )
                    }
                }

                // 3. Wait for `initialized` event (or timeout gracefully after 3.5s)
                withTimeoutOrNull(3_500L) {
                    initDeferred.await()
                }

                // 4. Sync all breakpoints from EditorDebuggerService
                syncAllBreakpoints(project)

                // 5. Send `configurationDone` if supported
                if (_capabilities.value.supportsConfigurationDoneRequest) {
                    runCatching {
                        transport.sendRequest("configurationDone", JSONObject())
                    }
                }

                launchDeferred.join()
                if (_sessionState.value == DapSessionState.INITIALIZING) {
                    updateState(DapSessionState.RUNNING, "Running ${File(resolved.program).name}")
                }
            }.onFailure { err ->
                appendConsole(
                    DapOutputCategory.STDERR,
                    "✖ DAP session failed: ${err.message ?: err}"
                )
                updateState(DapSessionState.ERROR, err.message ?: "Failed to start DAP adapter")
                cleanupResources()
            }
        }
    }

    fun stopSession() {
        val currentTransport = activeTransport
        if (currentTransport != null && _sessionState.value.isActive) {
            managerScope.launch {
                runCatching {
                    val disconnectArgs = JSONObject().apply {
                        put("terminateDebuggee", true)
                    }
                    withTimeoutOrNull(1_500L) {
                        currentTransport.sendRequest(
                            "disconnect",
                            disconnectArgs,
                            timeoutMs = 1_500L
                        )
                    }
                }
                cleanupResources()
            }
        } else {
            cleanupResources()
        }
        debuggerService()?.clearExecutionPosition()
        _threads.value = emptyList()
        _activeThreadId.value = null
        _stackFrames.value = emptyList()
        _activeFrame.value = null
        _scopes.value = emptyList()
        _variablesByRef.value = emptyMap()
        if (_sessionState.value.isActive) {
            updateState(DapSessionState.TERMINATED, "Session stopped")
        }
    }

    fun continueExecution() {
        val transport = activeTransport ?: return
        val threadId = _activeThreadId.value ?: 1
        managerScope.launch {
            runCatching {
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.RUNNING, "Running...")
                transport.sendRequest("continue", JSONObject().put("threadId", threadId))
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Continue failed: ${it.message}")
            }
        }
    }

    fun pauseExecution() {
        val transport = activeTransport ?: return
        val threadId = _activeThreadId.value ?: 1
        managerScope.launch {
            runCatching {
                transport.sendRequest("pause", JSONObject().put("threadId", threadId))
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Pause failed: ${it.message}")
            }
        }
    }

    fun stepOver() {
        val transport = activeTransport ?: return
        val threadId = _activeThreadId.value ?: 1
        managerScope.launch {
            runCatching {
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.RUNNING, "Stepping over...")
                transport.sendRequest("next", JSONObject().put("threadId", threadId))
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Step over failed: ${it.message}")
            }
        }
    }

    fun stepInto() {
        val transport = activeTransport ?: return
        val threadId = _activeThreadId.value ?: 1
        managerScope.launch {
            runCatching {
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.RUNNING, "Stepping into...")
                transport.sendRequest("stepIn", JSONObject().put("threadId", threadId))
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Step into failed: ${it.message}")
            }
        }
    }

    fun stepOut() {
        val transport = activeTransport ?: return
        val threadId = _activeThreadId.value ?: 1
        managerScope.launch {
            runCatching {
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.RUNNING, "Stepping out...")
                transport.sendRequest("stepOut", JSONObject().put("threadId", threadId))
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Step out failed: ${it.message}")
            }
        }
    }

    fun selectThread(threadId: Int) {
        _activeThreadId.value = threadId
        managerScope.launch {
            fetchStackTrace(threadId)
        }
    }

    fun selectStackFrame(frame: DapStackFrame) {
        _activeFrame.value = frame
        managerScope.launch {
            fetchScopesAndVariables(frame)
        }
    }

    fun expandVariable(variable: DapVariable) {
        if (variable.variablesReference <= 0) return
        managerScope.launch {
            fetchVariablesForRef(variable.variablesReference)
        }
    }

    fun evaluateReplExpression(expression: String) {
        val trimmed = expression.trim()
        if (trimmed.isEmpty()) return
        appendConsole(DapOutputCategory.REPL, "> $trimmed")
        val transport = activeTransport
        if (transport == null || !_sessionState.value.isActive) {
            appendConsole(DapOutputCategory.STDERR, "No active DAP session to evaluate '$trimmed'")
            return
        }
        managerScope.launch {
            val args = JSONObject().apply {
                put("expression", trimmed)
                put("context", "repl")
                _activeFrame.value?.id?.let { put("frameId", it) }
            }
            runCatching {
                val resp = transport.sendRequest("evaluate", args)
                if (resp.optBoolean("success", true)) {
                    val body = resp.optJSONObject("body")
                    val result = body?.optString("result", "") ?: ""
                    val type = body?.optString("type", "")?.takeIf { it.isNotBlank() }
                    val formatted = if (type != null) "$result ($type)" else result
                    appendConsole(DapOutputCategory.REPL, "=> $formatted")
                } else {
                    appendConsole(
                        DapOutputCategory.STDERR,
                        resp.optString("message", "Evaluation error")
                    )
                }
            }.onFailure {
                appendConsole(DapOutputCategory.STDERR, "Evaluation failed: ${it.message}")
            }
        }
    }

    /**
     * Opens a DAP transport using a language-plugin contributed [ContributedDapAdapter].
     */
    private suspend fun openProviderTransport(
        project: Project,
        activeFile: File?,
        config: DapLaunchConfig
    ): DapTransport = withContext(Dispatchers.IO) {
        val providers = discoverProviders()
        val provider = providers.firstOrNull { it.id == config.providerId }
            ?: providers.firstOrNull { it.supports(project, activeFile) }
            ?: throw IllegalStateException(
                "No DAP debugger provider installed for ${activeFile?.name ?: project.name}. " +
                        "Install the corresponding language plugin (e.g. Python, C/C++, Rust, Java) or configure a custom adapter in Launch Config."
            )

        appendConsole(
            DapOutputCategory.CONSOLE,
            "ℹ Connecting to language-contributed DAP provider '${provider.displayName}' (${provider.id})"
        )
        val processService = pluginContext?.services?.get(IdeServices.TOOL_PROCESS)
        val connection = provider.openConnection(project, activeFile, processService)
        activeProviderConnection = connection
        connection.start()

        connection.errorStream?.let { errStream ->
            managerScope.launch(Dispatchers.IO) {
                runCatching {
                    BufferedReader(InputStreamReader(errStream)).useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                appendConsole(
                                    DapOutputCategory.STDERR,
                                    "[${provider.adapterType}] $line"
                                )
                            }
                        }
                    }
                }
            }
        }

        DapTransport(
            rawInput = connection.inputStream,
            output = connection.outputStream,
            scope = managerScope,
            onEvent = ::handleDapEvent,
            onReverseRequest = ::handleReverseRequest,
            onProtocolLog = { dir, json ->
                if (_verboseProtocolLogs.value) {
                    appendConsole(DapOutputCategory.TELEMETRY, "$dir $json")
                }
            },
            onClosed = { cause ->
                if (cause != null && _sessionState.value.isActive) {
                    appendConsole(
                        DapOutputCategory.STDERR,
                        "DAP transport closed: ${cause.message}"
                    )
                }
            }
        )
    }

    /**
     * Opens a custom user-defined stdio DAP adapter from `.cosmic/launch.json`.
     */
    private suspend fun openCustomStdioTransport(
        project: Project,
        config: DapLaunchConfig
    ): DapTransport =
        withContext(Dispatchers.IO) {
            val ctx = pluginContext ?: throw IllegalStateException("PluginContext not initialized")
            val processService = ctx.services.get(IdeServices.TOOL_PROCESS)
                ?: throw IllegalStateException("ToolProcessService is unavailable")

            val cmd = config.adapterCommand.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Custom stdio DAP configuration requires an adapterCommand")
            val workDir = File(config.cwd).takeIf { it.exists() } ?: project.root

            val proc = processService.start(
                CommandRequest(
                    command = cmd,
                    arguments = config.adapterArgs,
                    workingDirectory = workDir,
                    environment = config.env
                ),
                redirectErrorStream = false
            )
            activeProcess = proc

            managerScope.launch(Dispatchers.IO) {
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream)).useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                appendConsole(DapOutputCategory.STDERR, "[adapter] $line")
                            }
                        }
                    }
                }
            }

            DapTransport(
                rawInput = proc.inputStream,
                output = proc.outputStream,
                scope = managerScope,
                onEvent = ::handleDapEvent,
                onReverseRequest = ::handleReverseRequest,
                onProtocolLog = { dir, json ->
                    if (_verboseProtocolLogs.value) {
                        appendConsole(DapOutputCategory.TELEMETRY, "$dir $json")
                    }
                },
                onClosed = { cause ->
                    if (cause != null && _sessionState.value.isActive) {
                        appendConsole(
                            DapOutputCategory.STDERR,
                            "DAP transport closed: ${cause.message}"
                        )
                    }
                }
            )
        }

    private suspend fun openSocketTransport(config: DapLaunchConfig): DapTransport =
        withContext(Dispatchers.IO) {
            val socket = Socket()
            socket.connect(InetSocketAddress(config.host, config.port), 5_000)
            activeSocket = socket
            appendConsole(
                DapOutputCategory.CONSOLE,
                "Connected to remote DAP server at ${config.host}:${config.port}"
            )
            DapTransport(
                rawInput = socket.getInputStream(),
                output = socket.getOutputStream(),
                scope = managerScope,
                onEvent = ::handleDapEvent,
                onReverseRequest = ::handleReverseRequest,
                onProtocolLog = { dir, json ->
                    if (_verboseProtocolLogs.value) {
                        appendConsole(DapOutputCategory.TELEMETRY, "$dir $json")
                    }
                },
                onClosed = { cause ->
                    if (cause != null && _sessionState.value.isActive) {
                        appendConsole(DapOutputCategory.STDERR, "Socket closed: ${cause.message}")
                    }
                }
            )
        }

    private suspend fun syncAllBreakpoints(project: Project) {
        val allBps = getAllBreakpoints(project)
        val byFile = allBps.groupBy { it.file }
        for ((file, bps) in byFile) {
            syncBreakpointsForFile(file, bps)
        }
    }

    private suspend fun syncBreakpointsForFile(
        file: File,
        breakpoints: List<EditorBreakpointInfo>
    ) {
        val transport = activeTransport ?: return
        val bpArray = JSONArray()
        for (bp in breakpoints) {
            val bpObj = JSONObject().apply {
                put("line", bp.dapLine)
                if (!bp.condition.isNullOrBlank()) put("condition", bp.condition)
                if (!bp.hitCondition.isNullOrBlank()) put("hitCondition", bp.hitCondition)
                if (!bp.logMessage.isNullOrBlank()) put("logMessage", bp.logMessage)
            }
            bpArray.put(bpObj)
        }
        val args = JSONObject().apply {
            put(
                "source",
                JSONObject().apply {
                    put("name", file.name)
                    put("path", file.absolutePath)
                }
            )
            put("breakpoints", bpArray)
            put("sourceModified", false)
        }

        val resp =
            runCatching { transport.sendRequest("setBreakpoints", args) }.getOrNull() ?: return
        if (resp.optBoolean("success", true)) {
            val respBps = resp.optJSONObject("body")?.optJSONArray("breakpoints") ?: return
            val verifiedEditorLines = mutableSetOf<Int>()
            for (i in 0 until respBps.length()) {
                val item = respBps.optJSONObject(i) ?: continue
                val verified = item.optBoolean("verified", true)
                val dapLine = item.optInt("line", breakpoints.getOrNull(i)?.dapLine ?: 1)
                if (verified) {
                    verifiedEditorLines.add((dapLine - 1).coerceAtLeast(0))
                }
            }
            val debugger = debuggerService() ?: return
            isUpdatingVerifiedLines = true
            try {
                for (bp in debugger.getBreakpoints(file)) {
                    val isVerified = bp.line in verifiedEditorLines
                    if (bp.verified != isVerified) {
                        debugger.setBreakpoint(
                            file = file,
                            line = bp.line,
                            enabled = true,
                            condition = bp.condition,
                            hitCondition = bp.hitCondition,
                            logMessage = bp.logMessage,
                            verified = isVerified
                        )
                    }
                }
            } finally {
                isUpdatingVerifiedLines = false
            }
        }
    }

    private suspend fun handleDapEvent(eventName: String, body: JSONObject?) {
        when (eventName) {
            "initialized" -> {
                initializedSignal?.complete(Unit)
            }

            "stopped" -> {
                val reason = body?.optString("reason", "breakpoint") ?: "breakpoint"
                val threadId = body?.optInt("threadId", 1) ?: 1
                _activeThreadId.value = threadId
                updateState(DapSessionState.PAUSED, "Paused on $reason (thread #$threadId)")
                appendConsole(DapOutputCategory.CONSOLE, "⏸ Paused on $reason (thread #$threadId)")
                fetchThreadsAndStack(threadId)
            }

            "continued" -> {
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.RUNNING, "Running...")
            }

            "output" -> {
                val category = DapOutputCategory.fromId(body?.optString("category", "console"))
                val outputText = body?.optString("output", "") ?: ""
                val srcPath =
                    body?.optJSONObject("source")?.optString("path")?.takeIf { it.isNotBlank() }
                val line = body?.optInt("line", -1)?.takeIf { it > 0 }
                if (outputText.isNotEmpty()) {
                    appendConsole(category, outputText.trimEnd('\r', '\n'), srcPath, line)
                }
            }

            "terminated", "exited" -> {
                val exitCode = body?.optInt("exitCode", 0)
                val msg = if (exitCode != null && eventName == "exited") {
                    "Process exited with code $exitCode"
                } else {
                    "Debug session terminated"
                }
                appendConsole(DapOutputCategory.CONSOLE, "⏹ $msg")
                debuggerService()?.clearExecutionPosition()
                updateState(DapSessionState.TERMINATED, msg)
                cleanupResources()
            }
        }
    }

    private suspend fun handleReverseRequest(
        seq: Int,
        command: String,
        arguments: JSONObject?
    ): JSONObject? {
        if (command == "runInTerminal") {
            val argsArr = arguments?.optJSONArray("args")
            val cwd = arguments?.optString("cwd").orEmpty()
            val cmdList = mutableListOf<String>()
            if (argsArr != null) {
                for (i in 0 until argsArr.length()) {
                    cmdList.add(argsArr.optString(i))
                }
            }
            if (cmdList.isNotEmpty()) {
                val ctx = pluginContext
                val procService = ctx?.services?.get(IdeServices.TOOL_PROCESS)
                if (procService != null) {
                    procService.start(
                        CommandRequest(
                            command = cmdList.first(),
                            arguments = cmdList.drop(1),
                            workingDirectory = File(cwd).takeIf { it.exists() }
                                ?: activeProject()?.root ?: File(".")
                        ),
                        redirectErrorStream = true
                    )
                    return JSONObject()
                }
            }
        }
        return JSONObject()
    }

    private suspend fun fetchThreadsAndStack(preferredThreadId: Int) {
        val transport = activeTransport ?: return
        val threadsResp = runCatching { transport.sendRequest("threads", JSONObject()) }.getOrNull()
        val parsedThreads = mutableListOf<DapThread>()
        val threadsArr = threadsResp?.optJSONObject("body")?.optJSONArray("threads")
        if (threadsArr != null) {
            for (i in 0 until threadsArr.length()) {
                val t = threadsArr.optJSONObject(i) ?: continue
                parsedThreads.add(
                    DapThread(
                        id = t.optInt("id", i + 1),
                        name = t.optString("name", "Thread #${i + 1}")
                    )
                )
            }
        }
        if (parsedThreads.isEmpty()) {
            parsedThreads.add(DapThread(preferredThreadId, "MainThread"))
        }
        _threads.value = parsedThreads
        val targetThread =
            parsedThreads.firstOrNull { it.id == preferredThreadId }?.id ?: parsedThreads.first().id
        _activeThreadId.value = targetThread
        fetchStackTrace(targetThread)
    }

    private suspend fun fetchStackTrace(threadId: Int) {
        val transport = activeTransport ?: return
        val args = JSONObject().apply {
            put("threadId", threadId)
            put("startFrame", 0)
            put("levels", 50)
        }
        val resp = runCatching { transport.sendRequest("stackTrace", args) }.getOrNull() ?: return
        val framesArr = resp.optJSONObject("body")?.optJSONArray("stackFrames") ?: JSONArray()
        val parsedFrames = mutableListOf<DapStackFrame>()
        for (i in 0 until framesArr.length()) {
            val f = framesArr.optJSONObject(i) ?: continue
            val src = f.optJSONObject("source")
            parsedFrames.add(
                DapStackFrame(
                    id = f.optInt("id", i + 1),
                    name = f.optString("name", "<frame>"),
                    sourcePath = src?.optString("path")?.takeIf { it.isNotBlank() },
                    sourceName = src?.optString("name")?.takeIf { it.isNotBlank() },
                    line = f.optInt("line", 1),
                    column = f.optInt("column", 1),
                    presentationHint = f.optString("presentationHint", "normal")
                )
            )
        }
        _stackFrames.value = parsedFrames
        val topFrame =
            parsedFrames.firstOrNull { it.sourcePath != null } ?: parsedFrames.firstOrNull()
        _activeFrame.value = topFrame
        if (topFrame != null) {
            fetchScopesAndVariables(topFrame)
        }
    }

    private suspend fun fetchScopesAndVariables(frame: DapStackFrame) {
        val transport = activeTransport ?: return
        val resp = runCatching {
            transport.sendRequest("scopes", JSONObject().put("frameId", frame.id))
        }.getOrNull()
        val scopesArr = resp?.optJSONObject("body")?.optJSONArray("scopes") ?: JSONArray()
        val parsedScopes = mutableListOf<DapScope>()
        for (i in 0 until scopesArr.length()) {
            val s = scopesArr.optJSONObject(i) ?: continue
            parsedScopes.add(
                DapScope(
                    name = s.optString("name", "Locals"),
                    variablesReference = s.optInt("variablesReference", 0),
                    expensive = s.optBoolean("expensive", false),
                    namedVariables = s.optInt("namedVariables", -1).takeIf { it >= 0 },
                    indexedVariables = s.optInt("indexedVariables", -1).takeIf { it >= 0 }
                )
            )
        }
        _scopes.value = parsedScopes

        val nonExpensiveScopes = parsedScopes.filter { !it.expensive || parsedScopes.size == 1 }
        val allVarsForInline = mutableListOf<DapVariable>()
        for (scope in nonExpensiveScopes) {
            if (scope.variablesReference > 0) {
                val vars = fetchVariablesForRef(scope.variablesReference)
                allVarsForInline.addAll(vars)
            }
        }

        refreshWatches(frame.id)

        val sourcePath = frame.sourcePath
        if (sourcePath != null) {
            val sourceFile = File(sourcePath)
            val lines = getFileLines(sourceFile)
            val inlineMap = computeInlineValuesForSource(
                sourceLines = lines,
                stoppedEditorLine = frame.editorLine,
                variables = allVarsForInline
            )
            debuggerService()?.setExecutionPosition(
                EditorExecutionPosition(
                    projectRoot = activeProject()?.root,
                    file = sourceFile,
                    line = frame.editorLine,
                    column = frame.editorColumn,
                    threadId = _activeThreadId.value,
                    frameName = frame.name,
                    inlineValues = inlineMap
                ),
                navigateToLine = true
            )
        }
    }

    private suspend fun fetchVariablesForRef(variablesReference: Int): List<DapVariable> {
        val transport = activeTransport ?: return emptyList()
        val resp = runCatching {
            transport.sendRequest(
                "variables",
                JSONObject().put("variablesReference", variablesReference)
            )
        }.getOrNull() ?: return emptyList()
        val varsArr = resp.optJSONObject("body")?.optJSONArray("variables") ?: JSONArray()
        val list = mutableListOf<DapVariable>()
        for (i in 0 until varsArr.length()) {
            val v = varsArr.optJSONObject(i) ?: continue
            list.add(
                DapVariable(
                    name = v.optString("name", ""),
                    value = v.optString("value", ""),
                    type = v.optString("type", "").takeIf { it.isNotBlank() },
                    variablesReference = v.optInt("variablesReference", 0),
                    evaluateName = v.optString("evaluateName", "").takeIf { it.isNotBlank() },
                    parentVariablesReference = variablesReference
                )
            )
        }
        _variablesByRef.value = _variablesByRef.value + (variablesReference to list)
        return list
    }

    private suspend fun refreshWatches(frameId: Int?) {
        val transport = activeTransport ?: return
        val expressions = _watchExpressions.value
        if (expressions.isEmpty()) return
        val updated = mutableMapOf<String, DapWatchResult>()
        for (expr in expressions) {
            val args = JSONObject().apply {
                put("expression", expr)
                put("context", "watch")
                if (frameId != null) put("frameId", frameId)
            }
            val resp = runCatching { transport.sendRequest("evaluate", args) }.getOrNull()
            if (resp != null && resp.optBoolean("success", true)) {
                val body = resp.optJSONObject("body")
                updated[expr] = DapWatchResult(
                    expression = expr,
                    result = body?.optString("result", "") ?: "",
                    type = body?.optString("type", "")?.takeIf { it.isNotBlank() },
                    variablesReference = body?.optInt("variablesReference", 0) ?: 0,
                    isError = body?.optString("type") == "error"
                )
            } else {
                updated[expr] = DapWatchResult(
                    expression = expr,
                    result = resp?.optString("message", "<unavailable>") ?: "<unavailable>",
                    isError = true
                )
            }
        }
        _watchResults.value = updated
    }

    private fun updateState(newState: DapSessionState, detail: String) {
        _sessionState.value = newState
        _statusDetail.value = detail
    }

    private fun appendConsole(
        category: DapOutputCategory,
        text: String,
        sourcePath: String? = null,
        line: Int? = null
    ) {
        val current = _consoleEntries.value
        val next = (current + DapOutputEntry(
            category = category,
            text = text,
            sourcePath = sourcePath,
            line = line
        )).takeLast(500)
        _consoleEntries.value = next
    }

    private fun cleanupResources() {
        runCatching { activeTransport?.close() }
        activeTransport = null
        runCatching { activeProviderConnection?.close() }
        activeProviderConnection = null
        runCatching { activeProcess?.destroyForcibly() }
        activeProcess = null
        runCatching { activeSocket?.close() }
        activeSocket = null
        initializedSignal = null
    }

    /**
     * Computes inline variable annotations (`lineIndex -> "x = 42  •  items = [1, 2]"`) for source lines
     * near [stoppedEditorLine] by matching identifier tokens against current local [variables].
     */
    fun computeInlineValuesForSource(
        sourceLines: List<String>,
        stoppedEditorLine: Int,
        variables: List<DapVariable>
    ): Map<Int, String> {
        if (sourceLines.isEmpty() || variables.isEmpty()) return emptyMap()
        val varMap = variables
            .filter { it.name.isNotBlank() && !it.name.startsWith("__") }
            .associateBy { it.name }
        if (varMap.isEmpty()) return emptyMap()

        val result = mutableMapOf<Int, String>()
        val startLine = (stoppedEditorLine - 25).coerceAtLeast(0)
        val endLine = (stoppedEditorLine + 5).coerceAtMost(sourceLines.lastIndex)
        val tokenRegex = Regex("\\b[A-Za-z_][A-Za-z0-9_]*\\b")

        for (lineIdx in startLine..endLine) {
            val rawLine = sourceLines[lineIdx]
            val codePart = rawLine.substringBefore("//").substringBefore("#")
            if (codePart.isBlank()) continue
            val matchedPairs = LinkedHashSet<String>()
            for (match in tokenRegex.findAll(codePart)) {
                val ident = match.value
                val variable = varMap[ident] ?: continue
                val conciseVal = variable.value.replace("\n", " ").let {
                    if (it.length > 48) it.take(45) + "..." else it
                }
                matchedPairs.add("$ident = $conciseVal")
                if (matchedPairs.size >= 4) break
            }
            if (matchedPairs.isNotEmpty()) {
                result[lineIdx] = matchedPairs.joinToString("  •  ")
            }
        }
        return result
    }
}
