package org.cosmicide.plugins.http.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cosmicide.core.editor.state.EditorState
import org.cosmicide.editor.CustomEditorTabProvider
import org.cosmicide.editor.EditorPreviewPresentation
import org.cosmicide.plugins.http.editor.HttpTabManager
import org.cosmicide.plugins.http.engine.HttpSessionManager
import org.cosmicide.plugins.http.model.HttpAuthType
import org.cosmicide.plugins.http.model.HttpBodyType
import org.cosmicide.plugins.http.model.HttpEnvironment
import org.cosmicide.plugins.http.model.HttpKeyValue
import org.cosmicide.plugins.http.model.HttpMethod
import org.cosmicide.plugins.http.model.HttpRequestSpec
import org.cosmicide.plugins.http.model.HttpResponseResult
import org.cosmicide.plugins.http.parser.HttpFileParser
import org.cosmicide.project.Project
import org.cosmicide.ui.EditorOverlayProvider
import org.cosmicide.ui.EditorToolWindowProvider
import org.cosmicide.ui.PluginScreenProvider
import org.cosmicide.ui.ToolWindowLocation
import java.io.File
import kotlin.math.roundToInt

/**
 * 1. EditorOverlayProvider for `.http` / `.rest` files:
 *    - Renders floating clickable "▶ Send" CodeLens pills anchored to each HTTP request
 *      line in the editor, plus inline status/latency pills (e.g., `200 • 84ms`) when available.
 *    - Renders a floating bottom toolbar on `.http` files to switch Environments (`dev`, `local`, `prod`),
 *      re-open the Response Sheet, or jump to the dedicated `REST Client` tab.
 *    - Hosts the formatted JSON / Headers / Cookies / cURL Response `ModalBottomSheet` whenever a
 *      Send lens button or gutter play icon is tapped.
 */
object HttpEditorOverlayProvider : EditorOverlayProvider {

    override val id: String = "org.cosmicide.plugins.http.overlay"
    override val displayName: String = "HTTP Send Request CodeLens & Response Sheet"
    override val description: String =
        "Inline Send Request CodeLens buttons on .http/.rest files and formatted JSON response bottom sheet"

    override fun supports(project: Project, file: File?): Boolean {
        return HttpFileParser.isHttpFile(file) || HttpSessionManager.showResponseBottomSheet
    }

    @Composable
    override fun Content(project: Project, file: File?) {
        LaunchedEffect(project.root.absolutePath) {
            HttpSessionManager.loadProjectEnvironments(project)
        }

        val isHttp = HttpFileParser.isHttpFile(file)
        val editorState = remember(file?.absolutePath) {
            HttpSessionManager.getEditorState(file)
        } ?: HttpSessionManager.getEditorState(file)

        val latestResponse by HttpSessionManager.latestResponse.collectAsState()
        val isSending by HttpSessionManager.isSending.collectAsState()
        val activeRequest by HttpSessionManager.activeRequest.collectAsState()

        Box(modifier = Modifier.fillMaxSize()) {
            if (isHttp && file != null && editorState != null) {
                HttpFileInlineLensOverlay(
                    editor = editorState,
                    project = project,
                    file = file
                )
            }

            if (HttpSessionManager.showResponseBottomSheet) {
                HttpResponseBottomSheet(
                    response = latestResponse,
                    isLoading = isSending,
                    activeRequest = activeRequest,
                    onDismiss = { HttpSessionManager.showResponseBottomSheet = false },
                    onResend = {
                        val docVars =
                            file?.let { HttpSessionManager.getParsedDocument(it)?.fileVariables }
                        HttpSessionManager.sendRequest(
                            spec = activeRequest,
                            fileVariables = docVars,
                            openBottomSheet = true
                        )
                    },
                    onOpenInRestTab = {
                        HttpSessionManager.updateActiveRequest(activeRequest)
                        HttpSessionManager.showResponseBottomSheet = false
                        HttpTabManager.openRestClientTab(project)
                    }
                )
            }
        }
    }
}

