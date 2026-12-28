/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

import org.cosmicide.vcs.VcsFileChangeKind
import org.cosmicide.vcs.VcsFileStatusEntry
import org.cosmicide.vcs.VcsHunkKind
import org.cosmicide.vcs.VcsLineHunk
import org.cosmicide.vcs.VcsRepositoryStatus

internal object GitParsers {
    private val SAFE_REF_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._/-]*")
    private val PROGRESS_REGEX = Regex("(\\d{1,3})%")
    private val HUNK_U0_REGEX = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

    fun isSafeRef(ref: String): Boolean {
        return ref.isNotBlank() &&
            !ref.startsWith('-') &&
            !ref.endsWith('.') &&
            !ref.endsWith('/') &&
            !ref.contains("..") &&
            !ref.contains("@{") &&
            SAFE_REF_REGEX.matches(ref)
    }

    fun repositoryName(url: String): String {
        val path = url.trimEnd('/').substringAfterLast('/').substringAfterLast(':')
        return path.removeSuffix(".git").ifBlank { "repository" }
    }

    fun gitProgress(chunk: String): Float? {
        return PROGRESS_REGEX.findAll(chunk)
            .lastOrNull()
            ?.groupValues
            ?.get(1)
            ?.toFloatOrNull()
            ?.div(100f)
            ?.coerceIn(0f, 1f)
    }

    fun parsePorcelainV2Status(
        output: String,
        operationState: GitOperationState = GitOperationState.NONE
    ): GitStatus {
        var branch = ""
        var headOid = ""
        var tracking: String? = null
        var ahead = 0
        var behind = 0

        val staged = mutableListOf<GitFileStatus>()
        val unstaged = mutableListOf<GitFileStatus>()
        val untracked = mutableListOf<GitFileStatus>()
        val conflicted = mutableListOf<GitFileStatus>()

        for (rawLine in output.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            when {
                line.startsWith("# branch.oid ") -> {
                    headOid = line.removePrefix("# branch.oid ").trim()
                }
                line.startsWith("# branch.head ") -> {
                    branch = line.removePrefix("# branch.head ").trim()
                }
                line.startsWith("# branch.upstream ") -> {
                    tracking = line.removePrefix("# branch.upstream ").trim().ifBlank { null }
                }
                line.startsWith("# branch.ab ") -> {
                    val parts = line.removePrefix("# branch.ab ").trim().split(' ')
                    for (part in parts) {
                        when {
                            part.startsWith("+") -> ahead = part.drop(1).toIntOrNull() ?: 0
                            part.startsWith("-") -> behind = part.drop(1).toIntOrNull() ?: 0
                        }
                    }
                }
                line.startsWith("1 ") -> {
                    val tokens = line.split(' ', limit = 9)
                    if (tokens.size >= 9) {
                        val xy = tokens[1]
                        val path = tokens[8]
                        val x = xy.getOrElse(0) { '.' }
                        val y = xy.getOrElse(1) { '.' }
                        addPorcelainEntry(path, null, x, y, staged, unstaged)
                    }
                }
                line.startsWith("2 ") -> {
                    val tokens = line.split(' ', limit = 10)
                    if (tokens.size >= 10) {
                        val xy = tokens[1]
                        val paths = tokens[9].split('\t', limit = 2)
                        val newPath = paths.getOrElse(0) { tokens[9] }
                        val oldPath = paths.getOrNull(1)
                        val x = xy.getOrElse(0) { '.' }
                        val y = xy.getOrElse(1) { '.' }
                        addPorcelainEntry(newPath, oldPath, x, y, staged, unstaged)
                    }
                }
                line.startsWith("u ") -> {
                    val tokens = line.split(' ', limit = 11)
                    if (tokens.size >= 11) {
                        val xy = tokens[1]
                        val path = tokens[10]
                        conflicted += GitFileStatus(
                            path = path,
                            stagedState = xy.getOrElse(0) { 'U' },
                            unstagedState = xy.getOrElse(1) { 'U' },
                            isConflicted = true
                        )
                    }
                }
                line.startsWith("? ") -> {
                    val path = line.removePrefix("? ")
                    untracked += GitFileStatus(path = path, stagedState = '?', unstagedState = '?')
                }
            }
        }

        val displayBranch = when (branch) {
            "", "(detached)" -> if (headOid.length >= 7) "detached@${headOid.take(7)}" else "HEAD"
            else -> branch
        }

        return GitStatus(
            branch = displayBranch,
            tracking = tracking,
            ahead = ahead,
            behind = behind,
            headOid = headOid,
            staged = staged,
            unstaged = unstaged,
            untracked = untracked,
            conflicted = conflicted,
            operationState = operationState
        )
    }

    private fun addPorcelainEntry(
        path: String,
        originalPath: String?,
        x: Char,
        y: Char,
        staged: MutableList<GitFileStatus>,
        unstaged: MutableList<GitFileStatus>
    ) {
        if (x != '.') {
            staged += GitFileStatus(
                path = path,
                stagedState = x,
                unstagedState = '.',
                originalPath = originalPath
            )
        }
        if (y != '.') {
            unstaged += GitFileStatus(
                path = path,
                stagedState = '.',
                unstagedState = y,
                originalPath = originalPath
            )
        }
    }

    fun toVcsRepositoryStatus(status: GitStatus): VcsRepositoryStatus {
        val entries = linkedMapOf<String, VcsFileStatusEntry>()
        for (file in status.staged) {
            entries[file.path] = VcsFileStatusEntry(
                relativePath = file.path,
                changeKind = file.toChangeKind(),
                staged = true
            )
        }
        for (file in status.unstaged) {
            entries[file.path] = VcsFileStatusEntry(
                relativePath = file.path,
                changeKind = file.toChangeKind(),
                staged = entries[file.path]?.staged == true
            )
        }
        for (file in status.untracked) {
            entries[file.path] = VcsFileStatusEntry(
                relativePath = file.path,
                changeKind = VcsFileChangeKind.UNTRACKED,
                staged = false
            )
        }
        for (file in status.conflicted) {
            entries[file.path] = VcsFileStatusEntry(
                relativePath = file.path,
                changeKind = VcsFileChangeKind.CONFLICTED,
                staged = false
            )
        }
        return VcsRepositoryStatus(
            branch = status.branch,
            trackingBranch = status.tracking,
            ahead = status.ahead,
            behind = status.behind,
            files = entries
        )
    }

    private fun GitFileStatus.toChangeKind(): VcsFileChangeKind = when {
        isConflicted || stagedState == 'U' || unstagedState == 'U' -> VcsFileChangeKind.CONFLICTED
        isUntracked -> VcsFileChangeKind.UNTRACKED
        isAdded -> VcsFileChangeKind.ADDED
        isDeleted -> VcsFileChangeKind.DELETED
        isRenamed -> VcsFileChangeKind.RENAMED
        isModified -> VcsFileChangeKind.MODIFIED
        else -> VcsFileChangeKind.MODIFIED
    }

    fun parseBranches(output: String): List<GitBranch> {
        val branches = mutableListOf<GitBranch>()
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size < 4) continue
            val isCurrent = parts[0].trim() == "*"
            val refName = parts[1].trim()
            if (refName.endsWith("/HEAD")) continue
            val isRemote = parts.getOrElse(2) { "" }.startsWith("refs/remotes/")
            val hash = parts.getOrElse(3) { "" }.trim()
            val upstream = parts.getOrNull(4)?.trim()?.ifBlank { null }
            val trackInfo = parts.getOrNull(5)?.trim().orEmpty()
            val subject = parts.getOrNull(6)?.trim().orEmpty()
            branches += GitBranch(
                name = refName,
                isCurrent = isCurrent,
                isRemote = isRemote,
                hash = hash,
                upstream = upstream,
                subject = subject,
                trackInfo = trackInfo
            )
        }
        return branches
    }

    fun parseLog(output: String): List<GitCommit> {
        val commits = mutableListOf<GitCommit>()
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\u001F')
            if (parts.size < 6) continue
            commits += GitCommit(
                hash = parts[0].trim(),
                shortHash = parts[1].trim(),
                author = parts[2].trim(),
                email = parts[3].trim(),
                relativeDate = parts[4].trim(),
                message = parts[5].trim(),
                refs = parts.getOrNull(6)?.trim().orEmpty()
            )
        }
        return commits
    }

    fun parseCommitFiles(output: String): List<GitCommitFile> {
        return output.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 2) null
                else GitCommitFile(
                    status = parts[0].trim(),
                    path = parts.drop(1).joinToString(" -> ")
                )
            }
            .toList()
    }

    fun parseStashes(output: String): List<GitStash> {
        val stashes = mutableListOf<GitStash>()
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\u001F')
            if (parts.size < 3) continue
            val ref = parts[0].trim()
            val index = ref.substringAfter("stash@{").substringBefore("}").toIntOrNull()
                ?: stashes.size
            val relativeDate = parts[1].trim()
            val rawMsg = parts[2].trim()
            val branch = rawMsg.substringAfter("WIP on ", "")
                .ifBlank { rawMsg.substringAfter("On ", "") }
                .substringBefore(':')
                .trim()
            val message = rawMsg.substringAfter(':', rawMsg).trim().ifBlank { rawMsg }
            stashes += GitStash(
                index = index,
                ref = ref,
                branch = branch,
                message = message,
                relativeDate = relativeDate
            )
        }
        return stashes
    }

    fun parseTags(output: String): List<GitTag> {
        val tags = mutableListOf<GitTag>()
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\u001F')
            if (parts.isEmpty()) continue
            val name = parts[0].trim()
            if (name.isEmpty()) continue
            val objectType = parts.getOrNull(1)?.trim().orEmpty()
            val hash = parts.getOrNull(2)?.trim().orEmpty()
            val subject = parts.getOrNull(3)?.trim().orEmpty()
            val date = parts.getOrNull(4)?.trim().orEmpty()
            tags += GitTag(
                name = name,
                targetHash = hash,
                subject = subject,
                taggerDate = date,
                isAnnotated = objectType == "tag"
            )
        }
        return tags
    }

    fun parseRemotes(output: String): List<GitRemote> {
        val byName = linkedMapOf<String, Pair<String, String>>()
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val tabParts = line.split('\t', limit = 2)
            if (tabParts.size < 2) continue
            val name = tabParts[0].trim()
            val rest = tabParts[1].trim()
            val url = rest.substringBeforeLast(" (").trim()
            val existing = byName[name]
            if (rest.endsWith("(push)")) {
                byName[name] = (existing?.first ?: url) to url
            } else {
                byName[name] = url to (existing?.second ?: url)
            }
        }
        return byName.map { (name, urls) ->
            GitRemote(name = name, fetchUrl = urls.first, pushUrl = urls.second)
        }
    }

    fun parseLineHunks(unifiedZeroDiff: String): List<VcsLineHunk> {
        val hunks = mutableListOf<VcsLineHunk>()
        for (line in unifiedZeroDiff.lineSequence()) {
            val match = HUNK_U0_REGEX.find(line) ?: continue
            val oldCount = match.groupValues[2].toIntOrNull() ?: 1
            val newStart = match.groupValues[3].toIntOrNull() ?: continue
            val newCount = match.groupValues[4].toIntOrNull() ?: 1
            val hunk = when {
                oldCount == 0 && newCount > 0 -> {
                    val start = (newStart - 1).coerceAtLeast(0)
                    VcsLineHunk(start, start + newCount - 1, VcsHunkKind.ADDED)
                }
                oldCount > 0 && newCount == 0 -> {
                    val start = newStart.coerceAtLeast(0)
                    VcsLineHunk(start, start, VcsHunkKind.DELETED)
                }
                else -> {
                    val start = (newStart - 1).coerceAtLeast(0)
                    val end = (start + newCount - 1).coerceAtLeast(start)
                    VcsLineHunk(start, end, VcsHunkKind.MODIFIED)
                }
            }
            hunks += hunk
        }
        return hunks
    }

    fun parseBlamePorcelain(output: String): List<GitBlameLine> {
        val result = mutableListOf<GitBlameLine>()
        var currentHash = ""
        var currentLineNo = 0
        var currentAuthor = ""
        var currentSummary = ""
        val authorByHash = mutableMapOf<String, String>()
        val summaryByHash = mutableMapOf<String, String>()

        for (line in output.lineSequence()) {
            when {
                line.startsWith('\t') -> {
                    val content = line.drop(1)
                    if (currentLineNo > 0) {
                        result += GitBlameLine(
                            lineNumber = currentLineNo,
                            hash = currentHash.take(7),
                            author = currentAuthor.ifBlank { authorByHash[currentHash].orEmpty() },
                            summary = currentSummary.ifBlank { summaryByHash[currentHash].orEmpty() },
                            content = content
                        )
                    }
                }
                line.startsWith("author ") -> {
                    currentAuthor = line.removePrefix("author ").trim()
                    if (currentHash.isNotEmpty()) authorByHash[currentHash] = currentAuthor
                }
                line.startsWith("summary ") -> {
                    currentSummary = line.removePrefix("summary ").trim()
                    if (currentHash.isNotEmpty()) summaryByHash[currentHash] = currentSummary
                }
                else -> {
                    val parts = line.split(' ')
                    if (parts.size >= 3 && parts[0].length == 40 && parts[0].all { it.isDigit() || it in 'a'..'f' }) {
                        currentHash = parts[0]
                        currentLineNo = parts[2].toIntOrNull() ?: 0
                        currentAuthor = authorByHash[currentHash].orEmpty()
                        currentSummary = summaryByHash[currentHash].orEmpty()
                    }
                }
            }
        }
        return result
    }
}
