package org.cosmicide.plugins.http.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cosmicide.core.editor.state.EditorState
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.settings
import org.cosmicide.plugins.http.model.HttpEnvironment
import org.cosmicide.plugins.http.model.HttpRequestSpec
import org.cosmicide.plugins.http.model.HttpResponseResult
import org.cosmicide.plugins.http.model.ParsedHttpDocument
import org.cosmicide.plugins.http.parser.HttpFileParser
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Project
import org.cosmicide.workspace.WorkspaceService
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object HttpSessionManager {

    const val TOOL_WINDOW_TAB_ID = "http-client"
    const val SETTING_SHOW_INLINE_LENSES = "showInlineSendLenses"
    const val SETTING_TIMEOUT_SECONDS = "requestTimeoutSeconds"
    const val SETTING_FOLLOW_REDIRECTS = "followRedirects"
    const val SETTING_VERIFY_SSL = "verifySsl"
    const val SETTING_MAX_RESPONSE_SIZE_KB = "maxResponseSizeKb"
    const val SETTING_DEFAULT_ENVIRONMENT = "defaultEnvironment"
    const val SETTING_MAX_HISTORY_ENTRIES = "maxHistoryEntries"
    private const val ENV_FILE_RELATIVE_PATH = ".cosmic/http-env.json"

    @Volatile
    private var pluginContext: PluginContext? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveEnvJob: Job? = null
    private val inFlightRequests = AtomicInteger(0)

    private val emptyProjectFlow = MutableStateFlow<Project?>(null).asStateFlow()
    private val emptyFileFlow = MutableStateFlow<File?>(null).asStateFlow()

    private val editorStatesByPath = ConcurrentHashMap<String, WeakReference<EditorState>>()
    private val parsedDocsByPath = ConcurrentHashMap<String, ParsedHttpDocument>()
    private val requestSpecsByResponseId = ConcurrentHashMap<String, HttpRequestSpec>()

    private val _parsedDocumentsFlow = MutableStateFlow<Map<String, ParsedHttpDocument>>(emptyMap())
    val parsedDocumentsFlow: StateFlow<Map<String, ParsedHttpDocument>> =
        _parsedDocumentsFlow.asStateFlow()

    private val _workspaceRequests = MutableStateFlow<List<HttpRequestSpec>>(emptyList())
    val workspaceRequests: StateFlow<List<HttpRequestSpec>> = _workspaceRequests.asStateFlow()

    private val _activeRequest = MutableStateFlow(
        HttpRequestSpec(
            name = "Get Sample Todo",
            url = "https://jsonplaceholder.typicode.com/todos/1"
        )
    )
    val activeRequest: StateFlow<HttpRequestSpec> = _activeRequest.asStateFlow()

    private val _environments = MutableStateFlow(HttpEnvironment.defaultEnvironments())
    val environments: StateFlow<List<HttpEnvironment>> = _environments.asStateFlow()

    private val _selectedEnvironmentName = MutableStateFlow("dev")
    val selectedEnvironmentName: StateFlow<String> = _selectedEnvironmentName.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _sendingRequestId = MutableStateFlow<String?>(null)
    val sendingRequestId: StateFlow<String?> = _sendingRequestId.asStateFlow()

    private val _latestResponse = MutableStateFlow<HttpResponseResult?>(null)
    val latestResponse: StateFlow<HttpResponseResult?> = _latestResponse.asStateFlow()

    private val _responseByLine = MutableStateFlow<Map<String, HttpResponseResult>>(emptyMap())
    val responseByLine: StateFlow<Map<String, HttpResponseResult>> = _responseByLine.asStateFlow()

    private val _history = MutableStateFlow<List<HttpResponseResult>>(emptyList())
    val history: StateFlow<List<HttpResponseResult>> = _history.asStateFlow()

    var showResponseBottomSheet by mutableStateOf(false)
    var showInlineSendLenses by mutableStateOf(true)

    fun init(context: PluginContext) {
        pluginContext = context
        showInlineSendLenses = context.settings.getBoolean(SETTING_SHOW_INLINE_LENSES, true)
        val defaultEnv = context.settings.getString(SETTING_DEFAULT_ENVIRONMENT, "dev").ifBlank { "dev" }
        _selectedEnvironmentName.value = defaultEnv
        context.launch {
            context.settings.observeBoolean(SETTING_SHOW_INLINE_LENSES, true).collect { enabled ->
                showInlineSendLenses = enabled
            }
        }
    }

    fun shutdown() {
        showResponseBottomSheet = false
        saveEnvJob?.cancel()
        saveEnvJob = null
        pluginContext = null
        inFlightRequests.set(0)
        editorStatesByPath.clear()
        parsedDocsByPath.clear()
        requestSpecsByResponseId.clear()
        _parsedDocumentsFlow.value = emptyMap()
        _workspaceRequests.value = emptyList()
        _responseByLine.value = emptyMap()
        _history.value = emptyList()
        _latestResponse.value = null
        _isSending.value = false
        _sendingRequestId.value = null
        HttpClientExecutor.closeClient()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    fun selectResponse(response: HttpResponseResult) {
        _latestResponse.value = response
    }

    fun workspaceService(): WorkspaceService? =
        pluginContext?.services?.get(IdeServices.WORKSPACE)

    fun activeProject(): Project? = workspaceService()?.activeProject?.value

    fun activeProjectFlow(): StateFlow<Project?> =
        workspaceService()?.activeProject ?: emptyProjectFlow

    fun activeFileFlow(): StateFlow<File?> =
        workspaceService()?.activeFile ?: emptyFileFlow

    fun canonicalKey(file: File): String =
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

    fun getEditorState(file: File?): EditorState? {
        if (file == null) return null
        return editorStatesByPath[canonicalKey(file)]?.get()
    }

    fun updateParsedDocument(file: File, content: String): ParsedHttpDocument {
        val key = canonicalKey(file)
        val parsed = HttpFileParser.parse(content, file)
        parsedDocsByPath[key] = parsed
        _parsedDocumentsFlow.value = HashMap(parsedDocsByPath)
        return parsed
    }

    fun getParsedDocument(file: File?): ParsedHttpDocument? {
        if (file == null) return null
        val key = canonicalKey(file)
        return parsedDocsByPath[key] ?: if (file.isFile) {
            runCatching { updateParsedDocument(file, file.readText()) }.getOrNull()
        } else null
    }

    fun loadProjectEnvironments(project: Project?) {
        if (project == null) return
        scope.launch {
            val envFile = File(project.root, ENV_FILE_RELATIVE_PATH)
            if (envFile.isFile) {
                val loaded = runCatching {
                    HttpEnvironment.parseEnvFile(envFile.readText())
                }.getOrNull()
                if (loaded != null) {
                    _environments.value = loaded
                    if (_selectedEnvironmentName.value !in loaded.map { it.name }) {
                        _selectedEnvironmentName.value = loaded.first().name
                    }
                }
            }
            scanWorkspaceHttpFilesSuspend(project)
        }
    }

    fun saveProjectEnvironments(project: Project, envs: List<HttpEnvironment>) {
        _environments.value = envs
        saveEnvJob?.cancel()
        saveEnvJob = scope.launch {
            delay(300)
            runCatching {
                val envFile = File(project.root, ENV_FILE_RELATIVE_PATH)
                envFile.parentFile?.mkdirs()
                envFile.writeText(HttpEnvironment.serializeEnvFile(envs))
            }
        }
    }

    fun selectEnvironment(name: String) {
        _selectedEnvironmentName.value = name
    }

    fun activeEnvironmentVariables(): Map<String, String> {
        val envName = _selectedEnvironmentName.value
        return _environments.value.firstOrNull { it.name == envName }?.variables.orEmpty()
    }

    fun scanWorkspaceHttpFiles(project: Project) {
        scope.launch {
            scanWorkspaceHttpFilesSuspend(project)
        }
    }

    private suspend fun scanWorkspaceHttpFilesSuspend(project: Project) = withContext(Dispatchers.IO) {
        val found = mutableListOf<HttpRequestSpec>()
        runCatching {
            project.root.walkTopDown()
                .maxDepth(4)
                .filter { it.isFile && HttpFileParser.isHttpFile(it) }
                .forEach { file ->
                    val doc = updateParsedDocument(file, file.readText())
                    found.addAll(doc.requests)
                }
        }
        if (found.isNotEmpty()) {
            _workspaceRequests.value = found
        }
    }

    fun updateActiveRequest(spec: HttpRequestSpec) {
        _activeRequest.value = spec
    }

    fun clearHistory() {
        requestSpecsByResponseId.clear()
        _history.value = emptyList()
    }

    fun getRequestForHistory(responseId: String): HttpRequestSpec? =
        requestSpecsByResponseId[responseId]

    fun sendRequest(
        spec: HttpRequestSpec = _activeRequest.value,
        fileVariables: Map<String, String>? = null,
        openBottomSheet: Boolean = true
    ) {
        _activeRequest.value = spec
        inFlightRequests.incrementAndGet()
        _isSending.value = true
        _sendingRequestId.value = spec.id
        if (openBottomSheet) {
            showResponseBottomSheet = true
        }

        val resolvedFileVars = fileVariables
            ?: spec.sourceFile?.let { parsedDocsByPath[canonicalKey(it)]?.fileVariables }
            ?: emptyMap()
        val envVars = activeEnvironmentVariables()
        val s = pluginContext?.settings
        val options = HttpClientOptions(
            timeoutSeconds = s?.getInt(SETTING_TIMEOUT_SECONDS, 30) ?: 30,
            followRedirects = s?.getBoolean(SETTING_FOLLOW_REDIRECTS, true) ?: true,
            verifySsl = s?.getBoolean(SETTING_VERIFY_SSL, true) ?: true,
            maxResponseSizeKb = s?.getInt(SETTING_MAX_RESPONSE_SIZE_KB, 2048) ?: 2048
        )
        val maxHistory = (s?.getInt(SETTING_MAX_HISTORY_ENTRIES, 50) ?: 50).coerceIn(10, 200)

        scope.launch {
            try {
                val response = HttpClientExecutor.execute(
                    spec = spec,
                    envVariables = envVars,
                    fileVariables = resolvedFileVars,
                    options = options
                )
                requestSpecsByResponseId[response.id] = spec
                _latestResponse.value = response
                if (spec.sourceFile != null) {
                    val lineKey = "${canonicalKey(spec.sourceFile)}:${spec.requestLine}"
                    _responseByLine.update { it + (lineKey to response) }
                }
                _history.update { current ->
                    val next = (listOf(response) + current).take(maxHistory)
                    next
                }
            } finally {
                if (inFlightRequests.decrementAndGet() <= 0) {
                    inFlightRequests.set(0)
                    _isSending.value = false
                    _sendingRequestId.value = null
                }
            }
        }
    }

    fun saveRequestToHttpFile(
        project: Project,
        spec: HttpRequestSpec,
        targetFile: File? = null
    ): File {
        val file = if (targetFile != null && HttpFileParser.isHttpFile(targetFile)) {
            targetFile
        } else {
            File(project.root, "requests.http")
        }
        val block = HttpFileParser.formatToHttpBlock(spec)
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            val header =
                "# Cosmic IDE HTTP Requests\n@baseUrl = https://jsonplaceholder.typicode.com\n\n"
            file.writeText(header + block)
        } else {
            val existing = file.readText()
            val sep =
                if (existing.endsWith("\n\n")) "" else if (existing.endsWith("\n")) "\n" else "\n\n"
            file.writeText(existing + sep + block)
        }
        updateParsedDocument(file, file.readText())
        scanWorkspaceHttpFiles(project)
        return file
    }

    fun ensureSampleHttpFile(project: Project): File {
        val file = File(project.root, "requests.http")
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText(HttpFileParser.defaultSampleHttpFileContent())
        }
        updateParsedDocument(file, file.readText())
        scanWorkspaceHttpFiles(project)
        return file
    }
}
