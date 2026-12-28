/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.IdeServices
import org.cosmicide.ui.LocalPluginScreenScope
import java.io.File

internal enum class GitUiTab(val id: String, val label: String) {
    CHANGES("changes", "Changes"),
    BRANCHES("branches", "Branches"),
    HISTORY("history", "History"),
    STASH("stash", "Stash"),
    REMOTES("remotes", "Remotes & Config");

    companion object {
        fun fromId(id: String?): GitUiTab =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CHANGES
    }
}

internal data class GitDiffPreview(
    val title: String,
    val diffText: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitScreenContent(
    gitService: GitService,
    vcsProvider: GitVcsProvider,
    pluginContext: PluginContext,
    args: Map<String, String>
) {
    val screenScope = LocalPluginScreenScope.current
    val workspace = remember(pluginContext) { pluginContext.services.get(IdeServices.WORKSPACE) }
    val terminal = remember(pluginContext) { pluginContext.services.get(IdeServices.TERMINAL) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val argProjectPath = args["project_path"]
    val initialTab = remember(args) { GitUiTab.fromId(args["tab"]) }
    var selectedTab by remember(initialTab) { mutableStateOf(initialTab) }

    val projectDir = remember(argProjectPath, workspace?.activeProject?.value) {
        val raw = argProjectPath?.let(::File) ?: workspace?.activeProject?.value?.root
        raw?.let { gitService.resolveRepoRoot(it) ?: it }
    }
    val activeFilePath = args["file_path"] ?: workspace?.activeFile?.value?.absolutePath

    var isRepo by remember(projectDir) { mutableStateOf(false) }
    var isGitInstalled by remember { mutableStateOf(true) }
    var gitVersion by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(GitStatus()) }
    var branches by remember { mutableStateOf<List<GitBranch>>(emptyList()) }
    var commits by remember { mutableStateOf<List<GitCommit>>(emptyList()) }
    var stashes by remember { mutableStateOf<List<GitStash>>(emptyList()) }
    var tags by remember { mutableStateOf<List<GitTag>>(emptyList()) }
    var remotes by remember { mutableStateOf<List<GitRemote>>(emptyList()) }
    var userConfig by remember { mutableStateOf(GitUserConfig()) }
    var isBusy by remember { mutableStateOf(false) }
    var diffPreview by remember { mutableStateOf<GitDiffPreview?>(null) }

    suspend fun refreshAll(target: File) {
        isBusy = true
        try {
            val available = gitService.isGitAvailable(target)
            isGitInstalled = available
            if (!available) return
            gitVersion = gitService.getGitVersion(target)
            val repoCheck = withContext(Dispatchers.IO) { gitService.isRepository(target) }
            isRepo = repoCheck
            if (!repoCheck) return

            val repoRoot = withContext(Dispatchers.IO) { gitService.resolveRepoRoot(target) } ?: target
            gitService.getStatus(repoRoot).onSuccess { status = it }
            vcsProvider.refreshStatus(repoRoot)

            when (selectedTab) {
                GitUiTab.CHANGES -> Unit
                GitUiTab.BRANCHES -> {
                    gitService.getBranches(repoRoot).onSuccess { branches = it }
                    gitService.getTags(repoRoot).onSuccess { tags = it }
                }
                GitUiTab.HISTORY -> {
                    gitService.getLog(repoRoot).onSuccess { commits = it }
                }
                GitUiTab.STASH -> {
                    gitService.getStashes(repoRoot).onSuccess { stashes = it }
                }
                GitUiTab.REMOTES -> {
                    gitService.getRemotes(repoRoot).onSuccess { remotes = it }
                    userConfig = gitService.getUserConfig(repoRoot, global = false)
                }
            }
        } finally {
            isBusy = false
        }
    }

    fun runAction(
        successMessage: String? = null,
        action: suspend (File) -> Result<String>
    ) {
        val target = projectDir ?: return
        scope.launch {
            isBusy = true
            var snackbarMessage: String? = null
            try {
                val outcome = action(target)
                outcome.onSuccess { out ->
                    snackbarMessage = if (!successMessage.isNullOrBlank()) {
                        successMessage
                    } else if (out.isNotBlank()) {
                        out.lineSequence().first().take(120)
                    } else {
                        null
                    }
                }.onFailure { err ->
                    snackbarMessage = err.message ?: "Git operation failed"
                }
                refreshAll(target)
            } finally {
                isBusy = false
            }
            if (!snackbarMessage.isNullOrBlank()) {
                scope.launch {
                    snackbarHostState.showSnackbar(snackbarMessage)
                }
            }
        }
    }

    LaunchedEffect(projectDir, selectedTab) {
        projectDir?.let { refreshAll(it) }
    }

    val content: @Composable (Modifier) -> Unit = { containerModifier ->
        Column(modifier = containerModifier.fillMaxSize()) {
            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (projectDir == null) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Open a project to use Git Source Control.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (!isGitInstalled) {
                GitMissingCard(
                    onInstall = {
                        terminal?.openTerminal(
                            "Install Git",
                            projectDir,
                            "sh",
                            listOf("-c", "pacman -Sy --needed --noconfirm git openssh")
                        )
                    },
                    onRetry = { scope.launch { refreshAll(projectDir) } }
                )
            } else if (!isRepo) {
                GitNotInitializedCard(
                    projectDir = projectDir,
                    defaultBranch = pluginContext.settings.getString(GitService.KEY_DEFAULT_BRANCH, "main"),
                    onInit = { branch ->
                        runAction("Initialized Git repository ($branch)") { dir ->
                            val r = gitService.initRepository(dir, branch)
                            if (r.successful) Result.success(r.output)
                            else Result.failure(IllegalStateException(r.output.trim()))
                        }
                    }
                )
            } else {
                PrimaryScrollableTabRow(
                    selectedTabIndex = selectedTab.ordinal,
                    edgePadding = 12.dp,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    divider = {}
                ) {
                    GitUiTab.entries.forEach { tab ->
                        val title = if (tab == GitUiTab.CHANGES && status.totalChangedCount > 0) {
                            "${tab.label} (${status.totalChangedCount})"
                        } else {
                            tab.label
                        }
                        Tab(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            text = { Text(title, maxLines = 1) }
                        )
                    }
                }

                when (selectedTab) {
                    GitUiTab.CHANGES -> GitChangesTabContent(
                        repoRoot = projectDir,
                        status = status,
                        defaultSignOff = pluginContext.settings.getBoolean(GitService.KEY_DEFAULT_SIGN_OFF, false),
                        gitService = gitService,
                        onOpenDiff = { path, staged ->
                            scope.launch {
                                val diff = gitService.getFileDiff(projectDir, path, staged)
                                diffPreview = GitDiffPreview(
                                    title = if (staged) "$path (Staged)" else path,
                                    diffText = diff.ifBlank { "No diff available." }
                                )
                            }
                        },
                        onOpenFile = { relPath ->
                            val targetFile = projectDir.resolve(relPath)
                            if (targetFile.isFile) {
                                screenScope?.openFile(targetFile) ?: workspace?.openFile(targetFile)
                            }
                        },
                        onRunGit = ::runAction
                    )
                    GitUiTab.BRANCHES -> GitBranchesTabContent(
                        branches = branches,
                        tags = tags,
                        currentBranch = status.branch,
                        gitService = gitService,
                        repoRoot = projectDir,
                        onRunGit = ::runAction
                    )
                    GitUiTab.HISTORY -> GitHistoryTabContent(
                        repoRoot = projectDir,
                        commits = commits,
                        activeFilePath = activeFilePath,
                        gitService = gitService,
                        onShowDiff = { title, text ->
                            diffPreview = GitDiffPreview(title, text)
                        },
                        onRunGit = ::runAction
                    )
                    GitUiTab.STASH -> GitStashTabContent(
                        repoRoot = projectDir,
                        stashes = stashes,
                        gitService = gitService,
                        onShowDiff = { title, text ->
                            diffPreview = GitDiffPreview(title, text)
                        },
                        onRunGit = ::runAction
                    )
                    GitUiTab.REMOTES -> GitRemotesConfigTabContent(
                        repoRoot = projectDir,
                        remotes = remotes,
                        userConfig = userConfig,
                        gitVersion = gitVersion,
                        gitService = gitService,
                        onRunGit = ::runAction
                    )
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            var actionsExpanded by remember { mutableStateOf(false) }
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                title = {
                    Column {
                        Text(
                            text = projectDir?.name ?: "Git",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (isRepo && status.branch.isNotBlank()) {
                            val syncText = buildString {
                                append(status.branch)
                                if (status.ahead > 0) append(" ↑${status.ahead}")
                                if (status.behind > 0) append(" ↓${status.behind}")
                                if (status.totalChangedCount > 0) append(" • ${status.totalChangedCount} changed")
                            }
                            Text(
                                text = syncText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (screenScope != null) {
                        IconButton(onClick = { screenScope.navigateBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (projectDir != null) {
                        IconButton(onClick = { scope.launch { refreshAll(projectDir) } }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                        }
                        if (isRepo) {
                            IconButton(onClick = { actionsExpanded = true }) {
                                Icon(Icons.Filled.MoreVert, contentDescription = "More Git actions")
                            }
                            DropdownMenu(
                                expanded = actionsExpanded,
                                onDismissRequest = { actionsExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Fetch") },
                                    onClick = {
                                        actionsExpanded = false
                                        runAction("Fetch completed") { dir ->
                                            val r = gitService.fetch(dir)
                                            if (r.successful) Result.success(r.output) else Result.failure(IllegalStateException(r.output))
                                        }
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Pull") },
                                    onClick = {
                                        actionsExpanded = false
                                        runAction("Pull completed") { dir ->
                                            val r = gitService.pull(dir)
                                            if (r.successful) Result.success(r.output) else Result.failure(IllegalStateException(r.output))
                                        }
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Push") },
                                    onClick = {
                                        actionsExpanded = false
                                        runAction("Push completed") { dir ->
                                            val r = gitService.push(dir)
                                            if (r.successful) Result.success(r.output) else Result.failure(IllegalStateException(r.output))
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        content(Modifier.padding(padding))
    }

    diffPreview?.let { preview ->
        GitDiffDialog(
            preview = preview,
            onDismiss = { diffPreview = null }
        )
    }
}

@Composable
private fun GitMissingCard(
    onInstall: () -> Unit,
    onRetry: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Git is not installed",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = "Install git and openssh via pacman to enable full source control.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onInstall) { Text("Install Git & OpenSSH") }
                OutlinedButton(onClick = onRetry) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun GitNotInitializedCard(
    projectDir: File,
    defaultBranch: String,
    onInit: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Not a Git Repository",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "'${projectDir.name}' does not have a .git directory yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = { onInit(defaultBranch.ifBlank { "main" }) }) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Initialize Repository (${defaultBranch.ifBlank { "main" }})")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitDiffDialog(
    preview: GitDiffPreview,
    onDismiss: () -> Unit
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val lines = remember(preview.diffText) { preview.diffText.lines() }
    val addBg = if (dark) Color(0xFF143821) else Color(0xFFE6FFEC)
    val delBg = if (dark) Color(0xFF421A1D) else Color(0xFFFFEBE9)
    val hunkBg = if (dark) Color(0xFF1A2D45) else Color(0xFFDDF4FF)
    val addFg = if (dark) Color(0xFF7EE787) else Color(0xFF116329)
    val delFg = if (dark) Color(0xFFFFA198) else Color(0xFF82071E)
    val hunkFg = if (dark) Color(0xFF79C0FF) else Color(0xFF0550AE)

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = preview.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close diff")
                }
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier = Modifier.fillMaxWidth()
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp, max = 520.dp)
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 8.dp)
                ) {
                    items(lines) { line ->
                        val (bg, fg) = when {
                            line.startsWith("+") && !line.startsWith("+++") -> addBg to addFg
                            line.startsWith("-") && !line.startsWith("---") -> delBg to delFg
                            line.startsWith("@@") -> hunkBg to hunkFg
                            else -> Color.Transparent to MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = line.ifEmpty { " " },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = fg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .padding(horizontal = 10.dp, vertical = 1.dp)
                        )
                    }
                }
            }
        }
    }
}
