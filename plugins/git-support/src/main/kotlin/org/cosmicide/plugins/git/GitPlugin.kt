/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import androidx.compose.runtime.Composable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.cosmicide.command.IdeCommand
import org.cosmicide.command.registerCommands
import org.cosmicide.editor.EditorAction
import org.cosmicide.editor.EditorActionPlacement
import org.cosmicide.editor.EditorActionProvider
import org.cosmicide.editor.EditorExtensionPoints
import org.cosmicide.plugin.api.CosmicPlugin
import org.cosmicide.plugin.api.PluginContext
import org.cosmicide.plugin.api.PluginSetupAction
import org.cosmicide.plugin.api.events
import org.cosmicide.plugin.api.launch
import org.cosmicide.plugin.api.observe
import org.cosmicide.plugin.api.register
import org.cosmicide.plugin.api.settings
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.IdeServices
import org.cosmicide.project.Language
import org.cosmicide.project.OperationMessageKind
import org.cosmicide.project.OperationReporter
import org.cosmicide.project.OperationUpdate
import org.cosmicide.project.PluginFormField
import org.cosmicide.project.PluginFormFieldType
import org.cosmicide.project.Project
import org.cosmicide.project.ProjectCreationProvider
import org.cosmicide.project.ProjectCreationRequest
import org.cosmicide.project.ProjectCreationResult
import org.cosmicide.project.ProjectExtensionPoints
import org.cosmicide.ui.NotificationSeverity
import org.cosmicide.ui.PluginScreenProvider
import org.cosmicide.ui.PluginSettingSpec
import org.cosmicide.ui.StatusBarAlignment
import org.cosmicide.ui.StatusBarItem
import org.cosmicide.ui.StatusBarTone
import org.cosmicide.ui.UiExtensionPoints
import org.cosmicide.ui.registerSettingsSchema
import org.cosmicide.ui.registerStatusBarItem
import org.cosmicide.vcs.VcsExtensionPoints
import org.cosmicide.workspace.WorkspaceEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class GitPlugin : CosmicPlugin {
    override val setupActions = listOf(
        PluginSetupAction(
            id = "org.cosmicide.plugins.git.installGit",
            label = "Install Git & OpenSSH",
            command = "pacman -Sy --needed --noconfirm git openssh"
        )
    )

    private var vcsProviderRef: GitVcsProvider? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun activate(context: PluginContext) {
        val commands = context.services.require(IdeServices.COMMAND_EXECUTION)
        val workspace = context.services.get(IdeServices.WORKSPACE)
        val userInteraction = context.services.get(IdeServices.USER_INTERACTION)
        val gitService = GitService(commands, context.settings)
        val vcsProvider = GitVcsProvider(gitService, context.settings)
        vcsProviderRef = vcsProvider

        context.register(VcsExtensionPoints.VCS_PROVIDER, vcsProvider, priority = 360)

        context.register(
            UiExtensionPoints.PLUGIN_SCREEN,
            GitPluginScreenProvider(gitService, vcsProvider, context),
            priority = 360
        )

        context.register(
            EditorExtensionPoints.EDITOR_ACTION_PROVIDER,
            GitEditorActionProvider(),
            priority = 360
        )

        context.register(
            ProjectExtensionPoints.CREATION_PROVIDER,
            GitCloneProjectProvider(commands, gitService),
            priority = 360
        )

        context.registerStatusBarItem(
            id = "org.cosmicide.plugins.git.statusBar",
            displayName = "Git Branch Status",
            priority = 360
        ) { statusContext ->
            context.settings.observeBoolean(GitService.KEY_SHOW_STATUS_BAR, true)
                .flatMapLatest { enabled ->
                    if (!enabled || !vcsProvider.supports(statusContext.project.root)) {
                        flowOf(null)
                    } else {
                        vcsProvider.observeStatus(statusContext.project.root).map { status ->
                            status?.let {
                                val suffix = buildString {
                                    if (it.changedCount > 0) append(" *${it.changedCount}")
                                    if (it.ahead > 0) append(" ↑${it.ahead}")
                                    if (it.behind > 0) append(" ↓${it.behind}")
                                }
                                StatusBarItem(
                                    id = "git.branch",
                                    text = "${it.branch}$suffix",
                                    tooltip = "Git branch ${it.branch} (${it.changedCount} changed)",
                                    alignment = StatusBarAlignment.START,
                                    priority = 220,
                                    tone = if (it.isClean) StatusBarTone.NEUTRAL else StatusBarTone.ACCENT,
                                    onClick = {
                                        statusContext.navigateToPluginScreen(
                                            SCREEN_ID,
                                            mapOf("project_path" to statusContext.project.root.absolutePath)
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
        }

        context.registerCommands(
            id = "org.cosmicide.plugins.git.commands",
            displayName = "Git Commands",
            description = "Full Git operations from the Command Palette",
            priority = 360
        ) { cmdContext ->
            val project = cmdContext.project
            val repoRoot = project?.let { gitService.resolveRepoRoot(it.root) }
            val isRepo = repoRoot != null
            val activeFile = cmdContext.activeFile
            buildList {
                if (project != null) {
                    add(
                        IdeCommand(
                            id = "git.open",
                            title = "Git: Open Source Control",
                            category = "Git",
                            description = "Open Git changes, branches, history, stash, and remotes"
                        ) { ctx ->
                            ctx.navigateToPluginScreen(
                                SCREEN_ID,
                                mapOf("project_path" to project.root.absolutePath)
                            )
                        }
                    )
                    if (!isRepo) {
                        add(
                            IdeCommand(
                                id = "git.init",
                                title = "Git: Initialize Repository",
                                category = "Git",
                                description = "Initialize a new Git repository in ${project.name}"
                            ) {
                                val res = gitService.initRepository(project.root)
                                vcsProvider.refreshStatus(project.root)
                                userInteraction?.notify(
                                    if (res.successful) "Initialized Git repository" else "Init failed: ${res.output.trim()}",
                                    if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                                )
                            }
                        )
                    }
                }
                if (repoRoot != null) {
                    add(
                        IdeCommand(
                            id = "git.refresh",
                            title = "Git: Refresh Status",
                            category = "Git",
                            description = "Refresh working tree status and branch state"
                        ) {
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify("Git status refreshed", NotificationSeverity.INFO)
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.stageAll",
                            title = "Git: Stage All Changes",
                            category = "Git",
                            description = "Stage all modified, added, deleted, and untracked files"
                        ) {
                            val res = gitService.stageAll(repoRoot)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify(
                                if (res.successful) "Staged all changes" else "Stage all failed",
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.unstageAll",
                            title = "Git: Unstage All Changes",
                            category = "Git",
                            description = "Unstage all staged changes"
                        ) {
                            val res = gitService.unstageAll(repoRoot)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify(
                                if (res.successful) "Unstaged all changes" else "Unstage all failed",
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.commit",
                            title = "Git: Commit Staged Changes",
                            category = "Git",
                            description = "Prompt for a commit message and commit staged changes"
                        ) {
                            val msg = userInteraction?.promptInput(
                                title = "Commit Message",
                                message = "Enter a commit message for staged changes",
                                placeholder = "feat: describe your change",
                                confirmLabel = "Commit"
                            ) ?: return@IdeCommand
                            if (msg.isBlank()) return@IdeCommand
                            val signOff = context.settings.getBoolean(GitService.KEY_DEFAULT_SIGN_OFF, false)
                            val res = gitService.commit(repoRoot, msg, signOff = signOff)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction.notify(
                                if (res.successful) "Committed changes" else res.output.trim().ifBlank { "Commit failed" },
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.fetch",
                            title = "Git: Fetch All",
                            category = "Git",
                            description = "Fetch updates from all remotes"
                        ) {
                            val res = gitService.fetch(repoRoot)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify(
                                if (res.successful) "Git fetch completed" else res.output.trim().ifBlank { "Git fetch failed" },
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.pull",
                            title = "Git: Pull",
                            category = "Git",
                            description = "Pull latest changes using configured pull strategy"
                        ) {
                            val res = gitService.pull(repoRoot)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify(
                                if (res.successful) "Git pull completed" else res.output.trim().ifBlank { "Git pull failed" },
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.push",
                            title = "Git: Push",
                            category = "Git",
                            description = "Push commits to the remote branch"
                        ) {
                            val res = gitService.push(repoRoot)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction?.notify(
                                if (res.successful) "Git push completed" else res.output.trim().ifBlank { "Git push failed" },
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.createBranch",
                            title = "Git: Create & Checkout Branch",
                            category = "Git",
                            description = "Create a new branch and switch to it"
                        ) {
                            val name = userInteraction?.promptInput(
                                title = "New Branch",
                                placeholder = "feature/my-branch",
                                confirmLabel = "Create"
                            ) { candidate ->
                                if (!GitParsers.isSafeRef(candidate.trim())) "Invalid branch name" else null
                            } ?: return@IdeCommand
                            val res = gitService.createBranch(repoRoot, name, checkout = true)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction.notify(
                                if (res.successful) "Switched to new branch '$name'" else res.output.trim(),
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    add(
                        IdeCommand(
                            id = "git.stashPush",
                            title = "Git: Stash Changes",
                            category = "Git",
                            description = "Stash current working tree changes"
                        ) {
                            val msg = userInteraction?.promptInput(
                                title = "Stash Changes",
                                message = "Optional stash description",
                                placeholder = "WIP: ...",
                                confirmLabel = "Stash"
                            ) ?: return@IdeCommand
                            val res = gitService.stashPush(repoRoot, msg)
                            vcsProvider.refreshStatus(repoRoot)
                            userInteraction.notify(
                                if (res.successful) "Changes stashed" else res.output.trim(),
                                if (res.successful) NotificationSeverity.SUCCESS else NotificationSeverity.ERROR
                            )
                        }
                    )
                    if (activeFile != null) {
                        add(
                            IdeCommand(
                                id = "git.blameFile",
                                title = "Git: Blame Active File",
                                category = "Git",
                                description = "Open Git History & Blame for ${activeFile.name}"
                            ) { ctx ->
                                ctx.navigateToPluginScreen(
                                    SCREEN_ID,
                                    mapOf(
                                        "project_path" to repoRoot.absolutePath,
                                        "tab" to "history",
                                        "file_path" to activeFile.absolutePath
                                    )
                                )
                            }
                        )
                    }
                    add(
                        IdeCommand(
                            id = "git.openTerminal",
                            title = "Git: Open Git Terminal",
                            category = "Git",
                            description = "Open an interactive terminal in the repository root"
                        ) {
                            context.services.get(IdeServices.TERMINAL)
                                ?.openTerminal("Git Shell", repoRoot)
                        }
                    )
                }
                val activeProject = project ?: workspace?.activeProject?.value
                if (activeProject == null) {
                    add(
                        IdeCommand(
                            id = "git.install",
                            title = "Git: Install Git & OpenSSH",
                            category = "Git",
                            description = "Install git and openssh via pacman"
                        ) {
                            context.services.get(IdeServices.TERMINAL)?.openTerminal(
                                "Install Git",
                                File("/"),
                                "sh",
                                listOf("-c", "pacman -Sy --needed --noconfirm git openssh")
                            )
                        }
                    )
                }
            }
        }

        context.registerSettingsSchema(
            id = "org.cosmicide.plugins.git.settings",
            label = "Git Source Control",
            description = "Configure Git binary, pull strategy, commit defaults, and UI integration",
            priority = 360
        ) {
            section("General") {
                add(
                    PluginSettingSpec.Text(
                        key = GitService.KEY_GIT_BINARY,
                        title = "Git executable",
                        summary = "Path or command name for git",
                        defaultValue = "git",
                        placeholder = "git"
                    )
                )
                add(
                    PluginSettingSpec.Text(
                        key = GitService.KEY_DEFAULT_BRANCH,
                        title = "Default branch on git init",
                        summary = "Branch name created when initializing new repositories",
                        defaultValue = "main",
                        placeholder = "main"
                    )
                )
            }
            section("Sync & Commits") {
                add(
                    PluginSettingSpec.Choice(
                        key = GitService.KEY_PULL_STRATEGY,
                        title = "Pull strategy",
                        summary = "How git pull integrates upstream commits",
                        defaultValue = GitPullStrategy.MERGE.id,
                        options = GitPullStrategy.entries.map {
                            PluginSettingSpec.ChoiceOption(it.id, it.label)
                        }
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = GitService.KEY_AUTO_PRUNE_FETCH,
                        title = "Prune deleted remote branches on fetch",
                        summary = "Pass --prune when running git fetch --all",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = GitService.KEY_DEFAULT_SIGN_OFF,
                        title = "Sign off commits by default",
                        summary = "Add Signed-off-by trailer (--signoff) in Commit composer",
                        defaultValue = false
                    )
                )
                add(
                    PluginSettingSpec.IntSlider(
                        key = GitService.KEY_MAX_LOG_COUNT,
                        title = "Commit history limit",
                        summary = "Maximum commits loaded in the History tab",
                        defaultValue = 100,
                        minValue = 25,
                        maxValue = 500,
                        step = 25,
                        unitSuffix = " commits"
                    )
                )
            }
            section("Editor & UI Integration") {
                add(
                    PluginSettingSpec.Toggle(
                        key = GitService.KEY_AUTO_REFRESH_ON_SAVE,
                        title = "Auto-refresh status on file save",
                        summary = "Automatically refresh Git status when documents or files change",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = GitService.KEY_SHOW_STATUS_BAR,
                        title = "Show branch in status bar",
                        summary = "Display active branch, dirty count, and ahead/behind pills",
                        defaultValue = true
                    )
                )
                add(
                    PluginSettingSpec.Toggle(
                        key = GitService.KEY_SHOW_GUTTER_DIFFS,
                        title = "Show gutter diff indicators",
                        summary = "Highlight added, modified, and deleted lines in the editor gutter",
                        defaultValue = true
                    )
                )
            }
        }

        // Debounced auto-refresh on workspace file events
        val refreshJobs = ConcurrentHashMap<String, Job>()
        context.launch {
            context.events.observe<WorkspaceEvent>().collect { event ->
                if (!context.settings.getBoolean(GitService.KEY_AUTO_REFRESH_ON_SAVE, true)) {
                    return@collect
                }
                val shouldRefresh = when (event) {
                    is WorkspaceEvent.ProjectOpened,
                    is WorkspaceEvent.DocumentSaved,
                    is WorkspaceEvent.FileCreated,
                    is WorkspaceEvent.FileDeleted,
                    is WorkspaceEvent.FileRenamed -> true
                    else -> false
                }
                if (!shouldRefresh) return@collect
                val root = event.project.root
                if (!vcsProvider.supports(root)) return@collect
                val key = root.absolutePath
                refreshJobs.remove(key)?.cancel()
                refreshJobs[key] = context.launch {
                    delay(250)
                    vcsProvider.refreshStatus(root)
                }
            }
        }
    }

    override fun deactivate() {
        vcsProviderRef?.clear()
        vcsProviderRef = null
    }

    companion object {
        const val SCREEN_ID = "git-support"
    }
}

private class GitPluginScreenProvider(
    private val gitService: GitService,
    private val vcsProvider: GitVcsProvider,
    private val context: PluginContext
) : PluginScreenProvider {
    override val id = "org.cosmicide.plugins.git.screen"
    override val screenId = GitPlugin.SCREEN_ID
    override val title = "Git Source Control"
    override val displayName = "Git Source Control"
    override val description = "Full-screen Git repository manager"

    @Composable
    override fun Content(args: Map<String, String>) {
        GitScreenContent(
            gitService = gitService,
            vcsProvider = vcsProvider,
            pluginContext = context,
            args = args
        )
    }

    @Composable
    override fun Content() {
        Content(emptyMap())
    }
}

private class GitEditorActionProvider : EditorActionProvider {
    override val id = "org.cosmicide.plugins.git.editorAction"
    override val displayName = "Git"
    override val description = "Open Git Source Control or Blame from the editor"

    override fun actions(project: Project, file: File?): List<EditorAction> {
        return buildList {
            add(
                EditorAction(
                    id = "git.open",
                    label = "Open Git",
                    description = "Open Git Source Control for ${project.name}",
                    placement = EditorActionPlacement.OVERFLOW,
                    group = "VCS"
                ) { ctx ->
                    ctx.navigateToPluginScreen(
                        GitPlugin.SCREEN_ID,
                        buildMap {
                            put("project_path", ctx.project.root.absolutePath)
                            if (ctx.file != null) put("file_path", ctx.file!!.absolutePath)
                        }
                    )
                }
            )
            if (file != null) {
                add(
                    EditorAction(
                        id = "git.blame",
                        label = "Git Blame",
                        description = "Inspect line-by-line Git blame for ${file.name}",
                        placement = EditorActionPlacement.OVERFLOW,
                        group = "VCS"
                    ) { ctx ->
                        ctx.navigateToPluginScreen(
                            GitPlugin.SCREEN_ID,
                            mapOf(
                                "project_path" to ctx.project.root.absolutePath,
                                "tab" to "history",
                                "file_path" to (ctx.file ?: file).absolutePath
                            )
                        )
                    }
                )
            }
        }
    }
}

private class GitCloneProjectProvider(
    private val commands: CommandExecutionService,
    private val gitService: GitService
) : ProjectCreationProvider {
    override val id = "org.cosmicide.plugins.git.clone"
    override val displayName = "Clone Git Repository"
    override val description = "Clone a remote Git repository into your Cosmic projects folder."
    override val actionLabel = "Clone"
    override val fields = listOf(
        PluginFormField(
            id = FIELD_URL,
            label = "Repository URL",
            placeholder = "https://github.com/owner/repository.git",
            required = true
        ),
        PluginFormField(
            id = FIELD_DIRECTORY,
            label = "Project directory",
            description = "Leave blank to use the repository name.",
            placeholder = "repository"
        ),
        PluginFormField(
            id = FIELD_BRANCH,
            label = "Branch or tag",
            description = "Leave blank to use the remote default branch."
        ),
        PluginFormField(
            id = FIELD_SHALLOW,
            label = "Shallow clone (latest revision only)",
            type = PluginFormFieldType.BOOLEAN,
            defaultValue = "false"
        )
    )

    override suspend fun create(
        request: ProjectCreationRequest,
        reporter: OperationReporter
    ): ProjectCreationResult {
        val repositoryUrl = request.values[FIELD_URL].orEmpty().trim()
        require(repositoryUrl.isNotEmpty()) { "Repository URL is required" }
        require(!repositoryUrl.startsWith("-")) { "Repository URL cannot start with '-'" }

        val requestedDirectory = request.values[FIELD_DIRECTORY].orEmpty().trim()
        val directoryName = requestedDirectory.ifEmpty { GitParsers.repositoryName(repositoryUrl) }
        require(PROJECT_DIRECTORY_REGEX.matches(directoryName)) {
            "Directory name must start with a letter or number and use only letters, numbers, '.', '_' or '-'"
        }

        val projectsDirectory = request.projectsDirectory.canonicalFile
        val destination = projectsDirectory.resolve(directoryName).canonicalFile
        require(destination.parentFile == projectsDirectory) { "Invalid project directory" }
        require(!destination.exists()) { "A project named '$directoryName' already exists" }

        val branch = request.values[FIELD_BRANCH].orEmpty().trim()
        require(branch.isEmpty() || GitParsers.isSafeRef(branch)) { "Invalid branch or tag name" }

        val arguments = buildList {
            add("clone")
            add("--progress")
            if (request.values[FIELD_SHALLOW].toBoolean()) {
                add("--depth")
                add("1")
            }
            if (branch.isNotEmpty()) {
                add("--branch")
                add(branch)
            }
            add(repositoryUrl)
            add(directoryName)
        }

        reporter.report(OperationUpdate("Cloning $repositoryUrl…"))
        try {
            val result = commands.execute(
                CommandRequest(
                    command = gitService.gitBinary(),
                    arguments = arguments,
                    workingDirectory = projectsDirectory,
                    environment = mapOf("GIT_TERMINAL_PROMPT" to "0")
                )
            ) { chunk ->
                reporter.report(
                    OperationUpdate(
                        message = chunk,
                        progress = GitParsers.gitProgress(chunk),
                        kind = OperationMessageKind.OUTPUT
                    )
                )
            }
            check(result.successful) {
                result.output.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
                    ?: "Git clone exited with code ${result.exitCode}"
            }
        } catch (error: Throwable) {
            if (destination.exists()) destination.deleteRecursively()
            throw error
        }

        val project = Project(destination, Language.Empty)
        return ProjectCreationResult(project, "Cloned ${project.name}")
    }

    private companion object {
        const val FIELD_URL = "url"
        const val FIELD_DIRECTORY = "directory"
        const val FIELD_BRANCH = "branch"
        const val FIELD_SHALLOW = "shallow"
        val PROJECT_DIRECTORY_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    }
}
