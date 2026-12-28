/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.project.CommandExecutionService
import org.cosmicide.project.CommandRequest
import org.cosmicide.project.CommandResult
import java.io.File

internal class GitService(
    private val commands: CommandExecutionService,
    private val settings: PluginSettings? = null
) {
    fun gitBinary(): String =
        settings?.getString(KEY_GIT_BINARY, "git")?.trim().orEmpty().ifBlank { "git" }

    fun isRepository(directory: File): Boolean {
        var current: File? = directory
        while (current != null) {
            if (File(current, ".git").exists()) return true
            current = current.parentFile
        }
        return false
    }

    fun resolveRepoRoot(directory: File): File? {
        var current: File? = directory
        while (current != null) {
            if (File(current, ".git").exists()) return current
            current = current.parentFile
        }
        return null
    }

    fun detectOperationState(repoRoot: File): GitOperationState {
        val gitDir = resolveGitDir(repoRoot) ?: return GitOperationState.NONE
        return when {
            File(gitDir, "rebase-merge").exists() || File(gitDir, "rebase-apply").exists() ->
                GitOperationState.REBASING
            File(gitDir, "MERGE_HEAD").exists() -> GitOperationState.MERGING
            File(gitDir, "CHERRY_PICK_HEAD").exists() -> GitOperationState.CHERRY_PICKING
            File(gitDir, "REVERT_HEAD").exists() -> GitOperationState.REVERTING
            else -> GitOperationState.NONE
        }
    }

    private fun resolveGitDir(repoRoot: File): File? {
        val dotGit = File(repoRoot, ".git")
        if (dotGit.isDirectory) return dotGit
        if (dotGit.isFile) {
            val pointer = runCatching { dotGit.readText() }.getOrNull()
                ?.lineSequence()
                ?.firstOrNull { it.startsWith("gitdir:") }
                ?.removePrefix("gitdir:")
                ?.trim()
                ?: return null
            val target = File(pointer)
            return if (target.isAbsolute) target else repoRoot.resolve(target)
        }
        return null
    }

    suspend fun isGitAvailable(workingDirectory: File): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            commands.isCommandAvailable(gitBinary(), workingDirectory) ||
                executeGit(workingDirectory, listOf("--version")).successful
        }.getOrDefault(false)
    }

    suspend fun getGitVersion(workingDirectory: File): String =
        executeGit(workingDirectory, listOf("--version")).output.trim()

    suspend fun initRepository(
        directory: File,
        initialBranch: String = settings?.getString(KEY_DEFAULT_BRANCH, "main")?.ifBlank { "main" } ?: "main"
    ): CommandResult {
        val branch = initialBranch.trim().takeIf { GitParsers.isSafeRef(it) } ?: "main"
        return executeGit(directory, listOf("init", "-b", branch))
    }

    suspend fun getStatus(workingDirectory: File): Result<GitStatus> = runCatching {
        val res = executeGit(
            workingDirectory,
            listOf("status", "--porcelain=v2", "--branch", "--untracked-files=all")
        )
        check(res.successful) { res.output.trim().ifBlank { "git status failed (${res.exitCode})" } }
        val opState = withContext(Dispatchers.IO) { detectOperationState(workingDirectory) }
        GitParsers.parsePorcelainV2Status(res.output, opState)
    }

    suspend fun getFileDiff(
        workingDirectory: File,
        relativePath: String,
        staged: Boolean = false
    ): String {
        val args = buildList {
            add("diff")
            add("--no-color")
            if (staged) add("--cached")
            add("--")
            add(relativePath)
        }
        val res = executeGit(workingDirectory, args)
        if (res.successful && res.output.isNotBlank()) return res.output
        if (!staged) {
            // Check untracked file preview
            val rootCanonical = workingDirectory.canonicalFile
            val target = rootCanonical.resolve(relativePath).canonicalFile
            val preview = withContext(Dispatchers.IO) {
                if (target.toPath().startsWith(rootCanonical.toPath()) && target.isFile && target.length() <= 256 * 1024) {
                    runCatching {
                        val lines = target.readLines()
                        buildString {
                            appendLine("--- /dev/null")
                            appendLine("+++ b/$relativePath")
                            appendLine("@@ -0,0 +1,${lines.size} @@")
                            lines.forEach { appendLine("+$it") }
                        }
                    }.getOrNull()
                } else null
            }
            if (!preview.isNullOrBlank()) return preview
        }
        return res.output
    }

    suspend fun getUnifiedDiffU0(workingDirectory: File, relativePath: String): String {
        val res = executeGit(
            workingDirectory,
            listOf("diff", "--no-color", "-U0", "HEAD", "--", relativePath)
        )
        if (res.successful) return res.output
        // Fallback when HEAD doesn't exist yet (initial commit)
        val fallback = executeGit(
            workingDirectory,
            listOf("diff", "--no-color", "-U0", "--", relativePath)
        )
        return if (fallback.successful) fallback.output else ""
    }

    suspend fun getOriginalContent(workingDirectory: File, relativePath: String): String? {
        if (relativePath.isBlank() || relativePath.startsWith("-")) return null
        val res = executeGit(workingDirectory, listOf("show", "HEAD:$relativePath"))
        return if (res.successful) res.output else null
    }

    suspend fun stageFiles(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        return executeGit(workingDirectory, listOf("add", "--") + paths)
    }

    suspend fun stageAll(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("add", "-A"))

    suspend fun unstageFiles(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        return executeGit(workingDirectory, listOf("reset", "HEAD", "--") + paths)
    }

    suspend fun unstageAll(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("reset", "HEAD"))

    suspend fun discardFiles(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        return executeGit(workingDirectory, listOf("checkout", "--") + paths)
    }

    suspend fun cleanUntracked(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        return executeGit(workingDirectory, listOf("clean", "-f", "--") + paths)
    }

    suspend fun acceptOurs(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        val res = executeGit(workingDirectory, listOf("checkout", "--ours", "--") + paths)
        return if (res.successful) stageFiles(workingDirectory, paths) else res
    }

    suspend fun acceptTheirs(workingDirectory: File, paths: List<String>): CommandResult {
        if (paths.isEmpty()) return CommandResult(0, "")
        val res = executeGit(workingDirectory, listOf("checkout", "--theirs", "--") + paths)
        return if (res.successful) stageFiles(workingDirectory, paths) else res
    }

    suspend fun abortMerge(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("merge", "--abort"))

    suspend fun abortRebase(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("rebase", "--abort"))

    suspend fun continueRebase(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("rebase", "--continue"))

    suspend fun abortCherryPick(workingDirectory: File): CommandResult =
        executeGit(workingDirectory, listOf("cherry-pick", "--abort"))

    suspend fun commit(
        workingDirectory: File,
        message: String,
        amend: Boolean = false,
        signOff: Boolean = false
    ): CommandResult {
        require(message.isNotBlank() || amend) { "Commit message cannot be blank" }
        val args = buildList {
            add("commit")
            if (amend) add("--amend")
            if (signOff) add("--signoff")
            if (message.isNotBlank()) {
                add("-m")
                add(message.trim())
            } else if (amend) {
                add("--no-edit")
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun fetch(
        workingDirectory: File,
        prune: Boolean = settings?.getBoolean(KEY_AUTO_PRUNE_FETCH, true) ?: true
    ): CommandResult {
        val args = buildList {
            add("fetch")
            add("--all")
            if (prune) add("--prune")
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun pull(
        workingDirectory: File,
        strategy: GitPullStrategy = GitPullStrategy.fromId(
            settings?.getString(KEY_PULL_STRATEGY, GitPullStrategy.MERGE.id).orEmpty()
        )
    ): CommandResult {
        val args = buildList {
            add("pull")
            when (strategy) {
                GitPullStrategy.REBASE -> add("--rebase")
                GitPullStrategy.FF_ONLY -> add("--ff-only")
                GitPullStrategy.MERGE -> Unit
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun push(
        workingDirectory: File,
        remote: String? = null,
        branch: String? = null,
        setUpstream: Boolean = false,
        forceWithLease: Boolean = false,
        tags: Boolean = false
    ): CommandResult {
        val args = buildList {
            add("push")
            if (setUpstream) add("-u")
            if (forceWithLease) add("--force-with-lease")
            if (tags) add("--tags")
            if (!remote.isNullOrBlank()) {
                require(GitParsers.isSafeRef(remote)) { "Invalid remote name" }
                add(remote.trim())
                if (!branch.isNullOrBlank()) {
                    require(GitParsers.isSafeRef(branch)) { "Invalid branch name" }
                    add(branch.trim())
                }
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun getBranches(workingDirectory: File): Result<List<GitBranch>> = runCatching {
        val format = "%(HEAD)%09%(refname:short)%09%(refname)%09%(objectname:short)%09%(upstream:short)%09%(upstream:track,nobracket)%09%(contents:subject)"
        val res = executeGit(
            workingDirectory,
            listOf("for-each-ref", "--sort=-HEAD", "--format=$format", "refs/heads", "refs/remotes")
        )
        check(res.successful) { res.output.trim().ifBlank { "git branch query failed" } }
        GitParsers.parseBranches(res.output)
    }

    suspend fun checkoutBranch(workingDirectory: File, ref: String): CommandResult {
        require(GitParsers.isSafeRef(ref)) { "Invalid branch/ref name" }
        return executeGit(workingDirectory, listOf("checkout", ref.trim()))
    }

    suspend fun checkoutRemoteBranch(
        workingDirectory: File,
        remoteBranch: String,
        localName: String = remoteBranch.substringAfter('/')
    ): CommandResult {
        require(GitParsers.isSafeRef(remoteBranch) && GitParsers.isSafeRef(localName)) {
            "Invalid branch name"
        }
        return executeGit(
            workingDirectory,
            listOf("checkout", "-b", localName.trim(), "--track", remoteBranch.trim())
        )
    }

    suspend fun createBranch(
        workingDirectory: File,
        branchName: String,
        checkout: Boolean = true,
        startPoint: String? = null
    ): CommandResult {
        require(GitParsers.isSafeRef(branchName)) { "Invalid branch name" }
        val args = buildList {
            if (checkout) {
                add("checkout")
                add("-b")
            } else {
                add("branch")
            }
            add(branchName.trim())
            if (!startPoint.isNullOrBlank()) {
                require(GitParsers.isSafeRef(startPoint)) { "Invalid start point" }
                add(startPoint.trim())
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun renameBranch(
        workingDirectory: File,
        oldName: String,
        newName: String
    ): CommandResult {
        require(GitParsers.isSafeRef(oldName) && GitParsers.isSafeRef(newName)) {
            "Invalid branch name"
        }
        return executeGit(workingDirectory, listOf("branch", "-m", oldName.trim(), newName.trim()))
    }

    suspend fun deleteBranch(
        workingDirectory: File,
        branchName: String,
        force: Boolean = false
    ): CommandResult {
        require(GitParsers.isSafeRef(branchName)) { "Invalid branch name" }
        return executeGit(
            workingDirectory,
            listOf("branch", if (force) "-D" else "-d", branchName.trim())
        )
    }

    suspend fun mergeBranch(workingDirectory: File, branchName: String): CommandResult {
        require(GitParsers.isSafeRef(branchName)) { "Invalid branch name" }
        return executeGit(workingDirectory, listOf("merge", branchName.trim()))
    }

    suspend fun rebaseBranch(workingDirectory: File, branchName: String): CommandResult {
        require(GitParsers.isSafeRef(branchName)) { "Invalid branch name" }
        return executeGit(workingDirectory, listOf("rebase", branchName.trim()))
    }

    suspend fun cherryPick(workingDirectory: File, commitHash: String): CommandResult {
        require(GitParsers.isSafeRef(commitHash)) { "Invalid commit hash" }
        return executeGit(workingDirectory, listOf("cherry-pick", commitHash.trim()))
    }

    suspend fun revertCommit(workingDirectory: File, commitHash: String): CommandResult {
        require(GitParsers.isSafeRef(commitHash)) { "Invalid commit hash" }
        return executeGit(workingDirectory, listOf("revert", "--no-edit", commitHash.trim()))
    }

    suspend fun reset(
        workingDirectory: File,
        ref: String,
        mode: GitResetMode
    ): CommandResult {
        require(GitParsers.isSafeRef(ref)) { "Invalid ref" }
        return executeGit(workingDirectory, listOf("reset", mode.flag, ref.trim()))
    }

    suspend fun getLog(
        workingDirectory: File,
        maxCount: Int = settings?.getInt(KEY_MAX_LOG_COUNT, 100)?.coerceIn(10, 500) ?: 100,
        query: String = "",
        relativePath: String? = null
    ): Result<List<GitCommit>> = runCatching {
        val format = "%H%x1f%h%x1f%an%x1f%ae%x1f%ar%x1f%s%x1f%D"
        val args = buildList {
            add("log")
            add("-n")
            add(maxCount.toString())
            add("--format=$format")
            if (query.isNotBlank()) {
                add("--grep=${query.trim()}")
                add("-i")
            }
            if (!relativePath.isNullOrBlank()) {
                add("--follow")
                add("--")
                add(relativePath)
            }
        }
        val res = executeGit(workingDirectory, args)
        if (!res.successful && res.output.contains("does not have any commits yet", ignoreCase = true)) {
            return@runCatching emptyList()
        }
        check(res.successful) { res.output.trim().ifBlank { "git log failed" } }
        GitParsers.parseLog(res.output)
    }

    suspend fun getCommitFiles(workingDirectory: File, hash: String): List<GitCommitFile> {
        require(GitParsers.isSafeRef(hash)) { "Invalid commit hash" }
        val res = executeGit(
            workingDirectory,
            listOf("show", "--pretty=format:", "--name-status", hash.trim())
        )
        return if (res.successful) GitParsers.parseCommitFiles(res.output) else emptyList()
    }

    suspend fun getCommitDiff(workingDirectory: File, hash: String): String {
        require(GitParsers.isSafeRef(hash)) { "Invalid commit hash" }
        val res = executeGit(
            workingDirectory,
            listOf("show", "--no-color", "--stat", "--patch", hash.trim())
        )
        return res.output
    }

    suspend fun getStashes(workingDirectory: File): Result<List<GitStash>> = runCatching {
        val res = executeGit(
            workingDirectory,
            listOf("stash", "list", "--format=%gd%x1f%cr%x1f%gs")
        )
        check(res.successful) { res.output.trim().ifBlank { "git stash list failed" } }
        GitParsers.parseStashes(res.output)
    }

    suspend fun stashPush(
        workingDirectory: File,
        message: String = "",
        includeUntracked: Boolean = true
    ): CommandResult {
        val args = buildList {
            add("stash")
            add("push")
            if (includeUntracked) add("-u")
            if (message.isNotBlank()) {
                add("-m")
                add(message.trim())
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun stashApply(workingDirectory: File, ref: String): CommandResult =
        executeGit(workingDirectory, listOf("stash", "apply", ref))

    suspend fun stashPop(workingDirectory: File, ref: String): CommandResult =
        executeGit(workingDirectory, listOf("stash", "pop", ref))

    suspend fun stashDrop(workingDirectory: File, ref: String): CommandResult =
        executeGit(workingDirectory, listOf("stash", "drop", ref))

    suspend fun getStashDiff(workingDirectory: File, ref: String): String =
        executeGit(workingDirectory, listOf("stash", "show", "-p", "--no-color", ref)).output

    suspend fun getTags(workingDirectory: File): Result<List<GitTag>> = runCatching {
        val format = "%(refname:short)%09%(objecttype)%09%(objectname:short)%09%(subject)%09%(creatordate:relative)"
        val res = executeGit(
            workingDirectory,
            listOf(
                "tag",
                "-l",
                "--sort=-creatordate",
                "--format=${format.replace("%09", "%x1f")}"
            )
        )
        check(res.successful) { res.output.trim().ifBlank { "git tag failed" } }
        GitParsers.parseTags(res.output)
    }

    suspend fun createTag(
        workingDirectory: File,
        name: String,
        message: String = "",
        target: String = ""
    ): CommandResult {
        require(GitParsers.isSafeRef(name)) { "Invalid tag name" }
        val args = buildList {
            add("tag")
            if (message.isNotBlank()) {
                add("-a")
                add(name.trim())
                add("-m")
                add(message.trim())
            } else {
                add(name.trim())
            }
            if (target.isNotBlank()) {
                require(GitParsers.isSafeRef(target)) { "Invalid target ref" }
                add(target.trim())
            }
        }
        return executeGit(workingDirectory, args)
    }

    suspend fun deleteTag(workingDirectory: File, name: String): CommandResult {
        require(GitParsers.isSafeRef(name)) { "Invalid tag name" }
        return executeGit(workingDirectory, listOf("tag", "-d", name.trim()))
    }

    suspend fun getRemotes(workingDirectory: File): Result<List<GitRemote>> = runCatching {
        val res = executeGit(workingDirectory, listOf("remote", "-v"))
        check(res.successful) { res.output.trim().ifBlank { "git remote failed" } }
        GitParsers.parseRemotes(res.output)
    }

    suspend fun addRemote(workingDirectory: File, name: String, url: String): CommandResult {
        require(GitParsers.isSafeRef(name)) { "Invalid remote name" }
        require(url.isNotBlank() && !url.trim().startsWith('-')) { "Invalid remote URL" }
        return executeGit(workingDirectory, listOf("remote", "add", name.trim(), url.trim()))
    }

    suspend fun setRemoteUrl(workingDirectory: File, name: String, url: String): CommandResult {
        require(GitParsers.isSafeRef(name)) { "Invalid remote name" }
        require(url.isNotBlank() && !url.trim().startsWith('-')) { "Invalid remote URL" }
        return executeGit(workingDirectory, listOf("remote", "set-url", name.trim(), url.trim()))
    }

    suspend fun removeRemote(workingDirectory: File, name: String): CommandResult {
        require(GitParsers.isSafeRef(name)) { "Invalid remote name" }
        return executeGit(workingDirectory, listOf("remote", "remove", name.trim()))
    }

    suspend fun getBlame(workingDirectory: File, relativePath: String): Result<List<GitBlameLine>> =
        runCatching {
            val res = executeGit(
                workingDirectory,
                listOf("blame", "--line-porcelain", "--", relativePath)
            )
            check(res.successful) { res.output.trim().ifBlank { "git blame failed" } }
            GitParsers.parseBlamePorcelain(res.output)
        }

    suspend fun getUserConfig(workingDirectory: File, global: Boolean = false): GitUserConfig {
        val flag = if (global) listOf("--global") else emptyList()
        val nameResult = executeGit(workingDirectory, listOf("config") + flag + listOf("user.name"))
        val emailResult = executeGit(workingDirectory, listOf("config") + flag + listOf("user.email"))
        val branchResult =
            executeGit(workingDirectory, listOf("config") + flag + listOf("init.defaultBranch"))
        return GitUserConfig(
            name = if (nameResult.successful) nameResult.output.trim() else "",
            email = if (emailResult.successful) emailResult.output.trim() else "",
            defaultBranch = if (branchResult.successful) branchResult.output.trim() else "main"
        )
    }

    suspend fun setUserConfig(
        workingDirectory: File,
        name: String,
        email: String,
        defaultBranch: String = "",
        global: Boolean = false
    ): CommandResult {
        val flag = if (global) listOf("--global") else emptyList()
        if (name.isNotBlank()) {
            val res = executeGit(
                workingDirectory,
                listOf("config") + flag + listOf("user.name", name.trim())
            )
            if (!res.successful) return res
        }
        if (email.isNotBlank()) {
            val res = executeGit(
                workingDirectory,
                listOf("config") + flag + listOf("user.email", email.trim())
            )
            if (!res.successful) return res
        }
        if (defaultBranch.isNotBlank() && GitParsers.isSafeRef(defaultBranch)) {
            val res = executeGit(
                workingDirectory,
                listOf("config") + flag + listOf("init.defaultBranch", defaultBranch.trim())
            )
            if (!res.successful) return res
        }
        return CommandResult(0, "Configuration updated")
    }

    suspend fun addSafeDirectory(workingDirectory: File, directoryPath: String): CommandResult {
        return executeGit(
            workingDirectory,
            listOf("config", "--global", "--add", "safe.directory", directoryPath)
        )
    }

    suspend fun saveAuthToken(
        workingDirectory: File,
        host: String = "github.com",
        username: String = "",
        token: String,
        global: Boolean = true
    ): CommandResult {
        require(token.isNotBlank()) { "Token cannot be empty" }
        val cleanHost = host.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .substringBefore('/')
        require(cleanHost.isNotBlank() && !cleanHost.contains('@') && !cleanHost.contains(' ')) {
            "Invalid git host: $host"
        }
        val cleanUser = java.net.URLEncoder.encode(username.trim().ifBlank { "x-access-token" }, "UTF-8")
        val cleanToken = java.net.URLEncoder.encode(token.trim(), "UTF-8")
        val flag = if (global) listOf("--global") else emptyList()
        val homeDir = System.getenv("HOME")?.let(::File) ?: workingDirectory
        val credDir = File(homeDir, ".config/cosmicide").apply { mkdirs() }
        val credFile = File(credDir, "git-credentials")
        val newEntry = "https://$cleanUser:$cleanToken@$cleanHost"
        withContext(Dispatchers.IO) {
            val existing = if (credFile.isFile) {
                credFile.readLines().filterNot { it.endsWith("@$cleanHost") || it.contains("@$cleanHost/") }
            } else {
                emptyList()
            }
            credFile.writeText((existing + newEntry).joinToString("\n", postfix = "\n"))
            credFile.setReadable(false, false)
            credFile.setWritable(false, false)
            credFile.setReadable(true, true)
            credFile.setWritable(true, true)
        }
        return executeGit(
            workingDirectory,
            listOf("config") + flag + listOf("credential.helper", "store --file=${credFile.absolutePath}")
        )
    }

    suspend fun appendGitignoreEntries(
        workingDirectory: File,
        entries: List<String>
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val gitignore = File(workingDirectory, ".gitignore")
            val existing = if (gitignore.isFile) {
                gitignore.readLines().map { it.trim() }.toSet()
            } else {
                emptySet()
            }
            val toAdd = entries.map { it.trim() }.filter { it.isNotEmpty() && it !in existing }
            if (toAdd.isNotEmpty()) {
                val prefix = if (gitignore.isFile && gitignore.length() > 0 &&
                    !gitignore.readText().endsWith("\n")
                ) "\n" else ""
                gitignore.appendText(prefix + toAdd.joinToString("\n") + "\n")
            }
            toAdd.size
        }
    }

    private suspend fun executeGit(
        workingDirectory: File,
        arguments: List<String>,
        onOutput: (String) -> Unit = {}
    ): CommandResult = withContext(Dispatchers.IO) {
        commands.execute(
            CommandRequest(
                command = gitBinary(),
                arguments = arguments,
                workingDirectory = workingDirectory,
                environment = mapOf(
                    "GIT_TERMINAL_PROMPT" to "0",
                    "LC_ALL" to "C"
                )
            ),
            onOutput = onOutput
        )
    }

    companion object {
        const val KEY_GIT_BINARY = "gitBinaryPath"
        const val KEY_DEFAULT_BRANCH = "defaultBranch"
        const val KEY_PULL_STRATEGY = "pullStrategy"
        const val KEY_AUTO_PRUNE_FETCH = "autoPruneOnFetch"
        const val KEY_DEFAULT_SIGN_OFF = "defaultSignOff"
        const val KEY_MAX_LOG_COUNT = "maxLogCount"
        const val KEY_AUTO_REFRESH_ON_SAVE = "autoRefreshOnSave"
        const val KEY_SHOW_STATUS_BAR = "showStatusBar"
        const val KEY_SHOW_GUTTER_DIFFS = "showGutterDiffs"
    }
}
