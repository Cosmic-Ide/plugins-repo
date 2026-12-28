package org.cosmicide.plugins.dap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import org.cosmicide.editor.EditorBreakpointInfo
import org.cosmicide.plugins.dap.protocol.DapLaunchConfig
import org.cosmicide.plugins.dap.protocol.DapOutputCategory
import org.cosmicide.plugins.dap.protocol.DapOutputEntry
import org.cosmicide.plugins.dap.protocol.DapRequestType
import org.cosmicide.plugins.dap.protocol.DapScope
import org.cosmicide.plugins.dap.protocol.DapSessionState
import org.cosmicide.plugins.dap.protocol.DapStackFrame
import org.cosmicide.plugins.dap.protocol.DapThread
import org.cosmicide.plugins.dap.protocol.DapTransportMode
import org.cosmicide.plugins.dap.protocol.DapVariable
import org.cosmicide.plugins.dap.protocol.DapWatchResult
import org.cosmicide.plugins.dap.session.DapLaunchConfigStore
import org.cosmicide.plugins.dap.session.DapSessionManager
import org.cosmicide.project.Project
import org.cosmicide.ui.EditorOverlayProvider
import org.cosmicide.ui.EditorToolWindowProvider
import org.cosmicide.ui.PluginScreenProvider
import org.cosmicide.ui.ToolWindowLocation
import java.io.File

/**
 * Contributes the "Debugger" tab to Cosmic IDE's bottom Editor Tool Window.
 */
object DapToolWindowProvider : EditorToolWindowProvider {
    override val id: String = "org.cosmicide.plugins.dap.toolwindow"
    override val displayName: String = "DAP Visual Debugger"
    override val description: String =
        "Interactive Debug Adapter Protocol (DAP) visual debugger panel"
    override val tabId: String = DapSessionManager.TOOL_WINDOW_TAB_ID
    override val title: String = "Debugger"
    override val icon: String = "bug_report"
    override val location: ToolWindowLocation = ToolWindowLocation.BOTTOM
    override val order: Int = 150

    override fun observeBadgeCount(project: Project): Flow<Int> {
        val rootPath = runCatching { project.root.canonicalFile.absolutePath }.getOrElse { project.root.absolutePath }
        return combine(
            DapSessionManager.sessionState,
            DapSessionManager.breakpointsFlow()
        ) { state, bpMap ->
            val bpCount = bpMap.entries.sumOf { (path, list) ->
                if (path.startsWith(rootPath)) list.size else 0
            }
            if (state.isActive) maxOf(1, bpCount) else bpCount
        }
    }

    @Composable
    override fun Content(project: Project, activeFile: File?) {
        LaunchedEffect(project.root.absolutePath, activeFile?.absolutePath) {
            DapSessionManager.reloadProjectConfigs(project, activeFile)
        }
        DapDebuggerWorkspace(
            project = project,
            activeFile = activeFile
        )
    }
}

/**
 * Contributes a floating stepping control bar at the top of the code editor whenever a debug session
 * is active or paused.
 */
object DapFloatingOverlayProvider : EditorOverlayProvider {
    override val id: String = "org.cosmicide.plugins.dap.overlay"
    override val displayName: String = "DAP Floating Stepping Bar"
    override val description: String =
        "Floating execution and stepping toolbar in the editor during DAP debugging"

    @Composable
    override fun Content(project: Project, file: File?) {
        val sessionState by DapSessionManager.sessionState.collectAsState()
        val statusDetail by DapSessionManager.statusDetail.collectAsState()
        val execPos by DapSessionManager.executionPositionFlow().collectAsState()

        if (!sessionState.isActive || !DapSessionManager.isSessionForProject(project)) return

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, start = 12.dp, end = 12.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier.border(
                    width = 1.dp,
                    color = if (sessionState == DapSessionState.PAUSED) {
                        Color(0xFFFFB300)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                    shape = RoundedCornerShape(24.dp)
                )
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Status badge dot
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                when (sessionState) {
                                    DapSessionState.PAUSED -> Color(0xFFFFB300)
                                    DapSessionState.RUNNING -> Color(0xFF2EA043)
                                    else -> Color(0xFF58A6FF)
                                }
                            )
                    )

                    val posText = execPos?.let { "${it.file.name}:${it.dapLine}" } ?: statusDetail
                    Text(
                        text = posText,
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.width(4.dp))

