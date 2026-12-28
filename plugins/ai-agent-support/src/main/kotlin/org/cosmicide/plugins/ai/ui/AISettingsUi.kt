package org.cosmicide.plugins.ai.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.cosmicide.plugins.ai.engine.LlmClients
import org.cosmicide.plugins.ai.model.AcpAgentPreset
import org.cosmicide.plugins.ai.model.AcpAgentProfile
import org.cosmicide.plugins.ai.model.AgentRunMode
import org.cosmicide.plugins.ai.model.ApprovalPolicy
import org.cosmicide.plugins.ai.model.ByokProfile
import org.cosmicide.plugins.ai.model.LlmProviderType
import org.cosmicide.plugins.ai.settings.AISettingsStore
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.TerminalHostService
import org.cosmicide.ui.LocalPluginScreenScope
import java.io.File
import java.util.UUID

private enum class AISettingsTab(val title: String) {
    CLI_AGENTS("CLI Agents"),
    BYOK_MODELS("BYOK Models"),
    BEHAVIOR("Behavior")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AISettingsUi(
    settingsStore: AISettingsStore,
    llmClients: LlmClients,
    terminalHost: TerminalHostService?,
    commandExecution: CommandExecutionService? = null,
    workingDirectory: File
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val screenScope = LocalPluginScreenScope.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    val byokProfiles by settingsStore.byokProfiles.collectAsState()
    val acpProfiles by settingsStore.acpProfiles.collectAsState()
    val activeMode by settingsStore.activeMode.collectAsState()
    val activeByokId by settingsStore.activeByokId.collectAsState()
    val activeAcpId by settingsStore.activeAcpId.collectAsState()
    val approvalPolicy by settingsStore.approvalPolicy.collectAsState()

    var selectedTabIndex by remember { mutableIntStateOf(0) }
    var editingByok by remember { mutableStateOf<ByokProfile?>(null) }
    var showByokDialog by remember { mutableStateOf(false) }

    var editingAcp by remember { mutableStateOf<AcpAgentProfile?>(null) }
    var showAcpDialog by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "AI Coding Agent",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (activeMode == AgentRunMode.ACP) "Active: CLI Agent (ACP)" else "Active: BYOK Model",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    if (screenScope != null) {
                        IconButton(onClick = { screenScope.navigateBack() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                scrollBehavior = scrollBehavior
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            PrimaryTabRow(
                selectedTabIndex = selectedTabIndex,
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            ) {
                AISettingsTab.entries.forEachIndexed { index, tab ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = {
                            Text(
                                text = tab.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }

            when (AISettingsTab.entries[selectedTabIndex]) {
                AISettingsTab.CLI_AGENTS -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "External CLI Agents (ACP)",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Install & sign in to run agents wired to Cosmic IDE's MCP server.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                FilledTonalButton(onClick = {
                                    editingAcp = null
                                    showAcpDialog = true
                                }) {
                                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add")
                                }
                            }
                        }

                        items(acpProfiles, key = { it.id }) { profile ->
                            var isInstalled by remember(profile.command, workingDirectory) { mutableStateOf(false) }
                            LaunchedEffect(profile.command, workingDirectory) {
                                isInstalled = withContext(Dispatchers.IO) {
                                    profile.command.isNotBlank() &&
                                        (commandExecution?.isCommandAvailable(profile.command, workingDirectory) == true)
                                }
                            }
                            val isActive = activeMode == AgentRunMode.ACP && activeAcpId == profile.id
                            AcpAgentCard(
                                profile = profile,
                                isInstalled = isInstalled,
                                isActive = isActive,
                                onSelect = {
                                    settingsStore.setActiveMode(AgentRunMode.ACP)
                                    settingsStore.setActiveAcpId(profile.id)
                                },
                                onInstallAndAuth = {
                                    val cmd = profile.preset.installHint.ifBlank { profile.preset.authCommand }
                                    if (cmd.isNotBlank() && terminalHost != null) {
                                        terminalHost.openTerminal(
                                            title = "Setup ${profile.name}",
                                            workingDirectory = workingDirectory,
                                            command = "sh",
                                            arguments = listOf("-c", cmd)
                                        )
                                    }
                                },
                                onSignIn = {
                                    val authCmd = profile.preset.authCommand.ifBlank { profile.command }
                                    if (authCmd.isNotBlank() && terminalHost != null) {
                                        terminalHost.openTerminal(
                                            title = "Sign In: ${profile.name}",
                                            workingDirectory = workingDirectory,
                                            command = "sh",
                                            arguments = listOf("-c", authCmd)
                                        )
                                    }
                                },
                                onEdit = {
                                    editingAcp = profile
                                    showAcpDialog = true
                                },
                                onDelete = { settingsStore.deleteAcpProfile(profile.id) },
                                terminalAvailable = terminalHost != null
                            )
                        }
                    }
                }

                AISettingsTab.BYOK_MODELS -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Bring Your Own Key (BYOK)",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Direct streaming + tool calling using your own provider API keys.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                FilledTonalButton(onClick = {
                                    editingByok = null
                                    showByokDialog = true
                                }) {
                                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add")
                                }
                            }
                        }

                        items(byokProfiles, key = { it.id }) { profile ->
                            val isActive = activeMode == AgentRunMode.BYOK && activeByokId == profile.id
                            ByokProfileCard(
                                profile = profile,
                                isActive = isActive,
                                onSelect = {
                                    settingsStore.setActiveMode(AgentRunMode.BYOK)
                                    settingsStore.setActiveByokId(profile.id)
                                },
                                onTest = {
                                    scope.launch {
                                        val res = llmClients.testConnection(profile)
                                        val msg = res.fold(
                                            onSuccess = { "Connected: $it" },
                                            onFailure = { "Failed: ${it.message}" }
                                        )
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }
                                },
                                onEdit = {
                                    editingByok = profile
                                    showByokDialog = true
                                },
                                onDelete = { settingsStore.deleteByokProfile(profile.id) }
                            )
                        }
                    }
                }

                AISettingsTab.BEHAVIOR -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        item {
                            Text(
                                text = "Default Agent Mode",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(8.dp))
                            Card(
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilterChip(
                                        selected = activeMode == AgentRunMode.BYOK,
                                        onClick = { settingsStore.setActiveMode(AgentRunMode.BYOK) },
                                        label = { Text("BYOK Model") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    FilterChip(
                                        selected = activeMode == AgentRunMode.ACP,
                                        onClick = { settingsStore.setActiveMode(AgentRunMode.ACP) },
                                        label = { Text("CLI Agent (ACP)") },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }

                        item {
                            Text(
                                text = "Tool & Edit Approval Policy",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(8.dp))
                            Card(
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    val entries = ApprovalPolicy.entries
                                    entries.forEachIndexed { idx, policy ->
                                        val (title, subtitle) = when (policy) {
                                            ApprovalPolicy.ASK_FOR_WRITES_AND_COMMANDS ->
                                                "Ask for edits & commands" to "Shows diff approval for file writes and confirms shell commands (Recommended)"
                                            ApprovalPolicy.AUTO_APPROVE_READS_ONLY ->
                                                "Auto-approve reads only" to "Reads run automatically; writes and commands require confirmation"
                                            ApprovalPolicy.AUTO_APPROVE_ALL ->
                                                "Auto-approve all tools" to "Runs edits and commands without confirmation prompts"
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { settingsStore.setApprovalPolicy(policy) }
                                                .padding(horizontal = 12.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            RadioButton(
                                                selected = approvalPolicy == policy,
                                                onClick = { settingsStore.setApprovalPolicy(policy) }
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = title,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                Text(
                                                    text = subtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        if (idx < entries.lastIndex) {
                                            HorizontalDivider(
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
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

    if (showByokDialog) {
        ByokProfileDialog(
            initial = editingByok,
            onDismiss = { showByokDialog = false },
            onSave = {
                settingsStore.saveByokProfile(it)
                showByokDialog = false
            }
        )
    }

    if (showAcpDialog) {
        AcpProfileDialog(
            initial = editingAcp,
            onDismiss = { showAcpDialog = false },
            onSave = {
                settingsStore.saveAcpProfile(it)
                showAcpDialog = false
            }
        )
    }
}

@Composable
private fun AcpAgentCard(
    profile: AcpAgentProfile,
    isInstalled: Boolean,
    isActive: Boolean,
    onSelect: () -> Unit,
    onInstallAndAuth: () -> Unit,
    onSignIn: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    terminalAvailable: Boolean
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${profile.command} ${profile.args.joinToString(" ")}".trim(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusBadge(
                    label = if (isInstalled) "Installed" else "Not installed",
                    containerColor = if (isInstalled) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = if (isInstalled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            var cardMenuExpanded by remember(profile.id) { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isActive) {
                    FilledTonalButton(onClick = onSelect) {
                        Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Active")
                    }
                } else {
                    OutlinedButton(onClick = onSelect) {
                        Text("Use")
                    }
                }

                if (terminalAvailable && !isInstalled && profile.preset.installHint.isNotBlank()) {
                    Button(onClick = onInstallAndAuth) {
                        Text("Install")
                    }
                }

                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { cardMenuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Agent options")
                    }
                    DropdownMenu(
                        expanded = cardMenuExpanded,
                        onDismissRequest = { cardMenuExpanded = false }
                    ) {
                        if (terminalAvailable && profile.preset.authCommand.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text("Sign In") },
                                onClick = {
                                    cardMenuExpanded = false
                                    onSignIn()
                                }
                            )
                        }
                        if (terminalAvailable && isInstalled && profile.preset.installHint.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text("Reinstall & Sign In") },
                                onClick = {
                                    cardMenuExpanded = false
                                    onInstallAndAuth()
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Edit") },
                            onClick = {
                                cardMenuExpanded = false
                                onEdit()
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                cardMenuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ByokProfileCard(
    profile: ByokProfile,
    isActive: Boolean,
    onSelect: () -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val hasKey = profile.apiKey.isNotBlank() || profile.providerType == LlmProviderType.OLLAMA
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${profile.providerType.displayName} • ${profile.model}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusBadge(
                    label = if (hasKey) "Ready" else "No API key",
                    containerColor = if (hasKey) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                    contentColor = if (hasKey) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    }
                )
            }

            var cardMenuExpanded by remember(profile.id) { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isActive) {
                    FilledTonalButton(onClick = onSelect) {
                        Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Active")
                    }
                } else {
                    OutlinedButton(onClick = onSelect) {
                        Text("Use")
                    }
                }
                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { cardMenuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Model options")
                    }
                    DropdownMenu(
                        expanded = cardMenuExpanded,
                        onDismissRequest = { cardMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Test Connection") },
                            onClick = {
                                cardMenuExpanded = false
                                onTest()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Edit") },
                            onClick = {
                                cardMenuExpanded = false
                                onEdit()
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                cardMenuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(
    label: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(containerColor)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ByokProfileDialog(
    initial: ByokProfile?,
    onDismiss: () -> Unit,
    onSave: (ByokProfile) -> Unit
) {
    var providerType by remember { mutableStateOf(initial?.providerType ?: LlmProviderType.OPENAI) }
    var name by remember { mutableStateOf(initial?.name ?: providerType.displayName) }
    var baseUrl by remember { mutableStateOf(initial?.baseUrl ?: providerType.defaultBaseUrl) }
    var model by remember { mutableStateOf(initial?.model ?: providerType.defaultModel) }
    var apiKey by remember { mutableStateOf(initial?.apiKey.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(0.8f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(if (initial == null) "Add BYOK Provider" else "Edit BYOK Provider") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LlmProviderType.entries.forEach { pt ->
                        FilterChip(
                            selected = providerType == pt,
                            onClick = {
                                providerType = pt
                                if (initial == null) {
                                    name = pt.displayName
                                    baseUrl = pt.defaultBaseUrl
                                    model = pt.defaultModel
                                }
                            },
                            label = { Text(pt.displayName) }
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Profile Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    ByokProfile(
                        id = initial?.id ?: UUID.randomUUID().toString().take(8),
                        name = name.trim().ifBlank { providerType.displayName },
                        providerType = providerType,
                        baseUrl = baseUrl.trim(),
                        apiKey = apiKey.trim(),
                        model = model.trim()
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun AcpProfileDialog(
    initial: AcpAgentProfile?,
    onDismiss: () -> Unit,
    onSave: (AcpAgentProfile) -> Unit
) {
    var preset by remember { mutableStateOf(initial?.preset ?: AcpAgentPreset.ANTIGRAVITY) }
    var name by remember { mutableStateOf(initial?.name ?: preset.displayName) }
    var command by remember { mutableStateOf(initial?.command ?: preset.defaultCommand) }
    var argsText by remember { mutableStateOf((initial?.args ?: preset.defaultArgs).joinToString(" ")) }
    var envName by remember { mutableStateOf(initial?.apiKeyEnvName.orEmpty()) }
    var envValue by remember { mutableStateOf(initial?.apiKeyEnvValue.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(0.8f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(if (initial == null) "Add ACP CLI Agent" else "Edit ACP CLI Agent") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AcpAgentPreset.entries.forEach { p ->
                        FilterChip(
                            selected = preset == p,
                            onClick = {
                                preset = p
                                if (initial == null && p != AcpAgentPreset.CUSTOM) {
                                    name = p.displayName
                                    command = p.defaultCommand
                                    argsText = p.defaultArgs.joinToString(" ")
                                }
                            },
                            label = { Text(p.displayName) }
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Agent Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text("Command") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = argsText,
                    onValueChange = { argsText = it },
                    label = { Text("Arguments") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = envName,
                    onValueChange = { envName = it },
                    label = { Text("API Key Env Var (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = envValue,
                    onValueChange = { envValue = it },
                    label = { Text("API Key Value (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                if (name.isBlank() || command.isBlank()) return@Button
                onSave(
                    AcpAgentProfile(
                        id = initial?.id ?: UUID.randomUUID().toString().take(8),
                        name = name.trim(),
                        preset = preset,
                        command = command.trim(),
                        args = argsText.split(' ').map { it.trim() }.filter { it.isNotEmpty() },
                        apiKeyEnvName = envName.trim(),
                        apiKeyEnvValue = envValue.trim()
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
