package org.cosmicide.plugins.http.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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

/**
 * Central state manager for the HTTP / REST API Client plugin.
 *
 * Bridges `.http` / `.rest` files opened in the code editor (including inline Send Request
 * CodeLens buttons and gutter actions) with the Response Bottom Sheet and the dedicated
 * Mobile Insomnia "REST Client" tab.
 */
object HttpSessionManager {

    const val TOOL_WINDOW_TAB_ID = "http-client"
    const val SETTING_SHOW_INLINE_LENSES = "showInlineSendLenses"
    private const val ENV_FILE_RELATIVE_PATH = ".cosmic/http-env.json"

    @Volatile
    private var pluginContext: PluginContext? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val emptyProjectFlow = MutableStateFlow<Project?>(null).asStateFlow()
    private val emptyFileFlow = MutableStateFlow<File?>(null).asStateFlow()

    fun init(context: PluginContext) {
        pluginContext = context
        showInlineSendLenses = context.settings.getBoolean(SETTING_SHOW_INLINE_LENSES, true)
        context.launch {
            context.settings.observeBoolean(SETTING_SHOW_INLINE_LENSES, true).collect { enabled ->
                showInlineSendLenses = enabled
            }
        }
    }

    fun shutdown() {
        showResponseBottomSheet = false
        pluginContext = null
        editorStatesByPath.clear()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    fun workspaceService(): WorkspaceService? =
        pluginContext?.services?.get(IdeServices.WORKSPACE)

    fun activeProject(): Project? = workspaceService()?.activeProject?.value

    fun activeProjectFlow(): StateFlow<Project?> =
        workspaceService()?.activeProject ?: emptyProjectFlow

    fun activeFileFlow(): StateFlow<File?> =
        workspaceService()?.activeFile ?: emptyFileFlow

    private val editorStatesByPath = ConcurrentHashMap<String, WeakReference<EditorState>>()
    private val parsedDocsByPath = ConcurrentHashMap<String, ParsedHttpDocument>()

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
        val envFile = File(project.root, ENV_FILE_RELATIVE_PATH)
        if (envFile.isFile) {
            val loaded = HttpEnvironment.parseEnvFile(envFile.readText())
            _environments.value = loaded
            if (_selectedEnvironmentName.value !in loaded.map { it.name }) {
                _selectedEnvironmentName.value = loaded.first().name
            }
        }
        scanWorkspaceHttpFiles(project)
    }

    fun saveProjectEnvironments(project: Project, envs: List<HttpEnvironment>) {
        _environments.value = envs
        val envFile = File(project.root, ENV_FILE_RELATIVE_PATH)
        envFile.parentFile?.mkdirs()
        envFile.writeText(HttpEnvironment.serializeEnvFile(envs))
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
    }

    fun updateActiveRequest(spec: HttpRequestSpec) {
        _activeRequest.value = spec
    }

    /**
     * Executes [spec] and opens the formatted Response Bottom Sheet (when [openBottomSheet] is true).
     */
    fun sendRequest(
        spec: HttpRequestSpec = _activeRequest.value,
        fileVariables: Map<String, String>? = null,
        openBottomSheet: Boolean = true
    ) {
        _activeRequest.value = spec
        _isSending.value = true
        _sendingRequestId.value = spec.id
        if (openBottomSheet) {
            showResponseBottomSheet = true
        }

        val resolvedFileVars = fileVariables
            ?: spec.sourceFile?.let { getParsedDocument(it)?.fileVariables }
            ?: emptyMap()
        val envVars = activeEnvironmentVariables()

        scope.launch {
            val response = HttpClientExecutor.execute(
                spec = spec,
                envVariables = envVars,
                fileVariables = resolvedFileVars
            )
            _latestResponse.value = response
            if (spec.sourceFile != null) {
                val lineKey = "${canonicalKey(spec.sourceFile)}:${spec.requestLine}"
                _responseByLine.value += (lineKey to response)
            }
            _history.value = (listOf(response) + _history.value).take(50)
            _isSending.value = false
            _sendingRequestId.value = null
        }
    }

    /**
     * Appends [spec] to `requests.http` in [project] (or creates `requests.http` if none exists)
     * and returns the updated [File].
     */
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

    /**
     * Creates or opens a sample `requests.http` file in the project root.
     */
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