                    if (sessionState == DapSessionState.PAUSED) {
                        SteppingPillButton("Resume", Icons.Rounded.PlayArrow, Color(0xFF2EA043)) {
                            DapSessionManager.continueExecution()
                        }
                        SteppingPillButton("Over", Icons.Rounded.SkipNext) {
                            DapSessionManager.stepOver()
                        }
                        SteppingPillButton("Into", Icons.Rounded.ArrowDownward) {
                            DapSessionManager.stepInto()
                        }
                        SteppingPillButton("Out", Icons.Rounded.ArrowUpward) {
                            DapSessionManager.stepOut()
                        }
                    } else {
                        SteppingPillButton("Pause", Icons.Rounded.Pause, Color(0xFFFFB300)) {
                            DapSessionManager.pauseExecution()
                        }
                    }

                    SteppingPillButton("Stop", Icons.Rounded.Stop, Color(0xFFE53935)) {
                        DapSessionManager.stopSession()
                    }

                    SteppingPillButton("Panel") {
                        DapSessionManager.openToolWindowTab(DapSessionManager.TOOL_WINDOW_TAB_ID)
                    }
                }
            }
        }
    }
}

/**
 * Full-screen plugin screen for DAP Visual Debugger inspection & configuration.
 */
object DapPluginScreenProvider : PluginScreenProvider {
    override val id: String = "org.cosmicide.plugins.dap.screen"
    override val displayName: String = "DAP Visual Debugger Screen"
    override val screenId: String = "dap_debugger_screen"
    override val title: String = "DAP Visual Debugger"

    @Composable
    override fun Content() {
        val project by DapSessionManager.activeProjectFlow().collectAsState()
        val file by DapSessionManager.activeFileFlow().collectAsState()
        val currentProject = project
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            if (currentProject != null) {
                DapDebuggerWorkspace(project = currentProject, activeFile = file)
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Open a project in Cosmic IDE to launch a DAP debugging session.",
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }
    }
}