@Composable
private fun HttpFileInlineLensOverlay(
    editor: EditorState,
    project: Project,
    file: File
) {
    val scrollY = editor.scrollY
    val lineHeight = editor.lineMetrics?.lineHeight ?: 0f
    val density = LocalDensity.current

    val parsedDocuments by HttpSessionManager.parsedDocumentsFlow.collectAsState()
    val canonicalPath = remember(file.absolutePath) { HttpSessionManager.canonicalKey(file) }
    val parsedDoc = parsedDocuments[canonicalPath]
        ?: remember(canonicalPath) { HttpSessionManager.getParsedDocument(file) }

    val responseByLine by HttpSessionManager.responseByLine.collectAsState()
    val isSending by HttpSessionManager.isSending.collectAsState()
    val sendingRequestId by HttpSessionManager.sendingRequestId.collectAsState()
    val latestResponse by HttpSessionManager.latestResponse.collectAsState()
    val environments by HttpSessionManager.environments.collectAsState()
    val selectedEnvName by HttpSessionManager.selectedEnvironmentName.collectAsState()

    val topEditorStatusOffsetPx = with(density) { 26.dp.toPx() }
    val rightMarginDp = 12.dp

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val maxY = constraints.maxHeight.toFloat()
        // Floating CodeLens "▶ Send" pill for every visible request in the .http file
        if (lineHeight > 0f && HttpSessionManager.showInlineSendLenses && parsedDoc != null) {
            for (req in parsedDoc.requests) {
                if (editor.foldingModel.isPhysicalLineHidden(req.requestLine)) continue
                val visualLine = editor.foldingModel.physicalToVisual(req.requestLine)
                val lineY = topEditorStatusOffsetPx + visualLine * lineHeight - scrollY

                if (lineY >= topEditorStatusOffsetPx - lineHeight * 0.5f && lineY <= maxY) {
                    val lineKey = "$canonicalPath:${req.requestLine}"
                    val lastResponseForReq = responseByLine[lineKey]
                    val isThisRunning = isSending && sendingRequestId == req.id

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = rightMarginDp)
                            .offset { IntOffset(0, lineY.roundToInt()) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (lastResponseForReq != null && !isThisRunning) {
                            StatusSummaryChip(
                                response = lastResponseForReq,
                                onClick = {
                                    HttpSessionManager.updateActiveRequest(req)
                                    HttpSessionManager.selectResponse(lastResponseForReq)
                                    HttpSessionManager.showResponseBottomSheet = true
                                }
                            )
                        }

                        SendCodeLensPill(
                            method = req.method,
                            isLoading = isThisRunning,
                            onClick = {
                                val freshDoc = HttpSessionManager.updateParsedDocument(
                                    file,
                                    editor.buffer.getText()
                                )
                                val freshReq = freshDoc.requests.find {
                                    it.requestLine == req.requestLine
                                } ?: req
                                HttpSessionManager.sendRequest(
                                    spec = freshReq,
                                    fileVariables = freshDoc.fileVariables,
                                    openBottomSheet = true
                                )
                            }
                        )
                    }
                }
            }
        }

        // Bottom floating mini-bar for .http files (Environment selector, Request count, Last Response button, REST Tab)
        Surface(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(12.dp),
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 6.dp,
            shadowElevation = 4.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.95f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.clickable {
                        if (environments.isNotEmpty()) {
                            val idx = environments.indexOfFirst { it.name == selectedEnvName }
                            val next = environments[(idx + 1) % environments.size]
                            HttpSessionManager.selectEnvironment(next.name)
                        }
                    }
                ) {
                    Text(
                        text = "Env: $selectedEnvName",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                Text(
                    text = "${parsedDoc?.requests?.size ?: 0} reqs",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val latest = latestResponse
                if (latest != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = latest.statusBadgeColor.copy(alpha = 0.18f),
                        modifier = Modifier.clickable {
                            HttpSessionManager.showResponseBottomSheet = true
                        }
                    ) {
                        Text(
                            text = "↑ ${latest.statusCode} (${latest.elapsedMs}ms)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = latest.statusBadgeColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.clickable {
                        HttpTabManager.openRestClientTab(project)
                    }
                ) {
                    Text(
                        text = "REST Tab",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SendCodeLensPill(
    method: HttpMethod,
    isLoading: Boolean,
    onClick: () -> Unit
) {
    val badgeColor = method.badgeColor
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.65f)),
        shadowElevation = 3.dp,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = !isLoading, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(11.dp),
                    strokeWidth = 1.8.dp,
                    color = badgeColor
                )
                Text(
                    text = "Sending…",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeColor
                    )
                )
            } else {
                Text(
                    text = "▶ Send ${method.label}",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = badgeColor
                    )
                )
            }
        }
    }
}

@Composable
private fun StatusSummaryChip(
    response: HttpResponseResult,
    onClick: () -> Unit
) {
    val color = response.statusBadgeColor
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.4f)),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = if (response.statusCode > 0) {
                "${response.statusCode} • ${response.elapsedMs}ms"
            } else {
                "ERR • ${response.elapsedMs}ms"
            },
            style = TextStyle(
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = color
            ),
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

/**
 * 2. Dedicated "REST Client" Tab Provider (`.cosmic/REST Client`)
 *    Uses `EditorPreviewPresentation.PREVIEW_ONLY` so opening `.cosmic/REST Client`
 *    creates a dedicated tab in the editor tab bar showing the full Mobile REST client.
 */
object HttpWorkspaceTabProvider : CustomEditorTabProvider {

    override val id: String = "org.cosmicide.plugins.http.restTabPreview"
    override val displayName: String = "REST Client"
    override val description: String = "Dedicated Mobile REST API Client tab"
    override val priority: Int = 400
    override val presentation: EditorPreviewPresentation = EditorPreviewPresentation.PREVIEW_ONLY

    override fun supports(project: Project, file: File): Boolean {
        return HttpTabManager.isRestClientTab(file)
    }

    @Composable
    override fun Content(project: Project, file: File, textContent: String?) {
        MobileWorkspace(
            project = project,
            boundHttpFile = null
        )
    }
}

/**
 * 3. `.http` / `.rest` File Visual Preview Provider (`CODE_AND_PREVIEW`)
 *    Allows users viewing a `.http` file to toggle between the text editor (with inline Send lenses)
 *    and a visual Request Card Deck / Interactive Runner for that `.http` file.
 */
object HttpFilePreviewProvider : CustomEditorTabProvider {

    override val id: String = "org.cosmicide.plugins.http.httpFilePreview"
    override val displayName: String = "HTTP Visual Runner"
    override val description: String = "Visual interactive card runner for .http and .rest files"
    override val priority: Int = 350
    override val presentation: EditorPreviewPresentation =
        EditorPreviewPresentation.CODE_AND_PREVIEW

    override fun supports(project: Project, file: File): Boolean {
        return HttpFileParser.isHttpFile(file)
    }

    @Composable
    override fun Content(project: Project, file: File, textContent: String?) {
        LaunchedEffect(file.absolutePath, textContent) {
            if (textContent != null) {
                HttpSessionManager.updateParsedDocument(file, textContent)
            }
        }
        MobileWorkspace(
            project = project,
            boundHttpFile = file
        )
    }
}

/**
 * 4. Bottom Tool Window Provider ("HTTP Client")
 */
object HttpToolWindowProvider : EditorToolWindowProvider {
    override val id: String = "org.cosmicide.plugins.http.toolwindow"
    override val displayName: String = "HTTP / REST API Client"
    override val description: String = "Mobile-optimized HTTP & REST client tool window"
    override val tabId: String = HttpSessionManager.TOOL_WINDOW_TAB_ID
    override val title: String = "HTTP Client"
    override val icon: String = "http"
    override val location: ToolWindowLocation = ToolWindowLocation.BOTTOM
    override val order: Int = 200

    override fun observeBadgeCount(project: Project): Flow<Int> =
        HttpSessionManager.history.map { it.size }

    @Composable
    override fun Content(project: Project, activeFile: File?) {
        LaunchedEffect(project.root.absolutePath) {
            HttpSessionManager.loadProjectEnvironments(project)
        }
        val httpFile = activeFile?.takeIf { HttpFileParser.isHttpFile(it) }
        MobileWorkspace(
            project = project,
            boundHttpFile = httpFile
        )
    }
}

