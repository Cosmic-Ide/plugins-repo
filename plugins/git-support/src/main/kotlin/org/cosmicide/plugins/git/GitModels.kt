/*
 * This file is part of Cosmic IDE.
 * Cosmic IDE is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 * Cosmic IDE is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License along with Cosmic IDE. If not, see <https://www.gnu.org/licenses/>.
 */

package org.cosmicide.plugins.git

enum class GitOperationState {
    NONE,
    MERGING,
    REBASING,
    CHERRY_PICKING,
    REVERTING
}

enum class GitPullStrategy(val id: String, val label: String) {
    MERGE("merge", "Merge"),
    REBASE("rebase", "Rebase"),
    FF_ONLY("ff-only", "Fast-forward only");

    companion object {
        fun fromId(id: String): GitPullStrategy =
            entries.firstOrNull { it.id == id } ?: MERGE
    }
}

enum class GitResetMode(val flag: String, val label: String) {
    SOFT("--soft", "Soft (keep staged)"),
    MIXED("--mixed", "Mixed (keep working tree)"),
    HARD("--hard", "Hard (discard changes)")
}

data class GitFileStatus(
    val path: String,
    val stagedState: Char,
    val unstagedState: Char,
    val originalPath: String? = null,
    val isConflicted: Boolean = false
) {
    val isStaged: Boolean
        get() = !isConflicted && stagedState != '.' && stagedState != ' ' && stagedState != '?'

    val isUnstaged: Boolean
        get() = !isConflicted && unstagedState != '.' && unstagedState != ' ' && unstagedState != '?'

    val isUntracked: Boolean
        get() = stagedState == '?' || unstagedState == '?'

    val isModified: Boolean
        get() = unstagedState == 'M' || stagedState == 'M'

    val isAdded: Boolean
        get() = stagedState == 'A'

    val isDeleted: Boolean
        get() = stagedState == 'D' || unstagedState == 'D'

    val isRenamed: Boolean
        get() = stagedState == 'R' || unstagedState == 'R'

    val displayName: String
        get() = path.substringAfterLast('/')

    val parentPath: String
        get() = path.substringBeforeLast('/', "")
}

data class GitStatus(
    val branch: String = "",
    val tracking: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    val headOid: String = "",
    val staged: List<GitFileStatus> = emptyList(),
    val unstaged: List<GitFileStatus> = emptyList(),
    val untracked: List<GitFileStatus> = emptyList(),
    val conflicted: List<GitFileStatus> = emptyList(),
    val operationState: GitOperationState = GitOperationState.NONE
) {
    val isClean: Boolean
        get() = staged.isEmpty() && unstaged.isEmpty() && untracked.isEmpty() && conflicted.isEmpty()

    val totalChangedCount: Int
        get() = (staged.map { it.path } + unstaged.map { it.path } +
            untracked.map { it.path } + conflicted.map { it.path }).distinct().size
}

data class GitBranch(
    val name: String,
    val isCurrent: Boolean,
    val isRemote: Boolean,
    val hash: String = "",
    val upstream: String? = null,
    val subject: String = "",
    val trackInfo: String = ""
)

data class GitCommit(
    val hash: String,
    val shortHash: String,
    val author: String,
    val email: String = "",
    val relativeDate: String,
    val message: String,
    val refs: String = ""
)

data class GitCommitFile(
    val status: String,
    val path: String
)

data class GitStash(
    val index: Int,
    val ref: String,
    val branch: String,
    val message: String,
    val relativeDate: String = ""
)

data class GitTag(
    val name: String,
    val targetHash: String,
    val subject: String = "",
    val taggerDate: String = "",
    val isAnnotated: Boolean = false
)

data class GitRemote(
    val name: String,
    val fetchUrl: String,
    val pushUrl: String = fetchUrl
)

data class GitBlameLine(
    val lineNumber: Int,
    val hash: String,
    val author: String,
    val summary: String,
    val content: String
)

data class GitUserConfig(
    val name: String = "",
    val email: String = "",
    val defaultBranch: String = "main"
)
