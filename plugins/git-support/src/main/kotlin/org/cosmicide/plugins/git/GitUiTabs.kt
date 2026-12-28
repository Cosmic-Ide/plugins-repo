/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.cosmicide.project.CommandResult
import java.io.File

private fun CommandResult.toResult(): Result<String> =
    if (successful) Result.success(output) else Result.failure(IllegalStateException(output.trim().ifBlank { "Exit code $exitCode" }))

@Composable
internal fun GitChangesTabContent(
    repoRoot: File,
    status: GitStatus,
    defaultSignOff: Boolean,
    gitService: GitService,
    onOpenDiff: (path: String, staged: Boolean) -> Unit,
    onOpenFile: (path: String) -> Unit,
    onRunGit: (successMessage: String?, suspend (File) -> Result<String>) -> Unit
) {
    var commitMessage by remember { mutableStateOf("") }
    var amend by remember { mutableStateOf(false) }
    var signOff by remember(defaultSignOff) { mutableStateOf(defaultSignOff) }
    var confirmDiscardFile by remember { mutableStateOf<GitFileStatus?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (status.operationState != GitOperationState.NONE) {
            item(key = "op-banner") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Operation in progress: ${status.operationState.name}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (status.operationState == GitOperationState.REBASING) {
                                FilledTonalButton(onClick = {
                                    onRunGit("Rebase continued") { gitService.continueRebase(it).toResult() }
                                }) { Text("Continue") }
                                OutlinedButton(onClick = {
                                    onRunGit("Rebase aborted") { gitService.abortRebase(it).toResult() }
                                }) { Text("Abort") }
                            } else if (status.operationState == GitOperationState.MERGING) {
                                OutlinedButton(onClick = {
                                    onRunGit("Merge aborted") { gitService.abortMerge(it).toResult() }
                                }) { Text("Abort Merge") }
                            } else if (status.operationState == GitOperationState.CHERRY_PICKING) {
                                OutlinedButton(onClick = {
                                    onRunGit("Cherry-pick aborted") { gitService.abortCherryPick(it).toResult() }
                                }) { Text("Abort Cherry-Pick") }
                            }
                        }
                    }
                }
            }
        }

        item(key = "commit-composer") {
            var showCommitOptions by remember { mutableStateOf(false) }
            val canCommit = (commitMessage.isNotBlank() || amend) && (status.staged.isNotEmpty() || amend)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = commitMessage,
                        onValueChange = { commitMessage = it },
                        placeholder = { Text("Commit message…") },
                        minLines = 1,
                        maxLines = 4,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            enabled = canCommit,
                            onClick = {
                                val msg = commitMessage
                                val doAmend = amend
                                val doSign = signOff
                                onRunGit("Committed") { dir ->
                                    gitService.commit(dir, msg, doAmend, doSign).toResult().also {
                                        if (it.isSuccess) commitMessage = ""
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (amend) "Amend Commit" else "Commit")
                        }
                        Box {
                            IconButton(onClick = { showCommitOptions = !showCommitOptions }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "Commit options")
                            }
                            DropdownMenu(
                                expanded = showCommitOptions,
                                onDismissRequest = { showCommitOptions = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Commit & Push") },
                                    enabled = canCommit,
                                    onClick = {
                                        showCommitOptions = false
                                        val msg = commitMessage
                                        val doAmend = amend
                                        val doSign = signOff
                                        onRunGit("Committed and pushed") { dir ->
                                            val c = gitService.commit(dir, msg, doAmend, doSign)
                                            if (!c.successful) return@onRunGit c.toResult()
                                            commitMessage = ""
                                            gitService.push(dir).toResult()
                                        }
                                    }
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text(if (amend) "✓ Amend previous commit" else "Amend previous commit") },
                                    onClick = { amend = !amend }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (signOff) "✓ Sign-off (-s)" else "Sign-off (-s)") },
                                    onClick = { signOff = !signOff }
                                )
                                HorizontalDivider()
                                listOf("feat: ", "fix: ", "refactor: ", "docs: ", "chore: ", "perf: ").forEach { prefix ->
                                    DropdownMenuItem(
                                        text = { Text("Prefix: ${prefix.trim()}") },
                                        onClick = {
                                            showCommitOptions = false
                                            if (!commitMessage.startsWith(prefix)) {
                                                commitMessage = prefix + commitMessage
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (status.conflicted.isNotEmpty()) {
            item(key = "header-conflicted") {
                Text(
                    text = "Conflicts (${status.conflicted.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            }
            items(status.conflicted, key = { "conflict:${it.path}" }) { file ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(file.path, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { onOpenFile(file.path) }) { Text("Open") }
                            FilledTonalButton(onClick = {
                                onRunGit("Accepted ours for ${file.displayName}") {
                                    gitService.acceptOurs(it, listOf(file.path)).toResult()
                                }
                            }) { Text("Ours") }
                            FilledTonalButton(onClick = {
                                onRunGit("Accepted theirs for ${file.displayName}") {
                                    gitService.acceptTheirs(it, listOf(file.path)).toResult()
                                }
                            }) { Text("Theirs") }
                        }
                    }
                }
            }
        }

        if (status.staged.isNotEmpty()) {
            item(key = "header-staged") {
                SectionActionHeader(
                    title = "Staged (${status.staged.size})",
                    actionLabel = "Unstage All",
                    onAction = {
                        onRunGit("Unstaged all") { gitService.unstageAll(it).toResult() }
                    }
                )
            }
            items(status.staged, key = { "staged:${it.path}" }) { file ->
                GitFileChangeRow(
                    file = file,
                    badge = file.stagedState.toString(),
                    primaryLabel = "Unstage",
                    onPrimary = {
                        onRunGit(null) { gitService.unstageFiles(it, listOf(file.path)).toResult() }
                    },
                    onDiff = { onOpenDiff(file.path, true) },
                    onOpen = { onOpenFile(file.path) }
                )
            }
        }

        if (status.unstaged.isNotEmpty()) {
            item(key = "header-unstaged") {
                SectionActionHeader(
                    title = "Changes (${status.unstaged.size})",
                    actionLabel = "Stage All",
                    onAction = {
                        onRunGit("Staged all") { gitService.stageAll(it).toResult() }
                    }
                )
            }
            items(status.unstaged, key = { "unstaged:${it.path}" }) { file ->
                GitFileChangeRow(
                    file = file,
                    badge = file.unstagedState.toString(),
                    primaryLabel = "Stage",
                    onPrimary = {
                        onRunGit(null) { gitService.stageFiles(it, listOf(file.path)).toResult() }
                    },
                    onSecondaryLabel = "Discard",
                    onSecondary = { confirmDiscardFile = file },
                    onDiff = { onOpenDiff(file.path, false) },
                    onOpen = { onOpenFile(file.path) }
                )
            }
        }

        if (status.untracked.isNotEmpty()) {
            item(key = "header-untracked") {
                SectionActionHeader(
                    title = "Untracked (${status.untracked.size})",
                    actionLabel = if (status.unstaged.isEmpty()) "Stage All" else null,
                    onAction = {
                        onRunGit("Staged all") { gitService.stageAll(it).toResult() }
                    }
                )
            }
            items(status.untracked, key = { "untracked:${it.path}" }) { file ->
                GitFileChangeRow(
                    file = file,
                    badge = "?",
                    primaryLabel = "Stage",
                    onPrimary = {
                        onRunGit(null) { gitService.stageFiles(it, listOf(file.path)).toResult() }
                    },
                    onSecondaryLabel = "Delete",
                    onSecondary = { confirmDiscardFile = file },
                    onDiff = { onOpenDiff(file.path, false) },
                    onOpen = { onOpenFile(file.path) }
                )
            }
        }

        if (status.isClean) {
            item(key = "clean-tree") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Working tree clean — no pending changes in ${repoRoot.name}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        }
    }

    confirmDiscardFile?.let { file ->
        AlertDialog(
            onDismissRequest = { confirmDiscardFile = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text(if (file.isUntracked) "Delete Untracked File?" else "Discard Changes?") },
            text = { Text("This will permanently revert '${file.path}'.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        confirmDiscardFile = null
                        onRunGit("Reverted ${file.displayName}") { dir ->
                            if (file.isUntracked) {
                                gitService.cleanUntracked(dir, listOf(file.path)).toResult()
                            } else {
                                gitService.discardFiles(dir, listOf(file.path)).toResult()
                            }
                        }
                    }
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscardFile = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SectionActionHeader(
    title: String,
    actionLabel: String?,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (actionLabel != null) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
private fun GitFileChangeRow(
    file: GitFileStatus,
    badge: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    onSecondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    onDiff: () -> Unit,
    onOpen: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clickable { onDiff() }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = badge,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (file.parentPath.isNotEmpty()) {
                    Text(
                        text = file.parentPath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            FilledTonalButton(
                onClick = onPrimary,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(primaryLabel, maxLines = 1)
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "File actions")
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("View Diff") },
                        onClick = {
                            menuExpanded = false
                            onDiff()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Open File") },
                        onClick = {
                            menuExpanded = false
                            onOpen()
                        }
                    )
                    if (onSecondaryLabel != null && onSecondary != null) {
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(onSecondaryLabel, color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuExpanded = false
                                onSecondary()
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitBranchesTabContent(
    branches: List<GitBranch>,
    tags: List<GitTag>,
    currentBranch: String,
    gitService: GitService,
    repoRoot: File,
    onRunGit: (String?, suspend (File) -> Result<String>) -> Unit
) {
    var filter by remember { mutableStateOf("") }
    var showCreateBranch by remember { mutableStateOf(false) }
    var showCreateTag by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<GitBranch?>(null) }
    var deleteTarget by remember { mutableStateOf<GitBranch?>(null) }
    var selectedBranch by remember { mutableStateOf<GitBranch?>(null) }
    var branchMenuExpanded by remember { mutableStateOf(false) }

    val filteredBranches = remember(branches, filter) {
        val q = filter.trim().lowercase()
        if (q.isEmpty()) branches else branches.filter { it.name.lowercase().contains(q) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "branch-controls") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    placeholder = { Text("Filter branches…") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                FilledTonalButton(
                    onClick = { showCreateBranch = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text("+ Branch")
                }
                Box {
                    IconButton(onClick = { branchMenuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "More branch actions")
                    }
                    DropdownMenu(
                        expanded = branchMenuExpanded,
                        onDismissRequest = { branchMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("New Tag") },
                            onClick = {
                                branchMenuExpanded = false
                                showCreateTag = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Push Tags") },
                            onClick = {
                                branchMenuExpanded = false
                                onRunGit("Pushed tags") { gitService.push(it, tags = true).toResult() }
                            }
                        )
                    }
                }
            }
        }

        item(key = "branches-header") {
            Text(
                text = "Branches (${filteredBranches.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        items(filteredBranches, key = { "${it.isRemote}:${it.name}" }) { branch ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (branch.isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                else MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().clickable { selectedBranch = branch }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (branch.isCurrent) "● ${branch.name}" else branch.name,
                                fontWeight = if (branch.isCurrent) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Text(
                                text = branch.hash,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (branch.subject.isNotBlank() || branch.trackInfo.isNotBlank()) {
                            Text(
                                text = listOfNotNull(
                                    branch.trackInfo.ifBlank { null },
                                    branch.subject.ifBlank { null }
                                ).joinToString(" • "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = { selectedBranch = branch }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Branch actions")
                    }
                }
            }
        }

        item(key = "tags-header") {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Tags (${tags.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
        items(tags, key = { "tag:${it.name}" }) { tag ->
            Surface(tonalElevation = 1.dp, shape = MaterialTheme.shapes.small) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tag.name, fontWeight = FontWeight.Medium)
                        Text(
                            text = listOfNotNull(
                                tag.targetHash.ifBlank { null },
                                tag.taggerDate.ifBlank { null },
                                tag.subject.ifBlank { null }
                            ).joinToString(" • "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            onRunGit("Checked out ${tag.name}") {
                                gitService.checkoutBranch(it, tag.name).toResult()
                            }
                        }) { Text("Checkout") }
                        TextButton(onClick = {
                            onRunGit("Deleted tag ${tag.name}") {
                                gitService.deleteTag(it, tag.name).toResult()
                            }
                        }) { Text("Delete") }
                    }
                }
            }
        }
    }

    selectedBranch?.let { branch ->
        ModalBottomSheet(
            onDismissRequest = { selectedBranch = null },
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (branch.isCurrent) "${branch.name} (current)" else branch.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (branch.subject.isNotBlank()) {
                    Text(
                        text = "${branch.hash} • ${branch.subject}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                if (!branch.isCurrent) {
                    Button(
                        onClick = {
                            selectedBranch = null
                            onRunGit("Checked out ${branch.name}") { dir ->
                                if (branch.isRemote) gitService.checkoutRemoteBranch(dir, branch.name).toResult()
                                else gitService.checkoutBranch(dir, branch.name).toResult()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Checkout") }
                    FilledTonalButton(
                        onClick = {
                            selectedBranch = null
                            onRunGit("Merged ${branch.name} into $currentBranch") {
                                gitService.mergeBranch(it, branch.name).toResult()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Merge into $currentBranch") }
                    OutlinedButton(
                        onClick = {
                            selectedBranch = null
                            onRunGit("Rebased onto ${branch.name}") {
                                gitService.rebaseBranch(it, branch.name).toResult()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Rebase onto ${branch.name}") }
                }
                if (!branch.isRemote) {
                    OutlinedButton(
                        onClick = {
                            selectedBranch = null
                            renameTarget = branch
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Rename") }
                    if (!branch.isCurrent) {
                        TextButton(
                            onClick = {
                                selectedBranch = null
                                deleteTarget = branch
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Delete Branch", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    if (showCreateBranch) {
        var name by remember { mutableStateOf("") }
        var checkout by remember { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { showCreateBranch = false },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Create Branch") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Branch name") },
                        placeholder = { Text("feature/my-feature") },
                        singleLine = true
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checkout, onCheckedChange = { checkout = it })
                        Text("Checkout immediately")
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = GitParsers.isSafeRef(name.trim()),
                    onClick = {
                        val branchName = name.trim()
                        val switchTo = checkout
                        showCreateBranch = false
                        onRunGit("Created branch $branchName") {
                            gitService.createBranch(it, branchName, checkout = switchTo).toResult()
                        }
                    }
                ) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showCreateBranch = false }) { Text("Cancel") } }
        )
    }

    if (showCreateTag) {
        var name by remember { mutableStateOf("") }
        var msg by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateTag = false },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Create Tag") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Tag name") },
                        placeholder = { Text("v1.0.0") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = msg,
                        onValueChange = { msg = it },
                        label = { Text("Annotation message (optional)") }
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = GitParsers.isSafeRef(name.trim()),
                    onClick = {
                        val tagName = name.trim()
                        val tagMsg = msg.trim()
                        showCreateTag = false
                        onRunGit("Created tag $tagName") {
                            gitService.createTag(it, tagName, tagMsg).toResult()
                        }
                    }
                ) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showCreateTag = false }) { Text("Cancel") } }
        )
    }

    renameTarget?.let { branch ->
        var newName by remember(branch) { mutableStateOf(branch.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Rename Branch") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("New branch name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    enabled = GitParsers.isSafeRef(newName.trim()) && newName.trim() != branch.name,
                    onClick = {
                        val target = newName.trim()
                        renameTarget = null
                        onRunGit("Renamed branch to $target") {
                            gitService.renameBranch(it, branch.name, target).toResult()
                        }
                    }
                ) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }

    deleteTarget?.let { branch ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Delete Branch '${branch.name}'?") },
            text = { Text("Choose safe delete (-d) or force delete (-D).") },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        deleteTarget = null
                        onRunGit("Deleted ${branch.name}") {
                            gitService.deleteBranch(it, branch.name, force = false).toResult()
                        }
                    }) { Text("Delete") }
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        onClick = {
                            deleteTarget = null
                            onRunGit("Force deleted ${branch.name}") {
                                gitService.deleteBranch(it, branch.name, force = true).toResult()
                            }
                        }
                    ) { Text("Force Delete") }
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } }
        )
    }
}

@Composable
internal fun GitHistoryTabContent(
    repoRoot: File,
    commits: List<GitCommit>,
    activeFilePath: String?,
    gitService: GitService,
    onShowDiff: (String, String) -> Unit,
    onRunGit: (String?, suspend (File) -> Result<String>) -> Unit
) {
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var showBlame by remember(activeFilePath) { mutableStateOf(!activeFilePath.isNullOrBlank()) }
    var blameLines by remember { mutableStateOf<List<GitBlameLine>>(emptyList()) }
    var selectedCommit by remember { mutableStateOf<GitCommit?>(null) }
    var selectedFiles by remember { mutableStateOf<List<GitCommitFile>>(emptyList()) }
    var resetTarget by remember { mutableStateOf<GitCommit?>(null) }

    val activeRelPath = remember(repoRoot, activeFilePath) {
        activeFilePath?.let { path ->
            runCatching {
                val r = repoRoot.canonicalFile.toPath()
                val f = File(path).canonicalFile.toPath()
                if (f.startsWith(r)) r.relativize(f).toString().replace(File.separatorChar, '/') else null
            }.getOrNull()
        }
    }

    val filteredCommits = remember(commits, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) commits
        else commits.filter {
            it.message.lowercase().contains(q) ||
                it.author.lowercase().contains(q) ||
                it.shortHash.lowercase().contains(q)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "history-controls") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Search commit message, author, or hash") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (activeRelPath != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !showBlame,
                            onClick = { showBlame = false },
                            label = { Text("Commit Log") }
                        )
                        FilterChip(
                            selected = showBlame,
                            onClick = {
                                showBlame = true
                                scope.launch {
                                    gitService.getBlame(repoRoot, activeRelPath)
                                        .onSuccess { blameLines = it }
                                }
                            },
                            label = { Text("Blame: ${File(activeRelPath).name}") }
                        )
                    }
                }
            }
        }

        if (showBlame) {
            items(blameLines, key = { it.lineNumber }) { line ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "${line.lineNumber}".padStart(4),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = line.hash,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = line.author.take(12).padEnd(12),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Text(
                        text = line.content,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            items(filteredCommits, key = { it.hash }) { commit ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable {
                        selectedCommit = commit
                        scope.launch {
                            selectedFiles = gitService.getCommitFiles(repoRoot, commit.hash)
                        }
                    }
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = commit.message,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = commit.shortHash,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (commit.refs.isNotBlank()) {
                            Text(
                                text = commit.refs,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Text(
                            text = "${commit.author} • ${commit.relativeDate}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    selectedCommit?.let { commit ->
        AlertDialog(
            onDismissRequest = { selectedCommit = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("${commit.shortHash}: ${commit.message}", maxLines = 2) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${commit.author} (${commit.relativeDate})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (selectedFiles.isNotEmpty()) {
                        LazyColumn(modifier = Modifier.height(160.dp)) {
                            items(selectedFiles) { f ->
                                Text(
                                    text = "${f.status}  ${f.path}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilledTonalButton(onClick = {
                            selectedCommit = null
                            scope.launch {
                                val diff = gitService.getCommitDiff(repoRoot, commit.hash)
                                onShowDiff("${commit.shortHash} Diff", diff)
                            }
                        }) { Text("View Patch") }
                        OutlinedButton(onClick = {
                            selectedCommit = null
                            onRunGit("Cherry-picked ${commit.shortHash}") {
                                gitService.cherryPick(it, commit.hash).toResult()
                            }
                        }) { Text("Cherry-Pick") }
                        OutlinedButton(onClick = {
                            selectedCommit = null
                            onRunGit("Reverted ${commit.shortHash}") {
                                gitService.revertCommit(it, commit.hash).toResult()
                            }
                        }) { Text("Revert") }
                        OutlinedButton(onClick = {
                            selectedCommit = null
                            resetTarget = commit
                        }) { Text("Reset…") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedCommit = null }) { Text("Close") }
            }
        )
    }

    var confirmHardReset by remember { mutableStateOf<GitCommit?>(null) }
    resetTarget?.let { commit ->
        AlertDialog(
            onDismissRequest = { resetTarget = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Reset to ${commit.shortHash}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GitResetMode.entries.forEach { mode ->
                        OutlinedButton(
                            onClick = {
                                resetTarget = null
                                if (mode == GitResetMode.HARD) {
                                    confirmHardReset = commit
                                } else {
                                    onRunGit("Reset (${mode.flag}) to ${commit.shortHash}") {
                                        gitService.reset(it, commit.hash, mode).toResult()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(mode.label) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { resetTarget = null }) { Text("Cancel") }
            }
        )
    }

    confirmHardReset?.let { commit ->
        AlertDialog(
            onDismissRequest = { confirmHardReset = null },
            modifier = Modifier.fillMaxWidth(0.8f),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Hard Reset to ${commit.shortHash}?") },
            text = { Text("This will permanently discard all uncommitted changes in the working tree and index.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmHardReset = null
                    onRunGit("Reset (--hard) to ${commit.shortHash}") {
                        gitService.reset(it, commit.hash, GitResetMode.HARD).toResult()
                    }
                }) { Text("Hard Reset", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmHardReset = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
internal fun GitStashTabContent(
    repoRoot: File,
    stashes: List<GitStash>,
    gitService: GitService,
    onShowDiff: (String, String) -> Unit,
    onRunGit: (String?, suspend (File) -> Result<String>) -> Unit
) {
    val scope = rememberCoroutineScope()
    var stashMessage by remember { mutableStateOf("") }
    var includeUntracked by remember { mutableStateOf(true) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "stash-composer") {
            Card {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = stashMessage,
                        onValueChange = { stashMessage = it },
                        label = { Text("Stash message (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = includeUntracked,
                                onCheckedChange = { includeUntracked = it }
                            )
                            Text("Include untracked (-u)", style = MaterialTheme.typography.bodySmall)
                        }
                        Button(onClick = {
                            val msg = stashMessage
                            val untracked = includeUntracked
                            onRunGit("Stashed changes") { dir ->
                                gitService.stashPush(dir, msg, untracked).toResult().also {
                                    if (it.isSuccess) stashMessage = ""
                                }
                            }
                        }) { Text("Stash Changes") }
                    }
                }
            }
        }

        items(stashes, key = { it.ref }) { stash ->
            var stashMenu by remember(stash.ref) { mutableStateOf(false) }
            var confirmDrop by remember(stash.ref) { mutableStateOf(false) }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${stash.ref}: ${stash.message}",
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = listOfNotNull(
                            stash.branch.ifBlank { null },
                            stash.relativeDate.ifBlank { null }
                        ).joinToString(" • ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            onRunGit("Popped ${stash.ref}") { gitService.stashPop(it, stash.ref).toResult() }
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Pop") }
                    Box {
                        IconButton(onClick = { stashMenu = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "Stash actions")
                        }
                        DropdownMenu(expanded = stashMenu, onDismissRequest = { stashMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Apply") },
                                onClick = {
                                    stashMenu = false
                                    onRunGit("Applied ${stash.ref}") { gitService.stashApply(it, stash.ref).toResult() }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("View Diff") },
                                onClick = {
                                    stashMenu = false
                                    scope.launch {
                                        val diff = gitService.getStashDiff(repoRoot, stash.ref)
                                        onShowDiff(stash.ref, diff.ifBlank { "Empty stash diff." })
                                    }
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Drop", color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    stashMenu = false
                                    confirmDrop = true
                                }
                            )
                        }
                    }
                }
            }
            if (confirmDrop) {
                AlertDialog(
                    onDismissRequest = { confirmDrop = false },
                    modifier = Modifier.fillMaxWidth(0.8f),
                    properties = DialogProperties(usePlatformDefaultWidth = false),
                    title = { Text("Drop ${stash.ref}?") },
                    text = { Text("This stash entry will be permanently deleted.") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmDrop = false
                            onRunGit("Dropped ${stash.ref}") { gitService.stashDrop(it, stash.ref).toResult() }
                        }) { Text("Drop", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDrop = false }) { Text("Cancel") }
                    }
                )
            }
        }
    }
}

@Composable
internal fun GitRemotesConfigTabContent(
    repoRoot: File,
    remotes: List<GitRemote>,
    userConfig: GitUserConfig,
    gitVersion: String,
    gitService: GitService,
    onRunGit: (String?, suspend (File) -> Result<String>) -> Unit
) {
    var remoteName by remember { mutableStateOf("origin") }
    var remoteUrl by remember { mutableStateOf("") }
    var userName by remember(userConfig) { mutableStateOf(userConfig.name) }
    var userEmail by remember(userConfig) { mutableStateOf(userConfig.email) }
    var defaultBranch by remember(userConfig) { mutableStateOf(userConfig.defaultBranch) }
    var globalScope by remember { mutableStateOf(false) }

    var tokenHost by remember { mutableStateOf("github.com") }
    var tokenUser by remember { mutableStateOf("") }
    var tokenSecret by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "remotes-card") {
            Card {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Remotes", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    remotes.forEach { remote ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(remote.name, fontWeight = FontWeight.Medium)
                                Text(
                                    text = remote.fetchUrl,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = {
                                onRunGit("Removed remote ${remote.name}") {
                                    gitService.removeRemote(it, remote.name).toResult()
                                }
                            }) { Text("Remove") }
                        }
                    }
                    OutlinedTextField(
                        value = remoteName,
                        onValueChange = { remoteName = it },
                        label = { Text("Remote name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        label = { Text("Remote URL") },
                        placeholder = { Text("https://github.com/user/repo.git") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = GitParsers.isSafeRef(remoteName.trim()) && remoteUrl.isNotBlank(),
                            onClick = {
                                val rName = remoteName.trim()
                                val rUrl = remoteUrl.trim()
                                onRunGit("Saved remote $rName") { dir ->
                                    val exists = remotes.any { it.name == rName }
                                    val res = if (exists) {
                                        gitService.setRemoteUrl(dir, rName, rUrl)
                                    } else {
                                        gitService.addRemote(dir, rName, rUrl)
                                    }
                                    res.toResult().also { if (it.isSuccess) remoteUrl = "" }
                                }
                            }
                        ) { Text("Add / Update Remote") }
                    }
                }
            }
        }

        item(key = "identity-card") {
            Card {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Git Identity", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Global", style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.width(6.dp))
                            Switch(checked = globalScope, onCheckedChange = { globalScope = it })
                        }
                    }
                    OutlinedTextField(
                        value = userName,
                        onValueChange = { userName = it },
                        label = { Text("user.name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = userEmail,
                        onValueChange = { userEmail = it },
                        label = { Text("user.email") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = defaultBranch,
                        onValueChange = { defaultBranch = it },
                        label = { Text("init.defaultBranch") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            onRunGit("Saved Git identity") {
                                gitService.setUserConfig(it, userName, userEmail, defaultBranch, globalScope).toResult()
                            }
                        }) { Text("Save Identity") }
                        OutlinedButton(onClick = {
                            onRunGit("Marked safe.directory") {
                                gitService.addSafeDirectory(it, repoRoot.absolutePath).toResult()
                            }
                        }) { Text("Add Safe Directory") }
                    }
                }
            }
        }

        item(key = "auth-card") {
            Card {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("HTTPS Personal Access Token", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = tokenHost,
                        onValueChange = { tokenHost = it },
                        label = { Text("Git host") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = tokenUser,
                        onValueChange = { tokenUser = it },
                        label = { Text("Username (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = tokenSecret,
                        onValueChange = { tokenSecret = it },
                        label = { Text("Personal access token") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = tokenSecret.isNotBlank() && tokenHost.isNotBlank(),
                        onClick = {
                            val t = tokenSecret
                            onRunGit("Saved token for $tokenHost") {
                                gitService.saveAuthToken(it, tokenHost, tokenUser, t, global = true)
                                    .toResult()
                                    .also { r -> if (r.isSuccess) tokenSecret = "" }
                            }
                        }
                    ) { Text("Save Token") }
                }
            }
        }

        item(key = "gitignore-card") {
            Card {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(".gitignore Quick Templates", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(onClick = {
                            onRunGit("Updated .gitignore (Gradle/Android)") {
                                gitService.appendGitignoreEntries(
                                    it,
                                    listOf(".gradle/", "build/", "*.iml", "local.properties", ".idea/", ".cxx/")
                                ).map { added -> "Added $added entries" }
                            }
                        }) { Text("+ Gradle/Android") }
                        FilledTonalButton(onClick = {
                            onRunGit("Updated .gitignore (Node/Web)") {
                                gitService.appendGitignoreEntries(
                                    it,
                                    listOf("node_modules/", "dist/", ".env", ".env.local")
                                ).map { added -> "Added $added entries" }
                            }
                        }) { Text("+ Node/Web") }
                        FilledTonalButton(onClick = {
                            onRunGit("Updated .gitignore (Python/Rust/C++)") {
                                gitService.appendGitignoreEntries(
                                    it,
                                    listOf(".venv/", "__pycache__/", "target/", "cmake-build-*/", ".DS_Store")
                                ).map { added -> "Added $added entries" }
                            }
                        }) { Text("+ Python/Rust/C++") }
                    }
                    if (gitVersion.isNotBlank()) {
                        Text(
                            text = gitVersion,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