/**
 * 5. Standalone Plugin Screen Provider
 */
object HttpPluginScreenProvider : PluginScreenProvider {
    override val id: String = "org.cosmicide.plugins.http.screen"
    override val displayName: String = "HTTP / REST API Client"
    override val description: String = "Full-screen mobile HTTP & REST API client"
    override val screenId: String = "http_client"
    override val title: String = "HTTP / REST Client"

    @Composable
    override fun Content() {
        val project by HttpSessionManager.activeProjectFlow().collectAsState()
        val activeFile by HttpSessionManager.activeFileFlow().collectAsState()
        LaunchedEffect(project?.root?.absolutePath) {
            HttpSessionManager.loadProjectEnvironments(project)
        }
        MobileWorkspace(
            project = project,
            boundHttpFile = activeFile?.takeIf { HttpFileParser.isHttpFile(it) },
            hostBottomSheet = true
        )
    }
}

@Composable
fun MobileWorkspace(
    project: Project?,
    boundHttpFile: File?,
    hostBottomSheet: Boolean = false
) {
    val scope = rememberCoroutineScope()
    var topSection by remember { mutableIntStateOf(if (boundHttpFile != null) 1 else 0) }
    val sectionTitles = listOf("Composer", ".http File", "Environments", "History")

    val activeRequest by HttpSessionManager.activeRequest.collectAsState()
    val latestResponse by HttpSessionManager.latestResponse.collectAsState()
    val isSending by HttpSessionManager.isSending.collectAsState()
    val environments by HttpSessionManager.environments.collectAsState()
    val selectedEnvName by HttpSessionManager.selectedEnvironmentName.collectAsState()
    val history by HttpSessionManager.history.collectAsState()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
        ) {
            // Top bar with mode tabs + active environment badge + quick ".http" file creator
            Surface(
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = boundHttpFile?.name ?: "REST Client",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            AssistChip(
                                onClick = {
                                    if (environments.isNotEmpty()) {
                                        val i =
                                            environments.indexOfFirst { it.name == selectedEnvName }
                                        HttpSessionManager.selectEnvironment(environments[(i + 1) % environments.size].name)
                                    }
                                },
                                label = {
                                    Text(
                                        text = "Env: $selectedEnvName",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val res = latestResponse
                            if (res != null) {
                                AssistChip(
                                    onClick = { HttpSessionManager.showResponseBottomSheet = true },
                                    label = {
                                        Text(
                                            text = "${res.statusCode} • ${res.elapsedMs}ms",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = res.statusBadgeColor,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                )
                            }
                            if (project != null && boundHttpFile == null) {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            val sampleFile = withContext(Dispatchers.IO) {
                                                HttpSessionManager.ensureSampleHttpFile(project)
                                            }
                                            HttpTabManager.openFileInEditor(sampleFile)
                                        }
                                    },
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 4.dp
                                    )
                                ) {
                                    Text(
                                        "+ requests.http",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }

                    SecondaryScrollableTabRow(
                        selectedTabIndex = topSection,
                        edgePadding = 8.dp
                    ) {
                        sectionTitles.forEachIndexed { index, title ->
                            Tab(
                                selected = topSection == index,
                                onClick = { topSection = index },
                                text = {
                                    Text(
                                        text = when (index) {
                                            3 -> "History (${history.size})"
                                            else -> title
                                        },
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            )
                        }
                    }
                }
            }

            when (topSection) {
                0 -> RequestComposerView(
                    req = activeRequest,
                    isSending = isSending,
                    project = project,
                    boundHttpFile = boundHttpFile
                )

                1 -> HttpFileCollectionView(
                    project = project,
                    boundHttpFile = boundHttpFile,
                    onEditInComposer = { req ->
                        HttpSessionManager.updateActiveRequest(req)
                        topSection = 0
                    }
                )

                2 -> EnvironmentsManagerView(
                    project = project,
                    environments = environments,
                    selectedEnvName = selectedEnvName
                )

                3 -> RequestHistoryView(
                    history = history,
                    onReplayInComposer = { req ->
                        HttpSessionManager.updateActiveRequest(req)
                        topSection = 0
                    }
                )
            }
        }

        if (hostBottomSheet && HttpSessionManager.showResponseBottomSheet) {
            HttpResponseBottomSheet(
                response = latestResponse,
                isLoading = isSending,
                activeRequest = activeRequest,
                onDismiss = { HttpSessionManager.showResponseBottomSheet = false },
                onResend = {
                    val fileVars =
                        boundHttpFile?.let { HttpSessionManager.getParsedDocument(it)?.fileVariables }
                    HttpSessionManager.sendRequest(
                        spec = activeRequest,
                        fileVariables = fileVars,
                        openBottomSheet = true
                    )
                },
                onOpenInRestTab = null
            )
        }
    }
}

@Composable
private fun RequestComposerView(
    req: HttpRequestSpec,
    isSending: Boolean,
    project: Project?,
    boundHttpFile: File?
) {
    var activeReqTab by remember { mutableIntStateOf(0) }
    val reqTabTitles = listOf(
        "Params (${req.queryParams.count { it.enabled && it.key.isNotBlank() }})",
        "Auth (${req.auth.type.label})",
        "Headers (${req.headers.count { it.enabled && it.key.isNotBlank() }})",
        "Body (${req.bodyType.label})"
    )
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Horizontal Touch Method Selector Pills (GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS, GQL)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HttpMethod.entries.forEach { method ->
                val selected = req.method == method
                val mColor = method.badgeColor
                FilterChip(
                    selected = selected,
                    onClick = {
                        val updatedBodyType = when {
                            method == HttpMethod.GRAPHQL -> HttpBodyType.GRAPHQL
                            method.allowsBody && req.bodyType == HttpBodyType.NONE && req.body.isNotBlank() ->
                                HttpBodyType.JSON

                            else -> req.bodyType
                        }
                        HttpSessionManager.updateActiveRequest(
                            req.copy(method = method, bodyType = updatedBodyType)
                        )
                    },
                    label = {
                        Text(
                            text = method.label,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = mColor.copy(alpha = 0.2f),
                        selectedLabelColor = mColor
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = mColor.copy(alpha = 0.5f),
                        selectedBorderColor = mColor
                    )
                )
            }
        }

        // 2. URL Bar + Big Touch "▶ Send" Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = req.url,
                onValueChange = { HttpSessionManager.updateActiveRequest(req.copy(url = it)) },
                modifier = Modifier.weight(1f),
                label = { Text("Request URL") },
                placeholder = { Text("https://jsonplaceholder.typicode.com/todos/1") },
                singleLine = true,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            )

            Button(
                onClick = {
                    val fileVars = boundHttpFile?.let {
                        HttpSessionManager.getParsedDocument(it)?.fileVariables
                    }
                    HttpSessionManager.sendRequest(
                        spec = req,
                        fileVariables = fileVars,
                        openBottomSheet = true
                    )
                },
                enabled = !isSending && req.url.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = req.method.badgeColor
                )
            ) {
                if (isSending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                } else {
                    Text(
                        text = "▶ Send",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.surface
                    )
                }
            }
        }

        // 3. Collapsible URL snippet helpers (keeps mobile composer calm by default)
        var showUrlSnippets by remember { mutableStateOf(false) }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = showUrlSnippets,
                onClick = { showUrlSnippets = !showUrlSnippets },
                label = { Text("Snippets", style = MaterialTheme.typography.labelSmall) }
            )
            if (showUrlSnippets) {
                val urlSnippets = listOf(
                    "{{baseUrl}}/",
                    "https://",
                    "http://localhost:8080/",
                    "http://10.0.2.2:8080/",
                    "/api/v1/",
                    "?page=1&limit=20",
                    $$"{{$uuid}}"
                )
                urlSnippets.forEach { snippet ->
                    AssistChip(
                        onClick = {
                            val updated =
                                if (snippet.startsWith("http") || snippet.startsWith("{{baseUrl}}")) {
                                    val pathPart = req.url
                                        .removePrefix("https://")
                                        .removePrefix("http://")
                                        .substringAfter("/", "")
                                    if (pathPart.isNotEmpty()) "$snippet$pathPart" else snippet
                                } else {
                                    req.url + snippet
                                }
                            HttpSessionManager.updateActiveRequest(req.copy(url = updated))
                        },
                        label = {
                            Text(
                                text = snippet,
                                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            )
                        }
                    )
                }
            }
        }

        // 4. Request Configuration Tabs (Params | Auth | Headers | Body)
        SecondaryScrollableTabRow(
            selectedTabIndex = activeReqTab,
            edgePadding = 0.dp
        ) {
            reqTabTitles.forEachIndexed { idx, title ->
                Tab(
                    selected = activeReqTab == idx,
                    onClick = { activeReqTab = idx },
                    text = { Text(title, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (activeReqTab) {
                    0 -> QueryParamsEditor(
                        params = req.queryParams,
                        onUpdate = { HttpSessionManager.updateActiveRequest(req.copy(queryParams = it)) }
                    )

                    1 -> AuthEditor(
                        req = req,
                        onUpdate = { HttpSessionManager.updateActiveRequest(it) }
                    )

                    2 -> HeadersEditor(
                        headers = req.headers,
                        onUpdate = { HttpSessionManager.updateActiveRequest(req.copy(headers = it)) }
                    )

                    3 -> BodyEditor(
                        req = req,
                        onUpdate = { HttpSessionManager.updateActiveRequest(it) }
                    )
                }
            }
        }

        // 5. Save to `.http` file or Copy/Import cURL actions
        val clipboard = LocalClipboard.current
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (project != null) {
                OutlinedButton(
                    onClick = {
                        val savedFile = HttpSessionManager.saveRequestToHttpFile(
                            project = project,
                            spec = req,
                            targetFile = boundHttpFile
                        )
                        HttpTabManager.openFileInEditor(savedFile)
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save to .http File", style = MaterialTheme.typography.labelMedium)
                }
            }

            OutlinedButton(
                onClick = {
                    scope.launch {
                        val curl = HttpFileParser.toCurlCommand(
                            spec = req,
                            envVariables = HttpSessionManager.activeEnvironmentVariables()
                        )
                        clipboard.setClipEntry(
                            ClipEntry(
                                ClipData.newPlainText(
                                    "cURL Command",
                                    curl
                                )
                            )
                        )
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Copy as cURL", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = {
                    scope.launch {
                        val clipText = clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text
                        val parsed = HttpFileParser.fromCurlCommand(clipText.toString())
                        if (parsed != null) {
                            HttpSessionManager.updateActiveRequest(parsed)
                        }
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Import cURL", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun QueryParamsEditor(
    params: List<HttpKeyValue>,
    onUpdate: (List<HttpKeyValue>) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (params.isEmpty()) {
            Text(
                text = "No query parameters configured. Tap '+ Add Param' below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        params.forEachIndexed { idx, param ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Checkbox(
                    checked = param.enabled,
                    onCheckedChange = { checked ->
                        val next = params.toMutableList()
                        next[idx] = param.copy(enabled = checked)
                        onUpdate(next)
                    }
                )
                OutlinedTextField(
                    value = param.key,
                    onValueChange = { k ->
                        val next = params.toMutableList()
                        next[idx] = param.copy(key = k)
                        onUpdate(next)
                    },
                    placeholder = { Text("key") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
                OutlinedTextField(
                    value = param.value,
                    onValueChange = { v ->
                        val next = params.toMutableList()
                        next[idx] = param.copy(value = v)
                        onUpdate(next)
                    },
                    placeholder = { Text("value") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
                TextButton(
                    onClick = {
                        val next = params.toMutableList().apply { removeAt(idx) }
                        onUpdate(next)
                    }
                ) {
                    Text("✕")
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onUpdate(params + HttpKeyValue(key = "", value = "", enabled = true)) }
            ) {
                Text("+ Add Param", style = MaterialTheme.typography.labelSmall)
            }
            AssistChip(
                onClick = {
                    onUpdate(
                        params + listOf(
                            HttpKeyValue(key = "page", value = "1", enabled = true),
                            HttpKeyValue(key = "limit", value = "20", enabled = true)
                        )
                    )
                },
                label = { Text("+ Pagination", style = MaterialTheme.typography.labelSmall) }
            )
        }
    }
}

@Composable
private fun AuthEditor(
    req: HttpRequestSpec,
    onUpdate: (HttpRequestSpec) -> Unit
) {
    val auth = req.auth
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            HttpAuthType.entries.forEach { type ->
                FilterChip(
                    selected = auth.type == type,
                    onClick = { onUpdate(req.copy(auth = auth.copy(type = type))) },
                    label = { Text(type.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        when (auth.type) {
            HttpAuthType.NONE -> {
                Text(
                    text = "No authentication header will be added automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HttpAuthType.BEARER -> {
                OutlinedTextField(
                    value = auth.bearerToken,
                    onValueChange = { onUpdate(req.copy(auth = auth.copy(bearerToken = it))) },
                    label = { Text("Bearer Token (supports {{token}})") },
                    placeholder = { Text("{{token}} or eyJhbGciOi...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
            }

            HttpAuthType.BASIC -> {
                OutlinedTextField(
                    value = auth.basicUsername,
                    onValueChange = { onUpdate(req.copy(auth = auth.copy(basicUsername = it))) },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = auth.basicPassword,
                    onValueChange = { onUpdate(req.copy(auth = auth.copy(basicPassword = it))) },
                    label = { Text("Password") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            HttpAuthType.API_KEY -> {
                OutlinedTextField(
                    value = auth.apiKeyName,
                    onValueChange = { onUpdate(req.copy(auth = auth.copy(apiKeyName = it))) },
                    label = { Text("Key / Header Name") },
                    placeholder = { Text("X-API-Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = auth.apiKeyValue,
                    onValueChange = { onUpdate(req.copy(auth = auth.copy(apiKeyValue = it))) },
                    label = { Text("API Key Value") },
                    placeholder = { Text("{{apiKey}}") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = auth.apiKeyInQuery,
                        onCheckedChange = { checked ->
                            onUpdate(req.copy(auth = auth.copy(apiKeyInQuery = checked)))
                        }
                    )
                    Text(
                        text = "Pass API key as query parameter instead of header",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun HeadersEditor(
    headers: List<HttpKeyValue>,
    onUpdate: (List<HttpKeyValue>) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Touch preset header chips for mobile convenience
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val presets = listOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "Authorization" to "Bearer {{token}}",
                "Cache-Control" to "no-cache",
                "X-Request-ID" to $$"{{$uuid}}"
            )
            presets.forEach { (k, v) ->
                AssistChip(
                    onClick = {
                        val existingIdx =
                            headers.indexOfFirst { it.key.equals(k, ignoreCase = true) }
                        val next = headers.toMutableList()
                        if (existingIdx >= 0) {
                            next[existingIdx] = HttpKeyValue(key = k, value = v, enabled = true)
                        } else {
                            next.add(HttpKeyValue(key = k, value = v, enabled = true))
                        }
                        onUpdate(next)
                    },
                    label = {
                        Text(
                            text = "+ $k",
                            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        )
                    }
                )
            }
        }

        headers.forEachIndexed { idx, header ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Checkbox(
                    checked = header.enabled,
                    onCheckedChange = { checked ->
                        val next = headers.toMutableList()
                        next[idx] = header.copy(enabled = checked)
                        onUpdate(next)
                    }
                )
                OutlinedTextField(
                    value = header.key,
                    onValueChange = { k ->
                        val next = headers.toMutableList()
                        next[idx] = header.copy(key = k)
                        onUpdate(next)
                    },
                    placeholder = { Text("Header") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
                OutlinedTextField(
                    value = header.value,
                    onValueChange = { v ->
                        val next = headers.toMutableList()
                        next[idx] = header.copy(value = v)
                        onUpdate(next)
                    },
                    placeholder = { Text("Value") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                )
                TextButton(
                    onClick = {
                        val next = headers.toMutableList().apply { removeAt(idx) }
                        onUpdate(next)
                    }
                ) {
                    Text("✕")
                }
            }
        }

        OutlinedButton(
            onClick = { onUpdate(headers + HttpKeyValue(key = "", value = "", enabled = true)) }
        ) {
            Text("+ Add Header", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun BodyEditor(
    req: HttpRequestSpec,
    onUpdate: (HttpRequestSpec) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HttpBodyType.entries.forEach { bType ->
                FilterChip(
                    selected = req.bodyType == bType,
                    onClick = { onUpdate(req.copy(bodyType = bType)) },
                    label = { Text(bType.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        if (req.bodyType != HttpBodyType.NONE) {
            // Touch-friendly JSON snippet & Pretty Format toolbar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = {
                        val formatted = HttpFileParser.formatJsonIfPossible(req.body)
                        onUpdate(req.copy(body = formatted))
                    },
                    label = { Text("✨ Format JSON", style = MaterialTheme.typography.labelSmall) }
                )
                AssistChip(
                    onClick = {
                        val sample =
                            $$"""{\n  "id": "{{$uuid}}",\n  "timestamp": "{{$isoTimestamp}}"\n}"""
                        onUpdate(req.copy(body = sample, bodyType = HttpBodyType.JSON))
                    },
                    label = { Text("{ } Sample JSON", style = MaterialTheme.typography.labelSmall) }
                )
                listOf("{", "}", "[", "]", "\"\": \"\"", "true", "null").forEach { token ->
                    AssistChip(
                        onClick = { onUpdate(req.copy(body = req.body + token)) },
                        label = {
                            Text(
                                text = token,
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    )
                }
            }

            OutlinedTextField(
                value = req.body,
                onValueChange = { onUpdate(req.copy(body = it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 140.dp, max = 320.dp),
                placeholder = {
                    Text(
                        if (req.bodyType == HttpBodyType.GRAPHQL) "query { viewer { login } }"
                        else "{\n  \"key\": \"value\"\n}"
                    )
                },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            )
            if (req.bodyType == HttpBodyType.GRAPHQL) {
                OutlinedTextField(
                    value = req.graphqlVariables,
                    onValueChange = { onUpdate(req.copy(graphqlVariables = it)) },
                    label = { Text("GraphQL Variables (JSON)") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 80.dp, max = 180.dp),
                    placeholder = { Text("{\"id\": 1}") },
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                )
            }
        } else {
            Text(
                text = "This request has no body payload. Select JSON, Form, GraphQL, or Raw above to attach a payload.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Visual `.http` / `.rest` Collection & Request Card Deck:
 * Displays all requests parsed from the active `.http` file (or discovers `.http`/`.rest` files
 * in the project) with one-tap "▶ Send" buttons and instant response badges.
 */
@Composable
private fun HttpFileCollectionView(
    project: Project?,
    boundHttpFile: File?,
    onEditInComposer: (HttpRequestSpec) -> Unit
) {
    val parsedDocuments by HttpSessionManager.parsedDocumentsFlow.collectAsState()
    val responseByLine by HttpSessionManager.responseByLine.collectAsState()
    val isSending by HttpSessionManager.isSending.collectAsState()
    val sendingRequestId by HttpSessionManager.sendingRequestId.collectAsState()
    val scope = rememberCoroutineScope()

    var discoveredFiles by remember(boundHttpFile?.absolutePath) {
        mutableStateOf(
            if (boundHttpFile != null && boundHttpFile.exists()) listOf(boundHttpFile) else emptyList()
        )
    }

    LaunchedEffect(project?.root?.absolutePath, boundHttpFile?.absolutePath, parsedDocuments.size) {
        val found = withContext(Dispatchers.IO) {
            val list = mutableListOf<File>()
            if (boundHttpFile != null && boundHttpFile.exists()) {
                list.add(boundHttpFile)
            }
            project?.root?.let { root ->
                root.walkTopDown()
                    .maxDepth(4)
                    .filter { it.isFile && HttpFileParser.isHttpFile(it) && it != boundHttpFile }
                    .forEach { list.add(it) }
            }
            list
        }
        discoveredFiles = found
    }

    var selectedFile by remember(boundHttpFile?.absolutePath, discoveredFiles.size) {
        mutableStateOf(boundHttpFile ?: discoveredFiles.firstOrNull())
    }

    val parsedDoc = remember(selectedFile?.absolutePath, parsedDocuments) {
        selectedFile?.let { parsedDocuments[HttpSessionManager.canonicalKey(it)] }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            discoveredFiles.forEach { file ->
                FilterChip(
                    selected = selectedFile?.absolutePath == file.absolutePath,
                    onClick = { selectedFile = file },
                    label = { Text(file.name, style = MaterialTheme.typography.labelMedium) }
                )
            }
            if (project != null) {
                AssistChip(
                    onClick = {
                        scope.launch {
                            val created = withContext(Dispatchers.IO) {
                                HttpSessionManager.ensureSampleHttpFile(project)
                            }
                            selectedFile = created
                            HttpTabManager.openFileInEditor(created)
                        }
                    },
                    label = {
                        Text(
                            "+ Sample requests.http",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                )
            }
        }

        if (parsedDoc == null || parsedDoc.requests.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "No .http requests found",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Open or create a `requests.http` file to run requests with 1-tap ▶ Send lenses.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            if (parsedDoc.fileVariables.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        parsedDoc.fileVariables.forEach { (k, v) ->
                            Text(
                                text = "@$k = $v",
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            )
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(parsedDoc.requests, key = { "${it.id}_${it.requestLine}" }) { req ->
                    val mColor = req.method.badgeColor
                    val lineKey =
                        selectedFile?.let { "${HttpSessionManager.canonicalKey(it)}:${req.requestLine}" }
                    val lastRes = lineKey?.let { responseByLine[it] }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
                        border = BorderStroke(1.dp, mColor.copy(alpha = 0.35f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    MethodBadge(req.method)
                                    Column {
                                        Text(
                                            text = req.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Line ${req.requestLine + 1}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (lastRes != null) {
                                        StatusSummaryChip(
                                            response = lastRes,
                                            onClick = {
                                                HttpSessionManager.updateActiveRequest(req)
                                                HttpSessionManager.showResponseBottomSheet = true
                                            }
                                        )
                                    }
                                    SendCodeLensPill(
                                        method = req.method,
                                        isLoading = isSending && sendingRequestId == req.id,
                                        onClick = {
                                            HttpSessionManager.sendRequest(
                                                spec = req,
                                                fileVariables = parsedDoc.fileVariables,
                                                openBottomSheet = true
                                            )
                                        }
                                    )
                                }
                            }

                            Text(
                                text = req.url,
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${req.headers.size} headers" +
                                            if (req.body.isNotBlank()) " • ${req.bodyType.label} body" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    selectedFile?.let { f ->
                                        TextButton(
                                            onClick = {
                                                HttpTabManager.openFileInEditor(
                                                    f,
                                                    req.requestLine,
                                                    0
                                                )
                                            },
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 2.dp
                                            )
                                        ) {
                                            Text(
                                                "Jump to Line",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                        }
                                    }
                                    TextButton(
                                        onClick = { onEditInComposer(req) },
                                        contentPadding = PaddingValues(
                                            horizontal = 8.dp,
                                            vertical = 2.dp
                                        )
                                    ) {
                                        Text(
                                            "Edit in Composer",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EnvironmentsManagerView(
    project: Project?,
    environments: List<HttpEnvironment>,
    selectedEnvName: String
) {
    val activeEnv =
        environments.firstOrNull { it.name == selectedEnvName } ?: environments.firstOrNull()
    var newKey by remember { mutableStateOf("") }
    var newValue by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Environment Variables (used for {{var}} interpolation in .http files and Composer)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            environments.forEach { env ->
                FilterChip(
                    selected = env.name == selectedEnvName,
                    onClick = { HttpSessionManager.selectEnvironment(env.name) },
                    label = { Text(env.name, fontWeight = FontWeight.Medium) }
                )
            }
        }

        if (activeEnv != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    activeEnv.variables.entries.forEach { (k, v) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "{{$k}}",
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.width(110.dp)
                            )
                            OutlinedTextField(
                                value = v,
                                onValueChange = { updatedVal ->
                                    if (project != null) {
                                        val updatedEnvs = environments.map { env ->
                                            if (env.name == activeEnv.name) {
                                                val nextVars = env.variables.toMutableMap()
                                                nextVars[k] = updatedVal
                                                env.copy(variables = nextVars)
                                            } else env
                                        }
                                        HttpSessionManager.saveProjectEnvironments(
                                            project,
                                            updatedEnvs
                                        )
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                textStyle = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            )
                            TextButton(
                                onClick = {
                                    if (project != null) {
                                        val updatedEnvs = environments.map { env ->
                                            if (env.name == activeEnv.name) {
                                                val nextVars = env.variables.toMutableMap()
                                                nextVars.remove(k)
                                                env.copy(variables = nextVars)
                                            } else env
                                        }
                                        HttpSessionManager.saveProjectEnvironments(
                                            project,
                                            updatedEnvs
                                        )
                                    }
                                }
                            ) {
                                Text("✕")
                            }
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = newKey,
                            onValueChange = { newKey = it },
                            placeholder = { Text("variableName") },
                            singleLine = true,
                            modifier = Modifier.weight(0.9f),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                        )
                        OutlinedTextField(
                            value = newValue,
                            onValueChange = { newValue = it },
                            placeholder = { Text("value") },
                            singleLine = true,
                            modifier = Modifier.weight(1.1f),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                        )
                        Button(
                            onClick = {
                                if (newKey.isNotBlank() && project != null) {
                                    val updatedEnvs = environments.map { env ->
                                        if (env.name == activeEnv.name) {
                                            val nextVars = env.variables.toMutableMap()
                                            nextVars[newKey.trim()] = newValue.trim()
                                            env.copy(variables = nextVars)
                                        } else env
                                    }
                                    newKey = ""
                                    newValue = ""
                                    HttpSessionManager.saveProjectEnvironments(project, updatedEnvs)
                                }
                            }
                        ) {
                            Text("Add")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RequestHistoryView(
    history: List<HttpResponseResult>,
    onReplayInComposer: (HttpRequestSpec) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (history.isEmpty()) {
            Text(
                text = "No requests sent yet in this session.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Recent Responses (${history.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = { HttpSessionManager.clearHistory() }) {
                    Text("Clear History", style = MaterialTheme.typography.labelSmall)
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(history) { _, item ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                HttpSessionManager.selectResponse(item)
                                HttpSessionManager.showResponseBottomSheet = true
                            },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                MethodBadge(item.method)
                                Column {
                                    Text(
                                        text = item.resolvedUrl,
                                        style = TextStyle(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${item.elapsedMs} ms • ${item.formattedSize}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                StatusSummaryChip(
                                    response = item,
                                    onClick = {
                                        HttpSessionManager.showResponseBottomSheet = true
                                    }
                                )
                                TextButton(
                                    onClick = {
                                        val savedSpec = HttpSessionManager.getRequestForHistory(item.id)
                                            ?: HttpRequestSpec(
                                                name = item.requestName,
                                                method = item.method,
                                                url = item.resolvedUrl
                                            )
                                        onReplayInComposer(savedSpec)
                                    }
                                ) {
                                    Text("Edit", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Formatted JSON, Headers, Cookies, and cURL Response Bottom Sheet (`ModalBottomSheet`)
 * Opens immediately when the user taps a `▶ Send` lens button above a request in a `.http` file
 * or inside the REST Client tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HttpResponseBottomSheet(
    response: HttpResponseResult?,
    isLoading: Boolean,
    activeRequest: HttpRequestSpec?,
    onDismiss: () -> Unit,
    onResend: () -> Unit,
    onOpenInRestTab: (() -> Unit)?
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Expanded)
    var selectedTab by remember { mutableIntStateOf(0) }
    var searchFilter by remember { mutableStateOf("") }
    var prettyFormat by remember { mutableStateOf(true) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .padding(horizontal = 16.dp)
        ) {
            // 1. Header: Method + Request Name / URL + Resend button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    val method = response?.method ?: activeRequest?.method ?: HttpMethod.GET
                    MethodBadge(method)
                    Column {
                        Text(
                            text = response?.requestName ?: activeRequest?.shortTitle
                            ?: "HTTP Request",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = response?.resolvedUrl ?: activeRequest?.url ?: "",
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (onOpenInRestTab != null) {
                        OutlinedButton(
                            onClick = onOpenInRestTab,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("REST Tab", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Button(
                        onClick = onResend,
                        enabled = !isLoading,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            if (isLoading) "Sending…" else "↻ Resend",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = "Sending ${activeRequest?.method?.label ?: ""} request via Ktor…",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else if (response != null) {
                // 2. Status Code Pill + Latency + Payload Size + Copy Button
                val statusColor = response.statusBadgeColor
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = statusColor.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = if (response.statusCode > 0) {
                                "${response.statusCode} ${response.statusMessage}"
                            } else {
                                "ERROR: ${response.statusMessage}"
                            },
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = statusColor
                            ),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }

                    MetricPill(label = "⏱ ${response.elapsedMs} ms")
                    MetricPill(label = "📦 ${response.formattedSize}")

                    if (response.isJson) {
                        FilterChip(
                            selected = prettyFormat,
                            onClick = { prettyFormat = !prettyFormat },
                            label = {
                                Text(
                                    text = if (prettyFormat) "Pretty JSON" else "Raw",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }

                    AssistChip(
                        onClick = {
                            scope.launch {
                                val bodyToCopy =
                                    if (prettyFormat) response.prettyBody else response.rawBody
                                clipboard.setClipEntry(
                                    ClipEntry(
                                        ClipData.newPlainText(
                                            "body",
                                            bodyToCopy
                                        )
                                    )
                                )
                            }
                        },
                        label = { Text("Copy Body", style = MaterialTheme.typography.labelSmall) }
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 3. Response Inspector Tabs: Body | Headers | Cookies | cURL
                val headerCount = response.headers.values.sumOf { it.size }
                val tabLabels = listOf(
                    "Body",
                    "Headers ($headerCount)",
                    "Cookies (${response.cookies.size})",
                    "cURL"
                )

                SecondaryScrollableTabRow(
                    selectedTabIndex = selectedTab,
                    edgePadding = 0.dp
                ) {
                    tabLabels.forEachIndexed { idx, title ->
                        Tab(
                            selected = selectedTab == idx,
                            onClick = { selectedTab = idx },
                            text = { Text(title, style = MaterialTheme.typography.labelMedium) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 4. Tab Content
                when (selectedTab) {
                    0 -> {
                        OutlinedTextField(
                            value = searchFilter,
                            onValueChange = { searchFilter = it },
                            placeholder = { Text("Filter JSON keys / lines…") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            ),
                            trailingIcon = {
                                if (searchFilter.isNotEmpty()) {
                                    TextButton(onClick = { searchFilter = "" }) {
                                        Text("Clear")
                                    }
                                }
                            }
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        val isDarkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
                        var renderedLines by remember(response.id, prettyFormat) {
                            mutableStateOf<List<AnnotatedString>>(emptyList())
                        }
                        LaunchedEffect(response.prettyBody, response.rawBody, response.isJson, prettyFormat, searchFilter, isDarkTheme) {
                            renderedLines = withContext(Dispatchers.Default) {
                                val base = if (prettyFormat) response.prettyBody else response.rawBody
                                val filtered = if (searchFilter.isBlank()) {
                                    base.lines()
                                } else {
                                    base.lines()
                                        .filter { it.contains(searchFilter, ignoreCase = true) }
                                        .ifEmpty { listOf("// No lines matching \"$searchFilter\"") }
                                }
                                filtered.map { line ->
                                    if (response.isJson) highlightJsonLine(line, isDark = isDarkTheme) else AnnotatedString(line)
                                }
                            }
                        }

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                itemsIndexed(renderedLines) { index, lineText ->
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            text = "${index + 1}".padStart(3, ' ') + "  ",
                                            style = TextStyle(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                    alpha = 0.5f
                                                )
                                            )
                                        )
                                        Text(
                                            text = lineText,
                                            style = TextStyle(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp,
                                                lineHeight = 17.sp
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val flatHeaders = response.headers.entries.flatMap { (k, vals) ->
                                vals.map { v -> k to v }
                            }
                            items(flatHeaders) { (k, v) ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Text(
                                            text = k,
                                            style = TextStyle(
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.primary
                                            ),
                                            modifier = Modifier.weight(0.4f)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        SelectionContainer(modifier = Modifier.weight(0.6f)) {
                                            Text(
                                                text = v,
                                                style = TextStyle(
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    2 -> {
                        if (response.cookies.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No Set-Cookie headers returned by server.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(response.cookies) { cookie ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        SelectionContainer {
                                            Column(modifier = Modifier.padding(10.dp)) {
                                                Text(
                                                    text = "${cookie.name} = ${cookie.value}",
                                                    style = TextStyle(
                                                        fontFamily = FontFamily.Monospace,
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 12.sp
                                                    )
                                                )
                                                if (cookie.attributes.isNotEmpty()) {
                                                    Text(
                                                        text = cookie.attributes.entries.joinToString(
                                                            "; "
                                                        ) { "${it.key}=${it.value}" },
                                                        style = TextStyle(
                                                            fontFamily = FontFamily.Monospace,
                                                            fontSize = 11.sp,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    3 -> {
                        val curlText = response.curlCommand.ifBlank {
                            activeRequest?.let {
                                HttpFileParser.toCurlCommand(
                                    it,
                                    HttpSessionManager.activeEnvironmentVariables()
                                )
                            }.orEmpty()
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        clipboard.setClipEntry(
                                            ClipEntry(
                                                ClipData.newPlainText(
                                                    "curlText",
                                                    curlText
                                                )
                                            )
                                        )
                                    }
                                }
                            ) {
                                Text("Copy cURL Command")
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = curlText,
                                        style = TextStyle(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 18.sp
                                        ),
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun MethodBadge(method: HttpMethod) {
    val color = method.badgeColor
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = method.containerColor,
        border = BorderStroke(1.dp, color.copy(alpha = 0.5f))
    ) {
        Text(
            text = method.label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = color
            ),
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun MetricPill(label: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            ),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
        )
    }
}

private val JSON_LINE_KEY_VAL_REGEX = Regex("^(\\s*)\"([^\"]+)\"(\\s*:\\s*)(.*)$")

private fun highlightJsonLine(line: String, isDark: Boolean = true): AnnotatedString = buildAnnotatedString {
    val match = JSON_LINE_KEY_VAL_REGEX.matchEntire(line)
    val keyColor = if (isDark) Color(0xFF82AAFF) else Color(0xFF1A56DB)
    if (match != null) {
        val indent = match.groupValues[1]
        val key = match.groupValues[2]
        val sep = match.groupValues[3]
        val rest = match.groupValues[4]

        append(indent)
        withStyle(SpanStyle(color = keyColor, fontWeight = FontWeight.SemiBold)) {
            append("\"$key\"")
        }
        append(sep)
        appendColoredJsonValue(rest, isDark)
    } else {
        appendColoredJsonValue(line, isDark)
    }
}

private fun AnnotatedString.Builder.appendColoredJsonValue(rawVal: String, isDark: Boolean = true) {
    val trimmed = rawVal.trim()
    when {
        trimmed.startsWith("\"") -> {
            withStyle(SpanStyle(color = if (isDark) Color(0xFFC3E88D) else Color(0xFF1B6E2D))) {
                append(rawVal)
            }
        }

        trimmed.startsWith("true") || trimmed.startsWith("false") -> {
            withStyle(SpanStyle(color = if (isDark) Color(0xFFFF9CAC) else Color(0xFFB3261E), fontWeight = FontWeight.SemiBold)) {
                append(rawVal)
            }
        }

        trimmed.startsWith("null") -> {
            withStyle(SpanStyle(color = if (isDark) Color(0xFF90A4AE) else Color(0xFF5F6368), fontWeight = FontWeight.SemiBold)) {
                append(rawVal)
            }
        }

        trimmed.firstOrNull()?.let { it.isDigit() || it == '-' } == true -> {
            withStyle(SpanStyle(color = if (isDark) Color(0xFFF78C6C) else Color(0xFFB04A00))) {
                append(rawVal)
            }
        }

        else -> append(rawVal)
    }
}