@Composable
private fun SteppingPillButton(
    label: String,
    icon: ImageVector? = null,
    accentColor: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accentColor.copy(alpha = 0.16f),
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp)
                )
            }
            Text(
                text = label,
                color = accentColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private enum class DebuggerSubTab(val title: String, val advancedOnly: Boolean = false) {
    CONSOLE_REPL("Console"),
    VARIABLES_STACK("Variables"),
    THREADS("Threads"),
    BREAKPOINTS("Breakpoints"),
    WATCHES("Watches", advancedOnly = true),
    LAUNCH_CONFIG("Config", advancedOnly = true)
}

@Composable
fun DapDebuggerWorkspace(
    project: Project,
    activeFile: File?
) {
    val sessionState by DapSessionManager.sessionState.collectAsState()
    val statusDetail by DapSessionManager.statusDetail.collectAsState()
    val availableConfigs by DapSessionManager.availableConfigs.collectAsState()
    val selectedConfig by DapSessionManager.selectedConfig.collectAsState()
    val stackFrames by DapSessionManager.stackFrames.collectAsState()
    val breakpointsMap by DapSessionManager.breakpointsFlow().collectAsState()

    val allBreakpoints = remember(breakpointsMap, project.root.absolutePath) {
        DapSessionManager.getAllBreakpoints(project)
    }

    var showAdvanced by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(DebuggerSubTab.CONSOLE_REPL) }

    LaunchedEffect(sessionState) {
        when (sessionState) {
            DapSessionState.INITIALIZING,
            DapSessionState.RUNNING,
            DapSessionState.ERROR,
            DapSessionState.TERMINATED -> selectedTab = DebuggerSubTab.CONSOLE_REPL
            DapSessionState.PAUSED -> selectedTab = DebuggerSubTab.VARIABLES_STACK
            else -> Unit
        }
    }

    val visibleTabs = remember(showAdvanced) {
        DebuggerSubTab.entries.filter { showAdvanced || !it.advancedOnly }
    }
    if (selectedTab !in visibleTabs) {
        selectedTab = DebuggerSubTab.CONSOLE_REPL
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        DapControlHeaderBar(
            project = project,
            activeFile = activeFile,
            sessionState = sessionState,
            statusDetail = statusDetail,
            availableConfigs = availableConfigs,
            selectedConfig = selectedConfig
        )

        HorizontalDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            visibleTabs.forEach { tab ->
                val isSelected = selectedTab == tab
                val badge = when (tab) {
                    DebuggerSubTab.BREAKPOINTS -> if (allBreakpoints.isNotEmpty()) " (${allBreakpoints.size})" else ""
                    DebuggerSubTab.VARIABLES_STACK -> if (stackFrames.isNotEmpty()) " (${stackFrames.size})" else ""
                    else -> ""
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        Color.Transparent
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { selectedTab = tab }
                ) {
                    Text(
                        text = tab.title + badge,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f, fill = false))
            TextButton(
                onClick = { showAdvanced = !showAdvanced },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = if (showAdvanced) "Less" else "Advanced",
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }

        HorizontalDivider()

        if (sessionState == DapSessionState.ERROR) {
            DapQuickStartBanner(
                project = project,
                activeFile = activeFile,
                selectedConfig = selectedConfig,
                breakpointCount = allBreakpoints.size,
                isError = true,
                statusDetail = statusDetail,
                onEditConfig = {
                    showAdvanced = true
                    selectedTab = DebuggerSubTab.LAUNCH_CONFIG
                }
            )
            HorizontalDivider()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
        ) {
            when (selectedTab) {
                DebuggerSubTab.CONSOLE_REPL -> ConsoleReplPane(showAdvanced = showAdvanced)
                DebuggerSubTab.VARIABLES_STACK -> VariablesAndStackPane()
                DebuggerSubTab.THREADS -> FramesAndThreadsPane()
                DebuggerSubTab.BREAKPOINTS -> BreakpointsPane(
                    project = project,
                    activeFile = activeFile,
                    breakpoints = allBreakpoints
                )
                DebuggerSubTab.WATCHES -> WatchesOnlyPane()
                DebuggerSubTab.LAUNCH_CONFIG -> LaunchConfigEditorPane(
                    project = project,
                    activeFile = activeFile,
                    selectedConfig = selectedConfig
                )
            }
        }
    }
}

@Composable
private fun DapQuickStartBanner(
    project: Project,
    activeFile: File?,
    selectedConfig: DapLaunchConfig,
    breakpointCount: Int,
    isError: Boolean,
    statusDetail: String,
    onEditConfig: () -> Unit
) {
    Surface(
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.BugReport,
                    contentDescription = null,
                    tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (isError) "Debug session error: $statusDetail" else "Ready to debug ${activeFile?.name ?: project.name}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = "Config: ${selectedConfig.name} (${selectedConfig.adapterType}) - $breakpointCount breakpoint(s). Tap line numbers in the gutter to toggle breakpoints.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { DapSessionManager.startSession(project, activeFile, selectedConfig) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Start Debugging", fontSize = 12.sp)
                }
                if (activeFile != null) {
                    OutlinedButton(
                        onClick = {
                            val line = DapSessionManager.getCursorLine(activeFile) ?: 0
                            DapSessionManager.toggleBreakpoint(activeFile, line)
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.RadioButtonChecked, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Toggle Breakpoint", fontSize = 12.sp)
                    }
                }
                TextButton(onClick = onEditConfig) {
                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Edit Launch Config", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun DapControlHeaderBar(
    project: Project,
    activeFile: File?,
    sessionState: DapSessionState,
    statusDetail: String,
    availableConfigs: List<DapLaunchConfig>,
    selectedConfig: DapLaunchConfig
) {
    var configDropdownExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Launch config selector
            Box {
                OutlinedButton(
                    onClick = { configDropdownExpanded = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = selectedConfig.name,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                DropdownMenu(
                    expanded = configDropdownExpanded,
                    onDismissRequest = { configDropdownExpanded = false }
                ) {
                    availableConfigs.forEach { cfg ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(cfg.name, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${cfg.adapterType} (${cfg.transportMode.label})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            onClick = {
                                DapSessionManager.selectConfig(cfg)
                                configDropdownExpanded = false
                            }
                        )
                    }
                }
            }

            if (!sessionState.isActive) {
                Button(
                    onClick = {
                        DapSessionManager.startSession(project, activeFile, selectedConfig)
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Debug", fontSize = 12.sp)
                }
            } else {
                if (sessionState == DapSessionState.PAUSED) {
                    FilledTonalButton(
                        onClick = { DapSessionManager.continueExecution() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Resume", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { DapSessionManager.stepOver() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Over", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { DapSessionManager.stepInto() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Into", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { DapSessionManager.stepOut() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Out", fontSize = 12.sp)
                    }
                } else {
                    FilledTonalButton(
                        onClick = { DapSessionManager.pauseExecution() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pause", fontSize = 12.sp)
                    }
                }

                OutlinedButton(
                    onClick = {
                        DapSessionManager.startSession(project, activeFile, selectedConfig)
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Restart", fontSize = 12.sp)
                }

                OutlinedButton(
                    onClick = { DapSessionManager.stopSession() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Rounded.Stop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Stop", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }

            // Toggle breakpoint on current cursor line shortcut
            if (activeFile != null) {
                TextButton(
                    onClick = {
                        val line = DapSessionManager.getCursorLine(activeFile) ?: 0
                        DapSessionManager.toggleBreakpoint(activeFile, line)
                    }
                ) {
                    Icon(Icons.Rounded.RadioButtonChecked, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Toggle BP", fontSize = 12.sp)
                }
            }
        }

        // Status line
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val stateColor = when (sessionState) {
                DapSessionState.PAUSED -> MaterialTheme.colorScheme.tertiary
                DapSessionState.RUNNING -> MaterialTheme.colorScheme.primary
                DapSessionState.ERROR -> MaterialTheme.colorScheme.error
                DapSessionState.INITIALIZING -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.outline
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(stateColor)
            )
            Text(
                text = "${sessionState.label}: $statusDetail",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun VariablesAndStackPane() {
    val sessionState by DapSessionManager.sessionState.collectAsState()
    val activeFrame by DapSessionManager.activeFrame.collectAsState()
    val scopes by DapSessionManager.scopes.collectAsState()
    val variablesByRef by DapSessionManager.variablesByRef.collectAsState()
    val stackFrames by DapSessionManager.stackFrames.collectAsState()

    val expandedRefs = remember(activeFrame?.id, sessionState == DapSessionState.IDLE) {
        mutableStateMapOf<Int, Boolean>()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "scopes-header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SCOPES & VARIABLES",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    if (activeFrame != null) {
                        Text(
                            text = "Frame: ${activeFrame?.name} (${activeFrame?.sourceName ?: ""}:${activeFrame?.line})",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (sessionState != DapSessionState.PAUSED) {
                    Text(
                        text = "Variables and call stack appear when execution pauses at a breakpoint or step.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (scopes.isEmpty()) {
                    Text(
                        text = "No variable scopes reported for this frame.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (sessionState == DapSessionState.PAUSED) {
            items(scopes, key = { "scope:${it.variablesReference}:${it.name}" }) { scope ->
                val isScopeExpanded =
                    expandedRefs.getOrPut(scope.variablesReference) { !scope.expensive }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val next = !isScopeExpanded
                                    expandedRefs[scope.variablesReference] = next
                                    if (next && variablesByRef[scope.variablesReference] == null) {
                                        DapSessionManager.expandVariable(
                                            DapVariable(
                                                name = scope.name,
                                                value = "",
                                                variablesReference = scope.variablesReference
                                            )
                                        )
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isScopeExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = scope.name,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        if (isScopeExpanded) {
                            val vars = variablesByRef[scope.variablesReference].orEmpty()
                            if (vars.isEmpty()) {
                                Text(
                                    text = "  (empty)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontStyle = FontStyle.Italic,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                )
                            } else {
                                vars.forEach { variable ->
                                    VariableTreeNode(
                                        variable = variable,
                                        depth = 1,
                                        variablesByRef = variablesByRef,
                                        expandedRefs = expandedRefs,
                                        visitedRefs = setOf(scope.variablesReference)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (stackFrames.isNotEmpty()) {
                item(key = "stack-header") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = "CALL STACK (${stackFrames.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                itemsIndexed(stackFrames, key = { idx, frame -> "stack:$idx:${frame.id}" }) { idx, frame ->
                    val isSelected = frame.id == activeFrame?.id
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                DapSessionManager.selectStackFrame(frame)
                                frame.sourcePath?.let { path ->
                                    val f = File(path)
                                    if (f.exists()) {
                                        DapSessionManager.navigateTo(f, frame.editorLine, frame.editorColumn)
                                    }
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "#$idx  ${frame.name}",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = "${frame.sourceName ?: frame.sourcePath ?: "<unknown>"} : line ${frame.line}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = "Active",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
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

@Composable
private fun WatchesOnlyPane() {
    val watchExpressions by DapSessionManager.watchExpressions.collectAsState()
    val watchResults by DapSessionManager.watchResults.collectAsState()
    var newWatchInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "watch-header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "WATCH EXPRESSIONS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newWatchInput,
                        onValueChange = { newWatchInput = it },
                        placeholder = {
                            Text("Add watch expression (e.g. len(items), x + 1)", fontSize = 12.sp)
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = {
                            if (newWatchInput.isNotBlank()) {
                                DapSessionManager.addWatchExpression(newWatchInput)
                                newWatchInput = ""
                            }
                        }
                    ) {
                        Text("+ Watch")
                    }
                }
                if (watchExpressions.isEmpty()) {
                    Text(
                        text = "No watch expressions configured. Add one above to track values across steps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(watchExpressions, key = { "watch:$it" }) { expr ->
            val result = watchResults[expr]
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = expr,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                        Text(
                            text = result?.let {
                                if (it.type != null && !it.isError) "${it.result} (${it.type})" else it.result
                            } ?: "<awaiting pause>",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = if (result?.isError == true) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.secondary
                            }
                        )
                    }
                    TextButton(onClick = { DapSessionManager.removeWatchExpression(expr) }) {
                        Text("Remove", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun VariableTreeNode(
    variable: DapVariable,
    depth: Int,
    variablesByRef: Map<Int, List<DapVariable>>,
    expandedRefs: MutableMap<Int, Boolean>,
    visitedRefs: Set<Int>
) {
    if (depth > 16) return
    val isExpanded = expandedRefs[variable.variablesReference] == true
    val indentDp = (depth * 14).dp

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = variable.isExpandable) {
                    val next = !isExpanded
                    expandedRefs[variable.variablesReference] = next
                    if (next && variablesByRef[variable.variablesReference] == null) {
                        DapSessionManager.expandVariable(variable)
                    }
                }
                .padding(start = indentDp, end = 10.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (variable.isExpandable) {
                Icon(
                    imageVector = if (isExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            } else {
                Spacer(Modifier.width(16.dp))
            }
            Text(
                text = variable.name,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 12.sp
            )
            if (!variable.type.isNullOrBlank()) {
                Text(
                    text = ": ${variable.type}",
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
            }
            Text(
                text = " = ${variable.value}",
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (variable.isExpandable && isExpanded && variable.variablesReference !in visitedRefs) {
            val children = variablesByRef[variable.variablesReference].orEmpty()
            val nextVisited = visitedRefs + variable.variablesReference
            children.forEach { child ->
                VariableTreeNode(
                    variable = child,
                    depth = depth + 1,
                    variablesByRef = variablesByRef,
                    expandedRefs = expandedRefs,
                    visitedRefs = nextVisited
                )
            }
        }
    }
}

@Composable
private fun FramesAndThreadsPane() {
    val threads by DapSessionManager.threads.collectAsState()
    val activeThreadId by DapSessionManager.activeThreadId.collectAsState()
    val stackFrames by DapSessionManager.stackFrames.collectAsState()
    val activeFrame by DapSessionManager.activeFrame.collectAsState()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "threads-section") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "THREADS (${threads.size})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                if (threads.isEmpty()) {
                    Text(
                        text = "No active threads (start and pause a debug session to inspect threads).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        threads.forEach { thread ->
                            val isSelected = thread.id == activeThreadId
                            OutlinedButton(
                                onClick = { DapSessionManager.selectThread(thread.id) },
                                colors = if (isSelected) {
                                    ButtonDefaults.outlinedButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer
                                    )
                                } else {
                                    ButtonDefaults.outlinedButtonColors()
                                }
                            ) {
                                Text("Thread #${thread.id}: ${thread.name}", fontSize = 12.sp)
                            }
                        }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    text = "CALL STACK (${stackFrames.size})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                if (stackFrames.isEmpty()) {
                    Text(
                        text = "Call stack is empty while running or idle.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        itemsIndexed(stackFrames, key = { idx, frame -> "frame:$idx:${frame.id}" }) { idx, frame ->
            val isSelected = frame.id == activeFrame?.id
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (isSelected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        DapSessionManager.selectStackFrame(frame)
                        frame.sourcePath?.let { path ->
                            val f = File(path)
                            if (f.exists()) {
                                DapSessionManager.navigateTo(f, frame.editorLine, frame.editorColumn)
                            }
                        }
                    }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "#$idx  ${frame.name}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 13.sp
                        )
                        Text(
                            text = "${frame.sourceName ?: frame.sourcePath ?: "<unknown>"} : line ${frame.line}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isSelected) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "Active",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BreakpointsPane(
    project: Project,
    activeFile: File?,
    breakpoints: List<EditorBreakpointInfo>
) {
    var lineInput by remember { mutableStateOf("") }
    var conditionInput by remember { mutableStateOf("") }
    var hitConditionInput by remember { mutableStateOf("") }
    var logMessageInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "bp-header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "BREAKPOINTS (${breakpoints.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    if (breakpoints.isNotEmpty()) {
                        TextButton(onClick = { DapSessionManager.clearAllBreakpoints(project) }) {
                            Text("Clear All", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        }
                    }
                }

                Text(
                    text = "Tip: Tap any line number in the editor gutter to toggle a breakpoint, or add a conditional/hit-count/logpoint breakpoint below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (activeFile != null) {
                    var showAdvancedBp by remember { mutableStateOf(false) }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Add Breakpoint in ${activeFile.name}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                TextButton(onClick = { showAdvancedBp = !showAdvancedBp }) {
                                    Text(
                                        text = if (showAdvancedBp) "Hide Advanced" else "Advanced",
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = lineInput,
                                    onValueChange = { lineInput = it.filter(Char::isDigit) },
                                    label = { Text("Line") },
                                    placeholder = {
                                        val cur = (DapSessionManager.getCursorLine(activeFile) ?: 0) + 1
                                        Text("$cur")
                                    },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalButton(
                                    onClick = {
                                        val targetDapLine = lineInput.toIntOrNull()
                                            ?: ((DapSessionManager.getCursorLine(activeFile) ?: 0) + 1)
                                        val editorLine = (targetDapLine - 1).coerceAtLeast(0)
                                        DapSessionManager.setBreakpoint(
                                            file = activeFile,
                                            line = editorLine,
                                            enabled = true,
                                            condition = conditionInput.takeIf { it.isNotBlank() },
                                            hitCondition = hitConditionInput.takeIf { it.isNotBlank() },
                                            logMessage = logMessageInput.takeIf { it.isNotBlank() }
                                        )
                                        lineInput = ""
                                        conditionInput = ""
                                        hitConditionInput = ""
                                        logMessageInput = ""
                                    }
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Set Breakpoint")
                                }
                            }
                            if (showAdvancedBp) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = conditionInput,
                                        onValueChange = { conditionInput = it },
                                        label = { Text("Condition") },
                                        placeholder = { Text("i == 10") },
                                        singleLine = true,
                                        modifier = Modifier.weight(0.6f)
                                    )
                                    OutlinedTextField(
                                        value = hitConditionInput,
                                        onValueChange = { hitConditionInput = it },
                                        label = { Text("Hit Count") },
                                        placeholder = { Text(">= 5") },
                                        singleLine = true,
                                        modifier = Modifier.weight(0.4f)
                                    )
                                }
                                OutlinedTextField(
                                    value = logMessageInput,
                                    onValueChange = { logMessageInput = it },
                                    label = { Text("Log Message (Logpoint, optional)") },
                                    placeholder = { Text("Value of x is {x}") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }

                if (breakpoints.isEmpty()) {
                    Text(
                        text = "No breakpoints set in this project.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(breakpoints, key = { "${it.file.absolutePath}:${it.line}" }) { bp ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        DapSessionManager.navigateTo(bp.file, bp.line)
                    }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(
                                    if (bp.verified) Color(0xFFE53935) else Color(0xFFFFB300)
                                )
                        )
                        Column {
                            Text(
                                text = "${bp.file.name}:${bp.dapLine}",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                            if (!bp.condition.isNullOrBlank()) {
                                Text(
                                    text = "Condition: ${bp.condition}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = Color(0xFFFFB300)
                                )
                            }
                            if (!bp.hitCondition.isNullOrBlank()) {
                                Text(
                                    text = "Hit: ${bp.hitCondition}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            if (!bp.logMessage.isNullOrBlank()) {
                                Text(
                                    text = "Logpoint: ${bp.logMessage}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            DapSessionManager.setBreakpoint(bp.file, bp.line, enabled = false)
                        }
                    ) {
                        Text("Remove", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConsoleReplPane(showAdvanced: Boolean) {
    val consoleEntries by DapSessionManager.consoleEntries.collectAsState()
    val verboseProtocol by DapSessionManager.verboseProtocolLogs.collectAsState()
    var replInput by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(consoleEntries.size) {
        if (consoleEntries.isNotEmpty()) {
            listState.scrollToItem(consoleEntries.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showAdvanced) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = verboseProtocol,
                        onCheckedChange = { DapSessionManager.setVerboseProtocolLogs(it) }
                    )
                    Text(
                        text = "Show raw DAP JSON-RPC wire frames",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            } else {
                Text(
                    text = "Program output & debug console",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = { DapSessionManager.clearConsole() }) {
                Text("Clear", fontSize = 12.sp)
            }
        }

        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
        ) {
            if (consoleEntries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                    Text(
                        text = "DAP Debug Console ready. Start a debug session or evaluate expressions below.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    itemsIndexed(
                        consoleEntries,
                        key = { idx, entry -> "${entry.timestampMs}:$idx" }
                    ) { _, entry ->
                        val color = when (entry.category) {
                            DapOutputCategory.STDERR -> MaterialTheme.colorScheme.error
                            DapOutputCategory.REPL -> MaterialTheme.colorScheme.primary
                            DapOutputCategory.TELEMETRY -> MaterialTheme.colorScheme.outline
                            DapOutputCategory.CONSOLE -> MaterialTheme.colorScheme.tertiary
                            DapOutputCategory.STDOUT -> MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = entry.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = color
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = replInput,
                onValueChange = { replInput = it },
                placeholder = {
                    Text("Evaluate expression in current stack frame...", fontSize = 12.sp)
                },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    if (replInput.isNotBlank()) {
                        DapSessionManager.evaluateReplExpression(replInput)
                        replInput = ""
                    }
                }
            ) {
                Text("Evaluate")
            }
        }
    }
}

@Composable
private fun LaunchConfigEditorPane(
    project: Project,
    activeFile: File?,
    selectedConfig: DapLaunchConfig
) {
    val scope = rememberCoroutineScope()
    var name by remember(selectedConfig) { mutableStateOf(selectedConfig.name) }
    var adapterType by remember(selectedConfig) { mutableStateOf(selectedConfig.adapterType) }
    var transportMode by remember(selectedConfig) { mutableStateOf(selectedConfig.transportMode) }
    var requestType by remember(selectedConfig) { mutableStateOf(selectedConfig.requestType) }
    var adapterCommand by remember(selectedConfig) { mutableStateOf(selectedConfig.adapterCommand) }
    var adapterArgs by remember(selectedConfig) {
        mutableStateOf(selectedConfig.adapterArgs.joinToString(" "))
    }
    var program by remember(selectedConfig) { mutableStateOf(selectedConfig.program) }
    var programArgs by remember(selectedConfig) {
        mutableStateOf(selectedConfig.programArgs.joinToString(" "))
    }
    var cwd by remember(selectedConfig) { mutableStateOf(selectedConfig.cwd) }
    var host by remember(selectedConfig) { mutableStateOf(selectedConfig.host) }
    var port by remember(selectedConfig) { mutableStateOf(selectedConfig.port.toString()) }
    var stopOnEntry by remember(selectedConfig) { mutableStateOf(selectedConfig.stopOnEntry) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }

    val contributedProviders by DapSessionManager.contributedProviders.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "LANGUAGE PLUGIN DAP PROVIDERS (${contributedProviders.size})",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold
        )
        if (contributedProviders.isEmpty()) {
            Text(
                text = "No language DAP providers registered yet. Install language plugins (Python, C/C++, Rust, Java, etc.) or configure a custom adapter below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                contributedProviders.forEach { provider ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.border(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(8.dp)
                        )
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(
                                text = provider.displayName,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = provider.id,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "DAP LAUNCH CONFIGURATION (.cosmic/launch.json)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val file = withContext(Dispatchers.IO) {
                            DapLaunchConfigStore.ensureDefaultLaunchJson(
                                project,
                                activeFile,
                                DapSessionManager.discoverProviders()
                            )
                        }
                        DapSessionManager.reloadProjectConfigs(project, activeFile)
                        DapSessionManager.navigateTo(file, 0, 0)
                    }
                }
            ) {
                Text("Open launch.json in Editor", fontSize = 12.sp)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Configuration Name") },
                singleLine = true,
                modifier = Modifier.weight(0.6f)
            )
            OutlinedTextField(
                value = adapterType,
                onValueChange = { adapterType = it },
                label = { Text("Adapter Type") },
                singleLine = true,
                modifier = Modifier.weight(0.4f)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DapTransportMode.entries.forEach { mode ->
                OutlinedButton(
                    onClick = { transportMode = mode },
                    colors = if (transportMode == mode) {
                        ButtonDefaults.outlinedButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    } else {
                        ButtonDefaults.outlinedButtonColors()
                    }
                ) {
                    Text(mode.label, fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            DapRequestType.entries.forEach { req ->
                OutlinedButton(
                    onClick = { requestType = req },
                    colors = if (requestType == req) {
                        ButtonDefaults.outlinedButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    } else {
                        ButtonDefaults.outlinedButtonColors()
                    }
                ) {
                    Text(req.label, fontSize = 12.sp)
                }
            }
        }

        when (transportMode) {
            DapTransportMode.PROVIDER -> {
                Text(
                    text = "Uses language plugin DAP provider '${selectedConfig.providerId ?: "auto-detected for current file"}'.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            DapTransportMode.STDIO -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = adapterCommand,
                        onValueChange = { adapterCommand = it },
                        label = { Text("Adapter Binary (e.g. gdb, lldb-dap, dlv)") },
                        singleLine = true,
                        modifier = Modifier.weight(0.45f)
                    )
                    OutlinedTextField(
                        value = adapterArgs,
                        onValueChange = { adapterArgs = it },
                        label = { Text("Adapter Args (e.g. --interpreter=dap)") },
                        singleLine = true,
                        modifier = Modifier.weight(0.55f)
                    )
                }
            }

            DapTransportMode.SOCKET -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Remote DAP Host") },
                        singleLine = true,
                        modifier = Modifier.weight(0.65f)
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = { Text("TCP Port") },
                        singleLine = true,
                        modifier = Modifier.weight(0.35f)
                    )
                }
            }
        }

        OutlinedTextField(
            value = program,
            onValueChange = { program = it },
            label = { Text("Target Program (\${file} or \${workspaceFolder}/bin)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = programArgs,
                onValueChange = { programArgs = it },
                label = { Text("Program Args") },
                singleLine = true,
                modifier = Modifier.weight(0.55f)
            )
            OutlinedTextField(
                value = cwd,
                onValueChange = { cwd = it },
                label = { Text("Working Dir") },
                singleLine = true,
                modifier = Modifier.weight(0.45f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = stopOnEntry,
                    onCheckedChange = { stopOnEntry = it }
                )
                Text(
                    "Stop on entry (pause at first instruction)",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val updated = selectedConfig.copy(
                            name = name.ifBlank { "Custom DAP" },
                            adapterType = adapterType.ifBlank { "dap" },
                            transportMode = transportMode,
                            requestType = requestType,
                            adapterCommand = adapterCommand,
                            adapterArgs = splitShellArgs(adapterArgs),
                            program = program.ifBlank { "\${file}" },
                            programArgs = splitShellArgs(programArgs),
                            cwd = cwd.ifBlank { "\${workspaceFolder}" },
                            host = host.ifBlank { "127.0.0.1" },
                            port = port.toIntOrNull() ?: 5678,
                            stopOnEntry = stopOnEntry
                        )
                        scope.launch {
                            val savedFile = withContext(Dispatchers.IO) {
                                val existing = DapLaunchConfigStore.loadConfigs(
                                    project,
                                    activeFile,
                                    DapSessionManager.discoverProviders()
                                ).toMutableList()
                                val idx = existing.indexOfFirst { it.name == updated.name }
                                if (idx >= 0) {
                                    existing[idx] = updated
                                } else {
                                    existing.add(0, updated)
                                }
                                DapLaunchConfigStore.saveConfigs(project, existing)
                            }
                            DapSessionManager.reloadProjectConfigs(project, activeFile)
                            DapSessionManager.selectConfig(updated)
                            saveFeedback = "Saved to ${savedFile.relativeTo(project.root).path}"
                        }
                    }
                ) {
                    Text("Save & Apply")
                }
            }
        }

        if (saveFeedback != null) {
            Text(
                text = saveFeedback!!,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF2EA043)
            )
        }
    }
}

private fun splitShellArgs(input: String): List<String> {
    if (input.isBlank()) return emptyList()
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escape = false
    for (ch in input) {
        when {
            escape -> {
                current.append(ch)
                escape = false
            }
            ch == '\\' && !inSingle -> escape = true
            ch == '\'' && !inDouble -> inSingle = !inSingle
            ch == '"' && !inSingle -> inDouble = !inDouble
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
    }
    if (current.isNotEmpty()) result.add(current.toString())
    return result
}
